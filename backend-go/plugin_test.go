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
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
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
		"manifest.json": []byte(`{"id":"mock-wasm","name":"Mock WASM","version":"1.0.0","api_version":3,"runtime":"wasm","entrypoint":"adapter.wasm","network":{"allow_hosts":["Music.163.com","interface.music.163.com"]}}`),
		"adapter.wasm":  []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00},
	})
	if manifest, _, err := readPluginArchive(wasmZip); err != nil || manifest.APIVersion != 3 || manifest.Runtime != "wasm" ||
		len(manifest.Network.AllowHosts) != 2 || manifest.Network.AllowHosts[0] != "music.163.com" {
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
		`["*.music.163.com"]`,
		`["https://music.163.com"]`,
		`["music.163.com/api"]`,
		`["music.163.com:443"]`,
		`[""]`,
		`["user@music.163.com"]`,
		`["music..163.com"]`,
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

func mockNeteaseTLSServer(t *testing.T) (*httptest.Server, *tls.Config, map[string]string, *atomic.Int32) {
	t.Helper()
	var reqCount atomic.Int32
	mux := http.NewServeMux()
	mux.HandleFunc("POST /eapi/cloudsearch/pc", func(w http.ResponseWriter, r *http.Request) {
		reqCount.Add(1)
		body, _ := io.ReadAll(r.Body)
		if !strings.HasPrefix(string(body), "params=") {
			w.WriteHeader(400)
			_, _ = w.Write([]byte(`{"code":400}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"code": 200,
			"result": {
				"songs": [{
					"id": 123456,
					"name": "<b>Scan fixture</b>",
					"ar": [{"name": "Test Artist"}],
					"al": {"id": 999, "name": "Test Album"},
					"dt": 60000
				}]
			}
		}`))
	})
	mux.HandleFunc("POST /weapi/v3/song/detail", func(w http.ResponseWriter, r *http.Request) {
		reqCount.Add(1)
		body, _ := io.ReadAll(r.Body)
		if !strings.Contains(string(body), "params=") || !strings.Contains(string(body), "encSecKey=") {
			w.WriteHeader(400)
			_, _ = w.Write([]byte(`{"code":400}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"code": 200,
			"songs": [{
				"id": 123456,
				"name": "Scan fixture",
				"ar": [{"name": "Test Artist"}],
				"al": {"id": 999, "name": "Test Album"},
				"dt": 60000,
				"no": 2,
				"cd": "1"
			}]
		}`))
	})
	mux.HandleFunc("POST /weapi/v1/album/999", func(w http.ResponseWriter, r *http.Request) {
		reqCount.Add(1)
		body, _ := io.ReadAll(r.Body)
		if !strings.Contains(string(body), "params=") || !strings.Contains(string(body), "encSecKey=") {
			w.WriteHeader(400)
			_, _ = w.Write([]byte(`{"code":400}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"code": 200,
			"album": {
				"id": 999,
				"name": "Test Album Deluxe",
				"publishTime": 1704067200000,
				"picUrl": "https://p1.music.126.net/cover.jpg"
			}
		}`))
	})
	mux.HandleFunc("POST /eapi/song/lyric/v1", func(w http.ResponseWriter, r *http.Request) {
		reqCount.Add(1)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"code": 200,
			"yrc": {"lyric": "[1000,2000](1000,500,0)可核对的(1500,500,0)合成歌词"},
			"lrc": {"lyric": "[00:01.00]可核对的合成歌词"},
			"ytlrc": {"lyric": "[00:01.00]Verifiable synthetic lyrics"},
			"yromalrc": {"lyric": "[00:01.00]ke he dui de he cheng ge ci"}
		}`))
	})
	srv := httptest.NewTLSServer(mux)
	t.Cleanup(srv.Close)
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	tlsCfg := &tls.Config{
		RootCAs:            pool,
		InsecureSkipVerify: true, // test server cert is valid for 127.0.0.1, not music.163.com
	}
	addr := srv.Listener.Addr().String()
	overrides := map[string]string{
		"music.163.com":           addr,
		"interface.music.163.com": addr,
	}
	return srv, tlsCfg, overrides, &reqCount
}

func loadNeteaseDistZip(t *testing.T) ([]byte, []byte) {
	t.Helper()
	zipPath := filepath.Join("..", "plugins", "wasm", "netease", "dist", "wildstring-netease-3.0.0.zip")
	zipBytes, err := os.ReadFile(zipPath)
	if err != nil {
		t.Skipf("netease dist zip not built yet at %s: %v", zipPath, err)
	}
	wasmBytes, err := readArchiveEntry(zipBytes, "plugin.wasm")
	if err != nil {
		t.Fatalf("read plugin.wasm: %v", err)
	}
	return zipBytes, wasmBytes
}

func TestWasmNeteaseReferencePlugin(t *testing.T) {
	zipBytes, wasmBytes := loadNeteaseDistZip(t)
	manifest, _, err := readPluginArchive(zipBytes)
	if err != nil {
		t.Fatalf("validate netease dist zip: %v", err)
	}
	if manifest.ID != "netease" || manifest.APIVersion != 3 || manifest.Runtime != "wasm" {
		t.Fatalf("unexpected netease manifest: %+v", manifest)
	}
	_, tlsCfg, overrides, reqCount := mockNeteaseTLSServer(t)
	opts := wasmHostOptions{
		allowHosts:        manifest.Network.AllowHosts,
		pacing:            false,
		testHostOverrides: overrides,
		testTLSConfig:     tlsCfg,
	}
	ctx := context.Background()

	// 1. ping
	pong, err := callWasmPlugin(ctx, wasmBytes, []byte(`{"method":"ping","value":null}`), opts, 15*time.Second)
	if err != nil || string(pong) != `"pong"` {
		t.Fatalf("ping failed: %s err=%v", pong, err)
	}

	// 2. search
	searchRaw, err := callWasmPlugin(ctx, wasmBytes, []byte(`{"method":"search","value":"Scan fixture Test Artist","secrets":{"cookie":"MUSIC_U=synth"}}`), opts, 15*time.Second)
	if err != nil {
		t.Fatalf("search failed: %v", err)
	}
	var candidates []struct {
		ID         string   `json:"id"`
		Title      string   `json:"title"`
		Artists    []string `json:"artists"`
		Album      string   `json:"album"`
		DurationMS int64    `json:"duration_ms"`
		ReleaseID  string   `json:"release_id"`
		SourceURL  string   `json:"source_url"`
	}
	if err := json.Unmarshal(searchRaw, &candidates); err != nil || len(candidates) != 1 {
		t.Fatalf("unexpected search response: %s err=%v", searchRaw, err)
	}
	if candidates[0].ID != "123456" || candidates[0].Title != "Scan fixture" || candidates[0].ReleaseID != "999" ||
		candidates[0].DurationMS != 60000 || candidates[0].SourceURL != "https://music.163.com/song?id=123456" {
		t.Fatalf("unexpected candidate: %+v", candidates[0])
	}

	// 3. metadata (weapi song/detail + album)
	metaPayload, _ := json.Marshal(object{"method": "metadata", "value": object{"candidates": json.RawMessage(searchRaw), "include_release": true}})
	metaRaw, err := callWasmPlugin(ctx, wasmBytes, metaPayload, opts, 15*time.Second)
	if err != nil {
		t.Fatalf("metadata failed: %v", err)
	}
	var metaItems []struct {
		ID       string `json:"id"`
		CoverURL string `json:"cover_url"`
		Fields   struct {
			Title       string   `json:"title"`
			Artists     []string `json:"artists"`
			Album       string   `json:"album"`
			ReleaseDate string   `json:"release_date"`
			TrackNumber int      `json:"track_number"`
			DiscNumber  int      `json:"disc_number"`
		} `json:"fields"`
	}
	if err := json.Unmarshal(metaRaw, &metaItems); err != nil || len(metaItems) != 1 {
		t.Fatalf("unexpected metadata response: %s err=%v", metaRaw, err)
	}
	if metaItems[0].Fields.Album != "Test Album Deluxe" || metaItems[0].Fields.ReleaseDate != "2024-01-01" ||
		metaItems[0].Fields.TrackNumber != 2 || metaItems[0].Fields.DiscNumber != 1 ||
		metaItems[0].CoverURL != "https://p1.music.126.net/cover.jpg" {
		t.Fatalf("unexpected metadata item: %+v", metaItems[0])
	}

	// 4. lyrics
	lyricPayload, _ := json.Marshal(object{"method": "lyrics", "value": candidates[0]})
	lyricRaw, err := callWasmPlugin(ctx, wasmBytes, lyricPayload, opts, 15*time.Second)
	if err != nil {
		t.Fatalf("lyrics failed: %v", err)
	}
	var lyricReply struct {
		Format       string `json:"format"`
		Original     string `json:"original"`
		Translation  string `json:"translation"`
		Romanization string `json:"romanization"`
	}
	if err := json.Unmarshal(lyricRaw, &lyricReply); err != nil {
		t.Fatalf("unmarshal lyrics: %v %s", err, lyricRaw)
	}
	if lyricReply.Format != "yrc" || !strings.Contains(lyricReply.Original, "合成歌词") ||
		!strings.Contains(lyricReply.Translation, "Verifiable") || !strings.Contains(lyricReply.Romanization, "ke he dui") {
		t.Fatalf("unexpected lyric reply: %+v", lyricReply)
	}
	normalized := normalizeOnlineBundle(lyricReply.Format, lyricReply.Original, lyricReply.Translation, lyricReply.Romanization, "online")
	if !normalized.valid() || len(normalized.Lines) != 1 || len(normalized.Lines[0].Words) != 2 || len(normalized.Layers["translation"]) != 1 {
		t.Fatalf("unexpected normalized lyrics: %+v", normalized)
	}

	// 5. allow_hosts empty blocks network with -2 mapped to source_plugin_endpoint_rejected
	blockedOpts := opts
	blockedOpts.allowHosts = nil
	_, err = callWasmPlugin(ctx, wasmBytes, []byte(`{"method":"search","value":"test"}`), blockedOpts, 15*time.Second)
	if err == nil || err.Error() != "source_plugin_endpoint_rejected" {
		t.Fatalf("expected source_plugin_endpoint_rejected, got %v", err)
	}

	// 6. Real 800 ms pacing enforced across consecutive calls inside metadata (song/detail + album)
	pacedOpts := opts
	pacedOpts.pacing = true
	pacedOpts.interval = pluginWasmDefaultPace
	start := time.Now()
	if _, err := callWasmPlugin(ctx, wasmBytes, metaPayload, pacedOpts, 15*time.Second); err != nil {
		t.Fatalf("paced metadata failed: %v", err)
	}
	if elapsed := time.Since(start); elapsed < 750*time.Millisecond {
		t.Fatalf("expected >=750ms pacing across 2 fetch calls, got %v", elapsed)
	}
	if reqCount.Load() < 5 {
		t.Fatalf("expected >=5 mock HTTP requests, got %d", reqCount.Load())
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
		testTLSConfig:     &tls.Config{RootCAs: pool, InsecureSkipVerify: true},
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
	// 3 redirects allowed -> 0
	if rc, resp := invokeHostFetch(t, newHost(), newMod(), `{"method":"GET","url":"https://allowed.example/redir-3"}`); rc != 0 || resp.Status != 200 {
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
	// Missing ws_alloc export rejected with 422 source_plugin_invalid_wasm
	emptyWasm := []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00}
	if _, err := callWasmPlugin(context.Background(), emptyWasm, []byte(`{"method":"ping"}`), opts, 5*time.Second); err == nil || err.Error() != "source_plugin_invalid_wasm" {
		t.Fatalf("expected source_plugin_invalid_wasm for missing ws_alloc, got %v", err)
	}
}

func TestWasmKugouReferencePlugin(t *testing.T) {
	zipPath := filepath.Join("..", "plugins", "wasm", "kugou", "dist", "wildstring-kugou-3.0.0.zip")
	zipBytes, err := os.ReadFile(zipPath)
	if err != nil {
		t.Skipf("kugou dist zip not built yet at %s: %v", zipPath, err)
	}
	manifest, _, err := readPluginArchive(zipBytes)
	if err != nil {
		t.Fatalf("validate kugou dist zip: %v", err)
	}
	if manifest.ID != "kugou" || manifest.APIVersion != 3 || manifest.Runtime != "wasm" {
		t.Fatalf("unexpected kugou manifest: %+v", manifest)
	}
	wasmBytes, err := readArchiveEntry(zipBytes, "plugin.wasm")
	if err != nil {
		t.Fatalf("read kugou plugin.wasm: %v", err)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v2/search/song", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("signature") == "" {
			w.WriteHeader(400)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"error_code": 0,
			"data": {
				"lists": [{
					"MixSongID": "555111",
					"SongName": "合成歌曲",
					"SingerName": "甲、乙",
					"AlbumName": "测试专辑",
					"AlbumID": "888",
					"Duration": 180,
					"FileHash": "ABCD1234"
				}]
			}
		}`))
	})
	mux.HandleFunc("POST /kmr/v2/audio", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("signature") == "" {
			w.WriteHeader(400)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"error_code": 0,
			"data": [{
				"album_audio_id": 555111,
				"base": {"audio_name": "合成歌曲", "duration": 180, "hash": "ABCD1234"},
				"album_info": {"album_id": 888, "album_name": "测试专辑完整版", "publish_date": "2024-02-03 00:00:00", "sizable_cover": "https://imge.kugou.com/stdmusic/{size}/c.jpg"},
				"authors": [{"base": {"author_name": "甲"}}, {"base": {"author_name": "乙"}}]
			}]
		}`))
	})
	mux.HandleFunc("GET /v1/search", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"candidates":[{"id":"777","accesskey":"k-acc"}]}`))
	})
	mux.HandleFunc("GET /download", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		// contenttype=1 returns base64-encoded plain LRC so mock stays tiny.
		lrcB64 := base64.StdEncoding.EncodeToString([]byte("[00:01.00]酷狗测试歌词"))
		_, _ = fmt.Fprintf(w, `{"contenttype":1,"content":%q}`, lrcB64)
	})
	srv := httptest.NewTLSServer(mux)
	defer srv.Close()
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	addr := srv.Listener.Addr().String()
	opts := wasmHostOptions{
		allowHosts: manifest.Network.AllowHosts,
		testHostOverrides: map[string]string{
			"gateway.kugou.com": addr,
			"lyrics.kugou.com":  addr,
		},
		testTLSConfig: &tls.Config{RootCAs: pool, InsecureSkipVerify: true},
	}
	ctx := context.Background()

	pong, err := callWasmPlugin(ctx, wasmBytes, []byte(`{"method":"ping"}`), opts, 15*time.Second)
	if err != nil || string(pong) != `"pong"` {
		t.Fatalf("kugou ping failed: %s err=%v", pong, err)
	}
	searchRaw, err := callWasmPlugin(ctx, wasmBytes, []byte(`{"method":"search","value":"合成歌曲"}`), opts, 15*time.Second)
	if err != nil || !strings.Contains(string(searchRaw), `"id":"555111"`) || !strings.Contains(string(searchRaw), `"duration_ms":180000`) {
		t.Fatalf("kugou search failed: %s err=%v", searchRaw, err)
	}
	metaPayload, _ := json.Marshal(object{"method": "metadata", "value": object{"candidates": json.RawMessage(searchRaw), "include_release": true}})
	metaRaw, err := callWasmPlugin(ctx, wasmBytes, metaPayload, opts, 15*time.Second)
	if err != nil || !strings.Contains(string(metaRaw), `"release_date":"2024-02-03"`) || !strings.Contains(string(metaRaw), `/500/c.jpg`) {
		t.Fatalf("kugou metadata failed: %s err=%v", metaRaw, err)
	}
	var cands []json.RawMessage
	_ = json.Unmarshal(searchRaw, &cands)
	lyricPayload, _ := json.Marshal(object{"method": "lyrics", "value": cands[0]})
	lyricRaw, err := callWasmPlugin(ctx, wasmBytes, lyricPayload, opts, 15*time.Second)
	if err != nil || !strings.Contains(string(lyricRaw), `"format":"lrc"`) || !strings.Contains(string(lyricRaw), "酷狗测试歌词") {
		t.Fatalf("kugou lyrics failed: %s err=%v", lyricRaw, err)
	}
}

