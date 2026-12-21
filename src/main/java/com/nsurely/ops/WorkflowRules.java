package com.nsurely.ops;

import com.nsurely.security.domain.AppUser;
import com.nsurely.security.domain.Role;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * NS-SH10-001/003: the parts of a workflow definition that are enforced on the work queue.
 *
 * <ul>
 *   <li>Entry criteria: conditions joined by AND, each {@code field op value} with op one of = != &gt; &gt;= &lt; &lt;=
 *       (e.g. {@code amount >= 10000 AND status = Under Review}); an item that does not meet them is not in the
 *       queue. Blank criteria admit every item.</li>
 *   <li>Roles: comma-separated role names; when given, only a user holding one of them may act.</li>
 *   <li>Authority: an item above the definition's authority limit may be acted on only by a user whose role has an
 *       authority row for the workflow ({@code wf_authority}) covering the amount. With no limit, nothing is
 *       checked.</li>
 *   <li>Required evidence: listed on the item for the person acting.</li>
 * </ul>
 */
final class WorkflowRules {

    private static final Pattern CONDITION = Pattern.compile("\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*(>=|<=|!=|=|>|<)\\s*(.+?)\\s*");

    private WorkflowRules() {
    }

    static boolean meets(Object criteria, Map<String, Object> row) {
        if (criteria == null || criteria.toString().isBlank()) {
            return true;
        }
        for (String part : criteria.toString().split("(?i)\\s+AND\\s+")) {
            Matcher m = CONDITION.matcher(part);
            if (!m.matches()) {
                continue; // an unreadable condition is shown on the definition page, not silently applied
            }
            Object actual = row.get(m.group(1));
            if (!compare(actual, m.group(2), m.group(3))) {
                return false;
            }
        }
        return true;
    }

    private static boolean compare(Object actual, String op, String expected) {
        if (actual == null) {
            return "!=".equals(op);
        }
        try {
            BigDecimal a = new BigDecimal(actual.toString());
            BigDecimal e = new BigDecimal(expected);
            int c = a.compareTo(e);
            return switch (op) {
                case "=" -> c == 0;
                case "!=" -> c != 0;
                case ">" -> c > 0;
                case ">=" -> c >= 0;
                case "<" -> c < 0;
                default -> c <= 0;
            };
        } catch (NumberFormatException notNumeric) {
            boolean equal = actual.toString().equalsIgnoreCase(expected);
            return "!=".equals(op) ? !equal : "=".equals(op) && equal;
        }
    }

    static boolean inRoles(AppUser user, Object roles) {
        if (roles == null || roles.toString().isBlank()) {
            return true;
        }
        // Each entry is a role name or a permission code the role must hold.
        List<String> names = list(roles);
        for (String x : names) {
            if (com.nsurely.security.domain.PermissionCatalog.isKnown(x) && user.hasPermissionTo(x)) {
                return true;
            }
        }
        return user.getRoles().stream().filter(r -> !r.isDisabled()).map(Role::getName)
                .anyMatch(n -> names.stream().anyMatch(x -> x.equalsIgnoreCase(n)));
    }

    static boolean withinAuthority(JdbcTemplate jdbc, AppUser user, String workflow, Object amount, Object limit) {
        if (amount == null || limit == null) {
            return true;
        }
        BigDecimal value;
        BigDecimal ceiling;
        try {
            value = new BigDecimal(amount.toString());
            ceiling = new BigDecimal(limit.toString());
        } catch (NumberFormatException e) {
            return true;
        }
        if (value.compareTo(ceiling) <= 0) {
            return true;
        }
        for (Role role : user.getRoles()) {
            if (role.isDisabled()) {
                continue;
            }
            BigDecimal max = jdbc.queryForObject("select max(max_amount) from wf_authority where workflow_code = ? and"
                    + " lower(role_name) = lower(?)", BigDecimal.class, workflow, role.getName());
            if (max != null && value.compareTo(max) <= 0) {
                return true;
            }
        }
        return false;
    }

    static List<String> list(Object csv) {
        if (csv == null || csv.toString().isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.toString().split("[,;\\n]")).map(String::trim).filter(s -> !s.isEmpty())
                .toList();
    }
}
