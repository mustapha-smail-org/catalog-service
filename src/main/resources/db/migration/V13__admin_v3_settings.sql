-- JSON documents owned by admin-frontend; '{}' means "use the app defaults".
INSERT INTO admin_api.runtime_config (key, value, type, description)
VALUES ('admin.checks', '{}', 'STRING', 'Seuils des contrôles du back office (JSON)'),
       ('admin.notifications', '{}', 'STRING', 'Alertes Telegram du back office (JSON)'),
       ('admin.sessions-valid-after', '0', 'STRING', 'Sessions ouvertes avant cet instant refusées (ms epoch)')
ON CONFLICT (key) DO NOTHING;

-- Same view as V11 with the photo and its credit appended.
CREATE OR REPLACE VIEW admin_api.events_v AS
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
       en.environment_fallback, en.uniqueness_score, en.quality_score, en.rank_score, en.enrichment_version,
       e.image_url, e.image_credit
FROM public.events e
         LEFT JOIN public.event_enrichment en ON en.event_id = e.id
         LEFT JOIN ops.event_enrichment_attempts a ON a.event_id = e.id
         LEFT JOIN public.event_overrides ov ON ov.event_id = e.id;
