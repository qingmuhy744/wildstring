package main

import (
	"encoding/json"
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

func (s *server) computeBatches(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "compute_forbidden")
	}
	podcastID := strings.TrimSpace(r.URL.Query().Get("podcast_id"))
	if podcastID == "" {
		writeJSON(w, http.StatusUnprocessableEntity, object{
			"detail": []object{{
				"type":  "missing",
				"loc":   []string{"query", "podcast_id"},
				"msg":   "Field required",
				"input": nil,
			}},
		})
		return nil
	}
	rows, err := s.db.Query(r.Context(), `SELECT b.id, b.podcast_id, ps.title, b.paused, b.skipped, b.created_at,
		count(j.id) AS total_jobs,
		count(j.id) FILTER (WHERE j.status='queued') AS queued,
		count(j.id) FILTER (WHERE j.status='running') AS running,
		count(j.id) FILTER (WHERE j.status='completed') AS completed,
		count(j.id) FILTER (WHERE j.status='failed') AS failed,
		count(j.id) FILTER (WHERE j.status='cancelled') AS cancelled
		FROM compute_batches b
		JOIN podcast_shows ps ON ps.id=b.podcast_id
		LEFT JOIN compute_jobs j ON j.batch_id=b.id
		WHERE ($1='' OR b.podcast_id=$1)
		GROUP BY b.id, ps.title
		ORDER BY b.created_at DESC LIMIT 100`, podcastID)
	if err != nil {
		return err
	}
	defer rows.Close()

	items := []object{}
	for rows.Next() {
		var id, pid, title string
		var paused bool
		var skipped int
		var createdAt time.Time
		var total, queued, running, completed, failed, cancelled int64
		if err := rows.Scan(&id, &pid, &title, &paused, &skipped, &createdAt, &total, &queued, &running, &completed, &failed, &cancelled); err != nil {
			return err
		}
		items = append(items, object{
			"id":            id,
			"podcast_id":    pid,
			"podcast_title": title,
			"paused":        paused,
			"skipped":       skipped,
			"created_at":    createdAt.UTC().Format(time.RFC3339),
			"counts": object{
				"total":     total,
				"queued":    queued,
				"running":   running,
				"completed": completed,
				"failed":    failed,
				"cancelled": cancelled,
			},
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"batches": items})
	return nil
}

func (s *server) computeBatch(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "compute_forbidden")
	}
	batchID := r.PathValue("batch_id")
	var id, pid, title string
	var paused bool
	var skipped int
	var createdAt time.Time
	err := s.db.QueryRow(r.Context(), `SELECT b.id, b.podcast_id, ps.title, b.paused, b.skipped, b.created_at
		FROM compute_batches b JOIN podcast_shows ps ON ps.id=b.podcast_id WHERE b.id=$1`, batchID).
		Scan(&id, &pid, &title, &paused, &skipped, &createdAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "batch_not_found")
	}
	if err != nil {
		return err
	}

	rows, err := s.db.Query(r.Context(), `SELECT id, episode_id, status, stage, progress_chunk, total_chunks,
		worker_name, error_code, retryable, version, created_at, updated_at
		FROM compute_jobs WHERE batch_id=$1 ORDER BY created_at, id`, batchID)
	if err != nil {
		return err
	}
	defer rows.Close()
	jobs := []object{}
	for rows.Next() {
		var jid, status, stage string
		var epID, workerName, errCode *string
		var prog, total, ver int
		var retryable bool
		var cAt, uAt time.Time
		if err := rows.Scan(&jid, &epID, &status, &stage, &prog, &total, &workerName, &errCode, &retryable, &ver, &cAt, &uAt); err != nil {
			return err
		}
		jobs = append(jobs, object{
			"id":             jid,
			"episode_id":     epID,
			"status":         status,
			"stage":          stage,
			"progress_chunk": prog,
			"total_chunks":   total,
			"worker_name":    workerName,
			"error_code":     errCode,
			"retryable":      retryable,
			"version":        ver,
			"created_at":     cAt.UTC().Format(time.RFC3339),
			"updated_at":     uAt.UTC().Format(time.RFC3339),
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"id":            id,
		"podcast_id":    pid,
		"podcast_title": title,
		"paused":        paused,
		"skipped":       skipped,
		"created_at":    createdAt.UTC().Format(time.RFC3339),
		"jobs":          jobs,
	})
	return nil
}

