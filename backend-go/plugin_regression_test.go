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
	"slices"
	"testing"
)

func TestPluginConfirmedVersionReset(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerPlugins(mux)
	importVersion := func(version, query string, want int) {
		t.Helper()
		pkg := makeZipArchive(t, map[string][]byte{
			"manifest.json": []byte(fmt.Sprintf(`{"id":"synthetic","name":"Synthetic","api_version":3,"version":%q,"runtime":"wasm","entrypoint":"plugin.wasm"}`, version)),
			"plugin.wasm":   {0, 97, 115, 109, 1, 0, 0, 0},
		})
		r := httptest.NewRequest("POST", "/api/v1/manage/source-plugins/import"+query, bytes.NewReader(pkg))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s %s: %d %s", version, query, w.Code, w.Body)
		}
	}
	importVersion("3.0.0", "", 200)
	importVersion("0.1.0", "", 409)
	const confirm = "?expected_id=synthetic&expected_version="
	importVersion("0.1.0", confirm+"2", 409)
	importVersion("0.1.0", confirm+"1", 200)
	importVersion("0.1.0", confirm+"2", 409)
	importVersion("0.0.9", confirm+"2", 409)
	importVersion("0.2.0", confirm+"2", 200)
}

func TestPluginRateLimitAndRelease(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerProviders(mux)
	ctx := t.Context()
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO libraries(id,name) VALUES('lib','Music');
 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 VALUES('song','lib','song.mp3',1,1,'song','song','{"title":"Song","artists":["Tester"],"album_id":"album","duration_ms":60000,"status":"available","format":"mp3"}');
 INSERT INTO source_plugins(id,manifest,package,enabled) VALUES('fixture','{"id":"fixture","api_version":3,"runtime":"builtin","capabilities":["metadata","lyrics"]}','','t');
 INSERT INTO go_lyric_batches(id,library_id,user_id,options,status,total) VALUES('batch','lib','owner','{}','running',1);
 INSERT INTO go_lyric_items(id,batch_id,track_id,title,position) VALUES('item','batch','song','Song',1)`)
	const rate = "source_plugin_rate_limited"
	failAt, problem, calls := "search", rate, 0
	var fetched []string
	var liveSearch json.RawMessage
	registerNativePlugin("fixture", func(_ context.Context, method string, value any, _, _ map[string]string) (json.RawMessage, error) {
		calls++
		if method == failAt {
			return nil, failure(502, problem)
		}
		switch method {
		case "search":
			if liveSearch != nil {
				return liveSearch, nil
			}
			return json.RawMessage(`[
				{"id":"studio","title":"Song","artists":["Tester"],"duration_ms":66001},
				{"id":"other","title":"Other","artists":["Tester"]},
				{"id":"cover","title":"Song","artists":["Other"]},
				{"id":"live","title":"Song","artists":["Tester"],"duration_ms":60000},
				{"id":"long","title":"Song","artists":["Tester"],"duration_ms":66000},
				{"id":"short","title":"Song","artists":["Tester"],"duration_ms":53999},
				{"id":"mix","title":"Song","artists":["Tester"]},
				{"id":"remaster","title":"Song","artists":["Tester"]},
				{"id":"outside","title":"Song","artists":["Tester"]}]`), nil
		case "lyrics":
			var song struct{ ID string }
			if err := json.Unmarshal(value.(json.RawMessage), &song); err != nil {
				return nil, err
			}
			fetched = append(fetched, song.ID)
			return json.RawMessage(`{"format":"lrc","original":"[00:01.00]Line"}`), nil
		case "metadata":
			batch := value.(object)["candidates"].([]json.RawMessage)
			if len(batch) != 8 {
				t.Errorf("metadata received %d search candidates, want 8", len(batch))
			}
			// A shared cover must be attributed to the best match, even when it is last.
			var matches []object
			for i := range 8 {
				matches = append(matches, object{"id": fmt.Sprint(i), "source_url": "https://catalog.example/album", "cover_url": "https://catalog.example/cover", "release_id": "other", "duration_ms": 72000, "fields": object{"title": "Song", "artists": []string{"Tester"}, "album": "Album"}})
			}
			matches[7]["release_id"], matches[7]["duration_ms"] = "edition", 60000
			return json.Marshal(matches)
		}
		return nil, fmt.Errorf("unexpected method %q", method)
	})
	t.Cleanup(func() {
		nativePluginRegistryMu.Lock()
		defer nativePluginRegistryMu.Unlock()
		delete(nativePluginRegistry, "fixture")
	})
	scan := func(want string, seen bool) {
		t.Helper()
		exec("UPDATE go_lyric_items SET status='running'")
		_, err := s.lookupLyricScanItem(ctx, lyricScanWork{ID: "item", Batch: "batch", Track: "song", Actor: "owner", Options: lyricScanOptions{Goal: 2, Mode: "missing", Providers: []lyricScanPlugin{{ID: "fixture", Version: 1}}}})
		if err != nil {
			t.Fatal(err)
		}
		var status, reason, job string
		var marked, cooling bool
		err = s.db.QueryRow(ctx, `SELECT i.status,coalesce(i.error,''),j.status,EXISTS(SELECT FROM go_lyric_scan_seen),
 EXISTS(SELECT FROM go_plugin_pacing WHERE cooldown_until>now()) FROM go_lyric_items i JOIN plugin_lyric_jobs j ON j.id=i.job_id`).Scan(&status, &reason, &job, &marked, &cooling)
		if err != nil || status != want || marked != seen || (want == "failed" && (reason != problem || job != "failed" || cooling != (problem == rate))) {
			t.Fatalf("scan %v: %s %s job %s marked=%v cooling=%v", err, status, reason, job, marked, cooling)
		}
	}
	scan("failed", false)
	_, err := s.pluginMetadataCandidates(ctx, "fixture", "Song", "Tester", 60000, false)
	if remote := providerRequestError(err); remote.Code != rate || remote.Status != 429 || calls != 1 {
		t.Fatalf("cooldown %v calls=%d", remote, calls)
	}
	exec("UPDATE go_plugin_pacing SET cooldown_until='epoch'")
	failAt = "lyrics"
	scan("failed", false)
	exec("UPDATE go_plugin_pacing SET cooldown_until='epoch'")
	problem = pluginAuthFailed
	scan("failed", false)
	failAt = ""
	scan("ready", true)
	if calls != 9 || !slices.Equal(fetched, []string{"live", "long", "mix"}) {
		t.Fatalf("expected three filtered lookups after cooldown, calls=%d ids=%v", calls, fetched)
	}
	// An edited recording stays available for manual alignment without ever
	// becoming an actionable batch item. A later safe Live match can win.
	exec(`UPDATE tracks SET metadata=metadata||'{"title":"Song (Live 纯享版)"}';
 DELETE FROM go_lyric_scan_seen`)
	liveSearch = json.RawMessage(`[{"id":"cut","title":"Song【2012 Live】","artists":["Tester"],"duration_ms":145000}]`)
	scan("review", true)
	var safe bool
	if err = s.db.QueryRow(ctx, `SELECT i.candidate_id IS NULL AND i.results#>>'{fixture,status}'='review'
 AND c.data#>>'{match,version_mismatch}'='true' AND c.data#>>'{match,score}'='0.6'
 AND c.data#>>'{match,duration_difference_ms}'='85000'
 FROM go_lyric_items i JOIN plugin_lyric_candidates c ON c.job_id=i.job_id`).Scan(&safe); err != nil || !safe {
		t.Fatal("missing manual alignment candidate", err)
	}
	r := httptest.NewRequest("POST", "/?library_id=lib", nil)
	owner, err := s.agentRunActor(ctx, "owner")
	if err != nil {
		t.Fatal(err)
	}
	if err = s.applyLyricScanItem(ctx, r, owner, "item", false); err == nil || err.Error() != "lyric_scan_item_not_ready" {
		t.Fatal("unsafe batch application", err)
	}
	exec("DELETE FROM go_lyric_scan_seen")
	liveSearch = json.RawMessage(`[{"id":"cut","title":"Song【2012 Live】","artists":["Tester"],"duration_ms":145000},
 {"id":"same","title":"Song（现场版）","artists":["Tester"],"duration_ms":62500}]`)
	scan("ready", true)
	if err = s.db.QueryRow(ctx, `SELECT c.data->>'source_id'='same' AND c.data#>>'{match,version_mismatch}'='false'
 AND c.data#>>'{match,score}'='1' AND i.results#>>'{fixture,status}'='ready'
 FROM go_lyric_items i JOIN plugin_lyric_candidates c ON c.id=i.candidate_id`).Scan(&safe); err != nil || !safe {
		t.Fatal("suitable live variant missing", err)
	}
	if err = s.applyLyricScanItem(ctx, r, owner, "item", false); err != nil {
		t.Fatal(err)
	}
	liveSearch = nil
	exec(`UPDATE tracks SET metadata=metadata||'{"title":"Song"}'`)
	before := calls
	exec(`INSERT INTO music_provider_jobs(id,track_id,metadata_version,options) VALUES('job','song',1,'{"mode":"all"}');
 INSERT INTO music_album_release_locks(library_id,album_id,provider,release_id,source_url) VALUES('lib','album','fixture','other','')`)
	if err = s.processProviderJob(ctx, providerSettings{}, providerCredentials{}); err != nil {
		t.Fatal(err)
	}
	if calls-before != 2 {
		t.Fatalf("metadata should add one search and one details call, got %d", calls-before)
	}
	var id, release string
	var score float64
	if err = s.db.QueryRow(ctx, "SELECT id,match->>'release_id',(match->>'score')::float8 FROM music_provider_suggestions WHERE cover_url IS NOT NULL").Scan(&id, &release, &score); err != nil || release != "edition" || score != 1 {
		t.Fatalf("match %q score %v: %v", release, score, err)
	}
	var img bytes.Buffer
	if err = jpeg.Encode(&img, image.NewRGBA(image.Rect(0, 0, 4, 4)), nil); err != nil {
		t.Fatal(err)
	}
	s.providerTransport = contractTransport(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(img.Bytes()))}, nil
	})
	for _, want := range []int{409, 200} {
		for _, action := range []string{"cover", "apply"} {
			body := object{"version": 1}
			if action == "apply" {
				body["fields"] = []string{"album"}
			}
			data, _ := json.Marshal(body)
			r := httptest.NewRequest("POST", "/api/v1/manage/providers/suggestions/"+id+"/"+action, bytes.NewReader(data))
			r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
			r.Header.Set("X-Wildstring-Client", "web")
			w := httptest.NewRecorder()
			mux.ServeHTTP(w, r)
			if w.Code != want {
				t.Fatalf("%s got %d want %d %s", action, w.Code, want, w.Body)
			}
		}
		exec("UPDATE music_album_release_locks SET release_id='edition'")
	}
}

func TestPluginLyricVersions(t *testing.T) {
	const local = "海【Live 纯享版】"
	for _, tc := range []struct {
		title    string
		duration int
		score    float64
	}{
		{local, 62500, 1}, {local, 66000, 0.85}, {local, 66001, 0.6},
		{"海（2012 LIVE）", 57500, 1}, {"海 [现场版]", 57499, 0.6},
		{"海（演唱会）", 60000, 1}, {"海 [音乐节] (纯享版)", 60000, 1},
		{"海 (Live)", 0, 0}, {"海", 60000, 0}, {"海（纯享版）", 145000, 0.6},
		{"海（伴奏 Live）", 60000, 0}, {"海 [Karaoke] [Live]", 145000, 0},
		{"海 (Live Instrumental)", 60000, 0}, {"海 (Alive)", 60000, 0}, {"河 (Live)", 60000, 0},
	} {
		raw, _ := json.Marshal(object{"id": "a", "title": tc.title, "artists": []string{"歌手"}, "duration_ms": tc.duration})
		songs := matchPluginLyrics(local, []string{"歌手"}, 60000, []json.RawMessage{raw})
		if tc.score == 0 {
			if len(songs) > 0 {
				t.Errorf("unexpected match %q %d", tc.title, tc.duration)
			}
		} else if len(songs) != 1 || songs[0].score != tc.score || songs[0].mismatch != (tc.score == 0.6) {
			t.Errorf("wrong version classification %q %d: %+v", tc.title, tc.duration, songs)
		}
	}
	var raw []json.RawMessage
	for i, ms := range []int{140000, 130000, 120000, 110000, 100000, 90000, 80000, 70000, 60000} {
		b, _ := json.Marshal(object{"id": fmt.Sprint(i), "title": "海 (Live)", "artists": []string{"歌手"}, "duration_ms": ms})
		raw = append(raw, b)
	}
	if picks := matchPluginLyrics(local, []string{"歌手"}, 60000, raw); len(picks) != 2 || picks[0].ID != "7" || picks[1].ID != "6" {
		t.Fatal("wrong manual shortlist", picks)
	}
}
