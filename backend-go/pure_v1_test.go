package main

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"
)

func TestPinyinGoldenVectors(t *testing.T) {
	if len(browseKeys) != 28 {
		t.Fatalf("expected 28 browse keys, got %d", len(browseKeys))
	}
	if browseKeys[0] != "0\u20139" {
		t.Fatalf("browseKeys[0] must use U+2013 EN DASH, got %q", browseKeys[0])
	}
	if browseKeys[27] != "#" {
		t.Fatalf("browseKeys[27] must be '#', got %q", browseKeys[27])
	}

	raw, err := os.ReadFile("/home/yangzhao/.gemini/antigravity-cli/brain/055b5548-c6fc-4de0-942e-9e5917502b9b/scratch/pinyin_vectors.json")
	if err != nil {
		t.Skipf("pinyin_vectors.json not present: %v", err)
	}
	var fixture struct {
		BrowseKeys []string `json:"browse_keys"`
		Vectors    []struct {
			Input     string   `json:"input"`
			NameOrder []string `json:"name_order"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &fixture); err != nil {
		t.Fatalf("decode pinyin_vectors.json: %v", err)
	}
	for i, k := range fixture.BrowseKeys {
		if browseKeys[i] != k {
			t.Errorf("browseKeys[%d] = %q, want %q", i, browseKeys[i], k)
		}
	}
	for _, vec := range fixture.Vectors {
		bucket, sortKey := nameOrder(vec.Input)
		if bucket != vec.NameOrder[0] || sortKey != vec.NameOrder[1] {
			t.Errorf("nameOrder(%q) = (%q, %q), want (%q, %q)",
				vec.Input, bucket, sortKey, vec.NameOrder[0], vec.NameOrder[1])
		}
		if gotIdx := browseBucketIndex(sortKey); browseKeys[gotIdx] != bucket {
			t.Errorf("browseBucketIndex(%q) = %d (%q), want %q", sortKey, gotIdx, browseKeys[gotIdx], bucket)
		}
	}
}

func TestServerTimingHeader(t *testing.T) {
	t.Setenv("WILDSTRING_SERVER_TIMING", "1")
	h := withServerTiming(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		state, ok := r.Context().Value(serverTimingKey{}).(*serverTimingState)
		if !ok {
			t.Error("missing serverTimingState in request context")
		} else {
			state.dbNanos.Add(int64(2 * time.Millisecond))
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("ok"))
	}))
	req := httptest.NewRequest(http.MethodGet, "/api/v1/tracks", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)

	header := rec.Header().Get("Server-Timing")
	re := regexp.MustCompile(`^db;dur=\d+\.\d{3}, app;dur=\d+\.\d{3}, total;dur=\d+\.\d{3}$`)
	if !re.MatchString(header) {
		t.Fatalf("unexpected Server-Timing header: %q", header)
	}
}

func TestCoverPureGoResizeAndETag(t *testing.T) {
	img := image.NewRGBA(image.Rect(0, 0, 640, 320))
	for y := 0; y < 320; y++ {
		for x := 0; x < 640; x++ {
			img.Set(x, y, color.RGBA{R: 120, G: 80, B: 200, A: 255})
		}
	}
	var src bytes.Buffer
	if err := png.Encode(&src, img); err != nil {
		t.Fatalf("encode png: %v", err)
	}
	resized, err := resizeCoverPureGo(src.Bytes(), 320)
	if err != nil {
		t.Fatalf("resizeCoverPureGo: %v", err)
	}
	cfg, format, err := image.DecodeConfig(bytes.NewReader(resized))
	if err != nil {
		t.Fatalf("decode resized: %v", err)
	}
	if format != "jpeg" || cfg.Width != 320 || cfg.Height != 160 {
		t.Fatalf("got %s %dx%d, want jpeg 320x160", format, cfg.Width, cfg.Height)
	}
	if got := coverSourceValue(json.RawMessage(`{"cover_source":"sidecar"}`), "x.jpg"); got != "sidecar" {
		t.Fatalf("got coverSource %q, want sidecar", got)
	}
	if got := coverSourceValue(nil, "provider-covers/abc.jpg"); got != "override" {
		t.Fatalf("got coverSource %q, want override", got)
	}
	if got := coverSourceValue(nil, "imported/abc/embedded.jpg"); got != "embedded" {
		t.Fatalf("got coverSource %q, want embedded", got)
	}
	if !coverETagMatch(`"abc"`, `"abc"`) || !coverETagMatch(`W/"abc"`, `"abc"`) || !coverETagMatch(`"x", "abc"`, `"abc"`) {
		t.Fatal("expected ETag match")
	}
	if coverETagMatch(`"def"`, `"abc"`) {
		t.Fatal("unexpected ETag match")
	}
}

func makeZipArchive(t *testing.T, files map[string][]byte) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, content := range files {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatalf("zip create %s: %v", name, err)
		}
		if _, err := w.Write(content); err != nil {
			t.Fatalf("zip write %s: %v", name, err)
		}
	}
	if err := zw.Close(); err != nil {
		t.Fatalf("zip close: %v", err)
	}
	return buf.Bytes()
}

func TestPluginV3ValidationAndV2Rejection(t *testing.T) {
	pyZip := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"legacy","name":"Legacy","version":"1.0.0","api_version":2,"entrypoint":"mod:Plugin"}`),
		"mod.py":        []byte("class Plugin: pass\n"),
	})
	_, _, err := readPluginArchive(pyZip)
	var apiErr apiError
	if !errors.As(err, &apiErr) || apiErr.status != 422 || apiErr.code != "python_plugin_runtime_removed" {
		t.Fatalf("expected 422 python_plugin_runtime_removed, got %v", err)
	}

	wasmZip := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"demo_wasm","name":"Demo WASM","version":"1.0.0","api_version":3,"runtime":"wasm","entrypoint":"plugin.wasm"}`),
		"plugin.wasm":   []byte{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00},
	})
	manifest, _, err := readPluginArchive(wasmZip)
	if err != nil {
		t.Fatalf("expected valid v3 wasm archive, got %v", err)
	}
	if manifest.Runtime != "wasm" || manifest.APIVersion != 3 {
		t.Fatalf("unexpected manifest: %+v", manifest)
	}

	nativeZip := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"demo_bin","name":"Demo Native","version":"1.0.0","api_version":3,"runtime":"native","entrypoint":"bin/plugin"}`),
		"bin/plugin":    []byte("#!/bin/sh\necho '{}'\n"),
	})
	nManifest, _, err := readPluginArchive(nativeZip)
	if err != nil {
		t.Fatalf("expected valid v3 native archive, got %v", err)
	}
	if nManifest.Runtime != "native" {
		t.Fatalf("unexpected runtime: %q", nManifest.Runtime)
	}

	// Built-in Go plugin registry roundtrip
	registerNativePlugin("builtin_test", func(_ context.Context, method string, _ any, _ map[string]string, _ map[string]string) (json.RawMessage, error) {
		return json.RawMessage(`{"method":"` + method + `"}`), nil
	})
	fn, ok := lookupNativePlugin("builtin_test")
	if !ok {
		t.Fatal("expected builtin_test plugin to be registered")
	}
	res, err := fn(context.Background(), "ping", nil, nil, nil)
	if err != nil || !strings.Contains(string(res), "ping") {
		t.Fatalf("unexpected builtin result: %s err=%v", res, err)
	}
}

func TestHealthcheckAndListenAddr(t *testing.T) {
	okSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	defer okSrv.Close()
	if err := runHealthcheck([]string{"--url", okSrv.URL}); err != nil {
		t.Fatalf("healthcheck expected ok, got %v", err)
	}
	badSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer badSrv.Close()
	if err := runHealthcheck([]string{"--url=" + badSrv.URL}); err == nil {
		t.Fatal("healthcheck expected error for 503")
	}

	t.Setenv("WILDSTRING_GO_ADDR", "")
	t.Setenv("WILDSTRING_HOST", "0.0.0.0")
	t.Setenv("WILDSTRING_PORT", "8000")
	if got := resolveListenAddr(); got != "0.0.0.0:8000" {
		t.Fatalf("resolveListenAddr() = %q, want 0.0.0.0:8000", got)
	}
}