func (s *server) computeBatchAction(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "compute_forbidden")
	}
	batchID := r.PathValue("batch_id")
	var body struct {
		Action string `json:"action"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	switch body.Action {
	case "pause":
		tag, err := s.db.Exec(ctx, `UPDATE compute_batches SET paused=true WHERE id=$1`, batchID)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(http.StatusNotFound, "batch_not_found")
		}
	case "resume":
		tag, err := s.db.Exec(ctx, `UPDATE compute_batches SET paused=false WHERE id=$1`, batchID)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(http.StatusNotFound, "batch_not_found")
		}
	case "cancel":
		tx, err := s.db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		tag, err := tx.Exec(ctx, `UPDATE compute_batches SET paused=true WHERE id=$1`, batchID)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(http.StatusNotFound, "batch_not_found")
		}
		if _, err := tx.Exec(ctx, `UPDATE compute_jobs SET status='cancelled', stage='cancelled',
			version=version+1, updated_at=now(), completed_at=now()
			WHERE batch_id=$1 AND status IN ('queued','running')`, batchID); err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
	case "retry_failed":
		_, err := s.db.Exec(ctx, `UPDATE compute_jobs SET status='queued', stage='queued',
			worker_id=NULL, worker_name=NULL, error_code=NULL, error_detail=NULL,
			retry_at=NULL, version=version+1, updated_at=now(), completed_at=NULL
			WHERE batch_id=$1 AND status='failed' AND retryable=true`, batchID)
		if err != nil {
			return err
		}
	default:
		return failure(http.StatusUnprocessableEntity, "invalid_batch_action")
	}
	writeJSON(w, http.StatusOK, object{"ok": true, "batch_id": batchID, "action": body.Action})
	return nil
}

func (s *server) computeJob(w http.ResponseWriter, r *http.Request, u user) error {
	jobID := r.PathValue("job_id")
	var id, jobType, status, stage, mode string
	var version, prog, total int
	var elapsed float64
	var retryable bool
	var workerName, errCode, trackID, episodeID, bookID, batchID, targetWorker, reqBy *string
	var chapterIndex, switchChunk *int
	var createdAt time.Time
	var startedAt, completedAt, retryAt, leaseExpiresAt *time.Time
	var metricsRaw []byte

	err := s.db.QueryRow(r.Context(), `SELECT id, version, status, job_type, worker_name, stage,
		progress_chunk, total_chunks, elapsed_sec, error_code, retryable,
		created_at, started_at, completed_at, track_id, episode_id, book_id, chapter_index,
		batch_id, target_worker, switch_chunk, requested_by_user_id, mode, retry_at, lease_expires_at,
		metrics_json
		FROM compute_jobs WHERE id=$1`, jobID).Scan(
		&id, &version, &status, &jobType, &workerName, &stage,
		&prog, &total, &elapsed, &errCode, &retryable,
		&createdAt, &startedAt, &completedAt, &trackID, &episodeID, &bookID, &chapterIndex,
		&batchID, &targetWorker, &switchChunk, &reqBy, &mode, &retryAt, &leaseExpiresAt,
		&metricsRaw,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "job_not_found")
	}
	if err != nil {
		return err
	}
	if !managesPodcasts(u) && (reqBy == nil || *reqBy != u.ID) {
		return failure(http.StatusForbidden, "compute_forbidden")
	}

	var stageSeconds any
	if len(metricsRaw) > 0 {
		var m object
		if json.Unmarshal(metricsRaw, &m) == nil {
			stageSeconds = m["stage_seconds"]
		}
	}
	fmtTime := func(t *time.Time) any {
		if t == nil {
			return nil
		}
		return t.UTC().Format(time.RFC3339)
	}
	writeJSON(w, http.StatusOK, object{
		"id":                   id,
		"version":              version,
		"status":               status,
		"job_type":             jobType,
		"worker_name":          workerName,
		"stage":                stage,
		"progress_chunk":       prog,
		"total_chunks":         total,
		"elapsed_sec":          elapsed,
		"error_code":           errCode,
		"retryable":            retryable,
		"created_at":           createdAt.UTC().Format(time.RFC3339),
		"started_at":           fmtTime(startedAt),
		"completed_at":         fmtTime(completedAt),
		"track_id":             trackID,
		"episode_id":           episodeID,
		"book_id":              bookID,
		"chapter_index":        chapterIndex,
		"batch_id":             batchID,
		"target_worker":        targetWorker,
		"switch_chunk":         switchChunk,
		"requested_by_user_id": reqBy,
		"mode":                 mode,
		"retry_at":             fmtTime(retryAt),
		"lease_expires_at":     fmtTime(leaseExpiresAt),
		"stage_seconds":        stageSeconds,
	})
	return nil
}

func (s *server) computeCancelJob(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "compute_forbidden")
	}
	jobID := r.PathValue("job_id")
	var status string
	err := s.db.QueryRow(r.Context(), `UPDATE compute_jobs
		SET status='cancelled', stage='cancelled', version=version+1, updated_at=now(), completed_at=now()
		WHERE id=$1 AND status IN ('queued','running')
		RETURNING status`, jobID).Scan(&status)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusNotFound, "job_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"id": jobID, "status": status})
	return nil
}

func (s *server) computeRescheduleJob(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "compute_forbidden")
	}
	jobID := r.PathValue("job_id")
	var body struct {
		Mode     string  `json:"mode"`
		WorkerID *string `json:"worker_id"`
		Version  int     `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Mode != "after_episode" && body.Mode != "after_chunk" && body.Mode != "dedicated" {
		return failure(http.StatusUnprocessableEntity, "invalid_schedule_mode")
	}
	if body.Version < 1 {
		return failure(http.StatusUnprocessableEntity, "invalid_job_version")
	}
	var target *string
	if body.Mode == "dedicated" {
		if body.WorkerID == nil || strings.TrimSpace(*body.WorkerID) == "" {
			return failure(http.StatusUnprocessableEntity, "worker_required")
		}
		target = body.WorkerID
	}
	var newVersion int
	err := s.db.QueryRow(r.Context(), `UPDATE compute_jobs
		SET mode=$2, target_worker=$3, version=version+1, updated_at=now()
		WHERE id=$1 AND status='queued' AND version=$4
		RETURNING version`, jobID, body.Mode, target, body.Version).Scan(&newVersion)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(http.StatusConflict, "job_schedule_conflict")
	}
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"id": jobID, "mode": body.Mode, "target_worker": target, "version": newVersion})
	return nil
}
