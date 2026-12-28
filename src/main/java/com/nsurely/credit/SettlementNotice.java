package com.nsurely.credit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * A lender settlement notice that was not applied (IL05 workspace): unknown loan, a conflicting settlement, or a
 * settlement the rules blocked. The notice is kept so the desk can see what the lender sent.
 */
@Entity
@Table(name = "crd_settlement_notice")
public class SettlementNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_ref", nullable = false, unique = true, length = 20)
    private String ref;

    @Column(name = "lender_ref", nullable = false, length = 20)
    private String lenderRef;

    @Column(name = "lender_loan_id", nullable = false, length = 60)
    private String lenderLoanId;

    @Column(name = "loan_ref", length = 20)
    private String loanRef;

    @Column(name = "settlement_reference", length = 80)
    private String settlementReference;

    @Column(name = "file_reference", length = 60)
    private String fileReference;

    @Column(nullable = false, length = 20)
    private String outcome;

    @Column(nullable = false, length = 500)
    private String reason;

    @Column(name = "received_at", nullable = false)
    private LocalDateTime receivedAt;

    protected SettlementNotice() {
    }

    SettlementNotice(String ref, String lenderRef, String lenderLoanId, String loanRef, String settlementReference,
            String fileReference, String outcome, String reason) {
        this.ref = ref;
        this.lenderRef = lenderRef;
        this.lenderLoanId = lenderLoanId;
        this.loanRef = loanRef;
        this.settlementReference = settlementReference;
        this.fileReference = fileReference;
        this.outcome = outcome;
        this.reason = reason;
        this.receivedAt = LocalDateTime.now().withNano(0);
    }

    public String getRef() {
        return ref;
    }

    public String getLenderRef() {
        return lenderRef;
    }

    public String getLenderLoanId() {
        return lenderLoanId;
    }

    public String getLoanRef() {
        return loanRef;
    }

    public String getSettlementReference() {
        return settlementReference;
    }

    public String getFileReference() {
        return fileReference;
    }

    public String getOutcome() {
        return outcome;
    }

    public String getReason() {
        return reason;
    }

    public LocalDateTime getReceivedAt() {
        return receivedAt;
    }
}
