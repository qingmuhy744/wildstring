package main

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"testing"
)

func TestAACPlaybackAndSeek(t *testing.T) {
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	if _, err := exec.LookPath("ffprobe"); err != nil {
		t.Skip("ffprobe unavailable")
	}
	dir := t.TempDir()
	for _, test := range []struct{ codec, extension, mode string }{{"flac", "flac", "transcode"}, {"alac", "m4a", "transcode"}, {"aac", "m4a", "original"}, {"libmp3lame", "mp3", "original"}} {
		t.Run(test.codec, func(t *testing.T) {
			path := filepath.Join(dir, test.codec+"."+test.extension)
			cmd := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:a", test.codec, path)
			if out, err := cmd.CombinedOutput(); err != nil {
				t.Fatalf("fixture: %v %s", err, out)
			}
			f, err := os.Open(path)
			if err != nil {
				t.Fatal(err)
			}
			defer f.Close()
			track := trackRecord{Format: test.extension, Duration: 3000, Metadata: json.RawMessage(`{"channels":1,"sample_rate":44100}`)}
			req := httptest.NewRequest("GET", "/?format=aac&bitrate_kbps=320&start_ms=1000", nil)
			plan, err := playbackPlan(req, track, f)
			if err != nil {
				t.Fatal(err)
			}
			if plan["mode"] != test.mode {
				t.Fatalf("mode: %v", plan)
			}
			if test.mode == "original" {
				if plan["start_ms"] != 0 {
					t.Fatal(plan)
				}
				return
			}
			if plan["output"].(object)["bitrate_kbps"] != 256 {
				t.Fatal(plan)
			}
			w := httptest.NewRecorder()
			if err := transcodeStream(w, req, f, plan); err != nil {
				t.Fatal(err)
			}
			if w.Code != 200 || w.Header().Get("Content-Type") != "audio/mp4" || w.Header().Get("Accept-Ranges") != "none" {
				t.Fatal(w.Result().Status, w.Header())
			}
			out := filepath.Join(dir, test.codec+"-out.m4a")
			if err := os.WriteFile(out, w.Body.Bytes(), 0600); err != nil {
				t.Fatal(err)
			}
			probe := exec.Command("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=codec_name,sample_rate,channels:format=duration", "-of", "json", out)
			data, err := probe.Output()
			if err != nil {
				t.Fatal(err)
			}
			if !bytes.Contains(data, []byte(`"codec_name": "aac"`)) || !bytes.Contains(data, []byte(`"sample_rate": "48000"`)) {
				t.Fatal(string(data))
			}
			var result struct {
				Format struct {
					Duration string `json:"duration"`
				} `json:"format"`
			}
			if err := json.Unmarshal(data, &result); err != nil {
				t.Fatal(err)
			}
			duration, err := strconv.ParseFloat(result.Format.Duration, 64)
			if err != nil || duration < 1.9 || duration > 2.15 {
				t.Fatalf("seeked duration %q: %v", result.Format.Duration, err)
			}
			head := httptest.NewRecorder()
			if err := transcodeStream(head, httptest.NewRequest("HEAD", "/", nil), f, plan); err != nil {
				t.Fatal(err)
			}
			if head.Body.Len() != 0 || head.Header().Get("Content-Length") != "" {
				t.Fatal("HEAD must not encode or claim a length")
			}
			decode := exec.Command("ffmpeg", "-v", "error", "-i", out, "-f", "null", "-")
			if data, err := decode.CombinedOutput(); err != nil {
				t.Fatalf("decode: %v %s", err, data)
			}
		})
	}
}
