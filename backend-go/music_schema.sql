ALTER TABLE playlists ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'manual';
ALTER TABLE playlists ADD COLUMN IF NOT EXISTS definition jsonb;
ALTER TABLE playlists ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE user_track_state ADD COLUMN IF NOT EXISTS loved_at timestamptz;
CREATE TABLE IF NOT EXISTS transcoding_settings (
    id integer PRIMARY KEY CHECK (id=1), version integer NOT NULL DEFAULT 1,
    retention_days integer NOT NULL DEFAULT 7, max_size_mb integer NOT NULL DEFAULT 10240,
    max_concurrent integer NOT NULL DEFAULT 2
);
INSERT INTO transcoding_settings(id) VALUES (1) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS music_sources (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
 root text NOT NULL, watch_enabled boolean NOT NULL DEFAULT true
);
CREATE UNIQUE INDEX IF NOT EXISTS music_sources_library_root ON music_sources(library_id, root);
CREATE TABLE IF NOT EXISTS music_jobs (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, kind text NOT NULL, full_scan boolean NOT NULL,
 status text NOT NULL DEFAULT 'queued', created_at timestamptz NOT NULL DEFAULT now(),
 started_at timestamptz, finished_at timestamptz, error text, result jsonb
);
CREATE UNIQUE INDEX IF NOT EXISTS music_one_active_job ON music_jobs(library_id) WHERE status IN ('queued','running');
ALTER TABLE music_jobs ADD COLUMN IF NOT EXISTS reorganize jsonb;
ALTER TABLE music_jobs ADD COLUMN IF NOT EXISTS tag_writeback jsonb;
CREATE TABLE IF NOT EXISTS music_mixed_folders (
 library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE, folder text NOT NULL,
 PRIMARY KEY(library_id,folder)
);
CREATE TABLE IF NOT EXISTS music_gain_settings (
 user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE, version integer NOT NULL,
 mode text NOT NULL, preamp_db double precision NOT NULL, prevent_clipping boolean NOT NULL
);
CREATE TABLE IF NOT EXISTS music_gain_adjustments (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, scope text NOT NULL, target_id text NOT NULL,
 version integer NOT NULL, gain_db double precision NOT NULL, PRIMARY KEY(user_id,scope,target_id)
);
CREATE TABLE IF NOT EXISTS music_loudness (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 file_version text NOT NULL, status text NOT NULL, error text, track_gain double precision, track_peak double precision,
 updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS music_album_metadata (
 library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
 album_id text NOT NULL,description text NOT NULL,version integer NOT NULL,
 updated_at timestamptz NOT NULL, PRIMARY KEY(library_id,album_id));
CREATE TABLE IF NOT EXISTS music_metadata (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, version integer NOT NULL DEFAULT 1,
 observed jsonb NOT NULL, overrides jsonb NOT NULL DEFAULT '{}'::jsonb
);
ALTER TABLE music_metadata ADD COLUMN IF NOT EXISTS origins jsonb NOT NULL DEFAULT '{}'::jsonb;
CREATE TABLE IF NOT EXISTS music_lyric_overrides (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, observed jsonb NOT NULL,
 text text NOT NULL, lyrics_version integer NOT NULL DEFAULT 1
);
ALTER TABLE music_lyric_overrides ADD COLUMN IF NOT EXISTS lyrics_version integer NOT NULL DEFAULT 1;
ALTER TABLE music_jobs ADD COLUMN IF NOT EXISTS source_id text NOT NULL DEFAULT '';
ALTER TABLE music_jobs ADD COLUMN IF NOT EXISTS source_path text NOT NULL DEFAULT '.';
ALTER TABLE music_sources ADD COLUMN IF NOT EXISTS watch_initialized boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS music_source_files (
 source_id text NOT NULL REFERENCES music_sources ON DELETE CASCADE, path text NOT NULL,
 size_bytes bigint NOT NULL, mtime_ns bigint NOT NULL, status text NOT NULL,
 PRIMARY KEY(source_id,path)
);
CREATE TABLE IF NOT EXISTS music_recommendation_preferences (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, scope text NOT NULL,
 version integer NOT NULL DEFAULT 1, settings jsonb NOT NULL, PRIMARY KEY(user_id,scope)
);
CREATE TABLE IF NOT EXISTS music_recommendation_feedback (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, event_id uuid NOT NULL,
 scope text NOT NULL, track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE,
 action text NOT NULL, artists jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id,event_id)
);
CREATE TABLE IF NOT EXISTS music_recommendation_daily (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, scope text NOT NULL,
 day date NOT NULL, batch jsonb NOT NULL, updated_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id,scope)
);
CREATE TABLE IF NOT EXISTS music_recommendation_external (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, scope text NOT NULL,
 batch jsonb NOT NULL, updated_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id,scope)
);
CREATE TABLE IF NOT EXISTS music_recommendation_external_feedback (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, scope text NOT NULL,
 external_id text NOT NULL, action text NOT NULL, item jsonb NOT NULL,
 updated_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(user_id,scope,external_id)
);
ALTER TABLE tracks ADD COLUMN IF NOT EXISTS source_sha256 text;
CREATE TABLE IF NOT EXISTS music_cover_overrides (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, original_path text,
 original_source text, original_has_cover boolean NOT NULL DEFAULT false
);
ALTER TABLE tracks ADD COLUMN IF NOT EXISTS trashed boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS music_trash (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
 album_id text NOT NULL, created_by text NOT NULL REFERENCES users ON DELETE CASCADE,
 created_at timestamptz NOT NULL DEFAULT now(), status text NOT NULL DEFAULT 'trashed', entries jsonb NOT NULL
);
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS track_id text;
CREATE TABLE IF NOT EXISTS music_intake_settings (
 library_id text PRIMARY KEY REFERENCES libraries ON DELETE CASCADE, version integer NOT NULL DEFAULT 1,
 enabled boolean NOT NULL DEFAULT false, interval_seconds integer NOT NULL DEFAULT 60, stable_seconds integer NOT NULL DEFAULT 120,
 download_policy jsonb NOT NULL DEFAULT '{"wait_for_album":true,"partial_suffixes":[".part",".partial",".!qb",".aria2",".tmp"]}'::jsonb
);
ALTER TABLE music_sources ADD COLUMN IF NOT EXISTS watch_checked timestamptz;
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS observed_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS version integer NOT NULL DEFAULT 1;
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS error_code text;
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS observation text NOT NULL DEFAULT '';
CREATE TABLE IF NOT EXISTS music_intake_reviews (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
 source_id text NOT NULL REFERENCES music_sources ON DELETE CASCADE, source_path text NOT NULL,
 source_size bigint NOT NULL, source_mtime bigint NOT NULL, source_sha256 text NOT NULL, stage_root text NOT NULL,
 state text NOT NULL DEFAULT 'review', version integer NOT NULL DEFAULT 1, metadata jsonb NOT NULL,
 overrides jsonb NOT NULL DEFAULT '{}'::jsonb, issues jsonb NOT NULL DEFAULT '[]'::jsonb,
 updated_at timestamptz NOT NULL DEFAULT now(), UNIQUE(source_id,source_path)
);
CREATE TABLE IF NOT EXISTS music_portable_hashes (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, size_bytes bigint NOT NULL, mtime_ns bigint NOT NULL, sha256 text NOT NULL
);
CREATE TABLE IF NOT EXISTS music_portable_imports (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, fingerprint text NOT NULL, previous jsonb NOT NULL
);
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS portable_observation text NOT NULL DEFAULT '';
ALTER TABLE music_source_files ADD COLUMN IF NOT EXISTS cue_observation text NOT NULL DEFAULT '';
CREATE TABLE IF NOT EXISTS music_library_storage (
 library_id text PRIMARY KEY REFERENCES libraries ON DELETE CASCADE,
 managed_root text NOT NULL DEFAULT '', mode text NOT NULL DEFAULT 'copy' CHECK(mode IN ('copy','hardlink'))
);
CREATE TABLE IF NOT EXISTS music_migration_jobs (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
 state jsonb NOT NULL, request jsonb NOT NULL, recovery jsonb NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE music_lyric_overrides ADD COLUMN IF NOT EXISTS selected_candidate text,
    ADD COLUMN IF NOT EXISTS portable_bundle jsonb;
