package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.config.RuntimeConfigService;
import com.citypulse.catalog.ops.JobRunRecorder;
import com.openai.core.JsonField;
import com.openai.core.JsonValue;
import com.openai.core.http.Headers;
import com.openai.errors.RateLimitException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EnrichmentSchedulerTest {

    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");
    private static final Instant RESET = Instant.parse("2026-12-21T08:00:00Z");

    private final EventEnrichmentService service = mock(EventEnrichmentService.class);
    private final GeminiBudget budget = mock(GeminiBudget.class);
    private final JobRunRecorder recorder = mock(JobRunRecorder.class);
    private final Clock clock = mock(Clock.class);
    private final RuntimeConfigService config = mock(RuntimeConfigService.class);
    private final List<Duration> sleeps = new ArrayList<>();
    private final EnrichmentScheduler scheduler = new EnrichmentScheduler(service, budget, recorder,
            new EnrichmentProperties(true, false, 10, 1, "m", 400, Duration.ofSeconds(6)),
            clock, sleeps::add, config, Duration.ofMinutes(5));

    EnrichmentSchedulerTest() {
        when(config.getInt(anyString(), anyInt())).thenAnswer(call -> call.getArgument(1));
        when(config.getBool(anyString(), anyBoolean())).thenAnswer(call -> call.getArgument(1));
        when(config.getDuration(anyString(), any())).thenAnswer(call -> call.getArgument(1));
        when(clock.instant()).thenReturn(NOW);
        when(budget.remaining()).thenReturn(400);
        when(budget.nextReset()).thenReturn(RESET);
    }

    static RateLimitException rateLimit(String window) {
        String quotaId = window.equals("per day")
                ? "GenerateRequestsPerDayPerProjectPerModel-FreeTier"
                : "GenerateRequestsPerMinutePerProjectPerModel-FreeTier";
        // Gemini's OpenAI-compatible endpoint answers 429 with a JSON array body.
        JsonValue body = JsonValue.from(List.of(Map.of("error", Map.of(
                "code", 429,
                "message", "You exceeded your current quota",
                "status", "RESOURCE_EXHAUSTED",
                "details", List.of(Map.of("violations", List.of(Map.of("quotaId", quotaId))))))));
        @SuppressWarnings({"unchecked", "rawtypes"})
        JsonField<com.openai.models.ErrorObject> error = (JsonField) body;
        return RateLimitException.builder().headers(Headers.builder().build()).error(error).build();
    }

    private static EnrichmentBatchReport full() {
        return new EnrichmentBatchReport(10, 9, 1, 0, null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> recordedCounts(String status) {
        ArgumentCaptor<Map<String, Object>> counts = ArgumentCaptor.forClass(Map.class);
        verify(recorder).record(eq("ENRICHMENT"), eq(NOW), eq(NOW), eq(status), counts.capture(), any());
        return counts.getValue();
    }

    @Test
    void cycleStopsAtBudget() {
        when(budget.remaining()).thenReturn(2);
        when(service.enrichPending(10)).thenReturn(full());

        scheduler.run();

        verify(service, times(2)).enrichPending(10);
        assertThat(recordedCounts("PARTIAL")).isEqualTo(Map.of(
                "tried", 20, "enriched", 18, "invalid", 2, "llm_calls", 2, "calls_left_today", 0));
    }

    @Test
    void waitsMinIntervalBetweenCalls() {
        when(service.enrichPending(10)).thenReturn(full(), new EnrichmentBatchReport(3, 3, 0, 0, null));

        scheduler.run();

        assertThat(sleeps).containsExactly(Duration.ofSeconds(6));
        assertThat(recordedCounts("SUCCESS")).containsEntry("llm_calls", 2)
                .containsEntry("calls_left_today", 398);
    }

    @Test
    void stopsCycleOn429WithoutRetry() {
        RateLimitException tooMany = rateLimit("per minute");
        when(service.enrichPending(10)).thenReturn(new EnrichmentBatchReport(10, 0, 0, 10, tooMany));

        scheduler.run();

        verify(service, times(1)).enrichPending(10);
        assertThat(sleeps).isEmpty();
        verify(recorder).record(eq("ENRICHMENT"), any(), any(), eq("PARTIAL"), anyMap(), eq(tooMany.toString()));

        when(clock.instant()).thenReturn(NOW.plusSeconds(301));
        scheduler.run();
        verify(service, times(2)).enrichPending(10);
    }

    @Test
    void pausesUntilResetOnDailyExhaustion() {
        when(service.enrichPending(10))
                .thenReturn(new EnrichmentBatchReport(10, 0, 0, 10, rateLimit("per day")));

        scheduler.run();
        scheduler.run();

        verify(service, times(1)).enrichPending(10);
        verify(recorder, times(1)).record(anyString(), any(), any(), anyString(), anyMap(), any());

        when(clock.instant()).thenReturn(RESET);
        scheduler.run();
        verify(service, times(2)).enrichPending(10);
    }

    @Test
    void exhaustedBudgetPausesWithoutCallOrRow() {
        when(budget.remaining()).thenReturn(0);

        scheduler.run();

        verify(service, never()).enrichPending(10);
        verify(recorder, never()).record(any(), any(), any(), any(), any(), any());

        // A raised budget takes effect on the next tick, not at the Pacific reset.
        when(budget.remaining()).thenReturn(5);
        when(service.enrichPending(10)).thenReturn(new EnrichmentBatchReport(2, 2, 0, 0, null));
        scheduler.run();
        verify(service).enrichPending(10);
    }

    @Test
    void dryRunMakesOneCall() {
        EnrichmentScheduler dryRun = new EnrichmentScheduler(service, budget, recorder,
                new EnrichmentProperties(true, true, 10, 1, "m", 400, Duration.ofSeconds(6)),
                clock, sleeps::add, config, Duration.ofMinutes(5));
        when(service.enrichPending(10)).thenReturn(full());

        dryRun.run();

        verify(service, times(1)).enrichPending(10);
        assertThat(recordedCounts("SUCCESS")).containsEntry("llm_calls", 1);
    }

    @Test
    void stopsCycleAtPacificReset() {
        when(clock.instant()).thenReturn(NOW, NOW, RESET);
        when(service.enrichPending(10)).thenReturn(full());

        scheduler.run();

        verify(service, times(1)).enrichPending(10);
        verify(recorder).record(eq("ENRICHMENT"), eq(NOW), eq(RESET), eq("PARTIAL"), anyMap(), any());
    }

    @Test
    void softPausedSkipsCycle() {
        when(config.getBool("enrichment.soft-paused", false)).thenReturn(true);

        scheduler.run();

        verify(budget, never()).remaining();
        verify(service, never()).enrichPending(anyInt());
        verify(recorder, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    void skipsTicksUntilConfiguredIntervalHasPassed() {
        when(service.enrichPending(10)).thenReturn(new EnrichmentBatchReport(0, 0, 0, 0, null));

        scheduler.run();
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));
        scheduler.run();
        verify(service, times(1)).enrichPending(10);

        when(clock.instant()).thenReturn(NOW.plusSeconds(301));
        scheduler.run();
        verify(service, times(2)).enrichPending(10);
    }

    @Test
    void runtimeBatchSizeIsUsedPerCycle() {
        when(config.getInt("enrichment.batch-size", 10)).thenReturn(3);
        when(service.enrichPending(3)).thenReturn(new EnrichmentBatchReport(2, 2, 0, 0, null));

        scheduler.run();

        verify(service).enrichPending(3);
    }

    @Test
    void oversizedBatchSizeFallsBackToDefault() {
        when(config.getInt("enrichment.batch-size", 10)).thenReturn(5000);
        when(service.enrichPending(10)).thenReturn(new EnrichmentBatchReport(2, 2, 0, 0, null));

        scheduler.run();

        verify(service).enrichPending(10);
    }
}
