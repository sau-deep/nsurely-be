package com.nsurely.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-001 / NS-ARC-004: nsurely is one service. A release records the build of that service. */
@Service
public class ReleasePromotions {

    static final String STAGE = "SERVICE";

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public ReleasePromotions(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        return jdbc.query("select * from ops_promotion order by id desc", (rs, n) -> view(rs.getString("build_ref"),
                rs.getString("stage"), rs.getString("note"), rs.getString("recorded_by"),
                rs.getTimestamp("recorded_at") == null ? null : rs.getTimestamp("recorded_at").toLocalDateTime()));
    }

    /** {buildRef, stage SERVICE, note}. The one running service is the only stage. */
    @Transactional
    public Map<String, Object> record(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        String build = text(body, "buildRef");
        String stage = text(body, "stage").toUpperCase(Locale.ROOT);
        String note = body.path("note").asText("").trim();
        if (!STAGE.equals(stage)) {
            throw new InvalidFieldException("stage", "stage must be SERVICE. This application is one service.");
        }
        if (build.length() > 80) {
            throw new InvalidFieldException("buildRef", "buildRef must be at most 80 characters.");
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "select * from ops_promotion where build_ref = ? and stage = ?", build, stage);
        if (!existing.isEmpty()) {
            return view(build, stage, String.valueOf(col(existing.get(0), "note")),
                    String.valueOf(col(existing.get(0), "recorded_by")), null);
        }
        jdbc.update("insert into ops_promotion (build_ref, stage, note, recorded_by, recorded_at) values (?, ?, ?, ?, ?)",
                build, stage, note.isEmpty() ? null : note.substring(0, Math.min(note.length(), 300)),
                user.getUsername(), LocalDateTime.now());
        return view(build, stage, note, user.getUsername(), LocalDateTime.now());
    }

    private static Map<String, Object> view(String build, String stage, String note, String by, LocalDateTime at) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("buildRef", build);
        row.put("stage", stage);
        row.put("note", note);
        row.put("recordedBy", by);
        row.put("recordedAt", at == null ? null : at.toString());
        return row;
    }

    private static String text(JsonNode body, String field) {
        String value = body == null ? "" : body.path(field).asText("").trim();
        if (value.isEmpty()) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return value;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object value = row.get(name);
        return value != null ? value : row.get(name.toUpperCase(Locale.ROOT));
    }
}
