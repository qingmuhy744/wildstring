package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sync"
	"syscall"
	"time"
)

type modelMirror struct {
	packs     []*modelPack
	freeBytes func(string) (uint64, error)
	digest    func(io.Reader) (string, error)
}

type modelPack struct {
	id, version, source string
	files               []*modelFile

	mu       sync.Mutex
	activity string
	failure  string
}

type modelFile struct {
	name, sha256, modelscope, huggingface string
	size                                  int64

	// Protected by the pack mutex. Remember failed checks too, so polling
	// cannot repeatedly hash the same corrupt file.
	checked modelStamp
	valid   bool
}

// Pin each host's own revision. Both repositories must serve the same bytes.
func onDeviceModels() modelMirror {
	const (
		voiceRev       = "8843977b1f3340c2bd8d7082692809ad5189e33c"
		voiceHF        = "https://huggingface.co/Zyphra/ZONOS3-Mini/resolve/" + voiceRev + "/gguf/"
		voiceMS        = "https://modelscope.cn/models/Zyphra/ZONOS3-Mini/resolve/f2777cbb7080fccecd0dc9a926e690a4003f814e/gguf/"
		translationRev = "02969629feae5b30a9c084179517a5de188f8862"
		translationHF  = "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/" + translationRev + "/"
		translationMS  = "https://modelscope.cn/models/Tencent-Hunyuan/Hy-MT3-1.8B-GGUF/resolve/ba88b1a5e7d2a60343dae8fd5842819ed039278a/"
	)
	return modelMirror{
		freeBytes: func(path string) (uint64, error) {
			var stat syscall.Statfs_t
			err := syscall.Statfs(path, &stat)
			return stat.Bavail * uint64(stat.Bsize), err
		},
		digest: func(r io.Reader) (string, error) {
			h := sha256.New()
			_, err := io.Copy(h, r)
			return hex.EncodeToString(h.Sum(nil)), err
		},
		packs: []*modelPack{
			{id: "zonos3-mini", version: voiceRev, source: "Zyphra/ZONOS3-Mini", files: []*modelFile{
				{name: "backbone-ptq.gguf", size: 663_150_624, sha256: "66fceb6d73a8c30bde80249e4112bb308380ab7f3384fa11c8e4048115e4ceec",
					modelscope: voiceMS + "backbone-ptq.gguf", huggingface: voiceHF + "backbone-ptq.gguf"},
				{name: "zac-keep2.gguf", size: 452_325_440, sha256: "834e5b70b88294afc3c702a478487e0664dcc6b574c16fc6167d72444aabeafd",
					modelscope: voiceMS + "zac-keep2.gguf", huggingface: voiceHF + "zac-keep2.gguf"},
			}},
			{id: "hy-mt3-1.8b-q4_k_m", version: translationRev, source: "tencent/Hy-MT3-1.8B-GGUF", files: []*modelFile{
				{name: "Hy-MT3-1.8B-Q4_K_M.gguf", size: 1_348_432_160, sha256: "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942",
					modelscope: translationMS + "Hy-MT3-1.8B-Q4_K_M.gguf", huggingface: translationHF + "Hy-MT3-1.8B-Q4_K_M.gguf"},
			}},
		},
	}
}

const modelAPI = "/api/v1/models/on-device"

func (s *server) registerModelMirror(mux *http.ServeMux) {
	if s.modelMirror.packs == nil {
		s.modelMirror = onDeviceModels()
	}
	mux.HandleFunc("GET "+modelAPI, s.protected(s.listModelPacks))
	mux.HandleFunc("GET "+modelAPI+"/{pack_id}/files/{filename}", s.protected(s.readModelFile))
	const manage = "/api/v1/manage/on-device-models/{pack_id}"
	mux.HandleFunc("GET "+manage, s.protected(s.manageModelPack))
	mux.HandleFunc("POST "+manage+"/prefetch", s.protected(s.manageModelPack))
	mux.HandleFunc("DELETE "+manage, s.protected(s.manageModelPack))
}

func (m modelMirror) pack(id string) *modelPack {
	for _, pack := range m.packs {
		if pack.id == id {
			return pack
		}
	}
	return nil
}

