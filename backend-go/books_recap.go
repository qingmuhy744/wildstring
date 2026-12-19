package main

import (
	"encoding/json"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

func (s *server) recapBookAudiobook(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}
	var body struct {
		ChapterIndex int    `json:"chapter_index"`
		PositionMS   int64  `json:"position_ms"`
		ConnectionID string `json:"connection_id"`
		Question     string `json:"question"`
		Locale       string `json:"locale"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.ChapterIndex < 0 || body.PositionMS < 0 {
		return failure(http.StatusUnprocessableEntity, "reader_invalid_position")
	}
	if body.Locale != "en" {
		body.Locale = "zh"
	}

	// Gather completed transcript lines strictly up to (chapter_index, position_ms)
	// so the recap never spoils future audio content.
	var resultRaw []byte
	err := s.db.QueryRow(r.Context(), `SELECT result_json FROM compute_jobs
		WHERE book_id=$1 AND chapter_index=$2 AND status='completed'
		ORDER BY created_at DESC LIMIT 1`, bookID, body.ChapterIndex).Scan(&resultRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{
			"book_id":       bookID,
			"chapter_index": body.ChapterIndex,
			"position_ms":   body.PositionMS,
			"summary":       nil,
			"passages":      []object{},
		})
		return nil
	}
	if err != nil {
		return err
	}

	type seg struct {
		Start float64 `json:"start"`
		End   float64 `json:"end"`
		Text  string  `json:"text"`
	}
	var parsed struct {
		Polished []seg `json:"polished"`
		Raw      []seg `json:"raw"`
	}
	_ = json.Unmarshal(resultRaw, &parsed)
	lines := parsed.Polished
	if len(lines) == 0 {
		lines = parsed.Raw
	}
	cutoffSec := float64(body.PositionMS) / 1000.0
	windowStart := cutoffSec - 300.0
	if windowStart < 0 {
		windowStart = 0
	}
	passages := []object{}
	for _, ln := range lines {
		if ln.Start < windowStart {
			continue
		}
		if ln.End > cutoffSec {
			continue
		}
		text := ln.Text
		if len([]rune(text)) > 240 {
			text = string([]rune(text)[:240])
		}
		passages = append(passages, object{
			"chapter_index": body.ChapterIndex,
			"start_ms":      int64(ln.Start * 1000),
			"text":          text,
		})
		if len(passages) >= 60 {
			break
		}
	}
	writeJSON(w, http.StatusOK, object{
		"book_id":       bookID,
		"chapter_index": body.ChapterIndex,
		"position_ms":   body.PositionMS,
		"summary":       nil,
		"passages":      passages,
	})
	return nil
}
