package com.citypulse.catalog.enrichment;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "app.enrichment.enabled=true",
        "app.enrichment.initial-delay-ms=3600000",
        "spring.ai.model.chat=openai",
        "spring.ai.openai.api-key=fake-key"
})
@Testcontainers(disabledWithoutDocker = true)
class EnrichmentConfigTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("citypulse_catalog")
            .withUsername("citypulse")
            .withPassword("citypulse");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private EnrichmentScheduler scheduler;
    @Autowired
    private GeminiBudget budget;
    @Value("${spring.ai.openai.base-url}")
    private String baseUrl;

    private static final String GEMINI = "https://generativelanguage.googleapis.com/v1beta/openai";

    @Test
    void usesGeminiBaseUrl() throws Exception {
        // openai-java appends /chat/completions itself
        assertThat(baseUrl).isEqualTo(GEMINI);
        // test application.yaml shadows the main one on the classpath, so read main directly
        String main = Files.readString(Path.of("src/main/resources/application.yaml"));
        assertThat(main).contains("base-url: " + GEMINI);
    }

    @Test
    void enrichmentBeansWire() {
        assertThat(scheduler).isNotNull();
        assertThat(budget).isNotNull();
    }
}
