CREATE TABLE IF NOT EXISTS book_libraries (
 id text PRIMARY KEY, name text NOT NULL,
 auto_pair boolean NOT NULL DEFAULT true, version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS book_library_grants (
 library_id text REFERENCES book_libraries ON DELETE CASCADE, user_id text REFERENCES users ON DELETE CASCADE,
 PRIMARY KEY(library_id,user_id)
);
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS require_confirmation boolean NOT NULL DEFAULT false;
ALTER TABLE book_library_grants ADD COLUMN IF NOT EXISTS role text NOT NULL DEFAULT 'viewer' CHECK(role IN ('viewer','contributor','editor','manager')),
 ADD COLUMN IF NOT EXISTS displayed boolean NOT NULL DEFAULT true;
CREATE TABLE IF NOT EXISTS books (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 title text NOT NULL, authors jsonb NOT NULL, path text NOT NULL, sha256 text NOT NULL,
 chapters jsonb NOT NULL, total_chars integer NOT NULL
);
-- Older shelves have no reliable intake date. Only new inserts get a timestamp.
ALTER TABLE books ADD COLUMN IF NOT EXISTS added_at timestamptz;
ALTER TABLE books ALTER COLUMN added_at SET DEFAULT now();
-- Scanning a shelf should not decompress every book's text. Keep these counts
-- in sync across uploads, rescans, pairing, splitting and carrier removal.
ALTER TABLE books
 ADD COLUMN IF NOT EXISTS spine_count integer GENERATED ALWAYS AS
   (coalesce(jsonb_array_length(nullif(chapters,'null'::jsonb)),0)) STORED,
 ADD COLUMN IF NOT EXISTS heading_count integer GENERATED ALWAYS AS
   (jsonb_array_length(jsonb_path_query_array(chapters,'$[*].level ? (@ > 0)'))) STORED;
CREATE TABLE IF NOT EXISTS book_reading_progress (
 book_id text REFERENCES books ON DELETE CASCADE, user_id text REFERENCES users ON DELETE CASCADE,
 state jsonb NOT NULL, version integer NOT NULL, session_id text NOT NULL, device_id text NOT NULL,
 sequence integer NOT NULL, PRIMARY KEY(book_id,user_id)
);
CREATE TABLE IF NOT EXISTS book_personal_items (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE, kind text NOT NULL,
 state jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS book_personal_items_owner ON book_personal_items(user_id,book_id,kind,created_at);
CREATE TABLE IF NOT EXISTS book_sources (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 root text NOT NULL UNIQUE, watch_enabled boolean NOT NULL DEFAULT true
);
CREATE TABLE IF NOT EXISTS book_audio_files (
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE, file_index integer NOT NULL,
 source_key text NOT NULL, source_size bigint NOT NULL, source_mtime_ns bigint NOT NULL,
 managed_path text NOT NULL, relative_name text NOT NULL, duration_ms bigint NOT NULL,
 codec text NOT NULL, file_size bigint NOT NULL, start_book_ms bigint NOT NULL,
 chapter_title text NOT NULL, section_title text, hidden boolean NOT NULL DEFAULT false,
 PRIMARY KEY(book_id,file_index), UNIQUE(book_id,source_key)
);
CREATE TABLE IF NOT EXISTS book_listening_progress (
 book_id text REFERENCES books ON DELETE CASCADE, user_id text REFERENCES users ON DELETE CASCADE,
 state jsonb NOT NULL, version integer NOT NULL, session_id text NOT NULL, device_id text NOT NULL,
 sequence integer NOT NULL, PRIMARY KEY(book_id,user_id)
);
CREATE TABLE IF NOT EXISTS book_scan_jobs (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 state jsonb NOT NULL, started_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS book_audio_groups (
 library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 source_id text NOT NULL REFERENCES book_sources ON DELETE CASCADE,
 source_group text NOT NULL, book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 PRIMARY KEY(library_id,source_id,source_group)
);
ALTER TABLE books ADD COLUMN IF NOT EXISTS extra_metadata jsonb NOT NULL DEFAULT '{}';
ALTER TABLE books ADD COLUMN IF NOT EXISTS metadata_version integer NOT NULL DEFAULT 1;
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS external_metadata_mode text NOT NULL DEFAULT 'sanitized';
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS ignore_patterns jsonb NOT NULL DEFAULT '[]';
CREATE TABLE IF NOT EXISTS book_ebook_sources (
 source_id text NOT NULL REFERENCES book_sources ON DELETE CASCADE,
 source_path text NOT NULL, source_size bigint NOT NULL, source_mtime_ns bigint NOT NULL,
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE, PRIMARY KEY(source_id,source_path)
);
ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS watch_snapshot text;
ALTER TABLE books ADD COLUMN IF NOT EXISTS cover_path text;
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS book_rules jsonb NOT NULL DEFAULT '{}';
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS rules_updated_at double precision NOT NULL DEFAULT extract(epoch from now());
CREATE TABLE IF NOT EXISTS book_ebook_assets (
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 asset_key text NOT NULL, data bytea NOT NULL, PRIMARY KEY(book_id,asset_key)
);
CREATE TABLE IF NOT EXISTS book_skipped_files (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 source_id text NOT NULL REFERENCES book_sources ON DELETE CASCADE, relative_path text NOT NULL,
 book_id text REFERENCES books ON DELETE SET NULL, source_size bigint NOT NULL,
 source_mtime_ns bigint NOT NULL, status text NOT NULL DEFAULT 'pending', reason text NOT NULL,
 preview_text text NOT NULL DEFAULT '', cleaned_preview text NOT NULL DEFAULT '',
 updated_at double precision NOT NULL DEFAULT extract(epoch from now()), UNIQUE(source_id,relative_path)
);
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS storage_mode text NOT NULL DEFAULT 'copy';
ALTER TABLE book_libraries ADD COLUMN IF NOT EXISTS managed_root text NOT NULL DEFAULT '';
CREATE TABLE IF NOT EXISTS book_migration_jobs (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 state jsonb NOT NULL, request jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE book_migration_jobs ADD COLUMN IF NOT EXISTS recovery jsonb NOT NULL DEFAULT '{}';
ALTER TABLE books ADD COLUMN IF NOT EXISTS audio_order_custom boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS book_metadata_settings (id integer PRIMARY KEY CHECK(id=1), itunes boolean NOT NULL DEFAULT true, openlibrary boolean NOT NULL DEFAULT true, google_books boolean NOT NULL DEFAULT false);
INSERT INTO book_metadata_settings(id) VALUES(1) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS go_agent_book_drafts (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE, kind text NOT NULL,
 title text NOT NULL, payload jsonb NOT NULL, before_values jsonb NOT NULL, evidence jsonb NOT NULL DEFAULT '[]',
 status text NOT NULL DEFAULT 'pending', version integer NOT NULL DEFAULT 1, approved_version integer,
 result jsonb, revert_values jsonb, reverted_at timestamptz, idempotency_key text,
 created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS go_agent_book_jobs (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE, state jsonb NOT NULL
);
ALTER TABLE go_agent_book_jobs ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE go_agent_book_drafts ADD COLUMN IF NOT EXISTS preview_digest text;
CREATE TABLE IF NOT EXISTS go_agent_draft_audit (id bigserial PRIMARY KEY,user_id text NOT NULL REFERENCES users ON DELETE CASCADE,draft_id text NOT NULL,action text NOT NULL,object_id text NOT NULL,created_at timestamptz NOT NULL DEFAULT now());
ALTER TABLE book_audio_files ADD COLUMN IF NOT EXISTS embedded_chapters jsonb NOT NULL DEFAULT '[]';
ALTER TABLE books ADD COLUMN IF NOT EXISTS reader_revision text NOT NULL DEFAULT 'go1';
ALTER TABLE book_audio_files ADD COLUMN IF NOT EXISTS source_sha256 text NOT NULL DEFAULT '';

-- A visit belongs to its carrier's account checkpoint and follows a pairing or split.
CREATE TABLE IF NOT EXISTS book_reading_history (
 book_id text NOT NULL, user_id text NOT NULL, spine_index integer NOT NULL,
 reader_revision text NOT NULL, block_index integer NOT NULL, char_offset integer NOT NULL,
 fraction double precision NOT NULL, completed boolean NOT NULL, legacy boolean NOT NULL DEFAULT false,
 PRIMARY KEY(book_id,user_id,spine_index),
 FOREIGN KEY(book_id,user_id) REFERENCES book_reading_progress ON UPDATE CASCADE ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS book_listening_history (
 book_id text NOT NULL, user_id text NOT NULL, sha256 text NOT NULL, relative_name text NOT NULL,
 start_file_ms bigint NOT NULL, end_file_ms bigint NOT NULL, position_ms bigint NOT NULL,
 completed boolean NOT NULL, legacy boolean NOT NULL DEFAULT false,
 PRIMARY KEY(book_id,user_id,sha256,relative_name,start_file_ms,end_file_ms),
 FOREIGN KEY(book_id,user_id) REFERENCES book_listening_progress ON UPDATE CASCADE ON DELETE CASCADE
);

ALTER TABLE books
 ADD COLUMN IF NOT EXISTS added_by text REFERENCES users ON DELETE SET NULL,
 ADD COLUMN IF NOT EXISTS used_by_other boolean NOT NULL DEFAULT false,
 ADD COLUMN IF NOT EXISTS trashed_at timestamptz;

-- Keep just one bit after a reader clears their progress or deletes a note.
CREATE OR REPLACE FUNCTION mark_shared_book_used() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 UPDATE books SET used_by_other=true WHERE id=NEW.book_id AND added_by<>NEW.user_id AND NOT used_by_other;
 RETURN NEW;
END;
$$;
CREATE OR REPLACE TRIGGER shared_book_read AFTER INSERT ON book_reading_progress
 FOR EACH ROW EXECUTE FUNCTION mark_shared_book_used();
CREATE OR REPLACE TRIGGER shared_book_listened AFTER INSERT ON book_listening_progress
 FOR EACH ROW EXECUTE FUNCTION mark_shared_book_used();
CREATE OR REPLACE TRIGGER shared_book_noted AFTER INSERT ON book_personal_items
 FOR EACH ROW EXECUTE FUNCTION mark_shared_book_used();

ALTER TABLE books ADD COLUMN IF NOT EXISTS ebook_bytes bigint;

CREATE TABLE IF NOT EXISTS book_tts_preferences (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 voice_id text NOT NULL,
 speed double precision NOT NULL,
 target_lang text,
 PRIMARY KEY (user_id, book_id)
);
ALTER TABLE book_tts_preferences DROP COLUMN IF EXISTS engine_mode;
