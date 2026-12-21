package com.nsurely.distribution;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** NS-SH06-004: one intermediary's share of a policy's commission. The shares in force on a day add up to 100. */
@Entity
@Table(name = "dist_commission_split")
public class CommissionSplit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "policy_ref", nullable = false, length = 20)
    private String policyRef;

    @Column(name = "intermediary_ref", nullable = false, length = 20)
    private String intermediaryRef;

    @Column(name = "share_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal sharePercent;

    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;

    @Column(name = "effective_to")
    private LocalDate effectiveTo;

    @Column(name = "recorded_by", nullable = false, length = 100)
    private String recordedBy;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    protected CommissionSplit() {
    }

    CommissionSplit(String policyRef, String intermediaryRef, BigDecimal sharePercent, LocalDate effectiveFrom,
            String recordedBy) {
        this.policyRef = policyRef;
        this.intermediaryRef = intermediaryRef;
        this.sharePercent = sharePercent;
        this.effectiveFrom = effectiveFrom;
        this.recordedBy = recordedBy;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }

    public String getIntermediaryRef() {
        return intermediaryRef;
    }

    public BigDecimal getSharePercent() {
        return sharePercent;
    }
}
