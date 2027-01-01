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
	"slices"
	"strings"
	"syscall"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerMusicUpload(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/manage/library/upload", s.mediaUpload(s.uploadMusic))
	mux.HandleFunc("POST /api/v1/manage/library/upload/check", s.protected(s.checkMusicUploads))
	mux.HandleFunc("PUT /api/v1/libraries/{library}", s.protected(s.updateLocalLibrary))
}

type uploadCheckItem struct {
	RelativePath string `json:"relative_path"`
	SizeBytes    int64  `json:"size_bytes"`
}

type uploadCheckInput struct {
	Items []uploadCheckItem `json:"items"`
}

func (s *server) checkMusicUploads(w http.ResponseWriter, r *http.Request, u user) error {
	if selectedLibrary(r) == "" {
		return failure(422, "library_required")
	}
	ctx := r.Context()
	var library string
	var remoteAccount *string
	err := s.db.QueryRow(ctx, `SELECT l.id,d.account_id
	FROM libraries l JOIN user_library_access g ON g.library_id=l.id AND g.user_id=$1
	LEFT JOIN music_library_storage st ON st.library_id=l.id
	LEFT JOIN drive_music_libraries d ON d.library_id=l.id
	WHERE l.enabled AND l.id=$3 AND g.role='manager' AND
	((d.library_id IS NULL AND coalesce(st.mode,'copy')='copy') OR (d.library_id IS NOT NULL AND $2='owner'))`, catalogArgs(r, u)...).Scan(&library, &remoteAccount)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(403, "library_access_required")
	}
	if err != nil {
		return err
	}
	var input uploadCheckInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	if len(input.Items) > 2000 {
		return failure(422, "invalid_request")
	}
	if len(input.Items) == 0 || remoteAccount != nil {
		writeJSON(w, 200, object{"existing": []string{}})
		return nil
	}
	type candidate struct {
		id  string
		raw string
		sz  int64
	}
	candidates := make([]candidate, 0, len(input.Items))
	ids := make([]string, 0, len(input.Items))
	seenID := map[string]struct{}{}
	for _, item := range input.Items {
		if item.SizeBytes <= 0 {
			continue
		}
		name := strings.ReplaceAll(strings.TrimSpace(item.RelativePath), "\\", "/")
		if name == "" || name == "." || len(name) > 2048 {
			continue
		}
		if _, err := filepath.Localize(name); err != nil {
			continue
		}
		ext := strings.ToLower(path.Ext(name))
		if ext == ".lrc" || ext == ".lryc" || ext == ".txt" || ext == ".wav" {
			continue
		}
		kind := strings.TrimPrefix(ext, ".")
		if mediaTypes[kind].media == "" {
			continue
		}
		id := importID(library, "web-upload", name)
		candidates = append(candidates, candidate{id: id, raw: item.RelativePath, sz: item.SizeBytes})
		if _, ok := seenID[id]; !ok {
			seenID[id] = struct{}{}
			ids = append(ids, id)
		}
	}
	if len(ids) == 0 {
		writeJSON(w, 200, object{"existing": []string{}})
		return nil
	}
	type storedTrack struct {
		sizeBytes    int64
		relativePath string
	}
	rows, err := s.db.Query(ctx, `SELECT id,size_bytes,relative_path FROM tracks
		WHERE library_id=$1 AND id=ANY($2) AND NOT trashed AND coalesce(metadata->>'status','available')='available'`, library, ids)
	if err != nil {
		return err
	}
	found := map[string]storedTrack{}
	for rows.Next() {
		var id, rel string
		var sz int64
		if err := rows.Scan(&id, &sz, &rel); err != nil {
			rows.Close()
			return err
		}
		found[id] = storedTrack{sizeBytes: sz, relativePath: rel}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	existing := []string{}
	seenRaw := map[string]struct{}{}
	for _, cand := range candidates {
		if _, dup := seenRaw[cand.raw]; dup {
			continue
		}
		match, ok := found[cand.id]
		if !ok || match.sizeBytes != cand.sz {
			continue
		}
		info, err := storage.Stat(match.relativePath)
		if err != nil || !info.Mode().IsRegular() {
			continue
		}
		seenRaw[cand.raw] = struct{}{}
		existing = append(existing, cand.raw)
	}
	writeJSON(w, 200, object{"existing": existing})
	return nil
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

type bufferedSidecar struct {
	name string
	data []byte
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
	mr, err := r.MultipartReader()
	if err != nil {
		return failure(422, "invalid_request")
	}
	// Stream straight into a temp directory on the media volume so local copy-mode
	// libraries can hardlink instead of copying large audio files multiple times.
	temp, err := os.MkdirTemp(s.media.Name(), "wildstring-upload-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(temp)

	const (
		maxAudioBytes  = int64(500 << 20)
		maxLyricsBytes = int64(512 << 10)
		maxCoverBytes  = int64(8 << 20)
		maxFieldBytes  = int64(64 << 10)
	)
	form := map[string][]string{}
	sidecars := map[string]bufferedSidecar{}
	var (
		hasFile     bool
		rawFileName string
		stagedPath  string
		fileSize    int64
	)
	hash := sha256.New()
	for {
		part, err := mr.NextPart()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			var limit *http.MaxBytesError
			if errors.As(err, &limit) {
				return failure(413, "file_too_large")
			}
			return failure(422, "invalid_request")
		}
		field := part.FormName()
		filename := part.FileName()
		if filename == "" {
			data, readErr := io.ReadAll(io.LimitReader(part, maxFieldBytes+1))
			_ = part.Close()
			if readErr != nil {
				var limit *http.MaxBytesError
				if errors.As(readErr, &limit) {
					return failure(413, "file_too_large")
				}
				return failure(422, "invalid_request")
			}
			if int64(len(data)) > maxFieldBytes {
				return failure(422, "invalid_request")
			}
			form[field] = append(form[field], string(data))
			continue
		}
		switch field {
		case "file":
			if hasFile {
				_ = part.Close()
				return failure(422, "invalid_request")
			}
			hasFile = true
			rawFileName = filename
			out, createErr := os.CreateTemp(temp, ".stream-*")
			if createErr != nil {
				_ = part.Close()
				return createErr
			}
			stagedPath = out.Name()
			n, copyErr := io.Copy(io.MultiWriter(out, hash), io.LimitReader(part, maxAudioBytes+1))
			closeErr := errors.Join(out.Close(), part.Close())
			if copyErr != nil {
				var limit *http.MaxBytesError
				if errors.As(copyErr, &limit) {
					return failure(413, "file_too_large")
				}
				return copyErr
			}
			if closeErr != nil {
				return closeErr
			}
			if n > maxAudioBytes {
				return failure(413, "file_too_large")
			}
			fileSize = n
		case "lyrics", "cover":
			if _, exists := sidecars[field]; exists {
				_ = part.Close()
				return failure(422, "invalid_request")
			}
			maxBytes := maxLyricsBytes
			if field == "cover" {
				maxBytes = maxCoverBytes
			}
			data, readErr := io.ReadAll(io.LimitReader(part, maxBytes+1))
			_ = part.Close()
			if readErr != nil {
				var limit *http.MaxBytesError
				if errors.As(readErr, &limit) {
					return failure(413, "file_too_large")
				}
				return failure(422, "invalid_request")
			}
			if int64(len(data)) > maxBytes {
				return failure(413, "file_too_large")
			}
			sidecars[field] = bufferedSidecar{name: filename, data: data}
		default:
			_ = part.Close()
			return failure(422, "invalid_request")
		}
	}
	formValue := func(key string) string {
		if values := form[key]; len(values) > 0 {
			return values[0]
		}
		return ""
	}
	intent := formValue("intent")
	if (intent != "" && intent != "add") || len(form["intent"]) > 1 || !hasFile {
		return failure(422, "invalid_request")
	}
	addOnly = addOnly || intent == "add"
	if addOnly {
		if remoteAccount != nil {
			return failure(409, "local_copy_required")
		}
		for field := range form {
			if (field == "relative_path" && !bearer) || strings.HasPrefix(field, "override_") {
				return failure(403, "permission_denied")
			}
			if field == "lyrics" || field == "cover" {
				return failure(422, "invalid_"+field)
			}
		}
	} else {
		if _, hasCover := sidecars["cover"]; hasCover {
			return failure(422, "invalid_request")
		}
		if _, hasLyrics := sidecars["lyrics"]; hasLyrics && !bearer {
			return failure(422, "invalid_request")
		}
	}
	name := strings.ReplaceAll(strings.TrimSpace(formValue("relative_path")), "\\", "/")
	if name == "" || addOnly {
		name = rawFileName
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
	if fileSize == 0 {
		return failure(422, "invalid_file")
	}
	if lyrics && fileSize > 1<<20 {
		return failure(413, "file_too_large")
	}
	targetPath := filepath.Join(temp, target)
	if err := os.MkdirAll(filepath.Dir(targetPath), 0700); err != nil {
		return err
	}
	if err := os.Rename(stagedPath, targetPath); err != nil {
		return err
	}
	source, err := os.OpenRoot(temp)
	if err != nil {
		return err
	}
	defer source.Close()
	if !addOnly && len(sidecars) > 0 {
		if remoteAccount != nil || lyrics {
			return failure(422, "invalid_lyrics")
		}
		if err := stageBufferedMusicSidecars(source, name, sidecars); err != nil {
			return err
		}
	}
	if remoteAccount != nil {
		drive := s.drive()
		return drive.uploadDriveMusic(w, r, u, library, *remoteAccount, *remoteFolder, source, name, fileSize, lyrics)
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
	digest := hex.EncodeToString(hash.Sum(nil))
	var before string
	var newPath bool
	if addOnly {
		if err := stageBufferedMusicSidecars(source, name, sidecars); err != nil {
			return err
		}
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
		newPath = errors.Is(err, pgx.ErrNoRows)
		if err != nil && !newPath {
			return err
		}
	}
	dest, err := s.openMusicImportTarget(ctx, library)
	if err != nil {
		return err
	}
	defer dest.release()
	if newPath {
		rows, err := s.db.Query(ctx, `SELECT id,relative_path FROM tracks
			WHERE library_id=$1 AND source_sha256=$2 AND NOT trashed
			AND coalesce(metadata->>'status','available')='available'`, library, digest)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var existingID, rel string
			if err := rows.Scan(&existingID, &rel); err != nil {
				return err
			}
			if info, err := dest.storage.Stat(rel); err == nil && info.Mode().IsRegular() {
				writeJSON(w, 200, object{"id": existingID, "status": "duplicate", "target_path": rel})
				return nil
			}
		}
		if err := rows.Err(); err != nil {
			return err
		}
	}
	tags := importOverrides{addOnly: addOnly, artist: trimText(formValue("override_artist"), 256), album: trimText(formValue("override_album"), 256)}
	if sameDevice(temp, dest.managed) {
		tags.hardlinkSource = source
	}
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
	} else {
		s.providerWake.notify()
	}
	writeJSON(w, 200, object{"id": id, "status": status, "target_path": imported})
	return nil
}

func sameDevice(a, b string) bool {
	infoA, errA := os.Stat(a)
	infoB, errB := os.Stat(b)
	if errA != nil || errB != nil {
		return false
	}
	statA, okA := infoA.Sys().(*syscall.Stat_t)
	statB, okB := infoB.Sys().(*syscall.Stat_t)
	return okA && okB && statA.Dev == statB.Dev
}

func stageBufferedMusicSidecars(source *os.Root, name string, sidecars map[string]bufferedSidecar) error {
	stem := strings.TrimSuffix(name, path.Ext(name))
	for field, item := range sidecars {
		base := strings.TrimSuffix(item.name, path.Ext(item.name))
		ext := strings.ToLower(path.Ext(item.name))
		match := strings.EqualFold(base, filepath.Base(stem))
		if item.name == "" || !filepath.IsLocal(item.name) {
			return failure(422, "invalid_"+field)
		}
		switch field {
		case "lyrics":
			if !match || (ext != ".lrc" && ext != ".lryc" && ext != ".txt") {
				return failure(422, "invalid_lyrics")
			}
			if len(item.data) > 512<<10 {
				return failure(413, "file_too_large")
			}
		case "cover":
			albumArt := slices.Contains([]string{"cover", "folder", "front"}, strings.ToLower(base))
			if (!match && !albumArt) || (ext != ".jpg" && ext != ".jpeg" && ext != ".png") {
				return failure(422, "invalid_cover")
			}
			if len(item.data) > 8<<20 {
				return failure(413, "file_too_large")
			}
			if !validMusicCover(item.data) {
				return failure(422, "invalid_cover")
			}
		default:
			return failure(422, "invalid_request")
		}
		if err := source.WriteFile(filepath.Join(filepath.Dir(name), item.name), item.data, 0600); err != nil {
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
