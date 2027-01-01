package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

type transcodeSettings struct {
	Version       int `json:"version"`
	RetentionDays int `json:"retention_days"`
	MaxSizeMB     int `json:"max_size_mb"`
	MaxConcurrent int `json:"max_concurrent"`
}
type transcodeEntry struct {
	size    int64
	used    time.Time
	readers int
	retired bool
}
type transcodeJob struct {
	done  chan struct{}
	epoch uint64
	size  int64
	err   error
}
type transcodeCache struct {
	ctx     context.Context
	db      *pgxpool.Pool
	dir     string
	mu      sync.Mutex
	entries map[string]*transcodeEntry
	jobs    map[string]*transcodeJob
	bytes   int64
	config  transcodeSettings
	slots   workerQueueSignal
	epoch   uint64
	initErr error
}

func newTranscodeCache(ctx context.Context, db *pgxpool.Pool, dir string) *transcodeCache {
	c := &transcodeCache{ctx: ctx, db: db, dir: dir, entries: map[string]*transcodeEntry{}, jobs: map[string]*transcodeJob{}}
	c.initErr = os.MkdirAll(dir, 0700)
	if c.initErr == nil {
		files, err := os.ReadDir(dir)
		c.initErr = err
		for _, file := range files {
			name := file.Name()
			if strings.HasSuffix(name, ".part") {
				_ = os.Remove(filepath.Join(dir, name))
				continue
			}
			key, ok := strings.CutSuffix(name, ".m4a")
			if !ok || len(key) != 64 {
				continue
			}
			if _, err := hex.DecodeString(key); err != nil {
				continue
			}
			info, err := file.Info()
			if err != nil || !info.Mode().IsRegular() {
				continue
			}
			c.entries[key] = &transcodeEntry{size: info.Size(), used: info.ModTime()}
			c.bytes += info.Size()
		}
	}
	return c
}
func (c *transcodeCache) housekeep() {
	ticker := time.NewTicker(time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-c.ctx.Done():
			return
		case <-ticker.C:
			_, err := c.settings(c.ctx)
			if err == nil {
				c.mu.Lock()
				c.pruneLocked(c.config, 0)
				c.mu.Unlock()
			}
		}
	}
}
func (c *transcodeCache) settings(ctx context.Context) (transcodeSettings, error) {
	var s transcodeSettings
	err := c.db.QueryRow(ctx, "SELECT version,retention_days,max_size_mb,max_concurrent FROM transcoding_settings WHERE id=1").Scan(&s.Version, &s.RetentionDays, &s.MaxSizeMB, &s.MaxConcurrent)
	if err == nil {
		c.mu.Lock()
		if s.Version > c.config.Version {
			if s.MaxConcurrent > c.config.MaxConcurrent {
				c.slots.notify()
			}
			if s.RetentionDays < c.config.RetentionDays || c.bytes > int64(s.MaxSizeMB)<<20 {
				c.pruneLocked(s, 0)
			}
			c.config = s
		}
		c.mu.Unlock()
	}
	return s, err
}
func (c *transcodeCache) status(ctx context.Context) (object, error) {
	s, err := c.settings(ctx)
	if err != nil {
		return nil, err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	_, fferr := exec.LookPath("ffmpeg")
	_, probeErr := exec.LookPath("ffprobe")
	return object{"version": s.Version, "retention_days": s.RetentionDays, "max_size_mb": s.MaxSizeMB, "max_concurrent": s.MaxConcurrent, "cache_bytes": c.bytes, "cache_entries": len(c.entries), "active_jobs": len(c.jobs), "ffmpeg_available": fferr == nil && probeErr == nil}, nil
}
func (c *transcodeCache) pruneLocked(s transcodeSettings, needed int64) {
	type candidate struct {
		key   string
		entry *transcodeEntry
	}
	cutoff := time.Now().Add(-time.Duration(s.RetentionDays) * 24 * time.Hour)
	limit := int64(s.MaxSizeMB) << 20
	overLimit := c.bytes+needed > limit
	var list []candidate
	if overLimit {
		list = make([]candidate, 0, len(c.entries))
	}
	for k, v := range c.entries {
		if overLimit || v.used.Before(cutoff) {
			list = append(list, candidate{k, v})
		}
	}
	if overLimit {
		sort.Slice(list, func(i, j int) bool { return list[i].entry.used.Before(list[j].entry.used) })
	}
	for _, e := range list {
		if !e.entry.used.Before(cutoff) && c.bytes+needed <= limit {
			break
		}
		if err := os.Remove(filepath.Join(c.dir, e.key+".m4a")); err == nil || errors.Is(err, os.ErrNotExist) {
			c.retireLocked(e.key, e.entry)
		}
	}
}
func cacheKey(id string, t trackRecord, plan object) string {
	out := plan["output"].(object)
	sum := sha256.Sum256([]byte(fmt.Sprintf("aac-v1\x00%s\x00%d\x00%d\x00%d\x00%d\x00%d", id, t.Size, t.Mtime, plan["start_ms"].(int), out["bitrate_kbps"].(int), out["channels"].(int))))
	return hex.EncodeToString(sum[:])
}
func (c *transcodeCache) retireLocked(key string, entry *transcodeEntry) {
	delete(c.entries, key)
	if entry.readers == 0 {
		c.bytes -= entry.size
	} else {
		entry.retired = true
	}
}

func (c *transcodeCache) cacheState(key string) string {
	c.mu.Lock()
	defer c.mu.Unlock()
	if entry, ok := c.entries[key]; ok {
		info, err := os.Stat(filepath.Join(c.dir, key+".m4a"))
		if err == nil && info.Mode().IsRegular() && info.Size() == entry.size {
			return "hit"
		}
		c.retireLocked(key, entry)
	}
	if _, ok := c.jobs[key]; ok {
		return "encoding"
	}
	return "miss"
}

func (s *server) registerTranscoding(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/transcoding", s.protected(s.transcodingSettings))
	mux.HandleFunc("PUT /api/v1/manage/transcoding", s.protected(s.updateTranscodingSettings))
	mux.HandleFunc("DELETE /api/v1/manage/transcoding/cache", s.protected(s.clearTranscodingCache))
}
func (s *server) transcodingSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	if s.transcoding == nil {
		return failure(503, "transcoding_unavailable")
	}
	status, err := s.transcoding.status(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, status)
	return nil
}
func (s *server) updateTranscodingSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	if s.transcoding == nil {
		return failure(503, "transcoding_unavailable")
	}
	var body transcodeSettings
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.RetentionDays < 1 || body.RetentionDays > 365 || body.MaxSizeMB < 16 || body.MaxSizeMB > 1048576 || body.MaxConcurrent < 1 || body.MaxConcurrent > 8 {
		return failure(422, "invalid_transcoding_settings")
	}
	result, err := s.db.Exec(r.Context(), `UPDATE transcoding_settings SET version=version+1,retention_days=$2,max_size_mb=$3,max_concurrent=$4 WHERE id=1 AND version=$1`, body.Version, body.RetentionDays, body.MaxSizeMB, body.MaxConcurrent)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "settings_version_conflict")
	}
	status, err := s.transcoding.status(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, status)
	return nil
}
func (s *server) clearTranscodingCache(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	if s.transcoding == nil {
		return failure(503, "transcoding_unavailable")
	}
	c := s.transcoding
	c.mu.Lock()
	c.epoch++
	var freed int64
	removed := 0
	deferred := len(c.jobs)
	for key, entry := range c.entries {
		if err := os.Remove(filepath.Join(c.dir, key+".m4a")); err == nil || errors.Is(err, os.ErrNotExist) {
			if entry.readers > 0 {
				deferred++
			} else {
				freed += entry.size
			}
			removed++
			c.retireLocked(key, entry)
		}
	}
	c.mu.Unlock()
	status, err := c.status(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"freed_bytes": freed, "removed": removed, "deferred": deferred, "cache": status})
	return nil
}

