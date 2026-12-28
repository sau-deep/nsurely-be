package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH06-004: override commission rates, by product, the recipient's intermediary type and its tier in the
 * hierarchy. Rules are never edited — a new rate is a new rule from a later date, the same way writing commission
 * works in {@link CommissionRule}.
 *
 * <p>NS-SH06-004 also requires allocations to be checked against maximum permitted totals. That check lives here as
 * well as in accrual: a rule whose rate would take writing commission plus every override tier above the configured
 * ceiling is refused when it is created, so the ceiling is enforced before a premium arrives rather than only
 * showing up later as an exception on the queue.
 */
@Service
public class CommissionOverrideRules {

    private static final Set<String> TYPES = Set.of(Intermediary.AGENT, Intermediary.BROKER);
    private static final int MAX_TIER = 10;

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final BigDecimal maxTotalRatePercent;

    public CommissionOverrideRules(EntityManager em, PlatformSecurityContext security, EvidenceChain audit,
            @Value("${nsurely.distribution.max-total-rate-percent:100}") BigDecimal maxTotalRatePercent) {
        this.em = em;
        this.security = security;
        this.audit = audit;
        this.maxTotalRatePercent = maxTotalRatePercent;
    }

    @Transactional(readOnly = true)
    public List<DistributionViews.CommissionOverrideRuleView> rules() {
        security.authenticatedUser().validateHasPermissionTo("READ_DISTRIBUTION");
        LocalDate today = com.nsurely.common.BusinessTime.today();
        return em.createQuery("select r from CommissionOverrideRule r"
                        + " order by r.product asc, r.tier asc, r.intermediaryType asc, r.effectiveFrom desc",
                        CommissionOverrideRule.class)
                .getResultList()
                .stream()
                .map(r -> {
                    CommissionOverrideRule inForce = CommissionEventHandler.overrideRuleInForce(em, r.getProduct(),
                            r.getIntermediaryType(), r.getTier(), today).orElse(null);
                    return new DistributionViews.CommissionOverrideRuleView(r.getId(), r.getProduct(),
                            r.getIntermediaryType(), r.getTier(), r.getInitialRatePercent(),
                            r.getRenewalRatePercent(), r.getEffectiveFrom(),
                            inForce != null && inForce.getId().equals(r.getId()), r.getCreatedBy(), r.getCreatedAt());
                })
                .toList();
    }

    /** {product, intermediaryType, tier, initialRatePercent, renewalRatePercent, effectiveFrom?} */
    @Transactional
    public DistributionViews.CommissionOverrideRuleView create(JsonNode body) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_DISTRIBUTION");
        String product = text(body, "product");
        if (em.createQuery("select count(p) from InsuranceProduct p where p.name = :name", Long.class)
                .setParameter("name", product).getSingleResult() == 0) {
            throw new IllegalArgumentException("Unknown product " + product + ".");
        }
        String type = text(body, "intermediaryType").toUpperCase(java.util.Locale.ROOT);
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("Intermediary type must be AGENT or BROKER.");
        }
        int tier = body.path("tier").asInt(0);
        if (tier < 1 || tier > MAX_TIER) {
            throw new IllegalArgumentException("Tier must be between 1 and " + MAX_TIER
                    + ", where 1 is the writing intermediary's own parent.");
        }
        BigDecimal initial = percent(body, "initialRatePercent");
        BigDecimal renewal = percent(body, "renewalRatePercent");
        LocalDate from = body.hasNonNull("effectiveFrom") ? date(body) : com.nsurely.common.BusinessTime.today();
        if (em.createQuery("select count(r) from CommissionOverrideRule r where r.product = :product"
                        + " and r.intermediaryType = :type and r.tier = :tier and r.effectiveFrom = :from", Long.class)
                .setParameter("product", product).setParameter("type", type).setParameter("tier", tier)
                .setParameter("from", from).getSingleResult() > 0) {
            throw new ConflictException("A tier " + tier + " " + type + " override for " + product
                    + " already starts on " + from + ". Rules are not edited; add one from a later date.");
        }
        ceilingAllows(product, type, tier, initial, renewal, from);
        CommissionOverrideRule rule = new CommissionOverrideRule(product, type, tier, initial, renewal, from,
                user.getUsername());
        em.persist(rule);
        em.flush();
        audit.record(user.getUsername(), "Commission override rule added", "Product", product,
                "Tier " + tier + " " + type + " override of " + initial.toPlainString() + "% initial and "
                        + renewal.toPlainString() + "% renewal from " + from);
        CommissionOverrideRule inForce = CommissionEventHandler.overrideRuleInForce(em, product, type, tier,
                com.nsurely.common.BusinessTime.today()).orElse(null);
        return new DistributionViews.CommissionOverrideRuleView(rule.getId(), product, type, tier, initial, renewal,
                from, inForce != null && inForce.getId().equals(rule.getId()), rule.getCreatedBy(),
                rule.getCreatedAt());
    }

    /**
     * Refuses a rate that would take writing commission plus every override tier above the permitted total, on
     * either basis. The worst case is taken across both intermediary types, because the rule being added applies
     * whichever type writes the business below it.
     */
    private void ceilingAllows(String product, String type, int tier, BigDecimal initial, BigDecimal renewal,
            LocalDate from) {
        for (String writerType : TYPES) {
            CommissionRule writing = CommissionEventHandler.ruleInForce(em, product, writerType, from).orElse(null);
            if (writing == null) {
                continue;
            }
            check(product, tier, writing.getInitialRatePercent(), initial, type, from, Commission.INITIAL);
            check(product, tier, writing.getRenewalRatePercent(), renewal, type, from, Commission.RENEWAL);
        }
    }

    private void check(String product, int tier, BigDecimal writingRate, BigDecimal newRate, String type,
            LocalDate from, String basis) {
        BigDecimal total = writingRate.add(newRate);
        for (int other = 1; other <= MAX_TIER; other++) {
            if (other == tier) {
                continue;
            }
            BigDecimal worst = BigDecimal.ZERO;
            for (String recipientType : TYPES) {
                CommissionOverrideRule existing = CommissionEventHandler
                        .overrideRuleInForce(em, product, recipientType, other, from).orElse(null);
                if (existing != null && existing.rateFor(basis).compareTo(worst) > 0) {
                    worst = existing.rateFor(basis);
                }
            }
            total = total.add(worst);
        }
        if (total.compareTo(maxTotalRatePercent) > 0) {
            throw new IllegalArgumentException("A tier " + tier + " " + type + " override of "
                    + newRate.toPlainString() + "% would take " + basis.toLowerCase() + " commission on " + product
                    + " to " + total.toPlainString() + "%, above the " + maxTotalRatePercent.toPlainString()
                    + "% permitted in total.");
        }
    }

    private static String text(JsonNode body, String field) {
        String v = body == null ? "" : body.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return v;
    }

    private static BigDecimal percent(JsonNode body, String field) {
        BigDecimal value;
        try {
            value = new BigDecimal(text(body, field)).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be a percentage.");
        }
        if (value.signum() < 0 || value.compareTo(new BigDecimal("100")) > 0) {
            throw new IllegalArgumentException(field + " must be between 0 and 100.");
        }
        return value;
    }

    private static LocalDate date(JsonNode body) {
        try {
            return LocalDate.parse(body.path("effectiveFrom").asText("").trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("effectiveFrom must be yyyy-MM-dd.");
        }
    }
}
