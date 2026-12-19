package main

import (
	"net/http"
	"time"
)

type historyCleanupRequest struct {
	RetentionDays int `json:"retention_days"`
}

func (s *server) cleanupEditHistory(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var req historyCleanupRequest
	req.RetentionDays = 90
	if r.ContentLength > 0 {
		if err := readJSON(w, r, &req); err != nil {
			return err
		}
	}
	if req.RetentionDays < 1 || req.RetentionDays > 3650 {
		return failure(422, "invalid_retention_days")
	}
	cutoff := time.Now().UTC().AddDate(0, 0, -req.RetentionDays)

	trackRes, err := s.db.Exec(r.Context(), `DELETE FROM track_edit_history WHERE created_at < $1`, cutoff)
	if err != nil {
		return err
	}
	albumRes, err := s.db.Exec(r.Context(), `DELETE FROM album_edit_history WHERE created_at < $1`, cutoff)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{
		"ok":                    true,
		"retention_days":        req.RetentionDays,
		"cutoff":                cutoff.Format(time.RFC3339),
		"deleted_track_entries": trackRes.RowsAffected(),
		"deleted_album_entries": albumRes.RowsAffected(),
		"deleted_total_entries": trackRes.RowsAffected() + albumRes.RowsAffected(),
	})
	return nil
}
