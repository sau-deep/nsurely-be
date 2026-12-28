package com.nsurely.distribution;

import com.nsurely.common.BusinessTime;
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
        List<Map<String, Object>> ineligible = new ArrayList<>();
        for (Object[] row : em.createQuery("select c.policyRef, c.product, c.intermediary, min(c.premiumDate),"
                + " sum(c.amount) from Commission c where c.kind = :accrual and c.ruleId is not null"
                + " and c.premiumDate is not null group by c.policyRef, c.product, c.intermediary", Object[].class)
                .setParameter("accrual", Commission.ACCRUAL).getResultList()) {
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

    /** Nightly: logs what is open. It never reverses, edits or pays anything. */
    @Scheduled(cron = "${nsurely.distribution.reconciliation-cron:0 40 1 * * *}")
    public void nightly() {
        Map<String, Object> report = controls();
        if (((Integer) report.get("openItems")) > 0) {
            LOG.warn("Commission reconciliation found {} open item(s): {}", report.get("openItems"), report);
        }
    }

}
