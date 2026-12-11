package main

import (
	"errors"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerMusicUpload(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/manage/library/upload", s.protected(s.uploadMusic))
	mux.HandleFunc("PUT /api/v1/libraries/{library}", s.protected(s.updateLocalLibrary))
}

type localLibraryInput struct {
	Name              string   `json:"name"`
	Enabled           *bool    `json:"enabled"`
	DefaultAccess     *bool    `json:"default_access"`
	SourceRoots       []string `json:"source_roots"`
	PausedSourceRoots []string `json:"paused_source_roots"`
	ManagedRoot       string   `json:"managed_root"`
	StorageMode       string   `json:"storage_mode"`
	Version           int      `json:"version"`
}

func (input localLibraryInput) basicStorage() bool {
	return len(input.SourceRoots) == 0 && len(input.PausedSourceRoots) == 0 && input.ManagedRoot == "" &&
		(input.StorageMode == "" || input.StorageMode == "copy")
}

func localLibraryDocument(id, name string, enabled, defaultAccess bool, version int, root string) object {
	return object{"id": id, "name": name, "enabled": enabled, "version": version, "storage_backend": "local",
		"default_access": defaultAccess, "sources": []any{}, "storage_mode": "copy", "managed_root": root}
}

func (s *server) updateLocalLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var input localLibraryInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	input.Name = strings.TrimSpace(input.Name)
	if input.Name == "" || len([]rune(input.Name)) > 120 || input.Version < 1 {
		return failure(422, "invalid_library_name")
	}
	if !input.basicStorage() {
		return failure(501, "go_preview_library_storage_unimplemented")
	}
	id := r.PathValue("library")
	ctx := r.Context()
	var enabled, defaults bool
	var version int
	err := s.db.QueryRow(ctx, `UPDATE libraries SET name=$2,enabled=coalesce($3,enabled),
		default_access=coalesce($4,default_access),version=version+1 WHERE id=$1 AND version=$5
		AND NOT EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=$1)
		RETURNING enabled,default_access,version`, id, input.Name, input.Enabled, input.DefaultAccess, input.Version).
		Scan(&enabled, &defaults, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "library_version_conflict")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, localLibraryDocument(id, input.Name, enabled, defaults, version, s.media.Name()))
	return nil
}

func (s *server) uploadMusic(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "library_access_required")
	}
	ctx := r.Context()
	var library string
	err := s.db.QueryRow(ctx, `SELECT l.id FROM libraries l WHERE `+allowedLibrary+`
		AND ($3='' OR l.id=$3) AND NOT EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=l.id)
		ORDER BY l.name,l.id LIMIT 1`, catalogArgs(r, u)...).Scan(&library)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	r.Body = http.MaxBytesReader(w, r.Body, (502 << 20))
	if err := r.ParseMultipartForm(1 << 20); err != nil {
		var limit *http.MaxBytesError
		if errors.As(err, &limit) {
			return failure(413, "file_too_large")
		}
		return failure(422, "invalid_request")
	}
	defer r.MultipartForm.RemoveAll()
	file, header, err := r.FormFile("file")
	if err != nil {
		return failure(422, "invalid_request")
	}
	defer file.Close()
	name := strings.ReplaceAll(strings.TrimSpace(r.FormValue("relative_path")), "\\", "/")
	if name == "" {
		name = header.Filename
	}
	if len(name) > 2048 || !fs.ValidPath(name) || name == "." {
		return failure(422, "invalid_file_path")
	}
	ext := strings.ToLower(path.Ext(name))
	kind := strings.TrimPrefix(ext, ".")
	lyrics := ext == ".lrc" || ext == ".txt"
	if !lyrics && mediaTypes[kind].media == "" {
		return failure(422, "unsupported_audio_format")
	}
	if header.Size == 0 {
		return failure(422, "invalid_file")
	}
	if header.Size > 500<<20 || (lyrics && header.Size > 1<<20) {
		return failure(413, "file_too_large")
	}
	temp, err := os.MkdirTemp("", "wildstring-upload-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(temp)
	target := filepath.Join(temp, filepath.FromSlash(name))
	if err := os.MkdirAll(filepath.Dir(target), 0700); err != nil {
		return err
	}
	out, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, file)
	if err := errors.Join(copyErr, out.Close()); err != nil {
		return err
	}
	source, err := os.OpenRoot(temp)
	if err != nil {
		return err
	}
	defer source.Close()
	if lyrics {
		base := strings.TrimSuffix(name, path.Ext(name))
		var id, sourceName string
		err := s.db.QueryRow(ctx, `SELECT id,metadata->>'relative_path' FROM tracks WHERE library_id=$1 AND
			regexp_replace(metadata->>'relative_path','\.[^.]+$','')=$2 ORDER BY id LIMIT 1`, library, base).Scan(&id, &sourceName)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "track_not_found")
		}
		if err != nil {
			return err
		}
		payload, err := readSidecar(source, sourceName)
		if err != nil || payload == nil {
			return failure(422, "invalid_lyrics")
		}
		if _, err := s.db.Exec(ctx, "UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1", id, payload); err != nil {
			return err
		}
		writeJSON(w, 200, object{"id": id, "status": "imported", "target_path": name})
		return nil
	}
	managed := filepath.Join(s.media.Name(), "imported", importID(library))
	if err := os.MkdirAll(managed, 0700); err != nil {
		return err
	}
	id := importID(library, "web-upload", name)
	var before string
	err = s.db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE id=$1", id).Scan(&before)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	tags := importOverrides{artist: trimText(r.FormValue("override_artist"), 256), album: trimText(r.FormValue("override_album"), 256)}
	if err := importTrack(ctx, s.db, source, s.media.Name(), managed, library, "web-upload", name, kind, tags); err != nil {
		return failure(422, "metadata_invalid")
	}
	var imported string
	if err := s.db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE id=$1", id).Scan(&imported); err != nil {
		return err
	}
	status := "imported"
	if before == imported {
		status = "duplicate"
	}
	writeJSON(w, 200, object{"id": id, "status": status, "target_path": imported})
	return nil
}
