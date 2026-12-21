package com.nsurely.portfolio;

import com.nsurely.common.exception.NotFoundException;
import com.nsurely.common.lifecycle.Lifecycle;
import com.nsurely.controls.ControlKey;
import com.nsurely.controls.ControlService;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Policy lifecycle, as on the demo server (policy_management/tasks.py, api.py create_pending_policy / pay_policy,
 * nsurely_integrations/payments.activate_policy):
 *
 * <pre>
 *   buy ─▶ PENDING PAYMENT ──paid──▶ ACTIVE ──premium overdue (daily)──▶ GRACE ──grace ends unpaid──▶ ACTIVE - NO COVER
 *               │      └──payment window passes (hourly, or on a payment attempt)──▶ EXPIRED     paid ◀─┘   │ 3 months
 *               └──cancel (with a reason)──▶ CANCELLED        premium collected: cover resumes ◀─┘      ▼
 *                                                                                                     LAPSED
 *   ACTIVE / GRACE / ACTIVE - NO COVER ──written request (cooling-off flagged within 30 days)──▶ CANCELLED
 *   ACTIVE / GRACE ──death claim on the principal paid, no spouse covered (TC-24)──▶ CLAIMED   (spec 10 §1.3)
 * </pre>
 *
 * Grace is in cover (§09-POLICY: grace need not mean cover has ceased). A premium paid on an ACTIVE or GRACE policy
 * moves its next due date and grace period on. Only this class writes a policy's status once it exists, and every
 * write goes through {@link #LIFECYCLE}.
 */
@Service
public class PolicyWorkflow {

    private com.nsurely.reinsurance.FacultativeGate facultative;
    private CoverEpisodes coverEpisodes;

    @org.springframework.beans.factory.annotation.Autowired
    void facultativeGate(@org.springframework.context.annotation.Lazy com.nsurely.reinsurance.FacultativeGate facultative) {
        this.facultative = facultative;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void coverEpisodes(CoverEpisodes coverEpisodes) {
        this.coverEpisodes = coverEpisodes;
    }

    public static final String PENDING_PAYMENT = "Pending Payment";
    public static final String ACTIVE = "Active";
    /** §09-POLICY: the premium is overdue and the grace period has not ended; cover continues. */
    public static final String GRACE = "Grace";
    public static final String EXPIRED = "Expired";
    public static final String CANCELLED = "Cancelled";
    public static final String LAPSED = "Lapsed";
    /** Spec 10 W-5 / Tap Cover TC-18: in force for 3 months after cover ends, no cover, revivable without new
     *  waiting periods. */
    public static final String ACTIVE_NO_COVER = "Active - No Cover";
    /** Spec 10 W-7: terminated by a paid claim (TC-24). */
    public static final String CLAIMED = "Claimed";
    /** A premium arrived while cover was off, on a product whose rules need the reinstatement approved (NS-IL03-004). */
    public static final String REINSTATEMENT_PENDING = "Reinstatement Pending";
    public static final String TERMINATED = "Terminated";

    /** The policy covers its lives today: Active, or in grace with the premium overdue. */
    public static final Set<String> IN_COVER = Set.of(ACTIVE, GRACE);
    /** In force, with or without cover: the contract has not ended and has been paid for at least once. */
    public static final Set<String> IN_FORCE = Set.of(ACTIVE, GRACE, ACTIVE_NO_COVER, REINSTATEMENT_PENDING);

    /** The policy state machine (§09-POLICY). Each command checks its own authority before it moves the policy. */
    public static final Lifecycle LIFECYCLE = Lifecycle.of("Policy")
            .initial(PENDING_PAYMENT, ACTIVE)
            .move("first-premium", ACTIVE, PENDING_PAYMENT)
            .move("payment-window-passed", EXPIRED, PENDING_PAYMENT)
            .move("premium-overdue", GRACE, ACTIVE)
            .move("premium-received", ACTIVE, GRACE)
            .move("grace-ended", ACTIVE_NO_COVER, ACTIVE, GRACE)
            .move("cover-resumed", ACTIVE, ACTIVE_NO_COVER)
            .move("reinstatement-held", REINSTATEMENT_PENDING, ACTIVE_NO_COVER)
            .move("reinstatement-approved", ACTIVE, REINSTATEMENT_PENDING)
            .move("reinstatement-declined", ACTIVE_NO_COVER, REINSTATEMENT_PENDING)
            .move("lapse", LAPSED, ACTIVE_NO_COVER)
            // §09-POLICY (owner decision 27 Nov 2026): a lapsed policy may be reinstated, on a reasoned request with a
            // health declaration, within the reinstatement window, approved by someone else; refused, it stays lapsed.
            .move("reinstatement-requested", REINSTATEMENT_PENDING, LAPSED)
            .move("reinstatement-refused", LAPSED, REINSTATEMENT_PENDING)
            .move("cancel", CANCELLED, PENDING_PAYMENT, ACTIVE, GRACE, ACTIVE_NO_COVER)
            .move("claimed", CLAIMED, ACTIVE, GRACE, ACTIVE_NO_COVER)
            .move("terminate", TERMINATED, ACTIVE, GRACE, ACTIVE_NO_COVER, REINSTATEMENT_PENDING)
            .build();

    /** Every status write: refused (409) unless the policy lifecycle has the move. */
    private static void move(InsurancePolicy policy, String to) {
        LIFECYCLE.check(policy.getRef(), policy.getStatus(), to);
        policy.setStatus(to);
    }

    /** TC-18 / TC-20: months a policy stays in force without cover before it lapses. */
    static final int NO_COVER_MONTHS = 3;
    /** TC-23: cooling-off period after the policy start date. */
    static final int COOLING_OFF_DAYS = 30;

    /** Payment methods the demo server's checkout offers. */
    public static final List<String> PAYMENT_METHODS = List.of("Orange Money", "MyZaka", "Card", "Bank EFT");
    static final int MAX_BENEFICIARIES = 5;

    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    private final EntityManager em;
    private final ControlService controls;
    private final WorkflowHistory history;
    private final Outbox outbox;
    private final ReferenceNumbers references;
    private final com.nsurely.collections.BillingService billing;

    private final ProductTerms productTerms;
    private final PortfolioScope portfolioScope;

    public PolicyWorkflow(EntityManager em, ControlService controls, WorkflowHistory history, Outbox outbox,
            ReferenceNumbers references, com.nsurely.collections.BillingService billing, ProductTerms productTerms,
            PortfolioScope portfolioScope) {
        this.portfolioScope = portfolioScope;
        this.productTerms = productTerms;
        this.billing = billing;
        this.references = references;
        this.em = em;
        this.controls = controls;
        this.history = history;
        this.outbox = outbox;
    }

    /** A customer's purchase: reserved, unpaid, and confers no cover until paid within the payment window. */
    void openPending(InsurancePolicy policy) {
        // Whatever status the client sent, a new policy starts here.
        LIFECYCLE.check(policy.getRef(), null, PENDING_PAYMENT);
        policy.setStatus(PENDING_PAYMENT);
        policy.setPaymentDueBy(LocalDateTime.now().plusHours(paymentWindowHours()));
        // The terms it is sold under today stay with it for life (NS-SH02-004, NS-IL03-001).
        productTerms.pin(policy);
    }

    /** Logged once the new policy has its id and reference. */
    void logOpened(InsurancePolicy policy, String actor) {
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Created", null,
                policy.getStatus(), policy.getProduct() + tierSuffix(policy) + " · premium " + bwp(policy.getPremium())
                        // NS-SH03-003: a premium entered without a plan was not calculated; the trail says so.
                        + (policy.getTier() == null || policy.getTier().isBlank()
                                ? " · manual premium, not calculated (no plan)" : "")
                        + (policy.getPaymentDueBy() == null ? "" : " · pay by " + policy.getPaymentDueBy().withNano(0)),
                actor);
    }

    /** Staff-created cover needs no online payment and starts active today (demo server admin_create_policy). */
    void startActive(InsurancePolicy policy) {
        LIFECYCLE.check(policy.getRef(), null, ACTIVE);
        policy.setStatus(ACTIVE);
        setCoverDates(policy, com.nsurely.common.BusinessTime.today());
    }

    /**
     * Collects a premium. On a Pending Payment policy it is the first premium and the policy goes Active with
     * cover from today; on an Active policy it pays the next period. Anything else cannot be paid.
     */
    @Transactional(noRollbackFor = IllegalArgumentException.class)
    public InsurancePolicy pay(String ref, String method, String actor) {
        return pay(ref, method, actor, null);
    }

    /**
     * Collects one premium and records it as a {@link PremiumPayment} for its period; {@code transactionId} links
     * it to the provider transaction that settled it (spec 13). A period already collected is refused, and the
     * database unique key backs that up, so a premium is never taken twice for one period (BR-66).
     */
    @Transactional(noRollbackFor = IllegalArgumentException.class)
    public InsurancePolicy pay(String ref, String method, String actor, Long transactionId) {
        InsurancePolicy policy = policy(ref);
        em.lock(policy, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        String paymentMethod = paymentMethod(method);
        if (expireIfOverdue(policy)) {
            throw new IllegalArgumentException("Policy " + ref + " is " + EXPIRED
                    + ": its payment window has passed and it can no longer be paid. Please buy a new policy.");
        }
        String previous = policy.getStatus();
        LocalDate today = com.nsurely.common.BusinessTime.today();
        Period period = nextPeriod(policy);
        assertPeriodOpen(policy, period);
        String details;
        boolean reinstatementHeld = false;
        switch (previous) {
            case PENDING_PAYMENT -> {
                // NS-SH07-002: cover above the treaty capacity starts only once the excess is accepted facultatively.
                String held = facultative == null ? null : facultative.activationBlocker(policy, today);
                if (held != null) {
                    throw new IllegalArgumentException(held); // "paid, not applied": refunded or applied once accepted
                }
                // §10-ISSUE: cover starts on the requested inception date when that is later than the first premium.
                setCoverDates(policy, policy.getRequestedInceptionDate() != null
                        && policy.getRequestedInceptionDate().isAfter(today) ? policy.getRequestedInceptionDate() : today);
                move(policy, ACTIVE);
                policy.setPaymentDueBy(null);
                policy.setRecordDate(today.format(DISPLAY));
                CustomerAccount account = account(policy);
                account.setPolicyCount(account.getPolicyCount() + 1);
                account.setProduct(policy.getProduct());
                em.createQuery("select p from InsuranceProduct p where p.name = :name", InsuranceProduct.class)
                        .setParameter("name", policy.getProduct())
                        .getResultStream()
                        .findFirst()
                        .ifPresent(product -> product.setLiveCount(product.getLiveCount() + 1));
                details = "First premium " + bwp(policy.getPremium()) + " by " + paymentMethod
                        + " · cover from " + policy.getCoverStartDate() + ", next due " + policy.getNextPremiumDue();
            }
            case ACTIVE, GRACE -> {
                LocalDate from = policy.getNextPremiumDue() == null ? today : policy.getNextPremiumDue();
                LocalDate next = from.plusMonths(months(policy));
                policy.setNextPremiumDue(next);
                policy.setGracePeriodEnd(next.plusDays(terms(policy).getGracePeriodDays()));
                // Still behind after this premium: the next one is already overdue, so the policy stays in grace.
                move(policy, next.isBefore(today) ? GRACE : ACTIVE);
                details = "Premium " + bwp(policy.getPremium()) + " by " + paymentMethod + " · next due " + next
                        + (GRACE.equals(previous) && ACTIVE.equals(policy.getStatus()) ? " · out of grace" : "")
                        + (GRACE.equals(policy.getStatus()) ? " · still in grace: the premium due " + next
                                + " is overdue" : "");
            }
            case ACTIVE_NO_COVER -> {
                // TC-18: cover resumes immediately; the original cover start stands, so no new waiting period.
                billing.waiveBefore(policy.getRef(), today, actor);
                LocalDate next = today.plusMonths(months(policy));
                // NS-IL03-004: a late premium restores cover by itself only where the product's rules allow it.
                reinstatementHeld = reinstatementNeedsApproval(policy.getProduct());
                move(policy, reinstatementHeld ? REINSTATEMENT_PENDING : ACTIVE);
                if (reinstatementHeld) {
                    policy.reinstatementRequested(ACTIVE_NO_COVER, null);
                }
                policy.setNextPremiumDue(next);
                policy.setGracePeriodEnd(next.plusDays(terms(policy).getGracePeriodDays()));
                details = "Premium " + bwp(policy.getPremium()) + " by " + paymentMethod + (reinstatementHeld
                        ? " · received while cover was off: reinstatement awaits approval · next due " + next
                        : " · cover resumed from " + today + " with no new waiting period · next due " + next);
            }
            default -> throw new IllegalArgumentException(
                    "Policy " + ref + " is " + previous + " and can no longer be paid. Please buy a new policy.");
        }
        policy.setPaymentMethod(paymentMethod);
        String receiptRef = receipt(policy, paymentMethod);
        // The receipt settles the period's instalment on the due schedule (NS-SH04-001/003).
        billing.collect(policy, period.start(), period.end(), period.purpose(), receiptRef, actor);
        em.persist(new PremiumPayment(policy, period.start(), period.end(), paymentMethod, receiptRef, transactionId,
                actor));
        boolean first = PENDING_PAYMENT.equals(previous);
        // Cover applies from its start date on a first premium, and from today when a premium resumes it.
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(),
                first ? "Payment Received" : "Premium Received",
                previous, policy.getStatus(), details, actor, first ? policy.getCoverStartDate() : today);
        // Downstream effects (subledger, commission, reinsurance, messages) follow from these events, after commit.
        if (first) {
            Map<String, Object> issued = new LinkedHashMap<>();
            issued.put("policyRef", ref);
            issued.put("customerRef", policy.getCustomerRef() == null ? "" : policy.getCustomerRef());
            issued.put("customerName", policy.getCustomerName());
            issued.put("product", policy.getProduct());
            issued.put("sumAssured", policy.getAmount());
            issued.put("premium", policy.getPremium().toPlainString());
            // The versions the contract was issued under (NS-API-003): consumers never look them up later.
            issued.put("productVersion", terms(policy).getLabel());
            issued.put("productVersionId", policy.getProductVersionId());
            issued.put("rateTableVersion", policy.getRateTableVersion());
            issued.put("quoteRef", policy.getQuoteRef());
            issued.put("quoteVersion", policy.getQuoteVersion());
            outbox.publish(Events.POLICY_ISSUED, ref, issued, actor);
            freezeInception(policy);
            if (coverEpisodes != null) {
                coverEpisodes.opened(policy, "Cover started");
            }
        }
        Map<String, Object> premium = new LinkedHashMap<>();
        premium.put("policyRef", ref);
        premium.put("customerRef", policy.getCustomerRef() == null ? "" : policy.getCustomerRef());
        premium.put("customerName", policy.getCustomerName());
        premium.put("product", policy.getProduct());
        premium.put("amount", policy.getPremium().toPlainString());
        premium.put("method", paymentMethod);
        premium.put("receiptRef", receiptRef);
        premium.put("firstPremium", first);
        outbox.publish(Events.PREMIUM_RECEIVED, ref, premium, actor);
        if (ACTIVE_NO_COVER.equals(previous) && !reinstatementHeld) {
            publishReinstated(policy, "Premium received", actor);
        }
        return policy;
    }

    /** The premium period a payment would cover now, and why (spec 13 §3: FIRST_PREMIUM | RENEWAL | REINSTATEMENT). */
    public record Period(LocalDate start, LocalDate end, String purpose) {
    }

    /** The period the next premium pays for. Refuses a policy that can no longer be paid. */
    public Period nextPeriod(InsurancePolicy policy) {
        LocalDate today = com.nsurely.common.BusinessTime.today();
        int months = months(policy);
        return switch (policy.getStatus()) {
            case PENDING_PAYMENT -> new Period(today, today.plusMonths(months).minusDays(1), "FIRST_PREMIUM");
            case ACTIVE, GRACE -> {
                LocalDate start = policy.getNextPremiumDue() == null ? today : policy.getNextPremiumDue();
                yield new Period(start, start.plusMonths(months).minusDays(1), "RENEWAL");
            }
            case ACTIVE_NO_COVER -> new Period(today, today.plusMonths(months).minusDays(1), "REINSTATEMENT");
            default -> throw new IllegalArgumentException("Policy " + policy.getRef() + " is " + policy.getStatus()
                    + " and can no longer be paid. Please buy a new policy.");
        };
    }

    /**
     * Before a payment is taken: expires an overdue pending policy (BR-55, inline on any payment attempt) and refuses
     * one that cannot be paid. Returns the period the payment will cover.
     */
    @Transactional(noRollbackFor = IllegalArgumentException.class)
    public Period assertPayable(InsurancePolicy policy) {
        if (expireIfOverdue(policy)) {
            throw new IllegalArgumentException("Policy " + policy.getRef() + " is " + EXPIRED
                    + ": its payment window has passed and it can no longer be paid. Please buy a new policy.");
        }
        Period period = nextPeriod(policy);
        assertPeriodOpen(policy, period);
        return period;
    }

    private void assertPeriodOpen(InsurancePolicy policy, Period period) {
        Long collected = em.createQuery("select count(p) from PremiumPayment p where p.policyId = :policy"
                        + " and p.periodStart = :start and p.status = 'SUCCESSFUL'", Long.class)
                .setParameter("policy", policy.getId())
                .setParameter("start", period.start())
                .getSingleResult();
        if (collected > 0) {
            throw new com.nsurely.common.exception.ConflictException("The premium for the period from " + period.start()
                    + " on " + policy.getRef() + " has already been collected.");
        }
    }

    /**
     * Cancels a policy (spec 10 W-7 "* → CANCELLED"): an unpaid one, or an in-force one on the policyholder's written
     * request. Within 30 days of the policy start it is a cooling-off cancellation (TC-23), which the history flags
     * so the premiums can be refunded.
     */
    @Transactional(noRollbackFor = IllegalArgumentException.class)
    public InsurancePolicy cancel(String ref, String reason, String actor) {
        InsurancePolicy policy = policy(ref);
        String note = reason == null ? "" : reason.trim();
        if (note.isEmpty()) {
            throw new IllegalArgumentException("Give a reason for cancelling the policy. The customer is told why.");
        }
        if (note.length() > 500) {
            throw new IllegalArgumentException("Keep the reason to 500 characters.");
        }
        expireIfOverdue(policy);
        String previous = policy.getStatus();
        if (LIFECYCLE.find("cancel", previous) == null) {
            throw new IllegalArgumentException("Policy " + ref + " is " + previous + " and can no longer be cancelled.");
        }
        int coolingOffDays = productRule(policy.getProduct(), "coolingOffDays", COOLING_OFF_DAYS);
        boolean coolingOff = !PENDING_PAYMENT.equals(previous) && policy.getCoverStartDate() != null
                && !com.nsurely.common.BusinessTime.today().isAfter(policy.getCoverStartDate().plusDays(coolingOffDays));
        move(policy, CANCELLED);
        policy.terminated("CANCELLATION", com.nsurely.common.BusinessTime.today().plusDays(1));
        policy.setPaymentDueBy(null);
        policy.review(actor, note);
        // Cover runs to the end of the day it is cancelled: the cancellation applies from the next day.
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Cancelled", previous,
                CANCELLED, PENDING_PAYMENT.equals(previous) ? note
                        : (coolingOff ? "Cooling-off cancellation within " + coolingOffDays
                                + " days of the policy start: premiums refundable unless an insured event occurred · "
                                : "Cancelled on the policyholder's written request · ") + note, actor,
                com.nsurely.common.BusinessTime.today().plusDays(1));
        outbox.publish(Events.POLICY_CANCELLED, ref, Map.of("policyRef", ref, "customerName",
                policy.getCustomerName(), "product", policy.getProduct(), "reason", note), actor);
        publishTerminated(policy, "CANCELLATION", note, actor);
        return policy;
    }

    /** Pending Payment past its payment window → Expired. Runs hourly; a payment attempt also runs it. */
    @Transactional
    public List<String> expireUnpaid() {
        List<InsurancePolicy> overdue = em.createQuery(
                        "select p from InsurancePolicy p where p.status = :status and p.paymentDueBy is not null"
                                + " and p.paymentDueBy < :now", InsurancePolicy.class)
                .setParameter("status", PENDING_PAYMENT)
                .setParameter("now", LocalDateTime.now())
                .getResultList();
        overdue.forEach(this::expireIfOverdue);
        return overdue.stream().map(InsurancePolicy::getRef).toList();
    }

    /**
     * Daily sweep (spec 10 §7): Active with the premium overdue → Grace, still in cover (§09-POLICY); Active or Grace
     * with the grace period over and no premium → Active - No Cover (TC-18); then Active - No Cover for more than
     * three months after cover ended → Lapsed (TC-20). Lapse is terminal: revival is a new policy. Returns the
     * policies that moved.
     */
    @Transactional
    public List<String> lapseOverdue() {
        LocalDate today = com.nsurely.common.BusinessTime.today();
        List<String> moved = new java.util.ArrayList<>(enterGrace(today));
        List<InsurancePolicy> overdue = em.createQuery(
                        "select p from InsurancePolicy p where p.status in :status and p.gracePeriodEnd is not null"
                                + " and p.gracePeriodEnd < :today", InsurancePolicy.class)
                .setParameter("status", IN_COVER)
                .setParameter("today", today)
                .getResultList();
        for (InsurancePolicy policy : overdue) {
            // NS-SH04-004: money that may still arrive or be applied holds the cover decision.
            if (!billing.unresolvedPayments(policy.getRef()).isEmpty()) {
                continue;
            }
            String previous = policy.getStatus();
            move(policy, ACTIVE_NO_COVER);
            // Cover ended the day after grace ran out, whenever the sweep notices it (NS-DAT-002).
            history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Cover Ended", previous,
                    ACTIVE_NO_COVER, "Grace period ended " + policy.getGracePeriodEnd() + " with the premium due "
                            + policy.getNextPremiumDue() + " unpaid. The policy stays in force without cover for "
                            + productRule(policy.getProduct(), "noCoverMonths", NO_COVER_MONTHS) + " months; paying resumes cover with no new waiting period.",
                    WorkflowHistory.SYSTEM, policy.getGracePeriodEnd().plusDays(1));
            Map<String, Object> lapsed = new LinkedHashMap<>();
            lapsed.put("policyRef", policy.getRef());
            lapsed.put("customerName", policy.getCustomerName());
            lapsed.put("customerRef", policy.getCustomerRef());
            lapsed.put("product", policy.getProduct());
            lapsed.put("coverEndedOn", policy.getGracePeriodEnd().plusDays(1).toString());
            outbox.publish(Events.COVER_LAPSED, policy.getRef(), lapsed, WorkflowHistory.SYSTEM);
            moved.add(policy.getRef());
        }
        List<InsurancePolicy> noCover = em.createQuery(
                        "select p from InsurancePolicy p where p.status = :status", InsurancePolicy.class)
                .setParameter("status", ACTIVE_NO_COVER)
                .getResultList();
        for (InsurancePolicy policy : noCover) {
            LocalDate coverEnd = policy.getNextPremiumDue() != null ? policy.getNextPremiumDue() : policy.getGracePeriodEnd();
            // NS-IL03-004: how long a policy stays without cover before it lapses is the product's rule.
            int noCoverMonths = productRule(policy.getProduct(), "noCoverMonths", NO_COVER_MONTHS);
            if (coverEnd == null || !coverEnd.plusMonths(noCoverMonths).isBefore(today)
                    || !billing.unresolvedPayments(policy.getRef()).isEmpty()) {
                continue;
            }
            move(policy, LAPSED);
            policy.setLapseDate(today);
            policy.terminated("LAPSE", today);
            publishTerminated(policy, "LAPSE", "No premium within " + noCoverMonths + " months of cover ending",
                    WorkflowHistory.SYSTEM);
            history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Lapsed", ACTIVE_NO_COVER,
                    LAPSED, "No premium within " + noCoverMonths + " months of cover ending on " + coverEnd
                            + ". Lapse is final: re-enrolling starts a new policy with new waiting periods.",
                    WorkflowHistory.SYSTEM);
            moved.add(policy.getRef());
        }
        return moved;
    }

    /**
     * Active policies whose premium fell due and is unpaid, with grace still running, enter Grace from the day after
     * the due date (NS-DAT-002). Cover continues; PolicyGraceStarted lets reminders follow.
     */
    private List<String> enterGrace(LocalDate today) {
        List<InsurancePolicy> due = em.createQuery("select p from InsurancePolicy p where p.status = :status"
                        + " and p.nextPremiumDue is not null and p.nextPremiumDue < :today"
                        + " and p.gracePeriodEnd is not null and p.gracePeriodEnd >= :today", InsurancePolicy.class)
                .setParameter("status", ACTIVE)
                .setParameter("today", today)
                .getResultList();
        List<String> moved = new java.util.ArrayList<>();
        for (InsurancePolicy policy : due) {
            move(policy, GRACE);
            history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Grace Started", ACTIVE,
                    GRACE, "Premium due " + policy.getNextPremiumDue() + " unpaid · cover continues until the grace"
                            + " period ends " + policy.getGracePeriodEnd(), WorkflowHistory.SYSTEM,
                    policy.getNextPremiumDue().plusDays(1));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("policyRef", policy.getRef());
            data.put("customerName", policy.getCustomerName());
            data.put("product", policy.getProduct());
            data.put("premiumDue", policy.getNextPremiumDue().toString());
            data.put("graceEnds", policy.getGracePeriodEnd().toString());
            outbox.publish(Events.POLICY_GRACE_STARTED, policy.getRef(), data, WorkflowHistory.SYSTEM);
            moved.add(policy.getRef());
        }
        return moved;
    }

    /**
     * Spec 10 W-7 / TC-24: a paid death claim on the principal ends the policy unless a spouse is covered (then it
     * survives and ownership transfers). A claim for the full sum assured is taken as the principal's death.
     */
    void terminateIfClaimEndsCover(InsurancePolicy policy, InsuranceClaim claim, String actor) {
        if (LIFECYCLE.find("claimed", policy.getStatus()) == null
                || claim.getPayoutAmount() == null || claim.getPayoutAmount().compareTo(policy.getAmount()) < 0) {
            return;
        }
        boolean spouseCovered = em.createQuery("select count(l) from PolicyLifeCover l where l.policy = :policy"
                        + " and lower(l.lifeType) = 'spouse'", Long.class)
                .setParameter("policy", policy)
                .getSingleResult() > 0;
        if (spouseCovered) {
            history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Claim Paid",
                    policy.getStatus(), policy.getStatus(), "Claim " + claim.getRef()
                            + " paid; a spouse is covered, so the policy continues (TC-25)", actor);
            return;
        }
        String previous = policy.getStatus();
        move(policy, CLAIMED);
        policy.terminated("DEATH", com.nsurely.common.BusinessTime.today());
        publishTerminated(policy, "DEATH", "Ended by claim " + claim.getRef(), actor);
        // The claim's event ended the cover: nothing after it is covered.
        LocalDate ended;
        try {
            ended = LocalDate.parse(claim.getEventDate().trim()).plusDays(1);
        } catch (RuntimeException unparseable) {
            ended = com.nsurely.common.BusinessTime.today().plusDays(1);
        }
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Claimed", previous, CLAIMED,
                "Ended by claim " + claim.getRef() + " (TC-24)", actor, ended);
    }

    boolean expireIfOverdue(InsurancePolicy policy) {
        if (!PENDING_PAYMENT.equals(policy.getStatus()) || policy.getPaymentDueBy() == null
                || !policy.getPaymentDueBy().isBefore(LocalDateTime.now())) {
            return false;
        }
        move(policy, EXPIRED);
        policy.terminated("EXPIRY", com.nsurely.common.BusinessTime.today());
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Expired", PENDING_PAYMENT,
                EXPIRED, "Not paid by " + policy.getPaymentDueBy().withNano(0), WorkflowHistory.SYSTEM);
        return true;
    }

    // ── reinstatement and termination (NS-IL03-004, IL03 events) ──────────────────────────────────

    /** Whether the product's servicing rule holds a late premium's reinstatement for approval. */
    /**
     * NS-IL03-001: the contract's issue terms frozen once, in the issuing transaction: product terms and wording, rate
     * and quote versions, accepted underwriting terms, cover, premium, term and the insured lives (no medical detail).
     */
    private void freezeInception(InsurancePolicy policy) {
        if (!em.createQuery("select s.policyRef from InceptionSnapshot s where s.policyRef = :ref", String.class)
                .setParameter("ref", policy.getRef()).getResultList().isEmpty()) {
            return;
        }
        ProductVersion version = terms(policy);
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("policyRef", policy.getRef());
        snap.put("customerRef", policy.getCustomerRef());
        snap.put("product", policy.getProduct());
        snap.put("tier", policy.getTier());
        snap.put("productVersion", version.getLabel());
        snap.put("productVersionId", version.getId());
        snap.put("wordingRef", version.getWordingRef());
        snap.put("waitingPeriodDays", version.getWaitingPeriodDays());
        snap.put("gracePeriodDays", version.getGracePeriodDays());
        snap.put("rateTableVersion", policy.getRateTableVersion());
        snap.put("quoteRef", policy.getQuoteRef());
        snap.put("quoteVersion", policy.getQuoteVersion());
        snap.put("applicationRef", policy.getApplicationRef());
        snap.put("sumAssured", policy.getAmount() == null ? null : policy.getAmount().toPlainString());
        snap.put("premium", policy.getPremium() == null ? null : policy.getPremium().toPlainString());
        snap.put("premiumFrequency", policy.getPremiumFrequency());
        snap.put("underwritingTerms", policy.getUwTerms());
        snap.put("termYears", policy.getTermYears());
        snap.put("coverStartDate", String.valueOf(policy.getCoverStartDate()));
        snap.put("coverEndDate", policy.getCoverEndDate() == null ? null : policy.getCoverEndDate().toString());
        List<Map<String, Object>> lives = new java.util.ArrayList<>();
        for (PolicyLifeCover life : em.createQuery("select l from PolicyLifeCover l where l.policy = :p order by l.displayOrder",
                PolicyLifeCover.class).setParameter("p", policy).getResultList()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("lifeId", life.getId());
            row.put("relationship", life.getLifeType());
            row.put("fullName", life.getFullName());
            row.put("ageAtEntry", life.getAgeAtEntry());
            row.put("coverAmount", life.getCoverAmount() == null ? null : life.getCoverAmount().toPlainString());
            row.put("monthlyPremium", life.getMonthlyPremium() == null ? null : life.getMonthlyPremium().toPlainString());
            lives.add(row);
        }
        snap.put("lives", lives);
        String json;
        try {
            json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(snap);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
        if (json.length() > 4000) {
            snap.put("lives", lives.size() + " lives (listed on the policy)");
            try {
                json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(snap);
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException(ex);
            }
        }
        String hash;
        try {
            hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        em.persist(new InceptionSnapshot(policy.getRef(), json, hash));
    }

    /** One of the product's servicing rule numbers (prod_servicing_rule), or the convention when it has no rule. */
    private int productRule(String product, String field, int fallback) {
        return em.createQuery("select r." + field + " from ServicingRule r where r.product = :product", Integer.class)
                .setParameter("product", product).getResultStream().findFirst().orElse(fallback);
    }

    private boolean reinstatementNeedsApproval(String product) {
        return em.createQuery("select r.reinstatementNeedsApproval from ServicingRule r where r.product = :product",
                        Boolean.class)
                // NS-IL03-004: a late payment restores cover automatically only when the product's rule says so.
                .setParameter("product", product).getResultStream().findFirst().orElse(true);
    }

    /** Months after lapsing within which a lapsed policy may still be reinstated (demo default; §09-POLICY). */
    @org.springframework.beans.factory.annotation.Value("${nsurely.servicing.reinstatement-window-months:12}")
    private int reinstatementWindowMonths = 12;

    /**
     * §09-POLICY: asks to reinstate a lapsed policy ({@code reason}, the policyholder's health declaration). Allowed
     * within the reinstatement window after the lapse; someone other than the requester approves it, and a refusal
     * leaves the policy lapsed.
     */
    @Transactional
    public InsurancePolicy requestReinstatement(String ref, String reason, boolean healthDeclared, String actor) {
        InsurancePolicy policy = policy(ref);
        if (!LAPSED.equals(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + ref + " is " + policy.getStatus() + "; only a lapsed policy is"
                    + " reinstated on request (a premium received while cover is off is handled when it is paid).");
        }
        String why = reason == null ? "" : reason.trim();
        if (why.length() < 10) {
            throw new com.nsurely.common.exception.InvalidFieldException("reason",
                    "Say why the policy is to be reinstated (at least 10 characters).");
        }
        if (!healthDeclared) {
            throw new IllegalArgumentException("Reinstatement needs the policyholder's declaration that their health has"
                    + " not changed since the policy lapsed.");
        }
        LocalDate lapsedOn = lapsedOn(policy);
        LocalDate today = com.nsurely.common.BusinessTime.today();
        if (lapsedOn != null && lapsedOn.plusMonths(reinstatementWindowMonths).isBefore(today)) {
            throw new IllegalArgumentException("Policy " + ref + " lapsed on " + lapsedOn + ", more than "
                    + reinstatementWindowMonths + " months ago; a new application is needed.");
        }
        move(policy, REINSTATEMENT_PENDING);
        policy.reinstatementRequested(LAPSED, actor);
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Reinstatement Requested", LAPSED,
                REINSTATEMENT_PENDING, why + " · health declaration given" + (lapsedOn == null ? "" : " · lapsed " + lapsedOn),
                actor);
        return policy;
    }

    /** The day the policy lapsed, from its history. */
    private LocalDate lapsedOn(InsurancePolicy policy) {
        return em.createQuery("select l.effectiveDate from WorkflowLog l where l.entityType = :type and l.entityRef = :ref"
                        + " and l.newState = :lapsed order by l.id desc", LocalDate.class)
                .setParameter("type", WorkflowHistory.POLICY).setParameter("ref", policy.getRef())
                .setParameter("lapsed", LAPSED).setMaxResults(1).getResultStream().findFirst().orElse(null);
    }

    /**
     * Approves a held reinstatement: cover resumes today with no new waiting period. A reinstatement asked for on a
     * lapsed policy is decided by someone other than the person who asked; its next premium falls due today.
     */
    @Transactional
    public InsurancePolicy approveReinstatement(String ref, String note, String actor) {
        InsurancePolicy policy = policy(ref);
        if (!REINSTATEMENT_PENDING.equals(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + ref + " has no reinstatement awaiting approval.");
        }
        requireOtherDecider(policy, actor);
        boolean fromLapse = LAPSED.equals(policy.getReinstateFrom());
        move(policy, ACTIVE);
        if (fromLapse) {
            policy.setNextPremiumDue(com.nsurely.common.BusinessTime.today());
        }
        policy.reinstatementRequested(null, null);
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Reinstated", REINSTATEMENT_PENDING, ACTIVE,
                "Reinstatement approved: " + note + (fromLapse ? " · reinstated from lapse; next premium due today" : ""),
                actor, com.nsurely.common.BusinessTime.today());
        publishReinstated(policy, note, actor);
        return policy;
    }

    /**
     * Declines a held reinstatement: a late premium's policy stays in force without cover (the premium is refundable);
     * a lapsed policy stays lapsed.
     */
    @Transactional
    public InsurancePolicy declineReinstatement(String ref, String note, String actor) {
        InsurancePolicy policy = policy(ref);
        if (!REINSTATEMENT_PENDING.equals(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + ref + " has no reinstatement awaiting approval.");
        }
        requireOtherDecider(policy, actor);
        boolean fromLapse = LAPSED.equals(policy.getReinstateFrom());
        String back = fromLapse ? LAPSED : ACTIVE_NO_COVER;
        move(policy, back);
        policy.reinstatementRequested(null, null);
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Reinstatement Declined",
                REINSTATEMENT_PENDING, back, (fromLapse ? "The policy stays lapsed: " : "Cover stays off; the premium"
                        + " received is refundable: ") + note, actor);
        return policy;
    }

    private static void requireOtherDecider(InsurancePolicy policy, String actor) {
        if (policy.getReinstateRequestedBy() != null && policy.getReinstateRequestedBy().equalsIgnoreCase(actor)) {
            throw new com.nsurely.security.exception.NoAuthorizationException("You asked for this reinstatement, so"
                    + " someone else must decide it.");
        }
    }

    /**
     * Ends an in-force contract for a stated cause (SURRENDER, MATURITY, DEATH or OTHER), from the given day. The
     * cause is kept on the policy and published, so no reader has to infer it from the status.
     */
    @Transactional
    public InsurancePolicy terminate(String ref, String cause, String note, LocalDate on, String actor) {
        InsurancePolicy policy = policy(ref);
        String previous = policy.getStatus();
        if (LIFECYCLE.find("terminate", previous) == null) {
            throw new IllegalArgumentException("Policy " + ref + " is " + previous + " and cannot be terminated.");
        }
        move(policy, TERMINATED);
        policy.terminated(cause, on);
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Terminated", previous, TERMINATED,
                cause.charAt(0) + cause.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ') + ": " + note, actor, on);
        publishTerminated(policy, cause, note, actor);
        return policy;
    }

    private void publishReinstated(InsurancePolicy policy, String note, String actor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("customerName", policy.getCustomerName());
        data.put("product", policy.getProduct());
        data.put("reinstatedOn", com.nsurely.common.BusinessTime.today().toString());
        data.put("note", note == null ? "" : note);
        outbox.publish(Events.POLICY_REINSTATED, policy.getRef(), data, actor);
    }

    private void publishTerminated(InsurancePolicy policy, String cause, String note, String actor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("customerRef", policy.getCustomerRef() == null ? "" : policy.getCustomerRef());
        data.put("customerName", policy.getCustomerName());
        data.put("product", policy.getProduct());
        data.put("reason", cause);
        if (coverEpisodes != null) {
            coverEpisodes.closed(policy, policy.getTerminatedOn(), cause);
        }
        data.put("terminatedOn", String.valueOf(policy.getTerminatedOn()));
        data.put("note", note == null ? "" : note);
        outbox.publish(Events.POLICY_TERMINATED, policy.getRef(), data, actor);
    }

    // ── beneficiaries ─────────────────────────────────────────────────────────────────────────────

    @Transactional
    public PolicyBeneficiary addBeneficiary(String ref, BeneficiaryInput input, String actor) {
        InsurancePolicy policy = policy(ref);
        // NS-IL03-002: an ended contract (cancelled, expired, lapsed, terminated or claimed) keeps its beneficiaries.
        if (Set.of(CANCELLED, EXPIRED, LAPSED, TERMINATED, CLAIMED).contains(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + ref + " is " + policy.getStatus()
                    + "; its beneficiaries can no longer be changed.");
        }
        List<PolicyBeneficiary> existing = beneficiaries(policy);
        int max = terms(policy).getMaxBeneficiaries();
        if (existing.size() >= max) {
            throw new IllegalArgumentException("A " + policy.getProduct() + " policy can have at most " + max
                    + (max == 1 ? " beneficiary." : " beneficiaries."));
        }
        PolicyBeneficiary row = new PolicyBeneficiary(policy,
                existing.stream().mapToInt(PolicyBeneficiary::getDisplayOrder).max().orElse(0) + 1);
        input.applyTo(row);
        if (input.partyRef() != null && !input.partyRef().isBlank()) {
            String party = input.partyRef().trim().toUpperCase(Locale.ROOT);
            CustomerAccount linked = em.createQuery("select c from CustomerAccount c where c.ref = :ref",
                            CustomerAccount.class)
                    .setParameter("ref", party).getResultStream().findFirst()
                    .orElseThrow(() -> new NotFoundException("Party " + party + " not found"));
            row.setPartyRef(linked.getRef());
        }
        if (row.isPrimary()) {
            existing.forEach(other -> other.setPrimary(false));
        } else if (existing.isEmpty()) {
            row.setPrimary(true);
        }
        if (row.getAccountRef() != null && !row.getAccountRef().isBlank()) {
            // NS-SH01-005: staff (or the customer) entering the account does not make it verified.
            row.payoutEnteredBy(actor);
        }
        em.persist(row);
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Beneficiary Added",
                policy.getStatus(), policy.getStatus(), row.getFullName() + " (" + row.getRelationship() + ")", actor);
        publishBeneficiaryChange(policy, "BENEFICIARY_ADDED", row, com.nsurely.common.BusinessTime.today(), actor);
        return row;
    }

    /** IL03-EVENTS: a beneficiary change is a policy change. References and the relationship only (NS-API-003). */
    private void publishBeneficiaryChange(InsurancePolicy policy, String change, PolicyBeneficiary row,
            LocalDate effective, String actor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("customerName", policy.getCustomerName());
        data.put("product", policy.getProduct());
        data.put("change", change);
        data.put("beneficiaryId", row.getId());
        data.put("relationship", row.getRelationship());
        data.put("effectiveDate", effective.toString());
        outbox.publish(Events.POLICY_CHANGED, policy.getRef(), data, actor);
    }

    @Transactional
    public void removeBeneficiary(String ref, Long beneficiaryId, String actor) {
        InsurancePolicy policy = policy(ref);
        if (Set.of(CANCELLED, EXPIRED, LAPSED, TERMINATED, CLAIMED).contains(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + ref + " is " + policy.getStatus()
                    + "; its beneficiaries can no longer be changed.");
        }
        PolicyBeneficiary row = beneficiaries(policy).stream()
                .filter(item -> item.getId().equals(beneficiaryId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Beneficiary " + beneficiaryId + " is not on " + ref));
        boolean wasPrimary = row.isPrimary();
        // NS-DAT-002: end-dated, not deleted. They stop being a beneficiary now, so the roster drops them at once,
        // but they remain the beneficiary of record for anything that happened before today.
        LocalDate from = com.nsurely.common.BusinessTime.today();
        row.remove(from, actor);
        if (wasPrimary) {
            beneficiaries(policy).stream().filter(item -> !item.getId().equals(beneficiaryId)).findFirst()
                    .ifPresent(next -> next.setPrimary(true));
        }
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Beneficiary Removed",
                policy.getStatus(), policy.getStatus(), row.getFullName() + " (" + row.getRelationship()
                        + "), no longer a beneficiary from " + from, actor, from);
        publishBeneficiaryChange(policy, "BENEFICIARY_REMOVED", row, from, actor);
    }

    /**
     * NS-SH01-005: confirms a beneficiary payout account. The person who entered it cannot confirm it, whatever
     * roles they hold. A claim that copies the account is verified only after this.
     */
    @Transactional
    public void verifyBeneficiaryPayout(String ref, Long beneficiaryId, String actor) {
        InsurancePolicy policy = policy(ref);
        PolicyBeneficiary row = beneficiaries(policy).stream()
                .filter(item -> item.getId().equals(beneficiaryId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Beneficiary " + beneficiaryId + " is not on " + ref));
        row.verifyPayout(actor);
        history.record(WorkflowHistory.POLICY, ref, policy.getCustomerName(), "Payout Details Verified",
                policy.getStatus(), policy.getStatus(), row.getFullName() + " · " + row.getPayoutMethod(), actor);
    }

    /** The beneficiaries designated now. */
    List<PolicyBeneficiary> beneficiaries(InsurancePolicy policy) {
        return em.createQuery(
                        "select b from PolicyBeneficiary b where b.policy = :policy and b.removedFrom is null"
                                + " order by b.displayOrder, b.id", PolicyBeneficiary.class)
                .setParameter("policy", policy)
                .getResultList();
    }

    /** The beneficiaries designated on {@code date}, including any removed since (NS-SH05-002). */
    List<PolicyBeneficiary> beneficiariesOn(InsurancePolicy policy, LocalDate date) {
        return em.createQuery(
                        "select b from PolicyBeneficiary b where b.policy = :policy order by b.displayOrder, b.id",
                        PolicyBeneficiary.class)
                .setParameter("policy", policy)
                .getResultList()
                .stream()
                .filter(b -> b.inForceOn(date))
                .toList();
    }

    /** A beneficiary as sent by a form; validated before anything is stored. */
    public record BeneficiaryInput(String fullName, String relationship, String nationalId, String mobile,
            String payoutMethod, String accountRef, boolean primary, String partyRef) {

        public BeneficiaryInput(String fullName, String relationship, String nationalId, String mobile,
                String payoutMethod, String accountRef, boolean primary) {
            this(fullName, relationship, nationalId, mobile, payoutMethod, accountRef, primary, null);
        }

        void applyTo(PolicyBeneficiary row) {
            String name = trim(fullName);
            String related = trim(relationship);
            if (name.isEmpty() || related.isEmpty()) {
                throw new IllegalArgumentException("A beneficiary needs a full name and a relationship.");
            }
            if (name.length() > 200 || related.length() > 80) {
                throw new IllegalArgumentException("Beneficiary name or relationship is too long.");
            }
            String method = trim(payoutMethod);
            String account = trim(accountRef);
            if (method.isEmpty() != account.isEmpty()) {
                throw new IllegalArgumentException("Give both a payout method and an account / wallet number, or neither.");
            }
            row.setFullName(name);
            row.setRelationship(related);
            row.setNationalId(limit(trim(nationalId), 40));
            row.setMobile(limit(trim(mobile), 40));
            row.setPayoutMethod(limit(method, 80));
            row.setAccountRef(limit(account, 80));
            row.setPrimary(primary);
        }

        private static String trim(String value) {
            return value == null ? "" : value.trim();
        }

        private static String limit(String value, int max) {
            if (value.isEmpty()) {
                return null;
            }
            if (value.length() > max) {
                throw new IllegalArgumentException("Beneficiary details are too long.");
            }
            return value;
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    /** The policy's paid-to date, from the premium ledger: the same date the policy account shows (NS-33). */
    public java.time.LocalDate paidTo(InsurancePolicy policy) {
        return billing.paidTo(policy);
    }

    public InsurancePolicy policy(String ref) {
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                .setParameter("ref", ref)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Policy " + ref + " not found"));
        portfolioScope.access().requirePolicy(policy);
        return policy;
    }

    /** The product terms version the policy was issued under: its waiting period, grace, beneficiary limit, wording. */
    public ProductVersion terms(InsurancePolicy policy) {
        return productTerms.of(policy);
    }

    InsuranceProduct product(InsurancePolicy policy) {
        return em.createQuery("select p from InsuranceProduct p where p.name = :name", InsuranceProduct.class)
                .setParameter("name", policy.getProduct())
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Product " + policy.getProduct() + " not found"));
    }

    /** Cover from `start`; next premium one premium period later; lapse after the product's grace days. */
    private void setCoverDates(InsurancePolicy policy, LocalDate start) {
        int months = months(policy);
        LocalDate next = months > 0 ? start.plusMonths(months) : start.plusYears(1);
        policy.setCoverStartDate(start);
        policy.setNextPremiumDue(next);
        policy.setGracePeriodEnd(next.plusDays(terms(policy).getGracePeriodDays()));
        policy.setLapseDate(null);
        // Section 06 Term Life: cover ends at the selected term or the cessation age, whichever is earlier.
        if (policy.getTermYears() != null && policy.getCoverEndDate() == null) {
            LocalDate end = start.plusYears(policy.getTermYears());
            List<LocalDate> births = em.createQuery("select c.dateOfBirth from CustomerAccount c where c.ref = :ref",
                    LocalDate.class).setParameter("ref", policy.getCustomerRef()).getResultList();
            LocalDate born = births.isEmpty() ? null : births.get(0);
            if (born != null) {
                LocalDate ceases = born.plusYears(productRule(policy.getProduct(), "maxCoverAge", 70));
                end = ceases.isBefore(end) ? ceases : end;
            }
            policy.setCoverEndDate(end);
        }
    }

    /**
     * A receipt was returned or reversed (AT-SH04-02): the policy is paid only up to its first unsettled period, and
     * grace runs from there. When that grace is already over, cover ends now; otherwise the daily sweep decides.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void reviewCoverAfterReversal(InsurancePolicy policy, LocalDate unpaidFrom, String reason, String actor) {
        String previous = policy.getStatus();
        LocalDate graceEnd = unpaidFrom.plusDays(terms(policy).getGracePeriodDays());
        policy.setNextPremiumDue(unpaidFrom);
        policy.setGracePeriodEnd(graceEnd);
        String detail = reason + " · paid to " + unpaidFrom.minusDays(1) + "; grace ends " + graceEnd;
        LocalDate effective = com.nsurely.common.BusinessTime.today();
        boolean coverEnded = false;
        if (IN_COVER.contains(previous) && graceEnd.isBefore(com.nsurely.common.BusinessTime.today())) {
            move(policy, ACTIVE_NO_COVER);
            // The cover ended when that grace ran out, in the past; recorded now, effective then (NS-DAT-002).
            effective = graceEnd.plusDays(1);
            detail += " · grace was already over, so cover ended on " + graceEnd;
            coverEnded = true;
        } else if (ACTIVE.equals(previous) && unpaidFrom.isBefore(com.nsurely.common.BusinessTime.today())) {
            move(policy, GRACE);
            effective = unpaidFrom.plusDays(1);
            detail += " · the premium due " + unpaidFrom + " is now unpaid, so the policy is in grace";
        }
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Cover Review", previous,
                policy.getStatus(), detail, actor, effective);
        if (coverEnded) {
            // IL03-EVENTS: the same CoverLapsed the daily sweep publishes, when a reversal is what ends the cover.
            Map<String, Object> lapsed = new LinkedHashMap<>();
            lapsed.put("policyRef", policy.getRef());
            lapsed.put("customerName", policy.getCustomerName());
            lapsed.put("customerRef", policy.getCustomerRef());
            lapsed.put("product", policy.getProduct());
            lapsed.put("coverEndedOn", effective.toString());
            lapsed.put("cause", "RECEIPT_REVERSED");
            outbox.publish(Events.COVER_LAPSED, policy.getRef(), lapsed, actor);
        }
    }

    /** Months one premium pays for, from the tier's premium frequency; monthly when the policy has no tier. */
    public int months(InsurancePolicy policy) {
        String frequency = policy.getTier() == null ? null : em.createQuery(
                        "select t.premiumFrequency from CoverTier t where t.product.name = :product and t.name = :tier",
                        String.class)
                .setParameter("product", policy.getProduct())
                .setParameter("tier", policy.getTier())
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (frequency == null) {
            return 1;
        }
        return em.createQuery(
                        "select f.months from PremiumFrequency f where f.frequencyName = :name", Integer.class)
                .setParameter("name", frequency)
                .getResultStream()
                .findFirst()
                .orElse(1);
    }

    private long paymentWindowHours() {
        return controls.valueOf(ControlKey.POLICY_PAYMENT_WINDOW_HOURS.key()).longValue();
    }

    private String receipt(InsurancePolicy policy, String method) {
        PremiumReceipt row = new PremiumReceipt();
        row.setRef(references.next("INV-", 4, () -> references.highest("PremiumReceipt", "INV-")));
        row.setCustomerName(policy.getCustomerName());
        row.setCustomerRef(policy.getCustomerRef());
        row.setProduct(policy.getProduct());
        row.setAmount(policy.getPremium().setScale(2, RoundingMode.HALF_UP));
        row.setPremium(BigDecimal.ZERO);
        row.setStatus("Paid");
        row.setRecordDate(com.nsurely.common.BusinessTime.today().format(DISPLAY));
        row.setDisplayOrder(0);
        em.persist(row);
        return row.getRef();
    }

    /** The policy's customer by reference, never by display name (NS-SH01-001). */
    private CustomerAccount account(InsurancePolicy policy) {
        return em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                .setParameter("ref", policy.getCustomerRef())
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Customer " + policy.getCustomerRef() + " not found"));
    }

    static String paymentMethod(String method) {
        String value = method == null ? "" : method.trim();
        if (!PAYMENT_METHODS.contains(value)) {
            throw new IllegalArgumentException("Payment method must be one of " + String.join(", ", PAYMENT_METHODS) + ".");
        }
        return value;
    }

    private static String tierSuffix(InsurancePolicy policy) {
        return policy.getTier() == null ? "" : " " + policy.getTier();
    }

    static String bwp(BigDecimal amount) {
        return String.format(Locale.ENGLISH, "" + com.nsurely.common.InsurerCurrency.code() + " %,.2f", amount);
    }
}
