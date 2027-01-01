package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/jpeg"
	_ "image/png"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	xdraw "golang.org/x/image/draw"
	_ "golang.org/x/image/webp"
)

type sourceType struct {
	media, codec string
	lossless     bool
}

var transcodeSlots = make(chan struct{}, 2)

var mediaTypes = map[string]sourceType{
	"mp3":  {"audio/mpeg", "mp3", false},
	"flac": {"audio/flac", "flac", true},
	"m4a":  {"audio/mp4", "aac", false},
	"ogg":  {"audio/ogg", "vorbis", false},
	"opus": {"audio/ogg", "opus", false},
	"wav":  {"audio/wav", "pcm", true},
}

// playbackPlan probes the opened file so M4A/ALAC is distinguished from AAC.
func playbackPlan(r *http.Request, t trackRecord, f *os.File) (object, error) {
	q := r.URL.Query()
	start := 0
	if q.Has("start_ms") {
		var err error
		start, err = strconv.Atoi(q.Get("start_ms"))
		if err != nil || start < 0 || start > 86_400_000 {
			return nil, failure(422, "invalid_transcoding_parameters")
		}
	}
	format, rate := q.Get("format"), q.Get("bitrate_kbps")
	if (format == "" && (rate != "" || start != 0)) || (format != "" && format != "aac") || (format == "aac" && rate == "") {
		return nil, failure(422, "invalid_transcoding_parameters")
	}
	var requested any
	kbps := 0
	if format == "aac" {
		var err error
		kbps, err = strconv.Atoi(rate)
		if err != nil || (kbps != 128 && kbps != 192 && kbps != 256 && kbps != 320) {
			return nil, failure(422, "invalid_transcoding_parameters")
		}
		requested = kbps
	}
	var metadata struct {
		SampleRate *int   `json:"sample_rate"`
		Channels   *int   `json:"channels"`
		Bitrate    *int   `json:"bitrate_kbps"`
		Codec      string `json:"codec"`
	}
	if err := json.Unmarshal(t.Metadata, &metadata); err != nil {
		return nil, err
	}
	kind := mediaTypes[t.Format]
	if metadata.Codec != "" {
		kind.codec = metadata.Codec
		kind.lossless = metadata.Codec == "flac" || metadata.Codec == "alac" || strings.HasPrefix(metadata.Codec, "pcm_")
	}
	if format == "aac" && f != nil {
		ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=codec_name,channels,sample_rate", "-of", "json", "/dev/fd/3")
		cmd.ExtraFiles = []*os.File{f}
		output, err := cmd.Output()
		if err != nil {
			return nil, failure(503, "audio_probe_failed")
		}
		var probe struct {
			Streams []struct {
				Codec      string `json:"codec_name"`
				Channels   int    `json:"channels"`
				SampleRate string `json:"sample_rate"`
			} `json:"streams"`
		}
		if json.Unmarshal(output, &probe) != nil || len(probe.Streams) == 0 || probe.Streams[0].Channels < 1 {
			return nil, failure(503, "audio_probe_failed")
		}
		stream := probe.Streams[0]
		kind.codec = stream.Codec
		kind.lossless = stream.Codec == "flac" || stream.Codec == "alac" || strings.HasPrefix(stream.Codec, "pcm_")
		metadata.Channels = &stream.Channels
		if n, err := strconv.Atoi(stream.SampleRate); err == nil {
			metadata.SampleRate = &n
		}
		if _, err := f.Seek(0, io.SeekStart); err != nil {
			return nil, err
		}
	}
	var bitDepth any
	if f != nil && (t.Format == "flac" || t.Format == "wav") {
		if st, err := f.Stat(); err == nil {
			if native, err := probeAudioNative(f, st.Size(), t.Format); err == nil && native.BitDepth > 0 {
				bitDepth = native.BitDepth
			}
		}
		_, _ = f.Seek(0, io.SeekStart)
	}
	source := object{"codec": kind.codec, "lossless": kind.lossless, "container": t.Format, "duration_ms": t.Duration, "bitrate_kbps": metadata.Bitrate, "sample_rate": metadata.SampleRate, "channels": metadata.Channels, "bit_depth": bitDepth}
	streamURL := "/api/v1/tracks/" + url.PathEscape(r.PathValue("track")) + "/stream"
	if format == "aac" && kind.lossless {
		if int64(start) >= t.Duration {
			return nil, failure(416, "invalid_playback_position")
		}
		if metadata.Channels == nil || *metadata.Channels < 1 {
			return nil, failure(503, "audio_probe_failed")
		}
		channels := min(*metadata.Channels, 2)
		target := kbps
		if channels == 1 && target > 256 {
			target = 256
		}
		values := url.Values{"format": {"aac"}, "bitrate_kbps": {rate}, "start_ms": {strconv.Itoa(start)}}
		return object{"mode": "transcode", "reason": "lossless_to_aac", "source": source, "output": object{"codec": "aac", "container": "m4a", "profile": "LC", "bitrate_kbps": target, "sample_rate": 48000, "channels": channels}, "duration_ms": t.Duration, "start_ms": start, "requested_bitrate_kbps": requested, "cache_state": "miss", "stream_url": streamURL + "?" + values.Encode()}, nil
	}
	reason := "original_requested"
	if format == "aac" {
		reason = "lossy_passthrough"
	}
	return object{"mode": "original", "reason": reason, "source": source, "output": source, "duration_ms": t.Duration, "start_ms": 0, "requested_bitrate_kbps": requested, "cache_state": "none", "stream_url": streamURL}, nil
}

