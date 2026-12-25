package main

import (
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sync"

	"github.com/jackc/pgx/v5"
)

var driveCacheMu sync.Mutex
var driveCacheKeys sync.Map

func driveCacheKey(collection, library, id string) *sync.Mutex {
	key := collection + "\x00" + library + "\x00" + id
	value, _ := driveCacheKeys.LoadOrStore(key, &sync.Mutex{})
	return value.(*sync.Mutex)
}
func (s *server) driveCacheUsed(r *http.Request, collection, library string) (int64, error) {
	var size int64
	err := s.db.QueryRow(r.Context(), `SELECT COALESCE(SUM(size_bytes),0) FROM drive_media_cache WHERE collection=$1 AND library_id=$2`, collection, library).Scan(&size)
	return size, err
}
func (d *driveService) cacheQuota(r *http.Request, collection, library string) (int64, error) {
	var mb int64
	var err error
	if collection == "music" {
		err = d.s.db.QueryRow(r.Context(), `SELECT cache_max_mb FROM drive_music_libraries WHERE library_id=$1`, library).Scan(&mb)
	} else if collection == "books" {
		err = d.s.db.QueryRow(r.Context(), `SELECT cache_max_mb FROM drive_book_libraries WHERE library_id=$1`, library).Scan(&mb)
	} else {
		return 0, failure(422, "invalid_request")
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, failure(404, "remote_storage_library_not_found")
	}
	return mb << 20, err
}
func (d *driveService) trimCache(r *http.Request, collection, library string, quota int64) error {
	rows, err := d.s.db.Query(r.Context(), `SELECT remote_file_id,path,size_bytes FROM drive_media_cache WHERE collection=$1 AND library_id=$2 ORDER BY accessed_at DESC,remote_file_id`, collection, library)
	if err != nil {
		return err
	}
	type entry struct {
		id, path string
		size     int64
	}
	items := []entry{}
	var total int64
	for rows.Next() {
		var item entry
		if err = rows.Scan(&item.id, &item.path, &item.size); err != nil {
			rows.Close()
			return err
		}
		items = append(items, item)
		total += item.size
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for i := len(items) - 1; i >= 0 && total > quota; i-- {
		item := items[i]
		if _, err = d.s.db.Exec(r.Context(), `DELETE FROM drive_media_cache WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3`, collection, library, item.id); err != nil {
			return err
		}
		if err = d.s.media.Remove(item.path); err != nil && !os.IsNotExist(err) {
			return err
		}
		total -= item.size
	}
	return nil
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
	if b.CacheMaxMB < 0 || b.CacheMaxMB > 1048576 {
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
func (d *driveService) cachedResponse(w http.ResponseWriter, r *http.Request, collection, library, id, version string) (bool, error) {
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
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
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
func (d *driveService) serveDriveMedia(w http.ResponseWriter, r *http.Request, a driveAccount, collection, library, id, version string, size int64) error {
	if a.Status != "connected" {
		return failure(503, "remote_storage_auth_required")
	}
	quota, err := d.cacheQuota(r, collection, library)
	if err != nil {
		return err
	}
	key := driveCacheKey(collection, library, id)
	key.Lock()
	defer key.Unlock()
	if cached, err := d.cachedResponse(w, r, collection, library, id, version); cached || err != nil {
		return err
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
	validRange := r.Header.Get("Range") == ""
	if response.StatusCode == 206 && r.Header.Get("Range") == "bytes=0-" {
		validRange = response.Header.Get("Content-Range") == fmt.Sprintf("bytes 0-%d/%d", size-1, size)
	}
	shouldCache := r.Method == "GET" && quota > 0 && size > 0 && size <= quota && validRange && (response.StatusCode == 200 || response.StatusCode == 206)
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
	if copyErr != nil || writer.cacheErr != nil || closeErr != nil || copied != size {
		return nil
	}
	driveCacheMu.Lock()
	defer driveCacheMu.Unlock()
	quota, err = d.cacheQuota(r, collection, library)
	if err != nil || quota < size {
		return nil
	}
	final := "drive-cache/" + library + "/" + importID(collection, library, id, version)
	if err = d.s.media.Rename(temporary, final); err != nil {
		return nil
	}
	var oldPath string
	_ = d.s.db.QueryRow(r.Context(), `SELECT path FROM drive_media_cache WHERE collection=$1 AND library_id=$2 AND remote_file_id=$3`, collection, library, id).Scan(&oldPath)
	_, err = d.s.db.Exec(r.Context(), `INSERT INTO drive_media_cache(collection,library_id,remote_file_id,remote_version,path,size_bytes) VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT(collection,library_id,remote_file_id) DO UPDATE SET remote_version=excluded.remote_version,path=excluded.path,size_bytes=excluded.size_bytes,accessed_at=now()`, collection, library, id, version, final, size)
	if err != nil {
		_ = d.s.media.Remove(final)
		return nil
	}
	if oldPath != "" && oldPath != final {
		_ = d.s.media.Remove(oldPath)
	}
	_ = d.trimCache(r, collection, library, quota)
	return nil
}
