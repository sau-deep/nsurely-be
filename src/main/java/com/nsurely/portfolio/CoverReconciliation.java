package com.nsurely.portfolio;

import com.nsurely.common.Money;
import com.nsurely.rating.RateTable;
import com.nsurely.rating.RateTableVersion;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-16/17/18 cover reconciliation (read-only). Lists every place where the plan on sale, the accepted quote, the
 * issued policy, its covered-life snapshot, a claim's reserve or the underwriting route disagree, so each can be put
 * right by its own controlled process (a re-quote, an endorsement, a reopened case, a reserve change). Nothing here
 * changes a record: an issued contract is never rewritten silently.
 */
@Service
public class CoverReconciliation {

    /** One disagreement: what kind, the record it is on, what was expected and found, and who acts on it. */
    public record Item(String kind, String ref, String related, String product, String detail, String expected,
            String actual, String action) {
    }

    public record Report(LocalDateTime generatedAt, LocalDate businessDate, Map<String, Integer> counts,
            List<Item> items, String note) {
    }

    public static final String PLAN_RATES = "PLAN_RATE_COVER";
    public static final String POLICY_LIFE = "POLICY_LIFE_COVER";
    public static final String POLICY_QUOTE = "POLICY_QUOTE";
    public static final String CLAIM_RESERVE = "CLAIM_RESERVE_ABOVE_PAYABLE";
    public static final String MANUAL_REVIEW = "MANUAL_REVIEW_ACCEPTED_BY_RULES";

    private static final Set<String> CLAIM_CLOSED = Set.of("Closed", "Rejected", "Paid", "Withdrawn");

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final ClaimFinancials claims;
    private final PlanChangeControl plans;
    private final UnderwritingApproach approaches;

    public CoverReconciliation(EntityManager em, PlatformSecurityContext security, ClaimFinancials claims,
            PlanChangeControl plans, UnderwritingApproach approaches) {
        this.em = em;
        this.security = security;
        this.claims = claims;
        this.plans = plans;
        this.approaches = approaches;
    }

