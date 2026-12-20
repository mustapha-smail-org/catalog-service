package com.citypulse.catalog.enrichment;

import com.citypulse.catalog.config.RuntimeConfigService;
import com.citypulse.catalog.ops.JobRunRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

/**
 * Enables scheduling only when the enrichment worker is turned on, so nothing
 * fires by default.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.enrichment.enabled", havingValue = "true")
public class EnrichmentConfig {

    @Bean
    GeminiBudget geminiBudget(Clock clock, JobRunRepository runs, EnrichmentProperties properties,
                              RuntimeConfigService config) {
        return new GeminiBudget(clock, runs,
                () -> config.getInt("enrichment.daily-budget", properties.dailyCallBudget()));
    }
}
