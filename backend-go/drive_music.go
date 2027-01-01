package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

const driveFilesURL = "https://www.googleapis.com/drive/v3/files"
const driveFolderMIME = "application/vnd.google-apps.folder"

var driveIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,256}$`)

type driveFile struct {
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	MIME    string   `json:"mimeType"`
	Size    string   `json:"size"`
	Version string   `json:"version"`
	Trashed bool     `json:"trashed"`
	Parents []string `json:"parents,omitempty"`
}

func (d *driveService) request(r *http.Request, a driveAccount, method, address string, body io.Reader, contentType string) (*http.Response, error) {
	driveMutex.Lock()
	token, err := d.token(r, a, false)
	driveMutex.Unlock()
	if err != nil {
		return nil, err
	}
	makeRequest := func(access string) (*http.Request, error) {
		req, err := http.NewRequestWithContext(r.Context(), method, address, body)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Authorization", "Bearer "+access)
		if contentType != "" {
			req.Header.Set("Content-Type", contentType)
		}
		return req, nil
	}
	req, err := makeRequest(token.AccessToken)
	if err != nil {
		return nil, err
	}
	response, err := d.client.Do(req)
	if err != nil {
		return nil, failure(503, "remote_storage_unavailable")
	}
	if response.StatusCode == 401 && body == nil {
		response.Body.Close()
		driveMutex.Lock()
		token, err = d.token(r, a, true)
		driveMutex.Unlock()
		if err != nil {
			return nil, err
		}
		req, err = makeRequest(token.AccessToken)
		if err != nil {
			return nil, err
		}
		response, err = d.client.Do(req)
		if err != nil {
			return nil, failure(503, "remote_storage_unavailable")
		}
	}
	return response, nil
}
func (d *driveService) driveJSON(r *http.Request, a driveAccount, method, address string, body any, out any) error {
	var reader io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return err
		}
		reader = bytes.NewReader(data)
	}
	response, err := d.request(r, a, method, address, reader, "application/json")
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return driveHTTPError(response.StatusCode)
	}
	if json.NewDecoder(io.LimitReader(response.Body, 4<<20)).Decode(out) != nil {
		return failure(503, "remote_storage_invalid_response")
	}
	return nil
}
func (d *driveService) createMusicLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		Collection      string `json:"collection"`
		Name            string `json:"name"`
		AccountID       string `json:"account_id"`
		FolderID        string `json:"folder_id"`
		CacheMaxMB      *int   `json:"cache_max_mb"`
		InitialMemberID string `json:"initial_member_id"`
		AutoPair        bool   `json:"auto_pair"`
	}
	b.AutoPair = true
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	b.Name = strings.TrimSpace(b.Name)
	if b.Collection != "music" && b.Collection != "books" {
		return failure(422, "invalid_request")
	}
	if b.Name == "" || len([]rune(b.Name)) > 100 || (b.CacheMaxMB != nil && (*b.CacheMaxMB < 0 || *b.CacheMaxMB > 1048576)) {
		return failure(422, "invalid_request")
	}
	a, err := d.account(r, b.AccountID)
	if err != nil {
		return err
	}
	if a.Status != "connected" {
		return failure(503, "remote_storage_auth_required")
	}
	folder, err := d.driveStorageFolder(r, a, b.FolderID, b.Name)
	if err != nil {
		return err
	}
	idBytes := make([]byte, 16)
	if _, err = rand.Read(idBytes); err != nil {
		return err
	}
	id := fmt.Sprintf("%x", idBytes)
	tx, err := d.s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if b.Collection == "music" {
		_, err = tx.Exec(r.Context(), `INSERT INTO libraries(id,name,enabled) VALUES($1,$2,true)`, id, b.Name)
	} else {
		_, err = tx.Exec(r.Context(), `INSERT INTO book_libraries(id,name,auto_pair) VALUES($1,$2,$3)`, id, b.Name, b.AutoPair)
	}
	if err != nil {
		return err
	}
	if err = grantInitialManager(r.Context(), tx, strings.TrimSuffix(b.Collection, "s"), id, b.InitialMemberID, u); err != nil {
		return err
	}
	cache := 2048
	if b.CacheMaxMB != nil {
		cache = *b.CacheMaxMB
	}
	if b.Collection == "music" {
		_, err = tx.Exec(r.Context(), `INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name,cache_max_mb) VALUES($1,$2,$3,$4,$5)`, id, a.ID, folder.ID, folder.Name, cache)
	} else {
		_, err = tx.Exec(r.Context(), `INSERT INTO drive_book_libraries(library_id,account_id,root_folder_id,root_folder_name,cache_max_mb) VALUES($1,$2,$3,$4,$5)`, id, a.ID, folder.ID, folder.Name, cache)
	}
	if err != nil {
		return failure(409, "remote_storage_folder_already_bound")
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 201, object{"id": id, "storage_backend": "gdrive", "remote": object{"collection": b.Collection, "library_id": id, "account_id": a.ID, "root_folder_name": folder.Name, "last_synced_at": nil, "cache_max_mb": cache, "cache_used_bytes": 0, "scope_mode": a.ScopeMode, "account_status": a.Status, "last_error": nil}})
	return nil
}
func (d *driveService) driveMedia(r *http.Request, a driveAccount, id, rangeHeader string) (*http.Response, error) {
	if !driveIDPattern.MatchString(id) {
		return nil, failure(404, "track_not_found")
	}
	driveMutex.Lock()
	token, err := d.token(r, a, false)
	driveMutex.Unlock()
	if err != nil {
		return nil, err
	}
	do := func(access string) (*http.Response, error) {
		req, err := http.NewRequestWithContext(r.Context(), "GET", driveFilesURL+"/"+id+"?alt=media", nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Authorization", "Bearer "+access)
		if rangeHeader != "" {
			req.Header.Set("Range", rangeHeader)
		}
		client := *d.client
		client.Timeout = 0
		return client.Do(req)
	}
	response, err := do(token.AccessToken)
	if err != nil {
		return nil, failure(503, "remote_storage_unavailable")
	}
	if response.StatusCode == 401 {
		response.Body.Close()
		driveMutex.Lock()
		token, err = d.token(r, a, true)
		driveMutex.Unlock()
		if err != nil {
			return nil, err
		}
		response, err = do(token.AccessToken)
		if err != nil {
			return nil, failure(503, "remote_storage_unavailable")
		}
	}
	return response, nil
}
func (d *driveService) probeDriveFile(r *http.Request, a driveAccount, file driveFile) (object, error) {
	response, err := d.driveMedia(r, a, file.ID, "")
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		return nil, driveHTTPError(response.StatusCode)
	}
	if err = d.s.media.MkdirAll("drive-tmp", 0700); err != nil {
		return nil, err
	}
	f, err := os.CreateTemp(filepath.Join(d.s.media.Name(), "drive-tmp"), "probe-*")
	if err != nil {
		return nil, err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if _, err = io.Copy(f, io.LimitReader(response.Body, 1<<30+1)); err != nil {
		return nil, err
	}
	if _, err = f.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	return readDriveMusicTags(r, f, file)
}

func readDriveMusicTags(r *http.Request, tagFile *os.File, file driveFile) (object, error) {
	info, err := tagFile.Stat()
	if err != nil {
		return nil, err
	}
	if info.Size() > 1<<30 {
		return nil, failure(422, "remote_storage_file_too_large")
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	probeCmd := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", "/dev/fd/3")
	probeCmd.ExtraFiles = []*os.File{tagFile}
	data, err := probeCmd.Output()
	if err != nil {
		return nil, failure(422, "audio_probe_failed")
	}
	var probe probeResult
	if json.Unmarshal(data, &probe) != nil {
		return nil, failure(422, "audio_probe_failed")
	}
	duration, err := strconv.ParseFloat(probe.Format.Duration, 64)
	if err != nil || duration <= 0 || duration > 86400 {
		return nil, failure(422, "audio_probe_failed")
	}
	format := strings.TrimPrefix(strings.ToLower(filepath.Ext(file.Name)), ".")
	tags := readMusicAudioTags(tagFile, format, probe.Format.Tags)
	artist := tags.first("artist")
	albumArtist := tags.first("album_artist", "albumartist")
	if albumArtist == "" {
		albumArtist = artist
	}
	authors, albumAuthors := tags.artistLists()
	album := tags.first("album")
	albumID := ""
	if album != "" {
		albumID = importID("gdrive-album", normalize(album), normalize(albumArtist))
	}
	var channels, rate int
	codec := ""
	for _, stream := range probe.Streams {
		if stream.Type == "audio" {
			channels = stream.Channels
			rate, _ = strconv.Atoi(stream.SampleRate)
			codec = stream.Codec
			break
		}
	}
	if channels < 1 {
		return nil, failure(422, "audio_probe_failed")
	}
	digest := sha256.New()
	if _, err := io.Copy(digest, io.NewSectionReader(tagFile, 0, info.Size())); err != nil {
		return nil, err
	}
	bitrate, _ := strconv.Atoi(probe.Format.BitRate)
	metadata := object{"album": album, "album_id": albumID, "album_sort_key": normalize(album), "artists": authors, "album_artists": albumAuthors, "artist_credit": artist, "album_artist_credit": albumArtist, "duration_ms": int64(duration * 1000), "format": format, "codec": codec, "sample_rate": rate, "channels": channels, "bitrate_kbps": bitrate / 1000, "size_bytes": info.Size(), "relative_path": file.Name, "status": "available", "has_cover": false, "added_at": time.Now().UTC()}
	tags.observeTrack(metadata, file.Name)
	metadata["_source_sha256"] = fmt.Sprintf("%x", digest.Sum(nil))
	for key, value := range tags.details() {
		metadata[key] = value
	}
	if raw := tags.first("lyrics", "unsyncedlyrics"); raw != "" {
		if parsed, err := parseMusicLyricsMode(raw, false); err == nil && parsed.Kind != "none" {
			label := "embedded"
			parsed.Source = &label
			metadata["_embedded_lyrics"] = parsed
		}
	}
	if image := readEmbeddedMusicCover(ctx, tagFile, probe); len(image) > 0 {
		metadata["_embedded_cover"] = image
	}
	return metadata, nil
}

var driveSyncMutex sync.Mutex

func (d *driveService) syncMusicLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		Collection string `json:"collection"`
		LibraryID  string `json:"library_id"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	if b.Collection == "books" {
		if err := d.s.requireBookLibraryManager(r, u, b.LibraryID); err != nil {
			return err
		}
		return d.syncDriveBooks(w, r, b.LibraryID)
	}
	if b.Collection != "music" {
		return failure(422, "invalid_request")
	}
	if err := musicManager(r.Context(), d.s.db, u, b.LibraryID); err != nil {
		return err
	}
	driveSyncMutex.Lock()
	defer driveSyncMutex.Unlock()
	var accountID, rootID string
	var cursor *string
	var previous driveTree
	err := d.s.db.QueryRow(r.Context(), `SELECT account_id,root_folder_id,changes_cursor,file_tree FROM drive_music_libraries WHERE library_id=$1`, b.LibraryID).Scan(&accountID, &rootID, &cursor, &previous)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "remote_storage_library_not_found")
	}
	if err != nil {
		return err
	}
	a, err := d.account(r, accountID)
	if err != nil {
		return err
	}
	nextCursor, tree, unchanged, err := d.reconcileDriveTree(r, a, rootID, cursor, previous)
	if err != nil {
		return err
	}
	if unchanged {
		_, err = d.s.db.Exec(r.Context(), `UPDATE drive_music_libraries SET changes_cursor=$2,last_synced_at=now() WHERE library_id=$1`, b.LibraryID, nextCursor)
		if err != nil {
			return err
		}
		writeJSON(w, 200, object{"id": importID("drive-sync", b.LibraryID, time.Now().UTC().Format(time.RFC3339Nano)), "status": "completed", "visited": 0, "added": 0, "updated": 0, "skipped": 0, "errors": 0})
		return nil
	}
	files := []driveFile{}
	paths := driveTreePaths(tree, rootID)
	sidecars := map[string]driveFile{}
	for _, file := range tree {
		ext := strings.ToLower(filepath.Ext(file.Name))
		format := strings.TrimPrefix(ext, ".")
		if mediaTypes[format].media != "" {
			files = append(files, file)
		}
		if ext == ".lrc" || ext == ".txt" {
			stem := drivePathStem(paths[file.ID])
			previous := sidecars[stem]
			if previous.ID == "" || (ext == ".lrc" && !strings.EqualFold(filepath.Ext(previous.Name), ".lrc")) ||
				(strings.EqualFold(ext, filepath.Ext(previous.Name)) && file.ID < previous.ID) {
				sidecars[stem] = file
			}
		}
	}
	sort.Slice(files, func(i, j int) bool { return files[i].ID < files[j].ID })
	added, updated, skipped, failed := 0, 0, 0, 0
	for _, file := range files {
		// Imported libraries retain their original track IDs, including when
		// Drive changes the filename or the recording's version.
		var id, oldVersion, oldStatus, oldLyric, oldPath string
		err = d.s.db.QueryRow(r.Context(), `SELECT f.track_id,f.remote_version,t.metadata->>'status',f.lyric_version,t.metadata->>'relative_path'
			FROM drive_music_files f JOIN tracks t ON t.id=f.track_id WHERE f.library_id=$1 AND f.remote_file_id=$2`,
			b.LibraryID, file.ID).Scan(&id, &oldVersion, &oldStatus, &oldLyric, &oldPath)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		exists := err == nil
		version := file.Version
		if version == "" {
			version = file.Size
		}
		relative := paths[file.ID]
		lyric := sidecars[drivePathStem(relative)]
		lyricVersion := ""
		if lyric.ID != "" {
			lyricVersion = importID(lyric.ID, lyric.Version, lyric.Size)
		}
		if exists && oldVersion == version && oldStatus == "available" && oldLyric == lyricVersion && oldPath == relative {
			skipped++
			continue
		}
		metadata, err := d.probeDriveFile(r, a, file)
		if err != nil {
			failed++
			continue
		}
		metadata["relative_path"] = relative
		metadata["_lyric_version"] = lyricVersion
		isText := strings.EqualFold(filepath.Ext(lyric.Name), ".txt")
		if lyric.ID != "" && (!isText || metadata["_embedded_lyrics"] == nil) {
			data, err := d.downloadDriveLyrics(r, a, lyric.ID)
			if err != nil {
				failed++
				continue
			}
			if parsed, err := parseMusicLyricsMode(string(data), false); err == nil && parsed.Kind != "none" {
				label := "sidecar_lrc"
				if isText {
					label = "sidecar_text"
				}
				parsed.Source = &label
				metadata["_embedded_lyrics"] = parsed
			}
		}
		if _, err := d.saveDriveMusicTrack(r, b.LibraryID, id, file, version, metadata); err != nil {
			return err
		}
		if exists {
			updated++
		} else {
			added++
		}
	}
	ids := make([]string, 0, len(files))
	for _, f := range files {
		ids = append(ids, f.ID)
	}
	_, err = d.s.db.Exec(r.Context(), `UPDATE tracks t SET metadata=jsonb_set(t.metadata,'{status}', '"missing"') FROM drive_music_files f WHERE f.track_id=t.id AND f.library_id=$1 AND NOT(f.remote_file_id=ANY($2::text[]))`, b.LibraryID, ids)
	if err != nil {
		return err
	}
	if failed > 0 {
		nextCursor = ""
	}
	if _, err = d.s.db.Exec(r.Context(), `UPDATE drive_music_libraries SET last_synced_at=now(),changes_cursor=NULLIF($2,''),file_tree=$3 WHERE library_id=$1`, b.LibraryID, nextCursor, tree); err != nil {
		return err
	}
	status := "completed"
	if failed > 0 {
		status = "completed_with_errors"
	}
	if added > 0 {
		d.s.providerWake.notify()
	}
	writeJSON(w, 200, object{"id": importID("drive-sync", b.LibraryID, time.Now().UTC().Format(time.RFC3339Nano)), "status": status, "visited": len(files), "added": added, "updated": updated, "skipped": skipped, "errors": failed})
	return nil
}

