package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerMusicUpload(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/manage/library/upload", s.mediaUpload(s.uploadMusic))
	mux.HandleFunc("PUT /api/v1/libraries/{library}", s.protected(s.updateLocalLibrary))
}

type localLibraryInput struct {
	InitialMemberID   string   `json:"initial_member_id"`
	Name              string   `json:"name"`
	Enabled           *bool    `json:"enabled"`
	SourceRoots       []string `json:"source_roots"`
	PausedSourceRoots []string `json:"paused_source_roots"`
	ManagedRoot       string   `json:"managed_root"`
	StorageMode       string   `json:"storage_mode"`
	Version           int      `json:"version"`
}

func localLibraryDocument(id, name string, enabled bool, version int, root, mode string, roots, paused []string) object {
	sources := []object{}
	for _, source := range roots {
		watch := 1
		for _, p := range paused {
			if p == source {
				watch = 0
			}
		}
		sources = append(sources, object{"id": importID(id, source), "root": source, "watch_enabled": watch})
	}
	return object{"id": id, "name": name, "enabled": enabled, "version": version, "storage_backend": "local", "sources": sources, "storage_mode": mode, "managed_root": root}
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
	id := r.PathValue("library")
	ctx := r.Context()
	var oldRoot, oldMode string
	err := s.db.QueryRow(ctx, `SELECT coalesce(st.managed_root,''),coalesce(st.mode,'copy') FROM libraries l LEFT JOIN music_library_storage st ON st.library_id=l.id WHERE l.id=$1 AND NOT EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=l.id)`, id).Scan(&oldRoot, &oldMode)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	if input.SourceRoots == nil || input.PausedSourceRoots == nil {
		rows, err := s.db.Query(ctx, "SELECT root,watch_enabled FROM music_sources WHERE library_id=$1 ORDER BY root", id)
		if err != nil {
			return err
		}
		roots, paused := []string{}, []string{}
		for rows.Next() {
			var root string
			var watch bool
			if err := rows.Scan(&root, &watch); err != nil {
				rows.Close()
				return err
			}
			roots = append(roots, root)
			if !watch {
				paused = append(paused, root)
			}
		}
		err = rows.Err()
		rows.Close()
		if err != nil {
			return err
		}
		if input.SourceRoots == nil {
			input.SourceRoots = roots
		}
		if input.PausedSourceRoots == nil {
			for _, value := range paused {
				for _, root := range input.SourceRoots {
					if value == root {
						input.PausedSourceRoots = append(input.PausedSourceRoots, value)
					}
				}
			}
		}
	}
	roots, err := s.prepareMusicSources(ctx, input, id)
	if err != nil {
		return err
	}
	mode := input.StorageMode
	if mode == "" {
		mode = oldMode
	}
	if mode != "copy" && mode != "hardlink" {
		return failure(422, "invalid_request")
	}
	desired := oldRoot
	if input.ManagedRoot != "" {
		desired = input.ManagedRoot
	}
	if desired != oldRoot || mode != oldMode {
		var hasData bool
		if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM tracks WHERE library_id=$1) OR EXISTS(SELECT 1 FROM music_intake_reviews WHERE library_id=$1) OR EXISTS(SELECT 1 FROM music_jobs WHERE library_id=$1)`, id).Scan(&hasData); err != nil {
			return err
		}
		if hasData {
			return failure(409, "library_migration_required")
		}
		if desired != oldRoot && desired != "" {
			desired, err = s.validateMusicDestination(r, desired, roots, id)
			if err != nil {
				return err
			}
		}
	}
	target := s.media.Name()
	if desired != "" {
		target = desired
	}
	if mode == "hardlink" {
		if err := s.preflightMusicHardlink(target, roots); err != nil {
			return err
		}
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var enabled bool
	var version int
	err = tx.QueryRow(ctx, `UPDATE libraries SET name=$2,enabled=coalesce($3,enabled),version=version+1 WHERE id=$1 AND version=$4 RETURNING enabled,version`, id, input.Name, input.Enabled, input.Version).Scan(&enabled, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "library_version_conflict")
	}
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO music_library_storage(library_id,managed_root,mode) VALUES($1,$2,$3) ON CONFLICT(library_id) DO UPDATE SET managed_root=excluded.managed_root,mode=excluded.mode`, id, desired, mode); err != nil {
		return err
	}
	if err = saveMusicSources(ctx, tx, id, roots, input.PausedSourceRoots); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, localLibraryDocument(id, input.Name, enabled, version, target, mode, roots, input.PausedSourceRoots))
	return nil
}

