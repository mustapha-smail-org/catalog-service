package com.citypulse.catalog.ops;

import lombok.RequiredArgsConstructor;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class JobRunRecorder {

    static final int MAX_ERROR = 2000;
    private static final Duration RETENTION = Duration.ofDays(90);

    private final JobRunRepository repository;
    private final Clock clock;

    @Transactional
    public void record(String job, Instant started, Instant finished, String status,
                       Map<String, Object> counts, @Nullable String error) {
        JobRun run = new JobRun();
        run.setJob(job);
        run.setStartedAt(started);
        run.setFinishedAt(finished);
        run.setStatus(status);
        run.setCounts(counts);
        run.setError(error != null && error.length() > MAX_ERROR ? error.substring(0, MAX_ERROR) : error);
        repository.save(run);
    }

    @Transactional
    public int purgeOlderThan(Duration d) {
        return repository.deleteByStartedAtBefore(clock.instant().minus(d));
    }

    // Runs only when scheduling is on (EnrichmentConfig, app.enrichment.enabled).
    @Scheduled(cron = "0 0 4 1 * *", zone = "Europe/Paris")
    void purgeMonthly() {
        purgeOlderThan(RETENTION);
    }
}