func transcodeHeaders(w http.ResponseWriter, plan object, cache string) {
	out := plan["output"].(object)
	w.Header().Set("Content-Type", "audio/mp4")
	w.Header().Set("X-Wildstring-Playback", "transcode")
	w.Header().Set("X-Wildstring-Codec", "aac")
	w.Header().Set("X-Wildstring-Bitrate-Kbps", strconv.Itoa(out["bitrate_kbps"].(int)))
	w.Header().Set("X-Wildstring-Start-Ms", strconv.Itoa(plan["start_ms"].(int)))
	w.Header().Set("X-Wildstring-Duration-Ms", strconv.FormatInt(plan["duration_ms"].(int64), 10))
	w.Header().Set("X-Wildstring-Cache", cache)
}
func (c *transcodeCache) open(key string) (*os.File, os.FileInfo, func()) {
	c.mu.Lock()
	defer c.mu.Unlock()
	entry, ok := c.entries[key]
	if !ok {
		return nil, nil, nil
	}
	path := filepath.Join(c.dir, key+".m4a")
	f, err := os.Open(path)
	if err != nil {
		c.retireLocked(key, entry)
		return nil, nil, nil
	}
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != entry.size {
		f.Close()
		c.retireLocked(key, entry)
		return nil, nil, nil
	}
	entry.used = time.Now()
	entry.readers++
	_ = os.Chtimes(path, entry.used, entry.used)
	release := func() {
		f.Close()
		c.mu.Lock()
		entry.readers--
		if entry.retired && entry.readers == 0 {
			c.bytes -= entry.size
		}
		c.mu.Unlock()
	}
	return f, info, release
}

