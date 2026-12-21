package com.nsurely.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.Money;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH08-007 / FR-126–135: approved actuarial and valuation results come back into nsurely through a controlled
 * interface, never typed into a report. A result set names the governed extract it was valued from, its valuation
 * date and basis, and its lines (product × measure × amount) with a declared control total; the total and the
 * extract are checked on submission, and the set counts only once a different person approves it. Nothing is posted
 * to the subledger automatically: Finance journals approved results under its own maker-checker.
 */
@Service
public class ActuarialResults {

    static final Set<String> RESULT_TYPES = Set.of("RESERVES", "IBNR", "UNEARNED_PREMIUM", "IFRS17_CSM",
            "IFRS17_RA", "IFRS17_BEL", "EXPERIENCE_STUDY");
    static final String SUBMITTED = "SUBMITTED";
    static final String APPROVED = "APPROVED";
    static final String REJECTED = "REJECTED";

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public ActuarialResults(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        user("READ_REPORT");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("select * from act_result_import order by id desc")) {
            out.add(view(row));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String ref) {
        user("READ_REPORT");
        return view(find(ref));
    }

    /**
     * {extractRef, resultType, valuationDate, basis, controlTotal, lines:[{product, measure, amount}]}: a result set
     * from the actuarial model, waiting for approval.
     */
    @Transactional
    public Map<String, Object> submit(JsonNode body) {
        AppUser user = user("MANAGE_METRIC");
        String extractRef = text(body, "extractRef", true);
        Integer extract = jdbc.queryForObject("select count(*) from rpt_extract_run where record_ref = ?", Integer.class,
                extractRef);
        if (extract == null || extract == 0) {
            throw new NotFoundException("Extract " + extractRef + " not found: results must name the extract they were"
                    + " valued from.");
        }
        String type = text(body, "resultType", true).toUpperCase(Locale.ROOT);
        if (!RESULT_TYPES.contains(type)) {
            throw new IllegalArgumentException("resultType must be one of " + String.join(", ", RESULT_TYPES) + ".");
        }
        LocalDate valuation;
        try {
            valuation = LocalDate.parse(text(body, "valuationDate", true));
        } catch (java.time.format.DateTimeParseException e) {
            throw new com.nsurely.common.exception.InvalidFieldException("valuationDate", "valuationDate must be yyyy-MM-dd.");
        }
        if (valuation.isAfter(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The valuation date cannot be in the future.");
        }
        String basis = text(body, "basis", true);
        if (basis.length() < 10 || basis.length() > 300) {
            throw new IllegalArgumentException("Describe the valuation basis and model version (10–300 characters).");
        }
        JsonNode lines = body.path("lines");
        if (!lines.isArray() || lines.isEmpty()) {
            throw new IllegalArgumentException("A result set needs at least one line {product, measure, amount}.");
        }
        BigDecimal total = BigDecimal.ZERO;
        List<Object[]> rows = new ArrayList<>();
        StringBuilder canonical = new StringBuilder(extractRef + "|" + type + "|" + valuation);
        for (JsonNode line : lines) {
            String product = line.path("product").asText("").trim();
            String measure = line.path("measure").asText("").trim().toUpperCase(Locale.ROOT);
            if (product.isEmpty() || measure.isEmpty() || !line.hasNonNull("amount")) {
                throw new IllegalArgumentException("Each line needs product, measure and amount.");
            }
            BigDecimal amount;
            try {
                amount = Money.of(new BigDecimal(line.get("amount").asText()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Line amount '" + line.get("amount").asText() + "' is not a number.");
            }
            total = total.add(amount);
            rows.add(new Object[] {product, measure, amount});
            canonical.append('|').append(product).append(':').append(measure).append(':').append(amount.toPlainString());
        }
        total = Money.of(total);
        BigDecimal declared;
        try {
            declared = Money.of(new BigDecimal(text(body, "controlTotal", true)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("controlTotal is not a number.");
        }
        if (declared.compareTo(total) != 0) {
            throw new IllegalArgumentException("The lines total " + total.toPlainString() + " but the control total is "
                    + declared.toPlainString() + ": the file is incomplete or altered.");
        }
        String checksum = sha256(canonical.toString());
        Integer dup = jdbc.queryForObject("select count(*) from act_result_import where checksum = ? and status <> ?",
                Integer.class, checksum, REJECTED);
        if (dup != null && dup > 0) {
            throw new ConflictException("These results were already submitted.");
        }
        Integer count = jdbc.queryForObject("select count(*) from act_result_import", Integer.class);
        String ref = String.format("ACR-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into act_result_import (record_ref, extract_ref, result_type, valuation_date, basis, line_count,"
                        + " control_total, checksum, status, submitted_by, submitted_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ref, extractRef, type, valuation, basis, rows.size(), total, checksum, SUBMITTED, user.getUsername(),
                LocalDateTime.now());
        Long id = jdbc.queryForObject("select id from act_result_import where record_ref = ?", Long.class, ref);
        for (Object[] r : rows) {
            jdbc.update("insert into act_result_line (import_id, product, measure, amount) values (?, ?, ?, ?)", id, r[0],
                    r[1], r[2]);
        }
        audit.record(user.getUsername(), "Actuarial results submitted", "ActuarialResult", ref, type + " at " + valuation
                + " from " + extractRef + ": " + rows.size() + " line(s), total " + total.toPlainString());
        return view(find(ref));
    }

    /** {approve, note}: decided by someone other than the submitter. */
    @Transactional
    public Map<String, Object> decide(String ref, JsonNode body) {
        AppUser user = user("APPROVE_METRIC");
        Map<String, Object> row = find(ref);
        if (!SUBMITTED.equals(col(row, "status"))) {
            throw new ConflictException(ref + " is already " + String.valueOf(col(row, "status")).toLowerCase(Locale.ROOT)
                    + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(row, "submitted_by")))) {
            throw new NoAuthorizationException("You submitted " + ref + ", so someone else must approve it.");
        }
        String note = text(body, "note", true);
        boolean approve = body.path("approve").asBoolean(false);
        jdbc.update("update act_result_import set status = ?, decided_by = ?, decided_at = ?, decision_note = ? where"
                + " record_ref = ?", approve ? APPROVED : REJECTED, user.getUsername(), LocalDateTime.now(), note, ref);
        audit.record(user.getUsername(), approve ? "Actuarial results approved" : "Actuarial results rejected",
                "ActuarialResult", ref, note);
        return view(find(ref));
    }

    private Map<String, Object> find(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from act_result_import where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Actuarial result set " + ref + " not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(row, "record_ref"));
        v.put("extractRef", col(row, "extract_ref"));
        v.put("resultType", col(row, "result_type"));
        v.put("valuationDate", String.valueOf(col(row, "valuation_date")));
        v.put("basis", col(row, "basis"));
        v.put("lineCount", col(row, "line_count"));
        v.put("controlTotal", col(row, "control_total"));
        v.put("checksum", col(row, "checksum"));
        v.put("status", col(row, "status"));
        v.put("submittedBy", col(row, "submitted_by"));
        v.put("decidedBy", col(row, "decided_by"));
        v.put("decisionNote", col(row, "decision_note"));
        Object id = col(row, "id");
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> l : jdbc.queryForList("select product, measure, amount from act_result_line where"
                + " import_id = ? order by id", id)) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("product", col(l, "product"));
            line.put("measure", col(l, "measure"));
            line.put("amount", col(l, "amount"));
            lines.add(line);
        }
        v.put("lines", lines);
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String text(JsonNode body, String field, boolean required) {
        String v = body == null || !body.hasNonNull(field) ? null : body.get(field).asText().trim();
        if ((v == null || v.isEmpty()) && required) {
            throw new com.nsurely.common.exception.InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
