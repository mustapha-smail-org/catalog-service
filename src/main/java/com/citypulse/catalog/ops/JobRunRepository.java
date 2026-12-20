package com.citypulse.catalog.ops;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;

public interface JobRunRepository extends JpaRepository<JobRun, Long> {

    @Modifying
    @Query("delete from JobRun r where r.startedAt < :cutoff")
    int deleteByStartedAtBefore(Instant cutoff);
}
