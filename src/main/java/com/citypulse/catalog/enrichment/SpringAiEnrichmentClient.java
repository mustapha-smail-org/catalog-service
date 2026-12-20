package com.citypulse.catalog.enrichment;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Real enrichment client: sends the frozen system prompt plus the batch user
 * message to the configured chat model (Spring AI OpenAI starter, pointed at
 * any OpenAI-compatible endpoint) and returns the raw reply for validation.
 *
 * <p>Wires only when {@code app.enrichment.enabled=true}; a deploy that turns
 * enrichment on must also set {@code spring.ai.model.chat=openai} and
 * {@code GEMINI_API_KEY} so the {@link ChatClient.Builder} is present.
 */
@Component
@ConditionalOnProperty(name = "app.enrichment.enabled", havingValue = "true")
public class SpringAiEnrichmentClient implements EnrichmentClient {

    private final ChatClient chatClient;
    private final EnrichmentPromptFactory prompts;

    public SpringAiEnrichmentClient(ChatClient.Builder chatClientBuilder,
                                    EnrichmentPromptFactory prompts) {
        this.chatClient = chatClientBuilder.build();
        this.prompts = prompts;
    }

    @Override
    public String enrichBatch(List<EnrichmentInput> inputs) {
        return chatClient.prompt()
                .system(prompts.systemPrompt())
                .user(prompts.userMessage(inputs))
                .call()
                .content();
    }
}
