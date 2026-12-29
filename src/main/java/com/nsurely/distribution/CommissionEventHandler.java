package com.nsurely.distribution;

import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.DomainEventHandler;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Writes the commission ledger from events (SH06).
 *
 * <ul>
 *   <li><b>Accrual</b> (NS-SH06-003): a premium received accrues commission to the intermediary whose assignment was
 *       in force on the premium's date, at the rule in force then — the initial rate on the first premium, the renewal
 *       rate after — keeping the receipt, rule, agreement and a calculation trace. A premium that should have earned
 *       commission and did not (sold through an intermediary but never assigned, no rule, a product outside the
 *       agreement) opens a commission exception instead of disappearing.</li>
 *   <li><b>Clawback</b> (NS-SH06-005): a returned receipt takes back the commission that receipt earned
 *       (AT-SH06-01); a cancellation takes back every open accrual; a lapse within the agreement's clawback period
 *       (demo default 12 months) takes back the initial commission.</li>
 * </ul>
 * Each line carries its source event, so a redelivered event adds nothing.
 */
@Component
public class CommissionEventHandler implements DomainEventHandler {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final String ACTOR = "system";

    /** Suffix that makes an override line's source event id its own, so redelivery and retry stay idempotent. */
    private static final String OVERRIDE_MARK = "#O";

    /** Suffix naming which share of a split an override hangs off, so a retry walks that share's own hierarchy. */
    private static final String SHARE_MARK = "#S";

    /** How far up a hierarchy an override may reach, which also stops a parent cycle from looping. */
    private static final int MAX_TIERS = 10;

    private final EntityManager em;
    private final Outbox outbox;
    private final ChannelEligibility eligibility;
    private final int defaultClawbackMonths;
    private final BigDecimal maxTotalRatePercent;

    public CommissionEventHandler(EntityManager em, Outbox outbox, ChannelEligibility eligibility,
            @Value("${nsurely.distribution.clawback-months:12}") int defaultClawbackMonths,
            @Value("${nsurely.distribution.max-total-rate-percent:100}") BigDecimal maxTotalRatePercent) {
        this.em = em;
        this.outbox = outbox;
        this.eligibility = eligibility;
        this.defaultClawbackMonths = defaultClawbackMonths;
        this.maxTotalRatePercent = maxTotalRatePercent;
    }

    @Override
    public String name() {
        return "distribution.commission";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(Events.PREMIUM_RECEIVED, Events.POLICY_CANCELLED, Events.PAYMENT_RETURNED,
                Events.POLICY_TERMINATED);
    }

    @Override
    public void handle(DomainEvent event) {
        switch (event.eventType()) {
            case Events.PREMIUM_RECEIVED -> accrue(event);
            case Events.POLICY_CANCELLED -> clawBack(event);
            case Events.PAYMENT_RETURNED -> returned(event);
            case Events.POLICY_TERMINATED -> {
                if ("LAPSE".equals(event.text("reason"))) {
                    lapsed(event);
                }
            }
            default -> {
            }
        }
    }

    // ── accrual ──────────────────────────────────────────────────────────────────────────────────

    private void accrue(DomainEvent event) {
        if (exists(event.eventId()) || !em.createQuery("select x.id from CommissionException x"
                        + " where x.sourceEventId = :id", Long.class)
                .setParameter("id", event.eventId()).setMaxResults(1).getResultList().isEmpty()) {
            return;
        }
        Premium premium = new Premium(event.eventId(), event.text("policyRef"), event.text("product"),
                event.amount("amount").setScale(2, RoundingMode.HALF_UP),
                event.flag("firstPremium") ? Commission.INITIAL : Commission.RENEWAL, event.text("receiptRef"),
                com.nsurely.common.BusinessTime.dateOf(event.occurredAt()));
        Outcome outcome = accrue(premium, event.correlationId());
        if (outcome.problemCode() != null) {
            CommissionException exception = new CommissionException(premium.policyRef(), premium.product(),
                    outcome.intermediaryRef(), premium.eventId(), premium.amount(), premium.basis(),
                    premium.receiptRef(), premium.date(), outcome.problemCode(), outcome.problem());
            em.persist(exception);
            em.flush();
            exception.numbered();
        }
    }

    record Premium(String eventId, String policyRef, String product, BigDecimal amount, String basis,
            String receiptRef, LocalDate date) {
    }

