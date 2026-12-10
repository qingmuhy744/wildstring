package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/http"
	"net/url"
	"strconv"
	"strings"
)

type sourceType struct {
	media, codec string
	lossless     bool
}

var mediaTypes = map[string]sourceType{
	"mp3":  {"audio/mpeg", "mp3", false},
	"flac": {"audio/flac", "flac", true},
	"m4a":  {"audio/mp4", "aac", false},
	"ogg":  {"audio/ogg", "vorbis", false},
	"opus": {"audio/ogg", "opus", false},
	"wav":  {"audio/wav", "pcm", true},
}

func originalPlan(r *http.Request, t trackRecord) (object, error) {
	q := r.URL.Query()
	start := 0
	if q.Has("start_ms") {
		var err error
		start, err = strconv.Atoi(q.Get("start_ms"))
		if err != nil || start < 0 || start > 86_400_000 {
			return nil, failure(422, "invalid_playback_position")
		}
	}
	var bitrate any
	reason := "original_requested"
	format := q.Get("format")
	if format != "" && format != "aac" {
		return nil, failure(422, "invalid_playback_format")
	}
	if format == "aac" || q.Has("bitrate_kbps") {
		kbps := 192
		if q.Has("bitrate_kbps") {
			var err error
			kbps, err = strconv.Atoi(q.Get("bitrate_kbps"))
			if err != nil || (kbps != 128 && kbps != 192 && kbps != 256 && kbps != 320) {
				return nil, failure(422, "invalid_bitrate")
			}
		}
		bitrate = kbps
		reason = "lossy_passthrough"
		if mediaTypes[t.Format].lossless {
			return nil, failure(501, "go_preview_transcoding_unimplemented")
		}
	}
	if t.Status != "available" {
		return nil, failure(409, "track_unavailable")
	}
	var metadata struct {
		SampleRate *int `json:"sample_rate"`
		Channels   *int `json:"channels"`
		Bitrate    *int `json:"bitrate_kbps"`
	}
	if err := json.Unmarshal(t.Metadata, &metadata); err != nil {
		return nil, err
	}
	kind := mediaTypes[t.Format]
	source := object{"codec": kind.codec, "lossless": kind.lossless, "container": t.Format, "duration_ms": t.Duration,
		"bitrate_kbps": metadata.Bitrate, "sample_rate": metadata.SampleRate, "channels": metadata.Channels}
	return object{"mode": "original", "reason": reason, "source": source, "output": source, "duration_ms": t.Duration,
		"start_ms": start, "requested_bitrate_kbps": bitrate, "cache_state": "none",
		"stream_url": "/api/v1/tracks/" + url.PathEscape(r.PathValue("track")) + "/stream"}, nil
}

func (s *server) playback(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	plan, err := originalPlan(r, t)
	if err != nil {
		return err
	}
	writeJSON(w, 200, plan)
	return nil
}

func (s *server) stream(w http.ResponseWriter, r *http.Request, u user) error {
	// Media elements cannot set the selected-library header. The account grants
	// still apply, and the globally unique track ID determines the library.
	t, err := findTrack(r.Context(), s.db, []any{u.ID, u.Profile, ""}, r.PathValue("track"))
	if err != nil {
		return err
	}
	if _, err := originalPlan(r, t); err != nil {
		return err
	}
	f, err := s.media.Open(t.RelativePath)
	if errors.Is(err, fs.ErrNotExist) {
		return failure(404, "track_not_found")
	}
	if err != nil {
		return failure(409, "track_unavailable")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != t.Size || info.ModTime().UnixNano() != t.Mtime {
		return failure(409, "track_changed")
	}
	if kind := mediaTypes[t.Format]; kind.media != "" {
		w.Header().Set("Content-Type", kind.media)
	}
	w.Header().Set("ETag", fmt.Sprintf("\"%x-%x\"", t.Size, t.Mtime))
	if header := r.Header.Get("Range"); r.Method == http.MethodHead || strings.Contains(header, ",") ||
		(header != "" && !strings.HasPrefix(header, "bytes=")) {
		r = r.Clone(r.Context())
		r.Header.Del("Range")
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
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

func (s *server) cover(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, []any{u.ID, u.Profile, ""}, r.PathValue("track"))
	if err != nil {
		return err
	}
	if t.CoverPath == nil {
		return failure(404, "cover_not_found")
	}
	f, err := s.media.Open(*t.CoverPath)
	if err != nil {
		return failure(404, "cover_not_found")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return failure(404, "cover_not_found")
	}
	w.Header().Set("X-Wildstring-Cover-Source", "sidecar")
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
	return nil
}
