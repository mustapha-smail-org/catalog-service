package com.citypulse.catalog.service;

import com.citypulse.catalog.entity.EventEntity;
import com.citypulse.catalog.repository.EventOverrideRepository;
import com.citypulse.catalog.specification.EventSpecification;
import lombok.RequiredArgsConstructor;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Admin overrides as the read path sees them. {@link #version()} goes into the response-cache
 * keys, so a hide, pin or pin expiry shows within the version TTL instead of the cache TTL.
 */
@Component
@RequiredArgsConstructor
public class EventOverrides {

    static final Duration VERSION_TTL = Duration.ofSeconds(30);

    private final EventOverrideRepository repository;
    private final Clock clock;

    private volatile Instant loadedAt = Instant.MIN;
    private volatile String version = "";

    public boolean isHidden(String eventId) {
        return repository.existsByEventIdAndHiddenTrue(eventId);
    }

    public Specification<EventEntity> pinnedNow() {
        return EventSpecification.pinned(clock.instant());
    }

    public Specification<EventEntity> notPinnedNow() {
        return Specification.not(pinnedNow());
    }

    public String version() {
        Instant now = clock.instant();
        if (!now.isBefore(loadedAt) && now.isBefore(loadedAt.plus(VERSION_TTL))) {
            return version;
        }
        version = repository.latestUpdate() + "/" + repository.activePins(now);
        loadedAt = now;
        return version;
    }
}
