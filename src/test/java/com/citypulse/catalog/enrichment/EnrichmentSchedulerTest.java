package com.citypulse.catalog.enrichment;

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
    private final List<Duration> sleeps = new ArrayList<>();
    private final EnrichmentScheduler scheduler = new EnrichmentScheduler(service, budget, recorder,
            new EnrichmentProperties(true, false, 10, 1, "m", 400, Duration.ofSeconds(6)),
            clock, sleeps::add);

    EnrichmentSchedulerTest() {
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
        when(service.enrichPending()).thenReturn(full());

        scheduler.run();

        verify(service, times(2)).enrichPending();
        assertThat(recordedCounts("PARTIAL")).isEqualTo(Map.of(
                "tried", 20, "enriched", 18, "invalid", 2, "llm_calls", 2, "calls_left_today", 0));
    }

    @Test
    void waitsMinIntervalBetweenCalls() {
        when(service.enrichPending()).thenReturn(full(), new EnrichmentBatchReport(3, 3, 0, 0, null));

        scheduler.run();

        assertThat(sleeps).containsExactly(Duration.ofSeconds(6));
        assertThat(recordedCounts("SUCCESS")).containsEntry("llm_calls", 2)
                .containsEntry("calls_left_today", 398);
    }

    @Test
    void stopsCycleOn429WithoutRetry() {
        RateLimitException tooMany = rateLimit("per minute");
        when(service.enrichPending()).thenReturn(new EnrichmentBatchReport(10, 0, 0, 10, tooMany));

        scheduler.run();

        verify(service, times(1)).enrichPending();
        assertThat(sleeps).isEmpty();
        verify(recorder).record(eq("ENRICHMENT"), any(), any(), eq("PARTIAL"), anyMap(), eq(tooMany.toString()));

        scheduler.run();
        verify(service, times(2)).enrichPending();
    }

    @Test
    void pausesUntilResetOnDailyExhaustion() {
        when(service.enrichPending())
                .thenReturn(new EnrichmentBatchReport(10, 0, 0, 10, rateLimit("per day")));

        scheduler.run();
        scheduler.run();

        verify(service, times(1)).enrichPending();
        verify(recorder, times(1)).record(anyString(), any(), any(), anyString(), anyMap(), any());

        when(clock.instant()).thenReturn(RESET);
        scheduler.run();
        verify(service, times(2)).enrichPending();
    }

    @Test
    void exhaustedBudgetPausesWithoutCallOrRow() {
        when(budget.remaining()).thenReturn(0);

        scheduler.run();

        verify(service, never()).enrichPending();
        verify(recorder, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    void dryRunMakesOneCall() {
        EnrichmentScheduler dryRun = new EnrichmentScheduler(service, budget, recorder,
                new EnrichmentProperties(true, true, 10, 1, "m", 400, Duration.ofSeconds(6)),
                clock, sleeps::add);
        when(service.enrichPending()).thenReturn(full());

        dryRun.run();

        verify(service, times(1)).enrichPending();
        assertThat(recordedCounts("SUCCESS")).containsEntry("llm_calls", 1);
    }

    @Test
    void stopsCycleAtPacificReset() {
        when(clock.instant()).thenReturn(NOW, NOW, RESET);
        when(service.enrichPending()).thenReturn(full());

        scheduler.run();

        verify(service, times(1)).enrichPending();
        verify(recorder).record(eq("ENRICHMENT"), eq(NOW), eq(RESET), eq("PARTIAL"), anyMap(), any());
    }
}
