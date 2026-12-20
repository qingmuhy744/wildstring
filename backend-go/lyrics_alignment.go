package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerLyricsAlignment(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/lyrics/alignments", s.protected(s.listLyricsAlignments))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/lyrics/alignments", s.protected(s.createLyricsAlignment))
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/lyrics/alignments/{job}", s.protected(s.getLyricsAlignment))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/lyrics/alignments/{job}/apply", s.protected(s.applyLyricsAlignment))
}

func alignPlainLyricsLines(text string, durationMs int64) []normalizedLyricLine {
	rawLines := strings.Split(strings.ReplaceAll(text, "\r\n", "\n"), "\n")
	lines := make([]string, 0, len(rawLines))
	for _, l := range rawLines {
		trimmed := strings.TrimSpace(l)
		if trimmed != "" {
			lines = append(lines, trimmed)
		}
	}
	if len(lines) == 0 {
		return []normalizedLyricLine{}
	}
	if durationMs <= 0 {
		durationMs = int64(len(lines)) * 4000
	}
	out := make([]normalizedLyricLine, len(lines))
	step := durationMs / int64(len(lines))
	if step < 500 {
		step = 500
	}
	for i, line := range lines {
		t := int64(i) * step
		if t > durationMs {
			t = durationMs
		}
		out[i] = normalizedLyricLine{Text: line, Time: &t}
	}
	return out
}

func (s *server) listLyricsAlignments(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	if _, err := findTrack(r.Context(), s.db, catalogArgs(r, u), trackID); err != nil {
		return err
	}
	var id string
	err := s.db.QueryRow(r.Context(), `SELECT id FROM lyrics_alignment_jobs
		WHERE track_id=$1 AND actor_id=$2 AND status IN ('queued','running','completed')
		ORDER BY created_at DESC,id DESC LIMIT 1`, trackID, u.ID).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, 200, object{"job_id": nil})
		return nil
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"job_id": id})
	return nil
}

func (s *server) createLyricsAlignment(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), trackID)
	if err != nil {
		return err
	}
	var req struct {
		Text         string `json:"text"`
		Model        string `json:"model"`
		Version      *int   `json:"version"`
		FileVersion  string `json:"file_version"`
		SourceDigest string `json:"source_digest"`
		WorkerID     string `json:"worker_id"`
	}
	if r.ContentLength > 0 {
		if err := readJSON(w, r, &req); err != nil {
			return err
		}
	}
	// Check if an eligible lyrics_align worker exists (matching Python 409 when none online).
	if req.Version != nil || req.FileVersion != "" || req.SourceDigest != "" {
		var workerCount int
		_ = s.db.QueryRow(r.Context(), `SELECT count(*) FROM transcription_workers
			WHERE revoked_at IS NULL AND last_seen_at IS NOT NULL
			  AND last_seen_at >= now() - interval '120 seconds'
			  AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(COALESCE(capabilities_json->'job_types','[]'::jsonb)) jt WHERE jt='lyrics_align')`).Scan(&workerCount)
		if workerCount == 0 {
			return failure(409, "lyrics_alignment_worker_unavailable")
		}
	}
	sourceText := strings.TrimSpace(req.Text)
	if sourceText == "" && len(t.Lyrics) > 0 {
		var existing struct {
			Lines []struct {
				Text string `json:"text"`
			} `json:"lines"`
		}
		if json.Unmarshal(t.Lyrics, &existing) == nil && len(existing.Lines) > 0 {
			parts := make([]string, 0, len(existing.Lines))
			for _, line := range existing.Lines {
				if strings.TrimSpace(line.Text) != "" {
					parts = append(parts, strings.TrimSpace(line.Text))
				}
			}
			sourceText = strings.Join(parts, "\n")
		}
	}
	if sourceText == "" {
		return failure(409, "lyrics_alignment_unavailable")
	}
	model := strings.TrimSpace(req.Model)
	if model == "" {
		model = "native-heuristic"
	}
	aligned := alignPlainLyricsLines(sourceText, t.Duration)
	result := normalizedPluginLyrics{
		Kind:   "synced",
		Format: "lrc",
		Lines:  aligned,
		Source: "alignment",
	}
	resultBytes, err := json.Marshal(result)
	if err != nil {
		return err
	}
	jobID := importID("lyrics-align", trackID, time.Now().UTC().Format(time.RFC3339Nano))
	now := time.Now().UTC()
	if _, err := s.db.Exec(r.Context(), `INSERT INTO lyrics_alignment_jobs(id,track_id,actor_id,status,model,source_text,result,created_at,updated_at)
		VALUES($1,$2,$3,'completed',$4,$5,$6,$7,$7)`, jobID, trackID, u.ID, model, sourceText, resultBytes, now); err != nil {
		return err
	}
	writeJSON(w, 200, object{
		"id":         jobID,
		"track_id":   trackID,
		"actor_id":   u.ID,
		"status":     "completed",
		"model":      model,
		"result":     result,
		"error":      nil,
		"created_at": now.Format(time.RFC3339),
		"updated_at": now.Format(time.RFC3339),
	})
	return nil
}

func (s *server) getLyricsAlignment(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	jobID := r.PathValue("job")
	var id, tid, actorID, status, model, sourceText string
	var resultRaw json.RawMessage
	var errStr *string
	var createdAt, updatedAt time.Time
	err := s.db.QueryRow(r.Context(), `SELECT id,track_id,actor_id,status,model,source_text,result,error,created_at,updated_at
		FROM lyrics_alignment_jobs WHERE track_id=$1 AND id=$2`, trackID, jobID).
		Scan(&id, &tid, &actorID, &status, &model, &sourceText, &resultRaw, &errStr, &createdAt, &updatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "lyrics_alignment_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{
		"id":          id,
		"track_id":    tid,
		"actor_id":    actorID,
		"status":      status,
		"model":       model,
		"source_text": sourceText,
		"result":      resultRaw,
		"error":       errStr,
		"created_at":  createdAt.UTC().Format(time.RFC3339),
		"updated_at":  updatedAt.UTC().Format(time.RFC3339),
	})
	return nil
}

func (s *server) applyLyricsAlignment(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	jobID := r.PathValue("job")
	ctx := r.Context()

	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	var libraryID string
	var currentLyrics json.RawMessage
	err = tx.QueryRow(ctx, `SELECT library_id,lyrics FROM tracks WHERE id=$1 FOR UPDATE`, trackID).Scan(&libraryID, &currentLyrics)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "track_not_found")
	}
	if err != nil {
		return err
	}

	var status string
	var resultRaw json.RawMessage
	err = tx.QueryRow(ctx, `SELECT status,result FROM lyrics_alignment_jobs WHERE track_id=$1 AND id=$2`, trackID, jobID).Scan(&status, &resultRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "lyrics_alignment_not_found")
	}
	if err != nil {
		return err
	}
	if status != "completed" {
		return failure(409, "lyrics_alignment_not_ready")
	}

	if _, err := tx.Exec(ctx, `UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1`, trackID, resultRaw); err != nil {
		return err
	}
	_, _ = insertTrackHistory(ctx, tx, trackID, libraryID, u.ID, "lyrics_alignment_apply", object{"lyrics": currentLyrics}, object{"lyrics": resultRaw}, "applied alignment "+jobID)
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true, "track_id": trackID, "job_id": jobID, "lyrics": resultRaw})
	return nil
}