    /** The line written, or why none was: {@code problemCode} null with no line means nothing was due (direct). */
    record Outcome(Commission line, String problemCode, String problem, String intermediaryRef) {
    }

    /** Accrues one premium; shared by the event and by retrying a commission exception. */
    Outcome accrue(Premium premium, String correlationId) {
        int mark = premium.eventId() == null ? -1 : premium.eventId().lastIndexOf(OVERRIDE_MARK);
        if (mark > 0) {
            return retryOverride(premium, mark, correlationId);
        }
        Optional<PolicyAssignment> assignment = em.createQuery("select a from PolicyAssignment a"
                        + " join fetch a.intermediary where a.policyRef = :ref order by a.effectiveFrom desc, a.id desc",
                        PolicyAssignment.class)
                .setParameter("ref", premium.policyRef())
                .getResultList()
                .stream()
                .filter(a -> a.inForceOn(premium.date()))
                .findFirst();
        if (assignment.isEmpty()) {
            String soldBy = soldThrough(premium.policyRef());
            return soldBy == null ? new Outcome(null, null, null, null)
                    : new Outcome(null, CommissionException.NO_ASSIGNMENT, "Sold through intermediary " + soldBy
                            + " but the policy was not assigned to any intermediary on " + premium.date(), soldBy);
        }
        Intermediary intermediary = assignment.get().getIntermediary();
        if (premium.product() == null) {
            return new Outcome(null, CommissionException.NO_RULE, "The premium names no product", intermediary.getRef());
        }
        // NS-12/NS-22: a receipt accrues commission once, whichever event carried it (a redelivery with a new event id,
        // a retry). The unique accrual key on the line is the database's guard for the same rule.
        if (premium.receiptRef() != null && receiptAccrued(premium.receiptRef(), premium.policyRef())) {
            return new Outcome(null, null, null, intermediary.getRef());
        }
        Agreement agreement = activeAgreement(em, intermediary, premium.date()).orElse(null);
        if (agreement != null && !agreement.covers(premium.product())) {
            return new Outcome(null, CommissionException.NOT_IN_AGREEMENT, "Agreement " + agreement.getRef() + " v"
                    + agreement.getVersion() + " of " + intermediary.getName() + " does not cover " + premium.product(),
                    intermediary.getRef());
        }
        // NS-21: a product not sold through intermediaries on the premium's date earns no commission unless a second
        // person approved the assignment as an exception.
        if (!assignment.get().isChannelException()) {
            ChannelEligibility.Result channel = eligibility.check(intermediary, premium.product(),
                    planOf(premium.policyRef()), premium.date());
            if (!channel.eligible()) {
                return new Outcome(null, CommissionException.CHANNEL_NOT_ELIGIBLE, channel.note(),
                        intermediary.getRef());
            }
        }
        Outcome split = splitAccrual(premium, correlationId);
        if (split != null) {
            return split;
        }
        Optional<CommissionRule> rule = ruleInForce(em, premium.product(), intermediary.getType(), premium.date());
        if (rule.isEmpty()) {
            return new Outcome(null, CommissionException.NO_RULE, "No commission rule for " + premium.product() + " and "
                    + intermediary.getType().toLowerCase() + "s in force on " + premium.date(), intermediary.getRef());
        }
        BigDecimal rate = Commission.INITIAL.equals(premium.basis()) ? rule.get().getInitialRatePercent()
                : rule.get().getRenewalRatePercent();
        // NS-SH06-002: a band for the intermediary's level, the policy's premium basis, its duration in force and the
        // agreement version, when one is configured, sets the rate instead of the base rule.
        CommissionBands.Band band = CommissionBands.find(em, premium.product(), intermediary, agreement,
                premium.policyRef(), premium.date());
        if (band != null) {
            rate = band.ratePercent();
        }
        BigDecimal amount = premium.amount().multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        String trace = (band == null ? "" : "band #" + band.id() + " (" + band.describe() + ") ")
                + rate.toPlainString() + "% " + premium.basis().toLowerCase() + " rate of rule #"
                + rule.get().getId() + " (" + premium.product() + ", " + intermediary.getType().toLowerCase()
                + ", from " + rule.get().getEffectiveFrom() + ") × collected premium " + com.nsurely.common.InsurerCurrency.code() + " "
                + premium.amount().toPlainString() + " on " + premium.date()
                + (premium.receiptRef() == null ? "" : " (receipt " + premium.receiptRef() + ")")
                + (agreement == null ? "" : " under " + agreement.getRef() + " v" + agreement.getVersion())
                + " = " + com.nsurely.common.InsurerCurrency.code() + " " + amount.toPlainString();
        Commission line = Commission.accrual(intermediary, premium.policyRef(), premium.product(), premium.eventId(),
                premium.amount(), rate, amount)
                .traced(premium.receiptRef(), rule.get().getId(), premium.basis(), trace, premium.date(),
                        agreement == null ? null : agreement.getRef());
        em.persist(line);
        em.flush();
        line.numbered();
        publish(Events.COMMISSION_ACCRUED, line, amount, correlationId);
        recordOverrides(overrideAccruals(intermediary, premium, premium.amount(), rate, premium.eventId(),
                correlationId), premium);
        return new Outcome(line, null, null, intermediary.getRef());
    }