    @Transactional(readOnly = true)
    public Report report() {
        security.authenticatedUser().validateHasPermissionTo("READ_POLICY");
        List<Item> items = new ArrayList<>();
        planRates(items);
        policies(items);
        reserves(items);
        manualReview(items);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String kind : List.of(PLAN_RATES, POLICY_LIFE, POLICY_QUOTE, CLAIM_RESERVE, MANUAL_REVIEW)) {
            counts.put(kind, (int) items.stream().filter(i -> kind.equals(i.kind())).count());
        }
        return new Report(LocalDateTime.now(), com.nsurely.common.BusinessTime.today(), counts, items,
                "Read-only. Each item is corrected through its own process (re-quote, endorsement, underwriting"
                        + " reopen, reserve change); no contract is changed by this report.");
    }

    /** Plans on sale whose published rates price the main insured for another cover than the plan's. */
    private void planRates(List<Item> items) {
        for (CoverTier tier : em.createQuery("select t from CoverTier t where t.active = true order by t.id",
                CoverTier.class).getResultList()) {
            Optional<RateTable> table = plans.rateTableFor(tier);
            Optional<RateTableVersion> live = table.flatMap(t -> em.createQuery("select v from RateTableVersion v"
                            + " where v.rateTable = :t and v.status = :published order by v.versionNo desc",
                            RateTableVersion.class).setParameter("t", t)
                    .setParameter("published", RateTableVersion.PUBLISHED).setMaxResults(1).getResultStream().findFirst());
            if (live.isEmpty()) {
                continue;
            }
            List<BigDecimal> basis = plans.coverBasis(live.get());
            if (!PlanChangeControl.pricedFor(basis, tier.getCoverAmount())) {
                items.add(new Item(PLAN_RATES, table.get().getRef(), live.get().getLabel(), tier.getProduct().getName(),
                        tier.getProduct().getName() + " " + tier.getName() + " is on sale for "
                                + Money.display(Money.of(tier.getCoverAmount())) + " but " + live.get().getLabel()
                                + " prices the main insured for " + PlanChangeControl.basisText(basis)
                                + ". New quotes on the plan are refused until they agree.",
                        Money.display(Money.of(tier.getCoverAmount())), PlanChangeControl.basisText(basis),
                        "Product: release a configuration or rate version that agrees"));
            }
        }
    }

    /**
     * Issued policies still in force (or awaiting their first premium) whose snapshot disagrees with its covered life
     * or with the accepted quote. An ended contract (expired, cancelled, lapsed, claimed, terminated) cannot be
     * corrected by endorsement, so it is not listed.
     */
    private void policies(List<Item> items) {
        java.util.Set<String> open = new java.util.HashSet<>(PolicyWorkflow.IN_FORCE);
        open.add(PolicyWorkflow.PENDING_PAYMENT);
        for (InsurancePolicy policy : em.createQuery("select p from InsurancePolicy p where p.status in :open"
                + " order by p.id", InsurancePolicy.class).setParameter("open", open).getResultList()) {
            BigDecimal[] mismatch = claims.mainLifeMismatch(policy);
            if (mismatch != null) {
                items.add(new Item(POLICY_LIFE, policy.getRef(), policy.getQuoteRef(), policy.getProduct(),
                        policy.getRef() + " shows a sum assured of " + Money.display(mismatch[0])
                                + " but its main insured is covered for " + Money.display(mismatch[1])
                                + ". Claims pay the insured life's cover.",
                        Money.display(mismatch[0]), Money.display(mismatch[1]),
                        "Servicing: correct by endorsement with underwriting and approval"));
            }
            if (policy.getQuoteRef() == null || policy.getQuoteVersion() == null) {
                continue;
            }
            Quote quote = em.createQuery("select q from Quote q where q.ref = :ref and q.versionNo = :v", Quote.class)
                    .setParameter("ref", policy.getQuoteRef()).setParameter("v", policy.getQuoteVersion())
                    .getResultStream().findFirst().orElse(null);
            if (quote == null || endorsed(policy.getRef())) {
                continue;
            }
            boolean amount = policy.getAmount() != null && policy.getAmount().compareTo(quote.getSumAssured()) != 0;
            boolean premium = (policy.getUwTerms() == null || policy.getUwTerms().isBlank())
                    && policy.getPremium() != null && policy.getPremium().compareTo(quote.getPremium()) != 0;
            if (amount || premium) {
                items.add(new Item(POLICY_QUOTE, policy.getRef(), quote.getRef() + " v" + quote.getVersionNo(),
                        policy.getProduct(), policy.getRef() + " does not carry the accepted quote's "
                                + (amount && premium ? "cover and premium" : amount ? "cover" : "premium") + ".",
                        Money.display(quote.getSumAssured()) + " at " + Money.display(quote.getPremium()),
                        Money.display(policy.getAmount()) + " at " + Money.display(policy.getPremium()),
                        "New business: review the issue against the quote"));
            }
        }
    }

    /** Open claims whose case reserve is more than they can pay. */
    private void reserves(List<Item> items) {
        for (InsuranceClaim claim : em.createQuery("select c from InsuranceClaim c where c.reserveAmount > 0"
                + " order by c.id", InsuranceClaim.class).getResultList()) {
            if (CLAIM_CLOSED.contains(claim.getStatus()) || claim.getPolicyRef() == null) {
                continue;
            }
            InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref",
                    InsurancePolicy.class).setParameter("ref", claim.getPolicyRef()).getResultStream().findFirst()
                    .orElse(null);
            if (policy == null) {
                continue;
            }
            BigDecimal payable = claims.calculation(claim, policy).mostPayable();
            BigDecimal reserve = claim.getReserveAmount();
            BigDecimal cover = claims.coverOn(claim, policy);
            boolean amountAbove = claim.getAmount() != null && claim.getAmount().compareTo(cover) > 0
                    && !claim.getClaimType().toLowerCase(java.util.Locale.ROOT).startsWith("accidental");
            if (reserve.compareTo(payable) > 0 || amountAbove) {
                items.add(new Item(CLAIM_RESERVE, claim.getRef(), policy.getRef(), claim.getProduct(),
                        claim.getRef() + " holds a reserve of " + Money.display(reserve) + " against cover of "
                                + Money.display(claim.getAmount()) + "; the insured life's cover on the event date is "
                                + Money.display(cover) + " and the most payable is " + Money.display(payable) + ".",
                        "Reserve at most " + Money.display(payable), Money.display(reserve),
                        "Claims: adjust the reserve with a reason"));
            }
        }
    }

    /** Underwriting cases the rules accepted on a plan that is set to manual review. */
    private void manualReview(List<Item> items) {
        for (Object row : em.createNativeQuery("select c.record_ref, c.application_ref, c.product, a.tier, a.status,"
                + " c.decided_at from uw_case c join ins_application a on a.record_ref = c.application_ref"
                + " where c.decided_by = 'rules' order by c.id").getResultList()) {
            Object[] r = (Object[]) row;
            String product = (String) r[2];
            Optional<UnderwritingApproach.Approach> approach = approaches.of(product, (String) r[3]);
            if (approach.isEmpty() || !approach.get().manualReview()) {
                continue;
            }
            boolean issued = "Issued".equals(r[4]);
            items.add(new Item(MANUAL_REVIEW, (String) r[1], (String) r[0], product, r[1] + " was accepted by the"
                            + " rules on " + r[5] + " although " + approach.get().label() + " sets manual review."
                            + (issued ? " It was issued before the approach was enforced."
                            : " Issue is refused until an underwriter decides it."),
                    "Underwriter decision", "Accepted by rules",
                    issued ? "Underwriting: review the issued policy's risk" : "Underwriting: reopen and decide the case"));
        }
    }

    private boolean endorsed(String policyRef) {
        return !em.createNativeQuery("select id from pol_endorsement where policy_ref = ?1 and applied_at is not null")
                .setParameter(1, policyRef).setMaxResults(1).getResultList().isEmpty();
    }
}
