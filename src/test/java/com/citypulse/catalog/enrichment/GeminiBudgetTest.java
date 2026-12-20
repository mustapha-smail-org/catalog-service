package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.ops.JobRunRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GeminiBudgetTest {

    private final JobRunRepository runs = mock(JobRunRepository.class);

    private GeminiBudget budgetAt(String parisTime) {
        Instant now = OffsetDateTime.parse(parisTime).toInstant();
        return new GeminiBudget(Clock.fixed(now, ZoneId.of("Europe/Paris")), runs, () -> 400);
    }

    @Test
    void budgetResetsAtPacificMidnight() {
        Instant dec19Pacific = Instant.parse("2026-12-19T08:00:00Z");
        Instant dec20Pacific = Instant.parse("2026-12-20T08:00:00Z");
        when(runs.enrichmentCallsSince(dec19Pacific)).thenReturn(390L);
        when(runs.enrichmentCallsSince(dec20Pacific)).thenReturn(0L);

        GeminiBudget before = budgetAt("2026-12-20T08:59:00+01:00");
        assertThat(before.callsUsedToday()).isEqualTo(390);
        assertThat(before.remaining()).isEqualTo(10);
        assertThat(before.nextReset()).isEqualTo(dec20Pacific);

        GeminiBudget after = budgetAt("2026-12-20T09:00:00+01:00");
        assertThat(after.callsUsedToday()).isZero();
        assertThat(after.remaining()).isEqualTo(400);
        assertThat(after.nextReset()).isEqualTo(Instant.parse("2026-12-21T08:00:00Z"));
    }
}
