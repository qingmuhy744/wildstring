package main

import (
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	computeProtocolVersion = 1
	workerOnlineWindowSec  = 120
)

func (s *server) computeWorkers(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	trackID := strings.TrimSpace(r.URL.Query().Get("track_id"))
	if trackID == "" {
		writeJSON(w, http.StatusUnprocessableEntity, object{
			"detail": []object{{
				"type":  "missing",
				"loc":   []string{"query", "track_id"},
				"msg":   "Field required",
				"input": nil,
			}},
		})
		return nil
	}
	var libID string
	err := s.db.QueryRow(r.Context(), `SELECT t.library_id FROM tracks t
		JOIN libraries l ON l.id=t.library_id
		WHERE `+allowedLibrary+` AND NOT t.trashed AND t.id=$3`, u.ID, u.Profile, trackID).Scan(&libID)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "track_not_found")
	}
	if err != nil {
		return err
	}
	cutoff := time.Now().UTC().Add(-workerOnlineWindowSec * time.Second)
	rows, err := s.db.Query(r.Context(), `SELECT w.id, w.name, (w.last_seen_at IS NOT NULL AND w.last_seen_at >= $1) AS online,
		COALESCE((w.capabilities_json->>'after_chunk')::boolean, false) AS after_chunk
		FROM transcription_workers w
		JOIN worker_libraries g ON g.worker_id=w.id
		JOIN users owner ON owner.id=w.owner_user_id
		WHERE g.library_id=$2 AND w.revoked_at IS NULL AND w.protocol_version=$3
		  AND owner.enabled=true AND owner.profile='owner'
		  AND EXISTS (
			SELECT 1 FROM jsonb_array_elements_text(COALESCE(w.capabilities_json->'job_types','[]'::jsonb)) jt
			WHERE jt='lyrics_align'
		  )
		ORDER BY w.name`, cutoff, libID, computeProtocolVersion)
	if err != nil {
		return err
	}
	defer rows.Close()

	items := []object{}
	for rows.Next() {
		var id, name string
		var online, afterChunk bool
		if err := rows.Scan(&id, &name, &online, &afterChunk); err != nil {
			return err
		}
		items = append(items, object{
			"id":          id,
			"name":        name,
			"online":      online,
			"after_chunk": afterChunk,
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"workers": items})
	return nil
}

