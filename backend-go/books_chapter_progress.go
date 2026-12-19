package main

import (
	"encoding/json"
	"net/http"
)

func (s *server) bookChapterProgress(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	var libID string
	err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID)
	if err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}

	var chaptersRaw []byte
	if err := s.db.QueryRow(r.Context(), `SELECT chapters FROM books WHERE id=$1`, bookID).Scan(&chaptersRaw); err != nil {
		return err
	}
	var chapters []bookChapter
	_ = json.Unmarshal(chaptersRaw, &chapters)

	var readingStateRaw []byte
	_ = s.db.QueryRow(r.Context(), `SELECT state FROM book_reading_progress WHERE book_id=$1 AND user_id=$2`, bookID, u.ID).Scan(&readingStateRaw)
	var readingState object
	_ = json.Unmarshal(readingStateRaw, &readingState)

	var listeningStateRaw []byte
	_ = s.db.QueryRow(r.Context(), `SELECT state FROM book_listening_progress WHERE book_id=$1 AND user_id=$2`, bookID, u.ID).Scan(&listeningStateRaw)
	var listeningState object
	_ = json.Unmarshal(listeningStateRaw, &listeningState)

	rows, err := s.db.Query(r.Context(), `SELECT file_index, chapter_title, duration_ms, start_book_ms
		FROM book_audio_files WHERE book_id=$1 AND NOT hidden ORDER BY file_index`, bookID)
	if err != nil {
		return err
	}
	defer rows.Close()
	audioProgress := []object{}
	var posMS int64
	if listeningState != nil {
		if v, ok := listeningState["position_ms"].(float64); ok {
			posMS = int64(v)
		}
	}
	for rows.Next() {
		var idx int
		var title string
		var dur, startMS int64
		if err := rows.Scan(&idx, &title, &dur, &startMS); err != nil {
			return err
		}
		var ratio float64
		if dur > 0 {
			if posMS >= startMS+dur {
				ratio = 1.0
			} else if posMS > startMS {
				ratio = float64(posMS-startMS) / float64(dur)
			}
		}
		audioProgress = append(audioProgress, object{
			"chapter_index": idx,
			"title":         title,
			"duration_ms":   dur,
			"progress":      ratio,
			"completed":     ratio >= 1.0,
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"book_id":   bookID,
		"reading":   readingState,
		"listening": listeningState,
		"chapters":  audioProgress,
		"spines":    len(chapters),
	})
	return nil
}
