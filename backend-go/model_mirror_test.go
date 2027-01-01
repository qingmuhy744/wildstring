package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const modelBytes = "0123456789"

func syntheticModel(ms, hf string) *modelPack {
	return &modelPack{id: "test-pack", version: "test", files: []*modelFile{{
		name: "model.gguf", size: int64(len(modelBytes)), sha256: fmt.Sprintf("%x", sha256.Sum256([]byte(modelBytes))),
		modelscope: ms, huggingface: hf,
	}}}
}

func TestModelMirrorDualSource(t *testing.T) {
	for _, tc := range []struct {
		name, first, second, contentRange, wantError, existing string
	}{
		{"prefer primary", modelBytes, "", "", "", ""},
		{"primary unavailable", "", modelBytes, "", "", ""},
		{"resume from fallback", "0123", "456789", "bytes 4-9/10", "", ""},
		{"fallback ignores range", "0123", modelBytes, "", "", ""},
		{"retry corrupt primary", "XXXXXXXXXX", modelBytes, "", "", ""},
		{"bad range", "0123", "456789", "bytes 3-8/10", "model_invalid_range", ""},
		{"corrupt resumed bytes", "0123", "XXXXXX", "bytes 4-9/10", "model_checksum_mismatch", ""},
		{"too many bytes", "too many bytes", "too many bytes", "", "model_size_mismatch", ""},
		{"valid complete part", "", "", "", "", modelBytes},
		{"corrupt complete part", modelBytes, "", "", "", "XXXXXXXXXX"},
		{"oversized part", modelBytes, "", "", "", "01234567890"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			media, err := os.OpenRoot(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			defer media.Close()
			var primary, fallback atomic.Int32
			first := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				primary.Add(1)
				if r.Header.Get("Range") != "" {
					t.Error("unexpected initial range")
				}
				if tc.first == "" {
					w.WriteHeader(503)
					return
				}
				_, _ = w.Write([]byte(tc.first))
			}))
			defer first.Close()
			second := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				fallback.Add(1)
				want := ""
				if len(tc.first) > 0 && len(tc.first) < len(modelBytes) {
					want = fmt.Sprintf("bytes=%d-", len(tc.first))
				}
				if got := r.Header.Get("Range"); got != want {
					t.Errorf("fallback Range = %q, want %q", got, want)
				}
				if tc.contentRange != "" {
					w.Header().Set("Content-Range", tc.contentRange)
					w.WriteHeader(206)
				}
				_, _ = w.Write([]byte(tc.second))
			}))
			defer second.Close()
			p := syntheticModel(first.URL, second.URL)
			s := &server{media: media, podcastHTTP: first.Client(), modelMirror: onDeviceModels()}
			name := p.dir() + "/" + p.files[0].name
			if tc.existing != "" {
				if err := media.MkdirAll(p.dir(), 0700); err != nil {
					t.Fatal(err)
				}
				if err := media.WriteFile(name+".part", []byte(tc.existing), 0600); err != nil {
					t.Fatal(err)
				}
			}
			if code := s.prefetchModelPack(t.Context(), p); code != tc.wantError {
				t.Fatalf("prefetch = %q, want %q", code, tc.wantError)
			}
			data, err := media.ReadFile(name)
			if tc.wantError != "" {
				if !os.IsNotExist(err) {
					t.Fatalf("invalid bytes published: %q, %v", data, err)
				}
			} else {
				if err != nil || string(data) != modelBytes {
					t.Fatalf("published %q, %v", data, err)
				}
				if _, err = media.Stat(name + ".part"); !os.IsNotExist(err) {
					t.Fatal("part left after publication")
				}
				if code := s.prefetchModelPack(t.Context(), p); code != "" {
					t.Fatal(code)
				}
			}
			wantPrimary := int32(1)
			if tc.existing == modelBytes {
				wantPrimary = 0
			}
			if primary.Load() != wantPrimary || (tc.second == "" && fallback.Load() != 0) || (tc.second != "" && fallback.Load() != 1) {
				t.Fatalf("unexpected requests %d / %d", primary.Load(), fallback.Load())
			}
		})
	}
}

const (
	modelManage = "/api/v1/manage/on-device-models/test-pack"
	modelURL    = modelAPI + "/test-pack/files/model.gguf"
)