func (s *server) uploadMusic(w http.ResponseWriter, r *http.Request, u user) error {
	if selectedLibrary(r) == "" {
		return failure(422, "library_required")
	}
	ctx := r.Context()
	bearer := r.Header.Get("Authorization") != ""
	if bearer {
		space, err := s.space(ctx, u, "music", selectedLibrary(r))
		if err != nil {
			return err
		}
		if !space.canEdit() {
			return failure(403, "permission_denied")
		}
	}
	var library string
	var remoteAccount, remoteFolder *string
	var addOnly, needsReview bool
	err := s.db.QueryRow(ctx, `SELECT l.id,d.account_id,d.root_folder_id,g.role<>'manager',l.require_confirmation AND g.role<>'manager'
	FROM libraries l JOIN user_library_access g ON g.library_id=l.id AND g.user_id=$1
	LEFT JOIN music_library_storage st ON st.library_id=l.id
	LEFT JOIN drive_music_libraries d ON d.library_id=l.id
	WHERE l.enabled AND l.id=$3 AND g.role<>'viewer' AND
	((d.library_id IS NULL AND coalesce(st.mode,'copy')='copy') OR (d.library_id IS NOT NULL AND $2='owner' AND g.role='manager'))`, catalogArgs(r, u)...).Scan(&library, &remoteAccount, &remoteFolder, &addOnly, &needsReview)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(403, "library_access_required")
	}
	if err != nil {
		return err
	}
	r.Body = http.MaxBytesReader(w, r.Body, 510<<20)
	if err := r.ParseMultipartForm(1 << 20); err != nil {
		var limit *http.MaxBytesError
		if errors.As(err, &limit) {
			return failure(413, "file_too_large")
		}
		return failure(422, "invalid_request")
	}
	defer r.MultipartForm.RemoveAll()
	intent := r.FormValue("intent")
	if (intent != "" && intent != "add") || len(r.Form["intent"]) > 1 || len(r.MultipartForm.File["file"]) != 1 {
		return failure(422, "invalid_request")
	}
	addOnly = addOnly || intent == "add"
	if addOnly {
		if remoteAccount != nil {
			return failure(409, "local_copy_required")
		}
		for field := range r.Form {
			if (field == "relative_path" && !bearer) || strings.HasPrefix(field, "override_") {
				return failure(403, "permission_denied")
			}
			if field == "lyrics" || field == "cover" {
				return failure(422, "invalid_"+field)
			}
		}
	} else if len(r.MultipartForm.File) != 1 && !(bearer && len(r.MultipartForm.File) == 2 && len(r.MultipartForm.File["lyrics"]) == 1) {
		return failure(422, "invalid_request")
	}
	file, header, err := r.FormFile("file")
	if err != nil {
		return failure(422, "invalid_request")
	}
	defer file.Close()
	name := strings.ReplaceAll(strings.TrimSpace(r.FormValue("relative_path")), "\\", "/")
	if name == "" || addOnly {
		name = header.Filename
	}
	target, err := filepath.Localize(name)
	if len(name) > 2048 || err != nil || name == "." {
		return failure(422, "invalid_file_path")
	}
	ext := strings.ToLower(path.Ext(name))
	kind := strings.TrimPrefix(ext, ".")
	lyrics := ext == ".lrc" || ext == ".lryc" || ext == ".txt"
	if addOnly && (lyrics || strings.ContainsAny(name, `/\`)) {
		return failure(403, "permission_denied")
	}
	if ext == ".wav" {
		return failure(400, "unsupported_audio_format: .wav")
	}
	if !lyrics && mediaTypes[kind].media == "" {
		return failure(422, "unsupported_audio_format")
	}
	if header.Size == 0 {
		return failure(422, "invalid_file")
	}
	if header.Size > 500<<20 || (lyrics && header.Size > 1<<20) {
		return failure(413, "file_too_large")
	}
	// Stage additions on the submissions volume so a review can retain the
	// audio and its sidecars together without copying a second time.
	var parent string
	if addOnly {
		parent = s.media.Name()
	}
	temp, err := os.MkdirTemp(parent, "wildstring-upload-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(temp)
	source, err := os.OpenRoot(temp)
	if err != nil {
		return err
	}
	defer source.Close()
	if err := source.MkdirAll(filepath.Dir(target), 0700); err != nil {
		return err
	}
	out, err := source.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	var destination io.Writer = out
	hash := sha256.New()
	if addOnly {
		destination = io.MultiWriter(out, hash)
	}
	_, copyErr := io.Copy(destination, file)
	if err := errors.Join(copyErr, out.Close()); err != nil {
		return err
	}
	if !addOnly && len(r.MultipartForm.File["lyrics"]) > 0 {
		if remoteAccount != nil || lyrics {
			return failure(422, "invalid_lyrics")
		}
		if err := stageMusicSidecars(source, name, r.MultipartForm); err != nil {
			return err
		}
	}
	if remoteAccount != nil {
		drive := s.drive()
		return drive.uploadDriveMusic(w, r, u, library, *remoteAccount, *remoteFolder, source, name, header.Size, lyrics)
	}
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
		s.refreshMusicPortable(ctx, id)
		writeJSON(w, 200, object{"id": id, "status": "imported", "target_path": name})
		return nil
	}
	id := importID(library, "web-upload", name)
	var before string
	if addOnly {
		if err := stageMusicSidecars(source, name, r.MultipartForm); err != nil {
			return err
		}
		digest := hex.EncodeToString(hash.Sum(nil))
		var duplicate, conflict bool
		err := s.db.QueryRow(ctx, `WITH queued AS (
			SELECT filename,data->>'source_sha256' AS digest FROM media_submissions
			WHERE kind='music' AND library_id=$1 AND status IN ('pending','conflict')
		)
		SELECT EXISTS(SELECT FROM tracks WHERE library_id=$1 AND source_sha256=$2)
			OR EXISTS(SELECT FROM queued WHERE digest=$2),
			EXISTS(SELECT FROM tracks WHERE library_id=$1 AND (id=$3 OR lower(split_part(metadata->>'relative_path','/',-1))=lower($4)))
			OR EXISTS(SELECT FROM queued WHERE lower(filename)=lower($4))`, library, digest, id, name).Scan(&duplicate, &conflict)
		if err != nil {
			return err
		}
		if duplicate {
			writeJSON(w, 200, object{"status": "duplicate"})
			return nil
		}
		if conflict || needsReview {
			return s.queueMusic(w, r, u, library, source, name, kind, digest, conflict, needsReview)
		}
	} else {
		err = s.db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE id=$1", id).Scan(&before)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	}
	dest, err := s.openMusicImportTarget(ctx, library)
	if err != nil {
		return err
	}
	defer dest.release()
	tags := importOverrides{addOnly: addOnly, artist: trimText(r.FormValue("override_artist"), 256), album: trimText(r.FormValue("override_album"), 256)}
	if err := importTrack(ctx, s.db, source, dest.storage.Name(), dest.managed, library, "web-upload", name, kind, tags); err != nil {
		if errors.Is(err, errTrackUploadConflict) {
			return failure(409, "track_upload_conflict")
		}
		var pathErr *os.PathError
		if errors.As(err, &pathErr) {
			return failure(503, "library_storage_unavailable")
		}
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

func stageMusicSidecars(source *os.Root, name string, form *multipart.Form) error {
	stem := strings.TrimSuffix(name, path.Ext(name))
	for field, files := range form.File {
		if field == "file" {
			continue
		}
		if len(files) != 1 {
			return failure(422, "invalid_request")
		}
		header := files[0]
		base := strings.TrimSuffix(header.Filename, path.Ext(header.Filename))
		ext := strings.ToLower(path.Ext(header.Filename))
		match := strings.EqualFold(base, filepath.Base(stem))
		switch field {
		case "lyrics":
			if !match || (ext != ".lrc" && ext != ".lryc" && ext != ".txt") {
				return failure(422, "invalid_lyrics")
			}
			if header.Size > 512<<10 {
				return failure(413, "file_too_large")
			}
		case "cover":
			albumArt := slices.Contains([]string{"cover", "folder", "front"}, strings.ToLower(base))
			if (!match && !albumArt) || (ext != ".jpg" && ext != ".jpeg" && ext != ".png") {
				return failure(422, "invalid_cover")
			}
			if header.Size > 8<<20 {
				return failure(413, "file_too_large")
			}
		default:
			return failure(422, "invalid_request")
		}
		file, err := header.Open()
		if err != nil {
			return err
		}
		data, err := io.ReadAll(file)
		file.Close()
		if err != nil {
			return err
		}
		if field == "cover" && !validMusicCover(data) {
			return failure(422, "invalid_cover")
		}
		if err := source.WriteFile(filepath.Join(filepath.Dir(name), header.Filename), data, 0600); err != nil {
			return err
		}
		if field == "lyrics" {
			if parsed, err := readSidecar(source, name); err != nil || parsed == nil {
				return failure(422, "invalid_lyrics")
			}
		}
	}
	return nil
}
