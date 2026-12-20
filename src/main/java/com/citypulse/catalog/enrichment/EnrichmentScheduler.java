package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.ops.JobRunRecorder;
import com.openai.errors.RateLimitException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Fires the enrichment worker on a fixed cadence. Each cycle sends batches
 * back-to-back, {@code minCallInterval} apart, until nothing is left, the daily
 * budget is spent, or a call fails (a 429 is never retried). One ENRICHMENT
 * job_runs row per cycle; none while paused on an exhausted daily quota.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.enrichment.enabled", havingValue = "true")
public class EnrichmentScheduler {

    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final EventEnrichmentService service;
    private final GeminiBudget budget;
    private final JobRunRecorder recorder;
    private final EnrichmentProperties properties;
    private final Clock clock;
    private final Sleeper sleeper;
    private Instant pausedUntil = Instant.MIN;

    @Autowired
    public EnrichmentScheduler(EventEnrichmentService service, GeminiBudget budget, JobRunRecorder recorder,
                               EnrichmentProperties properties, Clock clock) {
        this(service, budget, recorder, properties, clock, Thread::sleep);
    }

    EnrichmentScheduler(EventEnrichmentService service, GeminiBudget budget, JobRunRecorder recorder,
                        EnrichmentProperties properties, Clock clock, Sleeper sleeper) {
        this.service = service;
        this.budget = budget;
        this.recorder = recorder;
        this.properties = properties;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    @Scheduled(
            initialDelayString = "${app.enrichment.initial-delay-ms:60000}",
            fixedDelayString = "${app.enrichment.interval-ms:300000}"
    )
    public void run() {
        if (clock.instant().isBefore(pausedUntil)) {
            return;
        }
        int left = budget.remaining();
        if (left <= 0) {
            pausedUntil = budget.nextReset();
            log.info("Enrichment budget spent, paused until {}", pausedUntil);
            return;
        }

        Instant started = clock.instant();
        Instant reset = budget.nextReset();
        int tried = 0;
        int enriched = 0;
        int invalid = 0;
        int calls = 0;
        String status = "SUCCESS";
        String error = null;
        try {
            while (true) {
                if (left <= 0) {
                    status = "PARTIAL";
                    break;
                }
                if (calls > 0) {
                    sleeper.sleep(properties.minCallInterval());
                    // New Pacific day: this row is keyed on started_at, so stop and let the next cycle count afresh.
                    if (!clock.instant().isBefore(reset)) {
                        status = "PARTIAL";
                        break;
                    }
                }
                EnrichmentBatchReport report = service.enrichPending();
                if (report.called()) {
                    calls++;
                    left--;
                }
                tried += report.tried();
                enriched += report.enriched();
                invalid += report.skipped();
                if (report.callError() != null) {
                    status = "PARTIAL";
                    error = report.callError().toString();
                    if (isDailyQuotaExhausted(report.callError())) {
                        pausedUntil = budget.nextReset();
                        log.warn("Gemini daily quota exhausted, paused until {}", pausedUntil);
                    }
                    break;
                }
                // Dry run saves nothing, so the next batch would be the same events again.
                if (!report.called() || report.selected() < properties.batchSize() || properties.dryRun()) {
                    break;
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            status = "PARTIAL";
            error = exception.toString();
        } catch (RuntimeException exception) {
            log.error("Enrichment cycle failed", exception);
            status = "FAILED";
            error = exception.toString();
        }

        recorder.record("ENRICHMENT", started, clock.instant(), status, Map.of(
                "tried", tried, "enriched", enriched, "invalid", invalid,
                "llm_calls", calls, "calls_left_today", left), error);
    }

    // Spring AI 2.0.1 calls through the openai-java SDK, which throws RateLimitException on 429.
    static boolean isDailyQuotaExhausted(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RateLimitException rateLimit) {
                String text = rateLimit.getMessage() + " " + rateLimit.body();
                return text.contains("RESOURCE_EXHAUSTED") && text.contains("PerDay");
            }
        }
        return false;
    }
}
