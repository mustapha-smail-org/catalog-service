-- Back-office contract: paname_admin reads admin_api views and writes only through
-- the audited SECURITY DEFINER functions below. IF NOT EXISTS / DROP IF EXISTS
-- tolerate leftovers of the August manual contract on prod.
CREATE SCHEMA IF NOT EXISTS admin_api;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'paname_admin') THEN
        CREATE ROLE paname_admin NOLOGIN;
    END IF;
END
$$;

CREATE TABLE IF NOT EXISTS public.event_overrides
(
    event_id     VARCHAR(150) PRIMARY KEY REFERENCES events (id) ON DELETE CASCADE,
    hidden       BOOLEAN     NOT NULL DEFAULT false,
    pinned_until TIMESTAMPTZ,
    note         TEXT,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS admin_api.audit_log
(
    id      BIGSERIAL PRIMARY KEY,
    at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    actor   TEXT        NOT NULL,
    action  TEXT        NOT NULL,
    target  TEXT,
    details JSONB       NOT NULL DEFAULT '{}'
);

CREATE INDEX IF NOT EXISTS idx_audit_log_at ON admin_api.audit_log (at DESC);

CREATE TABLE IF NOT EXISTS admin_api.runtime_config
(
    key         TEXT PRIMARY KEY,
    value       TEXT        NOT NULL,
    type        TEXT        NOT NULL CHECK (type IN ('DURATION', 'INT', 'BOOL', 'STRING')),
    description TEXT,
    updated_by  TEXT,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS admin_api.alert_state
(
    check_key        TEXT PRIMARY KEY,
    status           TEXT        NOT NULL CHECK (status IN ('green', 'red', 'unknown')),
    since            TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_notified_at TIMESTAMPTZ,
    muted_until      TIMESTAMPTZ
);

-- Views: public timestamps are UTC wall clock, exposed as timestamptz.
DROP VIEW IF EXISTS admin_api.catalog_health_v, admin_api.events_v, admin_api.feedback_v, admin_api.reports_v,
    admin_api.job_runs_v, admin_api.alert_state_v, admin_api.audit_log_v, admin_api.runtime_config_v;

CREATE VIEW admin_api.feedback_v AS
SELECT id, type, status, message, email, internal_note,
       processed_at AT TIME ZONE 'UTC' AS processed_at,
       created_at AT TIME ZONE 'UTC'   AS created_at
FROM public.feedback_submissions;

CREATE VIEW admin_api.reports_v AS
SELECT id, type, status, event_id, event_slug, event_title, message, email, internal_note,
       processed_at AT TIME ZONE 'UTC' AS processed_at,
       created_at AT TIME ZONE 'UTC'   AS created_at
FROM public.event_reports;

CREATE VIEW admin_api.job_runs_v AS
SELECT id, job, started_at, finished_at, status, counts, error
FROM ops.job_runs;

-- "live" mirrors EventRepository.findIdsNeedingEnrichment. STALE only sees source changes;
-- a prompt-version bump lives in Java config, not here.
CREATE VIEW admin_api.events_v AS
SELECT e.id,
       e.slug,
       e.title,
       e.start_date AT TIME ZONE 'UTC'                                      AS start_date,
       e.end_date AT TIME ZONE 'UTC'                                        AS end_date,
       e.venue_name,
       e.zipcode,
       CASE
           WHEN e.zipcode = '75116' THEN 16
           WHEN e.zipcode ~ '^750(0[1-9]|1[0-9]|20)$' THEN substring(e.zipcode FROM 4 FOR 2)::int
           END                                                              AS arrondissement,
       e.url                                                                AS source_url,
       e.source_updated_at AT TIME ZONE 'UTC'                               AS source_updated_at,
       COALESCE(e.end_date, e.start_date) >= (now() AT TIME ZONE 'UTC')     AS live,
       (e.latitude IS NOT NULL AND e.longitude IS NOT NULL)                 AS has_coords,
       COALESCE(e.image_url, '') <> ''                                      AS has_image,
       COALESCE(e.end_date < e.start_date, false) OR EXISTS (SELECT 1
                                                             FROM public.event_occurrences o
                                                             WHERE o.event_id = e.id
                                                               AND o.end_date < o.start_date) AS inverted_times,
       CASE
           WHEN en.event_id IS NULL THEN 'MISSING'
           WHEN en.enrichment_version = 0
               OR en.enrichment_source_version IS DISTINCT FROM e.source_updated_at THEN 'STALE'
           ELSE 'ENRICHED'
           END                                                              AS enrichment_status,
       en.enrichment_model,
       en.enriched_at AT TIME ZONE 'UTC'                                    AS enriched_at,
       a.last_attempt_at,
       COALESCE(a.failures, 0)                                              AS enrichment_failures,
       COALESCE(ov.hidden, false)                                           AS hidden,
       ov.pinned_until,
       ov.note                                                              AS override_note,
       en.norm_categories, en.mood_affinities, en.social_contexts, en.semantic_tags, en.energy_level,
       en.environment_fallback, en.uniqueness_score, en.quality_score, en.rank_score, en.enrichment_version
FROM public.events e
         LEFT JOIN public.event_enrichment en ON en.event_id = e.id
         LEFT JOIN ops.event_enrichment_attempts a ON a.event_id = e.id
         LEFT JOIN public.event_overrides ov ON ov.event_id = e.id;

CREATE VIEW admin_api.catalog_health_v AS
SELECT count(*) FILTER (WHERE live)                                      AS live_events,
       count(*) FILTER (WHERE NOT live)                                  AS ended_events,
       count(*) FILTER (WHERE live AND enrichment_status <> 'ENRICHED') AS unenriched_live,
       count(*) FILTER (WHERE live AND NOT has_coords)                   AS live_no_coords,
       count(*) FILTER (WHERE live AND NOT has_image)                    AS live_no_image,
       count(*) FILTER (WHERE live AND inverted_times)                   AS inverted_display_times,
       max(source_updated_at)                                            AS newest_source_update
FROM admin_api.events_v;

CREATE VIEW admin_api.alert_state_v AS
SELECT check_key, status, since, last_notified_at, muted_until
FROM admin_api.alert_state;

CREATE VIEW admin_api.audit_log_v AS
SELECT id, at, actor, action, target, details
FROM admin_api.audit_log;

CREATE VIEW admin_api.runtime_config_v AS
SELECT key, value, type, description, updated_by, updated_at
FROM admin_api.runtime_config;

-- August signatures without p_note would make 3-argument calls ambiguous.
DROP FUNCTION IF EXISTS admin_api.set_feedback_status(BIGINT, TEXT, TEXT);
DROP FUNCTION IF EXISTS admin_api.set_report_status(BIGINT, TEXT, TEXT);

CREATE OR REPLACE FUNCTION admin_api.write_audit(p_actor TEXT, p_action TEXT, p_target TEXT, p_details JSONB)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF p_actor IS NULL OR btrim(p_actor) = '' THEN
        RAISE EXCEPTION 'actor is required' USING ERRCODE = '22023';
    END IF;
    INSERT INTO admin_api.audit_log (actor, action, target, details)
    VALUES (p_actor, p_action, p_target, COALESCE(p_details, '{}'));
END
$$;

CREATE OR REPLACE FUNCTION admin_api.set_feedback_status(p_id BIGINT, p_status TEXT, p_actor TEXT,
                                                         p_note TEXT DEFAULT NULL)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF p_status IS NULL OR p_status NOT IN ('OPEN', 'IN_REVIEW', 'RESOLVED', 'DISMISSED') THEN
        RAISE EXCEPTION 'invalid status: %', p_status USING ERRCODE = '22023';
    END IF;
    UPDATE public.feedback_submissions
    SET status        = p_status,
        processed_at  = CASE WHEN p_status = 'OPEN' THEN NULL ELSE now() AT TIME ZONE 'UTC' END,
        internal_note = COALESCE(p_note, internal_note)
    WHERE id = p_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'feedback % not found', p_id USING ERRCODE = 'P0002';
    END IF;
    PERFORM admin_api.write_audit(p_actor, 'set_feedback_status', p_id::text,
                                  jsonb_build_object('status', p_status, 'note', p_note));
END
$$;

CREATE OR REPLACE FUNCTION admin_api.set_report_status(p_id BIGINT, p_status TEXT, p_actor TEXT,
                                                       p_note TEXT DEFAULT NULL)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF p_status IS NULL OR p_status NOT IN ('OPEN', 'IN_REVIEW', 'RESOLVED', 'DISMISSED') THEN
        RAISE EXCEPTION 'invalid status: %', p_status USING ERRCODE = '22023';
    END IF;
    UPDATE public.event_reports
    SET status        = p_status,
        processed_at  = CASE WHEN p_status = 'OPEN' THEN NULL ELSE now() AT TIME ZONE 'UTC' END,
        internal_note = COALESCE(p_note, internal_note)
    WHERE id = p_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'report % not found', p_id USING ERRCODE = 'P0002';
    END IF;
    PERFORM admin_api.write_audit(p_actor, 'set_report_status', p_id::text,
                                  jsonb_build_object('status', p_status, 'note', p_note));
END
$$;

CREATE OR REPLACE FUNCTION admin_api.set_event_hidden(p_event_id TEXT, p_hidden BOOLEAN, p_actor TEXT, p_note TEXT)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF p_hidden IS NULL THEN
        RAISE EXCEPTION 'hidden is required' USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.events WHERE id = p_event_id) THEN
        RAISE EXCEPTION 'event % not found', p_event_id USING ERRCODE = 'P0002';
    END IF;
    INSERT INTO public.event_overrides (event_id, hidden, note, updated_at)
    VALUES (p_event_id, p_hidden, p_note, now())
    ON CONFLICT (event_id) DO UPDATE SET hidden = excluded.hidden, note = excluded.note, updated_at = now();
    PERFORM admin_api.write_audit(p_actor, 'set_event_hidden', p_event_id,
                                  jsonb_build_object('hidden', p_hidden, 'note', p_note));
END
$$;

-- p_until NULL unpins.
CREATE OR REPLACE FUNCTION admin_api.set_event_pin(p_event_id TEXT, p_until TIMESTAMPTZ, p_actor TEXT)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF p_until IS NOT NULL AND p_until <= now() THEN
        RAISE EXCEPTION 'pin end must be in the future' USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.events WHERE id = p_event_id) THEN
        RAISE EXCEPTION 'event % not found', p_event_id USING ERRCODE = 'P0002';
    END IF;
    INSERT INTO public.event_overrides (event_id, pinned_until, updated_at)
    VALUES (p_event_id, p_until, now())
    ON CONFLICT (event_id) DO UPDATE SET pinned_until = excluded.pinned_until, updated_at = now();
    PERFORM admin_api.write_audit(p_actor, 'set_event_pin', p_event_id, jsonb_build_object('until', p_until));
