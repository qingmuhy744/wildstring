package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func cleanAlbumDescription(text string) (string, error) {
	text = strings.TrimSpace(strings.Map(func(c rune) rune {
		if c != '\n' && c != '\t' && unicode.IsControl(c) {
			return -1
		}
		return c
	}, strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\r", "\n")))
	if utf8.RuneCountInString(text) > 8000 {
		return "", failure(422, "invalid_metadata")
	}
	return text, nil
}

func saveAlbumDescription(ctx context.Context, tx pgx.Tx, library, album, text string, expected *int, actor, source, ref string) error {
	text, err := cleanAlbumDescription(text)
	if err != nil {
		return err
	}
	var previous string
	var version int
	err = tx.QueryRow(ctx, "SELECT description,version FROM music_album_metadata WHERE library_id=$1 AND album_id=$2 FOR UPDATE", library, album).Scan(&previous, &version)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	if expected != nil && version != *expected {
		return failure(409, "album_metadata_version_conflict")
	}
	if previous == text {
		return nil
	}
	result, err := tx.Exec(ctx, `INSERT INTO music_album_metadata(library_id,album_id,description,version,updated_at)
 VALUES ($1,$2,$3,$4,now()) ON CONFLICT(library_id,album_id) DO UPDATE SET description=excluded.description,version=excluded.version,updated_at=now()
 WHERE music_album_metadata.version=excluded.version-1`, library, album, text, version+1)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "album_metadata_version_conflict")
	}
	_, err = insertAlbumHistory(ctx, tx, album, library, actor, "album_metadata", object{"description": previous}, object{"description": text}, nil, nil, historyNote(source, ref, version, []string{"description"}))
	return err
}

type albumCoverChoice struct {
	TrackID  string  `json:"track_id"`
	Filename *string `json:"filename"`
}
type coverRestore struct {
	ref, version string
	files        map[string]*string
}

func coverSnapshot(rows []musicBatchRow) []albumCoverChoice {
	choices := make([]albumCoverChoice, len(rows))
	for i, row := range rows {
		choices[i] = albumCoverChoice{row.id, row.customCover()}
	}
	return choices
}
func albumCoverVersion(rows []musicBatchRow) string {
	members := make(map[string]any, len(rows))
	for _, row := range rows {
		members[row.id] = []any{row.version, row.customCover()}
	}
	return alignmentDigest(members)
}

func (s *server) historyAlbum(r *http.Request, u user) ([]musicBatchRow, error) {
	if err := musicEditor(u); err != nil {
		return nil, err
	}
	rows, err := loadMusicBatch(r.Context(), s.db, u, selectedLibrary(r), r.PathValue("album"), "")
	if err != nil {
		return nil, err
	}
	if len(rows) == 0 {
		return nil, failure(404, "album_not_found")
	}
	return rows, nil
}