type mirrorCall func(actor, method, path, byteRange string, status int, headers ...string) *httptest.ResponseRecorder

func mirrorServer(t *testing.T) (*server, mirrorCall) {
	s, mux := readerTestServer(t)
	s.registerModelMirror(mux)
	call := func(actor, method, path, byteRange string, status int, headers ...string) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, nil)
		r.Header.Set("X-Wildstring-Client", "android")
		if actor != "" {
			r.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
		}
		if byteRange != "" {
			r.Header.Set("Range", byteRange)
		}
		for i := 0; i < len(headers); i += 2 {
			r.Header.Set(headers[i], headers[i+1])
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s %s: expected %d, got %d %s", actor, method, path, status, w.Code, w.Body)
		}
		return w
	}
	return s, call
}

func TestModelMirrorAPI(t *testing.T) {
	s, call := mirrorServer(t)
	call("", "GET", modelAPI, "", 401)
	manifest := call("listener", "GET", modelAPI, "", 200)
	var listing struct {
		Packs []struct {
			ID                       string `json:"pack_id"`
			Version, Source, License string
			Files                    []object `json:"files"`
		} `json:"packs"`
		Attribution object `json:"attribution"`
	}
	if err := json.Unmarshal(manifest.Body.Bytes(), &listing); err != nil {
		t.Fatal(err)
	}
	if listing.Attribution["project"] != "kyoro1123/baybook" || listing.Attribution["license"] != "GPL-3.0" ||
		len(listing.Packs) != 2 || listing.Packs[0].ID != "zonos3-mini" || listing.Packs[1].ID != "hy-mt3-1.8b-q4_k_m" {
		t.Fatal(manifest.Body)
	}
	sizes := map[string]float64{"backbone-ptq.gguf": 663150624, "zac-keep2.gguf": 452325440, "Hy-MT3-1.8B-Q4_K_M.gguf": 1348432160}
	for i, pack := range listing.Packs {
		rev := []string{"8843977b1f3340c2bd8d7082692809ad5189e33c", "02969629feae5b30a9c084179517a5de188f8862"}[i]
		source := []string{"Zyphra/ZONOS3-Mini", "tencent/Hy-MT3-1.8B-GGUF"}[i]
		ms := []string{"Zyphra/ZONOS3-Mini/resolve/f2777cbb7080fccecd0dc9a926e690a4003f814e", "Tencent-Hunyuan/Hy-MT3-1.8B-GGUF/resolve/ba88b1a5e7d2a60343dae8fd5842819ed039278a"}[i]
		if pack.Version != rev || pack.Source != source || pack.License != "Apache-2.0" {
			t.Fatal(pack)
		}
		for _, file := range pack.Files {
			name := file["filename"].(string)
			if file["server_cached"] != false || file["size_bytes"] != float64(0) || file["expected_size_bytes"] != sizes[name] ||
				len(file["sha256"].(string)) != 64 || file["lan_url"] != modelAPI+"/"+pack.ID+"/files/"+name ||
				!strings.HasPrefix(file["modelscope_url"].(string), "https://modelscope.cn/models/"+ms+"/") ||
				!strings.HasPrefix(file["huggingface_url"].(string), "https://huggingface.co/"+source+"/resolve/"+rev+"/") {
				t.Fatal(file)
			}
			delete(sizes, name)
		}
	}
	if len(sizes) != 0 {
		t.Fatal("missing files", sizes)
	}

	// Only synthetic sources are installed before issuing any writes.
	var requests atomic.Int32
	gate := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		<-gate
		_, _ = w.Write([]byte(modelBytes))
	}))
	defer upstream.Close()
	release := sync.OnceFunc(func() { close(gate) })
	defer release()
	p := syntheticModel(upstream.URL, upstream.URL)
	s.modelMirror.packs, s.podcastHTTP = []*modelPack{p}, upstream.Client()
	const manage, file = modelManage, modelURL
	// Pause verification after download to check access and deletion through
	// the real protected HTTP routes, including session lookup.
	started, verified := make(chan struct{}), make(chan struct{})
	finish := sync.OnceFunc(func() { close(verified) })
	defer finish()
	digest := s.modelMirror.digest
	s.modelMirror.digest = func(r io.Reader) (string, error) {
		close(started)
		<-verified
		return digest(r)
	}
	call("", "GET", file, "", 401)
	for _, method := range []string{"GET", "DELETE", "POST"} {
		path := manage
		if method == "POST" {
			path += "/prefetch"
		}
		call("", method, path, "", 401)
		call("listener", method, path, "", 403)
	}
	for _, path := range []string{
		modelAPI + "/%2e%2e/files/model.gguf", modelAPI + "/test-pack/files/..%2fsecret",
		modelAPI + "/test-pack/files/%2Fetc%2Fpasswd", file + ".part", file + "%5c..",
	} {
		call("listener", "GET", path, "", 404)
	}
	call("owner", "HEAD", manage, "", 200, "X-Wildstring-Client", "")
	if status := s.modelStatus(p); status.Status != "idle" {
		t.Fatalf("status probe started work: %+v", status)
	}
	call("owner", "DELETE", manage, "", 403, "X-Wildstring-Client", "")
	call("owner", "POST", manage+"/prefetch", "", 403, "X-Wildstring-Client", "")
	call("owner", "DELETE", "/api/v1/manage/on-device-models/%2e%2e", "", 404)
	call("owner", "POST", manage+"/prefetch", "", 202)
	call("owner", "POST", manage+"/prefetch", "", 202)
	call("owner", "DELETE", manage, "", 409)
	if w := call("listener", "GET", file, "", 404); !strings.Contains(w.Body.String(), "model_not_cached_on_server") {
		t.Fatal(w.Body)
	}
	if w := call("owner", "GET", manage, "", 200); !strings.Contains(w.Body.String(), `"status":"downloading"`) {
		t.Fatal(w.Body)
	}
	release()
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("prefetch never started verification")
	}
	timeout := time.AfterFunc(2*time.Second, finish)
	defer timeout.Stop()
	for _, path := range []string{modelAPI, manage} {
		start := time.Now()
		w := call("owner", "GET", path, "", 200)
		t.Logf("authenticated GET %s during verification: %s", path, time.Since(start))
		if path == manage && !strings.Contains(w.Body.String(), `"status":"verifying"`) {
			t.Fatal(w.Body)
		}
	}
	if w := call("owner", "POST", manage+"/prefetch", "", 202); !strings.Contains(w.Body.String(), `"status":"verifying"`) {
		t.Fatal(w.Body)
	}
	call("owner", "DELETE", manage, "", 409)
	call("listener", "HEAD", file, "", 404)
	finish()
	s.bgWG.Wait()
	s.modelMirror.digest = digest
	if w := call("owner", "GET", manage, "", 200); !strings.Contains(w.Body.String(), `"status":"ready"`) || requests.Load() != 1 {
		t.Fatalf("status %s requests %d", w.Body, requests.Load())
	}
	if w := call("owner", "POST", manage+"/prefetch", "", 202); !strings.Contains(w.Body.String(), `"status":"ready"`) {
		t.Fatal(w.Body)
	}
	if w := call("listener", "GET", modelAPI, "", 200); !strings.Contains(w.Body.String(), `"server_cached":true`) || !strings.Contains(w.Body.String(), `"size_bytes":10`) {
		t.Fatal(w.Body)
	}
	w := call("listener", "GET", file, "bytes=2-6", 206)
	if w.Body.String() != "23456" || w.Header().Get("Content-Range") != "bytes 2-6/10" || w.Header().Get("ETag") != `"`+p.files[0].sha256+`"` {
		t.Fatal(w.Header(), w.Body)
	}
	tag := w.Header().Get("ETag")
	head := call("listener", "HEAD", file, "", 200)
	if head.Header().Get("ETag") != tag || head.Header().Get("Content-Length") != "10" || head.Body.Len() != 0 {
		t.Fatal(head.Header(), head.Body)
	}
	call("listener", "GET", file, "", 304, "If-None-Match", tag)
	call("listener", "GET", file, "bytes=4-", 206, "If-Range", tag)
	if body := call("listener", "GET", file, "bytes=4-", 200, "If-Range", `"stale"`).Body.String(); body != modelBytes {
		t.Fatal(body)
	}
	call("listener", "GET", file, "bytes=10-", 416)
	name := p.dir() + "/model.gguf"
	if err := s.media.Remove(name); err != nil {
		t.Fatal(err)
	}
	call("owner", "POST", manage+"/prefetch", "", 202)
	s.bgWG.Wait()
	if status := s.modelStatus(p); status.Status != "ready" || requests.Load() != 2 {
		t.Fatal("missing file not refetched", status, requests.Load())
	}
	if err := s.media.WriteFile(name+".part", []byte("012345678X"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.media.Rename(name+".part", name); err != nil {
		t.Fatal(err)
	}
	call("listener", "GET", file, "bytes=0-1", 404)
	s.bgWG.Wait()
	if w := call("owner", "GET", manage, "", 200); !strings.Contains(w.Body.String(), "model_checksum_mismatch") {
		t.Fatal(w.Body)
	}
	if _, err := s.media.Stat(name + ".verified"); !os.IsNotExist(err) {
		t.Fatalf("stale sidecar: %v", err)
	}
	call("listener", "HEAD", file, "", 404)
	call("owner", "DELETE", manage, "", 204)
	if _, err := s.media.Stat(p.dir()); !os.IsNotExist(err) {
		t.Fatalf("cache not deleted: %v", err)
	}
}

// A stopped reader must not keep either handler waiting on the pack lock.
// Measure handlers without PostgreSQL scheduling or a network round trip.
func TestModelMirrorSlowVerification(t *testing.T) {
	media, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer media.Close()
	p := syntheticModel("", "")
	s := &server{media: media, modelMirror: onDeviceModels()}
	s.modelMirror.packs = []*modelPack{p}
	defer s.startBackground()()
	if err := media.MkdirAll(p.dir(), 0700); err != nil {
		t.Fatal(err)
	}
	name := "cache/model-mirror/test-pack/test/model.gguf"
	if err := media.WriteFile(name, []byte(modelBytes), 0600); err != nil {
		t.Fatal(err)
	}

	started, gate := make(chan struct{}), make(chan struct{})
	release := sync.OnceFunc(func() { close(gate) })
	defer release()
	digest := s.modelMirror.digest
	s.modelMirror.digest = func(r io.Reader) (string, error) {
		close(started)
		<-gate
		return digest(r)
	}
	s.spawn(s.verifyModelMirror)
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("background verification never started")
	}
	timeout := time.AfterFunc(time.Second, release)
	defer timeout.Stop()
	for _, tc := range []struct {
		path    string
		handler actorHandler
		want    string
	}{
		{modelAPI, s.listModelPacks, `"server_cached":false`},
		{modelManage, s.manageModelPack, `"status":"verifying"`},
	} {
		r := httptest.NewRequest("GET", tc.path, nil)
		r.SetPathValue("pack_id", p.id)
		w := httptest.NewRecorder()
		start := time.Now()
		err := tc.handler(w, r, user{Profile: "owner"})
		elapsed := time.Since(start)
		t.Logf("GET %s during verification: %s", tc.path, elapsed)
		if err != nil || w.Code != 200 || !strings.Contains(w.Body.String(), tc.want) || elapsed >= 10*time.Millisecond {
			t.Fatalf("blocked or incorrect response: %v %s", err, w.Body)
		}
	}
	post := httptest.NewRequest("POST", modelManage+"/prefetch", nil)
	post.SetPathValue("pack_id", p.id)
	if err := s.manageModelPack(httptest.NewRecorder(), post, user{Profile: "owner"}); err != failure(409, "model_prefetch_in_progress") {
		t.Fatalf("prefetch during independent verification: %v", err)
	}
	release()
	s.bgWG.Wait()
	if status := s.modelStatus(p); status.Status != "ready" {
		t.Fatal(status)
	}
	marker := name + ".verified"
	data, err := media.ReadFile(marker)
	var saved modelStamp
	if err != nil || json.Unmarshal(data, &saved) != nil || saved != p.files[0].checked || saved.SHA256 != p.files[0].sha256 || saved.Size != 10 || saved.Inode == 0 || saved.MTime == 0 {
		t.Fatalf("bad sidecar %s: %v", data, err)
	}
	// Rebuild all in-memory state, keeping just the media volume.
	reads := 0
	s.modelMirror.digest = func(r io.Reader) (string, error) {
		reads++
		return digest(r)
	}
	restart := func(want string, wantReads int) {
		t.Helper()
		p = syntheticModel("", "")
		s.modelMirror.packs = []*modelPack{p}
		s.spawn(s.verifyModelMirror)
		s.bgWG.Wait()
		if status := s.modelStatus(p); status.Status != want || reads != wantReads {
			t.Fatalf("status %+v, digest reads %d", status, reads)
		}
	}
	restart("ready", 0)
	if err := media.WriteFile(marker, []byte(`{"sha256":"bad"}`), 0600); err != nil {
		t.Fatal(err)
	}
	restart("ready", 1)
	if err := media.Remove(name); err != nil {
		t.Fatal(err)
	}
	restart("idle", 1)
	if _, err := media.Stat(marker); !os.IsNotExist(err) {
		t.Fatal("orphaned marker", err)
	}
	if err := media.WriteFile(name, []byte(modelBytes), 0600); err != nil {
		t.Fatal(err)
	}
	restart("ready", 2)
	if err := media.WriteFile(name, []byte("012345678X"), 0600); err != nil {
		t.Fatal(err)
	}
	later := time.Unix(1700000000, 0)
	if err := media.Chtimes(name, later, later); err != nil {
		t.Fatal(err)
	}
	restart("failed", 3)
	if _, err := media.Stat(marker); !os.IsNotExist(err) {
		t.Fatal("stale marker", err)
	}
	if got := s.modelStatus(p); got.Error != "model_checksum_mismatch" || got.Downloaded != 0 {
		t.Fatal(got)
	}
}

