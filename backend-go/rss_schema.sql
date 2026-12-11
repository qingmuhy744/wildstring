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
INSERT INTO podcast_catalog_settings VALUES(true,true,1) ON CONFLICT DO NOTHING;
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
