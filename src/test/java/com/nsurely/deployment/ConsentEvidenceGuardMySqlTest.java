package com.nsurely.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * NS-34 (SCRUM-15) on a real MySQL 8 with binary logging on (stock MySQL 8). Runs in CI's mysql-migration job; set
 * NSURELY_IT_MYSQL_URL (e.g. jdbc:mysql://127.0.0.1:3306/), NSURELY_IT_MYSQL_ADMIN_USER and NSURELY_IT_MYSQL_ADMIN_PASSWORD
 * to run it locally. Each case migrates a fresh schema with least-privilege migrator and runtime accounts.
 */
@EnabledIfEnvironmentVariable(named = "NSURELY_IT_MYSQL_URL", matches = ".+")
class ConsentEvidenceGuardMySqlTest {

    private static final String URL = System.getenv("NSURELY_IT_MYSQL_URL");
    private static final String ADMIN = env("NSURELY_IT_MYSQL_ADMIN_USER", "root");
    private static final String ADMIN_PASSWORD = env("NSURELY_IT_MYSQL_ADMIN_PASSWORD", "root");
    private static final String OPTIONS = "?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=UTC";

    @Test
    void stockMySqlWithoutThePrivilegeFailsTheMigrationAndTheGuardSaysWhy() throws Exception {
        Fixture f = fixture(false);
        assertThatThrownBy(() -> migrate(f)).isInstanceOf(LiquibaseException.class)
                .hasMessageContaining("269-consent-evidence-guard");

        ConsentEvidenceGuard guard = new ConsentEvidenceGuard(f.runtime(), true);
        ConsentEvidenceGuard.Status status = guard.check();
        assertThat(status.mysql()).isTrue();
        assertThat(status.guarded()).isFalse();
        assertThat(status.missing()).containsExactly("trg_consent_log_no_delete", "trg_consent_log_no_update");
        assertThat(status.diagnostic()).contains("TRIGGER").contains("log_bin_trust_function_creators")
                .contains("269-consent-evidence-guard");
        assertThatThrownBy(guard::afterSingletonsInstantiated).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("trg_consent_log_no_update");
        assertThat(guard.health().getStatus().getCode()).isEqualTo("DOWN");
        // Readiness-only mode: the application may start, but it reports DOWN.
        new ConsentEvidenceGuard(f.runtime(), false).afterSingletonsInstantiated();
    }

    @Test
    void aValidSetupRejectsConsentUpdateAndDelete() throws Exception {
        Fixture f = fixture(true);
        migrate(f);

        ConsentEvidenceGuard guard = new ConsentEvidenceGuard(f.runtime(), true);
        assertThat(guard.check().guarded()).isTrue();
        assertThat(guard.check().runtimePrivileges()).isEmpty();
        // The DML-only runtime cannot list the triggers (information_schema shows them only to TRIGGER holders),
        // so it proves them with a rolled-back probe row, which leaves nothing behind.
        assertThat(guard.check().diagnostic()).contains("rolled-back probe");
        try (Connection c = f.runtime().getConnection(); Statement s = c.createStatement();
                var rs = s.executeQuery("SELECT COUNT(*) FROM declaration_consent_log")) {
            rs.next();
            assertThat(rs.getInt(1)).isZero();
        }
        guard.afterSingletonsInstantiated();
        assertThat(guard.health().getStatus().getCode()).isEqualTo("UP");

        try (Connection c = f.runtime().getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO declaration_consent_log (customer_ref, policy_ref, accuracy_confirmed,"
                    + " terms_accepted, data_protection_accepted, false_information_acknowledged, otp_verified_at,"
                    + " recorded_by) VALUES ('CUS-1', 'POL-1', 1, 1, 1, 1, CURRENT_TIMESTAMP(6), 'it')");
            assertThatThrownBy(() -> s.executeUpdate("UPDATE declaration_consent_log SET recorded_by = 'x'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("immutable evidence")
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("45000"));
            assertThatThrownBy(() -> s.executeUpdate("DELETE FROM declaration_consent_log"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("immutable evidence");
        }
        // Migrating again changes nothing: 051's and 269's guards are in place, 269 is marked ran.
        migrate(f);
        assertThat(guard.check().present()).hasSize(2);
    }

    private record Fixture(String schema, String migrator, DataSource runtime) {
    }

    /** A fresh schema, a migrator with every schema privilege (TRIGGER included, SUPER not) and a DML-only runtime. */
    private static Fixture fixture(boolean trustTriggerCreators) throws SQLException {
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String schema = "nsurely_it_" + id;
        String migrator = "mig_" + id;
        String runtime = "run_" + id;
        // CREATE DATABASE / CREATE USER / GRANT take no bind parameters, so the names are concatenated; they are
        // generated here from a UUID and can only ever be lower-case hex with a fixed prefix.
        assertThat(id).matches("[0-9a-f]{10}");
        try (Connection c = DriverManager.getConnection(URL + OPTIONS, ADMIN, ADMIN_PASSWORD);
                Statement s = c.createStatement()) {
            var rs = s.executeQuery("SELECT @@log_bin");
            rs.next();
            assertThat(rs.getInt(1)).as("binary logging must be on, as on stock MySQL 8").isEqualTo(1);
            s.execute("SET GLOBAL log_bin_trust_function_creators = " + (trustTriggerCreators ? 1 : 0));
            s.execute("CREATE DATABASE " + schema);
            s.execute("CREATE USER '" + migrator + "'@'%' IDENTIFIED BY 'Migrator-" + id + "'");
            s.execute("GRANT ALL PRIVILEGES ON " + schema + ".* TO '" + migrator + "'@'%'");
            s.execute("CREATE USER '" + runtime + "'@'%' IDENTIFIED BY 'Runtime-" + id + "'");
            s.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + schema + ".* TO '" + runtime + "'@'%'");
        }
        return new Fixture(schema, migrator,
                new DriverManagerDataSource(URL + schema + OPTIONS, runtime, "Runtime-" + id));
    }

    @SuppressWarnings("deprecation")
    private static void migrate(Fixture f) throws Exception {
        String id = f.migrator().substring(4);
        try (Connection c = DriverManager.getConnection(URL + f.schema() + OPTIONS, f.migrator(), "Migrator-" + id)) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(c));
            new Liquibase("db/changelog/db.changelog-master.yaml", new ClassLoaderResourceAccessor(), database)
                    .update(new Contexts("!demo"), new LabelExpression());
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
