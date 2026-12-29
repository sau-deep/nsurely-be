package com.nsurely.distribution;

import com.nsurely.common.BusinessTime;
import com.nsurely.integration.Events;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * nsurely 04 finance acceptance: the commission controls checked against the ledger. Read-only: it lists what someone must
 * act on and never changes a line, a statement or a batch, and never releases a payment.
 *
 * <ul>
 *   <li>duplicate accruals: one receipt with more than one writer's accrual for the same intermediary;</li>
 *   <li>unmatched reversals: a clawback that does not exactly offset the line it reverses (each line is reversed at
 *       most once, by its own linked compensating line; nothing is deleted);</li>
 *   <li>ineligible accruals (NS-21): commission accrued on an assignment of a product not sold through intermediaries
 *       and not approved as an exception;</li>
 *   <li>rule exceptions (NS-12): a proposal still pending after its start date, an approved rule waiting for a
 *       configuration that was withdrawn;</li>
 *   <li>unreferenced payments (NS-22): a paid statement with no external payment reference.</li>
 * </ul>
 */
@Service
public class CommissionReconciliation {

    private static final Logger LOG = LoggerFactory.getLogger(CommissionReconciliation.class);

    private final JdbcTemplate jdbc;
    private final jakarta.persistence.EntityManager em;
    private final CommissionRuleService rules;
    private final ChannelEligibility eligibility;