func (s *server) openTrack(ctx context.Context, db queryable, t trackRecord) (*os.File, error) {
	if t.Status != "available" {
		return nil, failure(409, "track_unavailable")
	}
	storage, release, _, err := s.musicStorageRootWith(ctx, db, t.LibraryID)
	if err != nil {
		return nil, err
	}
	defer release()
	f, err := storage.Open(t.RelativePath)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, failure(404, "track_not_found")
	}
	if err != nil {
		return nil, failure(409, "track_unavailable")
	}
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != t.Size || info.ModTime().UnixNano() != t.Mtime {
		f.Close()
		return nil, failure(409, "track_changed")
	}
	return f, nil
}

func (s *server) playback(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	if strings.HasPrefix(t.RelativePath, "gdrive/") {
		if handled, err := s.drivePlayback(w, r, u, r.PathValue("track")); handled {
			return err
		}
		return failure(409, "track_unavailable")
	}
	f, err := s.openTrack(r.Context(), s.db, t)
	if err != nil {
		return err
	}
	defer f.Close()
	plan, err := playbackPlan(r, t, f)
	if err != nil {
		return err
	}
	if plan["mode"] == "transcode" && s.transcoding != nil {
		plan["cache_state"] = s.transcoding.cacheState(r.Context(), cacheKey(r.PathValue("track"), t, plan))
	}
	writeJSON(w, 200, plan)
	return nil
}

func (s *server) stream(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, []any{u.ID, u.Profile, ""}, r.PathValue("track"))
	if err != nil {
		return err
	}
	if strings.HasPrefix(t.RelativePath, "gdrive/") {
		if handled, err := s.streamDriveTrack(w, r, u, r.PathValue("track")); handled {
			return err
		}
		return failure(409, "track_unavailable")
	}
	f, err := s.openTrack(r.Context(), s.db, t)
	if err != nil {
		return err
	}
	defer f.Close()
	plan, err := playbackPlan(r, t, f)
	if err != nil {
		return err
	}
	if plan["mode"] == "transcode" {
		if s.transcoding != nil {
			return s.transcoding.serve(w, r, f, t, plan, r.PathValue("track"))
		}
		return transcodeStream(w, r, f, plan)
	}
	if r.URL.Query().Get("format") == "aac" {
		w.Header().Set("X-Wildstring-Playback", "original")
		w.Header().Set("X-Wildstring-Codec", plan["source"].(object)["codec"].(string))
	}
	info, err := f.Stat()
	if err != nil {
		return failure(409, "track_unavailable")
	}
	if kind := mediaTypes[t.Format]; kind.media != "" {
		w.Header().Set("Content-Type", kind.media)
	}
	w.Header().Set("ETag", fmt.Sprintf("\"%x-%x\"", t.Size, t.Mtime))
	if header := r.Header.Get("Range"); r.Method == http.MethodHead || strings.Contains(header, ",") || (header != "" && !strings.HasPrefix(header, "bytes=")) {
		r = r.Clone(r.Context())
		r.Header.Del("Range")
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
	return nil
}

