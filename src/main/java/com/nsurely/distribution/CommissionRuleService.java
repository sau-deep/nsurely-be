package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.BusinessTime;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.portfolio.ProductConfiguration;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-01 / NS-12: commission rules as versioned proposals.
 *
 * <ul>
 *   <li>A rule names a live catalogue product or, for a product being released, its draft configuration by stable
 *       reference ({@code configRef}). A draft rule is invisible to accrual and activates in the release transaction
 *       of its configuration, so a broker-portal product no longer needs a rule for a product that does not exist yet
 *       (the release checklist accepts an approved draft rule).</li>
 *   <li>One person proposes, someone else approves (maker-checker on user identity). A rule never starts before the
 *       day it is proposed, nor before the day it is approved: a normal change is never retroactive. Two live rules of a
 *       product and intermediary type never start on the same day, and one proposal at a time waits for approval.</li>
 *   <li>An approved rule that is due and released is used for accrual at once; the daily job only marks approved future
 *       rules active on their date, closes the previous rule's range and reports exceptions. It never approves.</li>
 * </ul>
 * Rules are never edited or deleted, so historical rates stay as they were applied.
 */
@Service
public class CommissionRuleService {

    private static final Logger LOG = LoggerFactory.getLogger(CommissionRuleService.class);
    private static final Set<String> TYPES = Set.of(Intermediary.AGENT, Intermediary.BROKER);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final String SYSTEM = "system";
    /** Configuration statuses that are not on sale yet: a rule may wait for their release. */
    private static final Set<String> UNRELEASED = Set.of("Draft", "In review", "Approved", "Scheduled", "Pending");

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain evidence;
    private final boolean approvalRequired;

    public CommissionRuleService(EntityManager em, PlatformSecurityContext security, EvidenceChain evidence,
            @Value("${nsurely.distribution.rule-approval:true}") boolean approvalRequired) {
        this.em = em;
        this.security = security;
        this.evidence = evidence;
        this.approvalRequired = approvalRequired;
    }

