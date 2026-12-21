package com.nsurely.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.portfolio.GroupScheme;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scheme billing (GL05): one invoice per scheme and month with a line per member on cover, pro-rated by days covered
 * for mid-month joiners and leavers (AT-GL05-01), and sponsor receipts allocated against it where a short payment
 * leaves an explicit outstanding balance (AT-GL05-02).
 */
@Service
public class SchemeBillingService {

    private static final Pattern PERIOD = Pattern.compile("\\d{4}-\\d{2}");

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final GroupRecords records;
    private final Outbox outbox;
    private final CoverHistory cover;
    private final SponsorAccountService account;

    public SchemeBillingService(EntityManager em, PlatformSecurityContext security, GroupRecords records,
            Outbox outbox, CoverHistory cover, SponsorAccountService account) {
        this.em = em;
        this.security = security;
        this.records = records;
        this.outbox = outbox;
        this.cover = cover;
        this.account = account;
    }

    /** Issues the invoice for a month, or returns the one already issued for that scheme and month. */
    @Transactional
    public GroupViews.InvoiceView invoice(String schemeRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        String periodText = GroupRecords.requiredText(body, "period", "Period", 7);
        YearMonth period;
        try {
            if (!PERIOD.matcher(periodText).matches()) {
                throw new DateTimeParseException("bad period", periodText, 0);
            }
            period = YearMonth.parse(periodText);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Period must be a month in the format yyyy-MM");
        }
        GroupScheme scheme = records.lockedScheme(schemeRef);
        com.nsurely.common.ExpectedVersion.check("Scheme " + schemeRef, scheme.getRowVersion());
        SchemeInvoice existing = em.createQuery("select i from SchemeInvoice i where i.scheme = :scheme"
                        + " and i.period = :period", SchemeInvoice.class)
                .setParameter("scheme", scheme)
                .setParameter("period", period.toString())
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (existing != null) {
            return records.invoiceView(existing);
        }

        int months = switch (scheme.getBillingFrequency() == null ? "MONTHLY" : scheme.getBillingFrequency()) {
            case "QUARTERLY" -> 3;
            case "SEMI_ANNUAL" -> 6;
            case "ANNUAL" -> 12;
            default -> 1;
        };
        LocalDate start = period.atDay(1);
        LocalDate end = period.plusMonths(months - 1L).atEndOfMonth();
        Long overlap = em.createQuery("select count(i) from SchemeInvoice i where i.scheme = :scheme"
                        + " and i.periodStart <= :end and i.periodEnd >= :start", Long.class)
                .setParameter("scheme", scheme).setParameter("start", start).setParameter("end", end)
                .getSingleResult();
        if (overlap != null && overlap > 0) {
            throw new com.nsurely.common.exception.ConflictException("Scheme " + schemeRef
                    + " already has an invoice covering " + start + " to " + end + ".");
        }
        int daysInPeriod = (int) ChronoUnit.DAYS.between(start, end) + 1;
        List<SchemeMember> members = em.createQuery("select m from SchemeMember m join fetch m.category"
                        + " where m.scheme = :scheme and m.joinDate <= :end"
                        + " and (m.exitDate is null or m.exitDate >= :start)"
                        + " and m.status <> :declined order by m.memberKey, m.id", SchemeMember.class)
                .setParameter("scheme", scheme)
                .setParameter("start", start)
                .setParameter("end", end)
                .setParameter("declined", SchemeMember.DECLINED)
                .getResultList();

        SchemeInvoice invoice = new SchemeInvoice(records.nextRef(SchemeInvoice.class, "GIN-", 5), scheme,
                period.toString(), start, end, user.getUsername());
        // Scheme years run from the inception anniversary (renewal moves the renewal date on by a year).
        invoice.policyYear(Math.max(1, java.time.Period.between(scheme.getInceptionDate(), start).getYears() + 1));
        List<InvoiceLine> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        // Each day is priced on the cover period and category rate version in force that day (NS-GL04-004,
        // NS-GL05-005): a mid-month salary change or a renewal inside the month bills both sides of it. Pending cover
        // is never billed, only the accepted (authorised) amount (AT-GL03-01); suspended days are not billed.
        Map<Long, List<MemberCoverPeriod>> periods = cover.periods(members);
        List<BenefitCategory> categories = records.categories(scheme);
        cover.ensureVersions(scheme, categories, user.getUsername());
        Map<Long, List<CategoryVersion>> versions = cover.versions(categories);
        for (SchemeMember member : members) {
            CoverHistory.Priced priced = cover.price(member, periods.get(member.getId()), versions, start, end,
                    daysInPeriod);
            if (priced.daysCovered() <= 0 || priced.premium().signum() <= 0 && priced.cover().signum() <= 0) {
                continue;
            }
            lines.add(new InvoiceLine(invoice, member, priced.categoryCode(), priced.cover(), priced.rate(),
                    priced.daysCovered(), daysInPeriod, priced.premium()));
            total = total.add(priced.premium());
        }
        invoice.pricedOn(cover.prorationBasis(), "Category rate versions in force on each day of " + period);
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("No member of scheme " + schemeRef + " was on cover in " + period
                    + "; there is nothing to invoice");
        }
        invoice.totals(total, lines.size());
        em.persist(invoice);
        lines.forEach(em::persist);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schemeRef", scheme.getRef());
        data.put("schemeName", scheme.getName());
        data.put("product", "Group Life");
        data.put("invoiceRef", invoice.getRef());
        data.put("period", invoice.getPeriod());
        data.put("policyYear", invoice.getPolicyYear());
        data.put("amount", total.toPlainString());
        outbox.publish(Events.SCHEME_INVOICE_ISSUED, invoice.getRef(), data, user.getUsername());
        return records.invoiceView(invoice);
    }

    /**
     * The arrears queue (GL05 workspace): every scheme invoice still owed after its billing period ended, oldest
     * first, with the days overdue and any amount the sponsor disputes.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> arrears() {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        LocalDate today = com.nsurely.common.BusinessTime.today();
        List<SchemeInvoice> owed = em.createQuery("select i from SchemeInvoice i join fetch i.scheme"
                        + " where i.outstanding > 0 and i.periodEnd < :today order by i.periodEnd, i.id", SchemeInvoice.class)
                .setParameter("today", today).getResultList();
        Map<String, GroupViews.InvoiceView> views = new java.util.HashMap<>();
        records.invoiceViews(owed).forEach(v -> views.put(v.ref(), v));
        Map<Long, List<String>> blockers = new java.util.HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (SchemeInvoice i : owed) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("invoiceRef", i.getRef());
            v.put("schemeRef", i.getScheme().getRef());
            v.put("schemeName", i.getScheme().getName());
            v.put("schemeStatus", i.getScheme().getStatus());
            v.put("period", i.getPeriod());
            v.put("policyYear", i.getPolicyYear());
            v.put("amount", i.getAmount());
            v.put("outstanding", i.getOutstanding());
            v.put("disputedAmount", views.get(i.getRef()).disputedAmount());
            v.put("status", i.getStatus());
            v.put("daysOverdue", ChronoUnit.DAYS.between(i.getPeriodEnd(), today));
            // NS-GL05-004: grace period, stage and what must be resolved before any adverse cover action.
            v.putAll(account.arrearsStage(i, today));
            v.put("blockers", blockers.computeIfAbsent(i.getScheme().getId(),
                    k -> account.escalationBlockers(i.getScheme())));
            v.put("pendingLapse", em.createQuery("select l.ref from SchemeLapse l where l.scheme = :s"
                    + " and l.status = 'PROPOSED'", String.class).setParameter("s", i.getScheme()).setMaxResults(1)
                    .getResultStream().findFirst().orElse(null));
            out.add(v);
        }
        return out;
    }

    /**
     * {memberKey, action RAISE|RESOLVE, note}: the sponsor disputes (or settles a dispute about) one member's line.
     * The dispute is tracked on the line and the invoice's disputed amount; it never changes the member's cover or the
     * receivable by itself (NS-GL05-003).
     */
    @Transactional
    public GroupViews.InvoiceView dispute(String invoiceRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeInvoice invoice = em.createQuery("select i from SchemeInvoice i join fetch i.scheme where i.ref = :ref",
                        SchemeInvoice.class)
                .setParameter("ref", invoiceRef)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Invoice " + invoiceRef + " not found"));
        String key = GroupRecords.requiredText(body, "memberKey", "Member key", 40);
        String action = GroupRecords.requiredText(body, "action", "Action", 10).toUpperCase(java.util.Locale.ROOT);
        String note = GroupRecords.requiredText(body, "note", "Note", 300);
        InvoiceLine line = em.createQuery("select l from InvoiceLine l where l.invoice = :i and l.memberKey = :k",
                        InvoiceLine.class)
                .setParameter("i", invoice).setParameter("k", key).getResultStream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Invoice " + invoiceRef + " has no line for " + key));
        if ("RAISE".equals(action)) {
            if ("OPEN".equals(line.getDisputeStatus())) {
                throw new com.nsurely.common.exception.ConflictException(key + " is already disputed on " + invoiceRef);
            }
            line.dispute("OPEN", note, user.getUsername());
        } else if ("RESOLVE".equals(action)) {
            if (!"OPEN".equals(line.getDisputeStatus())) {
                throw new IllegalArgumentException(key + " has no open dispute on " + invoiceRef);
            }
            line.dispute("RESOLVED", note, user.getUsername());
        } else {
            throw new IllegalArgumentException("Action must be RAISE or RESOLVE");
        }
        account.disputeChanged(invoice, line, user.getUsername());
        em.flush();
        return records.invoiceView(invoice);
    }

    /**
     * Allocates a sponsor payment to an invoice. A repeated payer reference returns the existing allocation; an
     * overpayment is refused; a short payment leaves the invoice Partially Paid with the balance outstanding.
     */
    @Transactional
    public GroupViews.ReceiptAllocationView receipt(String invoiceRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeInvoice invoice = em.createQuery("select i from SchemeInvoice i join fetch i.scheme where i.ref = :ref",
                        SchemeInvoice.class)
                .setParameter("ref", invoiceRef)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Invoice " + invoiceRef + " not found"));
        String reference = GroupRecords.requiredText(body, "reference", "Payment reference", 80);
        SponsorReceipt existing = em.createQuery("select r from SponsorReceipt r where r.invoice = :invoice"
                        + " and r.reference = :reference", SponsorReceipt.class)
                .setParameter("invoice", invoice)
                .setParameter("reference", reference)
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (existing != null) {
            return new GroupViews.ReceiptAllocationView(GroupRecords.receiptView(existing), records.invoiceView(invoice));
        }
        BigDecimal amount = GroupRecords.money(GroupRecords.decimal(body, "amount", "Amount"), "Amount", false);
        if (SchemeInvoice.PAID.equals(invoice.getStatus())) {
            throw new IllegalArgumentException("Invoice " + invoiceRef + " is already paid");
        }
        if (amount.compareTo(invoice.getOutstanding()) > 0) {
            throw new IllegalArgumentException("The receipt of " + amount.toPlainString()
                    + " is more than the outstanding balance of " + invoice.getOutstanding().toPlainString());
        }
        invoice.allocate(amount);
        SponsorReceipt receipt = new SponsorReceipt(records.nextRef(SponsorReceipt.class, "GRC-", 5), invoice,
                reference, amount, user.getUsername());
        em.persist(receipt);
        account.afterAllocation(invoice, user.getUsername());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schemeRef", invoice.getScheme().getRef());
        data.put("invoiceRef", invoice.getRef());
        data.put("receiptRef", receipt.getRef());
        data.put("amount", amount.toPlainString());
        data.put("outstanding", invoice.getOutstanding().toPlainString());
        outbox.publish(Events.SPONSOR_RECEIPT_ALLOCATED, receipt.getRef(), data, user.getUsername());
        em.flush();
        return new GroupViews.ReceiptAllocationView(GroupRecords.receiptView(receipt), records.invoiceView(invoice));
    }

    /**
     * NS-GL05-004: members whose invoice line is still unpaid after the period ended. Scheme arrears stay as they are;
     * this is the member's own share.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> memberArrears() {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        LocalDate today = com.nsurely.common.BusinessTime.today();
        List<Map<String, Object>> out = new ArrayList<>();
        for (InvoiceLine line : em.createQuery("select l from InvoiceLine l join fetch l.invoice i"
                        + " where i.periodEnd < :today and l.paidAmount < l.premium order by i.periodEnd, l.memberKey",
                        InvoiceLine.class).setParameter("today", today).getResultList()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("memberId", line.getMemberId());
            v.put("memberKey", line.getMemberKey());
            v.put("memberName", line.getMemberName());
            v.put("invoiceRef", line.getInvoice().getRef());
            v.put("schemeRef", line.getInvoice().getScheme().getRef());
            v.put("owed", line.getPremium().subtract(line.getPaidAmount()));
            v.put("periodEnd", line.getInvoice().getPeriodEnd());
            out.add(v);
        }
        return out;
    }

    /** Suspends a member who still owes a line. Someone else can reactivate them from the member record. */
    @Transactional
    public Map<String, Object> suspendForArrears(Long memberId, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeMember member = em.find(SchemeMember.class, memberId, LockModeType.PESSIMISTIC_WRITE);
        if (member == null) {
            throw new NotFoundException("Member " + memberId + " not found");
        }
        LocalDate today = com.nsurely.common.BusinessTime.today();
        boolean owes = em.createQuery("select count(l) from InvoiceLine l join l.invoice i"
                        + " where l.memberId = :id and i.periodEnd < :today and l.paidAmount < l.premium", Long.class)
                .setParameter("id", memberId).setParameter("today", today).getSingleResult() > 0;
        if (!owes) {
            throw new IllegalArgumentException(member.fullName() + " has no unpaid premium after the billing period.");
        }
        List<InvoiceLine> owedLines = em.createQuery("select l from InvoiceLine l join fetch l.invoice i"
                        + " where l.memberId = :id and i.periodEnd < :today and l.paidAmount < l.premium", InvoiceLine.class)
                .setParameter("id", memberId).setParameter("today", today).getResultList();
        boolean pastGrace = false;
        for (InvoiceLine line : owedLines) {
            if ("OPEN".equals(line.getDisputeStatus())) {
                throw new IllegalArgumentException(member.fullName() + " has a disputed premium line on "
                        + line.getInvoice().getRef() + ". Resolve the dispute before suspending cover.");
            }
            if ("GRACE_EXPIRED".equals(account.arrearsStage(line.getInvoice(), today).get("stage"))) {
                pastGrace = true;
            }
        }
        List<String> blockers = account.escalationBlockers(member.getScheme());
        if (!blockers.isEmpty()) {
            throw new IllegalArgumentException("Resolve this before suspending " + member.fullName() + ": "
                    + String.join("; ", blockers) + ".");
        }
        if (!pastGrace) {
            throw new IllegalArgumentException(member.fullName() + " is still inside the premium grace period."
                    + " Cover is not suspended until grace has ended.");
        }
        String issuedBy = owedLines.get(0).getInvoice().getIssuedBy();
        if (issuedBy != null && issuedBy.equalsIgnoreCase(user.getUsername())) {
            throw new NoAuthorizationException("You issued the invoice, so someone else must suspend " + member.fullName() + ".");
        }
        if (!SchemeMember.SUSPENDED.equals(member.getStatus())) {
            member.suspend(com.nsurely.common.BusinessTime.today());
        }
        String reason = body == null ? "" : body.path("reason").asText("").trim();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("memberId", member.getId());
        v.put("status", member.getStatus());
        v.put("reason", reason.isEmpty() ? "Unpaid member premium" : reason);
        v.put("suspendedBy", user.getUsername());
        return v;
    }
}
