package com.citypulse.catalog.enrichment;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Tuning for the enrichment worker.
 *
 * @param enabled       master switch — the worker and scheduler only wire when true
 * @param dryRun        run + validate but never persist (cost/observability check)
 * @param batchSize     events per model call
 * @param promptVersion current prompt version; a bump re-enriches everything
 * @param model         recorded as {@code enrichment_model} on each row
 * @param dailyCallBudget  model calls allowed per Pacific day (80% of the free-tier RPD)
 * @param minCallInterval  pause between two calls in one cycle (keeps under the RPM)
 */
@ConfigurationProperties(prefix = "app.enrichment")
public record EnrichmentProperties(
        boolean enabled,
        boolean dryRun,
        int batchSize,
        int promptVersion,
        String model,
        int dailyCallBudget,
        Duration minCallInterval
) {

    public EnrichmentProperties {
        if (batchSize <= 0) {
            batchSize = 10;
        }
        if (promptVersion <= 0) {
            promptVersion = 1;
        }
        if (model == null || model.isBlank()) {
            model = "stub";
        }
        if (dailyCallBudget <= 0) {
            dailyCallBudget = 400;
        }
        if (minCallInterval == null) {
            minCallInterval = Duration.ofSeconds(6);
        }
    }
}
