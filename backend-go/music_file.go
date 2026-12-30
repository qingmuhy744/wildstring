package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

func (s *server) registerMusicFiles(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/tracks/{track}/file-info", s.protected(s.musicFileInfo))
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/file-info", s.protected(s.manageMusicFileInfo))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/reorganize-file", s.protected(s.reorganizeMusicFile))
}

var reservedMusicName = regexp.MustCompile(`(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?$`)

func musicPathComponent(value, fallback string) string {
	value = norm.NFKC.String(value)
	var b strings.Builder
	for _, r := range value {
		if unicode.IsControl(r) || strings.ContainsRune(`<>:"/\\|?*`, r) {
			b.WriteRune('_')
		} else {
			b.WriteRune(r)
		}
	}
	value = strings.Trim(strings.TrimSpace(b.String()), ".")
	if value == "" || value == "." || value == ".." {
		value = fallback
	}
	if reservedMusicName.MatchString(value) {
		value = "_" + value
	}
	for len([]byte(value)) > 180 {
		value = string([]rune(value)[:len([]rune(value))-1])
	}
	return value
}
func suggestedMusicPath(library string, t trackRecord) (string, bool) {
	var meta struct {
		Title        string   `json:"title"`
		TitleSource  string   `json:"title_source"`
		Album        string   `json:"album"`
		Artists      []string `json:"artists"`
		AlbumArtists []string `json:"album_artists"`
		Disc         *int     `json:"disc_number"`
		Track        *int     `json:"track_number"`
	}
	_ = json.Unmarshal(t.Metadata, &meta)
	artist := ""
	if len(meta.AlbumArtists) > 0 {
		artist = meta.AlbumArtists[0]
	} else if len(meta.Artists) > 0 {
		artist = meta.Artists[0]
	}
	complete := strings.TrimSpace(artist) != "" && strings.TrimSpace(meta.Album) != "" && strings.TrimSpace(meta.Title) != "" && meta.TitleSource != "filename"
	artist = musicPathComponent(artist, "未知艺人")
	album := musicPathComponent(meta.Album, "未命名专辑")
	title := musicPathComponent(meta.Title, "未命名歌曲")
	disc := 1
	if meta.Disc != nil {
		disc = *meta.Disc
	}
	number := "未编号"
	if meta.Track != nil {
		number = fmt.Sprintf("%02d", *meta.Track)
	}
	return filepath.Join("imported", importID(library), artist, album, fmt.Sprintf("CD%02d", disc), number+" - "+title+filepath.Ext(t.RelativePath)), complete
}
func (s *server) musicFileInfo(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("track")
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	var meta struct {
		LibraryID string `json:"library_id"`
		Source    string `json:"relative_path"`
	}
	if err = json.Unmarshal(t.Metadata, &meta); err != nil {
		return err
	}
	binding := s.lookupTrackSourcePath(r.Context(), id)
	sourceName := filepath.Base(meta.Source)
	if binding != "" {
		sourceName = filepath.Base(binding)
	}
	if sourceName == "." || sourceName == "" {
		sourceName = filepath.Base(t.RelativePath)
	}
	storage, release, _, err := s.musicStorageRoot(r.Context(), t.LibraryID)
	if err != nil {
		return err
	}
	defer release()
	fileExists := false
	f, e := storage.Open(t.RelativePath)
	if e == nil {
		info, e := f.Stat()
		fileExists = e == nil && info.Mode().IsRegular()
		f.Close()
	}
	suggested, _ := suggestedMusicPath(t.LibraryID, t)
	var absolute, full, root, sourcePath any
	if u.Profile == "owner" {
		root = storage.Name()
		absolute = filepath.Join(storage.Name(), t.RelativePath)
		full = absolute
		if binding != "" {
			sourcePath = binding
		} else {
			rows, e := s.db.Query(r.Context(), "SELECT root FROM music_sources WHERE library_id=$1", meta.LibraryID)
			if e != nil {
				return e
			}
			for rows.Next() {
				var source string
				if e := rows.Scan(&source); e != nil {
					rows.Close()
					return e
				}
				if importID(meta.LibraryID, source, meta.Source) == id {
					sourcePath = filepath.Join(source, meta.Source)
					break
				}
			}
			e = rows.Err()
			rows.Close()
			if e != nil {
				return e
			}
		}
	}
	writeJSON(w, 200, object{"track_id": id, "format": t.Format, "size_bytes": t.Size, "path": t.RelativePath, "source_path": sourcePath, "source_filename": sourceName, "absolute_path": absolute, "full_path": full, "library_root": root, "suggested_path": suggested, "in_sync": t.RelativePath == suggested, "file_exists": fileExists})
	return nil
}
func (s *server) manageMusicFileInfo(w http.ResponseWriter, r *http.Request, u user) error {
	if _, err := findEditableTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track")); err != nil {
		return err
	}
	return s.musicFileInfo(w, r, u)
}
func (s *server) reorganizeMusicFile(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("track")
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	if err = musicManager(r.Context(), s.db, u, t.LibraryID); err != nil {
		return err
	}
	if strings.HasPrefix(t.RelativePath, "gdrive/") {
		return failure(409, "remote_storage_read_only")
	}
	if t.Status != "available" {
		return failure(409, "track_unavailable")
	}
	suggested, _ := suggestedMusicPath(t.LibraryID, t)
	if suggested == t.RelativePath {
		writeJSON(w, 200, object{"status": "already_organized", "changed": false, "old_path": t.RelativePath, "new_path": suggested, "moved_sidecars": []string{}})
		return nil
	}
	ctx := r.Context()
	storage, release, _, err := s.musicStorageRoot(ctx, t.LibraryID)
	if err != nil {
		return err
	}
	defer release()
	files, err := musicMoveFiles(storage, t, suggested)
	if err != nil {
		return err
	}
	moved, err := s.moveMusicTrack(ctx, storage, id, t, files)
	if moved != nil {
		_, _ = s.writeMusicPortable(ctx, t.LibraryID, map[string]bool{musicAlbumFolder(t.RelativePath): true, musicAlbumFolder(suggested): true})
		removeEmptyMusicFolders(storage, t.LibraryID, filepath.Dir(t.RelativePath))
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "organized", "changed": true, "old_path": t.RelativePath, "new_path": suggested, "moved_sidecars": moved})
	return nil
}

