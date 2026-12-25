package main

import (
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"

	"github.com/jackc/pgx/v5"
)

var driveCacheMu sync.Mutex

// Seek offsets are unbounded. Retain a key only for the lifetime of its active fills.
type driveFill struct {
	mu    sync.Mutex
	users int
}

var driveFills = map[string]*driveFill{}

func lockDriveFill(collection, library, id string) func() {
	key := collection + "\x00" + library + "\x00" + id
	driveCacheMu.Lock()
	fill := driveFills[key]
	if fill == nil {
		fill = &driveFill{}
		driveFills[key] = fill
	}
	fill.users++
	driveCacheMu.Unlock()
	fill.mu.Lock()
	return func() {
		fill.mu.Unlock()
		driveCacheMu.Lock()
		fill.users--
		if fill.users == 0 {
			delete(driveFills, key)
		}
		driveCacheMu.Unlock()
	}
}

func (s *server) driveCacheUsed(r *http.Request, collection, library string) (int64, error) {
	var size int64
	err := s.db.QueryRow(r.Context(), `SELECT COALESCE(SUM(size_bytes),0) FROM drive_media_cache WHERE $1='server' OR (collection=$1 AND library_id=$2)`, collection, library).Scan(&size)
	return size, err
}

func (d *driveService) cacheQuota(r *http.Request, collection, library string) (int64, error) {
	var mb int64
	err := d.s.db.QueryRow(r.Context(), `SELECT least(s.cache_max_mb, CASE $1::text
   WHEN 'music' THEN m.cache_max_mb WHEN 'books' THEN b.cache_max_mb ELSE s.cache_max_mb END)
 FROM drive_server_settings s LEFT JOIN drive_music_libraries m ON $1='music' AND m.library_id=$2
 LEFT JOIN drive_book_libraries b ON $1='books' AND b.library_id=$2
 WHERE $1 IN ('server','podcasts') OR m.library_id IS NOT NULL OR b.library_id IS NOT NULL`, collection, library).Scan(&mb)
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, failure(404, "remote_storage_library_not_found")
	}
	return mb << 20, err
}

func (d *driveService) serverCache(w http.ResponseWriter, r *http.Request, u user) error {
	if r.Method == http.MethodPut {
		var body struct {
			Max *int `json:"cache_max_mb"`
		}
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		if body.Max == nil || *body.Max < 0 || *body.Max > 1048576 {
			return failure(422, "invalid_request")
		}
		driveCacheMu.Lock()
		defer driveCacheMu.Unlock()
		if _, err := d.s.db.Exec(r.Context(), `UPDATE drive_server_settings SET cache_max_mb=$1`, *body.Max); err != nil {
			return err
		}
		if err := d.trimCache(r, "server", "", int64(*body.Max)<<20); err != nil {
			return err
		}
	}
	limit, err := d.cacheQuota(r, "server", "")
	if err != nil {
		return err
	}
	used, err := d.s.driveCacheUsed(r, "server", "")
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"cache_max_mb": limit >> 20, "cache_used_bytes": used})
	return nil
}

func (d *driveService) trimCache(r *http.Request, collection, library string, quota int64) error {
	// Evict the least recently read originals first, across all collections for the server cap.
	rows, err := d.s.db.Query(r.Context(), `WITH ranked AS (
  SELECT collection,library_id,remote_file_id,sum(size_bytes) OVER
   (ORDER BY accessed_at DESC,collection,library_id,remote_file_id) AS used
  FROM drive_media_cache WHERE $1='server' OR (collection=$1 AND library_id=$2))
 DELETE FROM drive_media_cache c USING ranked x WHERE x.used>$3 AND
 (c.collection,c.library_id,c.remote_file_id)=(x.collection,x.library_id,x.remote_file_id) RETURNING c.path`, collection, library, quota)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var filename string
		if err := rows.Scan(&filename); err != nil {
			return err
		}
		if err := d.s.media.Remove(filename); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	return rows.Err()
}

