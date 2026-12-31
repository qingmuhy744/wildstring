package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestServerTransportAndAvatarPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "fixture-security-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	s.dummyHash = hash
	var portrait bytes.Buffer
	if err = jpeg.Encode(&portrait, image.NewRGBA(image.Rect(0, 0, 10, 20)), nil); err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_TRUSTED_PROXIES", "192.0.2.0/24")
	handler := s.handler(t.TempDir())
	call := func(method, path, body, remote, host, forwarded string, cookie *http.Cookie, expected int) *httptest.ResponseRecorder {
		t.Helper()
		request := httptest.NewRequest(method, "http://wildstring.test/api/v1"+path, strings.NewReader(body))
		request.RemoteAddr, request.Host = remote, host
		request.Header.Set("X-Wildstring-Client", "web")
		request.Header.Set("X-Forwarded-Proto", forwarded)
		if cookie != nil {
			request.AddCookie(cookie)
		}
		result := httptest.NewRecorder()
		handler.ServeHTTP(result, request)
		if result.Code != expected {
			t.Fatalf("%s %s: status %d want %d, %s", method, path, result.Code, expected, result.Body.String())
		}
		return result
	}
	const outside = "203.0.113.5:12345"
	const proxy = "192.0.2.5:12345"
	const host = "wildstring.test"
	login := fmt.Sprintf(`{"username":"admin","password":%q}`, password)
	original := call("POST", "/auth/login", login, outside, host, "https", nil, 200).Result().Cookies()[0]
	if original.Secure {
		t.Fatal("untrusted proxy switched session transport")
	}
	call("PATCH", "/manage/server", `{"connection_policy":"mixed","name":"合成实例"}`, outside, host, "https", original, 200)
	call("GET", "/manage/server", "", outside, host, "", original, 401)
	visibleHTTP := call("POST", "/auth/login", login, outside, host, "https", nil, 200).Result().Cookies()[0]
	visibleHTTPS := call("POST", "/auth/login", login, proxy, host, "https", nil, 200).Result().Cookies()[0]
	if visibleHTTP.Secure || !visibleHTTPS.Secure || visibleHTTP.Name == visibleHTTPS.Name {
		t.Fatal("HTTP and HTTPS cookie partitions invalid")
	}
	call("GET", "/manage/server", "", outside, host, "", visibleHTTPS, 401)
	call("GET", "/manage/server", "", proxy, host, "https", visibleHTTP, 401)
	call("POST", "/auth/avatar?account=admin", portrait.String(), proxy, host, "https", visibleHTTPS, 200)
	call("GET", "/auth/avatar?account=someone-else", "", proxy, host, "https", visibleHTTPS, 409)
	jpg := call("GET", "/auth/avatar", "", proxy, host, "https", visibleHTTPS, 200)
	image, err := jpeg.Decode(jpg.Body)
	if err != nil || image.Bounds().Dx() != 256 || image.Bounds().Dy() != 256 {
		t.Fatal("wrong normalized avatar")
	}
	call("PUT", "/manage/access", `{"enabled":true,"hosts":["WILDSTRING.TEST"],"version":1}`, proxy, host, "https", visibleHTTPS, 200)
	call("GET", "/server", "", proxy, "different.test", "https", nil, 400)
	call("PATCH", "/manage/server", `{"connection_policy":"https_only"}`, proxy, host, "https", visibleHTTPS, 200)
	call("GET", "/auth/status", "", outside, host, "https", visibleHTTP, 403)
	call("GET", "/server", "", outside, host, "https", nil, 200)
	call("POST", "/auth/password", fmt.Sprintf(`{"current_password":%q,"new_password":"changed-test-password"}`, password), proxy, host, "https", visibleHTTPS, 204)
	call("GET", "/manage/server", "", proxy, host, "https", visibleHTTPS, 401)
	call("POST", "/auth/login", `{"username":"admin","password":"changed-test-password"}`, proxy, host, "https", nil, 200)
}

