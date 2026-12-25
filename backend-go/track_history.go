package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func formatEditHistoryEntry(id, tid, actorID, username, action, note string, beforeRaw, afterRaw json.RawMessage, createdAt time.Time, includeSnapshots bool) object {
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
		Summary       object   `json:"summary"`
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
		if meta.Summary != nil {
			summary = meta.Summary
		} else if meta.ChangedFields != nil {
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
	if err := musicEditor(u); err != nil {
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
	if !r.URL.Query().Has("limit") {
		limit = 20
	}
	kind := r.URL.Query().Get("kind")
	if kind != "" && kind != "track_metadata" && kind != "track_lyrics" {
		return failure(422, "invalid_history_kind")
	}
	var total int
	if err := s.db.QueryRow(r.Context(), `SELECT count(*) FROM track_edit_history WHERE track_id=$1 AND ($2='' OR action=$2)`, trackID, kind).Scan(&total); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT h.id,h.track_id,h.actor_id,coalesce(u.username,''),h.action,h.note,h.before_state,h.after_state,h.created_at
		FROM track_edit_history h LEFT JOIN users u ON u.id=h.actor_id
		WHERE h.track_id=$1 AND ($4='' OR h.action=$4) ORDER BY h.created_at DESC,h.id DESC LIMIT $2 OFFSET $3`, trackID, limit, offset, kind)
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
		items = append(items, formatEditHistoryEntry(id, tid, actorID, username, action, note, beforeRaw, afterRaw, createdAt, false))
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) getTrackHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	entryID := r.PathValue("entry")
	if _, err := findTrack(r.Context(), s.db, catalogArgs(r, u), trackID); err != nil {
		return err
	}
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
	writeJSON(w, 200, formatEditHistoryEntry(id, tid, actorID, username, action, note, beforeRaw, afterRaw, createdAt, true))
	return nil
}

func (s *server) restoreTrackHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	trackID := r.PathValue("track")
	entryID := r.PathValue("entry")
	ctx := r.Context()

	t, err := findTrack(ctx, s.db, catalogArgs(r, u), trackID)
	if err != nil {
		return err
	}

	var body struct {
		Target      string `json:"target"`
		Version     int    `json:"version"`
		FileVersion string `json:"file_version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || (body.Target != "" && body.Target != "before" && body.Target != "after") {
		return failure(422, "invalid_request")
	}
	var raw json.RawMessage
	var kind string
	err = s.db.QueryRow(ctx, `SELECT action,CASE WHEN $4='after' THEN after_state ELSE before_state END FROM track_edit_history WHERE track_id=$1 AND id=$2 AND library_id=$3`, trackID, entryID, t.LibraryID, body.Target).Scan(&kind, &raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "history_entry_not_found")
	}
	if err != nil {
		return err
	}
	if kind == "track_lyrics" {
		if len(body.FileVersion) != 64 {
			return failure(422, "invalid_file_version")
		}
		var snapshot lyricEditSnapshot
		if err = json.Unmarshal(raw, &snapshot); err != nil {
			return failure(422, "invalid_history_state")
		}
		if snapshot.Text == nil && len(snapshot.Lyrics) > 0 {
			effective := lyricValue(snapshot.Lyrics)
			if effective.Source != nil && *effective.Source == "user" {
				text := musicLyricsText(effective)
				snapshot.Text = &text
			}
		}
		return s.writeLyricsEdit(w, r, u, trackID, t, body.Version, body.FileVersion, snapshot, entryID)
	}
	var snapshot struct {
		Overrides map[string]any `json:"overrides"`
	}
	decoder := json.NewDecoder(strings.NewReader(string(raw)))
	decoder.UseNumber()
	if err = decoder.Decode(&snapshot); err != nil || snapshot.Overrides == nil {
		return failure(422, "invalid_history_state")
	}
	if err = validateMusicOverrides(snapshot.Overrides); err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	doc, err := saveMetadataWithHistory(ctx, tx, trackID, body.Version, snapshot.Overrides, t, u.ID, "restore", entryID)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if sp := s.lookupTrackSourcePath(ctx, trackID); sp != "" {
		doc["source_path"] = sp
	}
	s.refreshMusicPortable(ctx, trackID)
	writeJSON(w, 200, object{"object_kind": "track_metadata", "track_id": trackID, "restored": true, "record": doc})
	return nil
}
