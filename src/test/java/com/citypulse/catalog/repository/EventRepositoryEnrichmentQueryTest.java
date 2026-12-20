package com.citypulse.catalog.repository;

import com.citypulse.catalog.entity.EventEntity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.flyway.enabled=true"})
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class EventRepositoryEnrichmentQueryTest {

    private static final Instant NOW = Instant.parse("2026-08-10T12:00:00Z");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("citypulse_catalog")
            .withUsername("citypulse")
            .withPassword("citypulse");

    @Autowired
    private EventRepository repository;
    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void configureDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private void event(String id, Instant start, Instant end) {
        EventEntity e = new EventEntity(id, id, start);
        e.setEndDate(end);
        repository.saveAndFlush(e);
    }

    private void attempt(String id, Instant at) {
        jdbc.update("INSERT INTO ops.event_enrichment_attempts (event_id, last_attempt_at, failures) VALUES (?, ?, 1)",
                id, Timestamp.from(at));
    }

    private List<String> pick() {
        return repository.findIdsNeedingEnrichment(1, NOW, NOW.minus(Duration.ofHours(24)), 50);
    }

    @Test
    void excludesEnded() {
        event("ended", NOW.minus(Duration.ofDays(3)), NOW.minus(Duration.ofHours(1)));
        event("ended-no-end", NOW.minus(Duration.ofDays(3)), null);
        event("live", NOW.minus(Duration.ofHours(2)), NOW.plus(Duration.ofHours(2)));
        event("upcoming-no-end", NOW.plus(Duration.ofDays(1)), null);

        assertThat(pick()).containsExactlyInAnyOrder("live", "upcoming-no-end");
    }

    @Test
    void skipsAttemptedWithin24h() {
        event("recent", NOW.plus(Duration.ofDays(1)), null);
        attempt("recent", NOW.minus(Duration.ofHours(23)));

        assertThat(pick()).isEmpty();
    }

    @Test
    void picksAttempted25hAgo() {
        event("old-attempt", NOW.plus(Duration.ofDays(1)), null);
        attempt("old-attempt", NOW.minus(Duration.ofHours(25)));

        assertThat(pick()).containsExactly("old-attempt");
    }

    @Test
    void ordersSoonestFirst() {
        event("later", NOW.plus(Duration.ofDays(5)), null);
        event("soon", NOW.plus(Duration.ofDays(1)), null);
        event("middle", NOW.plus(Duration.ofDays(3)), null);

        assertThat(pick()).containsExactly("soon", "middle", "later");
    }
}