    /** The intermediary code an AGENT or BROKER application named, for the policy issued from it. */
    private String soldThrough(String policyRef) {
        List<Object[]> rows = em.createQuery("select a.channel, a.intermediaryCode from InsurancePolicy p,"
                        + " InsuranceApplication a where p.ref = :ref and a.ref = p.applicationRef", Object[].class)
                .setParameter("ref", policyRef).getResultList();
        if (rows.isEmpty()) {
            return null;
        }
        Object channel = rows.get(0)[0];
        Object code = rows.get(0)[1];
        return code != null && !code.toString().isBlank() && ("AGENT".equals(channel) || "BROKER".equals(channel))
                ? code.toString() : null;
    }

    // ── overrides (NS-SH06-004) ──────────────────────────────────────────────────────────────────

    /** One ancestor's override: the line written, or why none was. */
    private record OverrideAttempt(String sourceEventId, Commission line, String problemCode, String problem,
            String intermediaryRef) {
    }

    private List<CommissionSplit> splitsInForce(Premium premium) {
        return em.createQuery("select s from CommissionSplit s where s.policyRef = :ref"
                        + " and s.effectiveFrom <= :day and (s.effectiveTo is null or s.effectiveTo >= :day) order by s.id",
                        CommissionSplit.class)
                .setParameter("ref", premium.policyRef()).setParameter("day", premium.date()).getResultList();
    }

