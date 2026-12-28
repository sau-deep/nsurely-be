package com.nsurely.deployment;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * NS-34 (SCRUM-15): declaration consent is evidence, so the database itself must refuse to change or delete it. On
 * MySQL that is two BEFORE triggers on {@code declaration_consent_log} (migrations 051 and 269). This guard looks for
 * both once the schema is migrated and before the web server takes traffic: with one missing the application does
 * not start (unless {@code nsurely.consent-evidence.require-guard} is false, when the health check reports DOWN
 * instead), and the message says what to grant and what to re-run. It also warns when the runtime account could
 * drop the guards itself (TRIGGER or SUPER), which the least-privilege runtime role must not hold.
 *
 * <p>Other databases (the embedded H2 of tests and local demos) have no such triggers: there the read-only entity is
 * the only control, and the check reports that instead of failing.
 */
@Component
public class ConsentEvidenceGuard implements SmartInitializingSingleton, HealthIndicator {

    static final String TABLE = "declaration_consent_log";
    static final Map<String, String> GUARDS = Map.of("UPDATE", "trg_consent_log_no_update",
            "DELETE", "trg_consent_log_no_delete");

    private static final Logger log = LoggerFactory.getLogger(ConsentEvidenceGuard.class);

    private final DataSource dataSource;
    private final boolean required;

    private record Cached(Status status, long at) {
    }

    private static final long CACHE_NANOS = TimeUnit.MINUTES.toNanos(5);
    private final AtomicReference<Cached> cache = new AtomicReference<>();

    public ConsentEvidenceGuard(DataSource dataSource,
            @Value("${nsurely.consent-evidence.require-guard:true}") boolean required) {
        this.dataSource = dataSource;
        this.required = required;
    }

    /** What the database enforces for consent evidence right now. */
    public record Status(boolean mysql, List<String> present, List<String> missing, List<String> runtimePrivileges,
            String diagnostic) {

        public boolean guarded() {
            return !mysql || missing.isEmpty();
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        Status status = check();
        cache.set(new Cached(status, System.nanoTime()));
        if (!status.mysql()) {
            log.info("Consent evidence: {}", status.diagnostic());
            return;
        }
        if (!status.runtimePrivileges().isEmpty()) {
            log.warn("Consent evidence: the runtime database account holds {} on this schema and could drop the"
                    + " immutability guards. Run the application with the least-privilege runtime role"
                    + " (docs/CONSENT_EVIDENCE_GUARD.md).", status.runtimePrivileges());
        }
        if (status.guarded()) {
            log.info("Consent evidence: {}", status.diagnostic());
            return;
        }
        if (required) {
            throw new IllegalStateException(status.diagnostic());
        }
        log.error("Consent evidence: {} (nsurely.consent-evidence.require-guard=false: starting, health is DOWN)",
                status.diagnostic());
    }

    @Override
    public Health health() {
        Status status = cachedCheck();
        Health.Builder builder = status.guarded() ? Health.up() : Health.down();
        return builder.withDetail("enforcement", !status.mysql() ? "entity only (not MySQL)"
                        : status.guarded() ? "database triggers" : "MISSING")
                .withDetail("missing", status.missing())
                .build();
    }

    /** The last check if it is under five minutes old: health is polled, and a probe each poll is needless. */
    private Status cachedCheck() {
        Cached last = cache.get();
        if (last != null && System.nanoTime() - last.at() <= CACHE_NANOS) {
            return last.status();
        }
        synchronized (cache) {
            last = cache.get();
            if (last == null || System.nanoTime() - last.at() > CACHE_NANOS) {
                last = new Cached(check(), System.nanoTime());
                cache.set(last);
            }
            return last.status();
        }
    }

    /** Reads the triggers (and the runtime account's privileges) from information_schema. */
    public Status check() {
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            if (product == null || !product.toLowerCase().contains("mysql")) {
                return new Status(false, List.of(), List.of(), List.of(), "not MySQL (" + product
                        + "); consent rows are protected by the read-only entity only.");
            }
        } catch (SQLException e) {
            return new Status(true, List.of(), List.copyOf(GUARDS.values()), List.of(),
                    "could not read the database to check the consent evidence guards: " + e.getMessage());
        }
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Set<String> found = new TreeSet<>();
        jdbc.query("SELECT TRIGGER_NAME, EVENT_MANIPULATION, ACTION_TIMING FROM information_schema.TRIGGERS"
                + " WHERE TRIGGER_SCHEMA = DATABASE() AND EVENT_OBJECT_TABLE = ?", rs -> {
                    String name = rs.getString(1);
                    String event = rs.getString(2);
                    if (name.equals(GUARDS.get(event)) && "BEFORE".equalsIgnoreCase(rs.getString(3))) {
                        found.add(name);
                    }
                }, TABLE);
        // information_schema.TRIGGERS only lists triggers on tables the account holds TRIGGER on, and the
        // least-privilege runtime role does not: what it cannot see, it proves by asking the database to do it.
        boolean probed = false;
        String probeFailure = null;
        if (found.size() < GUARDS.size()) {
            try {
                found.addAll(probe());
                probed = true;
            } catch (SQLException e) {
                probeFailure = e.getMessage();
            }
        }
        List<String> missing = new ArrayList<>();
        GUARDS.values().stream().sorted().filter(g -> !found.contains(g)).forEach(missing::add);
        List<String> privileges = runtimePrivileges(jdbc);
        if (probeFailure != null) {
            // Fail closed, but say what actually happened: the guards are unproven, not known to be absent.
            return new Status(true, List.copyOf(found), List.copyOf(missing), privileges, "could not verify "
                    + String.join(" and ", missing) + " on " + TABLE + ": the runtime account cannot list triggers"
                    + " and the rolled-back probe row itself failed (" + probeFailure + "). Check that the runtime"
                    + " account holds INSERT, UPDATE and DELETE on " + TABLE + " and that the table matches the"
                    + " migrations. See docs/CONSENT_EVIDENCE_GUARD.md.");
        }
        String diagnostic = missing.isEmpty()
                ? TABLE + " refuses UPDATE and DELETE (" + String.join(", ", found) + ")"
                        + (probed ? ", proven by a rolled-back probe row." : ".")
                : TABLE + " is missing " + String.join(" and ", missing) + ", so consent evidence could be changed"
                        + " or deleted. Grant the migrator account TRIGGER on this schema and, because binary logging"
                        + " is on, either set log_bin_trust_function_creators=1 on the server or have a DBA run the"
                        + " migration; then re-run the migrate job (changesets 269-consent-evidence-guard-*). See"
                        + " docs/CONSENT_EVIDENCE_GUARD.md.";
        return new Status(true, List.copyOf(found), List.copyOf(missing), privileges, diagnostic);
    }