func drivePathStem(name string) string {
	return normalize(strings.TrimSuffix(name, filepath.Ext(name)))
}
func (d *driveService) saveDriveMusicTrack(r *http.Request, library, id string, file driveFile, version string, metadata object) (string, error) {
	ctx := r.Context()
	if id == "" {
		id = importID("gdrive", library, file.ID)
	}
	metadata["id"], metadata["library_id"] = id, library
	lyrics, hasLyrics := metadata["_embedded_lyrics"].(lyricsValue)
	delete(metadata, "_embedded_lyrics")
	lyricVersion := remoteText(metadata["_lyric_version"])
	delete(metadata, "_lyric_version")
	digest := metadata["_source_sha256"]
	delete(metadata, "_source_sha256")
	var coverPath *string
	if cover, ok := metadata["_embedded_cover"].([]byte); ok {
		path := fmt.Sprintf("drive-artwork/%x.jpg", sha256.Sum256(cover))
		if err := d.s.media.MkdirAll("drive-artwork", 0700); err != nil {
			return "", err
		}
		file, err := d.s.media.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err == nil {
			_, writeErr := file.Write(cover)
			if err = errors.Join(writeErr, file.Close()); err != nil {
				_ = d.s.media.Remove(path)
				return "", err
			}
		} else if !errors.Is(err, os.ErrExist) {
			return "", err
		}
		coverPath = &path
		metadata["has_cover"], metadata["cover_source"] = true, "embedded"
	}
	delete(metadata, "_embedded_cover")
	tx, err := d.s.db.Begin(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback(ctx)
	var overrides, previous object
	if err = tx.QueryRow(ctx, `SELECT m.overrides,t.metadata FROM music_metadata m JOIN tracks t ON t.id=m.track_id
		WHERE m.track_id=$1 FOR UPDATE OF m`, id).Scan(&overrides, &previous); err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return "", err
	}
	if overrides == nil {
		overrides = object{}
	}
	effective := maps.Clone(metadata)
	for key, value := range overrides {
		effective[key] = value
	}
	if title, ok := effective["title"].(string); !ok || title == "" {
		effective["title"] = metadata["title"]
	}
	album := remoteText(effective["album"])
	if album == "" {
		effective["album_id"] = ""
	} else if old := stringField(previous, "album_id"); old != "" && sameMusicAlbum(previous, effective) {
		effective["album_id"] = old
	} else {
		effective["album_id"] = importID(library, normalize(album), normalize(remoteText(effective["album_artist_credit"])))
	}
	effective["album_sort_key"] = normalize(album)
	if _, ok := overrides["title"]; ok {
		effective["title_source"] = "user"
	}
	terms := []string{remoteText(effective["title"]), album}
	for key := range metadataArrays {
		terms = append(terms, strings.Join(driveMusicNames(effective[key]), " "))
	}
	_, err = tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path,source_sha256)
	 VALUES($1,$2,$3,$4,hashtextextended($8,0),$5,$6,$7,$9,$10) ON CONFLICT(id) DO UPDATE SET size_bytes=excluded.size_bytes,
	 source_sha256=excluded.source_sha256,
	 mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,search_text=excluded.search_text,
	 cover_path=CASE WHEN tracks.metadata->>'cover_source' IN ('online','user') THEN tracks.cover_path ELSE excluded.cover_path END,
	 metadata=excluded.metadata||jsonb_build_object('added_at',tracks.metadata->'added_at','has_cover',
	 CASE WHEN tracks.metadata->>'cover_source' IN ('online','user') THEN tracks.cover_path IS NOT NULL ELSE excluded.cover_path IS NOT NULL END,
	 'cover_source',CASE WHEN tracks.metadata->>'cover_source' IN ('online','user') THEN tracks.metadata->>'cover_source' ELSE excluded.metadata->>'cover_source' END)`,
		id, library, "gdrive/"+file.ID, metadata["size_bytes"], normalize(remoteText(effective["title"])), normalize(strings.Join(terms, " ")), effective, version, coverPath, digest)
	if err != nil {
		return "", err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO music_metadata(track_id,observed,overrides) VALUES($1,$2,$3)
	 ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,version=music_metadata.version+1`, id, metadata, overrides); err != nil {
		return "", err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO drive_music_files(track_id,library_id,remote_file_id,remote_version,lyric_version) VALUES($1,$2,$3,$4,$5)
	 ON CONFLICT(track_id) DO UPDATE SET remote_version=excluded.remote_version,lyric_version=excluded.lyric_version`, id, library, file.ID, version, lyricVersion); err != nil {
		return "", err
	}
	if !hasLyrics {
		lyrics = noneMusicLyrics()
	}
	if err = updateDriveObservedLyrics(ctx, tx, id, lyrics); err != nil {
		return "", err
	}
	if _, err = tx.Exec(ctx, "DELETE FROM track_artists WHERE track_id=$1", id); err != nil {
		return "", err
	}
	for key, role := range metadataArrays {
		if role == "" {
			continue
		}
		for _, name := range driveMusicNames(effective[key]) {
			artist := importID("artist", normalize(name))
			if _, err = tx.Exec(ctx, "INSERT INTO artists(id,name,sort_key,search_text) VALUES($1,$2,$3,$3) ON CONFLICT DO NOTHING", artist, name, normalize(name)); err != nil {
				return "", err
			}
			if _, err = tx.Exec(ctx, "INSERT INTO track_artists(track_id,artist_id,role) VALUES($1,$2,$3) ON CONFLICT DO NOTHING", id, artist, role); err != nil {
				return "", err
			}
		}
	}
	if err := restoreImportedTracks(ctx, tx, []string{id}); err != nil {
		return "", err
	}
	return id, tx.Commit(ctx)
}

func driveMusicNames(value any) []string {
	if names, ok := value.([]string); ok {
		return names
	}
	names := []string{}
	for _, name := range remoteItems(value) {
		if text := remoteText(name); text != "" {
			names = append(names, text)
		}
	}
	return names
}

func updateDriveObservedLyrics(ctx context.Context, tx pgx.Tx, track string, lyrics any) error {
	_, err := tx.Exec(ctx, `WITH manual AS (
	 UPDATE music_lyric_overrides o SET observed=$2,lyrics_version=o.lyrics_version+1 FROM tracks t
	 WHERE t.id=$1 AND o.track_id=t.id AND o.lyrics_version=t.lyrics_version AND o.observed IS DISTINCT FROM $2
	 RETURNING o.track_id)
	 UPDATE tracks t SET lyrics=CASE WHEN EXISTS(SELECT 1 FROM manual) THEN lyrics ELSE $2 END,lyrics_version=lyrics_version+1
	 WHERE id=$1 AND (EXISTS(SELECT 1 FROM manual) OR (lyrics IS DISTINCT FROM $2 AND coalesce(lyrics->>'source','')<>'online'
	 AND NOT EXISTS(SELECT 1 FROM music_lyric_overrides o WHERE o.track_id=t.id AND o.lyrics_version=t.lyrics_version)))`, track, lyrics)
	return err
}

func (d *driveService) driveTrack(r *http.Request, u user, id string, selected bool) (bool, trackRecord, driveAccount, string, error) {
	var accountID, fileID string
	err := d.s.db.QueryRow(r.Context(), `SELECT l.account_id,f.remote_file_id FROM drive_music_files f JOIN drive_music_libraries l ON l.library_id=f.library_id WHERE f.track_id=$1`, id).Scan(&accountID, &fileID)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, trackRecord{}, driveAccount{}, "", nil
	}
	if err != nil {
		return true, trackRecord{}, driveAccount{}, "", err
	}
	args := []any{u.ID, u.Profile, ""}
	if selected {
		args = catalogArgs(r, u)
	}
	track, err := findPlaybackTrack(r.Context(), d.s.db, args, id)
	if err != nil {
		return true, trackRecord{}, driveAccount{}, "", err
	}
	if track.Status != "available" {
		return true, trackRecord{}, driveAccount{}, "", failure(409, "track_unavailable")
	}
	account, err := d.account(r, accountID)
	return true, track, account, fileID, err
}
func (s *server) streamDriveTrack(w http.ResponseWriter, r *http.Request, u user, id string) (bool, error) {
	d := s.drive()
	return d.streamTrack(w, r, u, id)
}
func (d *driveService) streamTrack(w http.ResponseWriter, r *http.Request, u user, id string) (bool, error) {
	handled, track, a, fileID, err := d.driveTrack(r, u, id, false)
	if !handled || err != nil {
		return handled, err
	}
	plan, err := drivePlaybackPlan(r, track, id)
	if err != nil {
		return true, err
	}
	var library, version string
	if err := d.s.db.QueryRow(r.Context(), `SELECT library_id,remote_version FROM drive_music_files WHERE track_id=$1`, id).Scan(&library, &version); err != nil {
		return true, err
	}
	if plan["mode"] == "transcode" {
		source := func() (*os.File, func(), error) {
			return d.openDriveTranscodeSource(r, a, "music", library, fileID, version, track.Size)
		}
		if d.s.transcoding != nil {
			return true, d.s.transcoding.serveWithSource(w, r, track, plan, id, source)
		}
		if r.Method == http.MethodHead {
			return true, transcodeStream(w, r, nil, plan)
		}
		file, release, err := source()
		if err != nil {
			return true, err
		}
		defer release()
		return true, transcodeStream(w, r, file, plan)
	}
	if r.URL.Query().Get("format") == "aac" {
		w.Header().Set("X-Wildstring-Playback", "original")
		w.Header().Set("X-Wildstring-Codec", plan["source"].(object)["codec"].(string))
	}
	if kind := mediaTypes[track.Format]; kind.media != "" {
		w.Header().Set("Content-Type", kind.media)
	}
	return true, d.serveDriveMedia(w, r, a, "music", library, fileID, version, track.Size)
}
func (s *server) drivePlayback(w http.ResponseWriter, r *http.Request, u user, id string) (bool, error) {
	d := s.drive()
	handled, track, _, _, err := d.driveTrack(r, u, id, true)
	if !handled || err != nil {
		return handled, err
	}
	plan, err := drivePlaybackPlan(r, track, id)
	if err != nil {
		return true, err
	}
	if plan["mode"] == "transcode" && s.transcoding != nil {
		plan["cache_state"] = s.transcoding.cacheState(cacheKey(id, track, plan))
	}
	writeJSON(w, 200, plan)
	return true, nil
}
func drivePlaybackPlan(r *http.Request, track trackRecord, id string) (object, error) {
	if r.PathValue("track") != id {
		r = r.Clone(r.Context())
		r.SetPathValue("track", id)
	}
	// Drive files already carry the stream details from the versioned sync probe.
	return playbackPlan(r, track, nil)
}

func (d *driveService) openDriveTranscodeSource(r *http.Request, a driveAccount, collection, library, id, version string, size int64) (*os.File, func(), error) {
	if a.Status != "connected" {
		return nil, nil, failure(503, "remote_storage_auth_required")
	}
	ctx := r.Context()
	unlock := lockDriveFill(collection, library, id)
	defer unlock()
	var path string
	err := d.s.db.QueryRow(ctx, `SELECT path FROM drive_media_cache WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3
	 AND remote_version=$4 AND size_bytes=$5`, collection, library, id, version, size).Scan(&path)
	if err == nil {
		if cached, openErr := d.s.media.Open(path); openErr == nil {
			if stat, statErr := cached.Stat(); statErr == nil && stat.Mode().IsRegular() && stat.Size() == size {
				_, _ = d.s.db.Exec(ctx, `UPDATE drive_media_cache SET accessed_at=now()
					 WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3 AND remote_version=$4`, collection, library, id, version)
				return cached, func() { _ = cached.Close() }, nil
			}
			_ = cached.Close()
		}
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return nil, nil, err
	}
	if size < 1 || size > 1<<30 {
		return nil, nil, failure(422, "remote_storage_file_too_large")
	}
	downloadCtx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()
	res, err := d.driveMedia(r.WithContext(downloadCtx), a, id, "")
	if err != nil {
		return nil, nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, nil, driveHTTPError(res.StatusCode)
	}
	if err := d.s.media.MkdirAll("drive-tmp", 0700); err != nil {
		return nil, nil, err
	}
	file, err := os.CreateTemp(filepath.Join(d.s.media.Name(), "drive-tmp"), "transcode-*")
	if err != nil {
		return nil, nil, err
	}
	release := func() {
		_ = file.Close()
		_ = os.Remove(file.Name())
	}
	n, err := io.Copy(file, io.LimitReader(res.Body, size+1))
	if err != nil || n != size {
		release()
		return nil, nil, failure(409, "track_changed")
	}
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		release()
		return nil, nil, err
	}
	d.commitCacheFile(r, collection, library, id, version, filepath.Join("drive-tmp", filepath.Base(file.Name())), size)
	return file, release, nil
}

func (s *server) openMusicAnalysisFile(ctx context.Context, id string, track trackRecord) (*os.File, func(), error) {
	if !strings.HasPrefix(track.RelativePath, "gdrive/") {
		file, err := s.openTrack(ctx, s.db, track)
		return file, func() { _ = file.Close() }, err
	}
	var library, account, remote, version string
	err := s.db.QueryRow(ctx, `SELECT f.library_id,l.account_id,f.remote_file_id,f.remote_version
		FROM drive_music_files f JOIN drive_music_libraries l ON l.library_id=f.library_id WHERE f.track_id=$1`, id).
		Scan(&library, &account, &remote, &version)
	if err != nil {
		return nil, nil, err
	}
	d := s.drive()
	r, err := http.NewRequestWithContext(ctx, http.MethodGet, "/", nil)
	if err != nil {
		return nil, nil, err
	}
	a, err := d.account(r, account)
	if err != nil {
		return nil, nil, err
	}
	return d.openDriveTranscodeSource(r, a, "music", library, remote, version, track.Size)
}

func (d *driveService) driveStorageFolder(r *http.Request, a driveAccount, folderID, name string) (driveFile, error) {
	var err error
	var folder driveFile
	if folderID == "" {
		if a.ScopeMode != "drive_file" {
			return folder, failure(422, "remote_storage_folder_required")
		}
		if err = d.driveJSON(r, a, "POST", driveFilesURL+"?fields=id%2Cname%2CmimeType", object{"name": name, "mimeType": driveFolderMIME}, &folder); err != nil {
			return folder, err
		}
	} else {
		if !driveIDPattern.MatchString(folderID) {
			return folder, failure(422, "remote_storage_folder_invalid")
		}
		if err = d.driveJSON(r, a, "GET", driveFilesURL+"/"+folderID+"?fields=id%2Cname%2CmimeType%2Ctrashed", nil, &folder); err != nil {
			return folder, err
		}
	}
	if !driveIDPattern.MatchString(folder.ID) || folder.MIME != driveFolderMIME || folder.Trashed {
		return folder, failure(422, "remote_storage_folder_invalid")
	}
	return folder, nil
}

func (d *driveService) downloadDriveLyrics(r *http.Request, a driveAccount, id string) ([]byte, error) {
	const limit = 512 << 10
	response, err := d.driveMedia(r, a, id, "")
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		return nil, driveHTTPError(response.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, failure(422, "remote_storage_file_too_large")
	}
	return data, nil
}
