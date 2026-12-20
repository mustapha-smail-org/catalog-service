package com.citypulse.catalog.enrichment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Builds the two prompt halves for the enrichment call: the frozen system
 * prompt (loaded once from a classpath resource) and the batch user message:
 * one block per event, keyed by id, empty fields omitted so absence reads as absence. Kept separate from the
 * client so the prompt text is unit-testable without any model wiring.
 */
@Component
public class EnrichmentPromptFactory {

    // Keeps one 10-event batch well under the free-tier TPM.
    static final int MAX_TEXT = 2000;

    private final String systemPrompt;

    public EnrichmentPromptFactory(
            @Value("classpath:enrichment/system-prompt.txt") Resource resource) {
        try {
            this.systemPrompt = resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "Unable to load enrichment system prompt", exception);
        }
    }

    public String systemPrompt() {
        return systemPrompt;
    }

    public String userMessage(List<EnrichmentInput> inputs) {
        StringBuilder builder = new StringBuilder("Événements à enrichir :\n");
        for (EnrichmentInput input : inputs) {
            builder.append('\n');
            append(builder, input);
        }
        return builder.toString();
    }

    private void append(StringBuilder builder, EnrichmentInput input) {
        append(builder, "id", input.id());
        append(builder, "Titre", input.title());
        append(builder, "Accroche", cap(input.leadText()));
        append(builder, "Description", cap(input.description()));
        if (input.rawCategories() != null && !input.rawCategories().isEmpty()) {
            append(builder, "Tags source", String.join(";", input.rawCategories()));
        }
        append(builder, "Lieu", input.venue());
        if (input.arrondissement() != null) {
            append(builder, "Arrondissement", input.arrondissement().toString());
        }
        append(builder, "Tarif", input.priceType());
        append(builder, "environment", input.environment());
    }

    private static String cap(String text) {
        return text != null && text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
    }

    private void append(StringBuilder builder, String label, String value) {
        if (value != null && !value.isBlank()) {
            builder.append(label).append(" : ").append(value.strip()).append('\n');
        }
    }
}
