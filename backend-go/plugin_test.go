package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/skip2/go-qrcode"
	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/api"
)

func pluginFixture(t *testing.T, version, extra string) []byte {
	t.Helper()
	var buf bytes.Buffer
	writer := zip.NewWriter(&buf)
	files := map[string]string{"manifest.json": fmt.Sprintf(`{
		"id":"mock-source","name":"Synthetic Source","version":%q,"api_version":2,"entrypoint":"adapter:Plugin",
		"license":"MIT","capabilities":["lyrics"],"request_pacing":true,"settings":[{"key":"cookie","label":"Cookie","type":"secret","required":true}]}`, version),
		"adapter.py": `from wildstring.plugin_api import PluginError
class Plugin: pass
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
		"manifest.json": []byte(`{"id":"mock-wasm","name":"Mock WASM","version":"1.0.0","api_version":3,"runtime":"wasm","entrypoint":"adapter.wasm","network":{"allow_hosts":["Catalog.example","api.catalog.example"]}}`),
		"adapter.wasm":  []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00},
	})
	if manifest, _, err := readPluginArchive(wasmZip); err != nil || manifest.APIVersion != 3 || manifest.Runtime != "wasm" ||
		len(manifest.Network.AllowHosts) != 2 || manifest.Network.AllowHosts[0] != "catalog.example" {
		t.Fatalf("unexpected v3 wasm manifest: %+v, %v", manifest, err)
	}
	nativeZip := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"mock-native","name":"Mock Native","version":"1.0.0","api_version":3,"runtime":"native","entrypoint":"bin/adapter"}`),
		"bin/adapter":   []byte("#!/bin/sh\necho '{}'\n"),
	})
	if manifest, _, err := readPluginArchive(nativeZip); err != nil || manifest.APIVersion != 3 || manifest.Runtime != "native" {
		t.Fatalf("unexpected v3 native manifest: %+v, %v", manifest, err)
	}
	badHosts := []string{
		`["*.catalog.example"]`,
		`["https://catalog.example"]`,
		`["catalog.example/api"]`,
		`["catalog.example:443"]`,
		`[""]`,
		`["user@catalog.example"]`,
		`["catalog..example"]`,
	}
	for _, hosts := range badHosts {
		z := makeZipArchive(t, map[string][]byte{
			"manifest.json": []byte(fmt.Sprintf(`{"id":"mock-bad","name":"Bad","version":"1.0.0","api_version":3,"runtime":"wasm","entrypoint":"a.wasm","network":{"allow_hosts":%s}}`, hosts)),
			"a.wasm":        []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00},
		})
		if _, _, err := readPluginArchive(z); err == nil || err.Error() != "source_plugin_invalid_manifest" {
			t.Fatalf("expected invalid manifest for allow_hosts=%s, got %v", hosts, err)
		}
	}
}

func syntheticWasmPlugin(t testing.TB) []byte {
	t.Helper()
	output := filepath.Join(t.TempDir(), "plugin.wasm")
	cmd := exec.Command("go", "build", "-ldflags=-s -w", "-o", output, "./testdata/plugin.go")
	cmd.Env = append(os.Environ(), "CGO_ENABLED=0", "GOOS=wasip1", "GOARCH=wasm")
	if data, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("build synthetic WASI guest: %v: %s", err, data)
	}
	guest, err := os.ReadFile(output)
	if err != nil {
		t.Fatal(err)
	}
	return guest
}

