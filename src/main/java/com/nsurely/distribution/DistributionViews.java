package com.nsurely.distribution;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public final class DistributionViews {

    private DistributionViews() {
    }

    public record IntermediaryView(
            String ref,
            String name,
            String type,
            String licenceNumber,
            String status,
            String statusReason,
            LocalDate appointmentExpiry,
            LocalDate licenceExpiry,
            // Active and nothing expired today: can take new policy assignments.
            boolean canTakeBusiness,
            // SCRUM-83: what has expired, whether or not the suspension is recorded yet; null when nothing has.
            String expired,
            String parentRef,
            String parentName,
            String email,
            String mobile,
            long openAssignments,
            // Commission accrued and not yet on a statement (clawbacks included).
            BigDecimal unstatementedBalance,
            String createdBy,
            LocalDateTime createdAt,
            String updatedBy,
            LocalDateTime updatedAt
    ) {
    }

    public record CommissionRuleView(
            Long id,
            String product,
            String intermediaryType,
            BigDecimal initialRatePercent,
            BigDecimal renewalRatePercent,
            LocalDate effectiveFrom,
            // The rule in force today for its product and intermediary type.
            boolean current,
            String createdBy,
            LocalDateTime createdAt,
            // NS-01/NS-12: PENDING_APPROVAL, APPROVED, ACTIVE or REJECTED; the draft configuration it waits for.
            String status,
            String configRef,
            boolean awaitingRelease,
            int versionNo,
            LocalDate effectiveTo,
            String reason,
            String approvedBy,
            LocalDateTime approvedAt,
            String decisionNote,
            LocalDateTime activatedAt
    ) {
    }

    /**
     * NS-01: a product a commission rule may name: a live catalogue product, or a configuration that is not on sale
     * yet, by its stable reference. {@code intermediated} is whether it sells through the broker portal.
     */
    public record RuleProductOption(String kind, String product, String configRef, String configStatus,
            String planName, List<String> channels, boolean intermediated, String label) {
    }

    /** NS-SH06-004: an override rate earned by an intermediary on business written below it in the hierarchy. */
    public record CommissionOverrideRuleView(
            Long id,
            String product,
            // The type of the intermediary that receives the override, not of the one that wrote the business.
            String intermediaryType,
            // Steps above the writing intermediary: 1 is its immediate parent.
            int tier,
            BigDecimal initialRatePercent,
            BigDecimal renewalRatePercent,
            LocalDate effectiveFrom,
            // The rule in force today for its product, intermediary type and tier.
            boolean current,
            String createdBy,
            LocalDateTime createdAt
    ) {
    }

    public record AssignmentView(
            Long id,
            String policyRef,
            String customerName,
            String product,
            String intermediaryRef,
            String intermediaryName,
            String intermediaryType,
            LocalDate effectiveFrom,
            LocalDate endedOn,
            boolean open,
            String assignedBy,
            LocalDateTime assignedAt,
            // AT-SH06-03: a transfer is PENDING until a second person approves it.
            String status,
            String approvedBy,
            String transferReason,
            // NS-21: ELIGIBLE, UNRESTRICTED or EXCEPTION (approved by a second person), with the check made.
            String channelCheck,
            String channelNote
    ) {
    }

    public record CommissionView(
            String ref,
            String intermediaryRef,
            String intermediaryName,
            String policyRef,
            String product,
            String kind,
            BigDecimal basisAmount,
            BigDecimal ratePercent,
            BigDecimal amount,
            String status,
            String reversesRef,
            String statementRef,
            String sourceEventId,
            LocalDateTime createdAt,
            // NS-SH06-003: receipt, INITIAL/RENEWAL/CLAWBACK, calculation trace, premium date and agreement.
            String receiptRef,
            String basis,
            String calcTrace,
            java.time.LocalDate premiumDate,
            String agreementRef,
            String disputeReason
    ) {
    }

    public record StatementView(
            String ref,
            String intermediaryRef,
            String intermediaryName,
            BigDecimal netAmount,
            int lineCount,
            String status,
            String issuedBy,
            LocalDateTime issuedAt,
            String paidBy,
            LocalDateTime paidAt,
            List<CommissionView> lines,
            String approvedBy,
            LocalDateTime approvedAt,
            // NS-SH06-005: a negative statement carried onto this one.
            String carriedFromRef,
            BigDecimal carriedAmount,
            String batchRef,
            // NS-22: the external payment reference the statement was paid under.
            String paymentReference
    ) {
    }

    public record ExceptionView(String ref, String policyRef, String product, String intermediaryRef,
            BigDecimal premiumAmount, String basis, String receiptRef, java.time.LocalDate premiumDate,
            String reasonCode, String reason, String status, String resolvedBy, LocalDateTime resolvedAt,
            String resolution, String commissionRef, LocalDateTime createdAt) {
    }

    /** A payment batch; {@code lines} is the bank file (one per statement, account masked). */
    public record PaymentBatchView(String ref, String status, int statementCount, BigDecimal totalAmount,
            String provider, String bankFileRef, String preparedBy, LocalDateTime preparedAt, String releasedBy,
            LocalDateTime releasedAt, LocalDateTime settledAt, List<BankLine> lines, String paymentReference) {
    }

    public record BankLine(String statementRef, String intermediaryRef, String intermediaryName, String bankName,
            String accountMasked, String branch, BigDecimal amount, String status) {
    }

    public record AgreementView(String ref, String intermediaryRef, String intermediaryName, int version,
            List<String> products, String channels, int clawbackMonths, String bankName, String accountMasked,
            String bankBranch, java.time.LocalDate effectiveFrom, java.time.LocalDate expiresOn, String status,
            String note, String createdBy,
            LocalDateTime createdAt, String approvedBy, LocalDateTime approvedAt) {
    }
}