    /**
     * NS-SH06-004: walks up from the intermediary that wrote the business, paying each ancestor that has an override
     * rule in force its own rate on the same premium. An override is additional entitlement, so the writer keeps its
     * full commission.
     *
     * <p>An ancestor with no rule at its tier earns nothing and is passed over in silence — a hierarchy that is
     * recorded for reporting does not thereby become payable. An ancestor that has a rule but cannot be paid under it
     * returns a problem instead, so commission that was due never disappears. Before each line the running total of
     * writing plus override rates is checked against the maximum permitted total; the first tier that would breach it
     * stops the walk, because paying the nearer tiers and dropping the further ones would be an arbitrary allocation.
     */
    private List<OverrideAttempt> overrideAccruals(Intermediary writer, Premium premium, BigDecimal basisAmount,
            BigDecimal writerRate, String sourcePrefix, String correlationId) {
        List<OverrideAttempt> attempts = new ArrayList<>();
        if (premium.product() == null) {
            return attempts;
        }
        BigDecimal combined = writerRate;
        Set<Long> visited = new java.util.HashSet<>();
        visited.add(writer.getId());
        Intermediary ancestor = writer.getParent();
        for (int tier = 1; tier <= MAX_TIERS && ancestor != null; tier++) {
            if (!visited.add(ancestor.getId())) {
                break;
            }
            Optional<CommissionOverrideRule> rule = overrideRuleInForce(em, premium.product(), ancestor.getType(),
                    tier, premium.date());
            if (rule.isEmpty()) {
                ancestor = ancestor.getParent();
                continue;
            }
            String source = sourcePrefix + OVERRIDE_MARK + tier;
            if (exists(source)) {
                combined = combined.add(rule.get().rateFor(premium.basis()));
                ancestor = ancestor.getParent();
                continue;
            }
            Agreement agreement = activeAgreement(em, ancestor, premium.date()).orElse(null);
            if (agreement != null && !agreement.covers(premium.product())) {
                attempts.add(new OverrideAttempt(source, null, CommissionException.NOT_IN_AGREEMENT, "Agreement "
                        + agreement.getRef() + " of " + ancestor.getName() + ", which earns a tier " + tier
                        + " override on this business, does not cover " + premium.product(), ancestor.getRef()));
                ancestor = ancestor.getParent();
                continue;
            }
            BigDecimal rate = rule.get().rateFor(premium.basis());
            BigDecimal wouldBe = combined.add(rate);
            if (wouldBe.compareTo(maxTotalRatePercent) > 0) {
                attempts.add(new OverrideAttempt(source, null, CommissionException.OVER_MAX_RATE, "Writing commission"
                        + " and overrides would come to " + wouldBe.toPlainString() + "%, above the "
                        + maxTotalRatePercent.toPlainString() + "% permitted for " + premium.product()
                        + ". The tier " + tier + " override to " + ancestor.getName() + " was not accrued.",
                        ancestor.getRef()));
                break;
            }
            combined = wouldBe;
            BigDecimal amount = basisAmount.multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            String trace = rate.toPlainString() + "% tier " + tier + " override of rule #" + rule.get().getId()
                    + " (" + premium.product() + ", " + ancestor.getType().toLowerCase() + ", from "
                    + rule.get().getEffectiveFrom() + ") on business written by " + writer.getName()
                    + " × " + com.nsurely.common.InsurerCurrency.code() + " " + basisAmount.toPlainString()
                    + " on " + premium.date()
                    + (premium.receiptRef() == null ? "" : " (receipt " + premium.receiptRef() + ")")
                    + (agreement == null ? "" : " under " + agreement.getRef() + " v" + agreement.getVersion())
                    + " = " + com.nsurely.common.InsurerCurrency.code() + " " + amount.toPlainString();
            Commission line = Commission.accrual(ancestor, premium.policyRef(), premium.product(), source,
                    basisAmount, rate, amount)
                    .traced(premium.receiptRef(), null, premium.basis(), trace, premium.date(),
                            agreement == null ? null : agreement.getRef());
            em.persist(line);
            em.flush();
            line.numbered();
            publish(Events.COMMISSION_ACCRUED, line, amount, correlationId);
            attempts.add(new OverrideAttempt(source, line, null, null, ancestor.getRef()));
            ancestor = ancestor.getParent();
        }
        return attempts;
    }

    /** Opens a commission exception for each override that was due and could not be paid, once per source id. */
    private void recordOverrides(List<OverrideAttempt> attempts, Premium premium) {
        for (OverrideAttempt attempt : attempts) {
            if (attempt.problemCode() == null || exceptionExists(attempt.sourceEventId())) {
                continue;
            }
            CommissionException exception = new CommissionException(premium.policyRef(), premium.product(),
                    attempt.intermediaryRef(), attempt.sourceEventId(), premium.amount(), premium.basis(),
                    premium.receiptRef(), premium.date(), attempt.problemCode(), attempt.problem());
            em.persist(exception);
            em.flush();
            exception.numbered();
        }
    }

    private boolean exceptionExists(String sourceEventId) {
        return !em.createQuery("select x.id from CommissionException x where x.sourceEventId = :id", Long.class)
                .setParameter("id", sourceEventId).setMaxResults(1).getResultList().isEmpty();
    }

