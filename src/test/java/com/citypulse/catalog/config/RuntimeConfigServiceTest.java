package com.citypulse.catalog.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RuntimeConfigServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private Instant now = Instant.parse("2026-12-20T10:00:00Z");
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    private final RuntimeConfigService service = new RuntimeConfigService(jdbc, clock);

    private void stored(String key, String value) {
        when(jdbc.queryForList(anyString(), eq(String.class), eq(key))).thenReturn(List.of(value));
    }

    @Test
    void readsStoredValues() {
        stored("a", "7");
        stored("b", "PT2M");
        stored("c", "true");

        assertThat(service.getInt("a", 1)).isEqualTo(7);
        assertThat(service.getDuration("b", Duration.ZERO)).isEqualTo(Duration.ofMinutes(2));
        assertThat(service.getBool("c", false)).isTrue();
    }

    @Test
    void invalidRuntimeValueFallsBackToDefault() {
        stored("a", "abc");
        stored("b", "5 minutes");
        stored("c", "maybe");

        assertThat(service.getInt("a", 10)).isEqualTo(10);
        assertThat(service.getDuration("b", Duration.ofMinutes(5))).isEqualTo(Duration.ofMinutes(5));
        assertThat(service.getBool("c", true)).isTrue();
        assertThat(service.getInt("missing", 4)).isEqualTo(4);
    }

    @Test
    void unreadableDatabaseFallsBackToDefault() {
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));

        assertThat(service.getInt("a", 10)).isEqualTo(10);
    }

    @Test
    void valuesAreCachedFor30Seconds() {
        stored("a", "7");
        service.getInt("a", 1);
        now = now.plusSeconds(29);
        service.getInt("a", 1);
        verify(jdbc, times(1)).queryForList(anyString(), eq(String.class), eq("a"));

        stored("a", "8");
        now = now.plusSeconds(2);
        assertThat(service.getInt("a", 1)).isEqualTo(8);
    }
}
