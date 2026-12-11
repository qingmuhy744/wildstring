ALTER TABLE playlists ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'manual';
ALTER TABLE playlists ADD COLUMN IF NOT EXISTS definition jsonb;
ALTER TABLE user_track_state ADD COLUMN IF NOT EXISTS loved_at timestamptz;
CREATE TABLE IF NOT EXISTS transcoding_settings (
    id integer PRIMARY KEY CHECK (id=1), version integer NOT NULL DEFAULT 1,
    retention_days integer NOT NULL DEFAULT 7, max_size_mb integer NOT NULL DEFAULT 10240,
    max_concurrent integer NOT NULL DEFAULT 2
);
INSERT INTO transcoding_settings(id) VALUES (1) ON CONFLICT DO NOTHING;