func (p *modelPack) dir() string { return modelCache + p.id + "/" + p.version }

const modelCache = "cache/model-mirror/"
const modelReserve = 512 << 20

type modelStamp struct {
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
	MTime  int64  `json:"mtime"`
	Inode  uint64 `json:"inode"`
}

func (f *modelFile) stamp(info os.FileInfo) modelStamp {
	if info == nil || !info.Mode().IsRegular() {
		return modelStamp{}
	}
	return modelStamp{f.sha256, info.Size(), info.ModTime().UnixNano(), info.Sys().(*syscall.Stat_t).Ino}
}

type modelStatus struct {
	PackID     string `json:"pack_id"`
	Status     string `json:"status"`
	Downloaded int64  `json:"downloaded_bytes"`
	Expected   int64  `json:"expected_size_bytes"`
	Error      string `json:"error,omitempty"`
	cached     map[*modelFile]modelStamp
}

// Called under p.mu. Only inspect metadata here, even on the first request
// after an external replacement. The background job owns all content reads.
func (s *server) modelStatusLocked(p *modelPack) modelStatus {
	result := modelStatus{PackID: p.id, cached: make(map[*modelFile]modelStamp)}
	changed := false
	for _, f := range p.files {
		result.Expected += f.size
		name := p.dir() + "/" + f.name
		info, err := s.media.Lstat(name)
		stamp := f.stamp(info)
		if f.checked != (modelStamp{}) && errors.Is(err, os.ErrNotExist) {
			// A missing file has nothing to hash. A prefetch can proceed immediately.
			f.checked, f.valid = modelStamp{}, false
			_ = s.media.Remove(name + ".verified")
		}
		if stamp != f.checked {
			changed = true
		} else if f.valid {
			result.cached[f] = stamp
			result.Downloaded += f.size
			continue
		}
		if part, err := s.media.Lstat(name + ".part"); err == nil && part.Mode().IsRegular() && part.Size() <= f.size {
			result.Downloaded += part.Size()
		}
	}
	if changed && p.activity == "" {
		s.startModelVerificationLocked(p)
	}
	switch {
	case p.activity == "checking":
		// Standalone checks have no pending download to join.
		result.Status = "verifying"
	case p.activity != "":
		result.Status = p.activity
	case p.failure != "":
		result.Status, result.Error = "failed", p.failure
	case len(result.cached) == len(p.files):
		result.Status = "ready"
	case result.Downloaded > 0:
		result.Status = "partial"
	default:
		result.Status = "idle"
	}
	return result
}

func (p *modelPack) setActivity(activity, code string) {
	p.mu.Lock()
	p.activity, p.failure = activity, code
	p.mu.Unlock()
}

func (s *server) modelStatus(p *modelPack) modelStatus {
	p.mu.Lock()
	defer p.mu.Unlock()
	return s.modelStatusLocked(p)
}

func (s *server) verifyModelMirror(ctx context.Context) {
	for _, p := range s.modelMirror.packs {
		if ctx.Err() != nil {
			return
		}
		p.mu.Lock()
		if p.activity == "" {
			// Also inspect missing files, which may have orphaned sidecars.
			s.startModelVerificationLocked(p)
		}
		p.mu.Unlock()
	}
}

func (s *server) startModelVerificationLocked(p *modelPack) {
	p.activity, p.failure = "checking", ""
	s.spawn(func(ctx context.Context) {
		var code string
		for _, f := range p.files {
			if failure := s.verifyModelFile(ctx, p, f, false); failure != "" {
				code = failure
			}
		}
		p.setActivity("", code)
	})
}

