package com.nsurely.reporting;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

/**
 * SCRUM-64: report SQL on a real MySQL 8. H2 accepts column aliases that MySQL reads as operators (MEMBER), so only
 * MySQL shows them. Uses the same NSURELY_IT_MYSQL_* variables as ConsentEvidenceGuardMySqlTest; skipped without them.
 * Each run creates its own schema.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "NSURELY_IT_MYSQL_URL", matches = ".+")
class ReportingMySqlTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ReportDrill drill;

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        String schema = "nsurely_it_" + UUID.randomUUID().toString().substring(0, 8);
        registry.add("spring.datasource.url", () -> System.getenv("NSURELY_IT_MYSQL_URL") + schema
                + "?createDatabaseIfNotExist=true&allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.username", () -> env("NSURELY_IT_MYSQL_ADMIN_USER"));
        registry.add("spring.datasource.password", () -> env("NSURELY_IT_MYSQL_ADMIN_PASSWORD"));
    }

    @Test
    void employerAndLenderExportsHoldOnlyTheirOwnRecords() throws Exception {
        PartnerExports.assertIsolated(mockMvc, jdbc);
    }

    @Test
    void aPartnerWithClosedPortalAccessCannotExport() throws Exception {
        PartnerExports.assertClosedAccessRefused(mockMvc, jdbc);
    }

    @Test
    void everyDrillThroughRuns() throws Exception {
        Map<?, ?> specs = (Map<?, ?>) ReflectionTestUtils.getField(drill, "specs");
        Map<String, Integer> statuses = new TreeMap<>();
        for (Object key : specs.keySet()) {
            statuses.put(key.toString(), mockMvc.perform(get("/reports/drill").param("key", key.toString())
                    .with(signedIn("admin", "password"))).andReturn().getResponse().getStatus());
        }
        assertThat(statuses).isNotEmpty().allSatisfy((key, status) -> assertThat(status).isEqualTo(200));
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "root" : value;
    }
}
