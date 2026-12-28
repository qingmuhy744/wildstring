CREATE TABLE IF NOT EXISTS cast_nodes (
    id text PRIMARY KEY,
    owner_user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    name text NOT NULL,
    token_prefix text NOT NULL,
    token_hash text NOT NULL UNIQUE,
    lan_ip text NOT NULL DEFAULT '',
    version text NOT NULL DEFAULT '',
    protocols_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    capabilities_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz,
    revoked_at timestamptz
);
CREATE INDEX IF NOT EXISTS cast_nodes_by_owner
    ON cast_nodes (owner_user_id, revoked_at);
CREATE INDEX IF NOT EXISTS cast_nodes_by_hash
    ON cast_nodes (token_hash);

CREATE TABLE IF NOT EXISTS transcription_workers (
    id text PRIMARY KEY,
    owner_user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    name text NOT NULL,
    token_prefix text NOT NULL,
    token_hash text NOT NULL UNIQUE,
    capabilities_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    protocol_version integer NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_seen_at timestamptz,
    revoked_at timestamptz
);
CREATE INDEX IF NOT EXISTS transcription_workers_owner
    ON transcription_workers (owner_user_id, revoked_at, created_at DESC);

CREATE TABLE IF NOT EXISTS worker_libraries (
    worker_id text NOT NULL REFERENCES transcription_workers ON DELETE CASCADE,
    library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE,
    PRIMARY KEY (worker_id, library_id)
);

CREATE TABLE IF NOT EXISTS worker_book_libraries (
    worker_id text NOT NULL REFERENCES transcription_workers ON DELETE CASCADE,
    library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
    PRIMARY KEY (worker_id, library_id)
);

