CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;

-- One source is a book, a transcription job, a podcast episode or a track.
-- Even a source with zero text blocks can be completely indexed.
CREATE TABLE IF NOT EXISTS archive_search_state (
 source_kind text NOT NULL, source_id text NOT NULL,
 PRIMARY KEY(source_kind,source_id)
);
CREATE TABLE IF NOT EXISTS archive_search_segments (
 source_kind text NOT NULL, source_id text NOT NULL,
 spine_index integer NOT NULL, ordinal integer NOT NULL, block_index integer,
 body text NOT NULL, location jsonb,
 PRIMARY KEY(source_kind,source_id,spine_index,ordinal),
 FOREIGN KEY(source_kind,source_id) REFERENCES archive_search_state ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS archive_search_body_trgm ON archive_search_segments USING gin (lower(body) public.gin_trgm_ops);

-- Cursors advance in the same transaction as the bounded batch. A completed
-- upgrade skips the entire legacy branch, including its source-table scans.
CREATE TABLE IF NOT EXISTS archive_search_progress (
 source_kind text PRIMARY KEY, last_id text, complete boolean NOT NULL DEFAULT false
);
INSERT INTO archive_search_progress(source_kind) VALUES ('ebook'),('audiobook'),('podcast'),('lyrics')
 ON CONFLICT DO NOTHING;

-- The live chapter layout, audio signatures and most recent matching job
-- are resolved by the reader query. Keep independently editable jobs separate.
CREATE OR REPLACE VIEW archive_search_sources AS
 SELECT 'ebook'::text source_kind,id source_id,chapters doc
 FROM books WHERE trashed_at IS NULL AND lower(path) ~ '[.](epub|txt|mobi|azw3)$'
 UNION ALL
 SELECT 'audiobook',j.id,coalesce(nullif(nullif(j.result_json->'polished','null'),'[]'),j.result_json->'raw')
 FROM compute_jobs j JOIN books b ON b.id=j.book_id
 WHERE j.job_type='transcribe' AND j.status='completed' AND b.trashed_at IS NULL
 UNION ALL
 SELECT 'podcast',episode_id,coalesce(nullif(nullif(polished_segments_json,'null'),'[]'),raw_segments_json)
 FROM podcast_episode_transcripts WHERE status='ready'
 UNION ALL
 SELECT 'lyrics',id,lyrics->'lines' FROM tracks WHERE NOT trashed AND lyrics IS NOT NULL;

-- Use one projection for synchronous writes, the upgrade and its fallback.
-- Preserve original ordinality independently of explicit reader coordinates.
CREATE OR REPLACE FUNCTION archive_search_expand(kind text, doc jsonb)
RETURNS TABLE(spine_index integer,ordinal integer,block_index integer,body text,location jsonb)
LANGUAGE sql IMMUTABLE STRICT AS $$
 SELECT (ch.n-1)::int,(blk.n-1)::int,coalesce((blk.v->>'block_index')::int,(blk.n-1)::int),blk.v->>'text',NULL::jsonb
 FROM jsonb_array_elements(nullif(doc,'null')) WITH ORDINALITY ch(v,n)
 CROSS JOIN LATERAL jsonb_array_elements(nullif(ch.v->'blocks','null')) WITH ORDINALITY blk(v,n)
 WHERE kind='ebook' AND blk.v->>'text' IS NOT NULL
 UNION ALL
 SELECT 0,(n-1)::int,NULL,v->>'text',
   CASE kind WHEN 'lyrics' THEN jsonb_build_object('time_ms',v->'time_ms')
   WHEN 'audiobook' THEN jsonb_build_object('start',v->'start')
   ELSE jsonb_strip_nulls(jsonb_build_object('start',v->'start','end',v->'end','speaker',v->'speaker',
     'cluster_id',v->'cluster_id','chunk',v->'chunk','speaker_override',v->'speaker_override')) END
 FROM jsonb_array_elements(nullif(doc,'null')) WITH ORDINALITY lines(v,n)
 WHERE kind<>'ebook' AND v->>'text' IS NOT NULL
$$;

-- STRICT skips JSON expansion for completed sources even if the planner
-- would otherwise run the lateral function before the anti-join.
CREATE OR REPLACE VIEW archive_search_live AS
 SELECT * FROM archive_search_segments
 UNION ALL
 SELECT d.source_kind,d.source_id,s.*
 FROM archive_search_sources d CROSS JOIN LATERAL archive_search_expand(d.source_kind,
   CASE WHEN NOT EXISTS (SELECT FROM archive_search_state a
     WHERE a.source_kind=d.source_kind AND a.source_id=d.source_id) THEN d.doc END) s
 WHERE EXISTS (SELECT FROM archive_search_progress WHERE NOT complete);

CREATE OR REPLACE FUNCTION refresh_archive_search(kind text, source text) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
 content jsonb;
BEGIN
 DELETE FROM archive_search_state WHERE source_kind=kind AND source_id=source;
 SELECT doc INTO content FROM archive_search_sources WHERE source_kind=kind AND source_id=source;
 IF NOT FOUND THEN RETURN; END IF;
 INSERT INTO archive_search_state VALUES(kind,source);
 INSERT INTO archive_search_segments
   SELECT kind,source,s.* FROM archive_search_expand(kind,content) s;
END $$;

CREATE OR REPLACE FUNCTION sync_archive_search() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
 source text;
 job text;
BEGIN
 IF TG_TABLE_NAME='podcast_episode_transcripts' THEN
   source=coalesce(NEW.episode_id,OLD.episode_id);
 ELSE
   source=coalesce(NEW.id,OLD.id);
 END IF;
 IF TG_OP='DELETE' THEN
   DELETE FROM archive_search_state WHERE source_kind=TG_ARGV[0] AND source_id=source;
   RETURN NULL;
 END IF;
 PERFORM refresh_archive_search(TG_ARGV[0],source);
 IF TG_TABLE_NAME='books' AND TG_OP='UPDATE' THEN
   IF OLD.trashed_at IS DISTINCT FROM NEW.trashed_at THEN
     FOR job IN SELECT id FROM compute_jobs WHERE book_id=source AND job_type='transcribe' AND status='completed' LOOP
       PERFORM refresh_archive_search('audiobook',job);
     END LOOP;
   END IF;
 END IF;
 RETURN NULL;
END $$;

CREATE OR REPLACE TRIGGER archive_ebook AFTER INSERT OR UPDATE OF chapters,path,trashed_at OR DELETE ON books
 FOR EACH ROW EXECUTE FUNCTION sync_archive_search('ebook');
CREATE OR REPLACE TRIGGER archive_podcast AFTER INSERT OR UPDATE OF status,raw_segments_json,polished_segments_json OR DELETE ON podcast_episode_transcripts
 FOR EACH ROW EXECUTE FUNCTION sync_archive_search('podcast');
CREATE OR REPLACE TRIGGER archive_lyrics_insert AFTER INSERT ON tracks
 FOR EACH ROW WHEN (NEW.lyrics IS NOT NULL AND NOT NEW.trashed)
 EXECUTE FUNCTION sync_archive_search('lyrics');
CREATE OR REPLACE TRIGGER archive_lyrics_update AFTER UPDATE OF lyrics,trashed ON tracks
 FOR EACH ROW WHEN (OLD.lyrics IS DISTINCT FROM NEW.lyrics OR OLD.trashed<>NEW.trashed)
 EXECUTE FUNCTION sync_archive_search('lyrics');
CREATE OR REPLACE TRIGGER archive_lyrics_delete AFTER DELETE ON tracks
 FOR EACH ROW WHEN (OLD.lyrics IS NOT NULL) EXECUTE FUNCTION sync_archive_search('lyrics');
CREATE OR REPLACE TRIGGER archive_audio_insert AFTER INSERT ON compute_jobs
 FOR EACH ROW WHEN (NEW.book_id IS NOT NULL AND NEW.job_type='transcribe' AND NEW.status='completed')
 EXECUTE FUNCTION sync_archive_search('audiobook');
CREATE OR REPLACE TRIGGER archive_audio_update AFTER UPDATE OF status,job_type,book_id,result_json ON compute_jobs
 FOR EACH ROW WHEN ((NEW.book_id IS NOT NULL AND NEW.job_type='transcribe' AND NEW.status='completed')
 OR (OLD.book_id IS NOT NULL AND OLD.job_type='transcribe' AND OLD.status='completed'))
 EXECUTE FUNCTION sync_archive_search('audiobook');
CREATE OR REPLACE TRIGGER archive_audio_delete AFTER DELETE ON compute_jobs
 FOR EACH ROW WHEN (OLD.book_id IS NOT NULL AND OLD.job_type='transcribe' AND OLD.status='completed')
 EXECUTE FUNCTION sync_archive_search('audiobook');