    public CommissionReconciliation(JdbcTemplate jdbc, jakarta.persistence.EntityManager em,
            CommissionRuleService rules, ChannelEligibility eligibility) {
        this.jdbc = jdbc;
        this.em = em;
        this.rules = rules;
        this.eligibility = eligibility;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> controls() {
        Map<String, Object> out = new LinkedHashMap<>();
        // LINES is reserved in MySQL. Keep the existing JSON field name.
        out.put("duplicateAccruals", jdbc.queryForList("select c.receipt_ref receipt, i.record_ref intermediary,"
                + " count(*) as `lines`, sum(c.amount) amount from dist_commission c join dist_intermediary i"
                + " on i.id = c.intermediary_id where c.line_kind = 'ACCRUAL' and c.rule_id is not null and c.receipt_ref"
                + " is not null group by c.receipt_ref, i.record_ref having count(*) > 1"));
        out.put("unmatchedReversals", jdbc.queryForList("select o.record_ref original, o.amount amount,"
                + " r.record_ref reversal, r.amount reversed from dist_commission o"
                + " join dist_commission r on r.reverses_id = o.id where r.amount + o.amount <> 0"));
        // A reviewed line is excluded only while its identity, parties, date and value still match.
        // Never alter the assignment or the accrual engine's channel eligibility.
        List<Long> reviewed = jdbc.queryForList("select c.id from dist_commission c join dist_historical_review h"
                + " on h.commission_id=c.id and h.policy_ref=c.policy_ref and h.intermediary_id=c.intermediary_id"
                + " and h.premium_date=c.premium_date and h.amount=c.amount where h.approved_at is not null"
                + " and h.approved_by <> h.requested_by", Long.class);
        List<Map<String, Object>> ineligible = new ArrayList<>();
        for (Object[] row : em.createQuery("select c.policyRef, c.product, c.intermediary, min(c.premiumDate),"
                + " sum(c.amount) from Commission c where c.kind = :accrual and c.ruleId is not null"
                + " and c.premiumDate is not null and c.id not in :reviewed group by c.policyRef, c.product, c.intermediary", Object[].class)
                .setParameter("accrual", Commission.ACCRUAL)
                .setParameter("reviewed", reviewed.isEmpty() ? List.of(-1L) : reviewed).getResultList()) {
            String policy = (String) row[0];
            Intermediary intermediary = (Intermediary) row[2];
            boolean excepted = !em.createQuery("select a.id from PolicyAssignment a where a.policyRef = :p"
                            + " and a.intermediary = :i and a.status = :applied and a.channelCheck = :exception",
                            Long.class).setParameter("p", policy).setParameter("i", intermediary)
                    .setParameter("applied", PolicyAssignment.APPLIED)
                    .setParameter("exception", ChannelEligibility.EXCEPTION).setMaxResults(1).getResultList().isEmpty();
            if (excepted) {
                continue;
            }
            String plan = em.createQuery("select p.tier from InsurancePolicy p where p.ref = :ref", String.class)
                    .setParameter("ref", policy).getResultList().stream().filter(java.util.Objects::nonNull).findFirst()
                    .orElse(null);
            ChannelEligibility.Result check = eligibility.check(intermediary, (String) row[1], plan,
                    (java.time.LocalDate) row[3]);
            if (!check.eligible()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("policy", policy);
                item.put("intermediary", intermediary.getRef());
                item.put("amount", row[4]);
                item.put("note", check.note());
                ineligible.add(item);
            }
        }
        out.put("ineligibleAccruals", ineligible);
        out.put("ruleExceptions", rules.exceptions(BusinessTime.today()));
        out.put("paidWithoutReference", jdbc.queryForList("select record_ref statement, net_amount amount, paid_by"
                + " paidBy from dist_statement where status = 'PAID' and payment_reference is null"));
        int open = 0;
        for (Object value : out.values()) {
            open += ((List<?>) value).size();
        }
        out.put("openItems", open);
        return out;
    }

    /** The most differences listed; {@code unmatchedCount} always gives how many there are. */
    private static final int MAX_LISTED = 200;

    /**
     * Commission in a period against the subledger and the bank (NS-SH06-006, SCRUM-63).
     *
     * <p>A journal's amount is always positive, so its direction comes from its type: a clawback's journal takes
     * commission off the payable, and a reversal journal undoes the one it reverses. Paid commission is every paid
     * statement, because each posts its own CommissionPaid journal whether it was paid alone or in a batch. The bank
     * confirms batches only, so commission paid one statement at a time is shown apart from the bank comparison.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> period(LocalDate from, LocalDate to) {
        Map<String, BigDecimal> lines = totals("select record_ref ref, amount total from dist_commission"
                + " where cast(created_at as date) between ? and ?", from, to);
        Map<String, BigDecimal> accruedJournals = totals("select source_ref ref, sum(case when event_type = ?"
                + " then -amount else amount end * case when reverses_ref is null then 1 else -1 end) total"
                + " from fin_journal where event_type in (?, ?) and accounting_date between ? and ? group by source_ref",
                Events.COMMISSION_REVERSED, Events.COMMISSION_ACCRUED, Events.COMMISSION_REVERSED, from, to);
        Map<String, BigDecimal> statements = totals("select record_ref ref, net_amount total from dist_statement"
                + " where status = 'PAID' and cast(paid_at as date) between ? and ?", from, to);
        Map<String, BigDecimal> paidJournals = totals("select source_ref ref, sum(amount"
                + " * case when reverses_ref is null then 1 else -1 end) total from fin_journal where event_type = ?"
                + " and accounting_date between ? and ? group by source_ref", Events.COMMISSION_PAID, from, to);
        // A statement in a batch that was never released was paid on its own.
        BigDecimal individually = jdbc.queryForObject("select coalesce(sum(s.net_amount), 0) from dist_statement s"
                + " where s.status = 'PAID' and cast(s.paid_at as date) between ? and ? and not exists (select 1 from"
                + " dist_payment_batch b where b.record_ref = s.batch_ref and b.status <> 'PREPARED')",
                BigDecimal.class, from, to);

        List<Map<String, Object>> batches = new ArrayList<>();
        BigDecimal batched = BigDecimal.ZERO;
        BigDecimal confirmed = BigDecimal.ZERO;
        for (Map<String, Object> b : jdbc.queryForList("select b.record_ref, b.total_amount, b.released_at,"
                + " b.settled_at, (select coalesce(sum(c.amount), 0) from dist_bank_confirmation c where c.batch_ref ="
                + " b.record_ref) confirmed from dist_payment_batch b where b.status <> 'PREPARED' and"
                + " cast(b.released_at as date) between ? and ? order by b.id desc", from, to)) {
            BigDecimal total = (BigDecimal) b.get("total_amount");
            BigDecimal bank = new BigDecimal(b.get("confirmed").toString());
            batched = batched.add(total);
            confirmed = confirmed.add(bank);
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("batchRef", b.get("record_ref"));
            v.put("total", total);
            v.put("releasedAt", b.get("released_at"));
            v.put("settledAt", b.get("settled_at"));
            v.put("bankConfirmed", bank);
            v.put("status", bank.signum() == 0 ? "UNCONFIRMED" : bank.compareTo(total) == 0 ? "MATCHED" : "DIFFERENCE");
            batches.add(v);
        }

        BigDecimal accrued = sum(lines);
        BigDecimal ledgerAccrued = sum(accruedJournals);
        BigDecimal paid = sum(statements);
        BigDecimal ledgerPaid = sum(paidJournals);
        List<Map<String, Object>> unmatched = new ArrayList<>();
        int count = differences("ACCRUAL", lines, accruedJournals, unmatched)
                + differences("PAYMENT", statements, paidJournals, unmatched);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("empty", lines.isEmpty() && accruedJournals.isEmpty() && statements.isEmpty()
                && paidJournals.isEmpty() && batches.isEmpty());
        out.put("accruedCommission", accrued);
        out.put("subledgerAccrued", ledgerAccrued);
        out.put("accrualDifference", accrued.subtract(ledgerAccrued));
        out.put("paidCommission", paid);
        out.put("subledgerPaid", ledgerPaid);
        out.put("paymentDifference", paid.subtract(ledgerPaid));
        out.put("paidBatches", batched);
        out.put("bankConfirmed", confirmed);
        out.put("bankDifference", batched.subtract(confirmed));
        out.put("paidIndividually", individually);
        out.put("unmatchedCount", count);
        out.put("unmatched", unmatched);
        out.put("batches", batches);
        return out;
    }

    /** Adds each record whose amount is not what the subledger holds for it in the period; returns how many differ. */
    private static int differences(String kind, Map<String, BigDecimal> records, Map<String, BigDecimal> journals,
            List<Map<String, Object>> out) {
        java.util.Set<String> refs = new java.util.TreeSet<>(records.keySet());
        refs.addAll(journals.keySet());
        int count = 0;
        for (String ref : refs) {
            BigDecimal amount = records.getOrDefault(ref, BigDecimal.ZERO);
            BigDecimal ledger = journals.getOrDefault(ref, BigDecimal.ZERO);
            if (amount.compareTo(ledger) == 0) {
                continue;
            }
            count++;
            if (out.size() < MAX_LISTED) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("kind", kind);
                v.put("ref", ref);
                v.put("commission", amount);
                v.put("subledger", ledger);
                v.put("difference", amount.subtract(ledger));
                v.put("reason", !journals.containsKey(ref) ? "NO_JOURNAL_IN_PERIOD"
                        : !records.containsKey(ref) ? "NO_RECORD_IN_PERIOD" : "AMOUNTS_DIFFER");
                out.add(v);
            }
        }
        return count;
    }

    private Map<String, BigDecimal> totals(String sql, Object... args) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            out.put(rs.getString(1), rs.getBigDecimal(2));
        }, args);
        return out;
    }

    private static BigDecimal sum(Map<String, BigDecimal> amounts) {
        return amounts.values().stream().reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
    }

    /** Nightly: logs what is open. It never reverses, edits or pays anything. */
    @Scheduled(cron = "${nsurely.distribution.reconciliation-cron:0 40 1 * * *}")
    public void nightly() {
        Map<String, Object> report = controls();
        if (((Integer) report.get("openItems")) > 0) {
            LOG.warn("Commission reconciliation found {} open item(s): {}", report.get("openItems"), report);
        }
    }

}
