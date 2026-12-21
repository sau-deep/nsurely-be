package com.nsurely.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/**
 * Someone a policy pays out to (demo server Beneficiary, at most five per policy). A claim's payee is the
 * beneficiary named as the claimant, else the primary one, else the first.
 */
@Entity
@Table(name = "ins_policy_beneficiary")
public class PolicyBeneficiary {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "policy_id", nullable = false)
    private InsurancePolicy policy;

    @Column(name = "full_name", nullable = false, length = 200)
    private String fullName;

    @Column(nullable = false, length = 80)
    private String relationship;

    @Column(name = "national_id", length = 40)
    private String nationalId;

    /** The party record this beneficiary is, when they are already a customer (NS-IL01-002). */
    @Column(name = "party_ref", length = 20)
    private String partyRef;

    @Column(length = 40)
    private String mobile;

    @Column(name = "payout_method", length = 80)
    private String payoutMethod;

    @Column(name = "account_ref", length = 80)
    private String accountRef;

    @Column(name = "is_primary", nullable = false)
    private boolean primary;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    // NS-DAT-002: a designation is dated, never deleted. It applies from effectiveFrom (inclusive) until
    // removedFrom (exclusive); recordedAt / removedAt are when the system learned of each. Rows from before
    // dating have no effectiveFrom and count from the policy's start.
    @Column(name = "effective_from", updatable = false)
    private java.time.LocalDate effectiveFrom;

    @Column(name = "recorded_at", updatable = false)
    private java.time.LocalDateTime recordedAt;

    @Column(name = "removed_from")
    private java.time.LocalDate removedFrom;

    @Column(name = "removed_by", length = 100)
    private String removedBy;

    @Column(name = "removed_at")
    private java.time.LocalDateTime removedAt;

    // NS-SH01-005: a payout account entered by one person is not verified until someone else confirms it.
    @Column(name = "payout_entered_by", length = 100)
    private String payoutEnteredBy;

    @Column(name = "payout_verified_by", length = 100)
    private String payoutVerifiedBy;

    @Column(name = "payout_verified_at")
    private java.time.LocalDateTime payoutVerifiedAt;

    protected PolicyBeneficiary() {
    }

    public PolicyBeneficiary(InsurancePolicy policy, int displayOrder) {
        this.policy = policy;
        this.displayOrder = displayOrder;
        this.effectiveFrom = com.nsurely.common.BusinessTime.today();
        this.recordedAt = java.time.LocalDateTime.now().withNano(0);
    }

    /** Ends the designation from {@code from} (exclusive of that day onwards). The row is kept, never deleted. */
    void remove(java.time.LocalDate from, String by) {
        this.removedFrom = from;
        this.removedBy = by;
        this.removedAt = java.time.LocalDateTime.now().withNano(0);
        this.primary = false;
    }

    /** Whether this person was a designated beneficiary on {@code date}. */
    public boolean inForceOn(java.time.LocalDate date) {
        return (effectiveFrom == null || !effectiveFrom.isAfter(date)) && (removedFrom == null || removedFrom.isAfter(date));
    }

    public java.time.LocalDate getEffectiveFrom() {
        return effectiveFrom;
    }

    public java.time.LocalDate getRemovedFrom() {
        return removedFrom;
    }

    public String getRemovedBy() {
        return removedBy;
    }

    public Long getId() {
        return id;
    }

    public InsurancePolicy getPolicy() {
        return policy;
    }

    public String getFullName() {
        return fullName;
    }

    public void setFullName(String fullName) {
        this.fullName = fullName;
    }

    public String getRelationship() {
        return relationship;
    }

    public void setRelationship(String relationship) {
        this.relationship = relationship;
    }

    public String getNationalId() {
        return nationalId;
    }

    public void setNationalId(String nationalId) {
        this.nationalId = nationalId;
    }

    public String getPartyRef() {
        return partyRef;
    }

    public void setPartyRef(String partyRef) {
        this.partyRef = partyRef;
    }

    public String getMobile() {
        return mobile;
    }

    public void setMobile(String mobile) {
        this.mobile = mobile;
    }

    public String getPayoutMethod() {
        return payoutMethod;
    }

    public void setPayoutMethod(String payoutMethod) {
        this.payoutMethod = payoutMethod;
    }

    public String getAccountRef() {
        return accountRef;
    }

    public void setAccountRef(String accountRef) {
        this.accountRef = accountRef;
    }

    public String getPayoutEnteredBy() {
        return payoutEnteredBy;
    }

    void payoutEnteredBy(String actor) {
        this.payoutEnteredBy = actor;
    }

    public String getPayoutVerifiedBy() {
        return payoutVerifiedBy;
    }

    /** True when someone other than the person who entered the account has confirmed it. */
    public boolean payoutIndependentlyVerified() {
        return payoutVerifiedBy != null && !payoutVerifiedBy.isBlank()
                && (payoutEnteredBy == null || !payoutVerifiedBy.equalsIgnoreCase(payoutEnteredBy));
    }

    void verifyPayout(String verifier) {
        if (accountRef == null || accountRef.isBlank()) {
            throw new IllegalArgumentException("This beneficiary has no payout account to verify.");
        }
        if (verifier != null && verifier.equalsIgnoreCase(payoutEnteredBy)) {
            throw new com.nsurely.security.exception.NoAuthorizationException(
                    "You entered this payout account, so someone else verifies it.");
        }
        this.payoutVerifiedBy = verifier;
        this.payoutVerifiedAt = java.time.LocalDateTime.now().withNano(0);
    }

    public boolean isPrimary() {
        return primary;
    }

    public void setPrimary(boolean primary) {
        this.primary = primary;
    }

    public int getDisplayOrder() {
        return displayOrder;
    }
}
