CREATE TABLE IF NOT EXISTS drive_accounts (
 id text PRIMARY KEY, name text NOT NULL, scope_mode text NOT NULL, client_id text NOT NULL,
 account_email text, account_subject text, status text NOT NULL DEFAULT 'auth_required',
 last_error text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
 version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS drive_oauth_states (
 state_hash text PRIMARY KEY, session_hash text NOT NULL, account_id text NOT NULL REFERENCES drive_accounts ON DELETE CASCADE,
 redirect_uri text NOT NULL, expires_at timestamptz NOT NULL
);
CREATE TABLE IF NOT EXISTS drive_music_libraries (
 library_id text PRIMARY KEY REFERENCES libraries ON DELETE CASCADE,
 account_id text NOT NULL REFERENCES drive_accounts ON DELETE RESTRICT,
 root_folder_id text NOT NULL, root_folder_name text NOT NULL,
 cache_max_mb integer NOT NULL DEFAULT 0, last_synced_at timestamptz,
 UNIQUE(account_id,root_folder_id)
);
CREATE TABLE IF NOT EXISTS drive_music_files (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE,
 library_id text NOT NULL REFERENCES drive_music_libraries ON DELETE CASCADE,
 remote_file_id text NOT NULL, remote_version text NOT NULL, UNIQUE(library_id,remote_file_id)
);
CREATE TABLE IF NOT EXISTS drive_book_libraries (
 library_id text PRIMARY KEY REFERENCES book_libraries ON DELETE CASCADE,
 account_id text NOT NULL REFERENCES drive_accounts ON DELETE RESTRICT,
 root_folder_id text NOT NULL, root_folder_name text NOT NULL,
 cache_max_mb integer NOT NULL DEFAULT 0, last_synced_at timestamptz,
 UNIQUE(account_id,root_folder_id)
);
CREATE TABLE IF NOT EXISTS drive_book_items (
 library_id text NOT NULL REFERENCES drive_book_libraries ON DELETE CASCADE,
 remote_file_id text NOT NULL, remote_version text NOT NULL,
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 kind text NOT NULL, file_index integer,
 PRIMARY KEY(library_id,remote_file_id)
);
ALTER TABLE drive_book_items ADD COLUMN IF NOT EXISTS available boolean NOT NULL DEFAULT true;
CREATE TABLE IF NOT EXISTS drive_book_groups (
 library_id text NOT NULL REFERENCES drive_book_libraries ON DELETE CASCADE,
 folder_id text NOT NULL, book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 PRIMARY KEY(library_id,folder_id)
);
CREATE TABLE IF NOT EXISTS drive_media_cache (
 collection text NOT NULL, library_id text NOT NULL, remote_file_id text NOT NULL,
 remote_version text NOT NULL, path text NOT NULL, size_bytes bigint NOT NULL,
 accessed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(collection,library_id,remote_file_id)
);
CREATE INDEX IF NOT EXISTS drive_media_cache_lru ON drive_media_cache(collection,library_id,accessed_at);
ALTER TABLE drive_book_items ADD COLUMN IF NOT EXISTS file_size bigint NOT NULL DEFAULT 0;
ALTER TABLE drive_music_libraries ADD COLUMN IF NOT EXISTS changes_cursor text;
ALTER TABLE drive_book_libraries ADD COLUMN IF NOT EXISTS changes_cursor text;
ALTER TABLE drive_music_libraries ADD COLUMN IF NOT EXISTS file_tree jsonb;
ALTER TABLE drive_book_libraries ADD COLUMN IF NOT EXISTS file_tree jsonb;
ALTER TABLE drive_music_files ADD COLUMN IF NOT EXISTS lyric_version text NOT NULL DEFAULT '';
UPDATE tracks t SET mtime_ns=hashtextextended(f.remote_version,0)
 FROM drive_music_files f WHERE f.track_id=t.id AND t.mtime_ns=0;
