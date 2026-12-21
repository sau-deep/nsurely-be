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

/**
 * NS-SH06-004: override commission earned by an intermediary on business written below it in the hierarchy.
 *
 * <p>An override is <em>additional</em> entitlement for the upline, not a share carved out of the writing
 * intermediary's commission — the writer is paid in full and each ancestor is paid its own rate on the same
 * premium. The rule is keyed by product, the recipient's own intermediary type and the tier it sits at
 * ({@code 1} = the writer's immediate parent, {@code 2} = that one's parent, and so on), so a hierarchy can pay
 * different rates at different levels, which is what "intermediary level" in NS-SH06-002 means.
 *
 * <p>Like {@link CommissionRule}, a rule is never edited: a new rate is a new rule, and the one in force on a day
 * is the one with the latest effective date on or before it. Rates here are a configuration boundary, not approved
 * contractual terms — decision D08 owns the terms themselves.
 */
@Entity
@Table(name = "dist_commission_override_rule")
public class CommissionOverrideRule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String product;

    /** The type of the intermediary that receives the override, not of the one that wrote the business. */
    @Column(name = "intermediary_type", nullable = false, length = 20)
    private String intermediaryType;

    /** Steps above the writing intermediary: 1 is its immediate parent. */
    @Column(nullable = false)
    private int tier;

    @Column(name = "initial_rate_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal initialRatePercent;

    @Column(name = "renewal_rate_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal renewalRatePercent;

    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;

    @Column(name = "created_by", nullable = false, length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected CommissionOverrideRule() {
    }

    CommissionOverrideRule(String product, String intermediaryType, int tier, BigDecimal initialRatePercent,
            BigDecimal renewalRatePercent, LocalDate effectiveFrom, String actor) {
        this.product = product;
        this.intermediaryType = intermediaryType;
        this.tier = tier;
        this.initialRatePercent = initialRatePercent;
        this.renewalRatePercent = renewalRatePercent;
        this.effectiveFrom = effectiveFrom;
        this.createdBy = actor;
        this.createdAt = LocalDateTime.now();
    }

    /** The rate for a premium on this basis: {@link Commission#INITIAL} or {@link Commission#RENEWAL}. */
    BigDecimal rateFor(String basis) {
        return Commission.INITIAL.equals(basis) ? initialRatePercent : renewalRatePercent;
    }

    public Long getId() {
        return id;
    }

    public String getProduct() {
        return product;
    }

    public String getIntermediaryType() {
        return intermediaryType;
    }

    public int getTier() {
        return tier;
    }

    public BigDecimal getInitialRatePercent() {
        return initialRatePercent;
    }

    public BigDecimal getRenewalRatePercent() {
        return renewalRatePercent;
    }

    public LocalDate getEffectiveFrom() {
        return effectiveFrom;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