END
$$;

CREATE OR REPLACE FUNCTION admin_api.request_reenrich(p_event_id TEXT, p_actor TEXT)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM public.events WHERE id = p_event_id) THEN
        RAISE EXCEPTION 'event % not found', p_event_id USING ERRCODE = 'P0002';
    END IF;
    DELETE FROM ops.event_enrichment_attempts WHERE event_id = p_event_id;
    -- version 0 also makes events without source_updated_at stale (NULL IS DISTINCT FROM NULL is false).
    UPDATE public.event_enrichment SET enrichment_source_version = NULL, enrichment_version = 0
    WHERE event_id = p_event_id;
    PERFORM admin_api.write_audit(p_actor, 'request_reenrich', p_event_id, '{}');
END
$$;

-- The DURATION regex alone accepts P, PT and a dangling T, which Java Duration.parse rejects.
CREATE OR REPLACE FUNCTION admin_api.set_runtime_config(p_key TEXT, p_value TEXT, p_actor TEXT)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
DECLARE
    v_type TEXT;
    v_old  TEXT;
    v_ok   BOOLEAN;
BEGIN
    SELECT type, value INTO v_type, v_old FROM admin_api.runtime_config WHERE key = p_key FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'unknown config key: %', p_key USING ERRCODE = 'P0002';
    END IF;
    v_ok := CASE v_type
        WHEN 'DURATION' THEN p_value ~ '^P(\d+D)?(T(\d+H)?(\d+M)?(\d+(\.\d{1,9})?S)?)?$'
                             AND p_value !~ '^PT?$' AND p_value !~ 'T$'
        WHEN 'INT' THEN CASE WHEN p_value ~ '^\d{1,10}$' THEN p_value::bigint <= 2147483647 ELSE false END
        WHEN 'BOOL' THEN p_value IN ('true', 'false')
        ELSE true
        END;
    IF p_value IS NULL OR NOT v_ok THEN
        RAISE EXCEPTION 'invalid % value for %: %', v_type, p_key, p_value USING ERRCODE = '22023';
    END IF;
    UPDATE admin_api.runtime_config SET value = p_value, updated_by = p_actor, updated_at = now() WHERE key = p_key;
    PERFORM admin_api.write_audit(p_actor, 'set_runtime_config', p_key,
                                  jsonb_build_object('from', v_old, 'to', p_value));
