package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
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
	ID      string `json:"id"`
	Name    string `json:"name"`
	MIME    string `json:"mimeType"`
	Size    string `json:"size"`
	Version string `json:"version"`
	Trashed bool   `json:"trashed"`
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
		Collection    string  `json:"collection"`
		Name          string  `json:"name"`
		AccountID     string  `json:"account_id"`
		FolderID      *string `json:"folder_id"`
		CacheMaxMB    *int    `json:"cache_max_mb"`
		DefaultAccess bool    `json:"default_access"`
		AutoPair      bool    `json:"auto_pair"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	b.Name = strings.TrimSpace(b.Name)
	if b.Collection != "music" {
		return failure(501, "go_preview_drive_books_unimplemented")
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
	var folder driveFile
	if b.FolderID == nil || *b.FolderID == "" {
		if a.ScopeMode != "drive_file" {
			return failure(422, "remote_storage_folder_required")
		}
		if err = d.driveJSON(r, a, "POST", driveFilesURL+"?fields=id%2Cname%2CmimeType", object{"name": b.Name, "mimeType": driveFolderMIME}, &folder); err != nil {
			return err
		}
	} else {
		if !driveIDPattern.MatchString(*b.FolderID) {
			return failure(422, "remote_storage_folder_invalid")
		}
		if err = d.driveJSON(r, a, "GET", driveFilesURL+"/"+*b.FolderID+"?fields=id%2Cname%2CmimeType%2Ctrashed", nil, &folder); err != nil {
			return err
		}
	}
	if !driveIDPattern.MatchString(folder.ID) || folder.MIME != driveFolderMIME || folder.Trashed {
		return failure(422, "remote_storage_folder_invalid")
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
	if _, err = tx.Exec(r.Context(), `INSERT INTO libraries(id,name,enabled,default_access) VALUES($1,$2,true,$3)`, id, b.Name, b.DefaultAccess); err != nil {
		return err
	}
	cache := 0
	if b.CacheMaxMB != nil {
		cache = *b.CacheMaxMB
	}
	if _, err = tx.Exec(r.Context(), `INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name,cache_max_mb) VALUES($1,$2,$3,$4,$5)`, id, a.ID, folder.ID, folder.Name, cache); err != nil {
		return failure(409, "remote_storage_folder_already_bound")
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 201, object{"id": id, "storage_backend": "gdrive", "remote": object{"collection": "music", "library_id": id, "account_id": a.ID, "root_folder_name": folder.Name, "last_synced_at": nil, "cache_max_mb": cache, "cache_used_bytes": 0, "scope_mode": a.ScopeMode, "account_status": a.Status, "last_error": nil}})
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
	_, copyErr := io.Copy(f, io.LimitReader(response.Body, 1<<30+1))
	closeErr := f.Close()
	if err = errors.Join(copyErr, closeErr); err != nil {
		return nil, err
	}
	info, err := os.Stat(f.Name())
	if err != nil {
		return nil, err
	}
	if info.Size() > 1<<30 {
		return nil, failure(422, "remote_storage_file_too_large")
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	data, err := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", f.Name()).Output()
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
	tags := map[string]string{}
	for key, value := range probe.Format.Tags {
		tags[strings.ToLower(key)] = strings.TrimSpace(value)
	}
	format := strings.TrimPrefix(strings.ToLower(filepath.Ext(file.Name)), ".")
	title := tags["title"]
	titleSource := "tag"
	if title == "" {
		title = strings.TrimSuffix(file.Name, filepath.Ext(file.Name))
		titleSource = "filename"
	}
	artist := tags["artist"]
	albumArtist := tags["album_artist"]
	if albumArtist == "" {
		albumArtist = artist
	}
	authors := []string{}
	if artist != "" {
		authors = append(authors, artist)
	}
	albumAuthors := []string{}
	if albumArtist != "" {
		albumAuthors = append(albumAuthors, albumArtist)
	}
	album := tags["album"]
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
	bitrate, _ := strconv.Atoi(probe.Format.BitRate)
	number := func(key string) any {
		value, _, _ := strings.Cut(tags[key], "/")
		n, _ := strconv.Atoi(value)
		if n > 0 {
			return n
		}
		return nil
	}
	return object{"title": title, "title_source": titleSource, "album": album, "album_id": albumID, "album_sort_key": normalize(album), "artists": authors, "album_artists": albumAuthors, "artist_credit": artist, "album_artist_credit": albumArtist, "track_number": number("track"), "disc_number": number("disc"), "track_total": nil, "disc_total": nil, "duration_ms": int64(duration * 1000), "format": format, "codec": codec, "sample_rate": rate, "channels": channels, "bitrate_kbps": bitrate / 1000, "size_bytes": info.Size(), "relative_path": file.Name, "status": "available", "has_cover": false, "added_at": time.Now().UTC(), "composers": []string{}, "lyricists": []string{}, "arrangers": []string{}, "vocalists": []string{}, "genres": []string{}, "tags": []string{}, "release_date": nil, "original_date": nil, "external_ids": object{}, "description": ""}, nil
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
	if b.Collection != "music" {
		return failure(501, "go_preview_drive_books_unimplemented")
	}
	var accountID, rootID string
	err := d.s.db.QueryRow(r.Context(), `SELECT account_id,root_folder_id FROM drive_music_libraries WHERE library_id=$1`, b.LibraryID).Scan(&accountID, &rootID)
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
	driveSyncMutex.Lock()
	defer driveSyncMutex.Unlock()
	folders := []string{rootID}
	visited := map[string]bool{rootID: true}
	files := []driveFile{}
	for len(folders) > 0 {
		folder := folders[len(folders)-1]
		folders = folders[:len(folders)-1]
		pageToken := ""
		for {
			query := url.Values{"q": {"'" + folder + "' in parents and trashed=false"}, "pageSize": {"1000"}, "fields": {"nextPageToken,files(id,name,mimeType,size,version,trashed)"}, "spaces": {"drive"}}
			if pageToken != "" {
				query.Set("pageToken", pageToken)
			}
			var result struct {
				Next  string      `json:"nextPageToken"`
				Files []driveFile `json:"files"`
			}
			if err = d.driveJSON(r, a, "GET", driveFilesURL+"?"+query.Encode(), nil, &result); err != nil {
				return err
			}
			for _, f := range result.Files {
				if !driveIDPattern.MatchString(f.ID) || f.Trashed || visited[f.ID] {
					continue
				}
				visited[f.ID] = true
				if f.MIME == driveFolderMIME {
					folders = append(folders, f.ID)
					continue
				}
				format := strings.TrimPrefix(strings.ToLower(filepath.Ext(f.Name)), ".")
				if mediaTypes[format].media != "" {
					files = append(files, f)
				}
			}
			if result.Next == "" {
				break
			}
			if result.Next == pageToken {
				return failure(503, "remote_storage_invalid_response")
			}
			pageToken = result.Next
		}
	}
	added, updated, skipped, failed := 0, 0, 0, 0
	for _, file := range files {
		id := importID("gdrive", b.LibraryID, file.ID)
		var oldVersion string
		var oldStatus string
		err = d.s.db.QueryRow(r.Context(), `SELECT f.remote_version,t.metadata->>'status' FROM drive_music_files f JOIN tracks t ON t.id=f.track_id WHERE f.track_id=$1`, id).Scan(&oldVersion, &oldStatus)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		exists := err == nil
		version := file.Version
		if version == "" {
			version = file.Size
		}
		if exists && oldVersion == version && oldStatus == "available" {
			skipped++
			continue
		}
		metadata, err := d.probeDriveFile(r, a, file)
		if err != nil {
			failed++
			continue
		}
		metadata["id"] = id
		metadata["library_id"] = b.LibraryID
		tx, err := d.s.db.Begin(r.Context())
		if err != nil {
			return err
		}
		size := metadata["size_bytes"].(int64)
		_, err = tx.Exec(r.Context(), `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES($1,$2,$3,$4,0,$5,$6,$7) ON CONFLICT(id) DO UPDATE SET size_bytes=excluded.size_bytes,sort_key=excluded.sort_key,search_text=excluded.search_text,metadata=jsonb_set(excluded.metadata,'{added_at}',tracks.metadata->'added_at')`, id, b.LibraryID, "gdrive/"+file.ID, size, normalize(metadata["title"].(string)), normalize(metadata["title"].(string)+" "+metadata["artist_credit"].(string)+" "+metadata["album"].(string)), metadata)
		if err == nil {
			_, err = tx.Exec(r.Context(), `INSERT INTO drive_music_files(track_id,library_id,remote_file_id,remote_version) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET remote_version=excluded.remote_version`, id, b.LibraryID, file.ID, version)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `DELETE FROM track_artists WHERE track_id=$1`, id)
		}
		if err == nil {
			for _, credit := range []struct{ name, role string }{{metadata["artist_credit"].(string), "artist"}, {metadata["album_artist_credit"].(string), "album_artist"}} {
				if credit.name == "" {
					continue
				}
				artistID := importID("artist", normalize(credit.name))
				if _, err = tx.Exec(r.Context(), `INSERT INTO artists VALUES($1,$2,$3,$3) ON CONFLICT DO NOTHING`, artistID, credit.name, normalize(credit.name)); err != nil {
					break
				}
				if _, err = tx.Exec(r.Context(), `INSERT INTO track_artists VALUES($1,$2,$3)`, id, artistID, credit.role); err != nil {
					break
				}
			}
		}
		if err != nil {
			tx.Rollback(r.Context())
			return err
		}
		if err = tx.Commit(r.Context()); err != nil {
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
	if _, err = d.s.db.Exec(r.Context(), `UPDATE drive_music_libraries SET last_synced_at=now() WHERE library_id=$1`, b.LibraryID); err != nil {
		return err
	}
	status := "completed"
	if failed > 0 {
		status = "completed_with_errors"
	}
	writeJSON(w, 200, object{"id": importID("drive-sync", b.LibraryID, time.Now().UTC().Format(time.RFC3339Nano)), "status": status, "visited": len(files), "added": added, "updated": updated, "skipped": skipped, "errors": failed})
	return nil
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
	track, err := findTrack(r.Context(), d.s.db, args, id)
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
	d := &driveService{s: s, client: driveHTTPClient}
	return d.streamTrack(w, r, u, id)
}
func (d *driveService) streamTrack(w http.ResponseWriter, r *http.Request, u user, id string) (bool, error) {
	handled, track, a, fileID, err := d.driveTrack(r, u, id, false)
	if !handled || err != nil {
		return handled, err
	}
	if r.URL.RawQuery != "" {
		if _, err := drivePlaybackPlan(r, track, id); err != nil {
			return true, err
		}
	}
	response, err := d.driveMedia(r, a, fileID, r.Header.Get("Range"))
	if err != nil {
		return true, err
	}
	defer response.Body.Close()
	if response.StatusCode != 200 && response.StatusCode != 206 && response.StatusCode != 416 {
		if response.StatusCode == 404 {
			return true, failure(409, "track_unavailable")
		}
		return true, driveHTTPError(response.StatusCode)
	}
	if kind := mediaTypes[track.Format]; kind.media != "" {
		w.Header().Set("Content-Type", kind.media)
	}
	for _, header := range []string{"Accept-Ranges", "Content-Length", "Content-Range", "ETag", "Last-Modified"} {
		if value := response.Header.Get(header); value != "" {
			w.Header().Set(header, value)
		}
	}
	w.WriteHeader(response.StatusCode)
	if r.Method != http.MethodHead {
		_, _ = io.Copy(w, response.Body)
	}
	return true, nil
}
func (s *server) drivePlayback(w http.ResponseWriter, r *http.Request, u user, id string) (bool, error) {
	d := &driveService{s: s, client: driveHTTPClient}
	handled, track, _, _, err := d.driveTrack(r, u, id, true)
	if !handled || err != nil {
		return handled, err
	}
	plan, err := drivePlaybackPlan(r, track, id)
	if err != nil {
		return true, err
	}
	writeJSON(w, 200, plan)
	return true, nil
}
func drivePlaybackPlan(r *http.Request, track trackRecord, id string) (object, error) {
	q := r.URL.Query()
	format := q.Get("format")
	rate := q.Get("bitrate_kbps")
	start := q.Get("start_ms")
	if format == "" {
		plan, err := playbackPlan(r, track, nil)
		if err == nil {
			plan["stream_url"] = "/api/v1/tracks/" + url.PathEscape(id) + "/stream"
		}
		return plan, err
	}
	if format != "aac" || !(rate == "128" || rate == "192" || rate == "256" || rate == "320") {
		return nil, failure(422, "invalid_transcoding_parameters")
	}
	if start != "" {
		n, err := strconv.Atoi(start)
		if err != nil || n < 0 || n > 86400000 {
			return nil, failure(422, "invalid_transcoding_parameters")
		}
	}
	kind := mediaTypes[track.Format]
	var metadata struct {
		Codec      string `json:"codec"`
		Bitrate    *int   `json:"bitrate_kbps"`
		SampleRate *int   `json:"sample_rate"`
		Channels   *int   `json:"channels"`
	}
	if err := json.Unmarshal(track.Metadata, &metadata); err != nil {
		return nil, err
	}
	if metadata.Codec != "" {
		kind.codec = metadata.Codec
		kind.lossless = metadata.Codec == "flac" || metadata.Codec == "alac" || strings.HasPrefix(metadata.Codec, "pcm_")
	}
	if kind.lossless {
		return nil, failure(501, "go_preview_drive_transcoding_unimplemented")
	}
	rateN, _ := strconv.Atoi(rate)
	source := object{"codec": kind.codec, "lossless": false, "container": track.Format, "duration_ms": track.Duration, "bitrate_kbps": metadata.Bitrate, "sample_rate": metadata.SampleRate, "channels": metadata.Channels, "bit_depth": nil}
	return object{"mode": "original", "reason": "lossy_passthrough", "source": source, "output": source, "duration_ms": track.Duration, "start_ms": 0, "requested_bitrate_kbps": rateN, "cache_state": "none", "stream_url": "/api/v1/tracks/" + url.PathEscape(id) + "/stream"}, nil
}
