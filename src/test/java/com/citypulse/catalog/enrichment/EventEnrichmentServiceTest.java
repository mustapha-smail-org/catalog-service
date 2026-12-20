package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.repository.EventRepository;
import com.openai.core.JsonField;
import com.openai.core.JsonValue;
import com.openai.core.http.Headers;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventEnrichmentServiceTest {

    private final EventRepository eventRepository = mock(EventRepository.class);
    private final EnrichmentStore store = mock(EnrichmentStore.class);
    private final EnrichmentClient client = mock(EnrichmentClient.class);
    private final EnrichmentValidator validator = new EnrichmentValidator();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private List<String> logged(Level level) {
        return logs.list.stream().filter(e -> e.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }

    EventEnrichmentServiceTest() {
        logs.start();
        ((Logger) LoggerFactory.getLogger(EventEnrichmentService.class)).addAppender(logs);
    }

    private static final Instant NOW = Instant.parse("2026-08-10T12:00:00Z");

    private static String validItem(String id) {
        return """
                {"id":"%s","categories":["CONCERT"],"moodAffinities":["FESTIF"],
                 "socialContexts":["ENTRE_AMIS"],"semanticTags":["techno"],
                 "energyLevel":"INTENSE","environmentFallback":null,
                 "uniquenessScore":60,"qualityScore":70}""".formatted(id);
    }

    private EventEnrichmentService service(boolean dryRun) {
        EnrichmentProperties props =
                new EnrichmentProperties(true, dryRun, 10, 1, "test-model", 400, null);
        return new EventEnrichmentService(eventRepository, store, client, validator, props,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private List<String> select(int count) {
        List<String> ids = IntStream.rangeClosed(1, count).mapToObj(i -> "e" + i).toList();
        when(eventRepository.findIdsNeedingEnrichment(1, NOW, NOW.minus(Duration.ofHours(24)), 10))
                .thenReturn(ids);
        ids.forEach(id -> when(store.loadInput(id)).thenReturn(Optional.of(new EnrichmentInput(
                id, "Title " + id, null, null, List.of(), null, null, "gratuit", "OUTDOOR"))));
        return ids;
    }

    @Test
    void partialBatchStoresValidItemsOnly() {
        List<String> ids = select(10);
        String valid = ids.subList(0, 8).stream()
                .map(EventEnrichmentServiceTest::validItem).collect(Collectors.joining(","));
        String invalid = validItem("e9").replace("CONCERT", "BOGUS");
        when(client.enrichBatch(anyList())).thenReturn("[" + valid + "," + invalid + "]");

        EnrichmentBatchReport report = service(false).enrichPending(10);

        assertThat(report).isEqualTo(new EnrichmentBatchReport(10, 8, 2, 0, null));
        verify(client, times(1)).enrichBatch(anyList());
        verify(store, times(8)).save(any(), any(EnrichmentResult.class));
        verify(store, never()).save(eq("e9"), any());
        verify(store, never()).save(eq("e10"), any());
        verify(store).recordAttempts(Set.copyOf(ids.subList(0, 8)), Set.of("e9", "e10"));
    }

    private static JsonField<com.openai.models.ErrorObject> errorBody() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        JsonField<com.openai.models.ErrorObject> error = (JsonField) JsonValue.from(Map.of());
        return error;
    }

    private EnrichmentBatchReport callFails(RuntimeException failure) {
        select(2);
        when(client.enrichBatch(anyList())).thenThrow(failure);
        return service(false).enrichPending(10);
    }

    private void assertBackedOff(RuntimeException failure) {
        assertThat(callFails(failure)).isEqualTo(new EnrichmentBatchReport(2, 0, 0, 2, failure));
        verify(store, never()).save(any(), any());
        verify(store).recordAttempts(Set.of(), Set.of("e1", "e2"));
    }

    private void assertRetryable(RuntimeException failure) {
        assertThat(callFails(failure).callError()).isSameAs(failure);
        verify(store, never()).save(any(), any());
        verify(store, never()).recordAttempts(any(), any());
    }

    @Test
    void attemptsRecordedOnTimeout() {
        assertBackedOff(new OpenAIIoException("timeout", new SocketTimeoutException("Read timed out")));
    }

    @Test
    void attemptsRecordedOn400() {
        assertBackedOff(BadRequestException.builder().headers(Headers.builder().build()).error(errorBody()).build());
    }

    @Test
    void noAttemptsOn401() {
        assertRetryable(UnauthorizedException.builder().headers(Headers.builder().build()).error(errorBody()).build());
        assertThat(logged(Level.ERROR)).singleElement().asString().contains("401");
    }

    @Test
    void noAttemptsOn5xx() {
        assertRetryable(InternalServerException.builder().statusCode(503).headers(Headers.builder().build())
                .error(errorBody()).build());
    }

    @Test
    void noAttemptsOnConnectionRefused() {
        assertRetryable(new OpenAIIoException("refused", new ConnectException("Connection refused")));
    }

    @Test
    void noAttemptsOnUnclassifiedFailure() {
        assertRetryable(new RuntimeException("boom"));
    }

    @Test
    void noRetryOn429() {
        select(2);
        RateLimitException tooMany = EnrichmentSchedulerTest.rateLimit("per minute");
        when(client.enrichBatch(anyList())).thenThrow(tooMany);

        EnrichmentBatchReport report = service(false).enrichPending(10);

        verify(client, times(1)).enrichBatch(anyList());
        assertThat(report.callError()).isSameAs(tooMany);
    }

    @Test
    void dryRunValidatesButPersistsNothing() {
        select(1);
        when(client.enrichBatch(anyList())).thenReturn("[" + validItem("e1") + "]");

        EnrichmentBatchReport report = service(true).enrichPending(10);

        assertThat(report.enriched()).isEqualTo(1);
        assertThat(logged(Level.INFO)).anyMatch(m -> m.startsWith("[dry-run]") && m.contains("techno"));
        verify(store, never()).save(any(), any());
        verify(store, never()).recordAttempts(any(), any());
    }

    @Test
    void noCallWhenNothingIsPending() {
        select(0);

        assertThat(service(false).enrichPending(10)).isEqualTo(new EnrichmentBatchReport(0, 0, 0, 0, null));
        verify(client, never()).enrichBatch(anyList());
    }
}
