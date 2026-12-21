package com.nsurely.group;

import com.nsurely.common.Money;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH05-006 / section 08: an income-protection claim in payment has a calendar of monthly instalments from the
 * first payment date to cessation, with the scheme's escalation applied on each anniversary. Paying an instalment
 * is a settlement of that month only; ceasing the benefit stops every month still scheduled.
 */
@Service
public class IncomeInstalments {

    static final String SCHEDULED = "SCHEDULED";
    static final String PAID = "PAID";
    static final String CEASED = "CEASED";

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public IncomeInstalments(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    /** Months from {@code first} through {@code cessation}, escalating every 12th payment. Empty when dates are missing. */
    public static List<LocalDate> dueDates(LocalDate first, LocalDate cessation) {
        List<LocalDate> dates = new ArrayList<>();
        if (first == null || cessation == null || cessation.isBefore(first)) {
            return dates;
        }
        LocalDate due = first;
        int guard = 0;
        while (!due.isAfter(cessation) && guard++ < 600) {
            dates.add(due);
            due = due.plusMonths(1);
        }
        return dates;
    }

    public static BigDecimal amountAt(BigDecimal monthly, BigDecimal escalationPercent, int sequenceNo) {
        BigDecimal amount = Money.of(monthly);
        if (escalationPercent == null || escalationPercent.signum() <= 0 || sequenceNo <= 12) {
            return amount;
        }
        int anniversaries = (sequenceNo - 1) / 12;
        BigDecimal factor = BigDecimal.ONE.add(escalationPercent.movePointLeft(2));
        return Money.of(amount.multiply(factor.pow(anniversaries)).setScale(2, RoundingMode.HALF_UP));
    }

    @Transactional
    public void open(GroupClaim claim) {
        if (!"INCOME_PROTECTION".equals(claim.getBenefitType())) {
            return;
        }
        Integer existing = jdbc.queryForObject("select count(*) from grp_income_instalment where claim_ref = ?",
                Integer.class, claim.getRef());
        if (existing != null && existing > 0) {
            return;
        }
        List<LocalDate> dates = dueDates(claim.getFirstPaymentDate(), claim.getCessationDate());
        int n = 1;
        for (LocalDate due : dates) {
            jdbc.update("insert into grp_income_instalment (claim_ref, sequence_no, due_date, amount, status)"
                    + " values (?, ?, ?, ?, ?)", claim.getRef(), n, due,
                    amountAt(claim.getApprovedAmount(), claim.getEscalationPercent(), n), SCHEDULED);
            n++;
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String claimRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        known(claimRef);
        return rows(claimRef);
    }

    /** Pays the earliest scheduled instalment and returns it. The caller publishes the settlement. */
    @Transactional
    public Map<String, Object> payNext(String claimRef, String paymentReference, String actor) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("SETTLE_CLAIM");
        if (paymentReference == null || paymentReference.isBlank() || paymentReference.length() > 80) {
            throw new IllegalArgumentException("Give the payment reference (at most 80 characters).");
        }
        known(claimRef);
        List<Map<String, Object>> due = jdbc.queryForList("select * from grp_income_instalment where claim_ref = ?"
                + " and status = ? order by sequence_no", claimRef, SCHEDULED);
        if (due.isEmpty()) {
            throw new IllegalArgumentException(claimRef + " has no income instalment left to pay.");
        }
        Map<String, Object> row = due.get(0);
        LocalDate dueDate = asDate(col(row, "due_date"));
        if (dueDate.isAfter(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException("Instalment " + row.get("sequence_no") + " is due on " + dueDate
                    + "; it is not paid before then.");
        }
        jdbc.update("update grp_income_instalment set status = ?, payment_reference = ?, paid_by = ?, paid_at = ?"
                + " where id = ? and status = ?", PAID, paymentReference.trim(), actor, LocalDateTime.now(),
                col(row, "id"), SCHEDULED);
        Map<String, Object> paid = new LinkedHashMap<>();
        paid.put("sequenceNo", col(row, "sequence_no"));
        paid.put("dueDate", dueDate.toString());
        paid.put("amount", col(row, "amount"));
        paid.put("paymentReference", paymentReference.trim());
        paid.put("status", PAID);
        return paid;
    }

    @Transactional
    public void ceaseOpen(String claimRef) {
        jdbc.update("update grp_income_instalment set status = ? where claim_ref = ? and status = ?", CEASED, claimRef,
                SCHEDULED);
    }

    private void known(String claimRef) {
        Integer n = jdbc.queryForObject("select count(*) from grp_claim where record_ref = ?", Integer.class, claimRef);
        if (n == null || n == 0) {
            throw new NotFoundException("Claim " + claimRef + " not found");
        }
    }

    private List<Map<String, Object>> rows(String claimRef) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("select * from grp_income_instalment where claim_ref = ?"
                + " order by sequence_no", claimRef)) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("sequenceNo", col(row, "sequence_no"));
            v.put("dueDate", asDate(col(row, "due_date")).toString());
            v.put("amount", col(row, "amount"));
            v.put("status", col(row, "status"));
            v.put("paymentReference", col(row, "payment_reference"));
            out.add(v);
        }
        return out;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object value = row.get(name);
        return value != null ? value : row.get(name.toUpperCase(java.util.Locale.ROOT));
    }

    private static LocalDate asDate(Object value) {
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (value instanceof LocalDate d) {
            return d;
        }
        if (value instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().toLocalDate();
        }
        return LocalDate.parse(value.toString().substring(0, 10));
    }
}
