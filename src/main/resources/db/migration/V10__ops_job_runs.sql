CREATE SCHEMA IF NOT EXISTS ops;

CREATE TABLE ops.job_runs
(
    id          BIGSERIAL PRIMARY KEY,
    job         TEXT        NOT NULL CHECK (job IN ('INGESTION', 'ENRICHMENT')),
    started_at  TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    status      TEXT CHECK (status IN ('SUCCESS', 'PARTIAL', 'FAILED')),
    counts      JSONB       NOT NULL DEFAULT '{}',
    error       TEXT
);

CREATE INDEX idx_job_runs_job_started ON ops.job_runs (job, started_at DESC);

-- Failed events have no event_enrichment row, so attempts live apart.
CREATE TABLE ops.event_enrichment_attempts
(
    event_id        VARCHAR(150) PRIMARY KEY REFERENCES events (id) ON DELETE CASCADE,
    last_attempt_at TIMESTAMPTZ NOT NULL,
    failures        INT         NOT NULL DEFAULT 0
);