func (s *server) listModelPacks(w http.ResponseWriter, _ *http.Request, _ user) error {
	var packs []object
	for _, p := range s.modelMirror.packs {
		status := s.modelStatus(p)
		var files []object
		for _, f := range p.files {
			stamp, cached := status.cached[f]
			files = append(files, object{
				"filename": f.name, "server_cached": cached, "size_bytes": stamp.Size,
				"sha256": f.sha256, "expected_size_bytes": f.size,
				"lan_url":        modelAPI + "/" + p.id + "/files/" + f.name,
				"modelscope_url": f.modelscope, "huggingface_url": f.huggingface,
			})
		}
		packs = append(packs, object{"pack_id": p.id, "version": p.version, "source": p.source, "license": "Apache-2.0", "files": files})
	}
	writeJSON(w, 200, object{"packs": packs, "attribution": object{
		"project": "kyoro1123/baybook", "license": "GPL-3.0", "url": "https://github.com/kyoro1123/baybook",
	}})
	return nil
}

func (s *server) readModelFile(w http.ResponseWriter, r *http.Request, _ user) error {
	p := s.modelMirror.pack(r.PathValue("pack_id"))
	if p == nil {
		return failure(404, "model_pack_not_found")
	}
	for _, f := range p.files {
		if f.name != r.PathValue("filename") {
			continue
		}
		name := p.dir() + "/" + f.name
		stamp, cached := s.modelStatus(p).cached[f]
		if !cached {
			return failure(404, "model_not_cached_on_server")
		}
		in, err := s.media.Open(name)
		if err != nil {
			return failure(404, "model_not_cached_on_server")
		}
		defer in.Close()
		info, err := in.Stat()
		if err != nil || f.stamp(info) != stamp {
			return failure(404, "model_not_cached_on_server")
		}
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("ETag", `"`+f.sha256+`"`)
		http.ServeContent(w, r, f.name, info.ModTime(), in)
		return nil
	}
	return failure(404, "model_file_not_found")
}