    /**
     * The guards the database enforces, shown by behaviour: in one transaction that is always rolled back, insert a
     * probe row and try to UPDATE and then DELETE only that row. A guard refuses with SQLSTATE 45000. No existing
     * evidence row is read or touched, and a rolled-back transaction never reaches the binary log.
     */
    private Set<String> probe() throws SQLException {
        Set<String> enforced = new TreeSet<>();
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try (var insert = c.prepareStatement("INSERT INTO " + TABLE + " (customer_ref, policy_ref,"
                    + " accuracy_confirmed, terms_accepted, data_protection_accepted, false_information_acknowledged,"
                    + " otp_verified_at, recorded_by) VALUES ('GUARD-PROBE', 'GUARD-PROBE', 0, 0, 0, 0,"
                    + " CURRENT_TIMESTAMP(6), 'consent-evidence-guard')", java.sql.Statement.RETURN_GENERATED_KEYS)) {
                insert.executeUpdate();
                long id;
                try (var keys = insert.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("INSERT into " + TABLE + " returned no generated key");
                    }
                    id = keys.getLong(1);
                }
                if (refused(c, "UPDATE " + TABLE + " SET recorded_by = recorded_by WHERE id = ?", id)) {
                    enforced.add(GUARDS.get("UPDATE"));
                }
                if (refused(c, "DELETE FROM " + TABLE + " WHERE id = ?", id)) {
                    enforced.add(GUARDS.get("DELETE"));
                }
            } finally {
                c.rollback();
                c.setAutoCommit(autoCommit);
            }
        }
        return enforced;
    }

    private static boolean refused(Connection c, String sql, long id) throws SQLException {
        try (var statement = c.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.executeUpdate();
            return false;
        } catch (SQLException e) {
            if ("45000".equals(e.getSQLState())) {
                return true;
            }
            throw e;
        }
    }

    /** Privileges of the account this application runs as that would let it drop or replace the guards. */
    private static List<String> runtimePrivileges(JdbcTemplate jdbc) {
        try {
            // CURRENT_USER() is user@host; a host never contains '@' but a user name may, so split at the last one.
            String account = jdbc.queryForObject("SELECT CURRENT_USER()", String.class);
            int at = account.lastIndexOf('@');
            String grantee = "'" + account.substring(0, at) + "'@'" + account.substring(at + 1) + "'";
            Set<String> held = new TreeSet<>();
            held.addAll(jdbc.queryForList("SELECT PRIVILEGE_TYPE FROM information_schema.USER_PRIVILEGES"
                    + " WHERE GRANTEE = ? AND PRIVILEGE_TYPE IN ('TRIGGER', 'SUPER')", String.class, grantee));
            held.addAll(jdbc.queryForList("SELECT PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES"
                    + " WHERE GRANTEE = ? AND TABLE_SCHEMA = DATABASE() AND PRIVILEGE_TYPE = 'TRIGGER'", String.class,
                    grantee));
            return List.copyOf(held);
        } catch (RuntimeException e) {
            return List.of();
        }
    }
}
