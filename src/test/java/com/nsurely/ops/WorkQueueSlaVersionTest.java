package com.nsurely.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** NS-SH10-001: a queue item keeps the SLA of the definition version in force when it was opened. */
class WorkQueueSlaVersionTest {

    private static final LocalDateTime T = LocalDateTime.of(2026, 11, 1, 9, 0);

    @Test
    void anItemKeepsTheSlaInForceWhenItWasOpened() {
        List<Map<String, Object>> versions = List.of(
                Map.of("versionNo", 2, "slaHours", 8, "changedAt", T.plusDays(10)),
                Map.of("versionNo", 1, "slaHours", 24, "changedAt", T));
        assertThat(WorkQueueService.slaWhenOpened(versions, T.plusDays(5), 8)).isEqualTo(24);
        assertThat(WorkQueueService.slaWhenOpened(versions, T.plusDays(11), 8)).isEqualTo(8);
        assertThat(WorkQueueService.slaWhenOpened(versions, T.minusDays(1), 8)).isEqualTo(8);
        assertThat(WorkQueueService.slaWhenOpened(null, T, 8)).isEqualTo(8);
    }
}
