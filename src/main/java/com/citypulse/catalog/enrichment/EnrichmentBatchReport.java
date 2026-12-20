package com.citypulse.catalog.enrichment;

/**
 * Outcome of one enrichment cycle. {@code enriched} counts events that produced
 * a valid result (persisted, or would-be-persisted in dry-run); {@code skipped}
 * counts invalid or missing items; {@code failed} counts events whose batch
 * call kept throwing. Every non-enriched event is retried after the back-off.
 */
public record EnrichmentBatchReport(
        int selected,
        int enriched,
        int skipped,
        int failed
) {
}