END
$$;

-- Audits status changes only: the checker calls this every 15 min per check.
-- p_notified records that an alert message was just sent.
CREATE OR REPLACE FUNCTION admin_api.set_alert_state(p_key TEXT, p_status TEXT, p_actor TEXT,
                                                     p_notified BOOLEAN DEFAULT false)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
DECLARE
    v_old TEXT;
BEGIN
    IF p_key IS NULL OR btrim(p_key) = '' THEN
        RAISE EXCEPTION 'check key is required' USING ERRCODE = '22023';
    END IF;
    IF p_status IS NULL OR p_status NOT IN ('green', 'red', 'unknown') THEN
        RAISE EXCEPTION 'invalid alert status: %', p_status USING ERRCODE = '22023';
    END IF;
    SELECT status INTO v_old FROM admin_api.alert_state WHERE check_key = p_key FOR UPDATE;
    INSERT INTO admin_api.alert_state AS s (check_key, status, since, last_notified_at)
    VALUES (p_key, p_status, now(), CASE WHEN p_notified THEN now() END)
    ON CONFLICT (check_key) DO UPDATE
        SET status           = excluded.status,
            since            = CASE WHEN s.status = excluded.status THEN s.since ELSE now() END,
            last_notified_at = CASE WHEN p_notified THEN now() ELSE s.last_notified_at END;
    IF v_old IS DISTINCT FROM p_status THEN
        PERFORM admin_api.write_audit(p_actor, 'set_alert_state', p_key,
                                      jsonb_build_object('from', v_old, 'to', p_status));
    END IF;