    /**
     * Retrying an exception raised for an override. The source id carries the base event, the share of any split and
     * the tier, so the hierarchy walked is the one the override came from rather than the policy's current assignee,
     * and only the tier being retried is answered for.
     */
    private Outcome retryOverride(Premium premium, int mark, String correlationId) {
        String baseEventId = premium.eventId().substring(0, mark);
        Intermediary writer;
        int shareMark = baseEventId.lastIndexOf(SHARE_MARK);
        if (shareMark > 0) {
            List<CommissionSplit> splits = splitsInForce(premium);
            int index;
            try {
                index = Integer.parseInt(baseEventId.substring(shareMark + SHARE_MARK.length()));
            } catch (NumberFormatException ex) {
                index = -1;
            }
            if (index < 0 || index >= splits.size()) {
                return new Outcome(null, CommissionException.NO_ASSIGNMENT, "The split share this override was earned"
                        + " on is no longer in force on " + premium.date(), null);
            }
            writer = intermediaryByRef(splits.get(index).getIntermediaryRef());
            if (writer == null) {
                return new Outcome(null, CommissionException.NO_ASSIGNMENT, "Split names unknown intermediary "
                        + splits.get(index).getIntermediaryRef(), splits.get(index).getIntermediaryRef());
            }
        } else {
            Optional<PolicyAssignment> assignment = em.createQuery("select a from PolicyAssignment a"
                            + " join fetch a.intermediary where a.policyRef = :ref"
                            + " order by a.effectiveFrom desc, a.id desc", PolicyAssignment.class)
                    .setParameter("ref", premium.policyRef())
                    .getResultList()
                    .stream()
                    .filter(a -> a.inForceOn(premium.date()))
                    .findFirst();
            if (assignment.isEmpty()) {
                return new Outcome(null, CommissionException.NO_ASSIGNMENT, "The policy is not assigned to any"
                        + " intermediary on " + premium.date(), null);
            }
            writer = assignment.get().getIntermediary();
        }
        Optional<CommissionRule> rule = ruleInForce(em, premium.product(), writer.getType(), premium.date());
        if (rule.isEmpty()) {
            return new Outcome(null, CommissionException.NO_RULE, "No commission rule for " + premium.product()
                    + " and " + writer.getType().toLowerCase() + "s in force on " + premium.date(), writer.getRef());
        }
        BigDecimal writerRate = Commission.INITIAL.equals(premium.basis()) ? rule.get().getInitialRatePercent()
                : rule.get().getRenewalRatePercent();
        Premium base = new Premium(baseEventId, premium.policyRef(), premium.product(), premium.amount(),
                premium.basis(), premium.receiptRef(), premium.date());
        for (OverrideAttempt attempt : overrideAccruals(writer, base, premium.amount(), writerRate, baseEventId,
                correlationId)) {
            if (attempt.sourceEventId().equals(premium.eventId())) {
                return new Outcome(attempt.line(), attempt.problemCode(), attempt.problem(),
                        attempt.intermediaryRef());
            }
        }
        return new Outcome(null, null, null, writer.getRef());
    }

    private Intermediary intermediaryByRef(String ref) {
        return em.createQuery("select i from Intermediary i where i.ref = :ref", Intermediary.class)
                .setParameter("ref", ref).getResultStream().findFirst().orElse(null);
    }

    static Optional<CommissionOverrideRule> overrideRuleInForce(EntityManager em, String product, String type,
            int tier, LocalDate day) {
        return em.createQuery("select r from CommissionOverrideRule r where r.product = :product"
                        + " and r.intermediaryType = :type and r.tier = :tier and r.effectiveFrom <= :day"
                        + " order by r.effectiveFrom desc", CommissionOverrideRule.class)
                .setParameter("product", product)
                .setParameter("type", type)
                .setParameter("tier", tier)
                .setParameter("day", day)
                .setMaxResults(1)
                .getResultStream()
                .findFirst();
    }

    // ── clawbacks ────────────────────────────────────────────────────────────────────────────────

    /** AT-SH06-01: the returned receipt's own commission comes back, once. */
    private void returned(DomainEvent event) {
        String receiptRef = event.text("receiptRef");
        List<Commission> earned = receiptRef == null ? List.of() : em.createQuery("select c from Commission c"
                        + " join fetch c.intermediary where c.policyRef = :ref and c.kind = :accrual"
                        + " and c.receiptRef = :receipt"
                        + " and not exists (select r.id from Commission r where r.reverses = c)", Commission.class)
                .setParameter("ref", event.text("policyRef"))
                .setParameter("accrual", Commission.ACCRUAL)
                .setParameter("receipt", receiptRef)
                .getResultList();
        if (earned.isEmpty() && em.createQuery("select count(c) from Commission c where c.receiptRef = :receipt",
                Long.class).setParameter("receipt", receiptRef == null ? "" : receiptRef).getSingleResult() == 0) {
            // Commission accrued before receipts were recorded on lines: the latest open accrual on the policy.
            earned = em.createQuery("select c from Commission c join fetch c.intermediary where c.policyRef = :ref"
                            + " and c.kind = :accrual and c.receiptRef is null"
                            + " and not exists (select r.id from Commission r where r.reverses = c) order by c.id desc",
                            Commission.class)
                    .setParameter("ref", event.text("policyRef"))
                    .setParameter("accrual", Commission.ACCRUAL)
                    .setMaxResults(1)
                    .getResultList();
        }
        earned.forEach(original -> reverse(original, event));
    }

