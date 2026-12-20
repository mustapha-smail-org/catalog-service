package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.ops.JobRunRepository;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.function.IntSupplier;

/** Daily Gemini call budget, counted per Pacific day because that is when Google resets the quota. */
public class GeminiBudget {

    private static final ZoneId QUOTA_ZONE = ZoneId.of("America/Los_Angeles");

    private final Clock clock;
    private final JobRunRepository runs;
    private final IntSupplier dailyCalls;

    public GeminiBudget(Clock clock, JobRunRepository runs, IntSupplier dailyCalls) {
        this.clock = clock;
        this.runs = runs;
        this.dailyCalls = dailyCalls;
    }

    public int callsUsedToday() {
        return (int) runs.enrichmentCallsSince(today().atStartOfDay(QUOTA_ZONE).toInstant());
    }

    public int remaining() {
        return Math.max(0, dailyCalls.getAsInt() - callsUsedToday());
    }

    public Instant nextReset() {
        return today().plusDays(1).atStartOfDay(QUOTA_ZONE).toInstant();
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), QUOTA_ZONE);
    }
}
