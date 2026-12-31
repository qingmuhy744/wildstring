package main

import (
	"errors"
	"net/http"
	"strconv"

	"github.com/jackc/pgx/v5"
)

func (s *server) previewTranscriptionBatch(w http.ResponseWriter, r *http.Request, u user) error {
	return s.transcriptionBatch(w, r, u, true)
}
func (s *server) createTranscriptionBatch(w http.ResponseWriter, r *http.Request, u user) error {
	return s.transcriptionBatch(w, r, u, false)
}
func (s *server) transcriptionBatch(w http.ResponseWriter, r *http.Request, u user, preview bool) error {
	var body struct {
		IDs      []string `json:"episode_ids"`
		Mode     string   `json:"content_mode"`
		Hotwords []string `json:"hotwords"`
	}
	body.Mode = "podcast"
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.IDs) == 0 {
		return failure(422, "episode_ids_required")
	}
	if body.Mode != "podcast" && body.Mode != "audiobook" && body.Mode != "pingshu" {
		return failure(422, "invalid_content_mode")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	pid := r.PathValue("podcast_id")
	if err := s.podcastRole(r, u, pid, true); err != nil {
		return err
	}
	var available []string
	var missing, unknown, ready, busy, configured, online int
	var duration float64
	err = tx.QueryRow(ctx, `WITH selected AS (SELECT id,min(ord) AS ord FROM unnest($1::text[]) WITH ORDINALITY a(id,ord) GROUP BY id),
 states AS (SELECT s.id,s.ord,coalesce((e.metadata->>'duration_seconds')::float8,0) AS seconds,
 CASE WHEN e.id IS NULL THEN 'missing' WHEN t.status='ready' THEN 'ready' WHEN EXISTS (SELECT 1 FROM compute_jobs j WHERE j.episode_id=e.id AND j.status IN ('queued','running')) THEN 'busy' ELSE 'available' END AS state
 FROM selected s LEFT JOIN podcast_episodes e ON e.id=s.id AND e.show_id=$2 LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id)
 SELECT coalesce(array_agg(id ORDER BY ord) FILTER(WHERE state='available'),'{}'),count(*) FILTER(WHERE state='missing'),
 count(*) FILTER(WHERE state='available' AND seconds=0),count(*) FILTER(WHERE state='ready'),count(*) FILTER(WHERE state='busy'),
 coalesce(sum(seconds) FILTER(WHERE state='available'),0) FROM states`, body.IDs, pid).Scan(&available, &missing, &unknown, &ready, &busy, &duration)
	if err != nil {
		return err
	}
	if missing > 0 {
		return failure(404, "episode_not_found")
	}
	err = tx.QueryRow(ctx, `SELECT count(*),count(*) FILTER(WHERE last_seen_at>=now()-interval '120 seconds') FROM transcription_workers
 WHERE revoked_at IS NULL AND protocol_version=1 AND (last_seen_at IS NULL OR capabilities_json->'job_types' ? 'transcribe')`).Scan(&configured, &online)
	if err != nil {
		return err
	}
	if preview {
		writeJSON(w, 200, object{"episode_ids": available, "duration_seconds": duration, "unknown": unknown, "ready": ready, "busy": busy, "transcription_available": configured > 0, "transcription_online": online > 0})
		return nil
	}
	if configured == 0 {
		return failure(409, "transcription_worker_required")
	}
	batch := ""
	queued := 0
	if len(available) > 0 {
		batch = newID("cb_")
		if _, err = tx.Exec(ctx, `INSERT INTO compute_batches(id,podcast_id,created_by,skipped) VALUES($1,$2,$3,$4)`, batch, pid, u.ID, ready+busy); err != nil {
			return err
		}
		words, err := podcastGlossaries(ctx, tx, available, body.Hotwords)
		if err != nil {
			return err
		}
		tag, err := tx.Exec(ctx, `INSERT INTO compute_jobs(id,episode_id,requested_by_user_id,batch_id,extra_options_json,hotwords_json,created_at)
 SELECT 'cj_'||gen_random_uuid(),ep,$2,$3,$4,$5::jsonb->ep,now()+ord*interval '1 microsecond' FROM unnest($1::text[]) WITH ORDINALITY AS ids(ep,ord) ON CONFLICT DO NOTHING`, available, u.ID, batch, object{"content_mode": body.Mode}, words)
		if err != nil {
			return err
		}
		queued = int(tag.RowsAffected())
		if queued != len(available) {
			if _, err = tx.Exec(ctx, `UPDATE compute_batches SET skipped=skipped+$2 WHERE id=$1`, batch, len(available)-queued); err != nil {
				return err
			}
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if queued > 0 {
		s.workerQueue.notify()
		s.publishTranscription(ctx, "", batch)
	}
	writeJSON(w, 200, object{"queued": queued, "skipped": ready + busy + len(available) - queued, "batch_id": nullIfEmpty(batch)})
	return nil
}

const computeSummary = `SELECT to_jsonb(b)||to_jsonb(n)||jsonb_build_object('eta_seconds', CASE WHEN n.remaining_seconds>0 AND n.unknown=0 AND NOT b.paused AND stats.samples>=3 THEN round(n.remaining_seconds*stats.elapsed/stats.audio) END)
 FROM compute_batches b CROSS JOIN LATERAL (
 WITH tasks AS (SELECT j.status,j.completed_at,extract(epoch FROM j.completed_at-j.started_at) elapsed,coalesce((e.metadata->>'duration_seconds')::float8,0) seconds FROM compute_jobs j JOIN podcast_episodes e ON e.id=j.episode_id WHERE j.batch_id=b.id)
 SELECT count(*)+b.skipped AS total,count(*) FILTER(WHERE status='queued') AS queued,count(*) FILTER(WHERE status='running') AS running,
 count(*) FILTER(WHERE status='failed') AS failed,count(*) FILTER(WHERE status='completed') AS completed,count(*) FILTER(WHERE status='cancelled') AS cancelled,
 coalesce(sum(seconds) FILTER(WHERE status IN ('queued','running')),0) AS remaining_seconds,count(*) FILTER(WHERE status IN ('queued','running') AND seconds=0) AS unknown,
 round(coalesce(sum(elapsed) FILTER(WHERE status='completed'),0)) AS compute_seconds FROM tasks) n
 CROSS JOIN LATERAL (SELECT count(*) AS samples,sum(audio) AS audio,sum(elapsed) AS elapsed FROM
 (SELECT (e.metadata->>'duration_seconds')::float8 AS audio,extract(epoch FROM j.completed_at-j.started_at) AS elapsed FROM compute_jobs j JOIN podcast_episodes e ON e.id=j.episode_id
 WHERE j.batch_id=b.id AND j.status='completed' AND (e.metadata->>'duration_seconds')::float8>0 AND j.completed_at>j.started_at ORDER BY j.completed_at DESC LIMIT 20) recent) stats`

func (s *server) computeBatches(w http.ResponseWriter, r *http.Request, u user) error {
	pid := r.URL.Query().Get("podcast_id")
	if pid == "" {
		writeJSON(w, http.StatusUnprocessableEntity, object{"detail": []object{{
			"type": "missing", "loc": []string{"query", "podcast_id"}, "msg": "Field required", "input": nil,
		}}})
		return nil
	}
	if err := s.podcastRole(r, u, pid, true); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), computeSummary+" WHERE b.podcast_id=$1 ORDER BY b.created_at DESC LIMIT 20", pid)
	if err != nil {
		return err
	}
	items, err := pgx.CollectRows(rows, pgx.RowTo[object])
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"batches": items})
	return nil
}
func (s *server) computeBatch(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("batch_id")
	if err := s.requireBatchAccess(r, u, id); err != nil {
		return err
	}
	var item object
	err := s.db.QueryRow(r.Context(), computeSummary+" WHERE b.id=$1", id).Scan(&item)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "batch_not_found")
	}
	if err != nil {
		return err
	}
	offset := 0
	if raw := r.URL.Query().Get("offset"); raw != "" {
		offset, err = strconv.Atoi(raw)
		if err != nil || offset < 0 {
			return failure(422, "invalid_offset")
		}
	}
	rows, err := s.db.Query(r.Context(), `SELECT to_jsonb(a) FROM (SELECT j.id,j.episode_id,e.metadata->>'title' AS title,j.status,j.stage,j.progress_chunk,j.total_chunks,
 CASE WHEN $3 THEN j.worker_name END AS worker_name,j.error_code,j.started_at,j.completed_at,j.prefetched FROM compute_jobs j JOIN podcast_episodes e ON e.id=j.episode_id
 WHERE j.batch_id=$1 ORDER BY j.status='running' DESC,j.status='failed' DESC,j.created_at,j.id LIMIT 50 OFFSET $2) a`, id, offset, u.Profile == "owner")
	if err != nil {
		return err
	}
	item["jobs"], err = pgx.CollectRows(rows, pgx.RowTo[object])
	if err != nil {
		return err
	}
	writeJSON(w, 200, item)
	return nil
}
func (s *server) computeBatchAction(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Action string `json:"action"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("batch_id")
	if err := s.requireBatchAccess(r, u, id); err != nil {
		return err
	}
	var err error
	switch body.Action {
	case "pause", "resume":
		_, err = s.db.Exec(r.Context(), "UPDATE compute_batches SET paused=$2 WHERE id=$1", id, body.Action == "pause")
	case "cancel_waiting":
		_, err = s.db.Exec(r.Context(), `UPDATE compute_jobs SET status='cancelled',stage='cancelled',updated_at=now(),completed_at=now(),version=version+1 WHERE batch_id=$1 AND status='queued'`, id)
	case "retry_failed":
		_, err = s.db.Exec(r.Context(), `UPDATE compute_jobs j SET status='queued',stage='queued',attempt_count=0,error_code=NULL,error_detail=NULL,worker_id=NULL,worker_name=NULL,
 progress_chunk=0,total_chunks=0,started_at=NULL,completed_at=NULL,retry_at=NULL,updated_at=now(),version=version+1
 WHERE batch_id=$1 AND status='failed' AND NOT EXISTS(SELECT 1 FROM compute_jobs n WHERE n.episode_id=j.episode_id AND n.created_at>j.created_at)`, id)
	default:
		return failure(422, "invalid_batch_action")
	}
	if err != nil {
		return err
	}
	if body.Action == "resume" || body.Action == "retry_failed" {
		s.workerQueue.notify()
	}
	return s.computeBatch(w, r, u)
}

func (s *server) requireBatchAccess(r *http.Request, u user, id string) error {
	var ok bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT FROM compute_batches b JOIN podcast_edit_access g ON g.show_id=b.podcast_id WHERE b.id=$1 AND g.user_id=$2 AND g.role='manager')`, id, u.ID).Scan(&ok); err != nil {
		return err
	}
	if !ok {
		return failure(404, "batch_not_found")
	}
	return nil
}