END
$$;

-- p_until NULL unmutes.
CREATE OR REPLACE FUNCTION admin_api.mute_alert(p_key TEXT, p_until TIMESTAMPTZ, p_actor TEXT)
    RETURNS VOID
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public, admin_api, ops, pg_temp
AS
$$
BEGIN
    IF p_key IS NULL OR btrim(p_key) = '' THEN
        RAISE EXCEPTION 'check key is required' USING ERRCODE = '22023';
    END IF;
    INSERT INTO admin_api.alert_state AS s (check_key, status, muted_until)
    VALUES (p_key, 'unknown', p_until)
    ON CONFLICT (check_key) DO UPDATE SET muted_until = excluded.muted_until;
    PERFORM admin_api.write_audit(p_actor, 'mute_alert', p_key, jsonb_build_object('until', p_until));
END
$$;

-- Grants: re-stated in full so August leftovers (e.g. writes on runtime_config) are removed.
REVOKE ALL ON SCHEMA admin_api FROM PUBLIC;
REVOKE ALL ON SCHEMA ops FROM paname_admin;
REVOKE ALL ON ALL TABLES IN SCHEMA admin_api, public, ops FROM paname_admin;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA admin_api, public, ops FROM paname_admin;
REVOKE CREATE ON SCHEMA public FROM paname_admin;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA admin_api FROM PUBLIC, paname_admin;
-- Global form: IN SCHEMA can only add to the global default, not revoke PUBLIC's EXECUTE.
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

GRANT USAGE ON SCHEMA admin_api TO paname_admin;
GRANT SELECT ON admin_api.feedback_v, admin_api.reports_v, admin_api.job_runs_v, admin_api.catalog_health_v,
    admin_api.events_v, admin_api.alert_state_v, admin_api.audit_log_v, admin_api.runtime_config_v
    TO paname_admin;
GRANT EXECUTE ON FUNCTION
    admin_api.set_feedback_status(BIGINT, TEXT, TEXT, TEXT),
    admin_api.set_report_status(BIGINT, TEXT, TEXT, TEXT),
    admin_api.set_event_hidden(TEXT, BOOLEAN, TEXT, TEXT),
    admin_api.set_event_pin(TEXT, TIMESTAMPTZ, TEXT),
    admin_api.request_reenrich(TEXT, TEXT),
    admin_api.set_runtime_config(TEXT, TEXT, TEXT),
    admin_api.set_alert_state(TEXT, TEXT, TEXT, BOOLEAN),
    admin_api.mute_alert(TEXT, TIMESTAMPTZ, TEXT)
    TO paname_admin;
