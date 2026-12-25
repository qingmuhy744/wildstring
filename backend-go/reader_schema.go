package main

const readerSchema = `
ALTER TABLE go_agent_conversations ADD COLUMN IF NOT EXISTS scope text NOT NULL DEFAULT 'assistant'
 CHECK(scope IN ('assistant','book'));
ALTER TABLE go_agent_conversations ADD COLUMN IF NOT EXISTS book_id text REFERENCES books ON DELETE CASCADE;
CREATE INDEX IF NOT EXISTS go_agent_conversations_user_scope
 ON go_agent_conversations(user_id,scope,book_id,updated_at DESC,id DESC);
CREATE TABLE IF NOT EXISTS reader_fonts (
 id text PRIMARY KEY, name text NOT NULL, family text NOT NULL DEFAULT '',
 format text NOT NULL CHECK(format IN ('ttf','otf')), filename text NOT NULL,
 sha256 text NOT NULL UNIQUE, file_size bigint NOT NULL, uploaded_by text REFERENCES users ON DELETE SET NULL,
 created_at double precision NOT NULL);
CREATE INDEX IF NOT EXISTS reader_fonts_created ON reader_fonts(created_at DESC,id DESC);
`
