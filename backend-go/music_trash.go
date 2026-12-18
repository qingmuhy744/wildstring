package main

import (
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"path/filepath"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
)

type musicTrashFile struct {
	Original string `json:"original"`
	Trash    string `json:"trash"`
}
type musicTrashTrack struct {
	TrackID string           `json:"track_id"`
	Files   []musicTrashFile `json:"files"`
}

func (s *server) registerMusicTrash(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/library/trash", s.protected(s.listMusicTrash))
	mux.HandleFunc("POST /api/v1/manage/albums/{album}/trash", s.protected(s.trashMusicAlbum))
	mux.HandleFunc("POST /api/v1/manage/library/trash/{trash}/restore", s.protected(s.restoreMusicTrash))
	mux.HandleFunc("DELETE /api/v1/manage/library/trash/{trash}", s.protected(s.purgeMusicTrash))
}
func musicDeletePermission(u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "library_access_required")
	}
	return nil
}
func (s *server) listMusicTrash(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',t.id,'album_id',t.album_id,'created_at',t.created_at,'created_by',t.created_by,'status',t.status,'tracks',jsonb_array_length(t.entries)) FROM music_trash t JOIN libraries l ON l.id=t.library_id WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3) ORDER BY t.created_at DESC`, u.ID, u.Profile, selectedLibrary(r))
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) trashMusicAlbum(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicDeletePermission(u); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.Serializable})
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	album := r.PathValue("album")
	rows, err := loadMusicBatch(ctx, tx, u, selectedLibrary(r), album, "")
	if err != nil {
		return err
	}
	if len(rows) == 0 {
		return failure(404, "album_not_found")
	}
	library := stringField(rows[0].metadata, "library_id")
	if library == "" {
		if err := tx.QueryRow(ctx, "SELECT library_id FROM tracks WHERE id=$1", rows[0].id).Scan(&library); err != nil {
			return err
		}
	}
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	id, err := agentID()
	if err != nil {
		return err
	}
	dir := filepath.Join("trash", "music", id)
	if err = storage.MkdirAll(dir, 0700); err != nil {
		return err
	}
	created := []string{}
	committed := false
	defer func() {
		if !committed {
			for _, name := range created {
				_ = storage.Remove(name)
			}
			_ = storage.RemoveAll(dir)
		}
	}()
	sort.Slice(rows, func(i, j int) bool { return rows[i].id < rows[j].id })
	entries := []musicTrashTrack{}
	for _, row := range rows {
		if strings.HasPrefix(row.path, "gdrive/") {
			return failure(409, "remote_storage_read_only")
		}
		var current string
		var size, mtime int64
		var trashed bool
		if err := tx.QueryRow(ctx, "SELECT relative_path,size_bytes,mtime_ns,trashed FROM tracks WHERE id=$1 FOR UPDATE", row.id).Scan(&current, &size, &mtime, &trashed); err != nil {
			return err
		}
		if trashed || current != row.path || size != row.track.Size || mtime != row.track.Mtime {
			return failure(409, "album_membership_changed")
		}
		file, err := s.openTrack(row.track)
		if err != nil {
			return err
		}
		file.Close()
		folder := filepath.Join(dir, row.id)
		if err = storage.MkdirAll(folder, 0700); err != nil {
			return err
		}
		track := musicTrashTrack{TrackID: row.id, Files: []musicTrashFile{}}
		sourceNames := []string{row.path}
		stem := strings.TrimSuffix(row.path, filepath.Ext(row.path))
		for _, ext := range []string{".lrc", ".lryc", ".txt"} {
			info, e := storage.Lstat(stem + ext)
			if errors.Is(e, fs.ErrNotExist) {
				continue
			}
			if e != nil || !info.Mode().IsRegular() {
				return failure(409, "managed_copy_unavailable")
			}
			sourceNames = append(sourceNames, stem+ext)
		}
		for _, source := range sourceNames {
			dest := filepath.Join(folder, filepath.Base(source))
			if err = storage.Link(source, dest); err != nil {
				return failure(409, "managed_copy_unavailable")
			}
			created = append(created, dest)
			track.Files = append(track.Files, musicTrashFile{Original: source, Trash: dest})
		}
		entries = append(entries, track)
	}
	if _, err = tx.Exec(ctx, "INSERT INTO music_trash(id,library_id,album_id,created_by,entries) VALUES($1,$2,$3,$4,$5)", id, library, album, u.ID, entries); err != nil {
		return err
	}
	ids := []string{}
	for _, entry := range entries {
		ids = append(ids, entry.TrackID)
	}
	if _, err = tx.Exec(ctx, "UPDATE tracks SET trashed=true WHERE id=ANY($1)", ids); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	for _, entry := range entries {
		for _, file := range entry.Files {
			if err := storage.Remove(file.Original); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		}
	}
	folders := map[string]bool{}
	for _, row := range rows {
		folders[musicAlbumFolder(row.path)] = true
	}
	_, _ = s.writeMusicPortable(ctx, library, folders)
	writeJSON(w, 202, object{"id": id, "album_id": album, "tracks": len(entries), "status": "trashed"})
	return nil
}
func (s *server) lockMusicTrash(ctx context.Context, tx pgx.Tx, u user, scope, id string) ([]musicTrashTrack, string, error) {
	var raw []byte
	var library string
	err := tx.QueryRow(ctx, `SELECT t.entries,t.library_id FROM music_trash t JOIN libraries l ON l.id=t.library_id WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3) AND t.id=$4 AND t.status='trashed' FOR UPDATE OF t`, u.ID, u.Profile, scope, id).Scan(&raw, &library)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, "", failure(404, "trash_not_found")
	}
	if err != nil {
		return nil, "", err
	}
	var entries []musicTrashTrack
	if err := json.Unmarshal(raw, &entries); err != nil {
		return nil, "", err
	}
	return entries, library, nil
}
func (s *server) restoreMusicTrash(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicDeletePermission(u); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("trash")
	entries, library, err := s.lockMusicTrash(ctx, tx, u, selectedLibrary(r), id)
	if err != nil {
		return err
	}
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	linked := []string{}
	committed := false
	defer func() {
		if !committed {
			for _, name := range linked {
				_ = storage.Remove(name)
			}
		}
	}()
	for _, entry := range entries {
		for _, file := range entry.Files {
			info, err := storage.Lstat(file.Trash)
			if err != nil || !info.Mode().IsRegular() {
				return failure(409, "trash_restore_conflict")
			}
			if err = storage.MkdirAll(filepath.Dir(file.Original), 0700); err != nil {
				return failure(409, "trash_restore_conflict")
			}
			if err = storage.Link(file.Trash, file.Original); err != nil {
				return failure(409, "trash_restore_conflict")
			}
			linked = append(linked, file.Original)
		}
	}
	ids := []string{}
	for _, entry := range entries {
		ids = append(ids, entry.TrackID)
	}
	if _, err = tx.Exec(ctx, "UPDATE tracks SET trashed=false WHERE id=ANY($1)", ids); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, "UPDATE music_trash SET status='restored' WHERE id=$1", id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	_ = storage.RemoveAll(filepath.Join("trash", "music", id))
	s.refreshMusicPortable(ctx, ids...)
	writeJSON(w, 200, object{"id": id, "status": "restored", "tracks": len(entries)})
	return nil
}
func (s *server) purgeMusicTrash(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("trash")
	entries, library, err := s.lockMusicTrash(ctx, tx, u, selectedLibrary(r), id)
	if err != nil {
		return err
	}
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	ids := []string{}
	for _, entry := range entries {
		ids = append(ids, entry.TrackID)
	}
	if _, err = tx.Exec(ctx, "DELETE FROM music_source_files WHERE track_id=ANY($1)", ids); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, "DELETE FROM tracks WHERE id=ANY($1) AND trashed", ids); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, "UPDATE music_trash SET status='purged' WHERE id=$1", id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if err = storage.RemoveAll(filepath.Join("trash", "music", id)); err != nil {
		return err
	}
	writeJSON(w, 200, object{"id": id, "status": "purged"})
	return nil
}
