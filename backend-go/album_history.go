package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) listAlbumHistory(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	albumID := r.PathValue("album")
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	if err := s.db.QueryRow(r.Context(), `SELECT count(*) FROM album_edit_history WHERE album_id=$1`, albumID).Scan(&total); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,album_id,library_id,actor_id,action,note,before_state,after_state,(cover_data IS NOT NULL),created_at
		FROM album_edit_history WHERE album_id=$1 ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3`, albumID, limit, offset)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, aid, libID, actorID, action, note string
		var beforeRaw, afterRaw json.RawMessage
		var hasCover bool
		var createdAt time.Time
		if err := rows.Scan(&id, &aid, &libID, &actorID, &action, &note, &beforeRaw, &afterRaw, &hasCover, &createdAt); err != nil {
			return err
		}
		items = append(items, object{
			"id":           id,
			"album_id":     aid,
			"library_id":   libID,
			"actor_id":     actorID,
			"action":       action,
			"note":         note,
			"before_state": beforeRaw,
			"after_state":  afterRaw,
			"has_cover":    hasCover,
			"created_at":   createdAt.UTC().Format(time.RFC3339),
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) getAlbumHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	albumID := r.PathValue("album")
	entryID := r.PathValue("entry")
	var id, aid, libID, actorID, action, note string
	var beforeRaw, afterRaw json.RawMessage
	var hasCover bool
	var createdAt time.Time
	err := s.db.QueryRow(r.Context(), `SELECT id,album_id,library_id,actor_id,action,note,before_state,after_state,(cover_data IS NOT NULL),created_at
		FROM album_edit_history WHERE album_id=$1 AND id=$2`, albumID, entryID).
		Scan(&id, &aid, &libID, &actorID, &action, &note, &beforeRaw, &afterRaw, &hasCover, &createdAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "history_entry_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{
		"id":           id,
		"album_id":     aid,
		"library_id":   libID,
		"actor_id":     actorID,
		"action":       action,
		"note":         note,
		"before_state": beforeRaw,
		"after_state":  afterRaw,
		"has_cover":    hasCover,
		"created_at":   createdAt.UTC().Format(time.RFC3339),
	})
	return nil
}

func (s *server) getAlbumHistoryCover(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	albumID := r.PathValue("album")
	entryID := r.PathValue("entry")
	var coverData []byte
	var mediaType *string
	err := s.db.QueryRow(r.Context(), `SELECT cover_data,cover_media_type FROM album_edit_history WHERE album_id=$1 AND id=$2`, albumID, entryID).
		Scan(&coverData, &mediaType)
	if errors.Is(err, pgx.ErrNoRows) || len(coverData) == 0 {
		return failure(404, "cover_not_found")
	}
	if err != nil {
		return err
	}
	contentType := "image/jpeg"
	if mediaType != nil && *mediaType != "" {
		contentType = *mediaType
	}
	w.Header().Set("Content-Type", contentType)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(200)
	_, _ = w.Write(coverData)
	return nil
}

func (s *server) restoreAlbumHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	albumID := r.PathValue("album")
	entryID := r.PathValue("entry")
	ctx := r.Context()

	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	var libraryID string
	var beforeRaw json.RawMessage
	err = tx.QueryRow(ctx, `SELECT library_id,before_state FROM album_edit_history WHERE album_id=$1 AND id=$2`, albumID, entryID).
		Scan(&libraryID, &beforeRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "history_entry_not_found")
	}
	if err != nil {
		return err
	}

	var restore map[string]any
	if err := json.Unmarshal(beforeRaw, &restore); err != nil {
		return failure(422, "invalid_history_state")
	}
	if title, ok := restore["title"].(string); ok && title != "" {
		if _, err := tx.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(jsonb_set(metadata,'{album}',to_jsonb($2::text)),'{album_sort_key}',to_jsonb($3::text))
			WHERE metadata->>'album_id'=$1 AND NOT trashed`, albumID, title, browseSortKey(title)); err != nil {
			return err
		}
	}
	newID, err := insertAlbumHistory(ctx, tx, albumID, libraryID, u.ID, "restore", object{}, restore, nil, nil, "restored from "+entryID)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true, "album_id": albumID, "restored_from": entryID, "history_id": newID})
	return nil
}
