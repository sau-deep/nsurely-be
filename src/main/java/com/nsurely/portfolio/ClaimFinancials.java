package com.nsurely.portfolio;

import com.nsurely.common.Money;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claim money that is not yet paid (SH05): the case reserve, the per-life and policy benefit limits, the evidence
 * checklist and related claims on the same policy.
 */
@Component
public class ClaimFinancials {

    /** Benefit limits and their use for one claim's covered life and policy. */
    public record Limits(String lifeKey, BigDecimal lifeLimit, BigDecimal lifeUsed, BigDecimal policyLimit,
            BigDecimal policyUsed) {

        BigDecimal lifeRemaining() {
            return lifeLimit.subtract(lifeUsed);
        }

        BigDecimal policyRemaining() {
            return policyLimit.subtract(policyUsed);
        }
    }

    /** Claims on the same policy within this many days of each other, for the same life, may be one event. */
    static final int DUPLICATE_WINDOW_DAYS = 7;

    private final EntityManager em;
    private final Outbox outbox;

    public ClaimFinancials(EntityManager em, Outbox outbox) {
        this.em = em;
        this.outbox = outbox;
    }

    // ── reserve ──────────────────────────────────────────────────────────────────────────────────

    /**
     * Moves the case reserve to {@code balance}, recording why (NS-SH05-003). NS-18: a reserve is never more than the
     * claim's cover on the event date, which is the most it can pay.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(InsuranceClaim claim, BigDecimal balance, String reason, String actor) {
        BigDecimal before = claim.getReserveAmount() == null ? BigDecimal.ZERO : claim.getReserveAmount();
        BigDecimal after = balance.setScale(2, java.math.RoundingMode.HALF_UP);
        if (claim.getAmount() != null && after.compareTo(claim.getAmount()) > 0) {
            throw new IllegalStateException("A case reserve of " + Money.display(after) + " on " + claim.getRef()
                    + " would be more than its cover of " + Money.display(claim.getAmount()) + ".");
        }
        if (before.compareTo(after) == 0) {
            return;
        }
        claim.setReserveAmount(after);
        em.persist(new ClaimLedgers.ReserveMovement(claim.getRef(), after.subtract(before), after, reason,
                actor == null ? WorkflowHistory.SYSTEM : actor));
    }

    public List<ClaimLedgers.ReserveMovement> movements(String claimRef) {
        return em.createQuery("select m from ClaimReserveMovement m where m.claimRef = :ref order by m.id",
                ClaimLedgers.ReserveMovement.class).setParameter("ref", claimRef).getResultList();
    }

    // ── limits ───────────────────────────────────────────────────────────────────────────────────

    public Limits limits(InsuranceClaim claim, InsurancePolicy policy) {
        String lifeKey = lifeKey(claim);
        Long lifeId = lifeId(claim);
        LocalDate event = date(claim.getEventDate());
        PolicyLifeCover claimed = null;
        BigDecimal livesTotal = BigDecimal.ZERO;
        for (PolicyLifeCover life : lives(policy)) {
            livesTotal = livesTotal.add(life.getCoverAmount() == null ? BigDecimal.ZERO : life.getCoverAmount());
            if (life.getId().equals(lifeId)) {
                claimed = life;
            }
        }
        // NS-18: the life's limit is its cover on the event date, the same amount the claim was set at.
        BigDecimal lifeLimit = coverOn(policy, claimed, event);
        BigDecimal policyLimit = sumAssuredOn(policy, event).max(livesTotal).max(lifeLimit);
        return new Limits(lifeKey, lifeLimit, used(policy.getRef(), lifeKey), policyLimit, used(policy.getRef(), null));
    }

    /**
     * NS-18: the benefit of the claim's insured life on the event date: the life it names, else the main insured.
     * A dependant's cover is its own covered-life amount. The main insured's cover is the issued covered-life
     * snapshot, or the policy's sum assured where there is no snapshot or a sum assured endorsement has changed it;
     * an endorsement applied after the event gives back the amount that stood on the event date.
     */
    public BigDecimal coverOn(InsuranceClaim claim, InsurancePolicy policy) {
        Long lifeId = lifeId(claim);
        PolicyLifeCover life = lifeId == null ? null : em.find(PolicyLifeCover.class, lifeId);
        return coverOn(policy, life, date(claim.getEventDate()));
    }

