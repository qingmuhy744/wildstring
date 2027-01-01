package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func TestTranscodeCacheHTTP(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	if _, err := exec.LookPath("ffprobe"); err != nil {
		t.Skip("ffprobe unavailable")
	}
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	name := fmt.Sprintf("transcode_test_%d", time.Now().UnixNano())
	ident := pgx.Identifier{name}.Sanitize()
	if _, err = base.Exec(ctx, "CREATE SCHEMA "+ident); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+ident+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = name
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err = db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	source := filepath.Join(dir, "tone.flac")
	if output, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:a", "flac", source).CombinedOutput(); err != nil {
		t.Fatalf("fixture: %v %s", err, output)
	}
	info, err := os.Stat(source)
	if err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('u','u','x','owner'),('l','l','x','user');
 INSERT INTO sessions VALUES($1,'u',now()+interval '1 hour'),($2,'l',now()+interval '1 hour');
 INSERT INTO libraries(id,name) VALUES('lib','lib'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('u','lib','manager');INSERT INTO user_library_access VALUES('l','lib');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 VALUES('audio','lib','tone.flac',$3,$4,'audio','audio','{"title":"audio","status":"available","format":"flac","duration_ms":3000,"channels":1}')`, pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), tokenHash("listener"), info.Size(), info.ModTime().UnixNano())
	if err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	lifetime, cancel := context.WithCancel(ctx)
	defer cancel()
	cacheDir := filepath.Join(dir, "cache", "transcoding")
	s := &server{db: db, media: root, transcoding: newTranscodeCache(lifetime, db, cacheDir)}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/v1/tracks/{track}/playback", s.protected(s.playback))
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(s.stream))
	s.registerTranscoding(mux)
	request := func(method, path, body, who, rangeHeader string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		if rangeHeader != "" {
			r.Header.Set("Range", rangeHeader)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	plain := request("GET", "/api/v1/tracks/audio/playback", "", "owner", "")
	var original struct {
		Source, Output struct {
			Depth int `json:"bit_depth"`
		}
	}
	if plain.Code != 200 || json.Unmarshal(plain.Body.Bytes(), &original) != nil || original.Source.Depth != 16 || original.Output.Depth != 16 {
		t.Fatalf("original playback: %d %s", plain.Code, plain.Body)
	}
	partial := request("GET", "/api/v1/tracks/audio/stream", "", "owner", "bytes=0-3")
	if partial.Code != 206 || partial.Body.String() != "fLaC" {
		t.Fatalf("original range: %d (%d bytes)", partial.Code, partial.Body.Len())
	}
	path := "/api/v1/tracks/audio/playback?format=aac&bitrate_kbps=192&start_ms=1000"
	w := request("GET", path, "", "owner", "")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var plan struct {
		StreamURL  string `json:"stream_url"`
		CacheState string `json:"cache_state"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &plan); err != nil {
		t.Fatal(err)
	}
	if plan.CacheState != "miss" {
		t.Fatal(w.Body.String())
	}
	w = request("HEAD", plan.StreamURL, "", "owner", "")
	if w.Code != 200 || w.Body.Len() != 0 || w.Header().Get("Content-Length") != "" {
		t.Fatal(w.Code, w.Header())
	}
	w = request("GET", plan.StreamURL, "", "owner", "bytes=0-9")
	if w.Code != 200 || w.Header().Get("X-Wildstring-Cache") != "encoding" || w.Header().Get("Accept-Ranges") != "none" {
		t.Fatal(w.Code, w.Header())
	}
	full := w.Body.Len()
	if full < 100 {
		t.Fatal("empty audio")
	}
	w = request("GET", path, "", "owner", "")
	if err := json.Unmarshal(w.Body.Bytes(), &plan); err != nil {
		t.Fatal(err)
	}
	if plan.CacheState != "hit" {
		t.Fatal(w.Body.String())
	}
	w = request("GET", plan.StreamURL, "", "listener", "bytes=0-9")
	if w.Code != 206 || w.Body.Len() != 10 || w.Header().Get("X-Wildstring-Cache") != "hit" || w.Header().Get("ETag") == "" {
		t.Fatal(w.Code, w.Header(), w.Body.Len())
	}
	w = request("HEAD", plan.StreamURL, "", "owner", "")
	if w.Code != 200 || w.Header().Get("Content-Length") != fmt.Sprint(full) {
		t.Fatal(w.Code, w.Header())
	}
	w = request("GET", plan.StreamURL, "", "owner", "bytes=99999999-")
	if w.Code != 416 {
		t.Fatal(w.Code, w.Header())
	}
	w = request("GET", "/api/v1/manage/transcoding", "", "listener", "")
	if w.Code != 403 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = request("GET", "/api/v1/manage/transcoding", "", "owner", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"cache_entries":1`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = request("PUT", "/api/v1/manage/transcoding", `{"version":1,"retention_days":5,"max_size_mb":16,"max_concurrent":1}`, "owner", "")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = request("PUT", "/api/v1/manage/transcoding", `{"version":1,"retention_days":5,"max_size_mb":16,"max_concurrent":1}`, "owner", "")
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	reader := &pausedResponse{header: http.Header{}, started: make(chan struct{}), release: make(chan struct{})}
	readerRequest := httptest.NewRequest("GET", plan.StreamURL, nil)
	readerRequest.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	readerDone := make(chan struct{})
	go func() { defer close(readerDone); mux.ServeHTTP(reader, readerRequest) }()
	select {
	case <-reader.started:
	case <-time.After(5 * time.Second):
		t.Fatal("cached read did not begin")
	}
	w = request("DELETE", "/api/v1/manage/transcoding/cache", "", "owner", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"removed":1`) || !strings.Contains(w.Body.String(), `"deferred":1`) {
		close(reader.release)
		t.Fatal(w.Code, w.Body.String())
	}
	var cleanup struct {
		Freed int64 `json:"freed_bytes"`
		Cache struct {
			Bytes int64 `json:"cache_bytes"`
		} `json:"cache"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &cleanup); err != nil || cleanup.Freed != 0 || cleanup.Cache.Bytes == 0 {
		close(reader.release)
		t.Fatal(w.Body.String(), err)
	}
	close(reader.release)
	select {
	case <-readerDone:
	case <-time.After(5 * time.Second):
		t.Fatal("cached read did not finish")
	}
	w = request("GET", "/api/v1/manage/transcoding", "", "owner", "")
	if !strings.Contains(w.Body.String(), `"cache_bytes":0`) {
		t.Fatal(w.Body.String())
	}
	w = request("GET", path, "", "owner", "")
	if err := json.Unmarshal(w.Body.Bytes(), &plan); err != nil {
		t.Fatal(err)
	}
	if plan.CacheState != "miss" {
		t.Fatal(w.Body.String())
	}
	if _, err = os.Stat(source); err != nil {
		t.Fatal("source was removed", err)
	}
	blocked := &pausedResponse{header: http.Header{}, started: make(chan struct{}), release: make(chan struct{})}
	r := httptest.NewRequest("GET", plan.StreamURL, nil)
	r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	done := make(chan struct{})
	go func() { defer close(done); mux.ServeHTTP(blocked, r) }()
	select {
	case <-blocked.started:
	case <-time.After(5 * time.Second):
		t.Fatal("encoding did not begin")
	}
	w = request("GET", path, "", "owner", "")
	if err := json.Unmarshal(w.Body.Bytes(), &plan); err != nil {
		close(blocked.release)
		t.Fatal(err)
	}
	if plan.CacheState != "encoding" {
		close(blocked.release)
		t.Fatal(w.Body.String())
	}
	w = request("DELETE", "/api/v1/manage/transcoding/cache", "", "owner", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"deferred":1`) {
		close(blocked.release)
		t.Fatal(w.Code, w.Body.String())
	}
	close(blocked.release)
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("encoding did not finish")
	}
	w = request("GET", path, "", "owner", "")
	if err := json.Unmarshal(w.Body.Bytes(), &plan); err != nil {
		t.Fatal(err)
	}
	if plan.CacheState != "miss" {
		t.Fatal(w.Body.String())
	}
}

