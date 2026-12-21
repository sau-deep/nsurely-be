package com.nsurely.platform;

import java.sql.Date;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decisions D01 to D18 (specification section 13). A decision is closed when it has a dated approval and the
 * configuration in this build is the one that approval names.
 */
@Service
public class InsurerDecisions {

    private final JdbcTemplate jdbc;

    public InsurerDecisions(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return jdbc.query("select * from ins_release_decision order by code", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", rs.getString("code"));
            row.put("title", rs.getString("title"));
            row.put("owner", rs.getString("owner"));
            row.put("gates", rs.getString("gates"));
            row.put("resolution", rs.getString("resolution"));
            row.put("status", rs.getString("status"));
            Date from = rs.getDate("effective_from");
            row.put("effectiveFrom", from == null ? null : from.toLocalDate().toString());
            row.put("approvedBy", rs.getString("approved_by"));
            Timestamp at = rs.getTimestamp("approved_at");
            row.put("approvedAt", at == null ? null : at.toLocalDateTime().toString());
            return row;
        });
    }

    /** True when that decision is approved and in force. */
    @Transactional(readOnly = true)
    public boolean approved(String code) {
        Integer n = jdbc.queryForObject(
                "select count(*) from ins_release_decision where code = ? and status = 'APPROVED'", Integer.class, code);
        return n != null && n > 0;
    }
}
