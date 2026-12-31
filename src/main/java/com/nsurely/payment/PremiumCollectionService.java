package com.nsurely.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.exception.IdempotencyConflictException;
import com.nsurely.collections.BillingService;
import com.nsurely.collections.CollectionInstruction;
import com.nsurely.collections.CollectionMandate;
import com.nsurely.common.BusinessTime;
import com.nsurely.common.InsurerCurrency;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.common.exception.PreconditionRequiredException;
import com.nsurely.controls.ControlKey;
import com.nsurely.controls.ControlService;
import com.nsurely.portfolio.InsurancePolicy;
import com.nsurely.portfolio.PolicyWorkflow;
import com.nsurely.portfolio.ReferenceNumbers;
import com.nsurely.portfolio.WorkflowHistory;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * nsurely 07 (NS-20, NS-32): a premium is collected only by a confirmed command. The caller first reads the
 * {@link PaymentQuote} (amount due, period it pays, paid-to before and after, mandate, advance limit), then confirms
 * it with an Idempotency-Key for that one intentional payment. Everything is decided here, on the server:
 *
 * <ul>
 *   <li>amount, method and (for staff) the external reference are required; the amount must be the premium due for
 *       the policy's next period, computed from the ledger, and the confirmed period must still be the next one, so a
 *       second click or a stale screen can never pay the following period;</li>
 *   <li>the key and the fingerprint of what was confirmed are stored on the attempt, unique per policy: the same key
 *       and request return the first outcome, the same key with a different request is refused (409
 *       IDEMPOTENCY_CONFLICT); the external reference is unique per method;</li>
 *   <li>the policy row is locked while the receipt, allocation, payment and outbox events are written in one
 *       transaction (through {@link PaymentSettlementService} and the policy workflow);</li>
 *   <li>a policy with an active mandate is paid by the mandate's method unless staff say why not, and never while
 *       that period's debit order is with the bank;</li>
 *   <li>a period that starts more than the advance limit from today (per channel, or the product's servicing rule)
 *       cannot be paid in the portal, and needs an exception approved by a second, finance, person for staff.</li>
 * </ul>
 */
@Service
public class PremiumCollectionService {

    public static final String STAFF = "STAFF";
    public static final String PORTAL = "PORTAL";

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{1,64}");
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ./_:#-]{2,59}");

    private final EntityManager em;
    private final PolicyWorkflow policies;
    private final PaymentSettlementService settlement;
    private final PaymentTransactionRepository transactions;
    private final BillingService billing;
    private final ControlService controls;
    private final ReferenceNumbers references;
    private final WorkflowHistory history;
    private final PlatformSecurityContext security;

    public PremiumCollectionService(EntityManager em, PolicyWorkflow policies, PaymentSettlementService settlement,
            PaymentTransactionRepository transactions, BillingService billing, ControlService controls,
            ReferenceNumbers references, WorkflowHistory history, PlatformSecurityContext security) {
        this.em = em;
        this.policies = policies;
        this.settlement = settlement;
        this.transactions = transactions;
        this.billing = billing;
        this.controls = controls;
        this.references = references;
        this.history = history;
        this.security = security;
    }

    // ── the quote ───────────────────────────────────────────────────────────────────────────────────

    /** The mandate a policy is collected under: its channel and institution, and the payment method that matches. */
    public record MandateView(String ref, String channel, String institution, String method) {
    }

    /**
     * What confirming a payment now would do (NS-20 / NS-32). {@code payable} false with {@code blockedReason} when
     * it cannot be paid in this channel now; {@code needsException} when staff need an approved advance exception.
     */
    public record PaymentQuote(String policyRef, String policyStatus, String channel, boolean payable,
            String blockedReason, BigDecimal amountDue, String currency, LocalDate periodStart, LocalDate periodEnd,
            String purpose, LocalDate paidToNow, LocalDate paidToAfter, Integer advanceLimitMonths,
            LocalDate payableFrom, boolean needsException, MandateView mandate, String suggestedMethod,
            List<String> methods, boolean referenceRequired, String collectionInFlight,
            List<ExceptionView> exceptions) {
    }

    @Transactional(readOnly = true)
    public PaymentQuote quote(String policyRef, String channel) {
        InsurancePolicy policy = policies.policy(policyRef);
        MandateView mandate = mandate(policy.getRef());
        List<ExceptionView> exceptions = STAFF.equals(channel) ? exceptions(policy.getRef(), null) : List.of();
        String suggested = mandate == null ? null : mandate.method();
        PolicyWorkflow.Period period;
        try {
            period = policies.nextPeriod(policy);
        } catch (IllegalArgumentException ex) {
            return new PaymentQuote(policy.getRef(), policy.getStatus(), channel, false, ex.getMessage(), null,
                    InsurerCurrency.code(), null, null, null, paidTo(policy), null, advanceMonths(policy, channel),
                    null, false, mandate, suggested, PolicyWorkflow.PAYMENT_METHODS, STAFF.equals(channel), null,
                    exceptions);
        }
        BigDecimal due = premium(policy);
        String blocked = null;
        if (due == null) {
            blocked = "Policy " + policy.getRef() + " has no agreed premium to collect.";
        } else if (billing.outstandingFor(policy, period.start()).compareTo(due) != 0) {
            blocked = partPaid(policy, period);
        }
        String inFlight = collectionInFlight(policy.getRef(), period.start());
        // Staff may still take it another way with a stated reason (the bank's answer then goes to suspense).
        if (blocked == null && inFlight != null && PORTAL.equals(channel)) {
            blocked = inFlight;
        }
        Integer limit = advanceMonths(policy, channel);
        LocalDate payableFrom = payableFrom(period, limit);
        boolean beyond = beyondLimit(period, limit);
        boolean needsException = false;
        if (blocked == null && beyond) {
            if (PORTAL.equals(channel)) {
                blocked = advanceRefusal(period, limit);
            } else {
                needsException = approvedException(policy.getRef(), period.start(), due) == null;
            }
        }
        return new PaymentQuote(policy.getRef(), policy.getStatus(), channel, blocked == null, blocked, due,
                InsurerCurrency.code(), period.start(), period.end(), period.purpose(), paidTo(policy), period.end(),
                limit, payableFrom, needsException, mandate, suggested, PolicyWorkflow.PAYMENT_METHODS,
                STAFF.equals(channel), inFlight, exceptions);
    }

    // ── the confirmed command ───────────────────────────────────────────────────────────────────────

    /** The fields a caller confirms. {@code reference}, {@code exceptionRef} and {@code offMandateReason}: staff only. */
    record Command(BigDecimal amount, String currency, String method, String reference, LocalDate periodStart,
            String exceptionRef, String offMandateReason) {
    }

    /**
     * Collects one confirmed premium; returns the attempt (SETTLED, FAILED or still open at the provider). A replay of
     * the same key and request returns the attempt it started, whatever its outcome. The caller has checked who may
     * pay this policy in this channel.
     */
    @Transactional(noRollbackFor = IllegalArgumentException.class)
    public PaymentTransaction collect(String policyRef, String channel, String clientKey, JsonNode body,
            String actor) {
        String key = clientKey == null ? "" : clientKey.trim();
        if (key.isEmpty()) {
            throw new PreconditionRequiredException("Idempotency-Key", "Send an Idempotency-Key with each payment you"
                    + " confirm, and the same key when you retry it, so a repeat never collects twice.");
        }
        if (!KEY.matcher(key).matches()) {
            throw new InvalidFieldException("Idempotency-Key", "Idempotency-Key must be 1 to 64 letters, digits or . _ : -");
        }
        Command command = command(body, channel);
        String fingerprint = fingerprint(channel, policyRef, command);

        InsurancePolicy policy = policies.policy(policyRef);
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        Optional<PaymentTransaction> earlier = transactions.findByClientKeyForUpdate(policy.getRef(), key);
        if (earlier.isPresent()) {
            if (!fingerprint.equals(earlier.get().getRequestFingerprint())) {
                throw new IdempotencyConflictException(earlier.get().getId(), earlier.get().getStatus(),
                        "This Idempotency-Key was already used for a different payment on " + policy.getRef()
                                + ". Start a new payment to confirm different details.", null);
            }
            return earlier.get();
        }

        PolicyWorkflow.Period period = policies.assertPayable(policy);
        if (command.periodStart() != null && !command.periodStart().equals(period.start())) {
            throw new ConflictException("You confirmed the premium for the period from " + command.periodStart()
                    + ", but " + policy.getRef() + " is now paid to " + period.start().minusDays(1)
                    + " and its next premium is for the period from " + period.start()
                    + ". Nothing was collected: review the new period and confirm again if it is intended.");
        }
        BigDecimal due = premium(policy);
        if (due == null) {
            throw new IllegalArgumentException("Policy " + policy.getRef() + " has no agreed premium to collect.");
        }
        if (billing.outstandingFor(policy, period.start()).compareTo(due) != 0) {
            throw new IllegalArgumentException(partPaid(policy, period));
        }
        if (command.amount().compareTo(due) != 0) {
            throw new InvalidFieldException("amount", "The premium due for " + period.start() + " to " + period.end()
                    + " is " + InsurerCurrency.code() + " " + due.toPlainString() + "; you confirmed "
                    + InsurerCurrency.code() + " " + command.amount().toPlainString() + ". Nothing was collected.");
        }
        if (command.currency() != null && !InsurerCurrency.code().equalsIgnoreCase(command.currency())) {
            throw new InvalidFieldException("currency", "Premiums are collected in " + InsurerCurrency.code() + ".");
        }
        String inFlight = collectionInFlight(policy.getRef(), period.start());
        if (inFlight != null && PORTAL.equals(channel)) {
            throw new ConflictException(inFlight);
        }
        MandateView mandate = mandate(policy.getRef());
        boolean otherMethod = mandate != null && !mandate.method().equals(command.method());
        String offMandate = null;
        if (STAFF.equals(channel) && (otherMethod || inFlight != null)) {
            // Taken another way than the mandate, or while its collection is at the bank: only with a stated reason.
            if (command.offMandateReason() == null) {
                throw new InvalidFieldException("offMandateReason", inFlight != null
                        ? inFlight + " To record this premium anyway, say why it was taken another way."
                        : policy.getRef() + " is collected by " + label(mandate) + " (mandate " + mandate.ref()
                                + "). Record it by " + mandate.method() + ", or say why this premium was received by "
                                + command.method() + ".");
            }
            offMandate = command.offMandateReason();
        }
        String scope = STAFF.equals(channel) ? "MANUAL:" + command.method().toUpperCase(Locale.ROOT) : null;
        if (scope != null) {
            transactions.findByExternalReference(scope, command.reference()).ifPresent(used -> {
                throw new ConflictException("Reference " + command.reference() + " was already used for a "
                        + used.getPaymentMethod() + " premium on " + used.getPolicyRef() + " (transaction "
                        + used.getId() + ", " + used.getStatus().toLowerCase(Locale.ROOT) + "). Check the receipt;"
                        + " a different payment needs its own reference.");
            });
        }
        PaymentAdvanceException exception = null;
        Integer limit = advanceMonths(policy, channel);
        if (beyondLimit(period, limit)) {
            if (PORTAL.equals(channel)) {
                throw new IllegalArgumentException(advanceRefusal(period, limit));
            }
            exception = command.exceptionRef() == null ? null : usableException(policy.getRef(),
                    command.exceptionRef(), period.start(), due);
            if (exception == null) {
                throw new IllegalArgumentException("The premium for " + period.start() + " to " + period.end()
                        + " starts more than " + limit + " month(s) from today, the advance limit for "
                        + policy.getProduct() + ". Paying it now needs an advance exception approved by Finance"
                        + (command.exceptionRef() == null ? "." : "; " + command.exceptionRef()
                                + " is not an approved exception for this period and amount."));
            }
        }

        PaymentSettlementService.Confirmation confirmation = new PaymentSettlementService.Confirmation(channel, key,
                fingerprint, command.reference(), scope, exception == null ? null : exception.getId(), offMandate,
                due, period.start());
        PaymentSettlementService.PaymentInitiation result = settlement.initiate(policy.getRef(), command.method(),
                actor, STAFF.equals(channel), confirmation);
        PaymentTransaction tx = transactions.findById(result.transactionId())
                .orElseThrow(() -> new NotFoundException("Payment transaction not found"));
        if (!PaymentTransaction.FAILED.equals(tx.getStatus())) {
            if (offMandate != null) {
                history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(),
                        "Premium Off Mandate", policy.getStatus(), policy.getStatus(), "Premium for " + period.start()
                                + " received by " + command.method()
                                + (mandate == null ? "" : " instead of " + label(mandate) + " (" + mandate.ref() + ")")
                                + (inFlight == null ? "" : " while its collection was at the bank") + ": "
                                + offMandate, actor);
            }
        }
        return tx;
    }

    /**
     * The portal's checks for a card payment, which continues on the provider's page (NS-32): the same advance limit
     * and debit-in-flight block as {@link #collect}, and, when the screen sent them, the period and amount the
     * customer confirmed. An open card attempt is reused by the settlement service, so a second click starts nothing.
     */
    @Transactional(readOnly = true)
    public void assertPortalCheckout(String policyRef, JsonNode body) {
        InsurancePolicy policy = policies.policy(policyRef);
        PolicyWorkflow.Period period = policies.assertPayable(policy);
        String confirmedStart = text(body, "periodStart");
        if (confirmedStart != null && !confirmedStart.equals(period.start().toString())) {
            throw new ConflictException("You confirmed the premium for the period from " + confirmedStart + ", but "
                    + policy.getRef() + " is now paid to " + period.start().minusDays(1) + " and its next premium is"
                    + " for the period from " + period.start() + ". Nothing was collected: review it and confirm again.");
        }
        BigDecimal due = premium(policy);
        String amount = text(body, "amount");
        if (amount != null && due != null) {
            BigDecimal confirmed;
            try {
                confirmed = new BigDecimal(amount);
            } catch (NumberFormatException ex) {
                throw new InvalidFieldException("amount", "Amount must be a number.");
            }
            if (confirmed.compareTo(due) != 0) {
                throw new InvalidFieldException("amount", "The premium due is " + InsurerCurrency.code() + " "
                        + due.toPlainString() + "; you confirmed " + InsurerCurrency.code() + " "
                        + confirmed.toPlainString() + ". Nothing was collected.");
            }
        }
        String inFlight = collectionInFlight(policy.getRef(), period.start());
        if (inFlight != null) {
            throw new ConflictException(inFlight);
        }
        Integer limit = advanceMonths(policy, PORTAL);
        if (beyondLimit(period, limit)) {
            throw new IllegalArgumentException(advanceRefusal(period, limit));
        }
    }

    private Command command(JsonNode body, String channel) {
        JsonNode amountNode = body == null ? null : body.get("amount");
        if (amountNode == null || amountNode.isNull() || amountNode.asText().isBlank()) {
            throw new InvalidFieldException("amount", "Confirm the amount you are paying.");
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(amountNode.asText().trim());
        } catch (NumberFormatException ex) {
            throw new InvalidFieldException("amount", "The amount must be a number, e.g. 25.00.");
        }
        if (amount.signum() <= 0 || amount.scale() > 2) {
            throw new InvalidFieldException("amount", "The amount must be above zero with at most two decimals.");
        }
        amount = amount.setScale(2, RoundingMode.UNNECESSARY);
        String rawMethod = text(body, "method");
        if (rawMethod == null) {
            throw new InvalidFieldException("method", "Choose how the premium " + (STAFF.equals(channel)
                    ? "was received: " : "is paid: ") + String.join(", ", PolicyWorkflow.PAYMENT_METHODS) + ".");
        }
        String method = PolicyWorkflow.PAYMENT_METHODS.stream().filter(m -> m.equalsIgnoreCase(rawMethod))
                .findFirst().orElseThrow(() -> new InvalidFieldException("method", "Payment method must be one of "
                        + String.join(", ", PolicyWorkflow.PAYMENT_METHODS) + "."));
        String reference = null;
        String exceptionRef = null;
        String offMandate = null;
        if (STAFF.equals(channel)) {
            reference = text(body, "reference");
            if (reference == null) {
                throw new InvalidFieldException("reference", "Enter the reference the premium was received under"
                        + " (bank, wallet or receipt reference), so it can be matched and never recorded twice.");
            }
            if (!REFERENCE.matcher(reference).matches()) {
                throw new InvalidFieldException("reference", "A reference is 3 to 60 letters, digits, spaces"
                        + " or . / _ : # -");
            }
            exceptionRef = text(body, "exceptionRef");
            offMandate = text(body, "offMandateReason");
            if (offMandate != null && offMandate.length() > 500) {
                throw new InvalidFieldException("offMandateReason", "Keep the reason to 500 characters.");
            }
        }
        LocalDate periodStart = null;
        String period = text(body, "periodStart");
        if (period != null) {
            try {
                periodStart = LocalDate.parse(period);
            } catch (DateTimeParseException ex) {
                throw new InvalidFieldException("periodStart", "periodStart must be a date, e.g. 2027-01-07.");
            }
        }
        return new Command(amount, text(body, "currency"), method, reference, periodStart, exceptionRef, offMandate);
    }

    /** SHA-256 over what was confirmed: the same key may only ever mean this one request. */
    static String fingerprint(String channel, String policyRef, Command c) {
        String canonical = String.join("|", channel, policyRef, c.amount().toPlainString(), c.method(),
                nz(c.reference()), c.periodStart() == null ? "" : c.periodStart().toString(), nz(c.exceptionRef()),
                nz(c.offMandateReason()), c.currency() == null ? "" : c.currency().toUpperCase(Locale.ROOT));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ── advance exceptions ──────────────────────────────────────────────────────────────────────────

    public record ExceptionView(String ref, String policyRef, LocalDate periodStart, BigDecimal amount, String reason,
            String status, String requestedBy, java.time.LocalDateTime requestedAt, String decidedBy,
            java.time.LocalDateTime decidedAt, String decisionNote, Long usedByTransactionId) {
    }

    /** {periodStart?, reason}: staff ask to collect the policy's next period beyond the advance limit. */
    @Transactional
    public ExceptionView requestException(String policyRef, JsonNode body) {
        AppUser staff = security.authenticatedUser();
        staff.validateHasPermissionTo("UPDATE_POLICY");
        InsurancePolicy policy = policies.policy(policyRef);
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        PolicyWorkflow.Period period = policies.nextPeriod(policy);
        String asked = text(body, "periodStart");
        if (asked != null && !asked.equals(period.start().toString())) {
            throw new ConflictException(policy.getRef() + "'s next premium is for the period from " + period.start()
                    + ", not " + asked + ". Refresh and ask again.");
        }
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 10) {
            throw new InvalidFieldException("reason", "Say why this premium must be collected in advance"
                    + " (at least 10 characters); Finance decides on it.");
        }
        if (reason.length() > 500) {
            throw new InvalidFieldException("reason", "Keep the reason to 500 characters.");
        }
        Integer limit = advanceMonths(policy, STAFF);
        if (!beyondLimit(period, limit)) {
            throw new IllegalArgumentException("The premium for the period from " + period.start()
                    + " is within the advance limit and can be recorded without an exception.");
        }
        BigDecimal due = premium(policy);
        if (due == null) {
            throw new IllegalArgumentException("Policy " + policy.getRef() + " has no agreed premium to collect.");
        }
        boolean open = !em.createQuery("select x.id from PaymentAdvanceException x where x.policyRef = :p"
                        + " and x.periodStart = :s and x.status in :open", Long.class)
                .setParameter("p", policy.getRef()).setParameter("s", period.start())
                .setParameter("open", List.of(PaymentAdvanceException.REQUESTED, PaymentAdvanceException.APPROVED))
                .getResultList().isEmpty();
        if (open) {
            throw new ConflictException("An advance exception for " + policy.getRef() + " from " + period.start()
                    + " is already requested or approved.");
        }
        PaymentAdvanceException row = new PaymentAdvanceException(references.next("PAX-", 6,
                () -> references.highest("PaymentAdvanceException", "PAX-")), policy.getRef(), period.start(), due,
                reason, staff.getUsername());
        em.persist(row);
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Advance Exception Requested",
                policy.getStatus(), policy.getStatus(), row.getRef() + ": premium " + InsurerCurrency.code() + " "
                        + due.toPlainString() + " for " + period.start() + " to " + period.end() + ", beyond the "
                        + limit + "-month advance limit. " + reason, staff.getUsername());
        return view(row);
    }

    /** {approve, note}: a finance approver other than the requester decides. Approval collects nothing. */
    @Transactional
    public ExceptionView decideException(String ref, JsonNode body) {
        AppUser checker = security.authenticatedUser();
        checker.validateHasPermissionTo("APPROVE_PAYMENT_EXCEPTION");
        PaymentAdvanceException row = em.createQuery("select x from PaymentAdvanceException x where x.ref = :ref",
                        PaymentAdvanceException.class)
                .setParameter("ref", ref).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Advance exception " + ref + " not found"));
        if (checker.getUsername().equalsIgnoreCase(row.getRequestedBy())) {
            throw new NoAuthorizationException("You asked for exception " + ref + "; someone else must decide it.");
        }
        if (body == null || !body.has("approve") || !body.get("approve").isBoolean()) {
            throw new InvalidFieldException("approve", "Say whether you approve (true) or reject (false).");
        }
        boolean approve = body.get("approve").asBoolean();
        String note = text(body, "note");
        if (!approve && note == null) {
            throw new InvalidFieldException("note", "Say why the exception is rejected; the requester is told.");
        }
        row.decide(approve, note, checker.getUsername());
        InsurancePolicy policy = policies.policy(row.getPolicyRef());
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(),
                approve ? "Advance Exception Approved" : "Advance Exception Rejected", policy.getStatus(),
                policy.getStatus(), row.getRef() + (note == null ? "" : ": " + note), checker.getUsername());
        return view(row);
    }

    @Transactional(readOnly = true)
    public List<ExceptionView> listExceptions(String status, String policyRef) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("APPROVE_PAYMENT_EXCEPTION") && !user.hasPermissionTo("READ_PAYMENT")) {
            user.validateHasPermissionTo("UPDATE_POLICY");
        }
        return exceptions(policyRef, status);
    }

    private List<ExceptionView> exceptions(String policyRef, String status) {
        return em.createQuery("select x from PaymentAdvanceException x where (:p is null or x.policyRef = :p)"
                        + " and (:s is null or x.status = :s) order by x.id desc", PaymentAdvanceException.class)
                .setParameter("p", blankToNull(policyRef))
                .setParameter("s", blankToNull(status) == null ? null : status.trim().toUpperCase(Locale.ROOT))
                .setMaxResults(200)
                .getResultStream().map(PremiumCollectionService::view).toList();
    }

    private PaymentAdvanceException approvedException(String policyRef, LocalDate start, BigDecimal amount) {
        return em.createQuery("select x from PaymentAdvanceException x where x.policyRef = :p and x.periodStart = :s"
                        + " and x.status = :approved and x.amount = :a", PaymentAdvanceException.class)
                .setParameter("p", policyRef).setParameter("s", start)
                .setParameter("approved", PaymentAdvanceException.APPROVED).setParameter("a", amount)
                .getResultStream().findFirst().orElse(null);
    }

    private PaymentAdvanceException usableException(String policyRef, String ref, LocalDate start, BigDecimal amount) {
        PaymentAdvanceException row = em.createQuery("select x from PaymentAdvanceException x where x.ref = :ref",
                        PaymentAdvanceException.class)
                .setParameter("ref", ref.trim()).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream().findFirst().orElse(null);
        if (row == null || !row.getPolicyRef().equals(policyRef) || !row.getPeriodStart().equals(start)
                || row.getAmount().compareTo(amount) != 0 || !PaymentAdvanceException.APPROVED.equals(row.getStatus())) {
            return null;
        }
        // Bound to another attempt still open at the provider: that attempt uses it if it settles.
        boolean bound = em.createQuery("select count(t) from PaymentTransaction t where t.advanceExceptionId = :id"
                        + " and t.status not in :ended", Long.class)
                .setParameter("id", row.getId())
                .setParameter("ended", List.of(PaymentTransaction.FAILED, PaymentTransaction.EXPIRED))
                .getSingleResult() > 0;
        if (bound) {
            return null;
        }
        return row;
    }

    private static ExceptionView view(PaymentAdvanceException x) {
        return new ExceptionView(x.getRef(), x.getPolicyRef(), x.getPeriodStart(), x.getAmount(), x.getReason(),
                x.getStatus(), x.getRequestedBy(), x.getRequestedAt(), x.getDecidedBy(), x.getDecidedAt(),
                x.getDecisionNote(), x.getUsedByTransactionId());
    }

    // ── rules ───────────────────────────────────────────────────────────────────────────────────────

    /**
     * Months before it starts that a period may be paid in this channel: the product's servicing rule, else the
     * channel's control; null when the control is switched off (no limit).
     */
    Integer advanceMonths(InsurancePolicy policy, String channel) {
        Integer product = em.createQuery("select r.maxAdvanceMonths from ServicingRule r where r.product = :p",
                        Integer.class)
                .setParameter("p", policy.getProduct()).getResultStream().filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        if (product != null) {
            return Math.max(0, product);
        }
        ControlKey key = PORTAL.equals(channel) ? ControlKey.PAYMENT_ADVANCE_MONTHS_PORTAL
                : ControlKey.PAYMENT_ADVANCE_MONTHS_STAFF;
        if (!controls.isEnabled(key.key())) {
            return null;
        }
        return Math.max(0, controls.valueOf(key.key()).intValue());
    }

    /**
     * The first business date a period may be paid: its start less the limit in calendar months, or the month's last
     * day when that month is shorter (31 March less one month is 28 February). Null when there is no limit. The date
     * quoted, the refusal and its text all use this: counting forward from today instead gives other month-end dates.
     */
    private static LocalDate payableFrom(PolicyWorkflow.Period period, Integer limit) {
        return limit == null ? null : period.start().minusMonths(limit);
    }

    private static boolean beyondLimit(PolicyWorkflow.Period period, Integer limit) {
        LocalDate from = payableFrom(period, limit);
        return from != null && BusinessTime.today().isBefore(from);
    }

    private static String advanceRefusal(PolicyWorkflow.Period period, Integer limit) {
        return "Your next premium is for the period from " + period.start() + ". You can pay a premium at most "
                + limit + " month(s) before its period starts, so this one can be paid from "
                + payableFrom(period, limit) + ".";
    }

    private static String partPaid(InsurancePolicy policy, PolicyWorkflow.Period period) {
        return "Part of the premium for the period from " + period.start() + " on " + policy.getRef()
                + " is already allocated; collect the balance through Collections, not as a full premium.";
    }

    /** The debit order or wallet collection for this period that is with the bank or provider now, if any. */
    private String collectionInFlight(String policyRef, LocalDate start) {
        return em.createQuery("select c from CollectionInstruction c where c.policyRef = :p and c.periodStart = :s"
                        + " and c.status in :waiting", CollectionInstruction.class)
                .setParameter("p", policyRef).setParameter("s", start)
                .setParameter("waiting", List.of(CollectionInstruction.SUBMITTED, CollectionInstruction.PENDING))
                .getResultStream().findFirst()
                .map(c -> "The " + c.getChannel().toLowerCase(Locale.ROOT).replace('_', ' ') + " collection "
                        + c.getRef() + " for the period from " + start + " is with the bank ("
                        + c.getStatus().toLowerCase(Locale.ROOT) + "). Wait for its answer before taking this"
                        + " premium another way, so it is not collected twice.")
                .orElse(null);
    }

    private MandateView mandate(String policyRef) {
        return em.createQuery("select m from CollectionMandate m where m.activePolicyRef = :p",
                        CollectionMandate.class)
                .setParameter("p", policyRef).getResultStream().findFirst()
                .map(m -> new MandateView(m.getRef(), m.getChannel(), m.getInstitution(),
                        CollectionMandate.MOBILE_WALLET.equals(m.getChannel())
                                && PolicyWorkflow.PAYMENT_METHODS.contains(m.getInstitution())
                                ? m.getInstitution() : "Bank EFT"))
                .orElse(null);
    }

    private static String label(MandateView mandate) {
        return CollectionMandate.DEBIT_ORDER.equals(mandate.channel()) ? "debit order at " + mandate.institution()
                : mandate.institution() + " wallet";
    }

    /** Paid to: the one calculation the policy account and the claim's event-cover view show too (NS-33). */
    private LocalDate paidTo(InsurancePolicy policy) {
        return billing.paidTo(policy);
    }

    private static BigDecimal premium(InsurancePolicy policy) {
        BigDecimal premium = policy.getPremium();
        return premium == null || premium.signum() <= 0 ? null : premium.setScale(2, RoundingMode.HALF_UP);
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }
}
