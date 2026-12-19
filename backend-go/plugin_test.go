package main

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func pluginFixture(t *testing.T, version, extra string) []byte {
	t.Helper()
	var buf bytes.Buffer
	writer := zip.NewWriter(&buf)
	files := map[string]string{"manifest.json": fmt.Sprintf(`{
		"id":"mock-source","name":"Synthetic Source","version":%q,"api_version":2,"entrypoint":"adapter:Plugin",
		"license":"MIT","capabilities":["lyrics"],"request_pacing":true,"settings":[{"key":"cookie","label":"Cookie","type":"secret","required":true}]}`, version),
		"adapter.py": `from wildstring.plugin_api import PluginError
class Plugin:
    def search(self, context, value):
        context.throttle()
        if context.data["secrets"].get("cookie") != "synthetic-session":
            raise PluginError("source_plugin_auth_or_rejected")
        if value == "Scan fixture Test Artist":
            return [{"id": "scan-track", "title": "Scan fixture", "artists": ["Test Artist"], "duration_ms": 60000}]
        return [{"id": "synthetic-track", "title": value, "artists": []}]

    def lyrics(self, context, value):
        context.throttle()
        return {"normalized": {"kind": "synced", "format": "lrc",
                "lines": [{"text": "可核对的合成歌词", "time_ms": 1000}]}}
`}
	if extra != "" {
		files[extra] = "synthetic"
	}
	for name, content := range files {
		input, err := writer.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := input.Write([]byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestPluginArchiveValidation(t *testing.T) {
	if _, _, err := readPluginArchive(pluginFixture(t, "1.0.0", "")); err == nil || err.Error() != "python_plugin_runtime_removed" {
		t.Fatalf("expected python_plugin_runtime_removed for legacy v2 plugin, got %v", err)
	}
	if _, _, err := readPluginArchive(pluginFixture(t, "1.0.0", "../elsewhere")); err == nil {
		t.Fatal("unsafe archive was accepted")
	}
	wasmZip := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"mock-wasm","name":"Mock WASM","version":"1.0.0","api_version":3,"runtime":"wasm","entrypoint":"adapter.wasm"}`),
		"adapter.wasm":  []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00},
	})
	if manifest, _, err := readPluginArchive(wasmZip); err != nil || manifest.APIVersion != 3 || manifest.Runtime != "wasm" {
		t.Fatalf("unexpected v3 wasm manifest: %+v, %v", manifest, err)
	}
	nativeZip := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"mock-native","name":"Mock Native","version":"1.0.0","api_version":3,"runtime":"native","entrypoint":"bin/adapter"}`),
		"bin/adapter":   []byte("#!/bin/sh\necho '{}'\n"),
	})
	if manifest, _, err := readPluginArchive(nativeZip); err != nil || manifest.APIVersion != 3 || manifest.Runtime != "native" {
		t.Fatalf("unexpected v3 native manifest: %+v, %v", manifest, err)
	}
}