func TestPodcastIdentityDirectoryAndCleanupPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "fixture-directory-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	s.dummyHash = hash
	if _, err = s.db.Exec(ctx, `INSERT INTO podcast_shows(id,title,metadata,feed_url,itunes_id) VALUES
	 ('a','Program A','{"title":"Program A","author":"Voice"}','https://example.test/one.xml','12345'),
	 ('b','Program B','{"title":"Program B","author":"Voice"}','https://example.test/two.xml','12345');
	 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata,upstream_audio) VALUES
	 ('ea','a','podcasts/ea.wav',now(),'{"guid":"same","title":"First","duration_seconds":10}','https://example.test/first.wav'),
	 ('eb','b','',now()-interval '1 day','{"guid":"same","title":"First old","duration_seconds":10}','https://example.test/first.wav'),
	 ('ec','b','',now()-interval '2 day','{"guid":"separate","title":"Second","duration_seconds":10}','https://example.test/second.wav');
	 INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family','admin','manager') ON CONFLICT(library_id,user_id) DO UPDATE SET role='manager';
	 INSERT INTO podcast_library_shows(show_id,library_id) SELECT id,'family' FROM podcast_shows;
	 INSERT INTO podcast_follows VALUES('admin','a'),('admin','b');

	 INSERT INTO podcast_favorites(user_id,episode_id) VALUES('admin','eb')`); err != nil {
		t.Fatal(err)
	}
	// Re-executing the schema preserves verified duplicate records for review.
	if _, err = s.db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	if err = s.media.MkdirAll("podcasts", 0700); err != nil {
		t.Fatal(err)
	}
	if err = s.media.WriteFile("podcasts/ea.wav", rssFixtureWAV(), 0600); err != nil {
		t.Fatal(err)
	}
	var poster bytes.Buffer
	if err = jpeg.Encode(&poster, image.NewRGBA(image.Rect(0, 0, 5, 5)), nil); err != nil {
		t.Fatal(err)
	}
	var searches atomic.Int64
	s.podcastHTTP = &http.Client{Transport: contractTransport(func(r *http.Request) (*http.Response, error) {
		body := []byte(`{"results":[{"collectionId":12345,"collectionName":"Program A","artistName":"Voice","feedUrl":"https://example.test/one.xml","artworkUrl600":"https://example.test/cover.jpg"}]}`)
		switch r.URL.Host {
		case "itunes.apple.com":
			searches.Add(1)
		case "example.test":
			if r.URL.Path != "/cover.jpg" {
				t.Errorf("unexpected podcast fetch %s", r.URL.Path)
			}
			body = poster.Bytes()
		default:
			t.Errorf("unexpected podcast host %s", r.URL.Host)
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
	})}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	actor := newRSSFixtureClient(t, app.URL)
	actor.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	search := actor.request("GET", "/podcasts/search?q=program", nil, 200)
	results := search["items"]
	if results == nil {
		results = search["results"]
	}
	hits, _ := results.([]any)
	if len(hits) != 1 {
		t.Fatalf("unexpected search response %v", search)
	}
	requests := searches.Load()
	actor.request("GET", "/podcasts/search?q=program", nil, 200)
	if searches.Load() != requests {
		t.Fatal("directory response not cached")
	}
	item := remoteObject(hits[0])
	if candidate, _ := item["artwork_key"].(string); candidate != "" {
		if item["artwork_url"] != "/api/v1/podcasts/directory-cover/"+candidate {
			t.Fatal("external artwork exposed", item["artwork_url"])
		}
		resp, err := actor.http.Get(app.URL + "/api/v1/podcasts/directory-cover/" + candidate)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 || resp.Header.Get("ETag") == "" {
			t.Fatalf("invalid directory artwork %d", resp.StatusCode)
		}
	} else {
		t.Fatal("directory artwork key missing")
	}
	assigned := actor.request("PUT", "/podcasts/a/publisher", object{"version": 1, "name": " Voice  Originals "}, 200)
	publisher := remoteObject(remoteObject(assigned["podcast"])["publisher"])
	if publisher["name"] != "Voice Originals" {
		t.Fatalf("publisher not indexed %v", assigned)
	}
	actor.request("GET", "/podcasts/publishers/"+publisher["id"].(string), nil, 200)
	if _, err = s.db.Exec(ctx, `UPDATE podcast_shows SET itunes_checked_at=now(),itunes_check_status='verified';
	 INSERT INTO podcast_resource_state(episode_id,protected) VALUES('ea',true)`); err != nil {
		t.Fatal(err)
	}
	merge := actor.request("POST", "/podcasts/identity/merge", object{"podcast_ids": []string{"a", "b"}}, 200)
	if merge["episodes_matched"] != float64(1) || merge["episodes_moved"] != float64(1) {
		t.Fatalf("unexpected duplicate merge %v", merge)
	}
	var last struct{ ID, Episode string }
	if err = s.db.QueryRow(ctx, `SELECT e.show_id,f.episode_id FROM podcast_favorites f JOIN podcast_episodes e ON e.id=f.episode_id`).Scan(&last.ID, &last.Episode); err != nil {
		t.Fatal(err)
	}
	if last.Episode != "ea" {
		t.Fatalf("episode favorite not migrated %v", last)
	}
	actor.request("PUT", "/podcasts/episodes/ea/favorite", object{"favorite": false}, 200)
	resourceSettings := actor.request("GET", "/podcasts/resources/settings", nil, 200)
	actor.request("PUT", "/podcasts/resources/settings", object{"version": resourceSettings["version"], "enabled": true, "retention_days": 0}, 200)
	actor.request("POST", "/podcasts/resources/cleanup", object{"dry_run": false}, 200)
	if _, err = s.media.Stat("podcasts/ea.wav"); err != nil {
		t.Fatal("protected audio removed")
	}
	var version int
	if err = s.db.QueryRow(ctx, "SELECT version FROM podcast_resource_state WHERE episode_id='ea'").Scan(&version); err != nil {
		t.Fatal(err)
	}
	actor.request("PUT", "/podcasts/resources/ea/protection", object{"version": version, "protected": false}, 200)
	// An active stream's lease still holds the file after owner protection ends.
	if _, err = s.db.Exec(ctx, "INSERT INTO podcast_resource_leases VALUES('in-flight','ea',now()+interval '10 seconds')"); err != nil {
		t.Fatal(err)
	}
	actor.request("POST", "/podcasts/resources/cleanup", object{"dry_run": false}, 200)
	if _, err = s.media.Stat("podcasts/ea.wav"); err != nil {
		t.Fatal("leased audio removed")
	}
	if _, err = s.db.Exec(ctx, "UPDATE podcast_resource_leases SET expires_at=$1", time.Now().Add(-time.Minute)); err != nil {
		t.Fatal(err)
	}
	actor.request("POST", "/podcasts/resources/cleanup", object{"dry_run": false}, 200)
	if _, err = s.media.Stat("podcasts/ea.wav"); err == nil {
		t.Fatal("unretained file not removed")
	}
}

