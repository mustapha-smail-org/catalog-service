package com.citypulse.catalog.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

/** Admin hide/pin flags. Written only by the back office through its SQL functions. */
@Getter
@Entity
@Immutable
@Table(name = "event_overrides")
public class EventOverrideEntity {

    @Id
    @Column(name = "event_id")
    private String eventId;

    private boolean hidden;

    @Column(name = "pinned_until")
    private Instant pinnedUntil;

    @Column(name = "updated_at")
    private Instant updatedAt;
}
