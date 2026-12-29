package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Distribution beyond the base commission rule:
 *
 * <ul>
 *   <li>NS-SH06-002: intermediary levels and commission bands (level, premium basis, duration, agreement version).</li>
 *   <li>FR-099: persistency commission. A run for a date pays each intermediary a bonus on the initial commission of
 *       the policies they wrote that have been in force for the rule's months, when the share still in force reaches
 *       the rule's minimum. Running it again for the same intermediary and date pays nothing twice.</li>
 *   <li>NS-SH06-006: commission reconciliation: accrued and paid commission against the subledger journals, and paid
 *       batches against the bank's confirmations (from the mock bank file until the bank adapter exists).</li>
 *   <li>The intermediary's downline (its hierarchy below it), for the partner portal and the workbench.</li>
 * </ul>
 */
@Service
public class DistributionExtras {

    static final Set<String> BASES = Set.of("MONTHLY", "ANNUAL", "SINGLE");

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final Outbox outbox;

    /** nsurely 04: commission controls (duplicates, reversals, channel eligibility, rules, payment references). */
    private final CommissionReconciliation controls;

    public DistributionExtras(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security,
            EvidenceChain audit, Outbox outbox, CommissionReconciliation controls) {
        this.controls = controls;
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.audit = audit;
        this.outbox = outbox;
    }