type pausedResponse struct {
	header  http.Header
	started chan struct{}
	release chan struct{}
}

func (w *pausedResponse) Header() http.Header { return w.header }
func (w *pausedResponse) WriteHeader(int)     {}
func (w *pausedResponse) Write(data []byte) (int, error) {
	select {
	case <-w.started:
	default:
		close(w.started)
		<-w.release
	}
	return len(data), nil
}

func TestTranscodeCachePrunesOldest(t *testing.T) {
	dir := t.TempDir()
	old := strings.Repeat("a", 64)
	newer := strings.Repeat("b", 64)
	data := make([]byte, 600000)
	for _, key := range []string{old, newer} {
		if err := os.WriteFile(filepath.Join(dir, key+".m4a"), data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	c := &transcodeCache{dir: dir, entries: map[string]*transcodeEntry{old: {size: int64(len(data)), used: time.Now().Add(-time.Hour)}, newer: {size: int64(len(data)), used: time.Now()}}, bytes: int64(2 * len(data))}
	c.pruneLocked(transcodeSettings{RetentionDays: 7, MaxSizeMB: 1}, 0)
	if len(c.entries) != 1 || c.entries[newer] == nil || c.bytes != int64(len(data)) {
		t.Fatal(c.entries, c.bytes)
	}
	if _, err := os.Stat(filepath.Join(dir, old+".m4a")); !os.IsNotExist(err) {
		t.Fatal("oldest entry not evicted", err)
	}
}

func TestTranscodeCacheInterruptedStream(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, "UPDATE transcoding_settings SET max_concurrent=1"); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	writeTool := func(name, script string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name), []byte("#!/bin/sh\n"+script+"\n"), 0700); err != nil {
			t.Fatal(err)
		}
	}
	writeTool("ffmpeg", "printf partial; exit 1")
	writeTool("ffprobe", `echo '{"streams":[{"codec_name":"aac","sample_rate":"48000","channels":2}],"format":{"duration":"3"}}'`)
	cache := newTranscodeCache(ctx, s.db, t.TempDir())
	f, err := os.CreateTemp(dir, "source")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		t.Fatal(err)
	}
	track := trackRecord{Size: info.Size(), Mtime: info.ModTime().UnixNano(), Duration: 3000}
	plan := object{"start_ms": 0, "duration_ms": track.Duration, "output": object{"bitrate_kbps": 192, "channels": 2}}
	var job *transcodeJob
	releases := 0
	source := func() (*os.File, func(), error) {
		job = cache.jobs[cacheKey("broken", track, plan)]
		return f, func() { releases++ }, nil
	}
	w := httptest.NewRecorder()
	func() {
		defer func() {
			if got := recover(); got != http.ErrAbortHandler {
				t.Fatalf("mid-stream error = %v", got)
			}
		}()
		_ = cache.serveWithSource(w, httptest.NewRequest("GET", "/", nil), track, plan, "broken", source)
	}()
	if w.Body.String() != "partial" || len(cache.jobs) != 0 || releases != 1 || cache.bytes != 0 || len(cache.entries) != 0 {
		t.Fatalf("body=%q jobs=%d releases=%d bytes=%d entries=%d", w.Body, len(cache.jobs), releases, cache.bytes, len(cache.entries))
	}
	select {
	case <-job.done:
		if job.err == nil {
			t.Fatal("waiters saw success after FFmpeg failed")
		}
	default:
		t.Fatal("same-key waiters still blocked")
	}
	// Only housekeeping should visit unrelated expired entries while there
	// is room for the chunks being encoded.
	cache.entries["expired"] = &transcodeEntry{used: time.Now().Add(-30 * 24 * time.Hour)}
	writeTool("ffmpeg", "printf complete")
	for _, id := range []string{"broken", "other"} {
		retryCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
		w := httptest.NewRecorder()
		err := cache.serve(w, httptest.NewRequestWithContext(retryCtx, "GET", "/", nil), f, track, plan, id)
		cancel()
		if err != nil || w.Code != 200 || w.Body.String() != "complete" || cache.entries[cacheKey(id, track, plan)] == nil {
			t.Fatalf("retry %s: %v status=%d body=%q", id, err, w.Code, w.Body)
		}
	}
	if cache.entries["expired"] == nil {
		t.Fatal("encoding under capacity ran a full expiration pass")
	}
	cache.pruneLocked(cache.config, 0)
	if cache.entries["expired"] != nil || len(cache.entries) != 2 {
		t.Fatal("housekeeping did not expire just the old entry")
	}
}

