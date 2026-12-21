package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH11-002: staff see nothing until a portfolio row is recorded. A row of kind ALL is the whole book. Any
 * narrower row (customer, policy, product, intermediary, scheme) replaces ALL. A super administrator sees the book.
 * Customers are never matched by name.
 */
@Service
public class PortfolioScope {

    static final Set<String> KINDS = Set.of("CUSTOMER", "POLICY", "PRODUCT", "INTERMEDIARY", "SCHEME", "ALL");

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public PortfolioScope(EntityManager em, JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.em = em;
        this.security = security;
        this.jdbc = jdbc;
    }

    /** The signed-in user's book. Open when they are not limited. */
    @Transactional(readOnly = true)
    public Access access() {
        AppUser user;
        try {
            user = security.authenticatedUser();
        } catch (RuntimeException notSignedIn) {
            return Access.open();
        }
        // The staff book does not apply to a portal customer. The shop checks that a policy is theirs.
        // A desk user with no row still sees nothing (NS-SH11-002).
        if (user.isSuperAdmin() || !user.isStaffUser()) {
            return Access.open();
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select scope_kind, scope_ref from sec_staff_scope where lower(username) = ?",
                user.getUsername().toLowerCase(Locale.ROOT));
        if (rows.isEmpty()) {
            return Access.closed();
        }
        Access access = new Access();
        boolean wholeBook = false;
        for (Map<String, Object> row : rows) {
            String kind = String.valueOf(col(row, "scope_kind"));
            String ref = String.valueOf(col(row, "scope_ref"));
            switch (kind) {
                case "ALL" -> wholeBook = true;
                case "CUSTOMER" -> access.customers.add(ref);
                case "POLICY" -> access.policies.add(ref);
                case "PRODUCT" -> access.products.add(ref);
                case "INTERMEDIARY" -> access.policies.addAll(assigned(ref));
                case "SCHEME" -> {
                    access.schemes.add(ref);
                    access.customers.addAll(members(ref));
                }
                default -> {
                }
            }
        }
        boolean narrowed = !access.customers.isEmpty() || !access.policies.isEmpty() || !access.products.isEmpty()
                || !access.schemes.isEmpty();
        if (!narrowed) {
            return wholeBook ? Access.open() : Access.closed();
        }
        if (!access.policies.isEmpty()) {
            for (Object[] pair : em.createQuery(
                    "select p.ref, p.customerRef from InsurancePolicy p where p.ref in :refs", Object[].class)
                    .setParameter("refs", access.policies).getResultList()) {
                if (pair[1] != null) {
                    access.customers.add(pair[1].toString());
                }
            }
        }
        return access;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String username) {
        security.authenticatedUser().validateHasPermissionTo("READ_USER");
        String user = username == null ? "" : username.trim();
        List<Map<String, Object>> rows = user.isEmpty()
                ? jdbc.queryForList("select * from sec_staff_scope order by username, id")
                : jdbc.queryForList("select * from sec_staff_scope where lower(username) = ? order by username, id",
                        user.toLowerCase(Locale.ROOT));
        return rows.stream().map(PortfolioScope::view).toList();
    }

    /** {username, kind, ref} adds one portfolio row. */
    @Transactional
    public Map<String, Object> grant(JsonNode body) {
        AppUser actor = security.authenticatedUser();
        actor.validateHasPermissionTo("UPDATE_USER");
        String username = text(body, "username").toLowerCase(Locale.ROOT);
        String kind = text(body, "kind").toUpperCase(Locale.ROOT);
        String ref = text(body, "ref");
        if (!KINDS.contains(kind)) {
            throw new IllegalArgumentException("kind must be one of " + String.join(", ", KINDS) + ".");
        }
        Integer users = jdbc.queryForObject("select count(*) from app_user where lower(username) = ?", Integer.class,
                username);
        if (users == null || users == 0) {
            throw new NotFoundException("User " + username + " not found");
        }
        requireTarget(kind, ref);
        List<Map<String, Object>> existing = jdbc.queryForList(
                "select * from sec_staff_scope where lower(username) = ? and scope_kind = ? and scope_ref = ?",
                username, kind, ref);
        if (!existing.isEmpty()) {
            return view(existing.get(0));
        }
        jdbc.update("insert into sec_staff_scope (username, scope_kind, scope_ref, recorded_by, recorded_at)"
                + " values (?, ?, ?, ?, ?)", username, kind, ref, actor.getUsername(), LocalDateTime.now());
        return view(jdbc.queryForList(
                "select * from sec_staff_scope where lower(username) = ? and scope_kind = ? and scope_ref = ?",
                username, kind, ref).get(0));
    }

