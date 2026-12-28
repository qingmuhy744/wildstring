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
	 INSERT INTO podcast_directory_members(library_id,user_id,role) VALUES('family','admin','manager') ON CONFLICT(library_id,user_id) DO UPDATE SET role='manager';
	 INSERT INTO podcast_publications(show_id,library_id,title) SELECT id,'family',title FROM podcast_shows;
	 INSERT INTO podcast_follows VALUES('admin','a'),('admin','b');
	 INSERT INTO podcast_catalog_access VALUES('admin','a'),('admin','b');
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