func TestLyricScanQuality(t *testing.T) {
	var value normalizedPluginLyrics
	if err := json.Unmarshal([]byte(`{"kind":"synced","format":"lrc","lines":[{"text":"Music","time_ms":400,"words":[{"text":"Music","start_ms":400,"end_ms":800}]}],
	  "layers":{"translation":[{"text":"音乐","time_ms":400}]}}`), &value); err != nil {
		t.Fatal(err)
	}
	if q := lyricQuality(value); q.Level != 5 || !q.reaches(3) || !q.reaches(5) {
		t.Fatalf("quality %v", q)
	}
}

func TestPodcastResourcePageAndSizeUpgrade(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	// Simulate a multi-library installation with the old size name. The fixture
	// has no files on disk, so listing it must not depend on filesystem access.
	if _, err := s.db.Exec(ctx, `
 ALTER TABLE podcast_episodes RENAME COLUMN file_size TO media_bytes;
 DROP INDEX podcast_follows_show,playlist_tracks_track,book_listening_user;
 INSERT INTO users(id,username,password_hash,profile) VALUES('a','a','','owner'),('b','b','','user'),('revoked','revoked','','user');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('s','Programme','{}');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','s');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('family','a'),('family','b');
 INSERT INTO podcast_episodes(id,show_id,relative_path,metadata,published_at,media_bytes) VALUES
  ('a','s','one.mp3','{}',now(),123),('b','s','one.mp3','{"title":"Second"}',now(),123),
  ('c','s','two.mp3','{}',now(),45),('not-downloaded','s','','{}',now(),NULL);
 INSERT INTO podcast_saved_episodes VALUES('a','b'),('b','b'),('revoked','b');
 INSERT INTO podcast_automatic_saves VALUES('a','b');
 INSERT INTO podcast_favorites(user_id,episode_id) VALUES('a','b'),('revoked','b');
 INSERT INTO podcast_resource_leases VALUES('active','b',now()+interval '1 hour');
 INSERT INTO podcast_resource_state(episode_id,protected,version) VALUES('b',true,3);
 `); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if err := runMigrations(ctx, s.db); err != nil {
			t.Fatal(err)
		}
		if _, err := s.db.Exec(ctx, performanceSchema); err != nil {
			t.Fatal(err)
		}
	}
	// Include the partial and reverse-lookup indexes. PKs with the same
	// trailing columns do not suffice for lookups by the trailing column alone.
	names := strings.Fields(`listening_recent listening_user_recent listening_track
 podcast_follows_show podcast_favorites_episode podcast_saved_episode podcast_auto_episode
 podcast_cache_episode podcast_resume_recent books_library_recent book_reading_user book_listening_user
 track_state_track playlist_tracks_track sessions_user sessions_expiry recommendation_feedback_scope`)
	var missing []string
	if err := s.db.QueryRow(ctx, `SELECT ARRAY(SELECT n FROM unnest($1::text[]) n WHERE NOT EXISTS(
 SELECT FROM pg_index WHERE indexrelid=to_regclass(n) AND indisvalid))`, names).Scan(&missing); err != nil || len(missing) != 0 {
		t.Fatalf("missing indexes %v: %v", missing, err)
	}
	for _, offset := range []int{1, 4} {
		r := httptest.NewRequest("GET", fmt.Sprintf("/api/v1/podcasts/resources?limit=1&offset=%d", offset), nil)
		w := httptest.NewRecorder()
		if err := s.listPodcastResources(w, r, user{ID: "a", Profile: "owner"}); err != nil {
			t.Fatal(err)
		}
		var page struct {
			Items []podcastResource `json:"items"`
			Total int               `json:"total"`
			Size  int               `json:"total_bytes"`
		}
		if err := json.Unmarshal(w.Body.Bytes(), &page); err != nil || page.Total != 3 || page.Size != 168 || page.Items == nil {
			t.Fatalf("%s: %v", w.Body, err)
		}
		if offset == 4 {
			if len(page.Items) != 0 {
				t.Fatal("expected empty page")
			}
			continue
		}
		if len(page.Items) != 1 {
			t.Fatal(w.Body)
		}
		b := page.Items[0]
		if b.ID != "b" || b.ShowID != "s" || b.Size != 123 || b.Title != "Second" || !b.Protected || b.Version != 3 || b.References != 2 || b.Favorites != 1 || !b.Active || b.Status != "downloaded" {
			t.Fatalf("%+v", b)
		}
	}
}