    @Transactional
    public void revoke(long id) {
        security.authenticatedUser().validateHasPermissionTo("UPDATE_USER");
        int n = jdbc.update("delete from sec_staff_scope where id = ?", id);
        if (n == 0) {
            throw new NotFoundException("Portfolio scope " + id + " not found");
        }
    }

    private void requireTarget(String kind, String ref) {
        String table = switch (kind) {
            case "CUSTOMER" -> "ins_customer";
            case "POLICY" -> "ins_policy";
            case "INTERMEDIARY" -> "dist_intermediary";
            case "SCHEME" -> "ins_scheme";
            default -> null;
        };
        if (table == null) {
            return;
        }
        Integer n = jdbc.queryForObject("select count(*) from " + table + " where record_ref = ?", Integer.class, ref);
        if (n == null || n == 0) {
            throw new NotFoundException(kind.toLowerCase(Locale.ROOT) + " " + ref + " not found");
        }
    }

    private List<String> assigned(String intermediaryRef) {
        return em.createQuery("select a.policyRef from PolicyAssignment a where a.intermediary.ref = :ref",
                        String.class)
                .setParameter("ref", intermediaryRef)
                .getResultList();
    }

    private List<String> members(String schemeRef) {
        return em.createQuery("select m.partyRef from SchemeMember m where m.scheme.ref = :ref and m.partyRef is not null",
                        String.class)
                .setParameter("ref", schemeRef)
                .getResultList();
    }

    private static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", col(row, "id"));
        v.put("username", col(row, "username"));
        v.put("kind", col(row, "scope_kind"));
        v.put("ref", col(row, "scope_ref"));
        v.put("recordedBy", col(row, "recorded_by"));
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String text(JsonNode body, String field) {
        String v = body == null ? "" : body.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return v;
    }

    /** The records one user may see. */
    public static final class Access {
        private boolean open;
        private final java.util.HashSet<String> customers = new java.util.HashSet<>();
        private final java.util.HashSet<String> policies = new java.util.HashSet<>();
        private final java.util.HashSet<String> products = new java.util.HashSet<>();
        private final java.util.HashSet<String> schemes = new java.util.HashSet<>();

        static Access open() {
            Access access = new Access();
            access.open = true;
            return access;
        }

        static Access closed() {
            return new Access();
        }

        public boolean allowsPolicy(InsurancePolicy policy) {
            return open || customers.contains(policy.getCustomerRef()) || policies.contains(policy.getRef())
                    || products.contains(policy.getProduct());
        }

        public boolean allowsClaim(InsuranceClaim claim) {
            return open || customers.contains(claim.getCustomerRef()) || policies.contains(claim.getPolicyRef())
                    || products.contains(claim.getProduct());
        }

        public boolean allowsCustomer(String ref) {
            return open || customers.contains(ref);
        }

        public boolean allowsApplication(InsuranceApplication application) {
            return open || customers.contains(application.getCustomerRef()) || products.contains(application.getProduct());
        }

        public boolean allowsScheme(String ref) {
            return open || schemes.contains(ref);
        }

        /** Detail, export and group reads use the same book as the lists. An out-of-book record is not found. */
        public void requirePolicy(InsurancePolicy policy) {
            if (!allowsPolicy(policy)) {
                throw new NotFoundException("Policy " + policy.getRef() + " not found");
            }
        }

        public void requireClaim(InsuranceClaim claim) {
            if (!allowsClaim(claim)) {
                throw new NotFoundException("Claim " + claim.getRef() + " not found");
            }
        }

        public void requireScheme(String ref) {
            if (!allowsScheme(ref)) {
                throw new NotFoundException("Scheme " + ref + " not found");
            }
        }
    }
}
