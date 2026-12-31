package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"

	"github.com/jackc/pgx/v5"
)

func (s *server) musicSourceList(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT ms.id,ms.root FROM music_sources ms JOIN libraries l ON l.id=ms.library_id WHERE `+allowedLibrary+` AND `+canManageMusic+` AND ($3='' OR l.id=$3) ORDER BY ms.root`, u.ID, u.Profile, selectedLibrary(r))
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, root string
		if err := rows.Scan(&id, &root); err != nil {
			return err
		}
		var display any
		if u.Profile == "owner" {
			display = root
		}
		items = append(items, object{"id": id, "name": filepath.Base(root), "path": display, "read_only": true})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) resolveMusicSource(r *http.Request, u user, id, sub string) (string, error) {
	if id == "" || sub == "" || !fs.ValidPath(sub) {
		return "", failure(422, "invalid_source_folder")
	}
	var root string
	err := s.db.QueryRow(r.Context(), `SELECT ms.root FROM music_sources ms JOIN libraries l ON l.id=ms.library_id WHERE `+allowedLibrary+` AND `+canManageMusic+` AND ($3='' OR l.id=$3) AND ms.id=$4`, u.ID, u.Profile, selectedLibrary(r), id).Scan(&root)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", failure(404, "source_not_found")
	}
	if err != nil {
		return "", err
	}
	if _, err = validateMusicSource(root, s.media.Name()); err != nil {
		return "", failure(404, "source_folder_not_found")
	}
	source, err := os.OpenRoot(root)
	if err != nil {
		return "", failure(404, "source_folder_not_found")
	}
	defer source.Close()
	current := "."
	if sub != "." {
		for _, part := range strings.Split(sub, "/") {
			current = path.Join(current, part)
			info, err := source.Lstat(current)
			if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
				return "", failure(404, "source_folder_not_found")
			}
		}
	}
	return root, nil
}
func (s *server) musicSourceFolders(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	id, sub := r.URL.Query().Get("source_id"), r.URL.Query().Get("path")
	if sub == "" {
		sub = "."
	}
	root, err := s.resolveMusicSource(r, u, id, sub)
	if err != nil {
		return err
	}
	source, err := os.OpenRoot(root)
	if err != nil {
		return failure(404, "source_folder_not_found")
	}
	defer source.Close()
	entries, err := fs.ReadDir(source.FS(), sub)
	if err != nil {
		return failure(404, "source_folder_not_found")
	}
	items := []object{}
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), ".") || entry.Type()&os.ModeSymlink != 0 {
			continue
		}
		entryPath := path.Join(sub, entry.Name())
		if entry.IsDir() {
			items = append(items, object{"name": entry.Name(), "path": entryPath, "kind": "folder"})
		} else if entry.Type().IsRegular() {
			ext := strings.TrimPrefix(strings.ToLower(filepath.Ext(entry.Name())), ".")
			items = append(items, object{"name": entry.Name(), "path": entryPath, "kind": "file", "importable": mediaTypes[ext].media != "", "pending": false})
		}
	}
	sort.Slice(items, func(i, j int) bool {
		a, b := items[i], items[j]
		if a["kind"] != b["kind"] {
			return a["kind"] == "folder"
		}
		return strings.ToLower(a["name"].(string)) < strings.ToLower(b["name"].(string))
	})
	writeJSON(w, 200, object{"source_id": id, "path": sub, "items": items})
	return nil
}
func (s *server) musicImportPreview(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	var body struct {
		SourceID string `json:"source_id"`
		Path     string `json:"path"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	root, err := s.resolveMusicSource(r, u, body.SourceID, body.Path)
	if err != nil {
		return err
	}
	source, err := os.OpenRoot(root)
	if err != nil {
		return failure(404, "source_folder_not_found")
	}
	defer source.Close()
	files := []string{}
	pending := []string{}
	settings, err := readMusicIntakeSettings(r, s.db, selectedLibrary(r))
	if err != nil {
		return err
	}
	err = fs.WalkDir(source.FS(), body.Path, func(name string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if entry.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if name != body.Path && strings.HasPrefix(entry.Name(), ".") {
			if entry.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if !entry.Type().IsRegular() {
			return nil
		}
		low := strings.ToLower(name)
		for _, suffix := range settings.DownloadPolicy.PartialSuffixes {
			if strings.HasSuffix(low, suffix) {
				pending = append(pending, name)
				return nil
			}
		}
		ext := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
		if mediaTypes[ext].media != "" {
			files = append(files, name)
			if len(files) > 10000 {
				return failure(422, "source_preview_too_large")
			}
		}
		return nil
	})
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"source_id": body.SourceID, "path": body.Path, "files": files, "count": len(files), "pending_markers": pending})
	return nil
}
func (s *server) musicImportSelection(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		SourceID string `json:"source_id"`
		Path     string `json:"path"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	data, err := json.Marshal(object{"kind": "import", "full": false, "source_id": body.SourceID, "path": body.Path})
	if err != nil {
		return err
	}
	r.Body = io.NopCloser(bytes.NewReader(data))
	return s.createMusicJob(w, r, u)
}
func musicDirectory(path string, expose bool) object {
	shown := ""
	if expose {
		shown = path
	}
	var stat syscall.Statfs_t
	info, err := os.Stat(path)
	available := err == nil && info.IsDir()
	var free, total any
	if available && syscall.Statfs(path, &stat) == nil {
		free = stat.Bavail * uint64(stat.Bsize)
		total = stat.Blocks * uint64(stat.Bsize)
	}
	return object{"path": shown, "available": available, "free_bytes": free, "total_bytes": total}
}
func (s *server) musicOverview(w http.ResponseWriter, r *http.Request, u user) error {
	selected := selectedLibrary(r)
	if selected == "" {
		if err := userOwner(u); err != nil {
			return err
		}
	} else if err := musicManager(r.Context(), s.db, u, selected); err != nil {
		return err
	}
	var id, name string
	var version int
	var writeback bool
	err := s.db.QueryRow(r.Context(), `SELECT l.id,l.name,l.version,
        NOT EXISTS(SELECT FROM drive_music_libraries WHERE library_id=l.id)
        AND NOT EXISTS(SELECT FROM music_library_storage WHERE library_id=l.id AND mode<>'copy')
        FROM libraries l WHERE `+allowedLibrary+` AND `+canManageMusic+` AND l.id=$3`, u.ID, u.Profile, selected).Scan(&id, &name, &version, &writeback)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	configured := err == nil
	if selected != "" && !configured {
		return failure(404, "library_not_found")
	}
	var tracks, unavailable, albums, artists int
	var size int64
	var root *string
	var active *string
	var scan json.RawMessage
	if configured {
		if err := s.db.QueryRow(r.Context(), `SELECT count(*),count(*) FILTER(WHERE metadata->>'status'<>'available'),coalesce(sum(size_bytes),0),count(DISTINCT nullif(metadata->>'album_id','')) FILTER (WHERE metadata->>'status'='available') FROM tracks WHERE library_id=$1 AND NOT trashed`, id).Scan(&tracks, &unavailable, &size, &albums); err != nil {
			return err
		}
		if err := s.db.QueryRow(r.Context(), `SELECT count(DISTINCT ta.artist_id) FROM track_artists ta JOIN tracks t ON t.id=ta.track_id WHERE t.library_id=$1 AND NOT t.trashed AND t.metadata->>'status'='available'`, id).Scan(&artists); err != nil {
			return err
		}
		_ = s.db.QueryRow(r.Context(), "SELECT root FROM music_sources WHERE library_id=$1 ORDER BY root LIMIT 1", id).Scan(&root)
		_ = s.db.QueryRow(r.Context(), "SELECT id FROM music_jobs WHERE library_id=$1 AND status IN ('queued','running') LIMIT 1", id).Scan(&active)
		_ = s.db.QueryRow(r.Context(), `SELECT `+musicScanReport+` FROM music_jobs j WHERE library_id=$1 AND result IS NOT NULL AND (kind='scan' OR result->'scan' IS NOT NULL) ORDER BY created_at DESC LIMIT 1`, id).Scan(&scan)
	}
	absent := object{"path": "", "available": false, "free_bytes": nil, "total_bytes": nil}
	var source, library any = absent, absent
	if configured {
		storage, release, _, err := s.musicStorageRoot(r.Context(), id)
		if err != nil {
			return err
		}
		library = musicDirectory(storage.Name(), u.Profile == "owner")
		release()
		if root != nil {
			source = musicDirectory(*root, u.Profile == "owner")
		}
	}
	host, portText, err := net.SplitHostPort(resolveListenAddr())
	if err != nil {
		return err
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		return err
	}
	dataDir := s.dataDir
	if dataDir == "" {
		dataDir = s.media.Name()
	}
	var last any
	if len(scan) > 0 {
		last = scan
	}
	writeJSON(w, 200, object{
		"library_configured": configured, "active_job": active, "version": appVersion(), "build": buildInfo(), "schema_version": schemaVersion,
		"preferences": object{"name": name, "version": max(version, 1)},
		"counts":      object{"tracks": tracks, "unavailable": unavailable, "size_bytes": size},
		"albums":      albums, "artists": artists, "storage_backend": "local", "source": source, "library": library,
		"data": musicDirectory(dataDir, u.Profile == "owner"), "last_scan": last,
		"deployment": object{"host": host, "port": port, "cookie_secure": s.secureCookie, "connection_policy": sessionPolicy(r), "source_readonly": true, "metadata_writeback": writeback},
	})
	return nil
}
func (s *server) updateMusicPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Name    string `json:"name"`
		Version int    `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Name = strings.TrimSpace(body.Name)
	if body.Name == "" || len([]rune(body.Name)) > 120 || body.Version < 1 {
		return failure(422, "invalid_library_name")
	}
	id := selectedLibrary(r)
	if id == "" {
		return failure(409, "music_library_required")
	}
	var version int
	err := s.db.QueryRow(r.Context(), "UPDATE libraries SET name=$2,version=version+1 WHERE id=$1 AND version=$3 RETURNING version", id, body.Name, body.Version).Scan(&version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "library_version_conflict")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"name": body.Name, "version": version})
	return nil
}