func TestModelMirrorSpaceAndResume(t *testing.T) {
	s, call := mirrorServer(t)
	var requests atomic.Int32
	source := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("Range") != "bytes=4-" {
			t.Error("missing resume range")
		}
		w.Header().Set("Content-Range", "bytes 4-9/10")
		w.WriteHeader(206)
		_, _ = io.WriteString(w, modelBytes[4:])
	}))
	defer source.Close()
	p := syntheticModel(source.URL, source.URL)
	s.modelMirror.packs = []*modelPack{p}
	s.podcastHTTP = source.Client()
	part := p.dir() + "/model.gguf.part"
	var available uint64 = (512 << 20) + 9
	s.modelMirror.freeBytes = func(path string) (uint64, error) {
		if path != s.media.Name() {
			t.Fatal(path)
		}
		return available, nil
	}
	const post = modelManage + "/prefetch"
	reject := func() {
		t.Helper()
		if w := call("owner", "POST", post, "", 507); !strings.Contains(w.Body.String(), "model_storage_error") {
			t.Fatal(w.Body)
		}
		if w := call("owner", "GET", modelManage, "", 200); !strings.Contains(w.Body.String(), `"status":"failed"`) || !strings.Contains(w.Body.String(), "model_storage_error") {
			t.Fatal(w.Body)
		}
		if requests.Load() != 0 {
			t.Fatal("contacted upstream on low disk")
		}
	}
	reject()
	if _, err := s.media.Stat(part); !os.IsNotExist(err) {
		t.Fatal("new part created", err)
	}
	if err := s.media.MkdirAll(p.dir(), 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile(part, []byte(modelBytes[:4]), 0600); err != nil {
		t.Fatal(err)
	}
	available = (512 << 20) + 5
	reject()
	if data, err := s.media.ReadFile(part); err != nil || string(data) != modelBytes[:4] {
		t.Fatal("resume lost", err)
	}
	available++
	call("owner", "POST", post, "", 202)
	s.bgWG.Wait()
	if got := s.modelStatus(p); got.Status != "ready" || requests.Load() != 1 {
		t.Fatal(got, requests.Load())
	}
	if _, err := s.media.Stat(p.dir() + "/model.gguf.verified"); err != nil {
		t.Fatal(err)
	}
	call("owner", "DELETE", modelManage, "", 204)
	if _, err := s.media.Stat(modelCache + p.id); !os.IsNotExist(err) {
		t.Fatal("stale version or sidecar", err)
	}
}
