package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

type contractTransport func(*http.Request) (*http.Response, error)

func (f contractTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func isolatedContractServer(t *testing.T) (context.Context, *server) {
	t.Helper()
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("requires an isolated PostgreSQL database")
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	admin, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(admin.Close)
	namespace := fmt.Sprintf("full_contract_%d", time.Now().UnixNano())
	if _, err = admin.Exec(ctx, "CREATE SCHEMA "+namespace); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _, _ = admin.Exec(context.Background(), "DROP SCHEMA "+namespace+" CASCADE") })
	config, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	config.ConnConfig.RuntimeParams["search_path"] = namespace
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(db.Close)
	if _, err = db.Exec(ctx, applicationSchema+`INSERT INTO podcast_libraries(id,name) VALUES('family','Family') ON CONFLICT DO NOTHING;`); err != nil {
		t.Fatal(err)
	}
	media, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = media.Close() })
	s := &server{db: db, media: media, podcastHTTP: podcastHTTP()}
	t.Cleanup(s.startBackground())
	return ctx, s
}

func TestProviderAutoScanBackoff(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('lib','Music');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 SELECT n::text,'lib',n||'.mp3',1,1,'song','song','{"title":"Song","status":"available"}'
	 FROM generate_series(1,10000) n;
	 INSERT INTO music_provider_seen SELECT id FROM tracks`); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	var scan providerAutoScan
	for _, delay := range []time.Duration{5 * time.Second, 15 * time.Second, time.Minute, time.Minute} {
		if err := s.enqueueNewProviderTracks(ctx, now, &scan); err != nil {
			t.Fatal(err)
		}
		if got := scan.next.Sub(now); got != delay {
			t.Fatalf("idle scan delay %v, want %v", got, delay)
		}
		before := s.db.Stat().AcquireCount()
		for d := time.Second; d < delay; d += time.Second {
			if err := s.enqueueNewProviderTracks(ctx, now.Add(d), &scan); err != nil {
				t.Fatal(err)
			}
		}
		if reads := s.db.Stat().AcquireCount() - before; reads != 0 {
			t.Fatalf("idle interval %v borrowed %d connections", delay, reads)
		}
		now = scan.next
	}
	if _, err := s.db.Exec(ctx, "DELETE FROM music_provider_seen WHERE track_id::int<=21"); err != nil {
		t.Fatal(err)
	}
	for _, step := range []struct {
		offset time.Duration
		queued int
	}{{-time.Second, 0}, {0, 20}, {time.Second, 21}, {2 * time.Second, 21}} {
		if err := s.enqueueNewProviderTracks(ctx, now.Add(step.offset), &scan); err != nil {
			t.Fatal(err)
		}
		var queued int
		if err := s.db.QueryRow(ctx, "SELECT count(*) FROM music_provider_jobs").Scan(&queued); err != nil || queued != step.queued {
			t.Fatalf("offset %v: queued %d, want %d: %v", step.offset, queued, step.queued, err)
		}
	}
	if got := scan.next.Sub(now); got != 7*time.Second {
		t.Fatalf("first empty scan after work should wait 5s, next scan at +%v", got)
	}
}

func TestProvidersAndLastfmPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	defer func() {
		if t.Failed() {
			t.Log("provider test used only synthetic metadata")
		}
	}()
	const password = "fixture-provider-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	s.dummyHash = hash
	if _, err = s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('demo','test'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('admin','demo','manager');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 VALUES('song','demo','song.mp3',1,1,'song','song','{"title":"Song","artists":["Tester"],"album_id":"album","duration_ms":60000,"status":"available","format":"mp3"}')`); err != nil {
		t.Fatal(err)
	}
	if err = s.startDiagnostics(ctx); err != nil {
		t.Fatal(err)
	}
	var delivery atomic.Int64
	var cover bytes.Buffer
	if err = jpeg.Encode(&cover, image.NewRGBA(image.Rect(0, 0, 4, 4)), nil); err != nil {
		t.Fatal(err)
	}
	const mbID = "12aa6789-abcd-abcd-abcd-ddddfeed0000"
	const releaseID = "34aa6789-abcd-abcd-abcd-ddddfeed0000"
	s.providerTransport = contractTransport(func(r *http.Request) (*http.Response, error) {
		reply := "{}"
		status := 200
		switch r.URL.Host {
		case "musicbrainz.org":
			if strings.Contains(r.URL.Path, "/artist/") {
				reply = `{"id":"bfcc6d75-a6a5-4bc6-8282-47aec8531818"}`
			} else {
				reply = fmt.Sprintf(`{"recordings":[{"id":%q,"title":"Song","artist-credit":[{"name":"Tester"}],"first-release-date":"2005","releases":[{"id":%q,"title":"Fixture album","date":"2005-03-04"}]}]}`, mbID, releaseID)
			}
		case "coverartarchive.org":
			reply = `{"images":[{"front":true,"image":"https://archive.org/fixture.jpg"}]}`
		case "archive.org":
			return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(cover.Bytes()))}, nil
		case "api.acoustid.org":
			reply = `{"status":"ok","results":[]}`
		case "ws.audioscrobbler.com":
			_ = r.ParseForm()
			switch r.Form.Get("method") {
			case "auth.getSession":
				if r.Form.Get("api_sig") == "" || r.Form.Get("token") != "fixture-token" {
					t.Error("invalid OAuth exchange")
				}
				reply = `{"session":{"key":"synthetic-key","name":"fixture-user"}}`
			case "track.getInfo":
				reply = `{"track":{"name":"Song","artist":{"name":"Tester"}}}`
			case "track.scrobble":
				if r.Form.Get("sk") != "synthetic-key" || r.Form.Get("timestamp") == "" || r.Form.Get("track") != "Song" {
					t.Error("incorrect outgoing scrobble")
				}
				delivery.Add(1)
				reply = `{"scrobbles":{"scrobble":{"ignoredMessage":{"code":"0"}}}}`
			case "artist.getInfo":
				reply = `{"artist":{"name":"Cher"}}`
			}
		default:
			t.Errorf("unexpected endpoint %s", r.URL.Host)
			status = 404
		}
		return &http.Response{StatusCode: status, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(reply))}, nil
	})
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	actor := newRSSFixtureClient(t, app.URL)
	actor.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	status := remoteObject(actor.request("POST", "/agent/tools/get_system_status", object{}, 200)["result"])
	if status["logging"] == nil || status["schema_version"] == nil {
		t.Fatalf("diagnostic status unavailable: %v", status)
	}
	config := actor.request("GET", "/manage/providers", nil, 200)
	config = actor.request("PUT", "/manage/providers", object{"version": config["version"], "enabled": true, "public_url": "https://wildstring.example.org",
		"api_key": strings.Repeat("a", 32), "api_secret": strings.Repeat("b", 32), "acoustid_api_key": "sample_acoustid", "proxy_mode": "direct"}, 200)
	if config["lastfm_configured"] != true || config["api_secret"] != nil || config["api_key"] != nil {
		t.Fatalf("invalid public config %v", config)
	}
	network := actor.request("POST", "/manage/providers/network-test", object{"proxy_mode": "direct"}, 200)
	for _, value := range network["items"].([]any) {
		item := remoteObject(value)
		if item["status"] != "ok" {
			t.Fatalf("probe: %v", item)
		}
	}
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		t.Fatal(err)
	}
	// A successful lookup with identical scalar and artist array values leaves
	// no pending work. Simulate a pre-upgrade suggestion with the same values.
	actor.request("POST", "/manage/providers/refresh?library_id=demo", object{"scope": "track", "id": "song", "mode": "all", "sources": []string{"lastfm"}}, 200)
	if err = s.processProviderJob(ctx, cfg, creds); err != nil {
		t.Fatal(err)
	}
	if n := remoteItems(actor.request("GET", "/manage/providers/tracks/song", nil, 200)["suggestions"]); len(n) != 0 {
		t.Fatalf("unchanged result stored: %v", n)
	}
	var original object
	if err = s.db.QueryRow(ctx, "SELECT metadata FROM tracks WHERE id='song'").Scan(&original); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match)
	 SELECT 'unchanged',id,track_id,1,'lastfm','','{"title":"Song","artists":["Tester"]}',$1 FROM music_provider_jobs WHERE track_id='song'`, object{"input_fingerprint": agentLookupFingerprint(original)}); err != nil {
		t.Fatal(err)
	}
	if tasks := actor.request("GET", "/manage/providers/tasks?library_id=demo", nil, 200); tasks["total"] != float64(0) {
		t.Fatal(tasks)
	}
	if albums := actor.request("GET", "/agent/metadata-review/albums", nil, 200); albums["total"] != float64(0) {
		t.Fatal(albums)
	}
	if purged := actor.request("POST", "/agent/metadata-review/stale/purge", nil, 200); purged["purged_count"] != float64(1) {
		t.Fatal(purged)
	}
	queued := actor.request("POST", "/manage/providers/refresh?library_id=demo", object{"scope": "track", "id": "song", "sources": []string{"musicbrainz"}, "mode": "all"}, 200)
	batch := queued["batch_id"].(string)
	if err = s.processProviderJob(ctx, cfg, creds); err != nil {
		t.Fatal(err)
	}
	progress := actor.request("GET", "/manage/providers/refresh/"+batch+"?library_id=demo", nil, 200)
	if progress["completed"] != float64(1) {
		t.Fatalf("refresh status %v", progress)
	}
	tasks := actor.request("GET", "/manage/providers/tasks?library_id=demo&batch_id="+batch, nil, 200)
	items := remoteItems(tasks["items"])
	if tasks["total"] != float64(1) || len(items) != 1 || remoteObject(items[0])["job_count"] != float64(2) || remoteObject(items[0])["suggestion_count"] != float64(1) {
		t.Fatalf("tasks %v", tasks)
	}
	results := actor.request("GET", "/manage/providers/tracks/song", nil, 200)
	suggestion := remoteObject(results["suggestions"].([]any)[0])["id"].(string)
	diagnostic := remoteObject(actor.request("POST", "/agent/tools/get_task_diagnostics", object{"task_id": remoteObject(tasks["items"].([]any)[0])["id"]}, 200)["result"])
	if remoteObject(diagnostic["task"])["kind"] != "metadata_source_query" {
		t.Fatalf("provider diagnostics lost its task: %v", diagnostic)
	}
	coverItems := remoteObject(actor.request("POST", "/agent/tools/get_cover_candidates", object{"track_id": "song"}, 200)["result"])
	if len(remoteItems(coverItems["items"])) != 1 {
		t.Fatalf("cover candidates not exposed: %v", coverItems)
	}
	thumbnail := remoteObject(actor.request("POST", "/agent/tools/get_cover_preview", object{"suggestion_id": suggestion}, 200)["result"])
	if picture := remoteObject(thumbnail["image"]); picture["mime_type"] != "image/jpeg" || picture["data"] == "" {
		t.Fatalf("invalid cover thumbnail: %v", thumbnail)
	}
	actor.request("PUT", "/manage/albums/album/release-lock", object{"provider": "musicbrainz", "release_id": "different"}, 200)
	actor.request("POST", "/manage/providers/suggestions/"+suggestion+"/apply", object{"version": 1, "fields": []string{"album"}}, 409)
	actor.request("DELETE", "/manage/albums/album/release-lock?version=1", nil, 200)
	actor.request("POST", "/manage/providers/suggestions/"+suggestion+"/cover", object{"version": 1}, 200)
	record := actor.request("POST", "/manage/providers/suggestions/"+suggestion+"/apply", object{"version": 1, "fields": []string{"album", "release_date"}}, 200)
	if remoteObject(record["effective"])["album"] != "Fixture album" {
		t.Fatalf("effective metadata %v", record)
	}
	again := actor.request("GET", "/manage/tracks/song/metadata", nil, 200)
	if !strings.HasPrefix(remoteText(remoteObject(again["origins"])["album"]), "musicbrainz:") {
		t.Fatal("album source was not retained", again["origins"])
	}
	mdHistory := actor.request("GET", "/manage/tracks/song/history?kind=track_metadata", nil, 200)
	entries := remoteItems(mdHistory["items"])
	if len(entries) != 1 || remoteObject(entries[0])["source_ref"] != suggestion {
		t.Fatal("missing online metadata history", mdHistory)
	}
	binding := actor.request("POST", "/lastfm/authorize", nil, 200)
	consent, err := url.Parse(binding["url"].(string))
	if err != nil {
		t.Fatal(err)
	}
	callback, err := url.Parse(consent.Query().Get("cb"))
	if err != nil {
		t.Fatal(err)
	}
	path := app.URL + callback.Path + "?" + callback.RawQuery + "&token=fixture-token"
	for _, status := range []int{200, 400} {
		resp, err := http.Get(path)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != status {
			t.Fatalf("callback = %d, want %d", resp.StatusCode, status)
		}
	}
	actor.request("PUT", "/lastfm", object{"version": 1, "scrobble": true, "now_playing": false}, 200)
	id := "11000000-0000-0000-0000-000000000111"
	if _, err = s.db.Exec(ctx, `INSERT INTO listening_sessions(id,user_id,track_id,started_at)
	 SELECT $1,id,'song',now()-interval '32 seconds' FROM users WHERE username='admin'`, id); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `UPDATE go_lastfm_accounts SET enabled_since=now()-interval '1 minute'`); err != nil {
		t.Fatal(err)
	}
	now := float64(time.Now().Add(-32 * time.Second).Unix())
	actor.request("POST", "/listening", object{"track_id": "song", "session_id": id, "state": "ended", "listened_ms": 31000, "started_at": now}, 200)
	if worked, err := s.deliverLastfm(ctx, cfg, creds); err != nil || !worked {
		t.Fatalf("deliver = %v %v", worked, err)
	}
	if delivery.Load() != 1 {
		t.Fatal("scrobble was not delivered once")
	}
	actor.request("DELETE", "/lastfm", nil, 200)
	logs := actor.request("GET", "/manage/diagnostics/events?event=provider.task.finished", nil, 200)
	if len(logs["items"].([]any)) != 2 {
		data, _ := json.Marshal(logs)
		t.Fatalf("provider trace missing: %s", data)
	}
}

func TestLastfmMethodSignature(t *testing.T) {
	values := url.Values{"token": {"fixture"}, "format": {"json"}, "callback": {"ignored"}, "method": {"auth.getSession"}}
	creds := providerCredentials{APIKey: "example", APISecret: "test-secret"}
	lastfmSign(values, creds)
	if values.Get("api_sig") != "42ff2c7722f0397e1475a5fc7a881480" {
		t.Fatal("Last.fm signature must match the documented sorted parameter encoding")
	}
}

func TestLastFMKeyRestriction(t *testing.T) {
	for _, tc := range []struct {
		endpoint        string
		status          int
		body, want, rec string
	}{
		{lastfmAPI, 403, `{"error":33}`, "lastfm_error_33", "lastfm_error_33"},
		{lastfmAPI, 200, `{"error":33}`, "lastfm_error_33", "lastfm_error_33"},
		{lastfmAPI, 403, "Forbidden", "provider_http_error", "source_unavailable"},
		{musicBrainzAPI, 403, `{"error":33}`, "provider_http_error", "source_unavailable"},
	} {
		s := &server{providerTransport: contractTransport(func(*http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: tc.status, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})}
		_, err := s.requestProvider(t.Context(), providerSettings{}, providerCredentials{}, tc.endpoint, url.Values{}, false)
		if remote := providerRequestError(err); remote.Code != tc.want || remote.Status != tc.status || remote.Retry || recError(err) != tc.rec {
			t.Errorf("%s %d %q: got %#v, recommendation %s", tc.endpoint, tc.status, tc.body, remote, recError(err))
		}
	}
}