func TestPluginLifecyclePostgresV3(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("requires isolated PostgreSQL via WILDSTRING_TEST_POSTGRES_DSN")
	}
	zipBytes, _ := loadNeteaseDistZip(t)
	_, tlsCfg, overrides, _ := mockNeteaseTLSServer(t)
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
	pluginPath := root + "/netease"
	// Legacy v2 ZIP rejected with 422 python_plugin_runtime_removed
	legacyResp := request("POST", root+"/import", "owner", pluginFixture(t, "1.0.0", ""), 422)
	if !strings.Contains(legacyResp.Body.String(), "python_plugin_runtime_removed") {
		t.Fatalf("expected python_plugin_runtime_removed, got %s", legacyResp.Body.String())
	}
	// RBAC + v3 netease import
	request("POST", root+"/import", "listener", zipBytes, 403)
	request("POST", root+"/import", "owner", zipBytes, 200)
	listResp := request("GET", root, "owner", nil, 200)
	if !strings.Contains(listResp.Body.String(), `"api_version":3`) || !strings.Contains(listResp.Body.String(), `"interface.music.163.com"`) {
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
	resp := request("PUT", pluginPath, "owner", save(1, true, "MUSIC_U=synthetic-session"), 200)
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
	if _, err := db.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('library-fixture','合成曲库')"); err != nil {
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
	if _, err := db.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{duration_ms}','60000') WHERE id=$1`, trackID); err != nil {
		t.Fatal(err)
	}
	lyricsPath := "/api/v1/manage/tracks/" + trackID + "/online-lyrics"
	request("POST", lyricsPath, "owner", nil, 200)
	if err := s.processPluginLyrics(withTestWasmHost(ctx, overrides, tlsCfg, 5*time.Second)); err != nil {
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
	applyBody, _ := json.Marshal(object{"version": candidate.Version, "file_version": candidate.File, "offset_ms": 100})
	applyPath := "/api/v1/manage/lyric-candidates/" + candidate.ID + "/apply"
	request("POST", applyPath, "owner", applyBody, 200)
	request("POST", applyPath, "owner", applyBody, 409)
	lyrics := request("GET", "/api/v1/tracks/"+trackID+"/lyrics", "owner", nil, 200)
	if !strings.Contains(lyrics.Body.String(), "可核对的合成歌词") || !strings.Contains(lyrics.Body.String(), "1100") {
		t.Fatalf("applied lyrics missing or offset mismatch: %s", lyrics.Body.String())
	}

	// Disable and delete
	request("PUT", pluginPath, "owner", save(2, false, ""), 200)
	request("DELETE", pluginPath+"?version=3", "owner", nil, 200)
	request("POST", pluginPath+"/test", "owner", nil, 404)
}