func (c *transcodeCache) serve(w http.ResponseWriter, r *http.Request, f *os.File, t trackRecord, plan object, id string) error {
	return c.serveWithSource(w, r, t, plan, id, func() (*os.File, func(), error) { return f, func() {}, nil })
}

func (c *transcodeCache) serveWithSource(w http.ResponseWriter, r *http.Request, t trackRecord, plan object, id string, source func() (*os.File, func(), error)) error {
	if c.initErr != nil {
		return failure(503, "transcoding_unavailable")
	}
	key := cacheKey(id, t, plan)
	deadline := time.NewTimer(5 * time.Second)
	defer deadline.Stop()
	if _, err := c.settings(r.Context()); err != nil {
		return err
	}
	for {
		if cached, info, release := c.open(key); cached != nil {
			defer release()
			transcodeHeaders(w, plan, "hit")
			w.Header().Set("ETag", `"`+key+`"`)
			http.ServeContent(w, r, info.Name(), info.ModTime(), cached)
			return nil
		}
		if r.Method == http.MethodHead {
			transcodeHeaders(w, plan, "encoding")
			w.Header().Set("Accept-Ranges", "none")
			w.WriteHeader(200)
			return nil
		}
		c.mu.Lock()
		if job := c.jobs[key]; job != nil {
			c.mu.Unlock()
			select {
			case <-job.done:
				if job.err != nil {
					return failure(503, "transcoding_failed")
				}
				continue
			case <-r.Context().Done():
				return r.Context().Err()
			}
		}
		// A producer may have published between open and this lock.
		if c.entries[key] != nil {
			c.mu.Unlock()
			continue
		}
		if len(c.jobs) < c.config.MaxConcurrent {
			job := &transcodeJob{done: make(chan struct{}), epoch: c.epoch}
			c.jobs[key] = job
			c.mu.Unlock()

			result := errTranscodeAborted
			func() {
				defer func() {
					c.mu.Lock()
					c.bytes -= job.size
					job.err = result
					delete(c.jobs, key)
					close(job.done)
					c.slots.notify()
					c.mu.Unlock()
				}()
				file, release, err := source()
				if release != nil {
					defer release()
				}
				if err != nil {
					result = err
					return
				}
				result = c.encode(w, file, t, plan, key, job)
			}()
			if result == errTranscodeAborted {
				panic(http.ErrAbortHandler)
			}
			return result
		}
		changed := c.slots.subscribe()
		c.mu.Unlock()
		select {
		case <-deadline.C:
			w.Header().Set("Retry-After", "5")
			return failure(429, "transcoding_busy")
		case <-r.Context().Done():
			return r.Context().Err()
		case <-changed:
		}
	}
}

var errTranscodeAborted = errors.New("transcode stream interrupted")

