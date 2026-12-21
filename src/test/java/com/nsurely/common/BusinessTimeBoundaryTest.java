package com.nsurely.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * NS-33: UTC instants and Africa/Gaborone business dates are different things. Botswana is UTC+2 all year, so from
 * 22:00 UTC the business date is already the next day, whatever zone the server clock runs in.
 */
class BusinessTimeBoundaryTest {

    @AfterEach
    void restore() {
        new BusinessTime("SYSTEM");
    }

    @Test
    void theBusinessDateTurnsAtTwentyTwoHundredUtc() {
        new BusinessTime("Africa/Gaborone");
        assertThat(BusinessTime.today(fixed("2026-12-15T21:59:59Z"))).isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(BusinessTime.today(fixed("2026-12-15T22:00:00Z"))).isEqualTo(LocalDate.of(2026, 12, 16));
        assertThat(BusinessTime.dateOf(Instant.parse("2026-12-31T22:30:00Z"))).isEqualTo(LocalDate.of(2027, 1, 1));
    }

    @Test
    void aRecordedAtTimeOnTheServerClockFallsOnTheInsurersDate() {
        new BusinessTime("Africa/Gaborone");
        LocalDateTime serverClock = Instant.parse("2026-12-15T22:15:00Z").atZone(ZoneId.systemDefault())
                .toLocalDateTime();
        assertThat(BusinessTime.dateOf(serverClock)).isEqualTo(LocalDate.of(2026, 12, 16));
        assertThat(BusinessTime.toLocal(serverClock)).isEqualTo(LocalDateTime.of(2026, 12, 16, 0, 15));
        assertThat(BusinessTime.dateOf((LocalDateTime) null)).isNull();
    }

    @Test
    void theZoneIsExplicitAndAnUnknownOneIsRefusedAtStartup() {
        new BusinessTime("Africa/Gaborone");
        assertThat(BusinessTime.zone()).isEqualTo(ZoneId.of("Africa/Gaborone"));
        assertThatThrownBy(() -> new BusinessTime("Gaborone/Nowhere")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Africa/Gaborone");
    }

    private static Clock fixed(String instant) {
        return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    }
}
