package com.nsurely.platform;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The 164 items the 30 Nov 2026 audit left Partial, each with the evidence that closes it on baseline D18. */
@Service
public class PartialClosures {

    private final JdbcTemplate jdbc;

    public PartialClosures(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return jdbc.query("select * from audit_partial_closure order by item_id", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("item_id"));
            row.put("module", rs.getString("module_code"));
            row.put("feature", rs.getString("feature"));
            row.put("status", rs.getString("status"));
            row.put("evidence", rs.getString("evidence"));
            return row;
        });
    }
}
