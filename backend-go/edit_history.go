package main

import (
	"context"
	"encoding/json"
	"net/http"
	"time"
)

func (s *server) registerEditHistory(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/history", s.protected(s.listTrackHistory))
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/history/{entry}", s.protected(s.getTrackHistoryEntry))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/history/{entry}/restore", s.protected(s.restoreTrackHistoryEntry))

	mux.HandleFunc("GET /api/v1/manage/albums/{album}/history", s.protected(s.listAlbumHistory))
	mux.HandleFunc("GET /api/v1/manage/albums/{album}/history/{entry}", s.protected(s.getAlbumHistoryEntry))
	mux.HandleFunc("GET /api/v1/manage/albums/{album}/history/{entry}/cover", s.protected(s.getAlbumHistoryCover))
	mux.HandleFunc("POST /api/v1/manage/albums/{album}/history/{entry}/restore", s.protected(s.restoreAlbumHistoryEntry))

	mux.HandleFunc("POST /api/v1/manage/history/cleanup", s.protected(s.cleanupEditHistory))
}

func newHistoryEntryID(kind, targetID string) string {
	return importID(kind+"-history", targetID, time.Now().UTC().Format(time.RFC3339Nano))
}

func recordTrackHistory(ctx context.Context, db interface {
	Exec(context.Context, string, ...any) (interface{ RowsAffected() int64 }, error)
}, trackID, libraryID, actorID, action string, beforeState, afterState any, note string) error {
	return nil
}

func insertTrackHistory(ctx context.Context, db queryable, trackID, libraryID, actorID, action string, beforeState, afterState any, note string) (string, error) {
	id := newHistoryEntryID("track", trackID)
	beforeJSON, err := json.Marshal(beforeState)
	if err != nil {
		beforeJSON = []byte("{}")
	}
	afterJSON, err := json.Marshal(afterState)
	if err != nil {
		afterJSON = []byte("{}")
	}
	err = db.QueryRow(ctx, `INSERT INTO track_edit_history(id,track_id,library_id,actor_id,action,before_state,after_state,note)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8) RETURNING id`,
		id, trackID, libraryID, actorID, action, beforeJSON, afterJSON, note).Scan(&id)
	return id, err
}

func insertAlbumHistory(ctx context.Context, db queryable, albumID, libraryID, actorID, action string, beforeState, afterState any, coverData []byte, coverMediaType *string, note string) (string, error) {
	id := newHistoryEntryID("album", albumID)
	beforeJSON, err := json.Marshal(beforeState)
	if err != nil {
		beforeJSON = []byte("{}")
	}
	afterJSON, err := json.Marshal(afterState)
	if err != nil {
		afterJSON = []byte("{}")
	}
	err = db.QueryRow(ctx, `INSERT INTO album_edit_history(id,album_id,library_id,actor_id,action,before_state,after_state,cover_data,cover_media_type,note)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) RETURNING id`,
		id, albumID, libraryID, actorID, action, beforeJSON, afterJSON, coverData, coverMediaType, note).Scan(&id)
	return id, err
}

func buildTrackHistorySummary(id, trackID, libraryID, actorID, action string, note string, beforeRaw, afterRaw json.RawMessage, createdAt time.Time) object {
	return object{
		"id":           id,
		"track_id":     trackID,
		"library_id":   libraryID,
		"actor_id":     actorID,
		"action":       action,
		"note":         note,
		"before_state": beforeRaw,
		"after_state":  afterRaw,
		"created_at":   createdAt.UTC().Format(time.RFC3339),
	}
}
