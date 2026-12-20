package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.repository.EventRepository;
import com.openai.errors.BadRequestException;
import com.openai.errors.PermissionDeniedException;
import com.openai.errors.UnauthorizedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.InterruptedIOException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The enrichment worker: picks a batch of events whose enrichment is missing or
 * stale, enriches them in one {@link EnrichmentClient} call, keeps the valid
 * items and hands them to {@link EnrichmentStore}; every sent event is recorded
 * as an attempt (invalid or missing items count as failures). Isolated from the Kafka consumer and the
 * REST path (Track B locked decision); only wires when {@code app.enrichment.enabled}.
 *
 * <p>The model call sits between two short store transactions and is never
 * itself transactional, so no DB connection is held during the (slow) call.
 *
 * <p>Failure ladder (enrichment is additive — it never blocks serving): a failed
 * call is reported back to {@link EnrichmentScheduler}, which stops the cycle (a timeout or
 * 400 also backs the batch off for 24 h);
 * invalid output is held back and backs the event off for 24 h.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "app.enrichment.enabled", havingValue = "true")
public class EventEnrichmentService {

    private final EventRepository eventRepository;
    private final EnrichmentStore store;
    private final EnrichmentClient client;
    private final EnrichmentValidator validator;
    private final EnrichmentProperties properties;
    private final Clock clock;

    public EventEnrichmentService(EventRepository eventRepository,
                                  EnrichmentStore store,
                                  EnrichmentClient client,
                                  EnrichmentValidator validator,
                                  EnrichmentProperties properties,
                                  Clock clock) {
        this.eventRepository = eventRepository;
        this.store = store;
        this.client = client;
        this.validator = validator;
        this.properties = properties;
        this.clock = clock;
    }

    /** Enriches one batch of up to {@code batchSize} events with at most one model call. */
    public EnrichmentBatchReport enrichPending(int batchSize) {
        Instant now = clock.instant();
        List<String> ids = eventRepository.findIdsNeedingEnrichment(
                properties.promptVersion(), now, now.minus(Duration.ofHours(24)),
                batchSize);

        List<EnrichmentInput> inputs = ids.stream()
                .map(store::loadInput)
                .flatMap(Optional::stream)
                .toList();
        if (inputs.isEmpty()) {
            return report(new EnrichmentBatchReport(ids.size(), 0, 0, 0, null));
        }
        Set<String> sent = inputs.stream().map(EnrichmentInput::id).collect(Collectors.toSet());

        String raw;
        try {
            raw = client.enrichBatch(inputs);
        } catch (RuntimeException exception) {
            // No retry. Only a batch-shaped failure (timeout, 400) backs the batch off;
            // 429, 401/403, 5xx and connection errors leave it eligible next cycle.
            if (isBatchShaped(exception)) {
                store.recordAttempts(Set.of(), sent);
            }
            if (isAuthFailure(exception)) {
                log.error("Gemini rejected the key or permission, check GEMINI_API_KEY: {}", exception.toString());
            }
            log.warn("Enrichment call failed for {} events: {}", sent.size(), exception.toString());
            return report(new EnrichmentBatchReport(ids.size(), 0, 0, sent.size(), exception));
        }

        Map<String, EnrichmentResult> valid = validator.parseBatch(raw, sent);
        Set<String> rejected = new HashSet<>(sent);
        rejected.removeAll(valid.keySet());

        if (properties.dryRun()) {
            log.info("[dry-run] would enrich {}", valid);
        } else {
            valid.forEach(store::save);
            store.recordAttempts(valid.keySet(), rejected);
        }

        return report(new EnrichmentBatchReport(ids.size(), valid.size(), rejected.size(), 0, null));
    }

    private static boolean isBatchShaped(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof BadRequestException
                    || cause instanceof InterruptedIOException // SocketTimeoutException
                    || cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAuthFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnauthorizedException || cause instanceof PermissionDeniedException) {
                return true;
            }
        }
        return false;
    }

    private EnrichmentBatchReport report(EnrichmentBatchReport report) {
        log.info("Enrichment batch: {}", report);
        return report;
    }
}