    BigDecimal coverOn(InsurancePolicy policy, PolicyLifeCover life, LocalDate event) {
        boolean main = life == null || life.getRelationship() == null || life.getRelationship().isSelfRelationship();
        boolean ownCover = life != null && life.getCoverAmount() != null && life.getCoverAmount().signum() > 0;
        if (!main) {
            return ownCover ? life.getCoverAmount() : sumAssuredOn(policy, event);
        }
        BigDecimal before = event == null ? null : endorsedAfter(policy, event);
        if (before != null) {
            return before;
        }
        return ownCover && !sumAssuredEndorsed(policy) ? life.getCoverAmount() : policy.getAmount();
    }

    /**
     * NS-18: where the policy's sum assured and its main insured's covered-life cover differ with no endorsement to
     * explain it, the contract carries two amounts. Returns {policy amount, life cover}, or null when they agree.
     * Shown on the claim and in the cover reconciliation report; the contract itself is never rewritten.
     */
    public BigDecimal[] mainLifeMismatch(InsurancePolicy policy) {
        if (policy.getAmount() == null || sumAssuredEndorsed(policy)) {
            return null;
        }
        for (PolicyLifeCover life : lives(policy)) {
            if (life.getRelationship() != null && life.getRelationship().isSelfRelationship()) {
                return life.getCoverAmount() == null || life.getCoverAmount().signum() <= 0
                        || life.getCoverAmount().compareTo(policy.getAmount()) == 0 ? null
                        : new BigDecimal[] {policy.getAmount(), life.getCoverAmount()};
            }
        }
        return null;
    }

    /** The sum assured before the earliest applied sum assured change dated after {@code event}, or null. */
    private BigDecimal endorsedAfter(InsurancePolicy policy, LocalDate event) {
        @SuppressWarnings("unchecked")
        List<Object> before = em.createNativeQuery("select old_sum_assured from pol_endorsement where policy_ref = ?1"
                        + " and applied_at is not null and old_sum_assured is not null and new_sum_assured is not null"
                        + " and effective_date > ?2 order by effective_date, id")
                .setParameter(1, policy.getRef()).setParameter(2, event).setMaxResults(1).getResultList();
        return before.isEmpty() || before.get(0) == null ? null : new BigDecimal(before.get(0).toString());
    }

    /** Whether an applied sum assured change has moved the policy's amount away from its issued snapshot. */
    private boolean sumAssuredEndorsed(InsurancePolicy policy) {
        return !em.createNativeQuery("select id from pol_endorsement where policy_ref = ?1 and applied_at is not null"
                        + " and old_sum_assured is not null and new_sum_assured is not null")
                .setParameter(1, policy.getRef()).setMaxResults(1).getResultList().isEmpty();
    }

