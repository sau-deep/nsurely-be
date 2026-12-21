package com.nsurely.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * NS-SH05-003/006: one benefit and one payee on a claim. An income-protection line also carries the instalment date.
 * The lines of a claim add up to at most the claim amount.
 */
@Entity
@Table(name = "clm_benefit_line")
public class ClaimBenefitLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "claim_ref", nullable = false, length = 20)
    private String claimRef;

    @Column(name = "line_no", nullable = false)
    private int lineNo;

    @Column(nullable = false, length = 80)
    private String benefit;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "payee_name", length = 200)
    private String payeeName;

    @Column(name = "payee_account", length = 80)
    private String payeeAccount;

    @Column(name = "due_date")
    private LocalDate dueDate;

    @Column(name = "recorded_by", nullable = false, length = 100)
    private String recordedBy;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    protected ClaimBenefitLine() {
    }

    ClaimBenefitLine(String claimRef, int lineNo, String benefit, BigDecimal amount, String payeeName,
            String payeeAccount, LocalDate dueDate, String recordedBy) {
        this.claimRef = claimRef;
        this.lineNo = lineNo;
        this.benefit = benefit;
        this.amount = amount;
        this.payeeName = payeeName;
        this.payeeAccount = payeeAccount;
        this.dueDate = dueDate;
        this.recordedBy = recordedBy;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }

    public int getLineNo() {
        return lineNo;
    }

    public String getBenefit() {
        return benefit;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getPayeeName() {
        return payeeName;
    }

    public String getPayeeAccount() {
        return payeeAccount;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }
}