func (s *server) computeAccess(r *http.Request, u user) (string, error) {
	ctx := r.Context()
	var track, book, episode, actor string
	err := s.db.QueryRow(ctx, `SELECT coalesce(track_id,''),coalesce(book_id,''),coalesce(episode_id,''),coalesce(requested_by_user_id,'') FROM compute_jobs WHERE id=$1`, r.PathValue("job_id")).Scan(&track, &book, &episode, &actor)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", failure(404, "job_not_found")
	}
	if err != nil {
		return "", err
	}
	if track != "" {
		if err := musicEditor(u); err != nil {
			return "", err
		}
		if actor != u.ID {
			return "", failure(404, "job_not_found")
		}
		t, err := findTrack(ctx, s.db, catalogArgs(r, u), track)
		return t.LibraryID, err
	}
	if book != "" {
		if u.Profile == "listener" {
			return "", failure(403, "books_write_forbidden")
		}
		var library string
		if err := s.db.QueryRow(ctx, "SELECT library_id FROM books WHERE id=$1", book).Scan(&library); err != nil {
			return "", err
		}
		return "", s.allowedBookLibrary(r, u, library)
	}
	if !managesPodcasts(u) {
		return "", failure(403, "transcription_forbidden")
	}
	return "", requireEpisode(r, s.db, u, episode)
}
func (s *server) computeJob(w http.ResponseWriter, r *http.Request, u user) error {
	library, err := s.computeAccess(r, u)
	if err != nil {
		return err
	}
	ctx := r.Context()
	id := r.PathValue("job_id")
	if _, err = s.db.Exec(ctx, reclaimLeases+" AND id=$2", maxTranscriptionAttempts, id); err != nil {
		return err
	}
	var state object
	err = s.db.QueryRow(ctx, `SELECT to_jsonb(data) FROM (
 SELECT j.id,j.version,j.status,j.job_type,j.worker_name,j.stage,j.progress_chunk,j.total_chunks,j.elapsed_sec,j.error_code,j.retryable,j.created_at,j.started_at,j.completed_at,
 j.track_id,j.episode_id,j.book_id,j.chapter_index,j.batch_id,j.target_worker,j.switch_chunk,
 CASE WHEN j.track_id IS NOT NULL THEN j.mode END AS requested_mode,CASE WHEN j.track_id IS NOT NULL THEN j.mode END AS effective_mode,
 CASE WHEN j.status='queued' THEN CASE WHEN j.retry_at>now() THEN 'retry_backoff' WHEN b.paused THEN 'paused' ELSE 'queued' END END AS waiting_reason,
 CASE WHEN j.retry_at>now() THEN j.retry_at END AS estimated_start_at,coalesce(j.metrics_json->'stage_seconds','{}') AS stage_seconds
 FROM compute_jobs j LEFT JOIN compute_batches b ON j.batch_id=b.id WHERE j.id=$1) data`, id).Scan(&state)
	if err != nil {
		return err
	}
	if library != "" && state["waiting_reason"] == "queued" {
		var available, busy int
		var eta *time.Time
		err = s.db.QueryRow(ctx, `SELECT count(distinct w.id),count(distinct j.worker_id),
 min(j.chunk_finished_at+(j.chunk_finished_at-j.started_at)/nullif(j.progress_chunk,0)*(CASE WHEN $3='after_chunk' THEN 1 ELSE j.total_chunks-j.progress_chunk END))
 FILTER(WHERE j.stage='transcribing' AND j.progress_chunk>=2 AND j.progress_chunk<j.total_chunks)
 FROM transcription_workers w JOIN worker_libraries g ON g.worker_id=w.id JOIN users actor ON actor.id=w.owner_user_id
 LEFT JOIN compute_jobs j ON j.worker_id=w.id AND j.status='running' AND j.episode_id IS NOT NULL AND NOT j.prefetched AND j.lease_expires_at>now()
 WHERE g.library_id=$1 AND w.revoked_at IS NULL AND w.protocol_version=1 AND w.last_seen_at>=now()-interval '120 seconds' AND actor.enabled AND actor.profile='owner'
 AND w.capabilities_json->'job_types' ? 'lyrics_align' AND ($2::text IS NULL OR w.id=$2) AND ($3!='after_chunk' OR (w.capabilities_json->>'after_chunk')::boolean)`,
			library, state["target_worker"], state["effective_mode"]).Scan(&available, &busy, &eta)
		if err != nil {
			return err
		}
		if available == 0 {
			state["waiting_reason"] = "worker_offline"
		} else if available == busy {
			state["waiting_reason"] = "after_episode"
			if state["effective_mode"] == "after_chunk" {
				state["waiting_reason"] = "after_chunk"
			}
			if eta != nil && eta.After(time.Now()) {
				state["estimated_start_at"] = eta
			}
		}
	}
	writeJSON(w, 200, state)
	return nil
}
func (s *server) computeCancelJob(w http.ResponseWriter, r *http.Request, u user) error {
	if _, err := s.computeAccess(r, u); err != nil {
		return err
	}
	tag, err := s.db.Exec(r.Context(), `UPDATE compute_jobs SET status='cancelled',stage='cancelled',version=version+1,updated_at=now(),completed_at=now(),lease_expires_at=NULL WHERE id=$1 AND status IN ('queued','running')`, r.PathValue("job_id"))
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(409, "job_changed")
	}
	s.publishTranscription(r.Context(), r.PathValue("job_id"), "")
	return s.computeJob(w, r, u)
}
func (s *server) computeRescheduleJob(w http.ResponseWriter, r *http.Request, u user) error {
	library, err := s.computeAccess(r, u)
	if err != nil {
		return err
	}
	if library == "" {
		return failure(409, "job_changed")
	}
	var body struct {
		alignmentSchedule
		Version int `json:"version"`
	}
	if err = readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 {
		return failure(422, "invalid_job_version")
	}
	target, err := s.alignmentTarget(r, library, body.alignmentSchedule)
	if err != nil {
		return err
	}
	tag, err := s.db.Exec(r.Context(), `UPDATE compute_jobs SET mode=$2,target_worker=$3,version=version+1,updated_at=now() WHERE id=$1 AND status='queued' AND version=$4`, r.PathValue("job_id"), body.Mode, target, body.Version)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(409, "job_changed")
	}
	return s.computeJob(w, r, u)
}