func (d *driveService) setCacheLimit(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		Collection string `json:"collection"`
		LibraryID  string `json:"library_id"`
		CacheMaxMB int    `json:"cache_max_mb"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	if b.Collection != "music" && b.Collection != "books" || b.CacheMaxMB < 0 || b.CacheMaxMB > 1048576 {
		return failure(422, "invalid_request")
	}
	if _, err := d.cacheQuota(r, b.Collection, b.LibraryID); err != nil {
		return err
	}
	driveCacheMu.Lock()
	defer driveCacheMu.Unlock()
	var err error
	if b.Collection == "music" {
		_, err = d.s.db.Exec(r.Context(), `UPDATE drive_music_libraries SET cache_max_mb=$2 WHERE library_id=$1`, b.LibraryID, b.CacheMaxMB)
	} else {
		_, err = d.s.db.Exec(r.Context(), `UPDATE drive_book_libraries SET cache_max_mb=$2 WHERE library_id=$1`, b.LibraryID, b.CacheMaxMB)
	}
	if err != nil {
		return err
	}
	if err = d.trimCache(r, b.Collection, b.LibraryID, int64(b.CacheMaxMB)<<20); err != nil {
		return err
	}
	size, err := d.s.driveCacheUsed(r, b.Collection, b.LibraryID)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"collection": b.Collection, "library_id": b.LibraryID, "cache_max_mb": b.CacheMaxMB, "cache_used_bytes": size})
	return nil
}
func (d *driveService) clearCache(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		Collection string `json:"collection"`
		LibraryID  string `json:"library_id"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	if b.Collection != "music" && b.Collection != "books" && !(b.Collection == "server" && b.LibraryID == "") {
		return failure(422, "invalid_request")
	}
	if _, err := d.cacheQuota(r, b.Collection, b.LibraryID); err != nil {
		return err
	}
	driveCacheMu.Lock()
	defer driveCacheMu.Unlock()
	before, err := d.s.driveCacheUsed(r, b.Collection, b.LibraryID)
	if err != nil {
		return err
	}
	if err = d.trimCache(r, b.Collection, b.LibraryID, 0); err != nil {
		return err
	}
	writeJSON(w, 200, object{"collection": b.Collection, "library_id": b.LibraryID, "cleared_bytes": before})
	return nil
}
func (d *driveService) cachedResponse(w http.ResponseWriter, r *http.Request, collection, library, id, version string, fullSize int64, partial bool) (bool, error) {
	var filename, storedVersion string
	var size int64
	err := d.s.db.QueryRow(r.Context(), `SELECT path,remote_version,size_bytes FROM drive_media_cache WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3`, collection, library, id).Scan(&filename, &storedVersion, &size)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if storedVersion != version {
		return false, nil
	}
	f, err := d.s.media.Open(filename)
	if err != nil {
		return false, nil
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.Size() != size {
		return false, nil
	}
	_, _ = d.s.db.Exec(r.Context(), `UPDATE drive_media_cache SET accessed_at=now() WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3`, collection, library, id)
	if partial {
		start, _, ok := driveRequestedRange(r.Header.Get("Range"), fullSize)
		if !ok {
			return false, nil
		}
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, start+size-1, fullSize))
		w.Header().Set("Content-Length", strconv.FormatInt(size, 10))
		w.Header().Set("Accept-Ranges", "bytes")
		w.WriteHeader(206)
		if r.Method != "HEAD" {
			_, _ = io.Copy(w, f)
		}
	} else {
		http.ServeContent(w, r, info.Name(), info.ModTime(), f)
	}
	return true, nil
}

type driveCacheWriter struct {
	client   io.Writer
	cache    io.Writer
	cacheErr error
}

func (w *driveCacheWriter) Write(p []byte) (int, error) {
	n, err := w.client.Write(p)
	if n > 0 && w.cacheErr == nil {
		_, w.cacheErr = w.cache.Write(p[:n])
	}
	return n, err
}

// Only single byte ranges have a reusable cache identity. Let Drive resolve other forms.
func driveRequestedRange(value string, size int64) (int64, int64, bool) {
	if !strings.HasPrefix(value, "bytes=") || size <= 0 {
		return 0, 0, false
	}
	first, last, ok := strings.Cut(value[6:], "-")
	start, err := strconv.ParseInt(first, 10, 64)
	if !ok || err != nil || start < 0 || start >= size {
		return 0, 0, false
	}
	end := size - 1
	if last != "" {
		n, err := strconv.ParseInt(last, 10, 64)
		if err != nil || n < start {
			return 0, 0, false
		}
		end = min(n, end)
	}
	return start, end, true
}