    // ── reading ──────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<DistributionViews.CommissionRuleView> rules() {
        user("READ_DISTRIBUTION");
        List<CommissionRule> rules = em.createQuery("select r from CommissionRule r"
                + " order by r.product asc, r.intermediaryType asc, r.effectiveFrom desc, r.id desc", CommissionRule.class)
                .getResultList();
        LocalDate today = BusinessTime.today();
        Map<String, Long> current = new HashMap<>();
        Map<Long, LocalDate> derivedTo = new HashMap<>();
        Map<String, LocalDate> nextStart = new HashMap<>();
        for (CommissionRule rule : rules) {
            String key = rule.getProduct() + "|" + rule.getIntermediaryType();
            if (rule.inForceOn(today)) {
                current.putIfAbsent(key, rule.getId());
            }
            if (rule.inForceOn(LocalDate.MAX) || CommissionRule.APPROVED.equals(rule.getStatus())) {
                LocalDate next = nextStart.get(key);
                if (next != null && CommissionRule.ACTIVE.equals(rule.getStatus())) {
                    derivedTo.put(rule.getId(), next.minusDays(1));
                }
                if (!rule.isAwaitingRelease()) {
                    nextStart.put(key, rule.getEffectiveFrom());
                }
            }
        }
        return rules.stream().map(r -> view(r, r.getId().equals(current.get(r.getProduct() + "|"
                + r.getIntermediaryType())), r.getEffectiveTo() != null ? r.getEffectiveTo() : derivedTo.get(r.getId())))
                .toList();
    }

    /**
     * NS-01: what a rule may name. Every reader sees the live catalogue products; a user who may propose or approve
     * rules also sees the configurations not on sale yet whose product is not live, by stable reference.
     */
    @Transactional(readOnly = true)
    public List<DistributionViews.RuleProductOption> productOptions() {
        AppUser user = user("READ_DISTRIBUTION");
        List<DistributionViews.RuleProductOption> out = new ArrayList<>();
        Set<String> live = new java.util.HashSet<>();
        for (String name : em.createQuery("select p.name from InsuranceProduct p order by p.name", String.class)
                .getResultList()) {
            live.add(name);
            out.add(new DistributionViews.RuleProductOption("LIVE", name, null, null, null, List.of(), true, name));
        }
        if (user.hasPermissionTo("MANAGE_DISTRIBUTION") || user.hasPermissionTo("APPROVE_COMMISSION_RULE")) {
            for (ProductConfiguration c : em.createQuery("select c from ProductConfiguration c where c.status in :s"
                    + " order by c.ref", ProductConfiguration.class).setParameter("s", UNRELEASED).getResultList()) {
                String product = targetProduct(c);
                if (live.contains(product)) {
                    continue;
                }
                List<String> channels = channels(c);
                boolean intermediated = channels.stream()
                        .anyMatch(ChannelEligibility.INTERMEDIARY_CHANNEL::equalsIgnoreCase);
                out.add(new DistributionViews.RuleProductOption("DRAFT", product, c.getRef(), c.getStatus(),
                        c.getPlanName(), channels, intermediated, product + " (" + c.getRef() + ", "
                                + c.getStatus().toLowerCase(Locale.ROOT) + ", not on sale yet)"));
            }
        }
        return out;
    }

    // ── proposing and deciding ───────────────────────────────────────────────────────────────────

    /**
     * {product | configRef, intermediaryType, initialRatePercent, renewalRatePercent, effectiveFrom?, reason?}. A
     * proposal waits for a second person; nothing accrues at its rates until it is approved.
     */
    @Transactional
    public DistributionViews.CommissionRuleView propose(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        String configRef = optional(body, "configRef", 20);
        String product = optional(body, "product", 100);
        boolean awaiting = false;
        if (configRef != null) {
            ProductConfiguration config = em.createQuery("select c from ProductConfiguration c where c.ref = :ref",
                    ProductConfiguration.class).setParameter("ref", configRef).getResultStream().findFirst()
                    .orElseThrow(() -> new NotFoundException("Product configuration " + configRef + " not found"));
            if ("Withdrawn".equals(config.getStatus())) {
                throw new IllegalArgumentException(configRef + " is withdrawn; a commission rule cannot wait for it.");
            }
            String target = targetProduct(config);
            if (product != null && !product.equals(target)) {
                throw new IllegalArgumentException(configRef + " releases " + target + ", not " + product + ".");
            }
            product = target;
            awaiting = !productLive(product);
        } else if (product == null) {
            throw new InvalidFieldException("product", "Choose a live product, or the configuration (configRef) of a"
                    + " product that is not released yet.");
        } else if (!productLive(product)) {
            throw new IllegalArgumentException("Unknown product " + product + ". For a product that is not released"
                    + " yet, choose its configuration (configRef) instead.");
        }
        String type = upper(required(body, "intermediaryType", 20));
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("Intermediary type must be AGENT or BROKER.");
        }
        BigDecimal initial = percent(body, "initialRatePercent");
        BigDecimal renewal = percent(body, "renewalRatePercent");
        LocalDate today = BusinessTime.today();
        LocalDate from = body.hasNonNull("effectiveFrom") ? date(body, "effectiveFrom") : today;
        String reason = optional(body, "reason", 500);
        if (!approvalRequired) {
            return legacyCreate(product, type, initial, renewal, from, user);
        }
        if (from.isBefore(today)) {
            throw new IllegalArgumentException("A commission rule cannot start before today (" + today + "): "
                    + from + " would change commission already earned. Propose it from today or later.");
        }
        requireNoLiveClash(product, type, from);
        Long waiting = em.createQuery("select count(r) from CommissionRule r where r.product = :p"
                        + " and r.intermediaryType = :t and r.status = :pending", Long.class)
                .setParameter("p", product).setParameter("t", type).setParameter("pending", CommissionRule.PENDING)
                .getSingleResult();
        if (waiting > 0) {
            throw new ConflictException("A " + type + " rule for " + product + " is already waiting for approval."
                    + " Approve or reject it before proposing another.");
        }
        int version = em.createQuery("select count(r) from CommissionRule r where r.product = :p"
                        + " and r.intermediaryType = :t", Long.class)
                .setParameter("p", product).setParameter("t", type).getSingleResult().intValue() + 1;
        CommissionRule rule = CommissionRule.proposed(product, configRef, awaiting, type, initial, renewal, from,
                version, reason, user.getUsername(), user.getId());
        em.persist(rule);
        em.flush();
        evidence.record(user.getUsername(), "Proposed commission rule", "CommissionRule", String.valueOf(rule.getId()),
                product + " " + type + " " + initial + "% / " + renewal + "% from " + from
                        + (configRef == null ? "" : " (waits for " + configRef + ")") + " v" + version);
        return view(rule, false, null);
    }

    /** {note?}: someone other than the maker approves. A due, released rule is in force at once. */
    @Transactional
    public DistributionViews.CommissionRuleView approve(Long id, JsonNode body) {
        AppUser user = user("APPROVE_COMMISSION_RULE");
        CommissionRule rule = lockedPending(id);
        requireChecker(rule, user, "approve");
        LocalDate today = BusinessTime.today();
        if (rule.getEffectiveFrom().isBefore(today)) {
            throw new IllegalArgumentException("Rule #" + id + " starts on " + rule.getEffectiveFrom() + ", before today:"
                    + " approving it now would back-date a rate. Reject it and propose it from today or later.");
        }
        if (rule.isAwaitingRelease() && productLive(rule.getProduct())) {
            rule.released(rule.getProduct());
        }
        rule.approve(user.getUsername(), user.getId(), optional(body, "note", 500));
        if (!rule.isAwaitingRelease() && !rule.getEffectiveFrom().isAfter(today)) {
            activate(rule);
        }
        evidence.record(user.getUsername(), "Approved commission rule", "CommissionRule", String.valueOf(id),
                rule.getProduct() + " " + rule.getIntermediaryType() + " proposed by " + rule.getCreatedBy()
                        + "; " + rule.getStatus() + (rule.isAwaitingRelease() ? " (waits for " + rule.getConfigRef()
                        + " to be released)" : ""));
        return view(rule, rule.inForceOn(today), rule.getEffectiveTo());
    }

    /** {note}: someone other than the maker rejects; the date can then be proposed again. */
    @Transactional
    public DistributionViews.CommissionRuleView reject(Long id, JsonNode body) {
        AppUser user = user("APPROVE_COMMISSION_RULE");
        CommissionRule rule = lockedPending(id);
        requireChecker(rule, user, "reject");
        String note = required(body, "note", 500);
        rule.reject(user.getUsername(), user.getId(), note);
        evidence.record(user.getUsername(), "Rejected commission rule", "CommissionRule", String.valueOf(id), note);
        return view(rule, false, null);
    }

    // ── release and activation ───────────────────────────────────────────────────────────────────

    /**
     * NS-01: called in the release transaction of a configuration that goes on sale as {@code product}. Rules waiting
     * for it name the released product; an approved one that is due becomes active in the same transaction. A pending
     * one stays pending: release never approves a rule.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int released(String configRef, String product, String actor) {
        LocalDate today = BusinessTime.today();
        int activated = 0;
        for (CommissionRule rule : em.createQuery("select r from CommissionRule r where r.awaitingRelease = true"
                        + " and (r.configRef = :ref or r.product = :product) order by r.effectiveFrom, r.id",
                        CommissionRule.class)
                .setParameter("ref", configRef).setParameter("product", product).getResultList()) {
            rule.released(product);
            if (CommissionRule.APPROVED.equals(rule.getStatus()) && !rule.getEffectiveFrom().isAfter(today)) {
                activate(rule);
                activated++;
            }
            evidence.record(actor, "Commission rule released with product", "CommissionRule",
                    String.valueOf(rule.getId()), configRef + " released " + product + "; rule " + rule.getStatus());
        }
        return activated;
    }

    /**
     * Daily: approved, released rules whose date has come are marked active and close the previous rule's range.
     * Exceptions (an approved rule whose configuration was withdrawn, a proposal still pending after its date) are
     * reported for someone to act on. Nothing is approved here.
     */
    @Scheduled(cron = "${nsurely.distribution.rule-activation-cron:0 15 0 * * *}")
    @Transactional
    public Map<String, Object> activateDue() {
        LocalDate today = BusinessTime.today();
        List<String> activated = new ArrayList<>();
        for (CommissionRule rule : em.createQuery("select r from CommissionRule r where r.status = :approved"
                        + " and r.awaitingRelease = false and r.effectiveFrom <= :today order by r.effectiveFrom, r.id",
                        CommissionRule.class)
                .setParameter("approved", CommissionRule.APPROVED).setParameter("today", today).getResultList()) {
            activate(rule);
            activated.add("#" + rule.getId());
            evidence.record(SYSTEM, "Activated commission rule", "CommissionRule", String.valueOf(rule.getId()),
                    "Approved by " + rule.getApprovedBy() + "; in force from " + rule.getEffectiveFrom());
        }
        List<String> exceptions = exceptions(today);
        exceptions.forEach(x -> LOG.warn("Commission rule exception: {}", x));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activated", activated);
        out.put("exceptions", exceptions);
        return out;
    }

    /** What needs someone's attention: read by the job and by the commission reconciliation. */
    List<String> exceptions(LocalDate today) {
        List<String> out = new ArrayList<>();
        for (CommissionRule rule : em.createQuery("select r from CommissionRule r where r.status in :live"
                + " and (r.awaitingRelease = true or r.status = :pending) order by r.id", CommissionRule.class)
                .setParameter("live", Set.of(CommissionRule.PENDING, CommissionRule.APPROVED))
                .setParameter("pending", CommissionRule.PENDING).getResultList()) {
            if (CommissionRule.PENDING.equals(rule.getStatus()) && rule.getEffectiveFrom().isBefore(today)) {
                out.add("Rule #" + rule.getId() + " (" + rule.getProduct() + ", " + rule.getIntermediaryType()
                        + ") is still waiting for approval after its start date " + rule.getEffectiveFrom()
                        + "; it can no longer be approved. Reject it and propose a new date.");
            }
            if (rule.isAwaitingRelease() && rule.getConfigRef() != null) {
                String status = em.createQuery("select c.status from ProductConfiguration c where c.ref = :ref",
                        String.class).setParameter("ref", rule.getConfigRef()).getResultStream().findFirst().orElse(null);
                if (status == null || "Withdrawn".equals(status)) {
                    out.add("Rule #" + rule.getId() + " waits for " + rule.getConfigRef() + ", which is "
                            + (status == null ? "missing" : "withdrawn") + "; it will never be released.");
                }
            }
        }
        return out;
    }

    private void activate(CommissionRule rule) {
        rule.activate();
        em.createQuery("select r from CommissionRule r where r.product = :p and r.intermediaryType = :t"
                        + " and r.status = :active and r.effectiveFrom < :from and r.id <> :id", CommissionRule.class)
                .setParameter("p", rule.getProduct()).setParameter("t", rule.getIntermediaryType())
                .setParameter("active", CommissionRule.ACTIVE).setParameter("from", rule.getEffectiveFrom())
                .setParameter("id", rule.getId()).getResultStream()
                .forEach(previous -> previous.supersededFrom(rule.getEffectiveFrom()));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    /** {@code nsurely.distribution.rule-approval=false}: the behaviour before NS-12, kept to reproduce the finding. */
    private DistributionViews.CommissionRuleView legacyCreate(String product, String type, BigDecimal initial,
            BigDecimal renewal, LocalDate from, AppUser user) {
        requireNoLiveClash(product, type, from);
        CommissionRule rule = new CommissionRule(product, type, initial, renewal, from, user.getUsername());
        em.persist(rule);
        em.flush();
        return view(rule, rule.inForceOn(BusinessTime.today()), null);
    }

    private void requireNoLiveClash(String product, String type, LocalDate from) {
        Long clash = em.createQuery("select count(r) from CommissionRule r where r.product = :product"
                        + " and r.intermediaryType = :type and r.effectiveFrom = :from and r.status in :live", Long.class)
                .setParameter("product", product).setParameter("type", type).setParameter("from", from)
                .setParameter("live", CommissionRule.LIVE).getSingleResult();
        if (clash > 0) {
            throw new ConflictException("A " + type + " rule for " + product + " already starts on " + from
                    + ". Rules are not edited; add one from a later date.");
        }
    }

    private CommissionRule lockedPending(Long id) {
        CommissionRule rule = em.find(CommissionRule.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (rule == null) {
            throw new NotFoundException("Commission rule " + id + " not found");
        }
        if (!CommissionRule.PENDING.equals(rule.getStatus())) {
            throw new ConflictException("Commission rule #" + id + " is " + rule.getStatus().toLowerCase(Locale.ROOT)
                    .replace('_', ' ') + "; only a rule waiting for approval can be decided.");
        }
        return rule;
    }

    private static void requireChecker(CommissionRule rule, AppUser user, String verb) {
        boolean sameName = user.getUsername().equalsIgnoreCase(rule.getCreatedBy());
        boolean sameId = rule.getCreatedById() != null && rule.getCreatedById().equals(user.getId());
        if (sameName || sameId) {
            throw new NoAuthorizationException("You proposed commission rule #" + rule.getId() + "; someone else must "
                    + verb + " it.");
        }
    }

    private boolean productLive(String product) {
        return em.createQuery("select count(p) from InsuranceProduct p where p.name = :name", Long.class)
                .setParameter("name", product).getSingleResult() > 0;
    }

    static String targetProduct(ProductConfiguration c) {
        return c.getCatalogueProduct() == null ? c.getName() : c.getCatalogueProduct();
    }

    private static List<String> channels(ProductConfiguration c) {
        return c.getChannels() == null ? List.of() : Arrays.stream(c.getChannels().split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).toList();
    }

    static DistributionViews.CommissionRuleView view(CommissionRule r, boolean current, LocalDate effectiveTo) {
        return new DistributionViews.CommissionRuleView(r.getId(), r.getProduct(), r.getIntermediaryType(),
                r.getInitialRatePercent(), r.getRenewalRatePercent(), r.getEffectiveFrom(), current, r.getCreatedBy(),
                r.getCreatedAt(), r.getStatus(), r.getConfigRef(), r.isAwaitingRelease(), r.getVersionNo(),
                effectiveTo, r.getReason(), r.getApprovedBy(), r.getApprovedAt(), r.getDecisionNote(),
                r.getActivatedAt());
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String required(JsonNode body, String field, int max) {
        String value = optional(body, field, max);
        if (value == null) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return value;
    }

    private static String optional(JsonNode body, String field, int max) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return value;
    }

    private static LocalDate date(JsonNode body, String field) {
        String value = required(body, field, 10);
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(field + " must be a date (yyyy-MM-dd).");
        }
    }

    private static BigDecimal percent(JsonNode body, String field) {
        String value = required(body, field, 20);
        BigDecimal rate;
        try {
            rate = new BigDecimal(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be a number.");
        }
        if (rate.signum() < 0 || rate.compareTo(HUNDRED) > 0) {
            throw new IllegalArgumentException(field + " must be between 0 and 100.");
        }
        if (rate.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException(field + " can have at most two decimal places.");
        }
        return rate.setScale(2);
    }

    private static String upper(String value) {
        return value == null ? null : value.trim().toUpperCase(Locale.ROOT);
    }
}
