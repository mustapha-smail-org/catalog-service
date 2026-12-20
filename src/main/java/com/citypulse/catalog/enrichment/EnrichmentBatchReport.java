package com.citypulse.catalog.enrichment;

import org.springframework.lang.Nullable;

/**
 * Outcome of one enrichment batch. {@code enriched} counts events that produced
 * a valid result (persisted, or would-be-persisted in dry-run); {@code skipped}
 * counts invalid or missing items; {@code failed} counts events sent in a call
 * that threw ({@code callError}), which are not recorded as attempts.
 */
public record EnrichmentBatchReport(
        int selected,
        int enriched,
        int skipped,
        int failed,
        @Nullable RuntimeException callError
) {

    public int tried() {
        return enriched + skipped + failed;
    }

    public boolean called() {
        return tried() > 0;
    }
}