func transcodeStream(w http.ResponseWriter, r *http.Request, f *os.File, plan object) error {
	output := plan["output"].(object)
	bitrate, channels, start := output["bitrate_kbps"].(int), output["channels"].(int), plan["start_ms"].(int)
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		return failure(503, "transcoding_unavailable")
	}
	w.Header().Set("Content-Type", "audio/mp4")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Accept-Ranges", "none")
	w.Header().Set("X-Wildstring-Playback", "transcode")
	w.Header().Set("X-Wildstring-Codec", "aac")
	w.Header().Set("X-Wildstring-Bitrate-Kbps", strconv.Itoa(bitrate))
	w.Header().Set("X-Wildstring-Start-Ms", strconv.Itoa(start))
	w.Header().Set("X-Wildstring-Duration-Ms", strconv.FormatInt(plan["duration_ms"].(int64), 10))
	w.Header().Set("X-Wildstring-Cache", "encoding")
	if r.Method == http.MethodHead {
		w.WriteHeader(http.StatusOK)
		return nil
	}
	wait := time.NewTimer(5 * time.Second)
	defer wait.Stop()
	select {
	case transcodeSlots <- struct{}{}:
		defer func() { <-transcodeSlots }()
	case <-r.Context().Done():
		return r.Context().Err()
	case <-wait.C:
		w.Header().Set("Retry-After", "5")
		return failure(429, "transcoding_busy")
	}
	ctx, cancel := context.WithTimeout(r.Context(), time.Hour)
	defer cancel()
	cmd := exec.CommandContext(ctx, "ffmpeg", "-hide_banner", "-loglevel", "error", "-ss", fmt.Sprintf("%.3f", float64(start)/1000), "-i", "/dev/fd/3", "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-c:a", "aac", "-profile:a", "aac_low", "-b:a", strconv.Itoa(bitrate)+"k", "-ar", "48000", "-ac", strconv.Itoa(channels), "-movflags", "frag_keyframe+empty_moov+default_base_moof", "-f", "mp4", "pipe:1")
	cmd.ExtraFiles = []*os.File{f}
	pipe, err := cmd.StdoutPipe()
	if err != nil {
		return failure(503, "transcoding_unavailable")
	}
	if err := cmd.Start(); err != nil {
		return failure(503, "transcoding_unavailable")
	}
	buf := make([]byte, 32768)
	n, readErr := pipe.Read(buf)
	if n == 0 {
		_ = cmd.Wait()
		return failure(503, "transcoding_failed")
	}
	_, writeErr := w.Write(buf[:n])
	if writeErr == nil && readErr == nil {
		_, writeErr = io.Copy(w, pipe)
	}
	if writeErr != nil {
		_ = cmd.Process.Kill()
	}
	_ = cmd.Wait()
	return nil
}

func (s *server) lyrics(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	if len(t.Lyrics) == 0 {
		writeJSON(w, 200, object{"kind": "none", "source": nil, "lines": []any{}})
		return nil
	}
	writeJSON(w, 200, t.Lyrics)
	return nil
}

const maxCoverMemCacheEntries = 256

type coverMemCache struct {
	mu      sync.RWMutex
	entries map[string][]byte
	order   []string
}

var globalCoverCache = &coverMemCache{entries: make(map[string][]byte)}

func (c *coverMemCache) get(key string) ([]byte, bool) {
	c.mu.RLock()
	data, ok := c.entries[key]
	c.mu.RUnlock()
	return data, ok
}

