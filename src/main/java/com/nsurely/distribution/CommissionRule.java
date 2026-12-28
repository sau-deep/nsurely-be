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
import java.util.Set;

/**
 * Commission rates for a product sold by one type of intermediary, from a date. Rules are never edited; a new rate is
 * a new rule.
 *
 * <p>NS-01 / NS-12: a rule is proposed by one person ({@link #PENDING}) and approved by another ({@link #APPROVED}).
 * It names a live catalogue product, or a draft product configuration by its stable reference ({@code configRef}),
 * in which case it is {@code awaitingRelease} until that configuration goes on sale and activates in the release
 * transaction. Only an {@link #ACTIVE} rule, or an approved one that is released and due, is used for accrual: the one
 * with the latest effective date on or before the premium's date. A rejected rule keeps its record but no live key.
 */
@Entity
@Table(name = "dist_commission_rule")
public class CommissionRule {

    public static final String PENDING = "PENDING_APPROVAL";
    public static final String APPROVED = "APPROVED";
    public static final String ACTIVE = "ACTIVE";
    public static final String REJECTED = "REJECTED";

    /** The statuses that hold a live key: no two of them for one product and type may start on the same day. */
    static final Set<String> LIVE = Set.of(PENDING, APPROVED, ACTIVE);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String product;

    @Column(name = "intermediary_type", nullable = false, length = 20)
    private String intermediaryType;

    @Column(name = "initial_rate_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal initialRatePercent;

    @Column(name = "renewal_rate_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal renewalRatePercent;

    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;

    @Column(name = "effective_to")
    private LocalDate effectiveTo;

    @Column(name = "created_by", nullable = false, length = 100)
    private String createdBy;

    @Column(name = "created_by_id")
    private Long createdById;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(nullable = false, length = 20)
    private String status = ACTIVE;

    @Column(name = "config_ref", length = 20)
    private String configRef;

    @Column(name = "awaiting_release", nullable = false)
    private boolean awaitingRelease;

    @Column(name = "version_no", nullable = false)
    private int versionNo = 1;

    @Column(length = 500)
    private String reason;

    @Column(name = "approved_by", length = 100)
    private String approvedBy;

    @Column(name = "approved_by_id")
    private Long approvedById;

    @Column(name = "approved_at")
    private LocalDateTime approvedAt;

    @Column(name = "decision_note", length = 500)
    private String decisionNote;

    @Column(name = "activated_at")
    private LocalDateTime activatedAt;

    @Column(name = "live_key", unique = true, length = 160)
    private String liveKey;

    @jakarta.persistence.Version
    @Column(name = "lock_version", nullable = false)
    private int lockVersion;

    protected CommissionRule() {
    }

    /** A rule as recorded before NS-12 (and by tests that seed rates directly): in force from its date. */
    CommissionRule(String product, String intermediaryType, BigDecimal initialRatePercent,
            BigDecimal renewalRatePercent, LocalDate effectiveFrom, String actor) {
        this.product = product;
        this.intermediaryType = intermediaryType;
        this.initialRatePercent = initialRatePercent;
        this.renewalRatePercent = renewalRatePercent;
        this.effectiveFrom = effectiveFrom;
        this.createdBy = actor;
        this.createdAt = LocalDateTime.now();
        this.status = ACTIVE;
        this.activatedAt = this.createdAt;
        this.liveKey = key(product, intermediaryType, effectiveFrom);
    }

    /** NS-12: a proposal waiting for a second person. */
    static CommissionRule proposed(String product, String configRef, boolean awaitingRelease, String intermediaryType,
            BigDecimal initial, BigDecimal renewal, LocalDate from, int versionNo, String reason, String actor,
            Long actorId) {
        CommissionRule rule = new CommissionRule(product, intermediaryType, initial, renewal, from, actor);
        rule.status = PENDING;
        rule.activatedAt = null;
        rule.configRef = configRef;
        rule.awaitingRelease = awaitingRelease;
        rule.versionNo = versionNo;
        rule.reason = reason;
        rule.createdById = actorId;
        return rule;
    }

    static String key(String product, String type, LocalDate from) {
        return product + "|" + type + "|" + from;
    }

    void approve(String actor, Long actorId, String note) {
        this.status = APPROVED;
        this.approvedBy = actor;
        this.approvedById = actorId;
        this.approvedAt = LocalDateTime.now();
        this.decisionNote = note;
    }

    void reject(String actor, Long actorId, String note) {
        this.status = REJECTED;
        this.approvedBy = actor;
        this.approvedById = actorId;
        this.approvedAt = LocalDateTime.now();
        this.decisionNote = note;
        this.liveKey = null;
    }

    void activate() {
        this.status = ACTIVE;
        this.activatedAt = LocalDateTime.now();
    }

    /**
     * The configuration this rule waits for went on sale as {@code releasedProduct}: the rule names the released
     * product. Its date is kept; no premium of that product can exist before the release.
     */
    void released(String releasedProduct) {
        this.product = releasedProduct;
        this.awaitingRelease = false;
        if (liveKey != null) {
            this.liveKey = key(product, intermediaryType, effectiveFrom);
        }
    }

    /** A later rule took over from {@code nextFrom}: this one's range ends the day before. */
    void supersededFrom(LocalDate nextFrom) {
        LocalDate end = nextFrom.minusDays(1);
        if (effectiveTo == null || effectiveTo.isAfter(end)) {
            this.effectiveTo = end;
        }
    }

    /** Usable for accrual on {@code day}: active, or approved, released and due. */
    boolean inForceOn(LocalDate day) {
        return !effectiveFrom.isAfter(day)
                && (ACTIVE.equals(status) || (APPROVED.equals(status) && !awaitingRelease));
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

    public BigDecimal getInitialRatePercent() {
        return initialRatePercent;
    }

    public BigDecimal getRenewalRatePercent() {
        return renewalRatePercent;
    }

    public LocalDate getEffectiveFrom() {
        return effectiveFrom;
    }

    public LocalDate getEffectiveTo() {
        return effectiveTo;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public Long getCreatedById() {
        return createdById;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public String getStatus() {
        return status;
    }

    public String getConfigRef() {
        return configRef;
    }

    public boolean isAwaitingRelease() {
        return awaitingRelease;
    }

    public int getVersionNo() {
        return versionNo;
    }

    public String getReason() {
        return reason;
    }

    public String getApprovedBy() {
        return approvedBy;
    }

    public Long getApprovedById() {
        return approvedById;
    }

    public LocalDateTime getApprovedAt() {
        return approvedAt;
    }

    public String getDecisionNote() {
        return decisionNote;
    }

    public LocalDateTime getActivatedAt() {
        return activatedAt;
    }
}
