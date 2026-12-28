package main

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestOnlineRecommendationSources(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "test-recommendation-settings"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('test','Library'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('admin','test','manager');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
 ('s','test','s',1,1,'s','s','{"title":"Seed","artists":["Source"],"status":"available"}'),
 ('m','test','m',1,1,'m','m','{"title":"Local","artists":["Neighbor"],"status":"available"}'),
 ('n','test','n',1,1,'n','n','{"title":"Other","artists":["Neighbor"],"external_ids":{"artists":["99999999-9999-9999-9999-999999999999"]},"status":"available"}');
 INSERT INTO user_track_state(user_id,track_id,loved) SELECT id,'s',true FROM users WHERE username='admin'`); err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	s.providerTransport = contractTransport(func(r *http.Request) (*http.Response, error) {
		calls.Add(1)
		code := 200
		var result string
		const seed = "11111111-1111-4111-8111-111111111111"
		if r.Header.Get("Cookie") != "" || r.Header.Get("Authorization") != "" || r.URL.Query().Has("api_key") {
			t.Error("private request fields")
		}
		switch r.URL.Host + r.URL.Path {
		case "rss.marketingtools.apple.com/api/v2/cn/music/most-played/100/songs.json":
			result = `{"feed":{"results":[{"id":"42","name":"原名","artistName":"艺人"},{"id":"73","name":"Outside","artistName":"New","url":"https://music.apple.com/cn/album/new/12?i=73&ref=drop"}]}}`
		case "rss.marketingtools.apple.com/api/v2/hk/music/most-played/100/songs.json":
			result = `{"feed":{"results":[{"id":"42","name":"Local","artistName":"Neighbor"},{"name":"Outside","artistName":"New"}]}}`
		case "rss.marketingtools.apple.com/api/v2/tw/music/most-played/100/songs.json":
			code = 503
		case "musicbrainz.org/ws/2/artist":
			if r.URL.Query().Get("query") != `artist:"Source"` {
				t.Errorf("unexpected seed %v", r.URL)
			}
			result = fmt.Sprintf(`{"artists":[{"id":%q,"name":"Primary","aliases":[{"name":"Source"}]}]}`, seed)
		case "labs.api.listenbrainz.org/similar-artists/json":
			q := r.URL.Query()
			if q.Get("artist_mbids") != seed || q.Get("algorithm") == "" || len(q) != 2 {
				t.Errorf("unexpected parameters %v", q)
			}
			result = fmt.Sprintf(`[{"reference_mbid":%q,"artist_mbid":"22222222-2222-4222-8222-222222222222","name":"Neighbor"}]`, seed)
		default:
			t.Errorf("unexpected upstream %v", r.URL)
			code = 500
		}
		return &http.Response{StatusCode: code, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(result))}, nil
	})
	srv := httptest.NewServer(s.handler(t.TempDir()))
	defer srv.Close()
	client := newRSSFixtureClient(t, srv.URL)
	client.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	const prefs = "/recommendations/preferences"
	const config = "/manage/providers"
	const refresh = "/recommendations/daily/refresh"
	const external = "/recommendations/external"
	const apple = "apple_music_charts"
	const similar = "listenbrainz_artists"
	cfg := client.request("GET", config, nil, 200)
	cfg = client.request("PUT", config, object{"version": cfg["version"], "enabled": true, "apple_music": true, "listenbrainz": true}, 200)
	client.request("PUT", prefs, object{"version": 1, "external_sources": []string{similar}}, 422)
	saved := client.request("PUT", prefs, object{"version": 1, "sources": []string{apple, similar}, "external_enabled": true, "external_sources": []string{apple}}, 200)
	read := client.request("GET", prefs, nil, 200)
	for _, p := range []map[string]any{saved, read} {
		caps := recMap(p["source_capabilities"])
		if fmt.Sprint(p["sources"]) != "[apple_music_charts listenbrainz_artists]" || !strings.Contains(fmt.Sprint(caps["sources"]), similar) || fmt.Sprint(caps["external_sources"]) != "[apple_music_charts]" {
			t.Fatal(p)
		}
	}
	if calls.Load() != 0 {
		t.Fatal("saving preferences contacted an upstream")
	}
	batch := client.request("POST", refresh, object{}, 200)
	items := recList(batch["items"])
	if len(items) != 1 || recMap(recMap(items[0])["track"])["id"] != "m" || batch["engine"] != "local+apple_music+listenbrainz" || batch["degraded"] != true || len(recList(batch["warnings"])) != 1 || len(recList(recMap(items[0])["signals"])) != 2 || calls.Load() != 5 {
		t.Fatalf("batch (%d requests): %v", calls.Load(), batch)
	}
	excluded := client.request("POST", "/ai/discover", object{"prompt": "排除Neighbor"}, 200)
	if len(recList(excluded["items"])) != 0 || calls.Load() != 5 {
		t.Fatal("excluded artist returned by online sources", excluded)
	}
	for _, status := range recList(excluded["source_status"]) {
		if recMap(status)["matched"] != float64(0) {
			t.Fatal("excluded match counted", status)
		}
	}
	outside := client.request("POST", external+"/refresh", object{}, 200)
	rows := recList(outside["items"])
	if len(rows) != 1 || calls.Load() != 5 {
		t.Fatalf("cache or alias matching: %v (%d requests)", outside, calls.Load())
	}
	row := recMap(rows[0])
	id := row["external_id"].(string)
	if !strings.HasPrefix(id, "apple_music:") || row["source_url"] != "https://music.apple.com/cn/album/new/12?i=73" || len(recList(row["evidence"])) != 2 {
		t.Fatal(row)
	}
	client.request("POST", external+"/feedback", object{"external_id": id, "action": "want"}, 200)
	if wanted := client.request("GET", external, nil, 200); len(recList(wanted["wanted_items"])) != 1 {
		t.Fatal(wanted)
	}
	cfg = client.request("PUT", config, object{"version": cfg["version"], "enabled": true, "apple_music": false, "listenbrainz": false}, 200)
	read = client.request("PUT", prefs, object{"version": saved["version"], "count": 15}, 200)
	if fmt.Sprint(recMap(read["source_capabilities"])["external_sources"]) != "[]" || len(recList(read["sources"])) != 2 {
		t.Fatal(read)
	}
	batch = client.request("POST", refresh, object{"sources": []string{"personal", apple, similar}}, 200)
	if calls.Load() != 5 || len(recList(batch["items"])) != 1 || len(recList(batch["warnings"])) != 2 {
		t.Fatal(batch)
	}
	batch = client.request("POST", refresh, object{}, 200)
	if calls.Load() != 5 || len(recList(batch["items"])) != 3 || batch["engine"] != "local" || batch["degraded"] != true {
		t.Fatal("unavailable providers did not fall back to local tracks", batch)
	}
	stale := client.request("POST", external+"/refresh", object{}, 200)
	if stale["stale"] != true || stale["id"] != outside["id"] || len(recList(stale["wanted_items"])) != 1 || recMap(recList(stale["source_status"])[0])["status"] != "unavailable" {
		t.Fatal(stale)
	}
	client.request("POST", external+"/feedback", object{"external_id": id, "action": "dismiss"}, 200)
	if got := client.request("GET", external, nil, 200); len(recList(got["items"])) != 0 || got["stale"] != true {
		t.Fatal(got)
	}
	client.request("PUT", config, object{"version": cfg["version"], "enabled": true, "musicbrainz": false, "apple_music": true, "listenbrainz": true}, 200)
	batch = client.request("POST", refresh, object{"sources": []string{similar}}, 200)
	if calls.Load() != 5 || recMap(recList(batch["warnings"])[0])["code"] != "musicbrainz_disabled" {
		t.Fatal("missing artist ID must not bypass MusicBrainz policy", batch)
	}
	if _, err := s.db.Exec(ctx, `UPDATE tracks SET metadata=metadata||'{"external_ids":{"artists":["11111111-1111-4111-8111-111111111111"]}}'::jsonb WHERE id='s'`); err != nil {
		t.Fatal(err)
	}
	batch = client.request("POST", refresh, object{"sources": []string{similar}}, 200)
	if calls.Load() != 6 || batch["engine"] != "local+listenbrainz" || len(recList(batch["items"])) != 1 {
		t.Fatal("tagged artist ID should bypass lookup", batch)
	}
	client.request("PUT", prefs, object{"version": read["version"], "external_call_limit": 1}, 200)
	limited := client.request("POST", external+"/refresh", object{}, 200)
	if calls.Load() != 7 || len(recList(limited["warnings"])) != 2 || len(recList(limited["items"])) != 1 || recMap(recList(limited["items"])[0])["name"] != "原名" {
		t.Fatal("budget or dismissal not respected", limited)
	}
}
