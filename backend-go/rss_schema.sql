ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS feed_url text NOT NULL DEFAULT '';
ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS refresh_at timestamptz;
CREATE UNIQUE INDEX IF NOT EXISTS podcast_show_feeds ON podcast_shows (feed_url) WHERE feed_url <> '';
CREATE INDEX IF NOT EXISTS podcast_refresh_due ON podcast_shows (refresh_at) WHERE refresh_at IS NOT NULL;
ALTER TABLE podcast_episodes ADD COLUMN IF NOT EXISTS upstream_audio text NOT NULL DEFAULT '';
ALTER TABLE podcast_queues ADD COLUMN IF NOT EXISTS notice text NOT NULL DEFAULT '';
CREATE TABLE IF NOT EXISTS podcast_catalog_access (
    user_id text REFERENCES users ON DELETE CASCADE,
    show_id text REFERENCES podcast_shows ON DELETE CASCADE,
    PRIMARY KEY (user_id, show_id)
);
INSERT INTO podcast_catalog_access SELECT user_id,show_id FROM podcast_follows ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS podcast_catalog_settings (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    allow_user_subscriptions boolean NOT NULL DEFAULT true,
    version integer NOT NULL DEFAULT 1
);
ALTER TABLE podcast_catalog_settings ADD COLUMN IF NOT EXISTS blocked_user_ids text[] NOT NULL DEFAULT '{}';
INSERT INTO podcast_catalog_settings(singleton) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS podcast_saved_episodes (
    user_id text REFERENCES users ON DELETE CASCADE,
    episode_id text REFERENCES podcast_episodes ON DELETE CASCADE,
    PRIMARY KEY (user_id, episode_id)
);
CREATE TABLE IF NOT EXISTS podcast_download_jobs (
    episode_id text PRIMARY KEY REFERENCES podcast_episodes ON DELETE CASCADE,
    status text NOT NULL CHECK (status IN ('queued','downloading','failed')),
    queued_at timestamptz NOT NULL DEFAULT now(),
    error text
);
CREATE TABLE IF NOT EXISTS podcast_download_preferences (
    user_id text REFERENCES users ON DELETE CASCADE,
    show_id text REFERENCES podcast_shows ON DELETE CASCADE,
    version integer NOT NULL,
    download_policy text NOT NULL, retention_policy text NOT NULL,
    PRIMARY KEY(user_id,show_id)
);
CREATE TABLE IF NOT EXISTS podcast_automatic_saves (
    user_id text REFERENCES users ON DELETE CASCADE,
    episode_id text REFERENCES podcast_episodes ON DELETE CASCADE,
    PRIMARY KEY(user_id,episode_id)
);
CREATE TABLE IF NOT EXISTS podcast_playback_settings (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
    auto_cache_current boolean NOT NULL DEFAULT true, prefetch_next boolean NOT NULL DEFAULT false,
    network_policy text NOT NULL DEFAULT 'wifi' CHECK(network_policy IN ('off','wifi','any')),
    version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS podcast_playback_cache (
    user_id text REFERENCES users ON DELETE CASCADE,
    episode_id text REFERENCES podcast_episodes ON DELETE CASCADE,
    PRIMARY KEY(user_id,episode_id)
);
CREATE TABLE IF NOT EXISTS podcast_resource_settings (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    enabled boolean NOT NULL DEFAULT false,
    retention_days integer NOT NULL DEFAULT 7,
    version integer NOT NULL DEFAULT 1
);
INSERT INTO podcast_resource_settings(singleton) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS podcast_resource_state (
    episode_id text PRIMARY KEY REFERENCES podcast_episodes ON DELETE CASCADE,
    protected boolean NOT NULL DEFAULT false,
    zero_since timestamptz,
    version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS podcast_resource_leases (
    id text PRIMARY KEY,
    episode_id text NOT NULL REFERENCES podcast_episodes ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS podcast_leases_episode ON podcast_resource_leases(episode_id);
CREATE TABLE IF NOT EXISTS podcast_search_settings (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    regions text[], filter_explicit boolean NOT NULL DEFAULT false,
    version integer NOT NULL DEFAULT 1
);
INSERT INTO podcast_search_settings(singleton) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS podcast_directory_usage (
    bucket text NOT NULL, requested_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS podcast_directory_usage_window ON podcast_directory_usage(bucket,requested_at);
CREATE TABLE IF NOT EXISTS podcast_directory_cache (
    key text PRIMARY KEY, payload jsonb NOT NULL, expires_at timestamptz NOT NULL
);
CREATE TABLE IF NOT EXISTS podcast_artwork_sources (
    key text PRIMARY KEY, url text NOT NULL, image bytea, expires_at timestamptz NOT NULL
);
CREATE TABLE IF NOT EXISTS podcast_show_artwork (
    show_id text PRIMARY KEY REFERENCES podcast_shows ON DELETE CASCADE,
    source_url text NOT NULL, image bytea NOT NULL, fetched_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO podcast_show_artwork(show_id,source_url,image)
    SELECT s.id,a.url,a.image FROM podcast_shows s
    JOIN podcast_artwork_sources a ON a.url=s.metadata->>'upstream_cover'
    WHERE a.image IS NOT NULL ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS podcast_feed_keys (
    key text PRIMARY KEY, show_id text NOT NULL REFERENCES podcast_shows ON DELETE CASCADE
);
ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS itunes_id text;
CREATE TABLE IF NOT EXISTS podcast_publishers (
    id text PRIMARY KEY, name text NOT NULL, normalized text NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS publisher_id text REFERENCES podcast_publishers ON DELETE SET NULL;
ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS publisher_version integer NOT NULL DEFAULT 1;
CREATE INDEX IF NOT EXISTS podcast_publisher_shows ON podcast_shows(publisher_id);
ALTER TABLE podcast_favorites ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now();
CREATE TABLE IF NOT EXISTS podcast_download_history (
    episode_id text PRIMARY KEY REFERENCES podcast_episodes ON DELETE CASCADE,
    completed_at timestamptz NOT NULL DEFAULT now()
);
DROP INDEX IF EXISTS podcast_itunes_identity;
CREATE INDEX IF NOT EXISTS podcast_itunes_lookup ON podcast_shows(itunes_id) WHERE itunes_id IS NOT NULL;
ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS itunes_checked_at timestamptz;
ALTER TABLE podcast_shows ADD COLUMN IF NOT EXISTS itunes_check_status text;
UPDATE podcast_shows SET itunes_check_status='verified' WHERE itunes_id IS NOT NULL AND itunes_check_status IS NULL;
CREATE INDEX IF NOT EXISTS podcast_episode_guid ON podcast_episodes(show_id,(metadata->>'guid'));
CREATE TABLE IF NOT EXISTS podcast_identity_runs (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 running boolean NOT NULL DEFAULT false, pending boolean NOT NULL DEFAULT false,
 retry_unmatched boolean NOT NULL DEFAULT false, maximum integer NOT NULL DEFAULT 100,
 paused_until timestamptz, state jsonb NOT NULL DEFAULT '{}', last_run jsonb
);
INSERT INTO podcast_identity_runs(singleton) VALUES(true) ON CONFLICT DO NOTHING;

-- Directory membership is a live read grant. Following a published show records
-- the listener's own independent grant via addPodcastSubscription.
CREATE OR REPLACE VIEW podcast_visible_access AS
 SELECT user_id,show_id FROM podcast_catalog_access
 UNION SELECT g.user_id,p.show_id FROM podcast_publications p JOIN podcast_directory_members g USING(library_id);

-- Hiding a directory narrows discovery without revoking a subscription,
-- saved episode, queue item, or active playback session.
CREATE OR REPLACE VIEW podcast_displayed_access AS
 SELECT user_id,show_id FROM podcast_catalog_access
 UNION SELECT g.user_id,p.show_id FROM podcast_publications p JOIN podcast_directory_members g USING(library_id) WHERE g.displayed;

CREATE OR REPLACE VIEW podcast_edit_access AS
 SELECT g.user_id,p.show_id,g.role FROM podcast_publications p JOIN podcast_directory_members g USING(library_id)
 WHERE g.role IN ('editor','manager');
