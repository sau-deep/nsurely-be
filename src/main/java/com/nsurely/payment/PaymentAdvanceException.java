package com.nsurely.payment;

import com.nsurely.common.exception.ConflictException;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * NS-20: permission to collect one premium period that starts beyond the advance limit. Requested by the person who
 * records the payment, decided by a different finance approver, and used by exactly one payment for that period and
 * amount. It never collects anything by itself.
 */
@Entity
@Table(name = "payment_advance_exception")
public class PaymentAdvanceException {

    public static final String REQUESTED = "REQUESTED";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";
    public static final String USED = "USED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_ref", nullable = false, unique = true, length = 20)
    private String ref;

    @Column(name = "policy_ref", nullable = false, length = 20)
    private String policyRef;

    @Column(name = "period_start", nullable = false)
    private LocalDate periodStart;

    @Column(nullable = false, precision = 15, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 500)
    private String reason;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "requested_by", nullable = false, length = 100)
    private String requestedBy;

    @Column(name = "requested_at", nullable = false)
    private LocalDateTime requestedAt;

    @Column(name = "decided_by", length = 100)
    private String decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    @Column(name = "decision_note", length = 500)
    private String decisionNote;

    @Column(name = "used_by_transaction_id")
    private Long usedByTransactionId;

    @Version
    @Column(name = "lock_version", nullable = false)
    private int lockVersion;

    protected PaymentAdvanceException() {
    }

    PaymentAdvanceException(String ref, String policyRef, LocalDate periodStart, BigDecimal amount, String reason,
            String requestedBy) {
        this.ref = ref;
        this.policyRef = policyRef;
        this.periodStart = periodStart;
        this.amount = amount;
        this.reason = reason;
        this.requestedBy = requestedBy;
        this.requestedAt = LocalDateTime.now();
        this.status = REQUESTED;
    }

    void decide(boolean approve, String note, String checker) {
        if (!REQUESTED.equals(status)) {
            throw new ConflictException("Exception " + ref + " is already " + status.toLowerCase() + ".");
        }
        this.status = approve ? APPROVED : REJECTED;
        this.decisionNote = note;
        this.decidedBy = checker;
        this.decidedAt = LocalDateTime.now();
    }

    void use(Long transactionId) {
        if (!APPROVED.equals(status)) {
            throw new ConflictException("Exception " + ref + " is " + status.toLowerCase() + " and cannot be used.");
        }
        this.status = USED;
        this.usedByTransactionId = transactionId;
    }

    public Long getId() {
        return id;
    }

    public String getRef() {
        return ref;
    }

    public String getPolicyRef() {
        return policyRef;
    }

    public LocalDate getPeriodStart() {
        return periodStart;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getReason() {
        return reason;
    }

    public String getStatus() {
        return status;
    }

    public String getRequestedBy() {
        return requestedBy;
    }

    public LocalDateTime getRequestedAt() {
        return requestedAt;
    }

    public String getDecidedBy() {
        return decidedBy;
    }

    public LocalDateTime getDecidedAt() {
        return decidedAt;
    }

    public String getDecisionNote() {
        return decisionNote;
    }

    public Long getUsedByTransactionId() {
        return usedByTransactionId;
    }
}