    private void clawBack(DomainEvent event) {
        open(event.text("policyRef")).forEach(original -> reverse(original, event));
    }

    /**
     * NS-SH06-005 lapse trigger: a policy that lapses within the clawback period of its first premium gives back the
     * initial commission (renewal commission is kept). The period is the agreement's, else the demo default.
     */
    private void lapsed(DomainEvent event) {
        LocalDate lapsedOn = date(event.text("terminatedOn"), com.nsurely.common.BusinessTime.dateOf(event.occurredAt()));
        for (Commission original : open(event.text("policyRef"))) {
            if (!Commission.INITIAL.equals(original.getBasis())) {
                continue;
            }
            int months = defaultClawbackMonths;
            if (original.getAgreementRef() != null) {
                months = em.createQuery("select a.clawbackMonths from Agreement a where a.ref = :ref", Integer.class)
                        .setParameter("ref", original.getAgreementRef()).getResultStream().findFirst()
                        .orElse(defaultClawbackMonths);
            }
            LocalDate earnedOn = original.getPremiumDate() != null ? original.getPremiumDate()
                    : original.getCreatedAt().toLocalDate();
            if (!lapsedOn.isAfter(earnedOn.plusMonths(months))) {
                reverse(original, event);
            }
        }
    }

    private List<Commission> open(String policyRef) {
        return em.createQuery("select c from Commission c join fetch c.intermediary"
                        + " where c.policyRef = :ref and c.kind = :accrual"
                        + " and not exists (select r.id from Commission r where r.reverses = c) order by c.id asc",
                        Commission.class)
                .setParameter("ref", policyRef)
                .setParameter("accrual", Commission.ACCRUAL)
                .getResultList();
    }

    private void reverse(Commission original, DomainEvent event) {
        Commission line = Commission.clawback(original, event.eventId());
        if (exists(line.getSourceEventId())) {
            return;
        }
        em.persist(line);
        em.flush();
        line.numbered();
        publish(Events.COMMISSION_REVERSED, line, original.getAmount(), event.correlationId());
    }

    private void publish(String type, Commission line, BigDecimal amount, String correlationId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("commissionRef", line.getRef());
        data.put("intermediaryRef", line.getIntermediary().getRef());
        data.put("policyRef", line.getPolicyRef());
        data.put("product", line.getProduct());
        data.put("amount", amount.toPlainString());
        if (line.getReceiptRef() != null) {
            data.put("receiptRef", line.getReceiptRef());
        }
        outbox.publish(type, line.getRef(), data, ACTOR, correlationId);
    }

    /**
     * NS-SH06-004: when the policy has a split in force, each share is its own accrual. Null when there is no split,
     * so the single assignee is paid as before.
     */
    private Outcome splitAccrual(Premium premium, String correlationId) {
        List<CommissionSplit> splits = splitsInForce(premium);
        if (splits.isEmpty()) {
            return null;
        }
        record Share(Intermediary intermediary, CommissionRule rule, BigDecimal percent) {
        }
        List<Share> shares = new ArrayList<>();
        for (CommissionSplit split : splits) {
            Intermediary payee = em.createQuery("select i from Intermediary i where i.ref = :ref", Intermediary.class)
                    .setParameter("ref", split.getIntermediaryRef()).getResultStream().findFirst().orElse(null);
            if (payee == null) {
                return new Outcome(null, CommissionException.NO_ASSIGNMENT, "Split names unknown intermediary "
                        + split.getIntermediaryRef(), split.getIntermediaryRef());
            }
            Agreement agreement = activeAgreement(em, payee, premium.date()).orElse(null);
            if (agreement != null && !agreement.covers(premium.product())) {
                return new Outcome(null, CommissionException.NOT_IN_AGREEMENT, "Agreement " + agreement.getRef()
                        + " of " + payee.getName() + " does not cover " + premium.product(), payee.getRef());
            }
            Optional<CommissionRule> rule = ruleInForce(em, premium.product(), payee.getType(), premium.date());
            if (rule.isEmpty()) {
                return new Outcome(null, CommissionException.NO_RULE, "No commission rule for " + premium.product()
                        + " and " + payee.getType().toLowerCase() + "s in force on " + premium.date(), payee.getRef());
            }
            shares.add(new Share(payee, rule.get(), split.getSharePercent()));
        }
        List<BigDecimal> portions = new ArrayList<>();
        for (Share share : shares) {
            BigDecimal rate = Commission.INITIAL.equals(premium.basis()) ? share.rule().getInitialRatePercent()
                    : share.rule().getRenewalRatePercent();
            BigDecimal full = premium.amount().multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            portions.add(full.multiply(share.percent()).divide(HUNDRED, 2, RoundingMode.HALF_UP));
        }
        Commission first = null;
        for (int i = 0; i < shares.size(); i++) {
            Share share = shares.get(i);
            BigDecimal rate = Commission.INITIAL.equals(premium.basis()) ? share.rule().getInitialRatePercent()
                    : share.rule().getRenewalRatePercent();
            String source = i == 0 ? premium.eventId() : premium.eventId() + "#S" + i;
            String trace = share.percent().toPlainString() + "% split of " + rate.toPlainString() + "% "
                    + premium.basis().toLowerCase() + " rate × premium " + premium.amount().toPlainString();
            Commission line = Commission.accrual(share.intermediary(), premium.policyRef(), premium.product(), source,
                    premium.amount(), rate, portions.get(i))
                    .traced(premium.receiptRef(), share.rule().getId(), premium.basis(), trace, premium.date(), null);
            em.persist(line);
            em.flush();
            line.numbered();
            publish(Events.COMMISSION_ACCRUED, line, portions.get(i), correlationId);
            BigDecimal shareOfPremium = premium.amount().multiply(share.percent())
                    .divide(HUNDRED, 2, RoundingMode.HALF_UP);
            recordOverrides(overrideAccruals(share.intermediary(), premium, shareOfPremium, rate,
                    premium.eventId() + SHARE_MARK + i, correlationId), premium);
            if (first == null) {
                first = line;
            }
        }
        return new Outcome(first, null, null, first.getIntermediary().getRef());
    }