func removeEmptyMusicFolders(storage *os.Root, library, dir string) {
	root := filepath.Join("imported", importID(library))
	for ; dir != "." && dir != "imported" && dir != root; dir = filepath.Dir(dir) {
		if err := storage.Remove(dir); err != nil {
			break
		}
	}
}

type musicMoveFile struct{ from, to string }

func musicMoveFiles(storage *os.Root, t trackRecord, suggested string) ([]musicMoveFile, error) {
	actual := t.RelativePath
	info, err := storage.Lstat(actual)
	if err != nil || !info.Mode().IsRegular() || info.Size() != t.Size || info.ModTime().UnixNano() != t.Mtime {
		return nil, failure(409, "track_changed")
	}
	files := []musicMoveFile{{actual, suggested}}
	oldStem := strings.TrimSuffix(actual, filepath.Ext(actual))
	newStem := strings.TrimSuffix(suggested, filepath.Ext(suggested))
	for _, ext := range []string{".lrc", ".lryc", ".txt"} {
		info, e := storage.Lstat(oldStem + ext)
		if errors.Is(e, fs.ErrNotExist) {
			continue
		}
		if e != nil || !info.Mode().IsRegular() {
			return nil, failure(409, "managed_copy_unavailable")
		}
		files = append(files, musicMoveFile{oldStem + ext, newStem + ext})
	}
	return files, nil
}

// A non-nil result means the new path committed even if removing the old link failed.
func (s *server) moveMusicTrack(ctx context.Context, storage *os.Root, id string, t trackRecord, files []musicMoveFile) ([]string, error) {
	suggested := files[0].to
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	var current trackRecord
	var existingHash *string
	err = tx.QueryRow(ctx, `SELECT relative_path,size_bytes,mtime_ns,source_sha256,metadata FROM tracks
	  WHERE id=$1 AND library_id=$2 AND NOT trashed AND metadata->>'status'='available' FOR UPDATE`, id, t.LibraryID).Scan(&current.RelativePath, &current.Size, &current.Mtime, &existingHash, &current.Metadata)
	if err != nil {
		return nil, err
	}
	target, _ := suggestedMusicPath(t.LibraryID, current)
	if current.RelativePath != t.RelativePath || current.Size != t.Size || current.Mtime != t.Mtime || target != suggested {
		return nil, failure(409, "track_changed")
	}
	if err = storage.MkdirAll(filepath.Dir(suggested), 0700); err != nil {
		return nil, failure(409, "managed_path_unavailable")
	}
	linked := []string{}
	cleanup := func() {
		for _, name := range linked {
			_ = storage.Remove(name)
		}
	}
	for _, item := range files {
		if err := storage.Link(item.from, item.to); err != nil {
			cleanup()
			if errors.Is(err, fs.ErrExist) {
				return nil, failure(409, "managed_path_conflict")
			}
			return nil, failure(409, "managed_copy_unavailable")
		}
		linked = append(linked, item.to)
	}
	if existingHash == nil {
		base := strings.TrimSuffix(filepath.Base(t.RelativePath), filepath.Ext(t.RelativePath))
		prefix := id + "-"
		if strings.HasPrefix(base, prefix) && len(strings.TrimPrefix(base, prefix)) == 64 {
			hash := strings.TrimPrefix(base, prefix)
			if _, e := strconv.ParseUint(hash[:16], 16, 64); e == nil {
				existingHash = &hash
			}
		}
	}
	if _, err = tx.Exec(ctx, "UPDATE tracks SET relative_path=$2,source_sha256=coalesce(source_sha256,$3) WHERE id=$1", id, suggested, existingHash); err != nil {
		cleanup()
		return nil, err
	}
	if err = tx.Commit(ctx); err != nil {
		cleanup()
		return nil, err
	}
	moved := []string{}
	for _, item := range files {
		if err := storage.Remove(item.from); err != nil && !errors.Is(err, os.ErrNotExist) {
			return moved, err
		}
		if item.from != t.RelativePath {
			moved = append(moved, item.to)
		}
	}
	return moved, nil
}