func TestTranscodeCacheWaitsForSlot(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, "UPDATE transcoding_settings SET max_concurrent=1"); err != nil {
		t.Fatal(err)
	}
	cache := newTranscodeCache(ctx, s.db, t.TempDir())
	plan := object{"start_ms": 0, "output": object{"bitrate_kbps": 192, "channels": 2}}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	before := s.db.Stat().AcquireCount()
	started, release := make(chan struct{}), make(chan struct{})
	first := make(chan any, 1)
	go func() {
		defer func() { first <- recover() }()
		_ = cache.serveWithSource(httptest.NewRecorder(), httptest.NewRequestWithContext(ctx, "GET", "/", nil),
			trackRecord{}, plan, "first", func() (*os.File, func(), error) {
				close(started)
				<-release
				panic("source failed")
			})
	}()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	second := make(chan error, 1)
	go func() {
		second <- cache.serveWithSource(httptest.NewRecorder(), httptest.NewRequestWithContext(ctx, "GET", "/", nil),
			trackRecord{}, plan, "second", func() (*os.File, func(), error) { return nil, nil, os.ErrNotExist })
	}()
	for {
		cache.slots.mu.Lock()
		waiting := cache.slots.changed != nil
		cache.slots.mu.Unlock()
		if waiting || ctx.Err() != nil {
			close(release)
			break
		}
		time.Sleep(time.Millisecond)
	}
	if got := <-first; got != "source failed" {
		t.Fatalf("unexpected panic: %v", got)
	}
	if got := <-second; got != os.ErrNotExist {
		t.Fatalf("waiter did not acquire freed slot: %v", got)
	}
	if count := s.db.Stat().AcquireCount() - before; count != 2 || len(cache.jobs) != 0 {
		t.Fatalf("settings reads=%d jobs=%d", count, len(cache.jobs))
	}
}
