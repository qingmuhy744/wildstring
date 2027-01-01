-- Eligible documents are materialized only when an authorized encoder claims work.
ALTER TABLE books ADD COLUMN IF NOT EXISTS embedding_dirty boolean NOT NULL DEFAULT true;
ALTER TABLE books ADD COLUMN IF NOT EXISTS content_indexed boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS book_embeddings (
 id text PRIMARY KEY DEFAULT gen_random_uuid()::text,
 book_id text NOT NULL REFERENCES books ON DELETE CASCADE,
 user_id text REFERENCES users ON DELETE CASCADE,
 kind text NOT NULL, source_id text NOT NULL, chunk integer NOT NULL,
 content text NOT NULL, location jsonb NOT NULL, content_hash text NOT NULL,
 embedding_model text NOT NULL, embedding public.vector(1024),
 job_id text REFERENCES compute_jobs ON DELETE SET NULL,
 UNIQUE NULLS NOT DISTINCT (book_id, user_id, kind, source_id, chunk)
);
CREATE INDEX IF NOT EXISTS book_embeddings_cosine ON book_embeddings USING hnsw (embedding public.vector_cosine_ops);
CREATE INDEX IF NOT EXISTS book_embeddings_pending ON book_embeddings(book_id) WHERE embedding IS NULL AND job_id IS NULL;
CREATE INDEX IF NOT EXISTS book_embeddings_job ON book_embeddings(job_id) WHERE job_id IS NOT NULL;
UPDATE books b SET content_indexed=true WHERE NOT b.embedding_dirty AND NOT b.content_indexed
 AND EXISTS(SELECT FROM book_embeddings d WHERE d.book_id=b.id AND d.kind IN ('text','pdf'));

-- An incomplete batch cannot be committed after any input disappeared.
-- The FK frees its other documents for a fresh claim.
CREATE OR REPLACE FUNCTION discard_embedding_batch() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 DELETE FROM compute_jobs WHERE id=OLD.job_id AND job_type='text_embed';
 RETURN NULL;
END $$;
CREATE OR REPLACE TRIGGER discard_embedding_batch AFTER DELETE ON book_embeddings
 FOR EACH ROW WHEN (OLD.job_id IS NOT NULL) EXECUTE FUNCTION discard_embedding_batch();

CREATE OR REPLACE FUNCTION invalidate_book_embeddings() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
 book text;
 target text;
BEGIN
 IF TG_TABLE_NAME='books' THEN
   DELETE FROM book_embeddings WHERE book_id=OLD.id;
   NEW.embedding_dirty=true;
   NEW.content_indexed=false;
   RETURN NEW;
 END IF;
 book=coalesce(NEW.book_id,OLD.book_id);
 UPDATE books SET embedding_dirty=true WHERE id=book;
 IF TG_TABLE_NAME='book_personal_items' THEN
   DELETE FROM book_embeddings WHERE book_id=book AND kind='notes' AND user_id=OLD.user_id
     AND source_id IN ('ann:'||OLD.id,'mark:'||OLD.id);
 ELSIF TG_TABLE_NAME IN ('book_pdf_ink_notes','book_pdf_ink') THEN
   target='ink:'||book||':'||OLD.sha256||':'||OLD.page;
   DELETE FROM book_embeddings WHERE book_id=book AND user_id=OLD.user_id AND source_id=target;
 ELSIF TG_TABLE_NAME='compute_jobs' THEN
   DELETE FROM book_embeddings WHERE book_id=book AND kind='audio' AND split_part(source_id,':',1)=coalesce(NEW.chapter_index,OLD.chapter_index)::text;
 ELSE
   DELETE FROM book_embeddings WHERE book_id=book AND kind='audio';
 END IF;
 RETURN NULL;
END $$;
CREATE OR REPLACE TRIGGER embedding_edition BEFORE UPDATE OF sha256,chapters,path,trashed_at,library_id ON books
 FOR EACH ROW WHEN (OLD.sha256 IS DISTINCT FROM NEW.sha256 OR OLD.chapters IS DISTINCT FROM NEW.chapters
 OR OLD.path IS DISTINCT FROM NEW.path OR OLD.trashed_at IS DISTINCT FROM NEW.trashed_at OR OLD.library_id<>NEW.library_id)
 EXECUTE FUNCTION invalidate_book_embeddings();