func (s *server) manageModelPack(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	p := s.modelMirror.pack(r.PathValue("pack_id"))
	if p == nil {
		return failure(404, "model_pack_not_found")
	}
	if r.Method == http.MethodGet || r.Method == http.MethodHead {
		writeJSON(w, 200, s.modelStatus(p))
		return nil
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if r.Method == http.MethodDelete {
		if p.activity != "" {
			return failure(409, "model_prefetch_in_progress")
		}
		if err := s.media.RemoveAll(modelCache + p.id); err != nil {
			return failure(500, "model_storage_error")
		}
		for _, f := range p.files {
			f.checked, f.valid = modelStamp{}, false
		}
		p.failure = ""
		w.WriteHeader(http.StatusNoContent)
		return nil
	}
	status := s.modelStatusLocked(p)
	if p.activity == "checking" {
		return failure(409, "model_prefetch_in_progress")
	}
	if p.activity == "" && status.Status != "ready" {
		free, err := s.modelMirror.freeBytes(s.media.Name())
		if err != nil || free < uint64(status.Expected-status.Downloaded)+modelReserve {
			p.failure = "model_storage_error"
			return failure(507, p.failure)
		}
		p.activity, p.failure = "downloading", ""
		status.Status = p.activity
		s.spawn(func(ctx context.Context) {
			p.setActivity("", s.prefetchModelPack(ctx, p))
		})
	}
	writeJSON(w, 202, object{"pack_id": p.id, "status": status.Status})
	return nil
}

func (s *server) prefetchModelPack(ctx context.Context, p *modelPack) string {
	if err := s.media.MkdirAll(p.dir(), 0700); err != nil {
		return "model_storage_error"
	}
	client := *s.podcastHTTP
	client.Timeout = 2 * time.Hour
	for _, f := range p.files {
		if _, ok := s.modelStatus(p).cached[f]; ok {
			continue
		}
		part := p.dir() + "/" + f.name + ".part"
		sources := []string{f.modelscope, f.huggingface}
		for len(sources) > 0 {
			var offset int64
			if info, err := s.media.Lstat(part); err == nil {
				if !info.Mode().IsRegular() {
					return "model_storage_error"
				}
				offset = info.Size()
			} else if !errors.Is(err, os.ErrNotExist) {
				return "model_storage_error"
			}
			// A complete part may have survived shutdown before its rename.
			// Verify it without spending either upstream attempt.
			var code string
			if offset < f.size {
				p.setActivity("downloading", "")
				code = f.fetch(ctx, &client, s.media, part, sources[0], offset)
				sources = sources[1:]
			}
			if code == "" {
				p.setActivity("verifying", "")
				code = s.verifyModelFile(ctx, p, f, true)
			}
			if code == "" {
				break
			}
			if code == "model_storage_error" || ctx.Err() != nil || len(sources) == 0 {
				return code
			}
		}
	}
	return ""
}

// Stream the complete file, including any resumed prefix. No pack lock is
// held during hashing. Only an unchanged published file can reuse a sidecar.
func (s *server) checkModelBytes(ctx context.Context, f *modelFile, name, path string, stamp modelStamp) string {
	if stamp.Size != f.size {
		return "model_size_mismatch"
	}
	marker := name + ".verified"
	record, _ := json.Marshal(stamp)
	if path == name {
		if sidecar, err := s.media.Open(marker); err == nil {
			saved, err := io.ReadAll(io.LimitReader(sidecar, int64(len(record)+1)))
			sidecar.Close()
			if err == nil && bytes.Equal(saved, record) {
				return ""
			}
		}
	}
	_ = s.media.Remove(marker)
	in, err := s.media.Open(path)
	if err != nil {
		return "model_storage_error"
	}
	digest, err := s.modelMirror.digest(ebookReader{ctx, in})
	in.Close()
	current, _ := s.media.Lstat(path)
	if err != nil || f.stamp(current) != stamp {
		return "model_storage_error"
	}
	if digest != f.sha256 {
		return "model_checksum_mismatch"
	}
	if path != name && s.media.Rename(path, name) != nil {
		return "model_storage_error"
	}
	if s.media.WriteFile(marker, record, 0600) != nil {
		return "model_storage_error"
	}
	return ""
}

func (s *server) verifyModelFile(ctx context.Context, p *modelPack, f *modelFile, part bool) string {
	name := p.dir() + "/" + f.name
	path := name
	if part {
		path += ".part"
	}
	info, err := s.media.Lstat(path)
	stamp := f.stamp(info)
	var code string
	switch {
	case !part && errors.Is(err, os.ErrNotExist):
		_ = s.media.Remove(name + ".verified")
	case err != nil || !info.Mode().IsRegular():
		code = "model_storage_error"
	default:
		code = s.checkModelBytes(ctx, f, name, path, stamp)
	}
	if code != "" {
		_ = s.media.Remove(name + ".verified")
		if part {
			if code != "model_storage_error" && s.media.Remove(path) != nil {
				return "model_storage_error"
			}
			return code
		}
	}
	p.mu.Lock()
	f.checked, f.valid = stamp, code == "" && info != nil
	p.mu.Unlock()
	return code
}

func (f *modelFile) fetch(ctx context.Context, client *http.Client, media *os.Root, part, source string, offset int64) string {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, source, nil)
	if err != nil {
		return "model_source_unavailable"
	}
	req.Header.Set("Accept-Encoding", "identity")
	if offset > 0 {
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-", offset))
	}
	resp, err := client.Do(req)
	if err != nil {
		return "model_source_unavailable"
	}
	defer resp.Body.Close()
	flags := os.O_CREATE | os.O_WRONLY
	switch resp.StatusCode {
	case http.StatusOK:
		offset = 0
		flags |= os.O_TRUNC
	case http.StatusPartialContent:
		if offset == 0 || resp.Header.Get("Content-Range") != fmt.Sprintf("bytes %d-%d/%d", offset, f.size-1, f.size) {
			return "model_invalid_range"
		}
		flags |= os.O_APPEND
	default:
		return "model_source_unavailable"
	}
	out, err := media.OpenFile(part, flags, 0600)
	if err != nil {
		return "model_storage_error"
	}
	remaining := f.size - offset
	n, err := io.Copy(out, io.LimitReader(resp.Body, remaining+1))
	var diskErr *os.PathError
	if out.Close() != nil || errors.As(err, &diskErr) {
		return "model_storage_error"
	}
	if n > remaining {
		_ = media.Remove(part)
		return "model_size_mismatch"
	}
	if err != nil || n < remaining {
		return "model_download_incomplete"
	}
	return ""
}
