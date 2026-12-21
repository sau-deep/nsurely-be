package com.nsurely.payment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Set;

/**
 * One attempt to collect a premium through a payment provider (spec 13 §3). Separate from the premium payment, which
 * is the accounting fact: a period may have several attempts and at most one successful payment (S-7).
 *
 * <pre>
 *   CREATED ─▶ REDIRECTED ─▶ PENDING_VERIFICATION ─┬─▶ SETTLED   (policy activated)
 *                                                  ├─▶ FAILED
 *                                                  └─▶ EXPIRED
 *   SETTLED ─▶ RETURNED (unpaid return) | REVERSED (reversal or chargeback)
 * </pre>
 */
@Entity
// The keys migration 265 creates, declared here too: a confirmation key is unique per policy, and an external
// reference once per method scope.
@Table(name = "payment_transaction", uniqueConstraints = {
        @UniqueConstraint(name = "uk_payment_tx_client_key", columnNames = {"policy_ref", "client_key"}),
        @UniqueConstraint(name = "uk_payment_tx_external_ref", columnNames = {"reference_scope", "external_reference"})})
public class PaymentTransaction {

    public static final String CREATED = "CREATED";
    public static final String REDIRECTED = "REDIRECTED";
    public static final String PENDING_VERIFICATION = "PENDING_VERIFICATION";
    public static final String SETTLED = "SETTLED";
    public static final String FAILED = "FAILED";
    public static final String EXPIRED = "EXPIRED";
    /** Settled, then returned or charged back by the provider (NS-SH04-002): the money did not stay. */
    public static final String RETURNED = "RETURNED";
    /** Settled, then reversed or charged back by the payer's bank (NS-SH04-002), distinct from an unpaid return. */
    public static final String REVERSED = "REVERSED";
    public static final Set<String> TERMINAL = Set.of(SETTLED, FAILED, EXPIRED, RETURNED, REVERSED);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "policy_ref", nullable = false, length = 20)
    private String policyRef;

    @Column(name = "customer_ref", length = 20)
    private String customerRef;

    @Column(nullable = false, length = 20)
    private String provider;

    @Column(name = "payment_method", nullable = false, length = 40)
    private String paymentMethod;

    @Column(name = "provider_token", unique = true, length = 120)
    private String providerToken;

    @Column(name = "provider_reference", nullable = false, unique = true, length = 120)
    private String providerReference;

    @Column(name = "idempotency_key", nullable = false, unique = true, length = 80)
    private String idempotencyKey;

    @Column(nullable = false, precision = 15, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false, length = 30)
    private String purpose;

    @Column(name = "period_start", nullable = false)
    private LocalDate periodStart;

    @Column(name = "period_end", nullable = false)
    private LocalDate periodEnd;

    @Column(nullable = false, length = 30)
    private String status;

    @Column(name = "redirect_url", length = 500)
    private String redirectUrl;

    @Column(name = "provider_result_code", length = 20)
    private String providerResultCode;

    @Column(name = "provider_result_text", length = 500)
    private String providerResultText;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "created_by", nullable = false, length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "redirected_at")
    private LocalDateTime redirectedAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "settled_at")
    private LocalDateTime settledAt;

    @Column(name = "last_verified_at")
    private LocalDateTime lastVerifiedAt;

    @Column(name = "verify_attempts", nullable = false)
    private int verifyAttempts;

    @Column(name = "settled_via", length = 20)
    private String settledVia;

    @Column(name = "premium_payment_id")
    private Long premiumPaymentId;

    /** NS-20 / NS-32: STAFF or PORTAL for a confirmed premium; null for checkout, collections and older rows. */
    @Column(length = 20)
    private String channel;

    /** The caller's Idempotency-Key for one intentional payment, unique per policy. */
    @Column(name = "client_key", length = 64)
    private String clientKey;

    /** SHA-256 of what the caller confirmed (amount, method, reference, period, exception). */
    @Column(name = "request_fingerprint", length = 64)
    private String requestFingerprint;

    /** The reference the money was received under (bank or wallet reference), unique within its scope. */
    @Column(name = "external_reference", length = 60)
    private String externalReference;

    @Column(name = "reference_scope", length = 40)
    private String referenceScope;

    @Column(name = "advance_exception_id")
    private Long advanceExceptionId;

    @Column(name = "off_mandate_reason", length = 500)
    private String offMandateReason;

    /** Reconciliation: sweep passes that failed with an error, the earliest next pass, and the last error. */
    @Column(name = "sweep_attempts", nullable = false)
    private int sweepAttempts;

    @Column(name = "next_sweep_at")
    private LocalDateTime nextSweepAt;

    @Column(name = "last_sweep_error", length = 500)
    private String lastSweepError;

    /** Null while reconciliation runs normally; EXCEPTION once it is with Finance (no more automatic passes). */
    @Column(name = "reconciliation_state", length = 20)
    private String reconciliationState;

    @Version
    @Column(nullable = false)
    private long version;

    public static final String RECONCILIATION_EXCEPTION = "EXCEPTION";

    protected PaymentTransaction() {
    }

    /** NS-20 / NS-32: the confirmed command this attempt carries out. */
    void confirmed(String channel, String clientKey, String fingerprint, String externalReference,
            String referenceScope, Long advanceExceptionId, String offMandateReason) {
        this.channel = channel;
        this.clientKey = clientKey;
        this.requestFingerprint = fingerprint;
        this.externalReference = externalReference;
        this.referenceScope = externalReference == null ? null : referenceScope;
        this.advanceExceptionId = advanceExceptionId;
        this.offMandateReason = offMandateReason;
    }

    /** A sweep pass failed with an error: retry after {@code next}, or hand to Finance once {@code exhausted}. */
    void sweepFailed(String error, LocalDateTime next, boolean exhausted) {
        this.sweepAttempts++;
        this.lastSweepError = error == null ? null : error.length() <= 500 ? error : error.substring(0, 500);
        this.nextSweepAt = next;
        if (exhausted) {
            this.reconciliationState = RECONCILIATION_EXCEPTION;
        }
    }

    /** Reconciliation could not reach a verified answer; Finance decides. The status is left as the provider said. */
    void reconciliationException(String error) {
        this.lastSweepError = error == null ? null : error.length() <= 500 ? error : error.substring(0, 500);
        this.reconciliationState = RECONCILIATION_EXCEPTION;
    }

    PaymentTransaction(String policyRef, String customerRef, String provider, String paymentMethod,
            String providerReference, String idempotencyKey, BigDecimal amount, String currency, String purpose,
            LocalDate periodStart, LocalDate periodEnd, LocalDateTime expiresAt, String createdBy) {
        this.policyRef = policyRef;
        this.customerRef = customerRef;
        this.provider = provider;
        this.paymentMethod = paymentMethod;
        this.providerReference = providerReference;
        this.idempotencyKey = idempotencyKey;
        this.amount = amount;
        this.currency = currency;
        this.purpose = purpose;
        this.periodStart = periodStart;
        this.periodEnd = periodEnd;
        this.expiresAt = expiresAt;
        this.createdBy = createdBy;
        this.createdAt = LocalDateTime.now();
        this.status = CREATED;
    }

    public boolean isTerminal() {
        return TERMINAL.contains(status);
    }

    void redirected(String token, String url, LocalDateTime expires) {
        this.providerToken = token;
        this.redirectUrl = url;
        this.redirectedAt = LocalDateTime.now();
        if (expires != null) {
            this.expiresAt = expires;
        }
        this.status = REDIRECTED;
    }

    void inline(String token) {
        this.providerToken = token;
        this.status = PENDING_VERIFICATION;
    }

    void markPendingVerification() {
        this.status = PENDING_VERIFICATION;
    }

    void verified(String code, String text) {
        this.verifyAttempts++;
        this.lastVerifiedAt = LocalDateTime.now();
        this.providerResultCode = code;
        this.providerResultText = text;
    }

    void settle(Long premiumPaymentId, String via) {
        this.premiumPaymentId = premiumPaymentId;
        this.settledVia = via;
        this.settledAt = LocalDateTime.now();
        this.status = SETTLED;
    }

    void fail(String reason) {
        this.failureReason = reason;
        this.status = FAILED;
    }

    /** The provider took the settled money back. Settlement was real once, so the record keeps it; the status says it did not last. */
    public void returned(String reason) {
        if (!SETTLED.equals(status)) {
            throw new IllegalStateException("Only a settled payment can be returned; this one is " + status + ".");
        }
        this.failureReason = reason;
        this.status = RETURNED;
    }

    /** The payer's bank reversed or charged back the settled money: kept as settled once, now reversed. */
    public void reversed(String reason) {
        if (!SETTLED.equals(status)) {
            throw new IllegalStateException("Only a settled payment can be reversed; this one is " + status + ".");
        }
        this.failureReason = reason;
        this.status = REVERSED;
    }

    void expire(String reason) {
        this.failureReason = reason;
        this.status = EXPIRED;
    }

    public Long getId() {
        return id;
    }

    public String getPolicyRef() {
        return policyRef;
    }

    public String getCustomerRef() {
        return customerRef;
    }

    public String getProvider() {
        return provider;
    }

    public String getPaymentMethod() {
        return paymentMethod;
    }

    public String getProviderToken() {
        return providerToken;
    }

    public String getProviderReference() {
        return providerReference;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getPurpose() {
        return purpose;
    }

    public LocalDate getPeriodStart() {
        return periodStart;
    }

    public LocalDate getPeriodEnd() {
        return periodEnd;
    }

    public String getStatus() {
        return status;
    }

    public String getRedirectUrl() {
        return redirectUrl;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public String getProviderResultText() {
        return providerResultText;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    public LocalDateTime getSettledAt() {
        return settledAt;
    }

    public int getVerifyAttempts() {
        return verifyAttempts;
    }

    public String getSettledVia() {
        return settledVia;
    }

    public Long getPremiumPaymentId() {
        return premiumPaymentId;
    }

    public String getChannel() {
        return channel;
    }

    public String getClientKey() {
        return clientKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public String getExternalReference() {
        return externalReference;
    }

    public Long getAdvanceExceptionId() {
        return advanceExceptionId;
    }

    public String getOffMandateReason() {
        return offMandateReason;
    }

    public int getSweepAttempts() {
        return sweepAttempts;
    }

    public LocalDateTime getNextSweepAt() {
        return nextSweepAt;
    }

    public String getLastSweepError() {
        return lastSweepError;
    }

    public String getReconciliationState() {
        return reconciliationState;
    }
}
