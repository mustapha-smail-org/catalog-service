INSERT INTO admin_api.runtime_config (key, value, type, description)
VALUES ('enrichment.batch-size', '10', 'INT', 'Nombre d''événements envoyés à Gemini par appel'),
       ('enrichment.daily-budget', '400', 'INT', 'Nombre maximal d''appels Gemini par jour (jour du quota, heure du Pacifique)'),
       ('enrichment.interval', 'PT5M', 'DURATION', 'Délai minimal entre deux cycles d''enrichissement'),
       ('enrichment.soft-paused', 'false', 'BOOL', 'Met l''enrichissement en pause sans appel à Gemini')
ON CONFLICT (key) DO NOTHING;