func TestPodcastCleanupAfterLibraryRemoval(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if err := s.media.MkdirAll("podcasts", 0700); err != nil {
		t.Fatal(err)
	}
	const path = "podcasts/episode.mp3"
	if err := s.media.WriteFile(path, []byte("shared"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `
	 INSERT INTO users(id,username,password_hash,profile) VALUES('listener','listener','','user');
	 INSERT INTO podcast_shows(id,title,metadata) VALUES('s','Programme','{}');
	 INSERT INTO podcast_libraries(id,name) VALUES('second','Other');
	 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','s'),('second','s');
	 INSERT INTO podcast_library_members(library_id,user_id,displayed) VALUES('family','listener',true),('second','listener',false);
	 INSERT INTO podcast_episodes(id,show_id,relative_path,metadata,published_at) VALUES('ep','s','podcasts/episode.mp3','{}',now());
	 INSERT INTO podcast_saved_episodes VALUES('listener','ep');
	 INSERT INTO podcast_automatic_saves VALUES('listener','ep');
	 INSERT INTO podcast_favorites(user_id,episode_id) VALUES('listener','ep');
	 UPDATE podcast_resource_settings SET enabled=true,retention_days=1;
	 DELETE FROM podcast_libraries WHERE id='family'`); err != nil {
		t.Fatal(err)
	}
	for _, visible := range []bool{true, false} {
		if !visible {
			if _, err := s.db.Exec(ctx, `DELETE FROM podcast_libraries WHERE id='second'`); err != nil {
				t.Fatal(err)
			}
		}
		result, err := s.episodeCleanup(ctx, false, true, "")
		if err != nil || result.DeletedCount != 0 {
			t.Fatalf("premature cleanup: %+v %v", result, err)
		}
		var held bool
		if err := s.db.QueryRow(ctx, `SELECT zero_since IS NULL FROM podcast_resource_state WHERE episode_id='ep'`).Scan(&held); err != nil || held != visible {
			t.Fatalf("visible=%t, protected=%t: %v", visible, held, err)
		}
	}
	if _, err := s.db.Exec(ctx, `UPDATE podcast_resource_state SET zero_since=now()-interval '2 days'`); err != nil {
		t.Fatal(err)
	}
	if result, err := s.episodeCleanup(ctx, false, true, ""); err != nil || result.DeletedCount != 1 {
		t.Fatalf("expired resource retained: %+v %v", result, err)
	}
	if _, err := s.media.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("orphaned file left behind: %v", err)
	}
}

