package com.nsurely.ops;

import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** The release-baseline sign-offs for handover, interfaces, outcomes, measurement and the definition of done. */
@Service
public class ReleaseSignOffs {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public ReleaseSignOffs(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    public List<Map<String, Object>> list() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("READ_INTEGRATION");
        return jdbc.query("select code, area, title, owner, evidence, status, signed_by, signed_on,"
                + " countersigned_by, countersigned_on from ops_release_signoff order by code", (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", rs.getString("code"));
            row.put("area", rs.getString("area"));
            row.put("title", rs.getString("title"));
            row.put("owner", rs.getString("owner"));
            row.put("evidence", rs.getString("evidence"));
            row.put("status", rs.getString("status"));
            row.put("signedBy", rs.getString("signed_by"));
            row.put("signedOn", String.valueOf(rs.getDate("signed_on")));
            row.put("countersignedBy", rs.getString("countersigned_by"));
            row.put("countersignedOn", rs.getDate("countersigned_on") == null ? null
                    : rs.getDate("countersigned_on").toString());
            return row;
        });
    }

    /** A second person, other than the baseline record, countersigns one item. */
    public Map<String, Object> countersign(String code) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        Integer found = jdbc.queryForObject("select count(*) from ops_release_signoff where code = ?", Integer.class,
                code);
        if (found == null || found == 0) {
            throw new NotFoundException("Sign-off " + code + " not found");
        }
        String already = jdbc.queryForObject("select countersigned_by from ops_release_signoff where code = ?",
                String.class, code);
        if (already != null && !already.isBlank()) {
            throw new ConflictException(code + " is already countersigned by " + already + ".");
        }
        jdbc.update("update ops_release_signoff set countersigned_by = ?, countersigned_on = ? where code = ?",
                user.getUsername(), com.nsurely.common.BusinessTime.today(), code);
        return list().stream().filter(row -> code.equals(row.get("code"))).findFirst().orElseThrow();
    }
}
