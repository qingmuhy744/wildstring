CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;
CREATE TABLE IF NOT EXISTS users (
    id text PRIMARY KEY, username text UNIQUE NOT NULL, password_hash text NOT NULL,
    profile text NOT NULL CHECK (profile IN ('owner','user')),
    display_name text, email text, language text NOT NULL DEFAULT 'auto',
    enabled boolean NOT NULL DEFAULT true, version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS sessions (
    token_hash text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    expires_at timestamptz NOT NULL, transport text NOT NULL DEFAULT ''
);
ALTER TABLE sessions
    ADD COLUMN IF NOT EXISTS device_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    ADD COLUMN IF NOT EXISTS device text NOT NULL DEFAULT 'WildString',
    ADD COLUMN IF NOT EXISTS created_at timestamptz,
    ADD COLUMN IF NOT EXISTS last_seen_at timestamptz;
CREATE TABLE IF NOT EXISTS login_attempts (
    identity text PRIMARY KEY, failures integer NOT NULL, last_failure timestamptz NOT NULL
);
CREATE TABLE IF NOT EXISTS libraries (
    id text PRIMARY KEY, name text NOT NULL, enabled boolean NOT NULL DEFAULT true,
    version integer NOT NULL DEFAULT 1, created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE libraries ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now();
CREATE TABLE IF NOT EXISTS user_library_access (
    user_id text REFERENCES users ON DELETE CASCADE,
    library_id text REFERENCES libraries ON DELETE CASCADE,
    PRIMARY KEY (user_id, library_id)
);
CREATE TABLE IF NOT EXISTS tracks (
    id text PRIMARY KEY, library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
    relative_path text NOT NULL, size_bytes bigint NOT NULL, mtime_ns bigint NOT NULL,
    sort_key text NOT NULL, search_text text NOT NULL, metadata jsonb NOT NULL,
    lyrics jsonb, cover_path text, UNIQUE (library_id, relative_path)
);
ALTER TABLE tracks ADD COLUMN IF NOT EXISTS lyrics_version integer NOT NULL DEFAULT 1;
CREATE INDEX IF NOT EXISTS tracks_by_library_title ON tracks (library_id, sort_key, id);
CREATE INDEX IF NOT EXISTS tracks_by_album ON tracks ((metadata->>'album_id'));
CREATE TABLE IF NOT EXISTS artists (
    id text PRIMARY KEY, name text NOT NULL, sort_key text NOT NULL, search_text text NOT NULL
);
CREATE TABLE IF NOT EXISTS track_artists (
    track_id text REFERENCES tracks ON DELETE CASCADE,
    artist_id text REFERENCES artists ON DELETE CASCADE,
    role text NOT NULL, PRIMARY KEY (track_id, artist_id, role)
);
CREATE INDEX IF NOT EXISTS tracks_by_artist ON track_artists (artist_id, role);
CREATE TABLE IF NOT EXISTS user_track_state (
    user_id text NOT NULL REFERENCES users ON DELETE CASCADE, track_id text REFERENCES tracks ON DELETE CASCADE,
    loved boolean NOT NULL DEFAULT false, play_count bigint NOT NULL DEFAULT 0,
    listened_ms bigint NOT NULL DEFAULT 0, last_played_at timestamptz,
    entry_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, snapshot jsonb,
    UNIQUE (user_id, track_id), CHECK ((track_id IS NULL) = (snapshot IS NOT NULL))
);
CREATE TABLE IF NOT EXISTS listening_sessions (
    id uuid PRIMARY KEY, track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE,
    user_id text NOT NULL REFERENCES users ON DELETE CASCADE, started_at timestamptz NOT NULL,
    reported_ms bigint NOT NULL DEFAULT 0, counted boolean NOT NULL DEFAULT false,
    playback_state text NOT NULL DEFAULT 'paused', client_started_at timestamptz
);
CREATE TABLE IF NOT EXISTS playback_states (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE, version integer NOT NULL,
    snapshot jsonb NOT NULL
);
CREATE TABLE IF NOT EXISTS playlists (
    id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    name text NOT NULL, version integer NOT NULL DEFAULT 1,
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS playlist_tracks (
    playlist_id text NOT NULL REFERENCES playlists ON DELETE CASCADE,
    track_id text REFERENCES tracks ON DELETE CASCADE,
    position integer NOT NULL, entry_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    missing_id bigint REFERENCES user_track_state(entry_id),
    UNIQUE (playlist_id, track_id), CHECK (num_nonnulls(track_id, missing_id) = 1)
);
CREATE TABLE IF NOT EXISTS podcast_shows (
    id text PRIMARY KEY, title text NOT NULL, metadata jsonb NOT NULL
);
CREATE TABLE IF NOT EXISTS podcast_episodes (
    id text PRIMARY KEY, show_id text NOT NULL REFERENCES podcast_shows ON DELETE CASCADE,
    relative_path text NOT NULL, published_at timestamptz NOT NULL, metadata jsonb NOT NULL
);
CREATE INDEX IF NOT EXISTS episodes_by_show ON podcast_episodes (show_id,published_at DESC);
CREATE TABLE IF NOT EXISTS podcast_follows (
    user_id text REFERENCES users ON DELETE CASCADE, show_id text REFERENCES podcast_shows ON DELETE CASCADE,
    PRIMARY KEY (user_id,show_id)
);
CREATE TABLE IF NOT EXISTS podcast_favorites (
    user_id text REFERENCES users ON DELETE CASCADE, episode_id text REFERENCES podcast_episodes ON DELETE CASCADE,
    PRIMARY KEY (user_id,episode_id)
);
CREATE TABLE IF NOT EXISTS podcast_progress (
    user_id text REFERENCES users ON DELETE CASCADE, episode_id text REFERENCES podcast_episodes ON DELETE CASCADE,
    version bigint NOT NULL, session_id text NOT NULL, device_id text NOT NULL, sequence bigint NOT NULL,
    position_seconds bigint NOT NULL, duration_seconds bigint NOT NULL, completed boolean NOT NULL,
    updated_at timestamptz NOT NULL, PRIMARY KEY (user_id,episode_id)
);
CREATE TABLE IF NOT EXISTS podcast_queues (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE, version bigint NOT NULL,
    items jsonb NOT NULL, device_id text NOT NULL, updated_at timestamptz NOT NULL
);
CREATE TABLE IF NOT EXISTS podcast_resume_prefs (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
    resume_mode text NOT NULL CHECK (resume_mode IN ('auto','ask','restart'))
);
CREATE UNIQUE INDEX IF NOT EXISTS users_username_folded ON users (lower(username));
CREATE TABLE IF NOT EXISTS instance_settings (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton), instance_id uuid NOT NULL DEFAULT gen_random_uuid()
);
INSERT INTO instance_settings(singleton) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS library_access_versions (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
    version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS podcast_queue_prefs (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
    preferences jsonb NOT NULL
);
CREATE TABLE IF NOT EXISTS migration_commits (
    job_id text PRIMARY KEY,
    kind text NOT NULL,
    committed_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS track_edit_history (
    id text PRIMARY KEY,
    track_id text NOT NULL,
    library_id text NOT NULL,
    actor_id text NOT NULL,
    action text NOT NULL,
    before_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    after_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    note text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS track_edit_history_track_idx ON track_edit_history(track_id, created_at DESC);
CREATE TABLE IF NOT EXISTS album_edit_history (
    id text PRIMARY KEY,
    album_id text NOT NULL,
    library_id text NOT NULL,
    actor_id text NOT NULL,
    action text NOT NULL,
    before_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    after_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    cover_data bytea,
    cover_media_type text,
    note text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS album_edit_history_album_idx ON album_edit_history(album_id, created_at DESC);
CREATE TABLE IF NOT EXISTS lyrics_alignment_jobs (
    id text PRIMARY KEY,
    track_id text NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    actor_id text NOT NULL,
    status text NOT NULL DEFAULT 'queued',
    model text NOT NULL DEFAULT 'native-heuristic',
    source_text text NOT NULL DEFAULT '',
    result jsonb NOT NULL DEFAULT '{}'::jsonb,
    error text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS lyrics_alignment_jobs_track_idx ON lyrics_alignment_jobs(track_id, created_at DESC);
CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;
ALTER TABLE tracks ADD COLUMN IF NOT EXISTS trashed boolean NOT NULL DEFAULT false;
CREATE INDEX IF NOT EXISTS tracks_search_trgm_idx ON tracks USING gin (search_text public.gin_trgm_ops) WHERE NOT trashed;
CREATE INDEX IF NOT EXISTS tracks_album_trgm_idx ON tracks USING gin ((metadata->>'album') public.gin_trgm_ops) WHERE NOT trashed;
CREATE INDEX IF NOT EXISTS artists_search_trgm_idx ON artists USING gin (search_text public.gin_trgm_ops);
CREATE INDEX IF NOT EXISTS tracks_available_sort_idx ON tracks (library_id, sort_key COLLATE "C", id) WHERE NOT trashed AND (metadata->>'status') = 'available';
CREATE INDEX IF NOT EXISTS tracks_global_available_sort_idx ON tracks (sort_key COLLATE "C", id) WHERE NOT trashed AND (metadata->>'status') = 'available';
CREATE INDEX IF NOT EXISTS tracks_album_id_idx ON tracks ((metadata->>'album_id')) WHERE NOT trashed;
-- Imports use content-addressed filenames. Uploads and overrides allocate a new
-- file, so changing a binding also changes its URL without scanning any files.
CREATE OR REPLACE FUNCTION music_cover_id(text, text) RETURNS text
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT encode(sha256(convert_to($1, 'UTF8') || '\x00'::bytea || convert_to($2, 'UTF8')), 'hex')
$$;
CREATE INDEX IF NOT EXISTS tracks_cover_id_idx ON tracks (music_cover_id(library_id,cover_path))
    WHERE NOT trashed AND cover_path IS NOT NULL;
ALTER TABLE tracks ADD COLUMN IF NOT EXISTS source_sha256 text;
CREATE INDEX IF NOT EXISTS tracks_library_sha256_idx ON tracks (library_id, source_sha256) WHERE source_sha256 IS NOT NULL;

-- A pause points to an authorized progress record. It never duplicates media metadata.
CREATE TABLE IF NOT EXISTS long_form_pauses (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
    kind text NOT NULL, content_id text NOT NULL, device_id text NOT NULL,
    session_id text NOT NULL, version bigint NOT NULL,
    paused_at timestamptz NOT NULL DEFAULT now(), source text
);

ALTER TABLE libraries ADD COLUMN IF NOT EXISTS require_confirmation boolean NOT NULL DEFAULT false;
ALTER TABLE user_library_access ADD COLUMN IF NOT EXISTS role text NOT NULL DEFAULT 'viewer' CHECK(role IN ('viewer','contributor','editor','manager')),
    ADD COLUMN IF NOT EXISTS displayed boolean NOT NULL DEFAULT true;

CREATE TABLE IF NOT EXISTS podcast_libraries (
    id text PRIMARY KEY, name text NOT NULL, require_confirmation boolean NOT NULL DEFAULT false
);
CREATE TABLE IF NOT EXISTS podcast_library_members (
    library_id text REFERENCES podcast_libraries ON DELETE CASCADE,
    user_id text REFERENCES users ON DELETE CASCADE,
    role text NOT NULL DEFAULT 'viewer' CHECK(role IN ('viewer','contributor','editor','manager')),
    displayed boolean NOT NULL DEFAULT true,
    PRIMARY KEY(library_id,user_id)
);
CREATE INDEX IF NOT EXISTS podcast_member_user ON podcast_library_members(user_id,library_id);
CREATE TABLE IF NOT EXISTS podcast_library_shows (
    library_id text REFERENCES podcast_libraries ON DELETE CASCADE,
    show_id text REFERENCES podcast_shows ON DELETE CASCADE,
    added_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(library_id,show_id)
);
ALTER TABLE podcast_library_shows ADD COLUMN IF NOT EXISTS cover_path text,
    ADD COLUMN IF NOT EXISTS cover_version integer NOT NULL DEFAULT 1;
CREATE INDEX IF NOT EXISTS podcast_mount_show ON podcast_library_shows(show_id,library_id);
CREATE TABLE IF NOT EXISTS media_submissions (
    id text PRIMARY KEY, kind text NOT NULL CHECK(kind IN ('music','book','podcast')),
    library_id text NOT NULL, submitter_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    title text NOT NULL, author text NOT NULL DEFAULT '', description text NOT NULL DEFAULT '',
    filename text NOT NULL DEFAULT '', path text NOT NULL DEFAULT '', content_type text NOT NULL DEFAULT '',
    data jsonb NOT NULL DEFAULT '{}',
    version integer NOT NULL DEFAULT 1, status text NOT NULL DEFAULT 'pending'
        CHECK(status IN ('pending','conflict','returned','withdrawn','published')),
    reason text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS media_submissions_scope ON media_submissions(kind,library_id,status);
CREATE INDEX IF NOT EXISTS media_submissions_mine ON media_submissions(submitter_id,updated_at);
CREATE TABLE IF NOT EXISTS media_sharing_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind text NOT NULL, library_id text NOT NULL, actor_id text NOT NULL,
    action text NOT NULL, target_id text NOT NULL, detail jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
