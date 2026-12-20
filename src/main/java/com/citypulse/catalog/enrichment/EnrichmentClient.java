package com.citypulse.catalog.enrichment;

import java.util.List;

/**
 * Asks the model to enrich a batch of events in one call and returns its raw
 * text; {@link EnrichmentValidator#parseBatch} turns it into results. Tests use
 * a fake. Implementations may throw to signal a transient failure.
 */
public interface EnrichmentClient {

    String enrichBatch(List<EnrichmentInput> inputs);
}
