package com.citypulse.catalog.enrichment;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Enforces the frozen enrichment schema before anything is persisted: closed
 * vocab membership, array caps, single energy level, and 0–100 scores. Returns
 * every problem found so a rejected result can be logged usefully.
 */
@Slf4j
@Component
public class EnrichmentValidator {

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    /**
     * Parses a batch reply into valid results keyed by event id. Prose around the
     * array is ignored (first '[' to last ']'); unknown, duplicate, malformed and
     * invalid items are dropped, so the caller counts them as failed attempts.
     */
    public Map<String, EnrichmentResult> parseBatch(String raw, Set<String> expectedIds) {
        Map<String, EnrichmentResult> results = new HashMap<>();
        int start = raw == null ? -1 : raw.indexOf('[');
        int end = raw == null ? -1 : raw.lastIndexOf(']');
        if (start < 0 || end < start) {
            log.warn("Enrichment reply holds no JSON array");
            return results;
        }

        JsonNode items;
        try {
            items = JSON.readTree(raw.substring(start, end + 1));
        } catch (JacksonException exception) {
            log.warn("Enrichment reply is not valid JSON: {}", exception.getOriginalMessage());
            return results;
        }

        for (JsonNode item : items) {
            String id = item.path("id").asString(null);
            if (id == null || !expectedIds.contains(id) || results.containsKey(id)) {
                continue;
            }
            EnrichmentResult result;
            try {
                result = JSON.treeToValue(item, EnrichmentResult.class);
            } catch (JacksonException exception) {
                log.warn("Discarding malformed enrichment for {}: {}", id, exception.getOriginalMessage());
                continue;
            }
            List<String> errors = validate(result);
            if (errors.isEmpty()) {
                results.put(id, result);
            } else {
                log.warn("Discarding invalid enrichment for {}: {}", id, errors);
            }
        }
        return results;
    }

    public List<String> validate(EnrichmentResult result) {
        List<String> errors = new ArrayList<>();

        if (result == null) {
            errors.add("result is null");
            return errors;
        }

        checkVocab(errors, "categories", result.categories(),
                EnrichmentVocabulary.CATEGORIES, 1, 4);
        checkVocab(errors, "moodAffinities", result.moodAffinities(),
                EnrichmentVocabulary.MOODS, 1, 3);
        checkVocab(errors, "socialContexts", result.socialContexts(),
                EnrichmentVocabulary.SOCIAL_CONTEXTS, 1, 3);

        if (result.energyLevel() == null
                || !EnrichmentVocabulary.ENERGY_LEVELS.contains(result.energyLevel())) {
            errors.add("energyLevel must be one of " + EnrichmentVocabulary.ENERGY_LEVELS);
        }

        if (result.environmentFallback() != null
                && !EnrichmentVocabulary.ENVIRONMENT_FALLBACKS.contains(result.environmentFallback())) {
            errors.add("environmentFallback must be INDOOR, OUTDOOR or null");
        }

        checkScore(errors, "uniquenessScore", result.uniquenessScore());
        checkScore(errors, "qualityScore", result.qualityScore());

        List<String> tags = result.semanticTags();
        if (tags != null && tags.size() > 8) {
            errors.add("semanticTags allows at most 8 entries");
        }

        return errors;
    }

    public boolean isValid(EnrichmentResult result) {
        return validate(result).isEmpty();
    }

    private void checkVocab(List<String> errors, String field, List<String> values,
                            Set<String> allowed, int min, int max) {
        if (values == null || values.size() < min || values.size() > max) {
            errors.add(field + " must hold " + min + "–" + max + " values");
            return;
        }
        for (String value : values) {
            if (!allowed.contains(value)) {
                errors.add(field + " has unknown value: " + value);
            }
        }
    }

    private void checkScore(List<String> errors, String field, Integer score) {
        if (score == null || score < 0 || score > 100) {
            errors.add(field + " must be an integer 0–100");
        }
    }
}