    /**
     * Reserves {@code amount} against the claim's life and policy limits (NS-SH05-005, AT-SH05-02). The policy row
     * is locked first, so two approvals on one policy run one after the other and cannot both use the same room.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveLimit(InsuranceClaim claim, InsurancePolicy policy, BigDecimal amount, String actor) {
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        Limits limits = limits(claim, policy);
        if (amount.compareTo(limits.lifeRemaining()) > 0) {
            throw new IllegalArgumentException("A payout of " + Money.display(amount) + " is more than the "
                    + Money.display(limits.lifeRemaining()) + " left of " + nameOf(claim) + "'s benefit limit.");
        }
        if (amount.compareTo(limits.policyRemaining()) > 0) {
            throw new IllegalArgumentException("A payout of " + Money.display(amount) + " is more than the "
                    + Money.display(limits.policyRemaining()) + " left of policy " + policy.getRef() + "'s limit.");
        }
        em.persist(new ClaimLedgers.LimitEntry(policy.getRef(), limits.lifeKey(), claim.getRef(),
                ClaimLedgers.LimitEntry.RESERVED, amount, actor == null ? WorkflowHistory.SYSTEM : actor));
    }

    /** What the claim still holds reserved against its limits (reserved minus released). */
    public BigDecimal reservedLimit(String claimRef) {
        BigDecimal reserved = BigDecimal.ZERO;
        for (ClaimLedgers.LimitEntry e : entries(claimRef)) {
            reserved = ClaimLedgers.LimitEntry.RESERVED.equals(e.getEntry()) ? reserved.add(e.getAmount())
                    : ClaimLedgers.LimitEntry.RELEASED.equals(e.getEntry()) ? reserved.subtract(e.getAmount()) : reserved;
        }
        return reserved;
    }

    /** Gives back a reservation that will not be paid (an approval set aside on reopening, NS-SH05-005). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseLimit(InsuranceClaim claim, String actor) {
        BigDecimal reserved = reservedLimit(claim.getRef());
        if (reserved.signum() > 0) {
            em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                    ClaimLedgers.LimitEntry.RELEASED, reserved, actor == null ? WorkflowHistory.SYSTEM : actor));
        }
    }

    /** The settled payout uses the limit for good: the reservation is released and the paid amount consumed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void consume(InsuranceClaim claim, String actor) {
        BigDecimal reserved = BigDecimal.ZERO;
        for (ClaimLedgers.LimitEntry e : entries(claim.getRef())) {
            reserved = ClaimLedgers.LimitEntry.RESERVED.equals(e.getEntry()) ? reserved.add(e.getAmount())
                    : ClaimLedgers.LimitEntry.RELEASED.equals(e.getEntry()) ? reserved.subtract(e.getAmount()) : reserved;
        }
        String who = actor == null ? WorkflowHistory.SYSTEM : actor;
        if (reserved.signum() > 0) {
            em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                    ClaimLedgers.LimitEntry.RELEASED, reserved, who));
        }
        em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                ClaimLedgers.LimitEntry.CONSUMED, claim.getPayoutAmount(), who));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("claimRef", claim.getRef());
        data.put("policyRef", claim.getPolicyRef());
        data.put("lifeKey", lifeKey(claim));
        data.put("amount", claim.getPayoutAmount().toPlainString());
        outbox.publish(Events.BENEFIT_LIMIT_CONSUMED, claim.getPolicyRef(), data, who);
    }

    /**
     * A settled payout came back (§09, NS-SH05-005): the consumption is reversed by a corrective entry that names the
     * returned instruction, and the amount is reserved again, because the benefit is still owed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reverseConsumption(InsuranceClaim claim, String instructionRef, String actor) {
        String who = actor == null ? WorkflowHistory.SYSTEM : actor;
        BigDecimal consumed = BigDecimal.ZERO;
        for (ClaimLedgers.LimitEntry e : entries(claim.getRef())) {
            consumed = ClaimLedgers.LimitEntry.CONSUMED.equals(e.getEntry()) ? consumed.add(e.getAmount())
                    : ClaimLedgers.LimitEntry.REVERSED.equals(e.getEntry()) ? consumed.subtract(e.getAmount()) : consumed;
        }
        if (consumed.signum() <= 0) {
            return;
        }
        em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                ClaimLedgers.LimitEntry.REVERSED, consumed, who));
        em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                ClaimLedgers.LimitEntry.RESERVED, consumed, who));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("claimRef", claim.getRef());
        data.put("policyRef", claim.getPolicyRef());
        data.put("lifeKey", lifeKey(claim));
        data.put("amount", consumed.negate().toPlainString());
        data.put("reversalOf", instructionRef);
        outbox.publish(Events.BENEFIT_LIMIT_CONSUMED, claim.getPolicyRef(), data, who);
    }

    // ── the benefit calculation (NS-SH03-004, NS-SH05-002) ───────────────────────────────────────

    /** One step of a claim's benefit calculation: a signed amount and why. */
    public record CalcLine(String label, BigDecimal amount, String reason) {
    }