CREATE TABLE IF NOT EXISTS compute_batches (
    id text PRIMARY KEY,
    podcast_id text NOT NULL REFERENCES podcast_shows ON DELETE CASCADE,
    created_by text REFERENCES users ON DELETE SET NULL,
    paused boolean NOT NULL DEFAULT false,
    skipped integer NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS compute_jobs (
    id text PRIMARY KEY,
    episode_id text REFERENCES podcast_episodes ON DELETE CASCADE,
    track_id text REFERENCES tracks ON DELETE CASCADE,
    book_id text REFERENCES books ON DELETE CASCADE,
    chapter_index integer,
    requested_by_user_id text REFERENCES users ON DELETE SET NULL,
    job_type text NOT NULL DEFAULT 'transcribe',
    status text NOT NULL DEFAULT 'queued',
    worker_id text REFERENCES transcription_workers ON DELETE SET NULL,
    worker_name text,
    stage text NOT NULL DEFAULT 'queued',
    progress_chunk integer NOT NULL DEFAULT 0,
    total_chunks integer NOT NULL DEFAULT 0,
    elapsed_sec double precision NOT NULL DEFAULT 0,
    lease_expires_at timestamptz,
    audio_fetch_mode text NOT NULL DEFAULT 'source_first',
    extract_voiceprints boolean NOT NULL DEFAULT true,
    hotwords_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    prompt text,
    language text,
    extra_options_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    error_code text,
    error_detail text,
    retryable boolean NOT NULL DEFAULT true,
    attempt_count integer NOT NULL DEFAULT 0,
    complete_idempotency_key text,
    fail_idempotency_key text,
    batch_id text REFERENCES compute_batches ON DELETE CASCADE,
    mode text NOT NULL DEFAULT 'after_episode',
    target_worker text REFERENCES transcription_workers ON DELETE SET NULL,
    switch_chunk integer,
    prefetched boolean NOT NULL DEFAULT false,
    chunk_finished_at timestamptz,
    version integer NOT NULL DEFAULT 1,
    result_json jsonb,
    metrics_json jsonb,
    retry_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    started_at timestamptz,
    completed_at timestamptz
);
CREATE INDEX IF NOT EXISTS compute_jobs_queue
    ON compute_jobs (status, created_at);
CREATE INDEX IF NOT EXISTS compute_jobs_episode
    ON compute_jobs (episode_id, created_at DESC);
CREATE INDEX IF NOT EXISTS compute_jobs_batch
    ON compute_jobs (batch_id, status);
CREATE INDEX IF NOT EXISTS compute_jobs_book_chapter
    ON compute_jobs (book_id, chapter_index, created_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS compute_active_episode
    ON compute_jobs (episode_id)
    WHERE episode_id IS NOT NULL AND status IN ('queued', 'running');
CREATE UNIQUE INDEX IF NOT EXISTS compute_active_track
    ON compute_jobs (track_id)
    WHERE track_id IS NOT NULL AND status IN ('queued', 'running');
CREATE UNIQUE INDEX IF NOT EXISTS compute_active_book_chapter
    ON compute_jobs (book_id, chapter_index)
    WHERE book_id IS NOT NULL AND status IN ('queued', 'running');

CREATE TABLE IF NOT EXISTS podcast_episode_transcripts (
    episode_id text PRIMARY KEY REFERENCES podcast_episodes ON DELETE CASCADE,
    job_id text REFERENCES compute_jobs ON DELETE SET NULL,
    status text NOT NULL DEFAULT 'none',
    transcript_version integer NOT NULL DEFAULT 1,
    review_scope text NOT NULL DEFAULT 'unreviewed',
    transcription_model text,
    embedding_model text,
    embedding_dim integer,
    audio_source text,
    audio_sha256 text,
    audio_duration_sec double precision,
    segment_count integer NOT NULL DEFAULT 0,
    speaker_count integer NOT NULL DEFAULT 0,
    raw_segments_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    polished_segments_json jsonb,
    cluster_embeddings_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    cue_seeds_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    speaker_map_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    metrics_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS podcast_people (
    id text PRIMARY KEY,
    name text NOT NULL
);

CREATE TABLE IF NOT EXISTS podcast_people_batches (
    id text PRIMARY KEY,
    person_id text NOT NULL REFERENCES podcast_people ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    hit_count integer NOT NULL,
    reverted_at timestamptz
);

CREATE TABLE IF NOT EXISTS podcast_episode_people (
    episode_id text NOT NULL REFERENCES podcast_episode_transcripts ON DELETE CASCADE,
    speaker_id text NOT NULL,
    name text NOT NULL,
    person_id text REFERENCES podcast_people ON DELETE SET NULL,
    sample_model text,
    sample_json jsonb,
    batch_id text REFERENCES podcast_people_batches ON DELETE SET NULL,
    previous_name text,
    PRIMARY KEY (episode_id, speaker_id)
);
CREATE INDEX IF NOT EXISTS podcast_appearances
    ON podcast_episode_people (person_id, episode_id);
CREATE INDEX IF NOT EXISTS podcast_batch_hits
    ON podcast_episode_people (batch_id)
    WHERE batch_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS podcast_speaker_rejections (
    episode_id text NOT NULL REFERENCES podcast_episode_transcripts ON DELETE CASCADE,
    speaker_id text NOT NULL,
    person_id text NOT NULL REFERENCES podcast_people ON DELETE CASCADE,
    PRIMARY KEY (episode_id, speaker_id, person_id)
);

CREATE TABLE IF NOT EXISTS book_pdf_ink (
    book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
    user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    sha256 text NOT NULL,
    page integer NOT NULL,
    strokes_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    version integer NOT NULL DEFAULT 0,
    format text NOT NULL DEFAULT 'google_ink_v1',
    PRIMARY KEY (book_id, user_id, sha256, page)
);
ALTER TABLE book_pdf_ink
    ADD COLUMN IF NOT EXISTS format text NOT NULL DEFAULT 'google_ink_v1';

CREATE TABLE IF NOT EXISTS book_pdf_ink_notes (
    book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
    user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    sha256 text NOT NULL,
    page integer NOT NULL,
    language text NOT NULL DEFAULT 'zh-Hans',
    ink_version integer NOT NULL,
    recognized_text text NOT NULL DEFAULT '',
    manual_text text,
    bboxes_json jsonb,
    updated_at double precision NOT NULL,
    PRIMARY KEY (book_id, user_id, sha256, page)
);
CREATE INDEX IF NOT EXISTS book_pdf_ink_notes_by_user
    ON book_pdf_ink_notes (user_id, book_id);

CREATE TABLE IF NOT EXISTS user_note_settings (
    user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
    sync_recognized_notes boolean NOT NULL DEFAULT false,
    allow_worker_note_processing boolean NOT NULL DEFAULT false,
    updated_at double precision NOT NULL
);

CREATE TABLE IF NOT EXISTS lyric_alignment_applications (
    request_digest text PRIMARY KEY,
    track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE,
    job_id text REFERENCES compute_jobs ON DELETE SET NULL,
    applied_version integer NOT NULL
);
ALTER TABLE transcription_workers ADD COLUMN IF NOT EXISTS telemetry jsonb,
    ADD COLUMN IF NOT EXISTS sampled_at timestamptz,
    ADD COLUMN IF NOT EXISTS hardware_key text,
    ADD COLUMN IF NOT EXISTS hardware_since timestamptz;
ALTER TABLE podcast_episode_people ADD COLUMN IF NOT EXISTS auto_score double precision;
ALTER TABLE go_agent_draft_audit ADD COLUMN IF NOT EXISTS source_id text UNIQUE,
    ADD COLUMN IF NOT EXISTS trace_id text;

CREATE TABLE IF NOT EXISTS book_pdf_stickies (
    book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
    user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
    sha256 text NOT NULL,
    page integer NOT NULL,
    id uuid NOT NULL,
    x double precision NOT NULL,
    y double precision NOT NULL,
    text text NOT NULL,
    strokes_json jsonb NOT NULL,
    version integer NOT NULL,
    PRIMARY KEY (book_id, user_id, sha256, page, id)
);

CREATE OR REPLACE TRIGGER shared_book_ink AFTER INSERT ON book_pdf_ink
 FOR EACH ROW EXECUTE FUNCTION mark_shared_book_used();
CREATE OR REPLACE TRIGGER shared_book_ink_note AFTER INSERT ON book_pdf_ink_notes
 FOR EACH ROW EXECUTE FUNCTION mark_shared_book_used();
CREATE OR REPLACE TRIGGER shared_book_sticky AFTER INSERT ON book_pdf_stickies
 FOR EACH ROW EXECUTE FUNCTION mark_shared_book_used();
