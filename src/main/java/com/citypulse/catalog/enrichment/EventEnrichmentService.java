package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.repository.EventRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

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
 * <p>Failure ladder (enrichment is additive — it never blocks serving):
 * transient client errors are retried in-cycle then the whole batch counts as
 * failed; invalid output is held back; both back the event off for 24 h.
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

    public EnrichmentBatchReport enrichPending() {
        Instant now = clock.instant();
        List<String> ids = eventRepository.findIdsNeedingEnrichment(
                properties.promptVersion(), now, now.minus(Duration.ofHours(24)),
                properties.batchSize());

        List<EnrichmentInput> inputs = ids.stream()
                .map(store::loadInput)
                .flatMap(Optional::stream)
                .toList();
        if (inputs.isEmpty()) {
            return report(new EnrichmentBatchReport(ids.size(), 0, 0, 0));
        }
        Set<String> sent = inputs.stream().map(EnrichmentInput::id).collect(Collectors.toSet());

        String raw;
        try {
            raw = callWithRetry(inputs);
        } catch (RuntimeException exception) {
            log.warn("Enrichment call failed for {} events after retries: {}",
                    sent.size(), exception.toString());
            if (!properties.dryRun()) {
                store.recordAttempts(Set.of(), sent);
            }
            return report(new EnrichmentBatchReport(ids.size(), 0, 0, sent.size()));
        }

        Map<String, EnrichmentResult> valid = validator.parseBatch(raw, sent);
        Set<String> rejected = new HashSet<>(sent);
        rejected.removeAll(valid.keySet());

        if (properties.dryRun()) {
            log.info("[dry-run] would enrich {}", valid.keySet());
        } else {
            valid.forEach(store::save);
            store.recordAttempts(valid.keySet(), rejected);
        }

        return report(new EnrichmentBatchReport(ids.size(), valid.size(), rejected.size(), 0));
    }

    private EnrichmentBatchReport report(EnrichmentBatchReport report) {
        log.info("Enrichment cycle: {}", report);
        return report;
    }

    private String callWithRetry(List<EnrichmentInput> inputs) {
        RuntimeException last = null;

        for (int attempt = 0; attempt <= properties.maxRetries(); attempt++) {
            try {
                return client.enrichBatch(inputs);
            } catch (RuntimeException exception) {
                last = exception;
                log.debug("Enrichment batch attempt {} failed: {}",
                        attempt, exception.toString());
            }
        }

        throw last;
    }
}