func mockPluginCatalog(t *testing.T) (*tls.Config, map[string]string) {
	t.Helper()
	mock := http.NewServeMux()
	mock.HandleFunc("GET /search", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Fixture") != "synthetic-session" {
			http.Error(w, "missing fixture header", 403)
			return
		}
		_, _ = w.Write([]byte(`{"value":[{"id":"one","title":"Scan fixture","artists":["Test Artist"],"album":"Fixture","duration_ms":60000,"source_url":"https://catalog.example/item/one"}]}`))
	})
	mock.HandleFunc("GET /lyrics", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"value":{"format":"yrc","original":"[1000,2000](1000,500,0)可核对的(1500,500,0)合成歌词","translation":"[00:01.20]Verifiable synthetic lyrics","romanization":"[00:01.00]ke he dui de he cheng ge ci"}}`))
	})
	srv := httptest.NewTLSServer(mock)
	t.Cleanup(srv.Close)
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	return &tls.Config{RootCAs: pool, ServerName: "127.0.0.1"}, map[string]string{"catalog.example": srv.Listener.Addr().String()}
}

func TestWasmHostProtocol(t *testing.T) {
	guest := syntheticWasmPlugin(t)
	ctx := context.Background()
	ping, err := callWasmPlugin(ctx, guest, []byte(`{"method":"ping","value":null}`), wasmHostOptions{}, pluginWasmInvokeTimeout)
	if err != nil || string(ping) != `"pong"` {
		t.Fatalf("ping: %s %v", ping, err)
	}
	if _, err = callWasmPlugin(ctx, guest, []byte(`{"method":"search","value":"fixture"}`), wasmHostOptions{}, pluginWasmInvokeTimeout); err == nil || err.Error() != "source_plugin_endpoint_rejected" {
		t.Fatalf("empty allow_hosts: %v", err)
	}
	// Replacing the package under the same id must not run stale code.
	if _, err := callWasmPlugin(ctx, []byte("invalid replacement"), nil, wasmHostOptions{}, 0); err == nil || err.Error() != "source_plugin_invalid_wasm" {
		t.Fatalf("stale cache: %v", err)
	}
}

// Minimal 76-byte WASM module exporting memory (16 pages = 1 MiB) and bump-allocating ws_alloc(i32)->i32.
var testAllocWasm = []byte{
	0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
	0x01, 0x06, 0x01, 0x60, 0x01, 0x7f, 0x01, 0x7f,
	0x03, 0x02, 0x01, 0x00,
	0x05, 0x03, 0x01, 0x00, 0x10,
	0x06, 0x07, 0x01, 0x7f, 0x01, 0x41, 0x80, 0x20, 0x0b,
	0x07, 0x15, 0x02,
	0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00,
	0x08, 0x77, 0x73, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00,
	0x0a, 0x11, 0x01, 0x0f, 0x01, 0x01, 0x7f,
	0x23, 0x00, 0x22, 0x01, 0x20, 0x00, 0x6a, 0x24, 0x00, 0x20, 0x01, 0x0b,
}

func newTestAllocModule(t *testing.T) api.Module {
	t.Helper()
	ctx := context.Background()
	rt := wazero.NewRuntimeWithConfig(ctx, wazero.NewRuntimeConfig().WithMemoryLimitPages(pluginWasmMaxMemoryPages))
	t.Cleanup(func() { _ = rt.Close(context.Background()) })
	mod, err := rt.Instantiate(ctx, testAllocWasm)
	if err != nil {
		t.Fatalf("instantiate test alloc wasm: %v", err)
	}
	return mod
}

func invokeHostFetch(t *testing.T, host *wasmFetchHost, mod api.Module, reqJSON string) (int32, *wasmFetchResponse) {
	t.Helper()
	mem := mod.Memory()
	reqBytes := []byte(reqJSON)
	if !mem.Write(16, reqBytes) {
		t.Fatalf("failed to write request bytes")
	}
	stack := []uint64{16, uint64(len(reqBytes)), 0, 4}
	host.httpFetch(context.Background(), mod, stack)
	rc := int32(uint32(stack[0]))
	if rc != 0 {
		return rc, nil
	}
	ptr, _ := mem.ReadUint32Le(0)
	length, _ := mem.ReadUint32Le(4)
	raw, ok := mem.Read(ptr, length)
	if !ok {
		t.Fatalf("failed to read response bytes at %d len %d", ptr, length)
	}
	var resp wasmFetchResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		t.Fatalf("invalid response json: %v %s", err, raw)
	}
	return rc, &resp
}

func TestWasmHostFetchLimits(t *testing.T) {
	mux := http.NewServeMux()
	mux.HandleFunc("/ok", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain")
		_, _ = w.Write([]byte("hello"))
	})
	mux.HandleFunc("/status500", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(500)
		_, _ = w.Write([]byte("upstream fail"))
	})
	mux.HandleFunc("/large", func(w http.ResponseWriter, r *http.Request) {
		buf := bytes.Repeat([]byte("a"), pluginWasmMaxFetchBytes+1)
		_, _ = w.Write(buf)
	})
	mux.HandleFunc("/slow", func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(400 * time.Millisecond)
		_, _ = w.Write([]byte("late"))
	})
	mux.HandleFunc("/redir-evil", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "https://evil.example/steal", http.StatusFound)
	})
	mux.HandleFunc("/redir-3", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "https://allowed.example/redir-2", http.StatusFound)
	})
	mux.HandleFunc("/redir-2", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "https://allowed.example/redir-1", http.StatusFound)
	})
	mux.HandleFunc("/redir-1", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Add("Set-Cookie", "first=fixture; Path=/; HttpOnly")
		w.Header().Add("Set-Cookie", "second=example; Expires=Wed, 09 Jun 2038 10:18:14 GMT")
		http.Redirect(w, r, "https://allowed.example/ok", http.StatusFound)
	})
	mux.HandleFunc("/redir-4", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "https://allowed.example/redir-3", http.StatusFound)
	})
	srv := httptest.NewTLSServer(mux)
	defer srv.Close()
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	opts := wasmHostOptions{
		allowHosts:        []string{"allowed.example"},
		testHostOverrides: map[string]string{"allowed.example": srv.Listener.Addr().String()},
		testTLSConfig:     &tls.Config{RootCAs: pool, ServerName: "127.0.0.1"},
		testFetchTimeout:  150 * time.Millisecond,
	}
	newMod := func() api.Module {
		return newTestAllocModule(t)
	}
	newHost := func() *wasmFetchHost {
		return &wasmFetchHost{
			opts:         opts,
			allowHosts:   opts.allowHosts,
			client:       newWasmHTTPClient(opts),
			fetchTimeout: opts.testFetchTimeout,
		}
	}

	// Invalid JSON -> -1
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{not json`); rc != pluginFetchInvalidRequest {
		t.Fatalf("invalid json: expected -1, got %d", rc)
	}
	// Plain HTTP rejected -> -2
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"http://allowed.example/ok"}`); rc != pluginFetchHostBlocked {
		t.Fatalf("http rejected: expected -2, got %d", rc)
	}
	// Disallowed host rejected -> -2
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://sub.allowed.example/ok"}`); rc != pluginFetchHostBlocked {
		t.Fatalf("subdomain rejected: expected -2, got %d", rc)
	}
	// Redirect to disallowed host rejected -> -2
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://allowed.example/redir-evil"}`); rc != pluginFetchHostBlocked {
		t.Fatalf("redirect evil: expected -2, got %d", rc)
	}
	// A login adapter needs the original redirect and exact cookie boundaries.
	redirectHost := newHost()
	rc, redirect := invokeHostFetch(t, redirectHost, newMod(), `{"url":"https://allowed.example/redir-1","no_redirect":true}`)
	if rc != pluginFetchOK || redirect.Status != 302 || redirect.Headers["location"] != "https://allowed.example/ok" {
		t.Fatalf("no_redirect lost the original 302: %d", rc)
	}
	const cookies = "first=fixture; Path=/; HttpOnly\nsecond=example; Expires=Wed, 09 Jun 2038 10:18:14 GMT"
	if redirect.Headers["set-cookie-lines"] != cookies || redirect.Headers["set-cookie"] != strings.ReplaceAll(cookies, "\n", "; ") {
		t.Fatal("redirect did not preserve individual and legacy cookie headers")
	}
	// 3 redirects allowed -> 0
	if rc, resp := invokeHostFetch(t, redirectHost, newMod(), `{"method":"GET","url":"https://allowed.example/redir-3"}`); rc != 0 || resp.Status != 200 {
		t.Fatalf("3 redirects: expected 0/200, got %d %+v", rc, resp)
	}
	// 4 redirects rejected -> -3
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://allowed.example/redir-4"}`); rc != pluginFetchNetworkError {
		t.Fatalf("4 redirects: expected -3, got %d", rc)
	}
	// HTTP 500 still returns 0 with status 500 inside JSON
	if rc, resp := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://allowed.example/status500"}`); rc != 0 || resp.Status != 500 {
		t.Fatalf("500 response: expected 0/500, got %d %+v", rc, resp)
	} else if decoded, _ := base64.StdEncoding.DecodeString(resp.BodyBase64); string(decoded) != "upstream fail" {
		t.Fatalf("unexpected 500 body: %q", decoded)
	}
	// 4 MiB response cap -> -4
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://allowed.example/large"}`); rc != pluginFetchTooLarge {
		t.Fatalf("large response: expected -4, got %d", rc)
	}
	// Per-request timeout -> -3
	if rc, _ := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://allowed.example/slow"}`); rc != pluginFetchNetworkError {
		t.Fatalf("timeout: expected -3, got %d", rc)
	}
	// 16 calls/invocation cap -> 17th returns -5
	h := newHost()
	m := newMod()
	for i := 0; i < pluginWasmMaxFetchCalls; i++ {
		if rc, _ := invokeHostFetch(t, h, m, `{"method":"GET","url":"https://allowed.example/ok"}`); rc != 0 {
			t.Fatalf("call %d failed: %d", i+1, rc)
		}
	}
	if rc, _ := invokeHostFetch(t, h, m, `{"method":"GET","url":"https://allowed.example/ok"}`); rc != pluginFetchRateLimited {
		t.Fatalf("17th call: expected -5, got %d", rc)
	}
	// One guest making two consecutive calls must observe the host pacing interval.
	paced := newHost()
	paced.opts.pacing = true
	guest := newMod()
	start := time.Now()
	for range 2 {
		if rc, _ := invokeHostFetch(t, paced, guest, `{"method":"GET","url":"https://allowed.example/ok"}`); rc != pluginFetchOK {
			t.Fatalf("paced fetch: %d", rc)
		}
	}
	if elapsed := time.Since(start); elapsed < pluginWasmDefaultPace {
		t.Fatalf("two fetches took %s, expected at least %s", elapsed, pluginWasmDefaultPace)
	}
	// Missing ws_alloc export rejected with 422 source_plugin_invalid_wasm
	emptyWasm := []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00}
	if _, err := callWasmPlugin(context.Background(), emptyWasm, []byte(`{"method":"ping"}`), opts, 5*time.Second); err == nil || err.Error() != "source_plugin_invalid_wasm" {
		t.Fatalf("expected source_plugin_invalid_wasm for missing ws_alloc, got %v", err)
	}
}