CREATE OR REPLACE TRIGGER embedding_note AFTER INSERT OR UPDATE OR DELETE ON book_personal_items
 FOR EACH ROW EXECUTE FUNCTION invalidate_book_embeddings();
CREATE OR REPLACE TRIGGER embedding_ink_note AFTER INSERT OR UPDATE OR DELETE ON book_pdf_ink_notes
 FOR EACH ROW EXECUTE FUNCTION invalidate_book_embeddings();
CREATE OR REPLACE TRIGGER embedding_ink AFTER UPDATE OR DELETE ON book_pdf_ink
 FOR EACH ROW EXECUTE FUNCTION invalidate_book_embeddings();
CREATE OR REPLACE TRIGGER embedding_audio AFTER INSERT OR DELETE OR UPDATE OF source_sha256,embedded_chapters,hidden,duration_ms ON book_audio_files
 FOR EACH ROW EXECUTE FUNCTION invalidate_book_embeddings();
CREATE OR REPLACE TRIGGER embedding_transcript AFTER INSERT OR UPDATE OF status,result_json ON compute_jobs
 FOR EACH ROW WHEN (NEW.job_type='transcribe' AND NEW.book_id IS NOT NULL AND NEW.status='completed')
 EXECUTE FUNCTION invalidate_book_embeddings();
CREATE OR REPLACE TRIGGER embedding_transcript_removed AFTER DELETE ON compute_jobs
 FOR EACH ROW WHEN (OLD.job_type='transcribe' AND OLD.book_id IS NOT NULL AND OLD.status='completed')
 EXECUTE FUNCTION invalidate_book_embeddings();

CREATE OR REPLACE FUNCTION refresh_embedding_access() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_TABLE_NAME='user_note_settings' THEN
   IF TG_OP='DELETE' OR NOT NEW.allow_worker_note_processing THEN
     DELETE FROM book_embeddings WHERE user_id=coalesce(OLD.user_id,NEW.user_id);
   ELSE
     UPDATE books SET embedding_dirty=true WHERE id IN
       (SELECT book_id FROM book_personal_items WHERE user_id=NEW.user_id
        UNION SELECT book_id FROM book_pdf_ink_notes WHERE user_id=NEW.user_id);
   END IF;
 ELSIF TG_OP='INSERT' THEN
   UPDATE books SET embedding_dirty=true WHERE library_id=NEW.library_id;
 ELSE
   DELETE FROM book_embeddings d USING books b WHERE d.book_id=b.id AND b.library_id=OLD.library_id
     AND (d.user_id=OLD.user_id OR NOT EXISTS(SELECT FROM book_library_grants g WHERE g.library_id=OLD.library_id));
 END IF;
 RETURN NULL;
END $$;
CREATE OR REPLACE TRIGGER embedding_personal_grant AFTER INSERT OR UPDATE OF allow_worker_note_processing OR DELETE ON user_note_settings
 FOR EACH ROW EXECUTE FUNCTION refresh_embedding_access();
CREATE OR REPLACE TRIGGER embedding_library_grant AFTER INSERT OR DELETE ON book_library_grants
 FOR EACH ROW EXECUTE FUNCTION refresh_embedding_access();

-- A remaining node can reclaim an interrupted lease. Removing the last grant
-- retires all derived data for that library, even if its readers still exist.
CREATE OR REPLACE FUNCTION revoke_embedding_library() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 UPDATE compute_jobs SET lease_expires_at=now()-interval '1 second'
 WHERE worker_id=OLD.worker_id AND job_type IN ('text_embed','ebook_tts','ebook_translate') AND status='running'
 AND extra_options_json->>'kind' IS DISTINCT FROM 'podcast' AND extra_options_json->>'library_id'=OLD.library_id;
 IF NOT EXISTS (SELECT FROM worker_book_libraries w JOIN transcription_workers t ON t.id=w.worker_id
                WHERE w.library_id=OLD.library_id AND t.revoked_at IS NULL) THEN
   UPDATE books SET embedding_dirty=true, content_indexed=false WHERE library_id=OLD.library_id;
   DELETE FROM book_embeddings d USING books b WHERE d.book_id=b.id AND b.library_id=OLD.library_id;
 END IF;
 RETURN NULL;
END $$;
CREATE OR REPLACE TRIGGER embedding_worker_grant AFTER DELETE ON worker_book_libraries
 FOR EACH ROW EXECUTE FUNCTION revoke_embedding_library();
