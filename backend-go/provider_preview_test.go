package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"image/jpeg"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/jackc/pgx/v5"
)

func TestProviderPreviewCache(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var s server
		t.Cleanup(s.startBackground())
		var calls atomic.Int32
		load := func(context.Context) (*providerImage, error) {
			calls.Add(1)
			return &providerImage{}, nil
		}
		var group sync.WaitGroup
		for range 3 {
			group.Go(func() { _, _ = s.cachedProviderPreview(t.Context(), "album.jpg", load) })
		}
		group.Wait()
		if calls.Load() != 1 {
			t.Fatal("parallel previews downloaded the same cover more than once")
		}
		time.Sleep(6 * time.Minute)
		_, _ = s.cachedProviderPreview(t.Context(), "album.jpg", load)
		if calls.Load() != 2 {
			t.Fatal("expired preview was reused")
		}
	})
}

func TestProviderPreviewCancellation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var s server
		t.Cleanup(s.startBackground())
		var calls atomic.Int32
		unblock := make(chan struct{})
		load := func(ctx context.Context) (*providerImage, error) {
			calls.Add(1)
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-unblock:
				return &providerImage{sha: "shared"}, nil
			}
		}
		ctx, cancel := context.WithCancel(t.Context())
		first := make(chan error, 1)
		go func() {
			_, err := s.cachedProviderPreview(ctx, "art", load)
			first <- err
		}()
		synctest.Wait()
		second := make(chan *providerImage, 1)
		go func() {
			image, _ := s.cachedProviderPreview(t.Context(), "art", load)
			second <- image
		}()
		synctest.Wait()
		cancel()
		if err := <-first; !errors.Is(err, context.Canceled) {
			t.Fatalf("cancelled request: %v", err)
		}
		close(unblock)
		if got := <-second; got == nil || got.sha != "shared" || calls.Load() != 1 {
			t.Fatalf("second request got %+v after %d downloads", got, calls.Load())
		}
		start := time.Now()
		_, err := s.cachedProviderPreview(t.Context(), "stalled", func(ctx context.Context) (*providerImage, error) {
			<-ctx.Done()
			return nil, ctx.Err()
		})
		if !errors.Is(err, context.DeadlineExceeded) || time.Since(start) != 20*time.Second {
			t.Fatalf("shared download ended after %v: %v", time.Since(start), err)
		}
	})
}

func TestProviderCoverDownloadRejectsUnsafeURLs(t *testing.T) {
	s := &server{providerTransport: contractTransport(func(r *http.Request) (*http.Response, error) {
		t.Fatalf("unexpected outbound request to %s", r.URL.Host)
		return nil, nil
	})}
	for _, raw := range []string{"https://127.0.0.1/art.jpg", "http://covers.example.org/art.jpg"} {
		_, err := s.downloadProviderCover(t.Context(), providerSettings{}, providerCredentials{}, raw)
		if !errors.Is(err, failure(422, "invalid_cover")) {
			t.Fatalf("URL %q: %v", raw, err)
		}
	}
}

