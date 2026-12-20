package com.citypulse.catalog;

import com.citypulse.catalog.entity.EventEntity;
import com.citypulse.catalog.entity.EventOccurrenceEntity;
import com.citypulse.catalog.repository.EventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class OccurrenceBackfillMigrationTest {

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

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        eventRepository.deleteAll();
    }

    @Test
    void invertedOccurrenceEndRolledToNextDay() {
        save("inverted", "2026-12-22T19:00:00Z", "2026-12-21T23:00:00Z");

        runMigration();

        assertThat(endOf("inverted")).isEqualTo(Instant.parse("2026-12-22T23:00:00Z"));
    }

    @Test
    void validOccurrenceUntouched() {
        save("valid", "2026-12-22T19:00:00Z", "2026-12-22T21:00:00Z");

        runMigration();

        assertThat(endOf("valid")).isEqualTo(Instant.parse("2026-12-22T21:00:00Z"));
    }

    private void save(String id, String start, String end) {
        EventEntity event = new EventEntity(id, id, Instant.parse(start));
        event.addOccurrence(new EventOccurrenceEntity(Instant.parse(start), Instant.parse(end)));
        eventRepository.saveAndFlush(event);
    }

    private Instant endOf(String id) {
        return jdbc.queryForObject(
                "select end_date from event_occurrences where event_id = ?", java.sql.Timestamp.class, id)
                .toLocalDateTime().toInstant(java.time.ZoneOffset.UTC);
    }

    // Flyway ran before the fixtures existed, so re-run the migration file itself.
    private void runMigration() {
        try {
            String sql = new ClassPathResource("db/migration/V8__fix_inverted_occurrences.sql")
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            jdbc.execute(sql);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