func (d *driveService) serveDriveMedia(w http.ResponseWriter, r *http.Request, a driveAccount, collection, library, id, version string, size int64) error {
	if a.Status != "connected" {
		return failure(503, "remote_storage_auth_required")
	}
	quota, err := d.cacheQuota(r, collection, library)
	if err != nil {
		return err
	}
	cacheID := id
	start, end, single := driveRequestedRange(r.Header.Get("Range"), size)
	partial := single && (start > 0 || end+1 < size)
	if partial {
		cacheID = fmt.Sprintf("%s:%d-%d", id, start, end)
	}
	if quota > 0 {
		if hit, err := d.cachedResponse(w, r, collection, library, id, version, size, false); hit || err != nil {
			return err
		}
		unlock := lockDriveFill(collection, library, cacheID)
		defer unlock()
		if hit, err := d.cachedResponse(w, r, collection, library, cacheID, version, size, partial); hit || err != nil {
			return err
		}
	}
	response, err := d.driveMedia(r, a, id, r.Header.Get("Range"))
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != 200 && response.StatusCode != 206 && response.StatusCode != 416 {
		if response.StatusCode == 429 {
			w.Header().Set("Retry-After", "60")
		}
		if response.StatusCode == 404 {
			if collection == "music" {
				return failure(409, "track_unavailable")
			}
			return failure(404, "remote_storage_file_not_found")
		}
		return driveHTTPError(response.StatusCode)
	}
	for _, header := range []string{"Accept-Ranges", "Content-Length", "Content-Range", "ETag", "Last-Modified"} {
		if value := response.Header.Get(header); value != "" {
			w.Header().Set(header, value)
		}
	}
	expected := size
	valid := response.StatusCode == 200 && r.Header.Get("Range") == ""
	if response.StatusCode == 206 && single && response.Header.Get("Content-Range") == fmt.Sprintf("bytes %d-%d/%d", start, end, size) {
		valid = true
		expected = end - start + 1
	}
	shouldCache := r.Method == "GET" && expected > 0 && expected <= quota && valid
	var temp *os.File
	var temporary string
	if shouldCache {
		if err = d.s.media.MkdirAll("drive-cache/"+library, 0700); err == nil {
			suffix, _ := driveRandom(12)
			temporary = "drive-cache/" + library + "/." + suffix
			temp, err = d.s.media.OpenFile(temporary, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		}
		if err != nil {
			temp = nil
		}
	}
	if temp != nil {
		defer d.s.media.Remove(temporary)
	}
	w.WriteHeader(response.StatusCode)
	if r.Method == http.MethodHead {
		return nil
	}
	if temp == nil {
		_, _ = io.Copy(w, response.Body)
		return nil
	}
	writer := &driveCacheWriter{client: w, cache: temp}
	copied, copyErr := io.Copy(writer, response.Body)
	closeErr := temp.Close()
	if copyErr != nil || writer.cacheErr != nil || closeErr != nil || copied != expected {
		return nil
	}
	d.commitCacheFile(r, collection, library, cacheID, version, temporary, expected)
	return nil
}

// Only publish complete, versioned inputs. A clear or quota change applies to future fills too.
func (d *driveService) commitCacheFile(r *http.Request, collection, library, id, version, temporary string, size int64) {
	driveCacheMu.Lock()
	defer driveCacheMu.Unlock()
	quota, err := d.cacheQuota(r, collection, library)
	if err != nil || quota < size {
		return
	}
	if err = d.s.media.MkdirAll("drive-cache/"+library, 0700); err != nil {
		return
	}
	final := "drive-cache/" + library + "/" + importID(collection, library, id, version)
	if err = d.s.media.Rename(temporary, final); err != nil {
		return
	}
	var oldPath string
	_ = d.s.db.QueryRow(r.Context(), `SELECT path FROM drive_media_cache WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3`, collection, library, id).Scan(&oldPath)
	_, err = d.s.db.Exec(r.Context(), `INSERT INTO drive_media_cache(collection,library_id,remote_file_id,remote_version,path,size_bytes) VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT(collection,library_id,remote_file_id) DO UPDATE SET remote_version=excluded.remote_version,path=excluded.path,size_bytes=excluded.size_bytes,accessed_at=now()`, collection, library, id, version, final, size)
	if err != nil {
		_ = d.s.media.Remove(final)
		return
	}
	if oldPath != "" && oldPath != final {
		_ = d.s.media.Remove(oldPath)
	}
	if collection != "podcasts" {
		_ = d.trimCache(r, collection, library, quota)
	}
	if total, err := d.cacheQuota(r, "server", ""); err == nil {
		_ = d.trimCache(r, "server", "", total)
	}
}