func (c *transcodeCache) encode(w http.ResponseWriter, source *os.File, t trackRecord, plan object, key string, job *transcodeJob) error {
	out := plan["output"].(object)
	bitrate := out["bitrate_kbps"].(int)
	channels := out["channels"].(int)
	start := plan["start_ms"].(int)
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		return failure(503, "transcoding_unavailable")
	}
	before, err := source.Stat()
	if err != nil || before.Size() != t.Size || (!strings.HasPrefix(t.RelativePath, "gdrive/") && before.ModTime().UnixNano() != t.Mtime) {
		return failure(409, "track_changed")
	}
	temp, err := os.CreateTemp(c.dir, key+"-*.part")
	if err != nil {
		return failure(503, "transcoding_unavailable")
	}
	tempPath := temp.Name()
	defer os.Remove(tempPath)
	defer temp.Close()
	ctx, cancel := context.WithTimeout(c.ctx, time.Hour)
	defer cancel()
	cmd := exec.CommandContext(ctx, "ffmpeg", "-hide_banner", "-loglevel", "error", "-ss", fmt.Sprintf("%.3f", float64(start)/1000), "-i", "/dev/fd/3", "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-c:a", "aac", "-profile:a", "aac_low", "-b:a", strconv.Itoa(bitrate)+"k", "-ar", "48000", "-ac", strconv.Itoa(channels), "-movflags", "frag_keyframe+empty_moov+default_base_moof", "-f", "mp4", "pipe:1")
	cmd.ExtraFiles = []*os.File{source}
	pipe, err := cmd.StdoutPipe()
	if err != nil {
		return failure(503, "transcoding_unavailable")
	}
	if err := cmd.Start(); err != nil {
		return failure(503, "transcoding_unavailable")
	}
	defer func() {
		if cmd.ProcessState == nil {
			cancel()
			_ = cmd.Wait()
		}
	}()
	buf := make([]byte, 32768)
	wrote := false
	clientGone := false
	cacheOK := true
	for {
		n, readErr := pipe.Read(buf)
		if n > 0 {
			if cacheOK {
				c.mu.Lock()
				limit := int64(c.config.MaxSizeMB) << 20
				if job.epoch == c.epoch && c.bytes+int64(n) > limit {
					c.pruneLocked(c.config, int64(n))
				}
				if c.bytes+int64(n) > limit || job.epoch != c.epoch {
					cacheOK = false
				} else {
					c.bytes += int64(n)
					job.size += int64(n)
				}
				c.mu.Unlock()
				if cacheOK {
					if _, e := temp.Write(buf[:n]); e != nil {
						cacheOK = false
					}
				}
			}
			if !clientGone {
				if !wrote {
					w.Header().Set("X-Content-Type-Options", "nosniff")
					w.Header().Set("Content-Type", "audio/mp4")
					transcodeHeaders(w, plan, "encoding")
					w.Header().Set("Accept-Ranges", "none")
					wrote = true
				}
				if _, err := w.Write(buf[:n]); err != nil {
					clientGone = true
				}
			}
		}
		if readErr != nil {
			if readErr != io.EOF {
				cacheOK = false
			}
			break
		}
	}
	cmdErr := cmd.Wait()
	if cmdErr != nil {
		cacheOK = false
	}
	if cacheOK {
		info, e := source.Stat()
		if e != nil || info.Size() != before.Size() || !info.ModTime().Equal(before.ModTime()) {
			cacheOK = false
		}
	}
	if cacheOK {
		if temp.Sync() != nil || !validateEncoded(ctx, tempPath, channels, float64(t.Duration-int64(start))/1000) {
			cacheOK = false
		}
	}
	if temp.Close() != nil {
		cacheOK = false
	}
	c.mu.Lock()
	if cacheOK && job.epoch == c.epoch {
		if err := os.Rename(tempPath, filepath.Join(c.dir, key+".m4a")); err == nil {
			c.entries[key] = &transcodeEntry{size: job.size, used: time.Now()}
			job.size = 0
		} else {
			cacheOK = false
		}
	}
	c.mu.Unlock()
	if !wrote {
		return failure(503, "transcoding_failed")
	}
	// Response has started. Failure is reflected by a truncated stream, never a JSON body.
	if cmdErr != nil {
		return errTranscodeAborted
	}
	return nil
}
func validateEncoded(ctx context.Context, path string, channels int, expected float64) bool {
	probeCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	output, err := exec.CommandContext(probeCtx, "ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=codec_name,sample_rate,channels:format=duration", "-of", "json", path).Output()
	if err != nil {
		return false
	}
	var result struct {
		Streams []struct {
			Codec    string `json:"codec_name"`
			Rate     string `json:"sample_rate"`
			Channels int    `json:"channels"`
		} `json:"streams"`
		Format struct {
			Duration string `json:"duration"`
		} `json:"format"`
	}
	if json.Unmarshal(output, &result) != nil || len(result.Streams) != 1 {
		return false
	}
	stream := result.Streams[0]
	duration, err := strconv.ParseFloat(result.Format.Duration, 64)
	return err == nil && stream.Codec == "aac" && stream.Rate == "48000" && stream.Channels == channels && duration > 0 && duration >= expected-2 && duration <= expected+2
}