func (c *coverMemCache) set(key string, data []byte) {
	if len(data) > 2<<20 {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if _, exists := c.entries[key]; exists {
		c.entries[key] = data
		return
	}
	if len(c.order) >= maxCoverMemCacheEntries {
		evict := c.order[0]
		c.order = c.order[1:]
		delete(c.entries, evict)
	}
	c.entries[key] = data
	c.order = append(c.order, key)
}

// resizeCoverPureGo decodes JPEG/PNG/WebP and resizes with CatmullRom in pure Go.
func resizeCoverPureGo(original []byte, maxDim int) ([]byte, error) {
	img, _, err := image.Decode(bytes.NewReader(original))
	if err != nil {
		return nil, err
	}
	bounds := img.Bounds()
	srcW, srcH := bounds.Dx(), bounds.Dy()
	if srcW <= 0 || srcH <= 0 {
		return nil, errors.New("invalid image dimensions")
	}
	dstW, dstH := srcW, srcH
	if srcW > maxDim || srcH > maxDim {
		if srcW >= srcH {
			dstW = maxDim
			dstH = max(1, (srcH*maxDim+srcW/2)/srcW)
		} else {
			dstH = maxDim
			dstW = max(1, (srcW*maxDim+srcH/2)/srcH)
		}
	}
	dst := image.NewRGBA(image.Rect(0, 0, dstW, dstH))
	xdraw.CatmullRom.Scale(dst, dst.Bounds(), img, bounds, xdraw.Over, nil)
	var out bytes.Buffer
	if err := jpeg.Encode(&out, dst, &jpeg.Options{Quality: 85}); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}

func coverSourceValue(source, coverPath string) string {
	if source != "" {
		return source
	}
	switch {
	case strings.HasPrefix(coverPath, "provider-covers/") || strings.Contains(coverPath, "override"):
		return "override"
	case strings.Contains(coverPath, "sidecar") || strings.Contains(coverPath, "folder.") || strings.Contains(coverPath, "cover."):
		return "sidecar"
	default:
		return "embedded"
	}
}

const coverCacheControl = "private, max-age=600, stale-while-revalidate=86400"

func setPrivateJPEGHeaders(w http.ResponseWriter, etag, cacheControl string) {
	h := w.Header()
	h.Set("Content-Type", "image/jpeg")
	h.Set("ETag", etag)
	h.Set("Cache-Control", cacheControl)
	h.Add("Vary", "Cookie, Authorization, X-Wildstring-Library")
	h.Set("X-Content-Type-Options", "nosniff")
}

func coverFileKey(path string, info fs.FileInfo, size int) string {
	sourceHash := sha256.Sum256([]byte(fmt.Sprintf("%s\x00%d\x00%d\x00%d", path, info.Size(), info.ModTime().UnixNano(), size)))
	return hex.EncodeToString(sourceHash[:16])
}

func coverETagMatch(ifNoneMatch, etag string) bool {
	if ifNoneMatch == "" {
		return false
	}
	if strings.TrimSpace(ifNoneMatch) == "*" {
		return true
	}
	etag = strings.TrimPrefix(etag, "W/")
	for candidate := range strings.SplitSeq(ifNoneMatch, ",") {
		if strings.TrimPrefix(strings.TrimSpace(candidate), "W/") == etag {
			return true
		}
	}
	return false
}

func musicCoverSize(raw string, preview bool) (int, error) {
	if raw == "" {
		return 320, nil
	}
	size, err := strconv.Atoi(raw)
	switch {
	case err != nil || size < 64 || size > 768:
		return 0, failure(422, "invalid_cover_size")
	case size <= 96:
		return 96, nil
	case size <= 320 || preview:
		return 320, nil
	default:
		return 768, nil
	}
}

func (s *server) cover(w http.ResponseWriter, r *http.Request, u user) error {
	id, scope, matchBy := r.PathValue("track"), "", "id=$4"
	if cover := r.PathValue("cover"); cover != "" {
		id, scope, matchBy = cover, selectedLibrary(r), "cover_path IS NOT NULL AND music_cover_id(library_id,cover_path)=$4"
	}
	var library, path, source string
	err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`)
		SELECT library_id,coalesce(cover_path,''),coalesce(metadata->>'cover_source','') FROM visible WHERE `+matchBy+` LIMIT 1`,
		u.ID, u.Profile, scope, id).Scan(&library, &path, &source)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "track_not_found")
	}
	if err != nil {
		return err
	}
	if r.Header.Get("Authorization") != "" {
		if target := selectedLibrary(r); target != "" && library != target {
			return failure(404, "track_not_found")
		}
		space, err := s.space(r.Context(), u, "music", library)
		if err != nil {
			return err
		}
		if !space.canEdit() {
			return failure(403, "permission_denied")
		}
	}
	if path == "" {
		return failure(404, "cover_not_found")
	}
	size, err := musicCoverSize(r.URL.Query().Get("size"), r.Header.Get("Authorization") != "")
	if err != nil {
		return err
	}
	storage, release, _, err := s.musicStorageRoot(r.Context(), library)
	if err != nil {
		return err
	}
	defer release()
	if strings.HasPrefix(path, "provider-covers/") {
		storage = s.media
	}
	f, err := storage.Open(path)
	if err != nil {
		return failure(404, "cover_not_found")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() > 8<<20 {
		return failure(404, "cover_not_found")
	}

	cacheKey := coverFileKey(f.Name(), info, size)
	etag := `W/"` + cacheKey + `"`
	match := coverETagMatch(r.Header.Get("If-None-Match"), etag)
	var data []byte
	if !match {
		data, err = s.coverThumbnail(r.Context(), f, cacheKey, size)
		if err != nil {
			return err
		}
	}
	setPrivateJPEGHeaders(w, etag, coverCacheControl)
	if r.PathValue("track") != "" {
		// A shared image can have different origins on different tracks.
		w.Header().Set("X-Wildstring-Cover-Source", coverSourceValue(source, path))
	}
	if match {
		w.WriteHeader(http.StatusNotModified)
		return nil
	}
	http.ServeContent(w, r, "cover.jpg", info.ModTime(), bytes.NewReader(data))
	return nil
}