    // ── bands and levels (NS-SH06-002) ────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> bands() {
        user("READ_DISTRIBUTION");
        return jdbc.queryForList("select * from dist_commission_band order by product, intermediary_type, id").stream()
                .map(DistributionExtras::camel).toList();
    }

    /** {product, intermediaryType, ratePercent, intermediaryLevel?, premiumBasis?, fromMonth?, toMonth?,
     * agreementVersion?, effectiveFrom?} */
    @Transactional
    public Map<String, Object> addBand(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        String product = com.nsurely.portfolio.ProductControls.requireProduct(jdbc, required(body, "product"));
        String type = required(body, "intermediaryType").toUpperCase(Locale.ROOT);
        BigDecimal rate = new BigDecimal(required(body, "ratePercent"));
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new InvalidFieldException("ratePercent", "ratePercent must be between 0 and 100.");
        }
        String basis = text(body, "premiumBasis") == null ? null : text(body, "premiumBasis").toUpperCase(Locale.ROOT);
        if (basis != null && !BASES.contains(basis)) {
            throw new InvalidFieldException("premiumBasis", "premiumBasis is MONTHLY, ANNUAL or SINGLE.");
        }
        Integer from = integer(body, "fromMonth");
        Integer to = integer(body, "toMonth");
        if (from != null && to != null && to < from) {
            throw new InvalidFieldException("toMonth", "toMonth cannot be before fromMonth.");
        }
        LocalDate effective = text(body, "effectiveFrom") == null ? com.nsurely.common.BusinessTime.today()
                : LocalDate.parse(text(body, "effectiveFrom"));
        jdbc.update("insert into dist_commission_band (product, intermediary_type, intermediary_level, premium_basis,"
                        + " from_month, to_month, agreement_version, rate_percent, effective_from, created_by, created_at)"
                        + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", product, type, text(body, "intermediaryLevel"), basis,
                from, to, integer(body, "agreementVersion"), rate, effective, user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Commission band added", "Product", product, type + " " + rate + "%");
        return Map.of("bands", bands());
    }

    /** {level}: the intermediary's commission level (blank clears it). */
    @Transactional
    public Map<String, Object> setLevel(String intermediaryRef, JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        int n = jdbc.update("update dist_intermediary set commission_level = ? where record_ref = ?",
                text(body, "level"), intermediaryRef);
        if (n == 0) {
            throw new NotFoundException("Intermediary " + intermediaryRef + " not found");
        }
        audit.record(user.getUsername(), "Commission level set", "Intermediary", intermediaryRef,
                String.valueOf(text(body, "level")));
        return Map.of("intermediaryRef", intermediaryRef, "level", String.valueOf(text(body, "level")));
    }

    // ── persistency commission (FR-099) ──────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> persistencyRules() {
        user("READ_DISTRIBUTION");
        return jdbc.queryForList("select * from dist_persistency_rule order by product, intermediary_type").stream()
                .map(DistributionExtras::camel).toList();
    }

    /** {product, intermediaryType, monthsInForce, minPersistencyPercent, bonusPercent} */
    @Transactional
    public Map<String, Object> savePersistencyRule(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        String product = com.nsurely.portfolio.ProductControls.requireProduct(jdbc, required(body, "product"));
        String type = required(body, "intermediaryType").toUpperCase(Locale.ROOT);
        Integer months = integer(body, "monthsInForce");
        BigDecimal min = new BigDecimal(required(body, "minPersistencyPercent"));
        BigDecimal bonus = new BigDecimal(required(body, "bonusPercent"));
        if (months == null || months < 1 || min.signum() < 0 || min.compareTo(BigDecimal.valueOf(100)) > 0
                || bonus.signum() < 0 || bonus.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new InvalidFieldException("monthsInForce", "monthsInForce ≥ 1; percentages between 0 and 100.");
        }
        jdbc.update("delete from dist_persistency_rule where product = ? and intermediary_type = ?", product, type);
        jdbc.update("insert into dist_persistency_rule (product, intermediary_type, months_in_force,"
                        + " min_persistency_percent, bonus_percent, updated_by, updated_at) values (?, ?, ?, ?, ?, ?, ?)",
                product, type, months, min, bonus, user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Persistency rule saved", "Product", product, type + " " + months + "m, min "
                + min + "%, bonus " + bonus + "%");
        return Map.of("rules", persistencyRules());
    }

    /** {asOf?}: pays persistency bonuses due on the date; idempotent per intermediary, product and date. */
    @Transactional
    public Map<String, Object> runPersistency(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        LocalDate asOf = text(body, "asOf") == null ? com.nsurely.common.BusinessTime.today()
                : LocalDate.parse(text(body, "asOf"));
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> rule : jdbc.queryForList("select * from dist_persistency_rule")) {
            String product = (String) col(rule, "product");
            String type = (String) col(rule, "intermediary_type");
            int months = ((Number) col(rule, "months_in_force")).intValue();
            BigDecimal min = new BigDecimal(col(rule, "min_persistency_percent").toString());
            BigDecimal bonus = new BigDecimal(col(rule, "bonus_percent").toString());
            LocalDate writtenBy = asOf.minusMonths(months);
            for (Intermediary intermediary : em.createQuery("select i from Intermediary i where i.type = :t",
                    Intermediary.class).setParameter("t", type).getResultList()) {
                List<Map<String, Object>> written = jdbc.queryForList("select distinct c.policy_ref, p.status from"
                        + " dist_commission c join ins_policy p on p.record_ref = c.policy_ref where c.intermediary_id = ?"
                        + " and c.product = ? and c.line_kind = 'ACCRUAL' and c.premium_date <= ?", intermediary.getId(),
                        product, writtenBy);
                if (written.isEmpty()) {
                    continue;
                }
                long inForce = written.stream().filter(w -> Set.of("Active", "Grace").contains(String.valueOf(
                        col(w, "status")))).count();
                BigDecimal persistency = BigDecimal.valueOf(inForce * 100L).divide(BigDecimal.valueOf(written.size()),
                        2, RoundingMode.HALF_UP);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("intermediaryRef", intermediary.getRef());
                r.put("product", product);
                r.put("policies", written.size());
                r.put("inForce", inForce);
                r.put("persistencyPercent", persistency);
                if (persistency.compareTo(min) < 0) {
                    r.put("outcome", "Below the " + min + "% minimum: no bonus");
                    results.add(r);
                    continue;
                }
                String eventId = "PERSISTENCY:" + intermediary.getRef() + ":" + product + ":" + asOf;
                Integer paid = jdbc.queryForObject("select count(*) from dist_commission where source_event_id = ?",
                        Integer.class, eventId);
                if (paid != null && paid > 0) {
                    r.put("outcome", "Already paid for " + asOf);
                    results.add(r);
                    continue;
                }
                BigDecimal initial = jdbc.queryForObject("select coalesce(sum(c.amount), 0) from dist_commission c join"
                        + " ins_policy p on p.record_ref = c.policy_ref where c.intermediary_id = ? and c.product = ? and"
                        + " c.line_kind = 'ACCRUAL' and c.premium_date <= ? and p.status in ('Active', 'Grace')",
                        BigDecimal.class, intermediary.getId(), product, writtenBy);
                BigDecimal amount = (initial == null ? BigDecimal.ZERO : initial).multiply(bonus)
                        .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                if (amount.signum() <= 0) {
                    r.put("outcome", "No commission to base a bonus on");
                    results.add(r);
                    continue;
                }
                String policyRef = String.valueOf(col(written.get(0), "policy_ref"));
                Commission line = Commission.accrual(intermediary, policyRef, product, eventId, initial, bonus, amount);
                em.persist(line);
                em.flush();
                line.numbered();
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("commissionRef", line.getRef());
                data.put("intermediaryRef", intermediary.getRef());
                data.put("policyRef", policyRef);
                data.put("product", product);
                data.put("amount", amount.toPlainString());
                data.put("kind", "PERSISTENCY");
                outbox.publish(Events.COMMISSION_ACCRUED, line.getRef(), data, user.getUsername());
                r.put("outcome", "Bonus " + amount.toPlainString() + " (" + bonus + "% of " + initial + ")");
                r.put("commissionRef", line.getRef());
                results.add(r);
            }
        }
        audit.record(user.getUsername(), "Persistency run", "Distribution", asOf.toString(), results.size() + " result(s)");
        return Map.of("asOf", asOf.toString(), "results", results);
    }

    // ── reconciliation (NS-SH06-006) ─────────────────────────────────────────────────────────────

    /** {batchRef, bankReference, amount, valueDate}: the bank's confirmation of a paid batch (mock bank file). */
    @Transactional
    public Map<String, Object> bankConfirmation(JsonNode body) {
        // The URL rule grants this to PAY_COMMISSION; checking the same permission here keeps the two in step.
        AppUser user = user("PAY_COMMISSION");
        String batch = required(body, "batchRef").trim();
        Integer known = jdbc.queryForObject("select count(*) from dist_payment_batch where record_ref = ?", Integer.class,
                batch);
        if (known == null || known == 0) {
            throw new NotFoundException("Payment batch " + batch + " not found");
        }
        jdbc.update("insert into dist_bank_confirmation (batch_ref, bank_reference, amount, value_date, recorded_by,"
                        + " recorded_at) values (?, ?, ?, ?, ?, ?)", batch, required(body, "bankReference"),
                new BigDecimal(required(body, "amount")), LocalDate.parse(required(body, "valueDate")),
                user.getUsername(), LocalDateTime.now());
        return reconciliation(null, null);
    }

    @org.springframework.beans.factory.annotation.Value("${nsurely.insurer.environment:}")
    private String environment;

    @org.springframework.beans.factory.annotation.Value("${nsurely.payments.public-base-url:}")
    private String publicBase;

    // Demo-only historical review. No transfer, new accrual, journal or standing exception is created.
    @Transactional
    public Map<String, Object> historicalReview(String policy, JsonNode body, boolean approve) {
        AppUser actor = user(approve ? "APPROVE_COMMISSION_STATEMENT" : "MANAGE_DISTRIBUTION");
        if (!"test".equals(environment) || !"https://nsurely.diva-it.in/api".equals(publicBase)) {
            throw new NotFoundException("Demo review unavailable");
        }
        String reason = required(body, "reason");
        if (reason.length() < 15 || reason.length() > 500 || !body.path("lines").isArray()
                || body.path("lines").isEmpty() || body.path("lines").size() > 100) {
            throw new InvalidFieldException("lines", "List historical lines and a reason of 15 to 500 characters.");
        }
        String who = actor.getUsername();
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode line : body.path("lines")) {
            String ref = required(line, "ref");
            BigDecimal amount = new BigDecimal(required(line, "amount"));
            List<Long> ids = jdbc.queryForList("select c.id from dist_commission c join dist_intermediary i"
                    + " on i.id=c.intermediary_id where c.record_ref=? and c.policy_ref=? and i.record_ref=?"
                    + " and c.amount=? and c.line_kind='ACCRUAL' and c.rule_id is not null"
                    + " and c.premium_date < ? and c.status in ('PAID','STATEMENTED') for update",
                    Long.class, ref, policy, required(body, "intermediary"), amount, com.nsurely.common.BusinessTime.today());
            if (ids.size() != 1) {
                throw new InvalidFieldException("lines", "Historical accrual does not match: " + ref);
            }
            Long id = ids.get(0);
            int changed;
            if (!approve) {
                if (jdbc.queryForObject("select count(*) from dist_historical_review where commission_id=?",
                        Integer.class, id) != 0) {
                    throw new com.nsurely.common.exception.ConflictException("Review already exists for " + ref);
                }
                changed = jdbc.update("insert into dist_historical_review (commission_id, policy_ref, intermediary_id,"
                        + " premium_date, amount, reason, requested_by, requested_at)"
                        + " select id, policy_ref, intermediary_id, premium_date, amount, ?, ?, current_timestamp"
                        + " from dist_commission where id=?", reason, who, id);
            } else {
                changed = jdbc.update("update dist_historical_review set approved_by=?, approved_at=current_timestamp"
                        + " where commission_id=? and requested_by<>? and approved_by is null and reason=?"
                        + " and policy_ref=? and amount=? and premium_date=(select premium_date from dist_commission where id=?)"
                        + " and intermediary_id=(select intermediary_id from dist_commission where id=?)",
                        who, id, who, reason, policy, amount, id, id);
            }
            if (changed != 1) {
                throw new com.nsurely.common.exception.ConflictException("A matching pending request by another user is required.");
            }
            total = total.add(amount);
            audit.record(who, approve ? "Historical demo exception approved" : "Historical demo exception requested",
                    "Commission", ref, policy + " " + amount + " " + reason);
        }
        return Map.of("policy", policy, "status", approve ? "APPROVED" : "PENDING",
                "lines", body.path("lines").size(), "amount", total);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> reconciliation(String from, String to) {
        user("READ_DISTRIBUTION");
        LocalDate start = date("from", from, LocalDate.of(2000, 1, 1));
        LocalDate end = date("to", to, com.nsurely.common.BusinessTime.today());
        if (start.isAfter(end)) {
            throw new InvalidFieldException("from", "The from date must be on or before the to date.");
        }
        Map<String, Object> out = controls.period(start, end);
        out.put("controls", controls.controls());
        return out;
    }

    private static LocalDate date(String field, String value, LocalDate fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (java.time.format.DateTimeParseException ex) {
            throw new InvalidFieldException(field, field + " must be a date such as 2026-12-31.");
        }
    }

    // ── downline ──────────────────────────────────────────────────────────────────────────────────

    /** Every intermediary below {@code intermediaryRef}, with its policies assigned and commission accrued. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> downline(String intermediaryRef) {
        List<Map<String, Object>> root = jdbc.queryForList("select id from dist_intermediary where record_ref = ?",
                intermediaryRef);
        if (root.isEmpty()) {
            throw new NotFoundException("Intermediary " + intermediaryRef + " not found");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        walk(((Number) col(root.get(0), "id")).longValue(), 1, out, new java.util.HashSet<>());
        return out;
    }

    private void walk(long parentId, int depth, List<Map<String, Object>> out, Set<Long> seen) {
        if (depth > 10 || !seen.add(parentId)) {
            return;
        }
        for (Map<String, Object> child : jdbc.queryForList("select id, record_ref, name, intermediary_type, status,"
                + " commission_level from dist_intermediary where parent_id = ? order by name", parentId)) {
            long id = ((Number) col(child, "id")).longValue();
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("ref", col(child, "record_ref"));
            v.put("name", col(child, "name"));
            v.put("type", col(child, "intermediary_type"));
            v.put("status", col(child, "status"));
            v.put("level", col(child, "commission_level"));
            v.put("depth", depth);
            v.put("policies", jdbc.queryForObject("select count(distinct policy_ref) from dist_policy_assignment where"
                    + " intermediary_id = ? and status = 'APPLIED'", Integer.class, id));
            v.put("commission", sum("select coalesce(sum(amount), 0) from dist_commission where intermediary_id = ?", id));
            out.add(v);
            walk(id, depth + 1, out, seen);
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private BigDecimal sum(String sql, Object... args) {
        BigDecimal v = jdbc.queryForObject(sql, BigDecimal.class, args);
        return v == null ? BigDecimal.ZERO : v;
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    static Map<String, Object> camel(Map<String, Object> row) {
        return com.nsurely.portfolio.ProductControlsSupport.camel(row);
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static Integer integer(JsonNode body, String field) {
        String v = text(body, field);
        return v == null ? null : Integer.valueOf(v);
    }

    private static String required(JsonNode body, String field) {
        String v = text(body, field);
        if (v == null) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }
}