    /**
     * What a claim is eligible for, separate from the decision on it: the sum assured in force on the event date,
     * less deductions (premiums that fell due on or before the event and were unpaid), capped by what is left of the
     * life and policy limits. {@code exclusions} are the underwriting terms on the policy the approver must consider.
     */
    public record Calculation(LocalDate eventDate, BigDecimal sumAssured, String sumAssuredBasis, List<CalcLine> lines,
            BigDecimal deductions, BigDecimal eligible, BigDecimal limitRemaining, BigDecimal mostPayable,
            String exclusions, String version) {
    }

    /** Version of the claim calculation rules; stored with every decision's trace. */
    static final String CALCULATION_VERSION = "claim-calc-1 (demo default: outstanding premium deducted, D06/D07)";

    public Calculation calculation(InsuranceClaim claim, InsurancePolicy policy) {
        LocalDate event = date(claim.getEventDate());
        List<CalcLine> lines = new ArrayList<>();
        BigDecimal sumAssured = claim.getAmount() == null ? BigDecimal.ZERO : claim.getAmount();
        String basis = claim.getCoveredLifeId() != null ? "Cover of " + nameOf(claim) + " on the policy"
                : "Cover of the main insured in force on " + event;
        lines.add(new CalcLine("Sum assured on the event date", sumAssured, basis));
        BigDecimal[] mismatch = mainLifeMismatch(policy);
        if (mismatch != null) {
            // NS-18: shown, not resolved here: the insured life's cover applies and the contract is not changed.
            lines.add(new CalcLine("Cover mismatch", BigDecimal.ZERO, policy.getRef() + " shows a sum assured of "
                    + Money.display(mismatch[0]) + " but its main insured is covered for " + Money.display(mismatch[1])
                    + "; the insured life's cover applies. Listed in the cover reconciliation report."));
        }
        BigDecimal deductions = BigDecimal.ZERO;
        if (event != null && policy.getNextPremiumDue() != null && !policy.getNextPremiumDue().isAfter(event)
                && policy.getPremium() != null && policy.getPremium().signum() > 0) {
            int months = switch (policy.getPremiumFrequency() == null ? "Monthly" : policy.getPremiumFrequency()) {
                case "Annually", "Annual", "Yearly" -> 12;
                case "Quarterly" -> 3;
                case "Semi-annually", "Half-yearly" -> 6;
                default -> 1;
            };
            int unpaid = 0;
            LocalDate due = policy.getNextPremiumDue();
            while (!due.isAfter(event) && unpaid < 24) {
                unpaid++;
                due = due.plusMonths(months);
            }
            deductions = policy.getPremium().multiply(BigDecimal.valueOf(unpaid));
            lines.add(new CalcLine("Outstanding premium", deductions.negate(), unpaid + " premium(s) of "
                    + Money.display(policy.getPremium()) + " due from " + policy.getNextPremiumDue()
                    + " on or before the event and unpaid (deducted: demo rule)"));
        }
        BigDecimal eligible = sumAssured.subtract(deductions).max(BigDecimal.ZERO).setScale(2, java.math.RoundingMode.HALF_UP);
        lines.add(new CalcLine("Eligible amount", eligible, "Sum assured less deductions"));
        Limits limits = limits(claim, policy);
        BigDecimal held = reservedLimit(claim.getRef());
        BigDecimal remaining = limits.lifeRemaining().min(limits.policyRemaining()).add(held);
        BigDecimal most = eligible.min(remaining.max(BigDecimal.ZERO));
        if (most.compareTo(eligible) < 0) {
            lines.add(new CalcLine("Limit cap", most.subtract(eligible), "Only " + Money.display(remaining)
                    + " is left of the life and policy benefit limits"));
        }
        String exclusions = policy.getUwTerms() == null || policy.getUwTerms().isBlank() ? null : policy.getUwTerms();
        return new Calculation(event, sumAssured, basis, lines, deductions, eligible, remaining, most, exclusions,
                CALCULATION_VERSION);
    }