func validCachedThumbnail(data []byte, size int) bool {
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	if err != nil || cfg.Width > size || cfg.Height > size {
		return false
	}
	// A truncated scan can have a complete header.
	_, err = jpeg.Decode(bytes.NewReader(data))
	return err == nil
}

func (s *server) coverThumbnail(ctx context.Context, f *os.File, cacheKey string, size int) ([]byte, error) {
	if data, ok := globalCoverCache.get(cacheKey); ok {
		return data, nil
	}
	diskPath := coverCacheDir + "/" + cacheKey + ".jpg"
	if s.media != nil {
		if cached, readErr := readPortableAsset(s.media, diskPath, 8<<20); readErr == nil && validCachedThumbnail(cached, size) {
			now := time.Now()
			_ = s.media.Chtimes(diskPath, now, now)
			globalCoverCache.set(cacheKey, cached)
			return cached, nil
		}
	}
	original, readErr := io.ReadAll(io.LimitReader(f, (8<<20)+1))
	if readErr != nil || !validMusicCover(original) {
		return nil, failure(404, "cover_not_found")
	}
	data, err := resizeCoverPureGo(original, size)
	if err != nil || len(data) == 0 || len(data) > 8<<20 {
		ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
		defer cancel()
		filter := fmt.Sprintf("scale=%d:%d:force_original_aspect_ratio=decrease", size, size)
		cmd := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-i", "pipe:0", "-vf", filter, "-frames:v", "1", "-c:v", "mjpeg", "-f", "image2pipe", "pipe:1")
		cmd.Stdin = bytes.NewReader(original)
		data, err = cmd.Output()
		if err != nil || len(data) == 0 || len(data) > 8<<20 {
			return nil, failure(404, "cover_not_found")
		}
	}
	globalCoverCache.set(cacheKey, data)
	if s.media != nil {
		_ = publishPortableAsset(s.media, diskPath, data)
	}
	return data, nil
}
