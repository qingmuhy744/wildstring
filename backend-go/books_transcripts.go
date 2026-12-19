package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strconv"

	"github.com/jackc/pgx/v5"
)

func (s *server) transcribeBookAudiobook(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(http.StatusForbidden, "books_write_forbidden")
	}
	bookID := r.PathValue("book")
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}
	var body struct {
		ContentMode string `json:"content_mode"`
		Force       bool   `json:"force"`
		Chapters    []int  `json:"chapters"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Chapters) == 0 || len(body.Chapters) > 500 {
		return failure(http.StatusUnprocessableEntity, "chapters_required")
	}
	if body.ContentMode == "" {
		body.ContentMode = "audiobook"
	}
	if body.ContentMode != "podcast" && body.ContentMode != "audiobook" && body.ContentMode != "pingshu" {
		return failure(http.StatusUnprocessableEntity, "invalid_content_mode")
	}

	ctx := r.Context()
	enqueued := []object{}
	skipped := 0
	for _, chIdx := range body.Chapters {
		if chIdx < 0 {
			continue
		}
		jobID := newID("cj_")
		extraBytes, _ := json.Marshal(object{"content_mode": body.ContentMode, "force": body.Force})
		tag, err := s.db.Exec(ctx, `INSERT INTO compute_jobs
			(id, book_id, chapter_index, requested_by_user_id, job_type, status, stage, extra_options_json, created_at, updated_at)
			VALUES ($1,$2,$3,$4,'transcribe','queued','queued',$5,now(),now())
			ON CONFLICT (book_id, chapter_index) WHERE book_id IS NOT NULL AND status IN ('queued','running') DO NOTHING`,
			jobID, bookID, chIdx, u.ID, extraBytes)
		if err != nil {
			return err
		}
		if tag.RowsAffected() > 0 {
			enqueued = append(enqueued, object{"job_id": jobID, "chapter_index": chIdx, "status": "queued"})
		} else {
			skipped++
		}
	}
	writeJSON(w, http.StatusCreated, object{
		"book_id": bookID,
		"jobs":    enqueued,
		"skipped": skipped,
	})
	return nil
}

func (s *server) getBookChapterTranscript(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	chapterIdx, err := strconv.Atoi(r.PathValue("chapter_index"))
	if err != nil || chapterIdx < 0 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}

	var configured bool
	_ = s.db.QueryRow(r.Context(), `SELECT EXISTS(
		SELECT 1 FROM worker_book_libraries g
		JOIN transcription_workers w ON w.id=g.worker_id
		WHERE g.library_id=$1 AND w.revoked_at IS NULL
	)`, libID).Scan(&configured)

	var jobID, status, stage string
	var prog, total, version int
	var resultRaw []byte
	err = s.db.QueryRow(r.Context(), `SELECT id, status, stage, progress_chunk, total_chunks, version, result_json
		FROM compute_jobs WHERE book_id=$1 AND chapter_index=$2 ORDER BY created_at DESC LIMIT 1`,
		bookID, chapterIdx).Scan(&jobID, &status, &stage, &prog, &total, &version, &resultRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{
			"book_id":        bookID,
			"chapter_index":  chapterIdx,
			"can_transcribe": u.Profile == "owner" || u.Profile == "librarian" || u.Profile == "editor",
			"configured":     configured,
			"remote":         false,
			"job":            nil,
			"segments":       []any{},
		})
		return nil
	}
	if err != nil {
		return err
	}

	var segments any = []any{}
	if status == "completed" && len(resultRaw) > 0 {
		var res map[string]json.RawMessage
		if json.Unmarshal(resultRaw, &res) == nil {
			if p, ok := res["polished"]; ok && len(p) > 0 && string(p) != "null" {
				segments = p
			} else if raw, ok := res["raw"]; ok && len(raw) > 0 {
				segments = raw
			}
		}
	}
	writeJSON(w, http.StatusOK, object{
		"book_id":            bookID,
		"chapter_index":      chapterIdx,
		"can_transcribe":     u.Profile == "owner" || u.Profile == "librarian" || u.Profile == "editor",
		"configured":         configured,
		"remote":             false,
		"transcript_version": version,
		"job": object{
			"id":             jobID,
			"status":         status,
			"stage":          stage,
			"progress_chunk": prog,
			"total_chunks":   total,
		},
		"segments": segments,
	})
	return nil
}

func (s *server) getBookChapterTranscriptReference(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	chapterIdx, err := strconv.Atoi(r.PathValue("chapter_index"))
	if err != nil || chapterIdx < 0 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"book_id":       bookID,
		"chapter_index": chapterIdx,
		"matches":       []object{},
	})
	return nil
}
