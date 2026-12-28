package com.nsurely.deployment;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The agreed one-hour soak: 25 users for 3600 seconds. It stays out of the default suite and runs only when
 * {@code nsurely.soak=true}.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-soak")
@AutoConfigureMockMvc
@EnabledIfSystemProperty(named = "nsurely.soak", matches = "true")
class SoakTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void oneHourAtTheAgreedLoad() throws Exception {
        int users = 25;
        int durationSeconds = 3600;
        int p95Limit = 3000;
        double maxErrors = 0.01;
        List<Long> latencies = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger errors = new AtomicInteger();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(users);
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
        assertThat(pool.awaitTermination(durationSeconds + 120L, TimeUnit.SECONDS)).isTrue();
        List<Long> sorted = new ArrayList<>(latencies);
        sorted.sort(Long::compareTo);
        int requests = sorted.size();
        long p95 = sorted.get((int) Math.ceil(0.95 * sorted.size()) - 1);
        double errorRate = errors.get() / (double) requests;
        assertThat(requests).isGreaterThan(users);
        assertThat(p95).isLessThanOrEqualTo(p95Limit);
        assertThat(errorRate).isLessThanOrEqualTo(maxErrors);
        Files.createDirectories(Path.of("ops/evidence"));
        Files.writeString(Path.of("ops/evidence/SOAK-EVIDENCE.md"), """
                # One-hour soak

                | Item | Measured |
                | --- | --- |
                | Users | %d |
                | Duration | %d seconds |
                | Requests | %d |
                | p95 | %d ms (limit %d) |
                | Error rate | %.4f (limit %.2f) |
                | Result | PASS |
                """.formatted(users, durationSeconds, requests, p95, p95Limit, errorRate, maxErrors));
    }
}