    /**
     * The sum assured in force on the event date (NS-SH05-002): the policy's amount as it stands, unless an applied
     * endorsement changed it after the event, in which case the earliest such change's previous amount applies.
     */
    public BigDecimal sumAssuredOn(InsurancePolicy policy, LocalDate event) {
        if (event == null) {
            return policy.getAmount();
        }
        @SuppressWarnings("unchecked")
        List<BigDecimal> before = em.createNativeQuery("select old_sum_assured from pol_endorsement where policy_ref = ?1"
                        + " and applied_at is not null and old_sum_assured is not null and new_sum_assured is not null"
                        + " and effective_date > ?2 order by effective_date, id")
                .setParameter(1, policy.getRef()).setParameter(2, event).setMaxResults(1).getResultList();
        return before.isEmpty() || before.get(0) == null ? policy.getAmount()
                : new BigDecimal(before.get(0).toString());
    }

    /** Limit entries of a claim, oldest first, for its ledger view. */
    public List<ClaimLedgers.LimitEntry> limitEntries(String claimRef) {
        return entries(claimRef);
    }

    // ── evidence and related claims ──────────────────────────────────────────────────────────────

    /** The claim type's evidence checklist, each item marked received when a current document of that type is on file. */
    public List<PortfolioViews.EvidenceItem> evidence(InsuranceClaim claim) {
        List<String> received = claim.getId() == null ? List.of() : em.createQuery(
                        "select d.documentType from ClaimDocument d where d.claimId = :id and d.status <> 'SUPERSEDED'",
                        String.class)
                .setParameter("id", claim.getId()).getResultList();
        List<PortfolioViews.EvidenceItem> items = new ArrayList<>();
        for (ClaimLedgers.EvidenceRequirement r : em.createQuery("select r from ClaimEvidenceRequirement r"
                        + " where r.claimType = :type and (r.product is null or r.product = :product)"
                        + " order by r.displayOrder", ClaimLedgers.EvidenceRequirement.class)
                .setParameter("type", claim.getClaimType()).setParameter("product", claim.getProduct())
                .getResultList()) {
            items.add(new PortfolioViews.EvidenceItem(r.getDocumentType(), r.isMandatory(),
                    received.contains(r.getDocumentType())));
        }
        return items;
    }

    public List<String> missingMandatory(InsuranceClaim claim) {
        return evidence(claim).stream().filter(i -> i.mandatory() && !i.received())
                .map(PortfolioViews.EvidenceItem::documentType).toList();
    }

    /** Other claims on the policy; one for the same life within a week of this event may be the same event. */
    public List<PortfolioViews.RelatedClaim> related(InsuranceClaim claim) {
        if (claim.getPolicyRef() == null) {
            return List.of();
        }
        LocalDate event = date(claim.getEventDate());
        List<PortfolioViews.RelatedClaim> related = new ArrayList<>();
        for (InsuranceClaim other : em.createQuery("select c from InsuranceClaim c where c.policyRef = :policy"
                        + " and c.ref <> :ref order by c.id", InsuranceClaim.class)
                .setParameter("policy", claim.getPolicyRef()).setParameter("ref", claim.getRef()).getResultList()) {
            LocalDate otherEvent = date(other.getEventDate());
            boolean sameLife = lifeKey(other).equals(lifeKey(claim));
            boolean close = event != null && otherEvent != null
                    && Math.abs(ChronoUnit.DAYS.between(event, otherEvent)) <= DUPLICATE_WINDOW_DAYS;
            ClaimLedgers.Link link = link(claim.getRef(), other.getRef());
            // A person's link decides: same event stays flagged, a confirmed separate benefit is not a duplicate.
            boolean possible = link == null ? sameLife && close : ClaimLedgers.Link.SAME_EVENT.equals(link.getType());
            related.add(new PortfolioViews.RelatedClaim(other.getRef(), other.getStatus(), other.getEventDate(),
                    nameOf(other), other.getClaimType(), possible, link == null ? null : link.getType(),
                    link == null ? null : link.getNote(), link == null ? null : link.getLinkedBy()));
        }
        return related;
    }