func TestPluginLifecyclePostgresV3(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	db := s.db
	zipBytes := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"synthetic","name":"Synthetic Source","version":"1.0.0","api_version":3,"runtime":"wasm","entrypoint":"plugin.wasm","capabilities":["metadata","lyrics"],"network":{"allow_hosts":["catalog.example"]},"request_pacing":true,"settings":[{"key":"cookie","label":"Cookie","type":"secret"}]}`),
		"plugin.wasm":   syntheticWasmPlugin(t),
	})
	tlsCfg, overrides := mockPluginCatalog(t)
	if _, err := db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES
		('owner','owner','x','owner'),('listener','listener','x','user');
		INSERT INTO sessions VALUES ('`+tokenHash("fixture-owner")+`','owner',now()+interval '1 hour'),
			('`+tokenHash("fixture-listener")+`','listener',now()+interval '1 hour')`); err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s.registerPlugins(mux)
	s.registerPluginLyrics(mux)
	s.registerMusicEdits(mux)
	s.registerEditHistory(mux)
	s.registerLyricScans(mux)
	s.registerMusicUpload(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))

	request := func(method, path, actor string, body []byte, status int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, bytes.NewReader(body))
		r = r.WithContext(withTestWasmHost(r.Context(), overrides, tlsCfg, 5*time.Second))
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
	pluginPath := root + "/synthetic"
	// Legacy v2 ZIP rejected with 422 python_plugin_runtime_removed
	legacyResp := request("POST", root+"/import", "owner", pluginFixture(t, "1.0.0", ""), 422)
	if !strings.Contains(legacyResp.Body.String(), "python_plugin_runtime_removed") {
		t.Fatalf("expected python_plugin_runtime_removed, got %s", legacyResp.Body.String())
	}
	// RBAC + v3 WASI import
	request("POST", root+"/import", "listener", zipBytes, 403)
	request("POST", root+"/import", "owner", zipBytes, 200)
	request("POST", root+"/import?expected_version=1&expected_id=synthetic", "owner", zipBytes, 409)
	listResp := request("GET", root, "owner", nil, 200)
	if !strings.Contains(listResp.Body.String(), `"api_version":3`) || !strings.Contains(listResp.Body.String(), `"catalog.example"`) {
		t.Fatalf("unexpected plugin list: %s", listResp.Body.String())
	}
	request("POST", pluginPath+"/test", "owner", nil, 409)
	save := func(version int, enabled bool, cookie string) []byte {
		body, err := json.Marshal(object{"version": version, "enabled": enabled, "priority": 50,
			"metadata_enabled": true, "lyrics_enabled": true, "config": object{"cookie": cookie}})
		if err != nil {
			t.Fatal(err)
		}
		return body
	}
	resp := request("PUT", pluginPath, "owner", save(1, true, "synthetic-session"), 200)
	if strings.Contains(resp.Body.String(), "synthetic-session") {
		t.Fatal("secret returned by API")
	}
	resp = request("POST", pluginPath+"/test", "owner", nil, 200)
	if !strings.Contains(resp.Body.String(), `"count":1`) {
		t.Fatal(resp.Body.String())
	}
	if exported := request("GET", pluginPath+"/export", "owner", nil, 200); !bytes.Equal(exported.Body.Bytes(), zipBytes) {
		t.Fatal("export changed uploaded bytes")
	}

	// Upload FLAC fixture and exercise online lyrics via v3 WASM plugin
	if _, err := db.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('library-fixture','合成曲库'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','library-fixture','manager')"); err != nil {
		t.Fatal(err)
	}
	var upload bytes.Buffer
	form := multipart.NewWriter(&upload)
	fixturePath := filepath.Join(t.TempDir(), "fixture.flac")
	encoder := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-f", "wav", "-i", "pipe:0",
		"-metadata", "title=Scan fixture", "-metadata", "artist=Test Artist", fixturePath)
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
	r := httptest.NewRequest("POST", "/api/v1/manage/library/upload", bytes.NewReader(payload))
	r.Header.Set("Content-Type", form.FormDataContentType())
	r.Header.Set("X-Wildstring-Client", "web")
	r.Header.Set("X-Wildstring-Library", "library-fixture")
	r.AddCookie(&http.Cookie{Name: cookieName, Value: "fixture-owner"})
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	if w.Code != 200 {
		t.Fatalf("upload: %d %s", w.Code, w.Body.String())
	}
	var uploaded object
	if err := json.Unmarshal(w.Body.Bytes(), &uploaded); err != nil {
		t.Fatal(err)
	}
	trackID := uploaded["id"].(string)
	// Align track duration with mock song duration (60000 ms) so duration filter passes.
	if _, err := db.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{duration_ms}','60000'), lyrics='{"kind":"plain","source":"embedded","lines":[{"text":"fixture file line"}]}' WHERE id=$1`, trackID); err != nil {
		t.Fatal(err)
	}
	lyricsPath := "/api/v1/manage/tracks/" + trackID + "/online-lyrics"
	request("POST", lyricsPath, "owner", nil, 200)
	if err := s.processPluginLyrics(withTestWasmHost(ctx, overrides, tlsCfg, 5*time.Second)); err != nil {
		t.Fatal(err)
	}
	var discovered struct {
		Items []struct {
			ID      string                 `json:"id"`
			File    string                 `json:"file_version"`
			Version int                    `json:"lyrics_version"`
			Preview normalizedPluginLyrics `json:"normalized"`
		} `json:"items"`
	}
	result := request("GET", lyricsPath, "owner", nil, 200)
	if err := json.Unmarshal(result.Body.Bytes(), &discovered); err != nil || len(discovered.Items) != 1 {
		t.Fatalf("plugin candidates unavailable: %s", result.Body.String())
	}
	candidate := discovered.Items[0]
	if len(candidate.Preview.Lines) != 1 || candidate.Preview.Lines[0].Translation != "Verifiable synthetic lyrics" ||
		candidate.Preview.Lines[0].Romanization != "ke he dui de he cheng ge ci" {
		t.Fatalf("missing language fields in preview: %s", result.Body.String())
	}
	applyBody, _ := json.Marshal(object{"version": candidate.Version, "file_version": candidate.File, "offset_ms": 100})
	applyPath := "/api/v1/manage/lyric-candidates/" + candidate.ID + "/apply"
	request("POST", applyPath, "owner", applyBody, 200)
	request("POST", applyPath, "owner", applyBody, 409)
	lyrics := request("GET", "/api/v1/tracks/"+trackID+"/lyrics", "owner", nil, 200)
	var applied normalizedPluginLyrics
	if err := json.Unmarshal(lyrics.Body.Bytes(), &applied); err != nil || !applied.valid() || len(applied.Lines) != 1 {
		t.Fatalf("invalid applied lyrics: %s", lyrics.Body.String())
	}
	line := applied.Lines[0]
	if line.Text != "可核对的合成歌词" || line.Time == nil || *line.Time != 1100 ||
		line.Translation != candidate.Preview.Lines[0].Translation || line.Romanization != candidate.Preview.Lines[0].Romanization ||
		len(line.Words) != 2 || line.Words[0].Start != 1100 ||
		len(applied.Layers["translation"]) != 1 || len(applied.Layers["romanization"]) != 1 {
		t.Fatalf("applied lyrics missing or offset mismatch: %s", lyrics.Body.String())
	}

	editor := "/api/v1/manage/tracks/" + trackID + "/lyrics"
	var state struct {
		Observed  string `json:"observed_text"`
		File      string `json:"file_version"`
		Version   int    `json:"version"`
		Selection string `json:"selected_candidate"`
	}
	if err := json.Unmarshal(request("GET", editor, "owner", nil, 200).Body.Bytes(), &state); err != nil || state.Observed != "fixture file line" || !strings.Contains(state.Selection, candidate.ID) {
		t.Fatal("candidate lost original lyrics or selection", state, err)
	}
	history := request("GET", "/api/v1/manage/tracks/"+trackID+"/history?kind=track_lyrics", "owner", nil, 200)
	if !strings.Contains(history.Body.String(), candidate.ID) {
		t.Fatal("missing lyric selection history", history.Body.String())
	}
	reset, _ := json.Marshal(object{"text": nil, "version": state.Version, "file_version": state.File})
	request("PUT", editor, "owner", reset, 200)
	if !strings.Contains(request("GET", "/api/v1/tracks/"+trackID+"/lyrics", "owner", nil, 200).Body.String(), "fixture file line") {
		t.Fatal("failed to restore original lyrics")
	}

	// Disable and delete
	request("PUT", pluginPath, "owner", save(2, false, ""), 200)
	request("DELETE", pluginPath+"?version=3", "owner", nil, 200)
	request("POST", pluginPath+"/test", "owner", nil, 404)
}

