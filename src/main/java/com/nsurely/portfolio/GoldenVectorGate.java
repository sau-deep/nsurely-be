package com.nsurely.portfolio;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * NS-SH03-006: the deployment gate. On start-up every built-in golden vector (leap-year and birthday ages, rounding,
 * loading, proration, refund) is run; if any fails the installation refuses to start
 * ({@code nsurely.release.golden-gate}, on by default), so a build that calculates differently is never deployed.
 * CI runs the same vectors in {@code GoldenVectorGateTest}.
 */
@Component
public class GoldenVectorGate implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(GoldenVectorGate.class);

    private final boolean enabled;

    public GoldenVectorGate(@Value("${nsurely.release.golden-gate:true}") boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<ProductControls.Vector> failed = ProductControls.goldenVectors().stream().filter(v -> !v.passed()).toList();
        if (failed.isEmpty()) {
            log.info("Golden vectors: all {} passed", ProductControls.goldenVectors().size());
            return;
        }
        String detail = String.join("; ", failed.stream().map(v -> v.name() + " expected " + v.expected() + " got "
                + v.actual()).toList());
        if (enabled) {
            throw new IllegalStateException("Deployment gate: golden vectors failed: " + detail);
        }
        log.warn("Golden vectors failed (gate off): {}", detail);
    }
}
