package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func formatPythonTrackHistoryEntry(id, tid, actorID, username, action, note string, beforeRaw, afterRaw json.RawMessage, createdAt time.Time, includeSnapshots bool) object {
	objectKind := action
	if objectKind == "" || objectKind == "edit" {
		objectKind = "track_metadata"
	}
	source := "manual"
	var sourceRef any
	var beforeVer, afterVer any
	summary := object{"changed_fields": []string{}}
	var meta struct {
		ObjectKind    string   `json:"object_kind"`
		Source        string   `json:"source"`
		SourceRef     any      `json:"source_ref"`
		BeforeVersion any      `json:"before_version"`
		AfterVersion  any      `json:"after_version"`
		ChangedFields []string `json:"changed_fields"`
	}
	if strings.HasPrefix(strings.TrimSpace(note), "{") && json.Unmarshal([]byte(note), &meta) == nil {
		if meta.ObjectKind != "" {
			objectKind = meta.ObjectKind
		}
		if meta.Source != "" {
			source = meta.Source
		}
		sourceRef = meta.SourceRef
		beforeVer = meta.BeforeVersion
		afterVer = meta.AfterVersion
		if meta.ChangedFields != nil {
			summary["changed_fields"] = meta.ChangedFields
		}
	}
	if username == "" {
		username = actorID
	}
	item := object{
		"id":             id,
		"object_kind":    objectKind,
		"object_id":      tid,
		"user_id":        actorID,
		"username":       username,
		"source":         source,
		"source_ref":     sourceRef,
		"before_version": beforeVer,
		"after_version":  afterVer,
		"summary":        summary,
		"created_at":     createdAt.UTC().Format(time.RFC3339Nano),
	}
	if includeSnapshots {
		item["before_snapshot"] = beforeRaw
		item["after_snapshot"] = afterRaw
	}
	return item
}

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
	rows, err := s.db.Query(r.Context(), `SELECT h.id,h.track_id,h.actor_id,coalesce(u.username,''),h.action,h.note,h.before_state,h.after_state,h.created_at
		FROM track_edit_history h LEFT JOIN users u ON u.id=h.actor_id
		WHERE h.track_id=$1 ORDER BY h.created_at DESC,h.id DESC LIMIT $2 OFFSET $3`, trackID, limit, offset)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, tid, actorID, username, action, note string
		var beforeRaw, afterRaw json.RawMessage
		var createdAt time.Time
		if err := rows.Scan(&id, &tid, &actorID, &username, &action, &note, &beforeRaw, &afterRaw, &createdAt); err != nil {
			return err
		}
		items = append(items, formatPythonTrackHistoryEntry(id, tid, actorID, username, action, note, beforeRaw, afterRaw, createdAt, false))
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
	var id, tid, actorID, username, action, note string
	var beforeRaw, afterRaw json.RawMessage
	var createdAt time.Time
	err := s.db.QueryRow(r.Context(), `SELECT h.id,h.track_id,h.actor_id,coalesce(u.username,''),h.action,h.note,h.before_state,h.after_state,h.created_at
		FROM track_edit_history h LEFT JOIN users u ON u.id=h.actor_id
		WHERE h.track_id=$1 AND h.id=$2`, trackID, entryID).
		Scan(&id, &tid, &actorID, &username, &action, &note, &beforeRaw, &afterRaw, &createdAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "history_entry_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, formatPythonTrackHistoryEntry(id, tid, actorID, username, action, note, beforeRaw, afterRaw, createdAt, true))
	return nil
}

func (s *server) restoreTrackHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	entryID := r.PathValue("entry")
	ctx := r.Context()

	t, err := findTrack(ctx, s.db, catalogArgs(r, u), trackID)
	if err != nil {
		return err
	}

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

	var action string
	var beforeRaw json.RawMessage
	err = tx.QueryRow(ctx, `SELECT action,before_state FROM track_edit_history WHERE track_id=$1 AND id=$2`, trackID, entryID).Scan(&action, &beforeRaw)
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
	objectKind := "track_metadata"
	var record any
	if overVal, ok := restore["overrides"]; ok && overVal != nil {
		overMap, ok := overVal.(map[string]any)
		if !ok {
			overMap = map[string]any{}
		}
		prevVer, _, prevOver, loadErr := loadMetadataEdit(ctx, tx, trackID)
		if loadErr != nil {
			return loadErr
		}
		savedDoc, saveErr := saveMetadataEdit(ctx, tx, trackID, prevVer, overMap, t)
		if saveErr != nil {
			return saveErr
		}
		if prevOver == nil {
			prevOver = map[string]any{}
		}
		changed := changedMetadataFields(prevOver, overMap)
		noteObj, _ := json.Marshal(object{
			"object_kind":    "track_metadata",
			"source":         "restore",
			"source_ref":     entryID,
			"before_version": prevVer,
			"after_version":  prevVer + 1,
			"changed_fields": changed,
		})
		if _, err := insertTrackHistory(ctx, tx, trackID, libraryID, u.ID, "track_metadata", object{"overrides": prevOver}, object{"overrides": overMap}, string(noteObj)); err != nil {
			return err
		}
		record = savedDoc
	} else {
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
			objectKind = "track_lyrics"
		}
		beforeSnapshot := object{"metadata": currentMeta, "lyrics": currentLyrics}
		if _, err := insertTrackHistory(ctx, tx, trackID, libraryID, u.ID, objectKind, beforeSnapshot, restore, "restored from "+entryID); err != nil {
			return err
		}
		ver, obs, over, _ := loadMetadataEdit(ctx, tx, trackID)
		record = metadataDoc(trackID, t, ver, obs, over)
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if recMap, ok := record.(object); ok {
		if sp := s.lookupTrackSourcePath(ctx, trackID); sp != nil {
			recMap["source_path"] = sp
		}
	}
	writeJSON(w, 200, object{"object_kind": objectKind, "track_id": trackID, "restored": true, "record": record})
	return nil
}
