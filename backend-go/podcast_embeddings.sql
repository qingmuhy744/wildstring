-- NULL is an explicit grant for all podcast libraries, including future ones.
CREATE TABLE IF NOT EXISTS worker_podcast_libraries (
 worker_id text NOT NULL REFERENCES transcription_workers ON DELETE CASCADE,
 library_id text REFERENCES podcast_libraries ON DELETE CASCADE,
 UNIQUE NULLS NOT DISTINCT (worker_id, library_id)
);
CREATE OR REPLACE VIEW podcast_embedding_access AS
 SELECT g.worker_id,m.library_id,m.show_id
 FROM worker_podcast_libraries g JOIN transcription_workers w ON w.id=g.worker_id AND w.revoked_at IS NULL
 JOIN users owner ON owner.id=w.owner_user_id AND owner.enabled AND owner.profile='owner'
 JOIN podcast_library_shows m ON g.library_id IS NULL OR g.library_id=m.library_id
 WHERE EXISTS (SELECT FROM podcast_library_members a JOIN users u ON u.id=a.user_id AND u.enabled
               WHERE a.library_id=m.library_id);

ALTER TABLE podcast_episodes ADD COLUMN IF NOT EXISTS embedding_dirty boolean NOT NULL DEFAULT true;
CREATE INDEX IF NOT EXISTS podcast_embedding_dirty ON podcast_episodes(show_id,id) WHERE embedding_dirty;
CREATE TABLE IF NOT EXISTS podcast_embeddings (
 id text PRIMARY KEY DEFAULT gen_random_uuid()::text,
 episode_id text NOT NULL REFERENCES podcast_episodes ON DELETE CASCADE,
 kind text NOT NULL, chunk integer NOT NULL, content text NOT NULL,
 start_sec double precision, speaker text,
 embedding_model text NOT NULL, embedding public.vector(1024),
 job_id text REFERENCES compute_jobs ON DELETE SET NULL,
 UNIQUE (episode_id, kind, chunk)
);
CREATE INDEX IF NOT EXISTS podcast_embeddings_cosine ON podcast_embeddings USING hnsw (embedding public.vector_cosine_ops);
CREATE INDEX IF NOT EXISTS podcast_embeddings_pending ON podcast_embeddings(episode_id) WHERE embedding IS NULL AND job_id IS NULL;
CREATE INDEX IF NOT EXISTS podcast_embeddings_job ON podcast_embeddings(job_id) WHERE job_id IS NOT NULL;
CREATE OR REPLACE TRIGGER discard_podcast_embedding_batch AFTER DELETE ON podcast_embeddings
 FOR EACH ROW WHEN (OLD.job_id IS NOT NULL) EXECUTE FUNCTION discard_embedding_batch();

CREATE OR REPLACE FUNCTION invalidate_podcast_embeddings() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
 episode text;
BEGIN
 IF TG_TABLE_NAME='podcast_episodes' THEN
   DELETE FROM podcast_embeddings WHERE episode_id=OLD.id AND (kind='notes' OR NEW.show_id<>OLD.show_id);
   NEW.embedding_dirty=true;
   RETURN NEW;
 END IF;
 episode=coalesce(NEW.episode_id,OLD.episode_id);
 UPDATE podcast_episodes SET embedding_dirty=true WHERE id=episode;
 DELETE FROM podcast_embeddings WHERE episode_id=episode AND kind='transcript';
 RETURN NULL;
END $$;
CREATE OR REPLACE TRIGGER podcast_embedding_notes BEFORE UPDATE OF metadata,show_id ON podcast_episodes
 FOR EACH ROW WHEN (OLD.metadata->>'description' IS DISTINCT FROM NEW.metadata->>'description' OR OLD.show_id<>NEW.show_id)
 EXECUTE FUNCTION invalidate_podcast_embeddings();
CREATE OR REPLACE TRIGGER podcast_embedding_transcript AFTER INSERT OR DELETE OR UPDATE OF
 status,raw_segments_json,polished_segments_json,speaker_map_json ON podcast_episode_transcripts
 FOR EACH ROW EXECUTE FUNCTION invalidate_podcast_embeddings();

-- A shared show survives as long as another authorized mount can serve it.
-- Drop leases before removing their inputs, releasing any remaining chunks.
CREATE OR REPLACE FUNCTION revoke_podcast_embeddings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 DELETE FROM compute_jobs j WHERE j.job_type='text_embed' AND j.extra_options_json->>'kind'='podcast'
   AND j.status IN ('queued','running') AND NOT EXISTS (
     SELECT FROM podcast_embedding_access a
     WHERE a.library_id=j.extra_options_json->>'library_id'
       AND (j.status='queued' OR j.worker_id=a.worker_id)
       AND (j.extra_options_json->>'purpose'='query' OR EXISTS (
         SELECT FROM podcast_episodes e WHERE e.id=j.extra_options_json->>'episode_id' AND e.show_id=a.show_id)));
 WITH retired AS (
   DELETE FROM podcast_embeddings d USING podcast_episodes e WHERE d.episode_id=e.id
   AND NOT EXISTS (SELECT FROM podcast_embedding_access a WHERE a.show_id=e.show_id)
   RETURNING d.episode_id)
 UPDATE podcast_episodes SET embedding_dirty=true WHERE id IN (SELECT episode_id FROM retired);
 RETURN NULL;
END $$;
CREATE OR REPLACE TRIGGER podcast_embedding_worker_grant AFTER DELETE ON worker_podcast_libraries
 FOR EACH STATEMENT EXECUTE FUNCTION revoke_podcast_embeddings();
CREATE OR REPLACE TRIGGER podcast_embedding_worker_revoked AFTER UPDATE OF revoked_at ON transcription_workers
 FOR EACH ROW WHEN (NEW.revoked_at IS NOT NULL) EXECUTE FUNCTION revoke_podcast_embeddings();
CREATE OR REPLACE TRIGGER podcast_embedding_member AFTER DELETE ON podcast_library_members
 FOR EACH STATEMENT EXECUTE FUNCTION revoke_podcast_embeddings();
CREATE OR REPLACE TRIGGER podcast_embedding_unmounted AFTER DELETE ON podcast_library_shows
 FOR EACH STATEMENT EXECUTE FUNCTION revoke_podcast_embeddings();
