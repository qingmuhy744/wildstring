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