    /** The link between two claims, whichever way it was recorded. */
    ClaimLedgers.Link link(String claimRef, String otherRef) {
        return em.createQuery("select l from ClaimLink l where (l.claimRef = :a and l.relatedRef = :b)"
                        + " or (l.claimRef = :b and l.relatedRef = :a) order by l.id desc", ClaimLedgers.Link.class)
                .setParameter("a", claimRef).setParameter("b", otherRef).setMaxResults(1).getResultStream()
                .findFirst().orElse(null);
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    List<PolicyLifeCover> lives(InsurancePolicy policy) {
        return em.createQuery("select l from PolicyLifeCover l where l.policy = :policy order by l.displayOrder",
                PolicyLifeCover.class).setParameter("policy", policy).getResultList();
    }

    /**
     * The person a claim is for, keyed by person rather than by how the claim named them (NS-IL04-004, NS-SH05-005):
     * a claim that names no life is for the main insured, which is the same counter as a claim naming them. Only a
     * policy with no covered-life rows uses "PRINCIPAL".
     */
    String lifeKey(InsuranceClaim claim) {
        Long life = lifeId(claim);
        if (life == null) {
            return "PRINCIPAL";
        }
        // NS-IL04-004, AT-IL04-02: a person removed and added again continues their first row's counter, so
        // re-enrolment never resets what they have already used.
        PolicyLifeCover row = em.find(PolicyLifeCover.class, life);
        return "LIFE-" + (row == null ? life : row.getPersonId());
    }

    /** The covered-life row a claim is for: the one it names, else the policy's main insured life, if any. */
    private Long lifeId(InsuranceClaim claim) {
        if (claim.getCoveredLifeId() != null || claim.getPolicyRef() == null) {
            return claim.getCoveredLifeId();
        }
        return em.createQuery("select l.id from PolicyLifeCover l where l.policy.ref = :ref"
                        + " and l.relationship.selfRelationship = true order by l.id", Long.class)
                .setParameter("ref", claim.getPolicyRef()).setMaxResults(1).getResultStream().findFirst().orElse(null);
    }

    private static String nameOf(InsuranceClaim claim) {
        return claim.getCoveredLifeName() == null ? claim.getCustomerName() : claim.getCoveredLifeName();
    }

    private List<ClaimLedgers.LimitEntry> entries(String claimRef) {
        return em.createQuery("select e from ClaimLimitEntry e where e.claimRef = :ref order by e.id",
                ClaimLedgers.LimitEntry.class).setParameter("ref", claimRef).getResultList();
    }

    private BigDecimal used(String policyRef, String lifeKey) {
        BigDecimal total = BigDecimal.ZERO;
        for (Object[] row : em.createQuery("select e.entry, sum(e.amount) from ClaimLimitEntry e"
                        + " where e.policyRef = :policy and (:life is null or e.lifeKey = :life) group by e.entry",
                        Object[].class)
                .setParameter("policy", policyRef).setParameter("life", lifeKey).getResultList()) {
            BigDecimal sum = (BigDecimal) row[1];
            total = ClaimLedgers.LimitEntry.RELEASED.equals(row[0]) || ClaimLedgers.LimitEntry.REVERSED.equals(row[0])
                    ? total.subtract(sum) : total.add(sum);
        }
        return total;
    }

    private static LocalDate date(String value) {
        try {
            return value == null || value.isBlank() ? null : LocalDate.parse(value.trim());
        } catch (java.time.format.DateTimeParseException ex) {
            return null;
        }
    }
}
