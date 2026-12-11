CREATE TABLE IF NOT EXISTS book_libraries (
 id text PRIMARY KEY, name text NOT NULL, default_access text NOT NULL DEFAULT 'restricted',
 auto_pair boolean NOT NULL DEFAULT true, version integer NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS book_library_grants (
 library_id text REFERENCES book_libraries ON DELETE CASCADE, user_id text REFERENCES users ON DELETE CASCADE,
 PRIMARY KEY(library_id,user_id)
);
CREATE TABLE IF NOT EXISTS books (
 id text PRIMARY KEY, library_id text NOT NULL REFERENCES book_libraries ON DELETE CASCADE,
 title text NOT NULL, authors jsonb NOT NULL, path text NOT NULL, sha256 text NOT NULL,
 chapters jsonb NOT NULL, total_chars integer NOT NULL
);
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