func TestPodcastDiscoverDeduplicatesFeedURLs(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "fixture-discover-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	s.dummyHash = hash
	s.podcastHTTP = &http.Client{Transport: contractTransport(func(r *http.Request) (*http.Response, error) {
		var body []byte
		switch {
		case r.URL.Host == "rss.marketingtools.apple.com":
			body = []byte(`{"feed":{"results":[{"id":"11111"},{"id":"22222"},{"id":"33333"}]}}`)
		case r.URL.Host == "itunes.apple.com":
			body = []byte(`{"results":[
				{"collectionId":11111,"collectionName":"Show Dup First","artistName":"Host A","feedUrl":"https://example.test/shared-feed.xml"},
				{"collectionId":22222,"collectionName":"Show Dup Second","artistName":"Host B","feedUrl":"https://example.test/shared-feed.xml"},
				{"collectionId":33333,"collectionName":"Show Unique","artistName":"Host C","feedUrl":"https://example.test/unique-feed.xml"}
			]}`)
		default:
			t.Errorf("unexpected discover host %s", r.URL.String())
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
	})}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	owner := newRSSFixtureClient(t, app.URL)
	owner.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	resp := owner.request("GET", "/podcasts/discover?limit=10", nil, 200)
	hits, _ := resp["results"].([]any)
	if len(hits) != 2 {
		t.Fatalf("expected 2 deduplicated discover results, got %d: %v", len(hits), resp["results"])
	}
	first := remoteObject(hits[0])
	second := remoteObject(hits[1])
	if first["itunes_id"] != "11111" || first["feed_url"] != "https://example.test/shared-feed.xml" {
		t.Fatalf("expected higher-ranked duplicate to win, got %v", first)
	}
	if second["itunes_id"] != "33333" || second["feed_url"] != "https://example.test/unique-feed.xml" {
		t.Fatalf("unexpected second discover hit: %v", second)
	}
}
