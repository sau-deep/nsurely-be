package com.nsurely.reporting;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * SH13 workspace: the report catalogue and scheduled report history. A report definition names its sections of the
 * management report, its filter (period, product, intermediary, scheme), its frequency (daily, weekly on Monday,
 * monthly on the 1st), its owner and who receives it. Each run — scheduled or asked for — stores the snapshot it
 * produced with its checksum and run parameters, so the figures a meeting saw can be shown again exactly, and one
 * scheduled run per definition per business day (idempotent).
 */
@Service
public class ReportCatalogue {

    static final Set<String> FREQUENCIES = Set.of("DAILY", "WEEKLY", "MONTHLY", "ON_DEMAND");

    /** The management report sections a definition may name (the keys each ReportSection builds). */
    static final List<String> SECTIONS = List.of("individual", "newbusiness", "collections", "actuarial", "lives",
            "group", "finance", "distribution", "reinsurance", "service", "documents", "communications", "integration");

    private final JdbcTemplate jdbc;
    private final ReportingService reporting;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;

    public ReportCatalogue(JdbcTemplate jdbc, ReportingService reporting, PlatformSecurityContext security,
            EvidenceChain audit, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.reporting = reporting;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
    }

    public List<Map<String, Object>> definitions() {
        user("READ_REPORT");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : jdbc.queryForList("select * from rpt_report_definition order by code")) {
            Map<String, Object> v = definitionView(d);
            List<Map<String, Object>> last = jdbc.queryForList("select run_ref, as_of, run_at, status from rpt_report_run"
                    + " where definition_code = ? order by id desc", col(d, "code"));
            v.put("lastRun", last.isEmpty() ? null : lower(last.get(0)));
            out.add(v);
        }
        return out;
    }

    /** {code, name, description?, sections:[…], filter?:{…}, frequency, owner, recipients?}: adds or changes one. */
    public Map<String, Object> save(JsonNode body) {
        AppUser user = user("MANAGE_METRIC");
        String code = required(body, "code").toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z0-9_]{3,40}")) {
            throw new InvalidFieldException("code", "A report code is 3–40 letters, digits or _.");
        }
        String frequency = required(body, "frequency").toUpperCase(Locale.ROOT);
        if (!FREQUENCIES.contains(frequency)) {
            throw new InvalidFieldException("frequency", "frequency must be DAILY, WEEKLY, MONTHLY or ON_DEMAND.");
        }
        JsonNode sections = body.path("sections");
        if (!sections.isArray() || sections.isEmpty()) {
            throw new InvalidFieldException("sections", "Choose at least one report section.");
        }
        Set<String> known = new java.util.LinkedHashSet<>(SECTIONS);
        List<String> chosen = new ArrayList<>();
        for (JsonNode s : sections) {
            if (!known.contains(s.asText())) {
                throw new InvalidFieldException("sections", "Unknown section " + s.asText() + "; known: "
                        + String.join(", ", known) + ".");
            }
            chosen.add(s.asText());
        }
        String filter;
        try {
            Map<String, String> params = filterOf(body.path("filter"));
            ReportFilter.of(params); // validates the filter now, not at 06:00
            filter = mapper.writeValueAsString(params);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Integer exists = jdbc.queryForObject("select count(*) from rpt_report_definition where code = ?", Integer.class,
                code);
        if (exists != null && exists > 0) {
            jdbc.update("update rpt_report_definition set name = ?, description = ?, sections = ?, filter_params = ?,"
                    + " frequency = ?, owner = ?, recipients = ?, enabled = ?, version_no = version_no + 1, updated_by = ?,"
                    + " updated_at = ? where code = ?", required(body, "name"), text(body, "description"),
                    String.join(",", chosen), filter, frequency, required(body, "owner"), text(body, "recipients"),
                    body.path("enabled").asBoolean(true), user.getUsername(), LocalDateTime.now(), code);
        } else {
            jdbc.update("insert into rpt_report_definition (code, name, description, sections, filter_params, frequency,"
                    + " owner, recipients, enabled, version_no, updated_by, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, 1,"
                    + " ?, ?)", code, required(body, "name"), text(body, "description"), String.join(",", chosen), filter,
                    frequency, required(body, "owner"), text(body, "recipients"), body.path("enabled").asBoolean(true),
                    user.getUsername(), LocalDateTime.now());
        }
        audit.record(user.getUsername(), "Report definition saved", "Report", code, frequency + " · "
                + String.join(",", chosen));
        return definitionView(definition(code));
    }

    /** Runs a report now and stores its snapshot. */
    public Map<String, Object> runNow(String code) {
        AppUser user = user("READ_REPORT");
        return run(definition(code), "MANUAL", user.getUsername(), com.nsurely.common.BusinessTime.today());
    }

    public List<Map<String, Object>> runs(String code) {
        user("READ_REPORT");
        return (code == null || code.isBlank()
                ? jdbc.queryForList("select id, run_ref, definition_code, definition_version, as_of, run_trigger, run_by,"
                        + " run_at, status, checksum, parameters, error from rpt_report_run order by id desc")
                : jdbc.queryForList("select id, run_ref, definition_code, definition_version, as_of, run_trigger, run_by,"
                        + " run_at, status, checksum, parameters, error from rpt_report_run where definition_code = ?"
                        + " order by id desc", code.toUpperCase(Locale.ROOT)))
                .stream().limit(200).map(ReportCatalogue::lower).toList();
    }

    /** A stored run with the snapshot it produced, exactly as it was. */
    public Map<String, Object> runSnapshot(String runRef) {
        user("READ_REPORT");
        return snapshotOf(runRef);
    }

    private Map<String, Object> snapshotOf(String runRef) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from rpt_report_run where run_ref = ?", runRef);
        if (rows.isEmpty()) {
            throw new NotFoundException("Report run " + runRef + " not found");
        }
        Map<String, Object> v = lower(rows.get(0));
        Object snapshot = v.remove("snapshot");
        try {
            v.put("snapshot", snapshot == null ? null : mapper.readTree(String.valueOf(snapshot)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            v.put("snapshot", String.valueOf(snapshot));
        }
        return v;
    }

    /** Daily at 06:00 (business time): each enabled definition due today runs once. */
    @Scheduled(cron = "${nsurely.reporting.schedule-cron:0 0 6 * * *}")
    public void runScheduled() {
        LocalDate today = com.nsurely.common.BusinessTime.today();
        for (Map<String, Object> d : jdbc.queryForList("select * from rpt_report_definition where enabled = ?", true)) {
            String frequency = String.valueOf(col(d, "frequency"));
            boolean due = switch (frequency) {
                case "DAILY" -> true;
                case "WEEKLY" -> today.getDayOfWeek() == DayOfWeek.MONDAY;
                case "MONTHLY" -> today.getDayOfMonth() == 1;
                default -> false;
            };
            if (!due) {
                continue;
            }
            Integer already = jdbc.queryForObject("select count(*) from rpt_report_run where definition_code = ? and"
                    + " as_of = ? and run_trigger = 'SCHEDULE'", Integer.class, col(d, "code"), java.sql.Date.valueOf(today));
            if (already != null && already > 0) {
                continue;
            }
            run(d, "SCHEDULE", "system", today);
        }
    }

    private Map<String, Object> run(Map<String, Object> d, String trigger, String actor, LocalDate asOf) {
        String code = String.valueOf(col(d, "code"));
        Map<String, String> params;
        try {
            params = mapper.readValue(String.valueOf(col(d, "filter_params")),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() { });
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            params = Map.of();
        }
        String runRef = "RPT-" + java.util.UUID.randomUUID().toString().substring(0, 13).toUpperCase(Locale.ROOT);
        String status = "SUCCEEDED";
        String error = null;
        String snapshot;
        String checksum;
        try {
            ReportFilter filter = ReportFilter.of(params);
            List<ReportViews.Section> sections = new ArrayList<>();
            for (String key : String.valueOf(col(d, "sections")).split(",")) {
                sections.add(reporting.section(key.trim(), filter));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("report", code);
            body.put("name", col(d, "name"));
            body.put("asOf", asOf.toString());
            body.put("filters", filter.describe());
            body.put("sections", sections);
            snapshot = mapper.writeValueAsString(body);
            checksum = sha256(snapshot);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            status = "FAILED";
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            snapshot = "{}";
            checksum = sha256(snapshot);
        }
        try {
            jdbc.update("insert into rpt_report_run (run_ref, definition_code, definition_version, as_of, run_trigger,"
                            + " run_by, run_at, status, checksum, parameters, snapshot, error) values (?, ?, ?, ?, ?, ?, ?, ?, ?,"
                            + " ?, ?, ?)", runRef, code, col(d, "version_no"), java.sql.Date.valueOf(asOf), trigger, actor,
                    LocalDateTime.now(), status, checksum, String.valueOf(col(d, "filter_params")), snapshot,
                    error == null ? null : error.length() > 500 ? error.substring(0, 500) : error);
        } catch (DuplicateKeyException race) {
            throw new ConflictException("Report " + code + " has just been run.");
        }
        return snapshotOf(runRef);
    }

    private Map<String, Object> definition(String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from rpt_report_definition where code = ?",
                code.toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) {
            throw new NotFoundException("Report " + code + " not found in the catalogue");
        }
        return rows.get(0);
    }

    private Map<String, Object> definitionView(Map<String, Object> d) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("code", col(d, "code"));
        v.put("name", col(d, "name"));
        v.put("description", col(d, "description"));
        v.put("sections", List.of(String.valueOf(col(d, "sections")).split(",")));
        try {
            v.put("filter", mapper.readTree(String.valueOf(col(d, "filter_params"))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            v.put("filter", Map.of());
        }
        v.put("frequency", col(d, "frequency"));
        v.put("owner", col(d, "owner"));
        v.put("recipients", col(d, "recipients"));
        v.put("enabled", col(d, "enabled"));
        v.put("version", col(d, "version_no"));
        v.put("updatedBy", col(d, "updated_by"));
        return v;
    }

    private static Map<String, String> filterOf(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.fields().forEachRemaining(e -> {
                if (!e.getValue().isNull() && !e.getValue().asText().isBlank()) {
                    out.put(e.getKey(), e.getValue().asText().trim());
                }
            });
        }
        return out;
    }

    private static Map<String, Object> lower(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            String[] parts = k.toLowerCase(Locale.ROOT).split("_");
            StringBuilder key = new StringBuilder(parts[0]);
            for (int i = 1; i < parts.length; i++) {
                key.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
            }
            m.put(key.toString(), v instanceof java.sql.Timestamp t ? t.toLocalDateTime()
                    : v instanceof java.sql.Date dt ? dt.toLocalDate() : v instanceof java.sql.Clob c ? clob(c) : v);
        });
        return m;
    }

    private static String clob(java.sql.Clob c) {
        try {
            return c.getSubString(1, (int) c.length());
        } catch (java.sql.SQLException e) {
            return null;
        }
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

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
