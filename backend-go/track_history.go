package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) listTrackHistory(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	if _, err := findTrack(r.Context(), s.db, catalogArgs(r, u), trackID); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	if err := s.db.QueryRow(r.Context(), `SELECT count(*) FROM track_edit_history WHERE track_id=$1`, trackID).Scan(&total); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,track_id,library_id,actor_id,action,note,before_state,after_state,created_at
		FROM track_edit_history WHERE track_id=$1 ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3`, trackID, limit, offset)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, tid, libID, actorID, action, note string
		var beforeRaw, afterRaw json.RawMessage
		var createdAt time.Time
		if err := rows.Scan(&id, &tid, &libID, &actorID, &action, &note, &beforeRaw, &afterRaw, &createdAt); err != nil {
			return err
		}
		items = append(items, buildTrackHistorySummary(id, tid, libID, actorID, action, note, beforeRaw, afterRaw, createdAt))
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) getTrackHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	entryID := r.PathValue("entry")
	var id, tid, libID, actorID, action, note string
	var beforeRaw, afterRaw json.RawMessage
	var createdAt time.Time
	err := s.db.QueryRow(r.Context(), `SELECT id,track_id,library_id,actor_id,action,note,before_state,after_state,created_at
		FROM track_edit_history WHERE track_id=$1 AND id=$2`, trackID, entryID).
		Scan(&id, &tid, &libID, &actorID, &action, &note, &beforeRaw, &afterRaw, &createdAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "history_entry_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, buildTrackHistorySummary(id, tid, libID, actorID, action, note, beforeRaw, afterRaw, createdAt))
	return nil
}

func (s *server) restoreTrackHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	entryID := r.PathValue("entry")
	ctx := r.Context()

	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	var libraryID string
	var currentMeta json.RawMessage
	var currentLyrics json.RawMessage
	err = tx.QueryRow(ctx, `SELECT library_id,metadata,lyrics FROM tracks WHERE id=$1 FOR UPDATE`, trackID).
		Scan(&libraryID, &currentMeta, &currentLyrics)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "track_not_found")
	}
	if err != nil {
		return err
	}

	var beforeRaw json.RawMessage
	err = tx.QueryRow(ctx, `SELECT before_state FROM track_edit_history WHERE track_id=$1 AND id=$2`, trackID, entryID).Scan(&beforeRaw)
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
	if metaVal, ok := restore["metadata"]; ok && metaVal != nil {
		metaBytes, err := json.Marshal(metaVal)
		if err != nil {
			return err
		}
		var metaObj map[string]any
		if json.Unmarshal(metaBytes, &metaObj) == nil {
			title, _ := metaObj["title"].(string)
			album, _ := metaObj["album"].(string)
			if album != "" {
				metaObj["album_sort_key"] = browseSortKey(album)
			}
			updatedBytes, _ := json.Marshal(metaObj)
			if _, err := tx.Exec(ctx, `UPDATE tracks SET metadata=$2,sort_key=$3 WHERE id=$1`, trackID, updatedBytes, browseSortKey(title)); err != nil {
				return err
			}
		}
	}
	if lyricsVal, ok := restore["lyrics"]; ok {
		lyricsBytes, err := json.Marshal(lyricsVal)
		if err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1`, trackID, lyricsBytes); err != nil {
			return err
		}
	}

	beforeSnapshot := object{"metadata": currentMeta, "lyrics": currentLyrics}
	newID, err := insertTrackHistory(ctx, tx, trackID, libraryID, u.ID, "restore", beforeSnapshot, restore, "restored from "+entryID)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true, "track_id": trackID, "restored_from": entryID, "history_id": newID})
	return nil
}