func (s *server) listAlbumHistory(w http.ResponseWriter, r *http.Request, u user) error {
	members, err := s.historyAlbum(r, u)
	if err != nil {
		return err
	}
	album, lib := r.PathValue("album"), members[0].track.LibraryID
	kind := r.URL.Query().Get("kind")
	if kind != "" && kind != "cover" && kind != "album_metadata" {
		return failure(422, "invalid_history_kind")
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	if !r.URL.Query().Has("limit") {
		limit = 20
	}
	var total int
	if err = s.db.QueryRow(r.Context(), `SELECT count(*) FROM album_edit_history WHERE album_id=$1 AND library_id=$2 AND ($3='' OR action=$3)`, album, lib, kind).Scan(&total); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT h.id,h.actor_id,coalesce(u.username,''),h.action,h.note,h.created_at FROM album_edit_history h LEFT JOIN users u ON u.id=h.actor_id
 WHERE h.album_id=$1 AND h.library_id=$2 AND ($3='' OR h.action=$3) ORDER BY h.created_at DESC,h.id DESC LIMIT $4 OFFSET $5`, album, lib, kind, limit, offset)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, actor, name, action, note string
		var at time.Time
		if err = rows.Scan(&id, &actor, &name, &action, &note, &at); err != nil {
			return err
		}
		items = append(items, formatEditHistoryEntry(id, album, actor, name, action, note, nil, nil, at, false))
	}
	if err = rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) albumHistoryRecord(r *http.Request, u user) (object, []musicBatchRow, error) {
	members, err := s.historyAlbum(r, u)
	if err != nil {
		return nil, nil, err
	}
	album, id := r.PathValue("album"), r.PathValue("entry")
	var actor, name, action, note string
	var at time.Time
	var before, after json.RawMessage
	err = s.db.QueryRow(r.Context(), `SELECT h.actor_id,coalesce(u.username,''),h.action,h.note,h.before_state,h.after_state,h.created_at
 FROM album_edit_history h LEFT JOIN users u ON u.id=h.actor_id WHERE h.album_id=$1 AND h.id=$2 AND h.library_id=$3`, album, id, members[0].track.LibraryID).Scan(&actor, &name, &action, &note, &before, &after, &at)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil, failure(404, "history_entry_not_found")
	}
	if err != nil {
		return nil, nil, err
	}
	return formatEditHistoryEntry(id, album, actor, name, action, note, before, after, at, true), members, nil
}

func (s *server) getAlbumHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	doc, _, err := s.albumHistoryRecord(r, u)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}

func (s *server) historicalArtwork(filename string) ([]byte, error) {
	if !strings.HasPrefix(filename, "provider-covers/") || strings.Contains(filename, "..") {
		return nil, failure(404, "cover_not_found")
	}
	data, err := s.media.ReadFile(filename)
	if err != nil || !validMusicCover(data) {
		return nil, failure(404, "cover_not_found")
	}
	return data, nil
}

func (s *server) getAlbumHistoryCover(w http.ResponseWriter, r *http.Request, u user) error {
	doc, _, err := s.albumHistoryRecord(r, u)
	if err != nil {
		return err
	}
	side := r.URL.Query().Get("target")
	if side != "before" && side != "after" {
		return failure(422, "invalid_request")
	}
	var snap struct {
		Tracks []albumCoverChoice `json:"tracks"`
	}
	if err = json.Unmarshal(doc[side+"_snapshot"].(json.RawMessage), &snap); err != nil {
		return err
	}
	track := r.URL.Query().Get("track_id")
	for _, item := range snap.Tracks {
		if item.Filename == nil || track != "" && track != item.TrackID {
			continue
		}
		data, err := s.historicalArtwork(*item.Filename)
		if err != nil {
			return err
		}
		w.Header().Set("Content-Type", http.DetectContentType(data))
		w.Header().Set("X-Content-Type-Options", "nosniff")
		_, err = w.Write(data)
		return err
	}
	return failure(404, "cover_not_found")
}

func (s *server) restoreAlbumHistoryEntry(w http.ResponseWriter, r *http.Request, u user) error {
	doc, members, err := s.albumHistoryRecord(r, u)
	if err != nil {
		return err
	}
	var body struct {
		Target       string `json:"target"`
		Version      *int   `json:"version"`
		CoverVersion string `json:"cover_version"`
	}
	body.Target = "before"
	if err = readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Target != "before" && body.Target != "after" {
		return failure(422, "invalid_request")
	}
	var snap struct {
		Description *string            `json:"description"`
		Tracks      []albumCoverChoice `json:"tracks"`
	}
	if err = json.Unmarshal(doc[body.Target+"_snapshot"].(json.RawMessage), &snap); err != nil {
		return err
	}
	ref := r.PathValue("entry")
	if doc["object_kind"] == "cover" {
		if len(body.CoverVersion) != 64 {
			return failure(422, "cover_version_required")
		}
		restore := coverRestore{ref, body.CoverVersion, map[string]*string{}}
		verified := map[string]bool{}
		for _, item := range snap.Tracks {
			if item.Filename != nil && !verified[*item.Filename] {
				if _, err = s.historicalArtwork(*item.Filename); err != nil {
					return failure(409, "cover_snapshot_unavailable")
				}
				verified[*item.Filename] = true
			}
			restore.files[item.TrackID] = item.Filename
		}
		return s.changeMusicAlbumCover(w, r, u, nil, "", false, &restore)
	}
	if body.Version == nil || snap.Description == nil {
		return failure(422, "album_metadata_version_required")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	album := r.PathValue("album")
	if err = saveAlbumDescription(ctx, tx, members[0].track.LibraryID, album, *snap.Description, body.Version, u.ID, "restore", ref); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	ids := make([]string, len(members))
	for i, m := range members {
		ids[i] = m.id
	}
	s.refreshMusicPortable(ctx, ids...)
	writeJSON(w, 200, object{"album_id": album, "restored": true, "object_kind": "album_metadata"})
	return nil
}