func TestProviderCoverPreview(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerProviders(mux)
	ctx := t.Context()
	source := makeTestJPEG(t, 1400, 700)
	managed := t.TempDir()
	if err := os.WriteFile(filepath.Join(managed, "art.jpg"), source, 0600); err != nil {
		t.Fatal(err)
	}
	_, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('music','Music');
	 INSERT INTO music_library_storage(library_id,managed_root) VALUES('music',$1);
	 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','music','editor');
	 INSERT INTO user_library_access(user_id,library_id) VALUES('listener','music');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path)
	 SELECT id,'music',id||'.mp3',1,1,id,id,'{"status":"available","duration_ms":1000,"format":"mp3"}',
	    CASE WHEN id='imported' THEN 'art.jpg' END
	 FROM unnest(ARRAY['song','imported','online','unavailable']) id;
	 INSERT INTO music_provider_suggestions(id,track_id,metadata_version,provider,source_url,cover_url,fields,match)
	 SELECT id,track,1,'synthetic','','https://covers.example.org/'||art,fields::jsonb,jsonb_build_object('input_fingerprint',$2::text)
	 FROM (VALUES ('new','song','shared','{}'),('retry','song','retry','{}'),
	   ('raw','imported','shared','{}'),('saved','online','shared','{}'),
	   ('missing','unavailable','missing','{"title":"New title"}'),('gone','unavailable','gone','{}')) v(id,track,art,fields)`,
		pgx.QueryExecModeSimpleProtocol, managed, agentLookupFingerprint(object{"duration_ms": 1000}))
	if err != nil {
		t.Fatal(err)
	}
	calls := map[string]int{}
	s.providerTransport = contractTransport(func(r *http.Request) (*http.Response, error) {
		path := r.URL.Path
		calls[path]++
		status := 200
		switch path {
		case "/missing":
			status = 404
		case "/gone":
			status = 410
		case "/retry":
			if calls[path] == 1 {
				status = 503
			}
		}
		return &http.Response{StatusCode: status, Body: io.NopCloser(bytes.NewReader(source))}, nil
	})
	get := func(path, who string, status int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest("GET", "/api/v1/manage/providers/"+path, nil)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status || w.Header().Get("Cache-Control") != "private, no-store" {
			t.Fatalf("%s for %s returned %d, headers %v", path, who, w.Code, w.Header())
		}
		return w
	}
	const preview = "suggestions/new/cover-preview"
	get(preview, "listener", 403)
	if len(calls) != 0 {
		t.Fatal("listener triggered a download")
	}
	thumb := get(preview, "owner", 200)
	full := get(preview+"?size=original", "owner", 200)
	get(preview, "listener", 403)
	sum := sha256.Sum256(full.Body.Bytes())
	sha := hex.EncodeToString(sum[:])
	for response, width := range map[*httptest.ResponseRecorder]int{thumb: 350, full: 1200} {
		cfg, err := jpeg.DecodeConfig(bytes.NewReader(response.Body.Bytes()))
		if err != nil || cfg.Width != width || cfg.Height != width/2 || response.Header().Get("X-Cover-SHA256") != sha {
			t.Fatalf("invalid preview geometry or hash: %+v %v %v", cfg, response.Header(), err)
		}
	}
	candidate, err := s.loadProviderCover(ctx, httptest.NewRequest("GET", "/", nil), user{ID: "owner", Profile: "owner"}, "new")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.prepareReviewedCover(ctx, candidate, tokenHash("changed")); !errors.Is(err, failure(409, "cover_candidate_changed")) {
		t.Fatalf("accepted changed artwork: %v", err)
	}
	if _, err = s.media.Stat("provider-covers"); !os.IsNotExist(err) {
		t.Fatal("preview or failed confirmation persisted artwork")
	}
	path, err := s.prepareReviewedCover(ctx, candidate, sha)
	if err != nil {
		t.Fatal(err)
	}
	if data, err := s.media.ReadFile(path); err != nil || !bytes.Equal(data, full.Body.Bytes()) {
		t.Fatalf("saved bytes differ from the confirmed image: %v", err)
	}
	if _, err = s.db.Exec(ctx, "UPDATE tracks SET cover_path=$1 WHERE id='online'", path); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"raw", "saved", "missing", "gone"} {
		get("suggestions/"+id+"/cover-preview", "owner", 410)
	}
	get("suggestions/saved/cover-preview", "listener", 403)
	get("suggestions/saved/cover-preview", "owner", 410)
	get(preview, "owner", 200)
	if calls["/shared"] != 1 {
		t.Fatalf("preview, comparison and save downloaded the shared cover %d times", calls["/shared"])
	}
	var result struct{ Suggestions []agentCandidate }
	response := get("tracks/unavailable", "owner", 200)
	if err = json.Unmarshal(response.Body.Bytes(), &result); err != nil || len(result.Suggestions) != 1 ||
		result.Suggestions[0].CoverURL != nil || providerMetadata(result.Suggestions[0].Fields)["title"] != "New title" {
		t.Fatalf("missing covers must leave useful fields available: %v %s", err, response.Body)
	}
	const retry = "suggestions/retry/cover-preview"
	get(retry, "owner", 502)
	if retried := get(retry, "owner", 200); retried.Header().Get("X-Cover-SHA256") != sha {
		t.Fatal("same artwork at a different URL produced a different hash")
	}
}
