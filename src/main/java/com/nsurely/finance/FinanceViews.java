package com.nsurely.finance;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public final class FinanceViews {

    private FinanceViews() {
    }

    public record AccountView(String code, String name, String accountType) {
    }

    /**
     * One version of a posting rule. {@code effectiveTo} is the last day it applies (inclusive), null while open-ended;
     * it is before {@code effectiveFrom} when a later version replaced it before it ever applied. {@code updatedBy} /
     * {@code updatedAt} are who proposed the version and when it was recorded.
     */
    public record RuleView(Long id, String eventType, String debitAccount, String creditAccount, String amountField,
            String domain, String description, String status, int version, LocalDate effectiveFrom,
            LocalDate effectiveTo, String approvalStatus, boolean inForce, String changeReason, String updatedBy,
            LocalDateTime updatedAt, String approvedBy, LocalDateTime approvedAt, String rejectionReason,
            String product, String costCentre, String failureMode) {
    }

    public record LineView(int lineNo, String accountCode, String accountName, BigDecimal debit, BigDecimal credit) {
    }

    public record JournalView(String ref, String eventType, String sourceRef, String domain, LocalDate eventDate,
            LocalDate accountingDate, String periodCode, String currency, BigDecimal amount, String description,
            Integer ruleVersion, Long postingRuleId, String status, String reversesRef, String reversedByRef,
            String glBatchRef, String createdBy, LocalDateTime createdAt, List<LineView> lines, long version,
            String policyRef, String product, String intermediaryRef, String treatyRef, String schemeRef,
            String costCentre) {
    }

    public record PeriodView(String code, String status, String note, String updatedBy, LocalDateTime updatedAt,
            long journalCount, long unexportedCount, String reopenRequestedBy, LocalDateTime reopenRequestedAt,
            String reopenReason, String closeRequestedBy, LocalDateTime closeRequestedAt, String closeReason,
            String closeItems) {
    }

    /** One category of open items that stands in the way of closing a period (AT-SH08-03). */
    public record CloseItem(String code, String label, long count, List<String> examples) {
    }

    /** NS-SH08-004: one open receivable or payable with its age bucket. */
    public record AgedItem(String kind, String ref, String party, LocalDate dueDate, BigDecimal amount, long ageDays,
            String bucket) {
    }

    public record AgeingView(LocalDate asOf, List<String> buckets, List<AgedItem> receivables,
            java.util.Map<String, BigDecimal> receivableTotals, List<AgedItem> payables,
            java.util.Map<String, BigDecimal> payableTotals) {
    }

    public record ExceptionView(Long id, String eventKey, String eventType, String sourceRef, BigDecimal amount,
            String reason, String status, LocalDateTime createdAt, String resolvedBy, LocalDateTime resolvedAt,
            String journalRef) {
    }

    public record GlBatchView(String ref, String status, int journalCount, int lineCount, BigDecimal debitTotal,
            BigDecimal creditTotal, String createdBy, LocalDateTime createdAt, String glReference,
            String acknowledgedBy, LocalDateTime acknowledgedAt, String note, String submittedBy,
            LocalDateTime submittedAt, String reconciledBy, LocalDateTime reconciledAt, String periodCodes,
            String deliveryNote) {
    }

    /** A manual journal: proposed by one person, posted only once someone else approves it (Blueprint §7). */
    public record ManualJournalView(String ref, String description, String reason, java.time.LocalDate accountingDate,
            List<ManualLineView> lines, BigDecimal amount, String status, String madeBy, LocalDateTime madeAt,
            String checkedBy, LocalDateTime checkedAt, String decisionNote, String journalRef) {
    }

    public record ManualLineView(String account, BigDecimal debit, BigDecimal credit) {
    }

    /** A receipt in suspense and its clearance request, if any (Blueprint §7: named ownership and maker-checker). */
    public record SuspenseView(Long id, String provider, String providerRef, String policyRef, BigDecimal amount,
            String status, String detail, LocalDateTime receivedAt, String clearanceAction, String clearancePolicyRef,
            String clearanceReason, String requestedBy, LocalDateTime requestedAt, String clearedBy,
            LocalDateTime clearedAt, BigDecimal unapplied, String allocations) {
    }

    /** One line of a split suspense allocation (NS-SH04-003). */
    public record SuspenseLine(String policyRef, BigDecimal amount) {
    }

    public record TrialBalanceRow(String code, String name, String accountType, BigDecimal debit, BigDecimal credit,
            BigDecimal balance) {
    }

    public record TrialBalanceView(String period, List<TrialBalanceRow> rows, BigDecimal totalDebit,
            BigDecimal totalCredit, boolean balanced, LocalDateTime asOf) {
    }

    public record FinanceSummary(long journals, BigDecimal premiumIncome, BigDecimal claimsPaid,
            BigDecimal commissionExpense, BigDecimal reinsuranceCeded, BigDecimal suspense, long openExceptions,
            long unexportedJournals, long submittedBatches, LocalDateTime asOf) {
    }
}