// Include a byte-for-byte comparison against a fresh copy, as for a re-opened ZIP.
func BenchmarkWasmHot(b *testing.B) {
	ctx := b.Context()
	data := syntheticWasmPlugin(b)
	const id = "benchmark"
	opts := wasmHostOptions{pluginID: id}
	ping := []byte(`{"method":"ping"}`)
	if _, err := callWasmPlugin(ctx, data, ping, opts, 0); err != nil {
		b.Fatal(err)
	}
	guest := bytes.Clone(data)
	b.Run("Compile", func(b *testing.B) {
		for b.Loop() {
			rt := wazero.NewRuntimeWithConfig(ctx, wasmRuntimeConfig)
			if _, err := compileWasmGuest(ctx, rt, id, guest); err != nil {
				b.Fatal(err)
			}
			rt.Close(ctx)
		}
	})
	b.Run("Ping", func(b *testing.B) {
		for b.Loop() {
			if _, err := callWasmPlugin(ctx, guest, ping, opts, 0); err != nil {
				b.Fatal(err)
			}
		}
	})
}

func TestWasmHTTPPoolIsolation(t *testing.T) {
	direct := newWasmHTTPClient(wasmHostOptions{proxyMode: "direct"})
	a := wasmHostOptions{proxyMode: "custom", proxyURL: "http://localhost:8001", allowHosts: []string{"catalog.example"}}
	b := a
	b.allowHosts = []string{"other.example"}
	one, two := newWasmHTTPClient(a), newWasmHTTPClient(b)
	if one.Transport != two.Transport || one.Transport == direct.Transport || direct.Transport.(*http.Transport).Proxy != nil || one.Transport.(*http.Transport).DisableKeepAlives {
		t.Fatal("connection pool not isolated by proxy")
	}
	req := httptest.NewRequest("GET", "https://catalog.example", nil)
	if one.CheckRedirect(req, nil) != nil || two.CheckRedirect(req, nil) == nil {
		t.Fatal("shared plugin allowlist")
	}
	b.proxyURL = "http://localhost:8002"
	other := newWasmHTTPClient(b)
	proxy, err := other.Transport.(*http.Transport).Proxy(req)
	if err != nil || proxy.String() != b.proxyURL || one.Transport == other.Transport {
		t.Fatal("shared proxy settings")
	}
	a.testHostOverrides = map[string]string{"catalog.example": "127.0.0.1:1"}
	if newWasmHTTPClient(a).Transport == newWasmHTTPClient(a).Transport {
		t.Fatal("test host override escaped invocation")
	}
}

