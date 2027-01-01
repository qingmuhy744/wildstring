package main

import (
	"context"
	"errors"
	"html"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func (s *server) setWorkerPodcastLibraries(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "transcription_forbidden")
	}
	var body struct {
		Global     bool     `json:"global"`
		LibraryIDs []string `json:"library_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Global && len(body.LibraryIDs) > 0 || !body.Global && body.LibraryIDs == nil {
		return failure(422, "invalid_request")
	}
	ctx, node := r.Context(), r.PathValue("worker_id")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var valid bool
	err = tx.QueryRow(ctx, `SELECT NOT EXISTS (SELECT FROM unnest($2::text[]) t(id)
 WHERE NOT EXISTS (SELECT FROM podcast_libraries l WHERE l.id=t.id))
 FROM transcription_workers WHERE id=$1 AND revoked_at IS NULL FOR UPDATE`, node, body.LibraryIDs).Scan(&valid)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "worker_not_found")
	}
	if err != nil {
		return err
	}
	if !valid {
		return failure(404, "podcast_library_not_found")
	}
	// Add before removing to keep shared shows indexed while changing grants.
	if _, err = tx.Exec(ctx, `INSERT INTO worker_podcast_libraries(worker_id,library_id)
 SELECT $1,unnest($2::text[]) UNION ALL SELECT $1,NULL WHERE $3 ON CONFLICT DO NOTHING`, node, body.LibraryIDs, body.Global); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `DELETE FROM worker_podcast_libraries WHERE worker_id=$1 AND
 CASE WHEN $3 THEN library_id IS NOT NULL ELSE library_id IS NULL OR library_id<>ALL($2::text[]) END`, node, body.LibraryIDs, body.Global); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.workerQueue.notify()
	writeJSON(w, 200, object{"worker_id": node, "library_ids": body.LibraryIDs, "global": body.Global})
	return nil
}

const podcastEmbeddingStampExpr = `md5(jsonb_build_array(e.show_id, coalesce(e.metadata->>'description',''), coalesce(t.status,''), coalesce(nullif(nullif(t.polished_segments_json,'null'),'[]'),t.raw_segments_json,'[]'::jsonb), coalesce(t.speaker_map_json,'{}'::jsonb))::text)`

type podcastEmbeddingRow struct {
	kind, text, speaker string
	chunk               int
	start               *float64
}

func insertPodcastEmbeddingRows(ctx context.Context, tx pgx.Tx, episode string, rows []podcastEmbeddingRow) error {
	for start := 0; start < len(rows); start += embeddingStageBatchSize {
		batch := &pgx.Batch{}
		end := min(len(rows), start+embeddingStageBatchSize)
		for _, r := range rows[start:end] {
			batch.Queue(`INSERT INTO podcast_embeddings(episode_id,kind,chunk,content,start_sec,speaker,embedding_model)
 VALUES($1,$2,$3,$4,$5,$6,$7) ON CONFLICT DO NOTHING`,
				episode, r.kind, r.chunk, r.text, r.start, nullIfEmpty(r.speaker), embeddingModel)
		}
		if err := tx.SendBatch(ctx, batch).Close(); err != nil {
			return err
		}
	}
	return nil
}

func podcastEpisodeMatches(ctx context.Context, tx pgx.Tx, episode, stamp, node string) (bool, error) {
	var ok bool
	err := tx.QueryRow(ctx, `SELECT EXISTS(
 SELECT FROM podcast_episodes e
 LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id AND t.status='ready'
 WHERE e.id=$1 AND `+podcastEmbeddingStampExpr+`=$2
 AND EXISTS (SELECT FROM podcast_embedding_access a WHERE a.show_id=e.show_id AND a.worker_id=$3))`,
		episode, stamp, node).Scan(&ok)
	return ok, err
}

func (s *server) stageNextEmbeddingPodcast(ctx context.Context, node string) (bool, error) {
	var episode, notes, stamp string
	var segments []object
	var aliases map[string]string
	err := s.db.QueryRow(ctx, `SELECT e.id, coalesce(e.metadata->>'description',''),
 coalesce(nullif(nullif(t.polished_segments_json,'null'),'[]'),t.raw_segments_json),t.speaker_map_json,`+podcastEmbeddingStampExpr+`
 FROM podcast_episodes e LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id AND t.status='ready'
 WHERE e.embedding_dirty AND (coalesce(e.metadata->>'description','')<>'' OR t.episode_id IS NOT NULL)
 AND EXISTS (SELECT FROM podcast_embedding_access a WHERE a.show_id=e.show_id AND a.worker_id=$1)
 ORDER BY e.show_id,e.id LIMIT 1`, node).Scan(&episode, &notes, &segments, &aliases, &stamp)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	parts := podcastPassages(notes, segments, aliases)
	chunks := map[string]int{}
	rows := make([]podcastEmbeddingRow, 0, len(parts))
	for _, part := range parts {
		rows = append(rows, podcastEmbeddingRow{
			kind: part.kind, text: part.text, speaker: part.speaker,
			chunk: chunks[part.kind], start: part.start,
		})
		chunks[part.kind]++
	}
	tailStart := 0
	if len(rows) > embeddingStageBatchSize {
		rem := len(rows) % embeddingStageBatchSize
		if rem == 0 {
			rem = embeddingStageBatchSize
		}
		tailStart = len(rows) - rem
		for start := 0; start < tailStart; start += embeddingStageBatchSize {
			tx, err := s.db.Begin(ctx)
			if err != nil {
				return false, err
			}
			ok, err := podcastEpisodeMatches(ctx, tx, episode, stamp, node)
			if err != nil {
				tx.Rollback(ctx)
				return false, err
			}
			if !ok {
				tx.Rollback(ctx)
				return true, nil
			}
			if err = insertPodcastEmbeddingRows(ctx, tx, episode, rows[start:start+embeddingStageBatchSize]); err != nil {
				tx.Rollback(ctx)
				return false, err
			}
			if err = tx.Commit(ctx); err != nil {
				return false, err
			}
		}
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer tx.Rollback(ctx)
	var locked string
	err = tx.QueryRow(ctx, `SELECT id FROM podcast_episodes WHERE id=$1 AND embedding_dirty FOR UPDATE SKIP LOCKED`, episode).Scan(&locked)
	if errors.Is(err, pgx.ErrNoRows) {
		return true, nil
	}
	if err != nil {
		return false, err
	}
	ok, err := podcastEpisodeMatches(ctx, tx, episode, stamp, node)
	if err != nil || !ok {
		return ok || err == nil, err
	}
	if err = insertPodcastEmbeddingRows(ctx, tx, episode, rows[tailStart:]); err != nil {
		return false, err
	}
	if _, err = tx.Exec(ctx, "UPDATE podcast_episodes SET embedding_dirty=false WHERE id=$1", episode); err != nil {
		return false, err
	}
	if err = tx.Commit(ctx); err != nil {
		return false, err
	}
	return true, nil
}

func queuePendingPodcastDocuments(ctx context.Context, tx pgx.Tx, node string) (bool, error) {
	var episode, library string
	var ids []string
	err := tx.QueryRow(ctx, `WITH batch AS (
 SELECT d.id,d.episode_id,a.library_id FROM podcast_embeddings d JOIN podcast_episodes e ON e.id=d.episode_id
 JOIN LATERAL (SELECT library_id FROM podcast_embedding_access WHERE worker_id=$1 AND show_id=e.show_id
 ORDER BY library_id LIMIT 1) a ON true
 WHERE d.embedding IS NULL AND d.job_id IS NULL
 ORDER BY d.episode_id,d.chunk LIMIT 16 FOR UPDATE OF d SKIP LOCKED)
 SELECT episode_id,library_id,array_agg(id) FROM batch GROUP BY episode_id,library_id ORDER BY episode_id LIMIT 1`, node).Scan(&episode, &library, &ids)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	id := newID("cj_")
	// The audio queue reserves compute_jobs.episode_id for one active transcription.
	opts := embeddingRequest{Purpose: "document", Kind: "podcast", Episode: episode, Library: library, Count: len(ids)}
	if _, err = tx.Exec(ctx, `INSERT INTO compute_jobs(id,job_type,extract_voiceprints,extra_options_json)
 VALUES($1,'text_embed',false,$2)`, id, opts); err != nil {
		return false, err
	}
	if _, err = tx.Exec(ctx, `UPDATE podcast_embeddings SET job_id=$1 WHERE id=ANY($2)`, id, ids); err != nil {
		return false, err
	}
	return true, nil
}

type podcastPassage struct {
	kind, text, speaker string
	start               *float64
}

// The excerpt and playback position refer to the first utterance in a
// window. Never merge across a change of speaker.
func podcastPassages(notes string, segments []object, aliases map[string]string) []podcastPassage {
	const maxChars = 768
	var parts []podcastPassage
	add := func(kind, text, speaker string, start *float64) {
		chars := []rune(text)
		for len(chars) > 0 {
			n := min(maxChars, len(chars))
			if part := strings.TrimSpace(string(chars[:n])); part != "" {
				parts = append(parts, podcastPassage{kind, part, speaker, start})
			}
			chars = chars[n:]
		}
	}
	add("notes", bookDescription(notes), "", nil)
	for _, seg := range segments {
		start, ok := seg["start"].(float64)
		text := strings.TrimSpace(stringField(seg, "text"))
		if !ok || text == "" {
			continue
		}
		speaker := reviewedSpeaker(seg, aliases)
		if len(parts) > 0 {
			last := &parts[len(parts)-1]
			if last.start != nil && last.speaker == speaker && start-*last.start < 45 && utf8.RuneCountInString(last.text)+1+utf8.RuneCountInString(text) <= maxChars {
				last.text += " " + text
				continue
			}
		}
		add("transcript", text, speaker, &start)
	}
	return parts
}

// One match per episode, preferring the first precise timestamp over show notes.
const archivePodcasts = `
 WITH matched AS (
   SELECT DISTINCT ON (source_id) source_id,body AS speech,location AS seg
   FROM archive_search_live WHERE source_kind='podcast'
     AND lower(body) LIKE lower($4) AND strpos(lower(body),lower($2))>0
   ORDER BY source_id,ordinal
 )
 SELECT jsonb_strip_nulls(jsonb_build_object('kind','podcast','match_kind','exact','podcast_id',p.id,'podcast_title',left(p.title,200),
   'episode_id',e.id,'episode_title',left(coalesce(e.metadata->>'title',''),200),'start_sec',seg->'start',
   'snippet',substr(body,greatest(1,strpos(lower(body),lower($2))-20),240))),seg,t.speaker_map_json
 FROM podcast_displayed_access a JOIN podcast_shows p ON p.id=a.show_id JOIN podcast_episodes e ON e.show_id=p.id
 LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id AND t.status='ready'
 LEFT JOIN matched ON matched.source_id=t.episode_id
 CROSS JOIN LATERAL (SELECT regexp_replace(e.metadata->>'description','<[^>]+>','','g') AS notes) plain
 CROSS JOIN LATERAL (SELECT coalesce(speech,
   CASE WHEN strpos(lower(notes),lower($2))>0 THEN notes
        WHEN strpos(lower(e.metadata->>'title'),lower($2))>0 THEN e.metadata->>'title' END) AS body) excerpt
 WHERE a.user_id=$1 AND body IS NOT NULL
 ORDER BY e.published_at DESC,e.id LIMIT $3`

func (s *server) podcastQuerySource(ctx context.Context, userID string) (string, error) {
	var library string
	err := s.db.QueryRow(ctx, `SELECT a.library_id FROM podcast_embedding_access a
 JOIN podcast_library_members g USING(library_id) JOIN transcription_workers w ON w.id=a.worker_id
 JOIN podcast_episodes e ON e.show_id=a.show_id JOIN podcast_embeddings d ON d.episode_id=e.id
 WHERE g.user_id=$1 AND g.displayed AND d.embedding_model=$2 AND d.embedding IS NOT NULL
 AND w.protocol_version=1 AND w.last_seen_at>=now()-interval '120 seconds'
 AND w.capabilities_json @> $3::jsonb LIMIT 1`, userID, embeddingModel, encoderCapability).Scan(&library)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", nil
	}
	return library, err
}

func (s *server) podcastContentMatches(ctx context.Context, userID, query, vector string, limit int) ([]object, error) {
	candidates := limit
	if vector != "" {
		candidates = 50
	}
	rows, err := s.db.Query(ctx, archivePodcasts, userID, query, candidates, catalogLikePattern(query))
	if err != nil {
		return nil, err
	}
	exact, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (object, error) {
		var hit, seg object
		var aliases map[string]string
		if err := row.Scan(&hit, &seg, &aliases); err != nil {
			return nil, err
		}
		if seg == nil {
			hit["snippet"] = html.UnescapeString(hit["snippet"].(string))
		} else if speaker := reviewedSpeaker(seg, aliases); speaker != "" {
			hit["speaker"] = trimText(speaker, 80)
		}
		return hit, nil
	})
	if err != nil || vector == "" {
		return exact, err
	}
	const source = `SELECT p.id AS podcast_id,p.title,e.id AS episode_id,e.metadata,d.start_sec,d.speaker,d.content,d.embedding
 FROM podcast_embeddings d JOIN podcast_episodes e ON e.id=d.episode_id JOIN podcast_shows p ON p.id=e.show_id
 WHERE d.embedding_model=$2 AND d.embedding IS NOT NULL
 AND EXISTS (SELECT FROM podcast_embedding_access access JOIN podcast_library_members g USING(library_id)
     WHERE access.show_id=e.show_id AND g.user_id=$1 AND g.displayed)`
	rows, err = s.db.Query(ctx, rankedEmbeddings(source, false)+`
 SELECT jsonb_strip_nulls(jsonb_build_object('kind','podcast','match_kind','semantic',
  'podcast_id',podcast_id,'podcast_title',left(title,200),'episode_id',episode_id,
  'episode_title',left(coalesce(metadata->>'title',''),200),'start_sec',start_sec,
  'speaker',left(speaker,80),'snippet',left(content,240)))
 FROM ranked WHERE distance<1 ORDER BY distance`, userID, embeddingModel, vector)
	if err != nil {
		return nil, err
	}
	semantic, err := pgx.CollectRows(rows, pgx.RowTo[object])
	if err != nil {
		return nil, err
	}
	hits := fuseBookMatches(exact, semantic, func(hit object) string { return hit["episode_id"].(string) })
	return hits[:min(len(hits), limit)], nil
}

func (s *server) searchPodcastContent(w http.ResponseWriter, r *http.Request, u user) error {
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	if q == "" || utf8.RuneCountInString(q) > 200 || strings.ContainsRune(q, 0) {
		return failure(422, "invalid_query")
	}
	limit, err := directoryLimit(r)
	if err != nil {
		return err
	}
	var vector string
	switch r.URL.Query().Get("mode") {
	case "keyword":
	case "", "hybrid":
		_, vector, err = s.archiveVectors(r.Context(), u, q, map[string]bool{"podcast": true})
		if err != nil {
			return err
		}
	default:
		return failure(422, "invalid_mode")
	}
	hits, err := s.podcastContentMatches(r.Context(), u.ID, q, vector, limit)
	if err != nil {
		return err
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, 200, object{"items": hits, "semantic_available": vector != ""})
	return nil
}