    /** Whether a writer's accrual (one with a rule) already exists for the receipt on this policy. */
    private boolean receiptAccrued(String receiptRef, String policyRef) {
        return !em.createQuery("select c.id from Commission c where c.receiptRef = :receipt and c.policyRef = :policy"
                        + " and c.kind = :accrual and c.ruleId is not null", Long.class)
                .setParameter("receipt", receiptRef).setParameter("policy", policyRef)
                .setParameter("accrual", Commission.ACCRUAL).setMaxResults(1).getResultList().isEmpty();
    }

    private String planOf(String policyRef) {
        return em.createQuery("select p.tier from InsurancePolicy p where p.ref = :ref", String.class)
                .setParameter("ref", policyRef).getResultList().stream().filter(java.util.Objects::nonNull).findFirst()
                .orElse(null);
    }

    private boolean exists(String sourceEventId) {
        return !em.createQuery("select c.id from Commission c where c.sourceEventId = :source", Long.class)
                .setParameter("source", sourceEventId)
                .setMaxResults(1)
                .getResultList()
                .isEmpty();
    }

    /**
     * The rule in force on {@code day} (NS-12): the latest-starting rule that is active, or approved, released and
     * due. A pending, rejected or still-draft (awaiting release) rule is never used, so a proposal cannot change a rate
     * until a second person approved it and its product is on sale.
     */
    static Optional<CommissionRule> ruleInForce(EntityManager em, String product, String type, LocalDate day) {
        return em.createQuery("select r from CommissionRule r where r.product = :product and r.intermediaryType = :type"
                        + " and r.effectiveFrom <= :day and (r.status = :active or (r.status = :approved"
                        + " and r.awaitingRelease = false)) order by r.effectiveFrom desc, r.id desc",
                        CommissionRule.class)
                .setParameter("product", product)
                .setParameter("type", type)
                .setParameter("day", day)
                .setParameter("active", CommissionRule.ACTIVE)
                .setParameter("approved", CommissionRule.APPROVED)
                .setMaxResults(1)
                .getResultStream()
                .findFirst();
    }

    static Optional<Agreement> activeAgreement(EntityManager em, Intermediary intermediary, LocalDate day) {
        return em.createQuery("select a from Agreement a where a.intermediary = :i and a.status = :active"
                        + " and a.effectiveFrom <= :day order by a.version desc", Agreement.class)
                .setParameter("i", intermediary).setParameter("active", Agreement.ACTIVE).setParameter("day", day)
                .setMaxResults(1).getResultStream().findFirst();
    }

    private static LocalDate date(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank() || "null".equals(raw)) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            return fallback;
        }
    }
}