func TestPluginInteractivePacing(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO source_plugins(id,manifest,package) VALUES('pace','{}','');
 INSERT INTO go_plugin_pacing(plugin_id,last_at,next_at) VALUES('pace',now(),now()+interval '10 seconds')`); err != nil {
		t.Fatal(err)
	}
	wait := func(opts pluginRateOptions) float64 {
		t.Helper()
		result, err := s.reservePluginRequest(ctx, "pace", opts)
		if err != nil {
			t.Fatal(err)
		}
		return result["wait"].(float64)
	}
	interactive := pluginRateOptions{interactive: true}
	if got := wait(interactive); got <= 0 || got > 0.35 {
		t.Fatalf("foreground wait %v", got)
	}
	if got := wait(pluginRateOptions{}); got != 1 {
		t.Fatalf("background poll %v", got)
	}
	if _, err := s.db.Exec(ctx, `UPDATE go_plugin_pacing SET last_at=now()-interval '500 milliseconds',next_at='epoch'`); err != nil {
		t.Fatal(err)
	}
	if got := wait(pluginRateOptions{}); got <= 0 || got > 0.5 {
		t.Fatalf("minimum background gap %v", got)
	}
	if got := wait(pluginRateOptions{interval: 5 * time.Second}); got != 1 {
		t.Fatalf("configured scan gap %v", got)
	}
	if got := wait(interactive); got != 0 {
		t.Fatalf("manual lookup still delayed %v", got)
	}
}

func TestPluginQRLogin(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerPlugins(mux)
	ctx := t.Context()
	const id = "qr-fixture"
	const legacy = "plugin-secrets/qr-fixture-1.json"
	if err := s.media.MkdirAll("plugin-secrets", 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile(legacy, []byte(`{"cookie":"private-old","token":"private-keep"}`), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO source_plugins(id,manifest,package,config,credential_file,priority,metadata_enabled)
		VALUES('qr-fixture','{"id":"qr-fixture","name":"Fixture","runtime":"builtin","api_version":3,"capabilities":["qr_login"],
		"settings":[{"key":"cookie","type":"secret"},{"key":"token","type":"secret"},{"key":"region","type":"text"}]}',
		'','{"region":"test"}',$1,17,false),
		('plain','{"id":"plain","runtime":"builtin","api_version":3,"capabilities":["lyrics"]}','','{}',NULL,50,true)`, legacy); err != nil {
		t.Fatal(err)
	}
	const link = "https://login.example/scan"
	startReply := object{"qr_url": link, "hint": "扫码", "expires_in": 600, "session": object{"step": "private-start"}}
	pollReply := object{"status": "waiting", "session": object{"step": "private-next"}}
	expectedStep := "private-start"
	polls := 0
	registerNativePlugin(id, func(_ context.Context, method string, value any, _, _ map[string]string) (json.RawMessage, error) {
		input, err := json.Marshal(value)
		if err != nil {
			return nil, err
		}
		switch method {
		case "auth_qr_start":
			if string(input) != "{}" {
				t.Error("auth_qr_start must receive an empty object")
			}
			return json.Marshal(startReply)
		case "auth_qr_poll":
			polls++
			if string(input) != fmt.Sprintf(`{"session":{"step":%q}}`, expectedStep) {
				t.Error("auth_qr_poll lost the private session or sent extra fields")
			}
			return json.Marshal(pollReply)
		default:
			return nil, fmt.Errorf("unexpected method %q", method)
		}
	})
	t.Cleanup(func() {
		nativePluginRegistryMu.Lock()
		defer nativePluginRegistryMu.Unlock()
		delete(nativePluginRegistry, id)
	})
	request := func(actor, path string, input object, status int) object {
		t.Helper()
		body, _ := json.Marshal(input)
		r := httptest.NewRequest("POST", "/api/v1/manage/source-plugins/"+path, bytes.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result object
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &result) != nil {
			t.Fatalf("POST %s returned %d, want %d", path, w.Code, status)
		}
		if w.Header().Get("Set-Cookie") != "" || strings.Contains(w.Body.String(), "private-") ||
			strings.Contains(w.Body.String(), `"session":`) || strings.Contains(w.Body.String(), `"secrets":`) {
			t.Fatal("login returned private plugin data")
		}
		return result
	}
	const startPath = id + "/qr-login/start"
	const pollPath = id + "/qr-login/poll"
	start := func() object {
		t.Helper()
		reply := request("owner", startPath, object{}, 200)
		if login, ok := reply["login_id"].(string); !ok || login == "" {
			t.Fatal("missing login ID")
		}
		return reply
	}
	poll := func(login any, want string) object {
		t.Helper()
		result := request("owner", pollPath, object{"login_id": login}, 200)
		if result["status"] != want {
			t.Fatalf("expected QR status %s, got %v", want, result["status"])
		}
		return result
	}
	request("listener", startPath, object{}, 403)
	if request("owner", "plain/qr-login/start", object{}, 409)["detail"] != "source_plugin_qr_unsupported" {
		t.Fatal("missing QR capability was not distinguished from a plugin failure")
	}
	poll("unknown", "expired")
	// Expire entries without sleeping or making a call to an external login service.
	for range 32 {
		start()
	}
	if request("owner", startPath, object{}, 429)["detail"] != "source_plugin_qr_limit" {
		t.Fatal("active QR logins exceeded the in-memory limit")
	}
	for key, entry := range s.pluginQR.entries {
		entry.expires = time.Time{}
		s.pluginQR.entries[key] = entry
	}
	stale := start()["login_id"].(string)
	if len(s.pluginQR.entries) != 1 {
		t.Fatal("starting a new login failed to collect expired sessions")
	}
	entry := s.pluginQR.entries[stale]
	entry.expires = time.Time{}
	s.pluginQR.entries[stale] = entry
	poll(stale, "expired")
	if len(s.pluginQR.entries) != 0 {
		t.Fatal("polling an expired session did not release it")
	}
	previousVersion := start()["login_id"]
	first := start()
	if first["qr_url"] != link || first["hint"] != "扫码" || first["expires_in"] != float64(300) {
		t.Fatal("login URL, hint or lifetime not preserved within limits")
	}
	login := first["login_id"]
	request("listener", pollPath, object{"login_id": login}, 403)
	mismatch := request("owner", "plain/qr-login/poll", object{"login_id": login}, 200)
	if mismatch["status"] != "expired" || polls != 0 {
		t.Fatal("invalid login or mismatched plugin reached the adapter")
	}
	poll(login, "waiting")
	expectedStep = "private-next"
	pollReply = object{"status": "scanned"}
	poll(login, "scanned")
	pollReply = object{"status": "authorized", "account": "Fixture user", "secrets": object{"cookie": "private-new"}}
	authorized := poll(login, "authorized")
	poll(login, "expired")
	poll(previousVersion, "expired")
	if polls != 3 || len(s.pluginQR.entries) != 0 || authorized["account"] != "Fixture user" {
		t.Fatal("authorization lost its account or retained a completed or superseded login")
	}
	plugin, ok := authorized["plugin"].(map[string]any)
	if !ok || !reflect.DeepEqual(plugin["configured_secrets"], []any{"cookie", "token"}) {
		t.Fatal("authorization did not list the merged secret names")
	}
	p, err := getPlugin(ctx, s.db, id, false, false)
	if err != nil || p.Version != 2 || p.CredentialFile == nil || *p.CredentialFile != "plugin-secrets/qr-fixture-2.json" ||
		p.Enabled || p.MetadataEnabled || !p.LyricsEnabled || p.Priority != 17 || len(p.Config) != 1 || p.Config["region"] != "test" {
		t.Fatalf("login changed unrelated settings or failed to advance credentials: %v", err)
	}
	public, err := s.pluginPublic(p)
	if err != nil {
		t.Fatal(err)
	}
	want, _ := json.Marshal(public)
	var projection any
	if json.Unmarshal(want, &projection) != nil || !reflect.DeepEqual(authorized["plugin"], projection) {
		t.Fatal("authorization did not return the refreshed public plugin")
	}
	if _, err := s.media.Stat(legacy); !os.IsNotExist(err) {
		t.Fatal("old credentials retained after successful login")
	}
	info, err := s.media.Stat(*p.CredentialFile)
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatal("plugin credentials do not have private file permissions")
	}
	raw, err := s.media.ReadFile(*p.CredentialFile)
	var sealed map[string]string
	if err != nil || json.Unmarshal(raw, &sealed) != nil || len(sealed) != 1 || sealed["ciphertext"] == "" ||
		len(p.credentialKey) != 32 || bytes.Contains(raw, []byte("private-")) {
		t.Fatal("credential file must contain only ciphertext with a separately stored key")
	}
	secrets, err := s.pluginSecrets(p)
	if err != nil || len(secrets) != 2 || secrets["cookie"] != "private-new" || secrets["token"] != "private-keep" {
		t.Fatal("could not decrypt updated and retained credentials")
	}

	expectedStep = "private-start"
	for _, status := range []any{"unknown", 42} {
		pollReply = object{"status": status}
		login := start()["login_id"]
		if request("owner", pollPath, object{"login_id": login}, 502)["detail"] != "source_plugin_invalid_response" {
			t.Fatal("invalid QR status was not rejected")
		}
		poll(login, "expired")
	}
	for _, invalid := range []object{
		{}, {"cookie": ""}, {"unknown": "private-unexpected"}, {"region": "private-region"},
		{"cookie": "private-invalid\r\n"}, {"cookie": strings.Repeat("x", 8001)},
	} {
		pollReply = object{"status": "authorized", "secrets": invalid}
		request("owner", pollPath, object{"login_id": start()["login_id"]}, 502)
	}
	after, err := getPlugin(ctx, s.db, id, false, false)
	if err != nil || after.Version != p.Version || after.CredentialFile == nil || *after.CredentialFile != *p.CredentialFile {
		t.Fatal("invalid plugin secrets changed the stored credentials")
	}

	delete(startReply, "qr_url")
	pollReply = object{"status": "expired"}
	jpeg := makeTestJPEG(t, 2, 2)
	png, err := qrcode.Encode(link, qrcode.Medium, 128)
	if err != nil {
		t.Fatal(err)
	}
	for _, image := range []string{
		"data:image/png;base64," + base64.StdEncoding.EncodeToString(png),
		"data:image/jpeg;base64," + base64.StdEncoding.EncodeToString(jpeg),
	} {
		startReply["qr_image_data_url"] = image
		qr := start()
		if qr["qr_image_data_url"] != image {
			t.Fatal("QR image changed")
		}
		before := polls
		poll(qr["login_id"], "expired")
		poll(qr["login_id"], "expired")
		if polls != before+1 {
			t.Fatal("plugin-reported expiry did not clear the login")
		}
	}
	for _, image := range []string{"", "https://login.example/qr.png", "data:image/svg+xml;base64,PHN2Zy8+", "data:image/png;base64,invalid!",
		"data:image/png;base64," + base64.StdEncoding.EncodeToString(jpeg),
		"data:image/jpeg;base64," + base64.StdEncoding.EncodeToString(append(jpeg, make([]byte, (256<<10)+1-len(jpeg))...))} {
		startReply["qr_image_data_url"] = image
		request("owner", startPath, object{}, 502)
	}
}
