package main

// Earlier imports grouped SQLite rows by user, with the empty show ID holding
// account defaults. Convert that same staging shape for new and prior imports.
const normalizeImportedPodcasts = `
WITH legacy AS (
    SELECT user_id, jsonb_object_agg(key,
        (value - 'episode_order') || jsonb_build_object(
            'order', CASE value->>'episode_order'
                WHEN 'newest' THEN 'desc' WHEN 'oldest' THEN 'asc' ELSE value->>'episode_order' END,
            'action', CASE value->>'action' WHEN 'inbox' THEN 'queue_last' ELSE value->>'action' END
        )) AS rules
    FROM podcast_queue_prefs, jsonb_each(preferences)
    WHERE NOT (preferences ?| ARRAY['default_action','shows'])
    GROUP BY user_id HAVING bool_and(value ? 'episode_order')
)
UPDATE podcast_queue_prefs AS p SET preferences=jsonb_build_object(
    'default_action',coalesce(rules->''->>'action','queue_last'),
    'auto_limit',coalesce(rules->''->'auto_limit','3'),
    'auto_continue',coalesce(rules->''->'auto_continue','true'),
    'shows',rules-'')
FROM legacy WHERE legacy.user_id=p.user_id;

-- Older lists can contain bare IDs. Preserve existing objects and list order.
UPDATE podcast_queues AS q SET items=(
    SELECT jsonb_agg(CASE WHEN jsonb_typeof(item)='string' THEN
        jsonb_build_object('episode_id',item,'origin','manual','added_at',q.updated_at)
        ELSE item END ORDER BY ord)
    FROM jsonb_array_elements(q.items) WITH ORDINALITY AS entries(item,ord)
) WHERE jsonb_typeof(items)='array' AND items @? '$[*] ? (@.type() == "string")';

UPDATE podcast_shows SET refresh_at=CASE
    WHEN pg_input_is_valid(metadata->>'last_updated_at','timestamptz')
    THEN (metadata->>'last_updated_at')::timestamptz
        + make_interval(mins=>coalesce(nullif((metadata->>'update_interval_minutes')::int,0),60))
    ELSE now() END
WHERE refresh_at IS NULL AND feed_url<>'' AND metadata @> '{"auto_update":true}';
`

// Before the follow fix Go ignored serial episodes at delivery time. Preserve
// that behavior once for existing followers without replacing a saved rule.
const backfillSerialPreferences = `
INSERT INTO podcast_queue_prefs AS p(user_id,preferences)
SELECT f.user_id, jsonb_build_object(
    'default_action','queue_last','auto_limit',3,'auto_continue',true,
    'shows',jsonb_object_agg(f.show_id,
        '{"action":"ignore","auto_limit":3,"order":"asc","skip_completed":true,"auto_continue":true}'::jsonb))
FROM podcast_follows f JOIN podcast_shows s ON s.id=f.show_id
WHERE s.metadata @> '{"serial":true}'
GROUP BY f.user_id
ON CONFLICT(user_id) DO UPDATE SET preferences=jsonb_set(
    p.preferences,'{shows}',(excluded.preferences->'shows') || (p.preferences->'shows'));
`
