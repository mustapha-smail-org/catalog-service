package com.citypulse.catalog.ops;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "app.enrichment.enabled=false")
@Testcontainers(disabledWithoutDocker = true)
class JobRunRecorderTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("citypulse_catalog")
            .withUsername("citypulse")
            .withPassword("citypulse");

    @DynamicPropertySource
    static void configureDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JobRunRecorder recorder;
    @Autowired JobRunRepository repository;
    @Autowired ApplicationContext context;

    @BeforeEach
    void clean() {
        repository.deleteAll();
    }

    @Test
    void recordsRunWithCounts() {
        Instant start = Instant.now().minusSeconds(5);
        recorder.record("ENRICHMENT", start, Instant.now(), "PARTIAL", Map.of("enriched", 3, "failed", 1), null);

        JobRun run = repository.findAll().get(0);
        assertThat(run.getJob()).isEqualTo("ENRICHMENT");
        assertThat(run.getStatus()).isEqualTo("PARTIAL");
        assertThat(run.getCounts()).containsEntry("enriched", 3).containsEntry("failed", 1);
        assertThat(run.getError()).isNull();
    }

    @Test
    void truncatesLongError() {
        recorder.record("INGESTION", Instant.now(), Instant.now(), "FAILED", Map.of(), "x".repeat(5000));

        assertThat(repository.findAll().get(0).getError()).hasSize(2000);
    }

    @Test
    void purgesOlderThan90Days() {
        Instant now = Instant.now();
        recorder.record("INGESTION", now.minus(Duration.ofDays(100)), now, "SUCCESS", Map.of(), null);
        recorder.record("INGESTION", now.minus(Duration.ofDays(10)), now, "SUCCESS", Map.of(), null);

        int deleted = recorder.purgeOlderThan(Duration.ofDays(90));

        assertThat(deleted).isEqualTo(1);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void sumsEnrichmentCallsSince() {
        Instant now = Instant.now();
        recorder.record("ENRICHMENT", now.minusSeconds(7200), now, "SUCCESS", Map.of("llm_calls", 40), null);
        recorder.record("ENRICHMENT", now.minusSeconds(60), now, "PARTIAL", Map.of("llm_calls", 2), null);
        recorder.record("ENRICHMENT", now.minusSeconds(30), now, "SUCCESS", Map.of(), null);
        recorder.record("INGESTION", now.minusSeconds(60), now, "SUCCESS", Map.of("llm_calls", 99), null);

        assertThat(repository.enrichmentCallsSince(now.minusSeconds(3600))).isEqualTo(2L);
        assertThat(repository.enrichmentCallsSince(now.plusSeconds(1))).isZero();
    }

    @Test
    void purgeIsScheduledWithEnrichmentDisabled() {
        assertThat(context.getBeanProvider(ScheduledTaskHolder.class).stream()
                .flatMap(holder -> holder.getScheduledTasks().stream())
                .map(task -> task.getTask().toString()))
                .anyMatch(task -> task.endsWith("JobRunRecorder.purgeMonthly"));
    }
}
