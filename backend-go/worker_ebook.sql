CREATE TABLE IF NOT EXISTS book_paragraph_tts (
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 block_text_sha256 text NOT NULL,
 voice_id text NOT NULL,
 cache_key text NOT NULL UNIQUE,
 duration_ms integer NOT NULL,
 format text NOT NULL,
 model text NOT NULL,
 size_bytes bigint NOT NULL DEFAULT 0,
 last_accessed_at timestamptz NOT NULL DEFAULT now(),
 created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY (book_id, block_text_sha256, voice_id)
);
ALTER TABLE book_paragraph_tts
 ADD COLUMN IF NOT EXISTS size_bytes bigint NOT NULL DEFAULT 0,
 ADD COLUMN IF NOT EXISTS last_accessed_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX IF NOT EXISTS book_paragraph_tts_lru
 ON book_paragraph_tts (last_accessed_at, cache_key);

-- user_id IS NULL stores shared Worker translations; non-null rows isolate
-- personal chat-model fallback results to the requesting account.
CREATE TABLE IF NOT EXISTS book_paragraph_translations (
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 user_id text REFERENCES users ON DELETE CASCADE,
 block_text_sha256 text NOT NULL,
 target_lang text NOT NULL,
 translation text NOT NULL,
 model text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE book_paragraph_translations
 ADD COLUMN IF NOT EXISTS user_id text REFERENCES users ON DELETE CASCADE;
CREATE UNIQUE INDEX IF NOT EXISTS book_paragraph_translations_scope_key
 ON book_paragraph_translations (book_id, coalesce(user_id, ''), block_text_sha256, target_lang);

-- Repeated requests, including a reader catching up to a prefetch, share a lease.
CREATE UNIQUE INDEX IF NOT EXISTS compute_active_ebook_paragraph
 ON compute_jobs (book_id,job_type,(extra_options_json->>'block_text_sha256'),
                  (coalesce(extra_options_json->>'voice_id',extra_options_json->>'target_lang')))
 WHERE status IN ('queued','running') AND job_type IN ('ebook_tts','ebook_translate');

CREATE INDEX IF NOT EXISTS compute_ebook_history
 ON compute_jobs (book_id,job_type,completed_at DESC)
 WHERE job_type IN ('ebook_tts','ebook_translate');