func TestPluginLifecyclePostgres(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	python := os.Getenv("WILDSTRING_TEST_PLUGIN_PYTHON")
	if dsn == "" || python == "" {
		t.Skip("requires isolated PostgreSQL and Python plugin environment")
	}
	src, err := filepath.Abs("../backend/src")
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_GO_PLUGIN_PYTHON", python)
	t.Setenv("WILDSTRING_GO_PLUGIN_PYTHONPATH", src)
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	namespace := fmt.Sprintf("plugin_integration_%d", time.Now().UnixNano())
	if _, err := base.Exec(ctx, "CREATE SCHEMA "+namespace); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+namespace+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = namespace
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES
		('owner','owner','x','owner'),('listener','listener','x','listener');
		INSERT INTO sessions VALUES ('`+tokenHash("fixture-owner")+`','owner',now()+interval '1 hour'),
			('`+tokenHash("fixture-listener")+`','listener',now()+interval '1 hour')`); err != nil {
		t.Fatal(err)
	}
	media, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer media.Close()
	s := &server{db: db, media: media}
	mux := http.NewServeMux()
	s.registerPlugins(mux)
	s.registerPluginLyrics(mux)
	s.registerLyricScans(mux)
	s.registerMusicUpload(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))
	request := func(method, path, actor string, body []byte, status int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, bytes.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "fixture-" + actor})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s returned %d: %s", method, path, w.Code, w.Body.String())
		}
		return w
	}
	root := "/api/v1/manage/source-plugins"
	pluginPath := root + "/mock-source"
	zipData := pluginFixture(t, "1.0.0", "")
	request("POST", root+"/import", "listener", zipData, 403)
	request("POST", root+"/import", "owner", zipData, 200)
	request("POST", pluginPath+"/test", "owner", nil, 409)
	save := func(version int, enabled bool, cookie string) []byte {
		body, err := json.Marshal(object{"version": version, "enabled": enabled, "priority": 50,
			"metadata_enabled": true, "lyrics_enabled": true, "config": object{"cookie": cookie}})
		if err != nil {
			t.Fatal(err)
		}
		return body
	}
	request("PUT", pluginPath, "owner", save(1, true, ""), 422)
	resp := request("PUT", pluginPath, "owner", save(1, true, "synthetic-session"), 200)
	if strings.Contains(resp.Body.String(), "synthetic-session") {
		t.Fatal("secret returned by API")
	}
	resp = request("POST", pluginPath+"/test", "owner", nil, 200)
	if !strings.Contains(resp.Body.String(), `"count":1`) {
		t.Fatal(resp.Body.String())
	}
	if exported := request("GET", pluginPath+"/export", "owner", nil, 200); !bytes.Equal(exported.Body.Bytes(), zipData) {
		t.Fatal("export changed uploaded bytes")
	}
	request("DELETE", pluginPath+"?version=2", "owner", nil, 409)
	request("POST", root+"/import?expected_version=2&expected_id=mock-source", "owner", pluginFixture(t, "1.1.0", ""), 200)
	request("POST", pluginPath+"/test", "owner", nil, 409)
	request("PUT", pluginPath, "owner", save(3, true, ""), 200)
	request("POST", pluginPath+"/test", "owner", nil, 200)
	if _, err := db.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('library-fixture','合成曲库')"); err != nil {
		t.Fatal(err)
	}
	var upload bytes.Buffer
	form := multipart.NewWriter(&upload)
	fixturePath := filepath.Join(t.TempDir(), "fixture.flac")
	encoder := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-f", "wav", "-i", "pipe:0", fixturePath)
	encoder.Stdin = bytes.NewReader(rssFixtureWAV())
	if output, err := encoder.CombinedOutput(); err != nil {
		t.Fatalf("encode FLAC fixture: %v %s", err, output)
	}
	fixture, err := os.ReadFile(fixturePath)
	if err != nil {
		t.Fatal(err)
	}
	audio, err := form.CreateFormFile("file", "试听.flac")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := audio.Write(fixture); err != nil {
		t.Fatal(err)
	}
	if err := form.WriteField("relative_path", "fixture/试听.flac"); err != nil {
		t.Fatal(err)
	}
	if err := form.Close(); err != nil {
		t.Fatal(err)
	}
	payload := append([]byte(nil), upload.Bytes()...)
	sendAudio := func(actor string, code int) object {
		r := httptest.NewRequest("POST", "/api/v1/manage/library/upload", bytes.NewReader(payload))
		r.Header.Set("Content-Type", form.FormDataContentType())
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("X-Wildstring-Library", "library-fixture")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "fixture-" + actor})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != code {
			t.Fatalf("upload: %d %s", w.Code, w.Body.String())
		}
		var v object
		if err := json.Unmarshal(w.Body.Bytes(), &v); err != nil {
			t.Fatal(err)
		}
		return v
	}
	sendAudio("listener", 403)
	uploaded := sendAudio("owner", 200)
	if uploaded["status"] != "imported" || sendAudio("owner", 200)["status"] != "duplicate" {
		t.Fatalf("unexpected import result: %v", uploaded)
	}
	trackID := uploaded["id"].(string)
	lyricsPath := "/api/v1/manage/tracks/" + trackID + "/online-lyrics"
	request("POST", lyricsPath, "owner", nil, 200)
	if err := s.processPluginLyrics(ctx); err != nil {
		t.Fatal(err)
	}
	var discovered struct {
		Items []struct {
			ID      string `json:"id"`
			File    string `json:"file_version"`
			Version int    `json:"lyrics_version"`
		} `json:"items"`
	}
	result := request("GET", lyricsPath, "owner", nil, 200)
	if err := json.Unmarshal(result.Body.Bytes(), &discovered); err != nil || len(discovered.Items) != 1 {
		t.Fatalf("plugin candidates unavailable: %s", result.Body.String())
	}
	candidate := discovered.Items[0]
	applyBody, err := json.Marshal(object{"version": candidate.Version, "file_version": candidate.File, "offset_ms": 100})
	if err != nil {
		t.Fatal(err)
	}
	applyPath := "/api/v1/manage/lyric-candidates/" + candidate.ID + "/apply"
	request("POST", applyPath, "owner", applyBody, 200)
	request("POST", applyPath, "owner", applyBody, 409)
	lyrics := request("GET", "/api/v1/tracks/"+trackID+"/lyrics", "owner", nil, 200)
	if !strings.Contains(lyrics.Body.String(), "可核对的合成歌词") || !strings.Contains(lyrics.Body.String(), "1100") {
		t.Fatalf("applied lyrics missing or offset mismatch: %s", lyrics.Body.String())
	}
	if _, err := db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		VALUES('scan-track','library-fixture','scan.wav',1,1,'scan','scan',
		'{"title":"Scan fixture","artists":["Test Artist"],"album_id":"scan-only","duration_ms":60000,"status":"available","format":"wav"}')`); err != nil {
		t.Fatal(err)
	}
	const scans = "/api/v1/manage/lyric-scans"
	const scanOptions = `{"scope":"album","scope_id":"scan-only","mode":"missing","goal":1,"rate_profile":"custom","interval_seconds":1}`
	request("POST", scans+"/preview", "owner", []byte(scanOptions), 200)
	var scan struct {
		ID    string `json:"id"`
		Items []struct {
			ID     string `json:"id"`
			Status string `json:"status"`
		} `json:"items"`
	}
	if err := json.Unmarshal(request("POST", scans, "owner", []byte(scanOptions), 200).Body.Bytes(), &scan); err != nil {
		t.Fatal(err)
	}
	request("POST", scans+"/"+scan.ID+"/control", "owner", []byte(`{"action":"pause"}`), 200)
	if err := s.processLyricScan(ctx); err != nil {
		t.Fatal(err)
	}
	request("POST", scans+"/"+scan.ID+"/control", "owner", []byte(`{"action":"resume"}`), 200)
	if err := s.processLyricScan(ctx); err != nil {
		t.Fatal(err)
	}
	finished := request("GET", scans+"/"+scan.ID, "owner", nil, 200)
	if err := json.Unmarshal(finished.Body.Bytes(), &scan); err != nil || len(scan.Items) != 1 || scan.Items[0].Status != "ready" {
		t.Fatalf("batch candidate unavailable: %s", finished.Body.String())
	}
	item := scan.Items[0].ID
	scanApply := []byte(fmt.Sprintf(`{"item_ids":[%q]}`, item))
	request("PUT", "/api/v1/manage/tracks/scan-track/lyric-lock", "owner", []byte(`{"version":1,"locked":true}`), 200)
	conflict := request("POST", scans+"/"+scan.ID+"/apply", "owner", scanApply, 200)
	if !strings.Contains(conflict.Body.String(), "lyric_track_locked") {
		t.Fatal(conflict.Body.String())
	}
	request("PUT", "/api/v1/manage/tracks/scan-track/lyric-lock", "owner", []byte(`{"version":2,"locked":false}`), 200)
	applied := request("POST", scans+"/"+scan.ID+"/apply", "owner", scanApply, 200)
	if !strings.Contains(applied.Body.String(), `"status":"applied"`) {
		t.Fatal(applied.Body.String())
	}
	request("POST", "/api/v1/manage/lyric-scan-items/"+item+"/restore", "owner", nil, 200)
	request("PUT", pluginPath, "owner", save(4, false, ""), 200)
	request("DELETE", pluginPath+"?version=5", "owner", nil, 200)
	request("POST", pluginPath+"/test", "owner", nil, 404)
}
