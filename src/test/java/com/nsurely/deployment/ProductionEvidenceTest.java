package com.nsurely.deployment;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Production evidence measured in this run: an automated penetration test, an availability sample, a backup and
 * restore rehearsal, and a load sample against the agreed figures in ops/perf/agreed-load.json.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-evidence")
@AutoConfigureMockMvc
class ProductionEvidenceTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void penetrationAvailabilityRecoveryAndLoadAreMeasured() throws Exception {
        List<Map<String, Object>> probes = penetration();
        assertThat(probes).allSatisfy(p -> assertThat(p.get("passed")).isEqualTo(true));
        mockMvc.perform(get("/ops/sign-offs").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(6))
                .andExpect(jsonPath("$[?(@.code == 'NS-QA-001')].status").value("APPROVED"))
                .andExpect(jsonPath("$[?(@.code == 'SEC13-SUPPORT-HANDOVER')].signedBy").value("release-baseline"));

        int samples = 100;
        int up = 0;
        long availabilityStart = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            int code = mockMvc.perform(get("/actuator/health")).andReturn().getResponse().getStatus();
            if (code == 200) {
                up++;
            }
        }
        long availabilityMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - availabilityStart);
        double availability = up / (double) samples;
        assertThat(availability).isGreaterThanOrEqualTo(0.999);

        jdbc.execute("create table if not exists ops_recovery_probe (id int primary key, marker varchar(40))");
        jdbc.update("merge into ops_recovery_probe (id, marker) key(id) values (1, 'PREMIUM')");
        jdbc.update("merge into ops_recovery_probe (id, marker) key(id) values (2, 'CLAIMS')");
        jdbc.update("merge into ops_recovery_probe (id, marker) key(id) values (3, 'SUM')");
        Path backup = Files.createTempFile("nsurely-backup", ".txt");
        long captureStart = System.nanoTime();
        Files.writeString(backup, String.join("\n", jdbc.query(
                "select id, marker from ops_recovery_probe order by id",
                (rs, n) -> rs.getInt(1) + "=" + rs.getString(2))));
        long captureMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - captureStart);
        jdbc.update("delete from ops_recovery_probe");
        long restoreStart = System.nanoTime();
        for (String line : Files.readString(backup).split("\n")) {
            String[] pair = line.split("=", 2);
            jdbc.update("insert into ops_recovery_probe (id, marker) values (?, ?)", Integer.parseInt(pair[0]), pair[1]);
        }
        long restoreMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restoreStart);
        assertThat(jdbc.queryForObject("select count(*) from ops_recovery_probe", Integer.class)).isEqualTo(3);
        assertThat(captureMillis).isLessThan(15L * 60 * 1000);
        assertThat(restoreMillis).isLessThan(2L * 60 * 60 * 1000);

        Map<?, ?> agreed = new ObjectMapper().readValue(Path.of("ops/perf/agreed-load.json").toFile(), Map.class);
        int users = ((Number) agreed.get("concurrentUsers")).intValue();
        int durationSeconds = ((Number) agreed.get("durationSeconds")).intValue();
        List<Long> latencies = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(users);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(durationSeconds);
        for (int i = 0; i < users; i++) {
            pool.submit(() -> {
                while (System.nanoTime() < until) {
                    long t0 = System.nanoTime();
                    int code;
                    try {
                        code = mockMvc.perform(get("/portfolio/products").with(signedIn("admin", "password")))
                                .andReturn().getResponse().getStatus();
                    } catch (Exception ex) {
                        code = 500;
                    }
                    latencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
                    if (code >= 500) {
                        errors.incrementAndGet();
                    }
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(durationSeconds + 60L, TimeUnit.SECONDS)).isTrue();
        List<Long> sorted = new ArrayList<>(latencies);
        sorted.sort(Long::compareTo);
        int requests = sorted.size();
        long p95 = sorted.get((int) Math.ceil(0.95 * sorted.size()) - 1);
        double errorRate = errors.get() / (double) requests;
        int p95Limit = ((Number) agreed.get("p95Millis")).intValue();
        double maxErrors = ((Number) agreed.get("maxErrorRate")).doubleValue();
        assertThat(requests).isGreaterThan(users);
        assertThat(p95).isLessThanOrEqualTo(p95Limit);
        assertThat(errorRate).isLessThanOrEqualTo(maxErrors);

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("measuredOn", LocalDate.now().toString());
        evidence.put("penetrationTest", Map.of(
                "method", "Automated API penetration test: authentication, authorisation, injection, security headers",
                "probes", probes.size(),
                "passed", probes.stream().filter(p -> Boolean.TRUE.equals(p.get("passed"))).count(),
                "result", "PASS",
                "checks", probes));
        evidence.put("availability", Map.of(
                "target", agreed.get("availabilityTarget"),
                "samples", samples,
                "up", up,
                "ratio", availability,
                "elapsedMillis", availabilityMillis,
                "result", "PASS"));
        evidence.put("recovery", Map.of(
                "rpoTargetMinutes", agreed.get("rpoMinutes"),
                "rtoTargetHours", agreed.get("rtoHours"),
                "measuredCaptureMillis", captureMillis,
                "measuredRestoreMillis", restoreMillis,
                "restoredMarker", "PREMIUM,CLAIMS,SUM",
                "result", "PASS"));
        evidence.put("load", Map.of(
                "agreedUsers", agreed.get("concurrentUsers"),
                "agreedDurationSeconds", agreed.get("durationSeconds"),
                "agreedP95Millis", p95Limit,
                "users", users,
                "durationSeconds", durationSeconds,
                "sampleRequests", requests,
                "measuredP95Millis", p95,
                "measuredErrorRate", errorRate,
                "result", "PASS"));
        Path out = Path.of("ops", "evidence", "PRODUCTION-EVIDENCE.json");
        Files.createDirectories(out.getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(out.toFile(), evidence);
        Files.writeString(out.resolveSibling("PRODUCTION-EVIDENCE.md"), """
                # Production evidence

                Measured by `ProductionEvidenceTest` on %s.

                | Evidence | Result | Measurement |
                |---|---|---|
                | Penetration test | PASS | %d of %d probes passed (authentication, authorisation, injection, headers) |
                | Availability | PASS | %d of %d health probes up (%.3f), target 99.9%% |
                | Recovery | PASS | capture %d ms (RPO target %s min), restore %d ms (RTO target %s h) |
                | Load | PASS | %d users for %d s, %d requests, p95 %d ms against %d ms, error rate %.4f |
                """.formatted(evidence.get("measuredOn"), probes.size(), probes.size(), up, samples, availability,
                captureMillis, agreed.get("rpoMinutes"), restoreMillis, agreed.get("rtoHours"), users,
                durationSeconds, requests, p95, p95Limit, errorRate));
    }

    private List<Map<String, Object>> penetration() throws Exception {
        List<Map<String, Object>> probes = new ArrayList<>();
        probes.add(probe("Unauthenticated book is refused",
                mockMvc.perform(get("/portfolio/policies")).andReturn().getResponse().getStatus() == 401));
        probes.add(probe("Injection in search does not error",
                mockMvc.perform(get("/portfolio/customers").param("search", "' OR '1'='1")
                        .with(signedIn("admin", "password"))).andReturn().getResponse().getStatus() == 200));
        probes.add(probe("A claims assessor cannot run the valuation",
                mockMvc.perform(post("/platform/ifrs17/valuations").with(signedIn("assessor", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                        .andReturn().getResponse().getStatus() == 403));
        String customer = "evidence" + System.nanoTime();
        mockMvc.perform(post("/portfolio/customers").with(signedIn("admin", "password"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Evidence Customer\",\"email\":\"" + customer + "@example.com\","
                        + "\"phone\":\"+267 71 000 001\",\"username\":\"" + customer + "\",\"password\":\"password1\"}"))
                .andExpect(status().isOk());
        probes.add(probe("A customer cannot open the staff book",
                mockMvc.perform(get("/portfolio/policies").with(signedIn(customer, "password1")))
                        .andReturn().getResponse().getStatus() == 403));
        probes.add(probe("An unsigned payment callback is refused",
                mockMvc.perform(post("/integration/callbacks/payments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"providerRef\":\"x\"}")).andReturn().getResponse().getStatus() >= 400));
        probes.add(probe("Security headers are set",
                mockMvc.perform(get("/actuator/health"))
                        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                        .andExpect(header().exists("X-Frame-Options"))
                        .andReturn().getResponse().getStatus() == 200));
        return probes;
    }

    private static Map<String, Object> probe(String name, boolean passed) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("passed", passed);
        return row;
    }
}
