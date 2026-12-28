package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerMusicUpload(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/library-contributors/{library}", s.protected(s.musicContributors))
	mux.HandleFunc("PUT /api/v1/library-contributors/{library}/{user}", s.protected(s.changeMusicContributor))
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

func localLibraryDocument(id, name string, enabled, defaultAccess bool, version int, root, mode string, roots, paused []string) object {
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
	return object{"id": id, "name": name, "enabled": enabled, "version": version, "storage_backend": "local", "default_access": defaultAccess, "sources": sources, "storage_mode": mode, "managed_root": root}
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
	roots, err := s.prepareMusicSources(r, input, id)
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
	var enabled, defaults bool
	var version int
	err = tx.QueryRow(ctx, `UPDATE libraries SET name=$2,enabled=coalesce($3,enabled),default_access=coalesce($4,default_access),version=version+1 WHERE id=$1 AND version=$5 RETURNING enabled,default_access,version`, id, input.Name, input.Enabled, input.DefaultAccess, input.Version).Scan(&enabled, &defaults, &version)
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
	writeJSON(w, 200, localLibraryDocument(id, input.Name, enabled, defaults, version, target, mode, roots, input.PausedSourceRoots))
	return nil
}

const canAddTrack = `(l.enabled AND d.library_id IS NULL AND coalesce(st.mode,'copy')='copy'
    AND ($2='owner' OR EXISTS(SELECT 1 FROM user_library_access a WHERE a.user_id=$1 AND a.library_id=l.id AND (a.can_add OR a.can_manage))))`

func (s *server) musicContributors(w http.ResponseWriter, r *http.Request, u user) error {
	a, err := s.space(r.Context(), u, "music", r.PathValue("library"))
	if err != nil {
		return err
	}
	if !a.CanManage {
		return failure(403, "owner_required")
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',u.id,'username',u.username,'can_add',a.can_add)
        FROM user_library_access a JOIN users u ON u.id=a.user_id JOIN libraries l ON l.id=a.library_id
        LEFT JOIN music_library_storage st ON st.library_id=l.id LEFT JOIN drive_music_libraries d ON d.library_id=l.id
        WHERE l.id=$1 AND l.enabled AND d.library_id IS NULL AND coalesce(st.mode,'copy')='copy'
        AND u.profile<>'owner' ORDER BY lower(u.username),u.id`, r.PathValue("library"))
	if err != nil {
		return err
	}
	members, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"members": members})
	return nil
}

func (s *server) changeMusicContributor(w http.ResponseWriter, r *http.Request, u user) error {
	a, err := s.space(r.Context(), u, "music", r.PathValue("library"))
	if err != nil {
		return err
	}
	if !a.CanManage {
		return failure(403, "owner_required")
	}
	var body struct {
		Add *bool `json:"can_add"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Add == nil {
		return failure(422, "invalid_library_access")
	}
	changed, err := s.db.Exec(r.Context(), `UPDATE user_library_access a SET can_add=$3 FROM libraries l
        LEFT JOIN drive_music_libraries d ON d.library_id=l.id LEFT JOIN music_library_storage st ON st.library_id=l.id
        WHERE l.id=$1 AND l.id=a.library_id AND a.user_id=$2 AND l.enabled
        AND EXISTS (SELECT 1 FROM users u WHERE u.id=$2 AND u.profile<>'owner')
        AND (NOT $3 OR (d.library_id IS NULL AND coalesce(st.mode,'copy')='copy'))`, r.PathValue("library"), r.PathValue("user"), *body.Add)
	if err != nil {
		return err
	}
	if changed.RowsAffected() == 0 {
		return failure(403, "library_access_required")
	}
	writeJSON(w, 200, body)
	return nil
}

func (s *server) uploadMusic(w http.ResponseWriter, r *http.Request, u user) error {
	var addOnly bool
	var mode string
	if u.Profile != "owner" && selectedLibrary(r) == "" {
		return failure(403, "library_access_required")
	}
	ctx := r.Context()
	var library string
	var remoteAccount, remoteFolder *string
	err := s.db.QueryRow(ctx, `SELECT l.id,d.account_id,d.root_folder_id,l.mode,NOT (`+canManageMusic+`) FROM libraries l
		LEFT JOIN music_library_storage st ON st.library_id=l.id
        LEFT JOIN drive_music_libraries d ON d.library_id=l.id WHERE `+allowedLibrary+`
        AND ($2='owner' OR `+canAddTrack+`)
		AND (($3='' AND d.library_id IS NULL) OR l.id=$3)
		ORDER BY l.name,l.id LIMIT 1`, catalogArgs(r, u)...).Scan(&library, &remoteAccount, &remoteFolder, &mode, &addOnly)
	if errors.Is(err, pgx.ErrNoRows) {
		if u.Profile != "owner" {
			return failure(403, "library_access_required")
		}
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
	target, err := filepath.Localize(name)
	if len(name) > 2048 || err != nil || name == "." {
		return failure(422, "invalid_file_path")
	}
	ext := strings.ToLower(path.Ext(name))
	kind := strings.TrimPrefix(ext, ".")
	lyrics := ext == ".lrc" || ext == ".txt"
	if addOnly && (lyrics || path.Base(name) != name || r.FormValue("override_artist") != "" || r.FormValue("override_album") != "") {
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
	temp, err := os.MkdirTemp("", "wildstring-upload-")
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
	if addOnly || mode == "collaboration" {
		destination = io.MultiWriter(out, hash)
	}
	_, copyErr := io.Copy(destination, file)
	if err := errors.Join(copyErr, out.Close()); err != nil {
		return err
	}
	if mode == "collaboration" && remoteAccount != nil {
		return failure(409, "local_copy_required")
	}
	if remoteAccount != nil {
		drive := &driveService{s: s, client: driveHTTPClient}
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
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	dir := filepath.Join("imported", importID(library))
	if err := storage.MkdirAll(dir, 0700); err != nil {
		return err
	}
	id := importID(library, "web-upload", name)
	var before string
	if addOnly || mode == "collaboration" {
		var duplicate bool
		if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM tracks WHERE library_id=$1 AND (id=$2 OR source_sha256=$3 OR lower(metadata->>'relative_path')=lower($4)))`, library, id, hex.EncodeToString(hash.Sum(nil)), name).Scan(&duplicate); err != nil {
			return err
		}
		if duplicate || mode == "collaboration" {
			return s.queueMusic(w, r, u, library, source, name, kind, trimText(r.FormValue("override_artist"), 256), trimText(r.FormValue("override_album"), 256), duplicate, mode == "collaboration")
		}
	} else {
		err = s.db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE id=$1", id).Scan(&before)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	}
	tags := importOverrides{addOnly: addOnly, artist: trimText(r.FormValue("override_artist"), 256), album: trimText(r.FormValue("override_album"), 256)}
	if err := importTrack(ctx, s.db, source, storage.Name(), filepath.Join(storage.Name(), dir), library, "web-upload", name, kind, tags); err != nil {
		if errors.Is(err, errTrackUploadConflict) {
			return failure(409, "track_upload_conflict")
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
