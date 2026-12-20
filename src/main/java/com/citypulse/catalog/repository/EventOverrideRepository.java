package com.citypulse.catalog.repository;

import com.citypulse.catalog.entity.EventOverrideEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;

public interface EventOverrideRepository extends JpaRepository<EventOverrideEntity, String> {

    boolean existsByEventIdAndHiddenTrue(String eventId);

    @Query("select max(o.updatedAt) from EventOverrideEntity o")
    Instant latestUpdate();

    @Query("select count(o) from EventOverrideEntity o where o.pinnedUntil > :now")
    long activePins(Instant now);
}
