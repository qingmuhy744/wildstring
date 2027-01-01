package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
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

func TestMusicCoverSize(t *testing.T) {
	for raw, want := range map[string]int{"": 320, "64": 96, "96": 96, "97": 320, "320": 320, "321": 768, "768": 768} {
		for _, preview := range []bool{false, true} {
			size, err := musicCoverSize(raw, preview)
			if preview {
				want = min(want, 320)
			}
			if err != nil || size != want {
				t.Errorf("size %q preview=%t: got %d, %v, want %d", raw, preview, size, err, want)
			}
		}
	}
	for _, raw := range []string{"63", "769", "bad"} {
		if _, err := musicCoverSize(raw, true); err == nil {
			t.Errorf("accepted invalid size %q", raw)
		}
	}
}

func TestCoverCacheHTTP(t *testing.T) {
	s, mux := readerTestServer(t)
	mux.HandleFunc("GET /api/v1/tracks/{track}/cover", s.protected(s.cover))
	mux.HandleFunc("GET /api/v1/covers/{cover}", s.protected(s.cover))
	mux.HandleFunc("GET /api/v1/tracks", s.protected(s.tracks))
	s.registerPodcasts(mux)
	s.registerAvatars(mux)
	art := makeTestJPEG(t, 400, 300)
	if err := s.media.WriteFile("art.jpg", art, 0600); err != nil {
		t.Fatal(err)
	}
	key := tokenHash("directory")
	_, err := s.db.Exec(t.Context(), `INSERT INTO libraries(id,name) VALUES('m','Music');
		INSERT INTO user_library_access(user_id,library_id) VALUES('listener','m');
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path)
			VALUES('t','m','t.mp3',1,1,'t','t','{"cover_source":"sidecar","status":"available","format":"mp3","duration_ms":1000}','art.jpg'),
			      ('u','m','u.mp3',1,1,'u','u','{"cover_source":"embedded","status":"available","format":"mp3","duration_ms":1000}','art.jpg');
		INSERT INTO book_libraries(id,name) VALUES('b','Books');
		INSERT INTO book_library_grants(library_id,user_id) VALUES('b','listener');
		INSERT INTO books(id,library_id,title,path,sha256,authors,chapters,total_chars,cover_path)
			VALUES('b','b','Book','b.txt','sha','[]','[]',0,'art.jpg');
		INSERT INTO podcast_shows(id,title,metadata) VALUES ('p','Show','{}');
		INSERT INTO podcast_library_members(library_id,user_id) VALUES('family','listener');
		INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','p');
		INSERT INTO podcast_show_artwork(show_id,source_url,image) VALUES('p','',$1);
		INSERT INTO podcast_artwork_sources(key,url,image,expires_at) VALUES($2,'',$1,now()+interval '1 hour');
		INSERT INTO user_avatars(user_id,jpeg,version) VALUES('listener',$1,'v1')`, pgx.QueryExecModeSimpleProtocol, art, key)
	if err != nil {
		t.Fatal(err)
	}
	get := func(path, who, tag string, status int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest("GET", "/api/v1"+path, nil)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("If-None-Match", tag)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s (%s) got %d, want %d", path, who, w.Code, status)
		}
		if status >= 400 && (w.Header().Get("Cache-Control") != "private, no-store" || w.Header().Get("ETag") != "") {
			t.Fatalf("%s: cacheable error %v", path, w.Header())
		}
		return w
	}
	const track = "/tracks/t/cover"
	const book = "/books/b/cover"
	var tracks catalogTestPage
	if err = json.Unmarshal(get("/tracks", "listener", "", 200).Body.Bytes(), &tracks); err != nil || len(tracks.Items) != 2 {
		t.Fatal(tracks, err)
	}
	id := remoteText(tracks.Items[0]["cover_id"])
	if !portableDigest.MatchString(id) || tracks.Items[1]["cover_id"] != id {
		t.Fatal("expected one opaque resource ID for both tracks", tracks.Items)
	}
	shared := "/covers/" + id
	// A cold conditional hit must not create a thumbnail on disk.
	cold := get(track, "listener", "*", 304)
	get(track, "listener", cold.Header().Get("ETag"), 304)
	if _, err := s.media.Stat("cache/covers"); !os.IsNotExist(err) {
		t.Fatal("conditional hit generated a thumbnail", err)
	}
	tags := map[string]string{}
	directory := "/podcasts/directory-cover/" + key
	for _, path := range []string{track, shared, book, "/podcasts/p/cover", directory, "/auth/avatar"} {
		first := get(path, "listener", "", 200)
		tag := first.Header().Get("ETag")
		tags[path] = tag
		if tag == "" || first.Header().Get("Content-Type") != "image/jpeg" || !validMusicCover(first.Body.Bytes()) {
			t.Fatalf("%s: missing ETag or invalid image", path)
		}
		cached := get(path, "listener", tag, 304)
		if cached.Body.Len() != 0 || cached.Header().Get("ETag") != tag {
			t.Fatalf("%s: invalid 304 response", path)
		}
		policy := "private, max-age=600, stale-while-revalidate=86400"
		if path == "/auth/avatar" {
			policy = "private, no-cache"
		}
		for _, w := range []*httptest.ResponseRecorder{first, cached} {
			h := w.Header()
			if h.Get("Cache-Control") != policy || h.Get("Vary") != "Cookie, Authorization, X-Wildstring-Library" || h.Get("X-Content-Type-Options") != "nosniff" {
				t.Fatalf("%s: %d headers %v", path, w.Code, h)
			}
			if path == track && h.Get("X-Wildstring-Cover-Source") != "sidecar" {
				t.Fatal("track cover lost its source")
			}
		}
		get(path, "expired", tag, 401)
		if path != directory {
			get(path, "owner", tag, 404)
		}
	}
	if tags[shared] != tags[track] {
		t.Fatal("shared and per-track requests used different thumbnail keys")
	}
	get(shared+"?library_id=other", "listener", tags[shared], 404)
	if _, err = s.db.Exec(t.Context(), "UPDATE tracks SET trashed=true WHERE id='u'"); err != nil {
		t.Fatal(err)
	}
	get(shared, "listener", tags[shared], 304)
	get(track+"?size=900", "listener", "*", 422)
	get(track+"?size=200", "listener", tags[track], 304)
	if small := get(track+"?size=96", "listener", tags[track], 200); small.Header().Get("ETag") == tags[track] {
		t.Fatal("different thumbnail sizes shared an ETag")
	}
	past := time.Unix(1, 0)
	if err := s.media.Chtimes("art.jpg", past, past); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{track, book} {
		if next := get(path, "listener", tags[path], 200); next.Header().Get("ETag") == tags[path] {
			t.Fatalf("%s: ETag unchanged after mtime change", path)
		}
	}
	if _, err = s.db.Exec(t.Context(), "UPDATE tracks SET trashed=true WHERE id='t'"); err != nil {
		t.Fatal(err)
	}
	get(shared, "listener", "*", 404)
	if _, err = s.db.Exec(t.Context(), "UPDATE tracks SET trashed=false WHERE id='t'"); err != nil {
		t.Fatal(err)
	}
	if err := s.media.Remove("art.jpg"); err != nil {
		t.Fatal(err)
	}
	get(track, "listener", "*", 404)
	get(book, "listener", "*", 404)
}

type countingAudioReader struct {
	*bytes.Reader
	read int
}

func (r *countingAudioReader) ReadAt(p []byte, offset int64) (int, error) {
	n, err := r.Reader.ReadAt(p, offset)
	r.read += n
	return n, err
}

func TestFLACPlaybackSkipsPicture(t *testing.T) {
	const pictureSize = 4 << 20
	data := make([]byte, 42+4+pictureSize)
	copy(data, "fLaC")
	data[7] = 34
	binary.BigEndian.PutUint64(data[18:26], 48000<<44|1<<41|23<<36|48000)
	binary.BigEndian.PutUint32(data[42:46], 0x86<<24|pictureSize)
	reader := &countingAudioReader{Reader: bytes.NewReader(data)}
	if depth := playbackBitDepth(reader, reader.Size(), "flac"); depth != 24 || reader.read != 42 {
		t.Fatalf("playback read %d bytes, depth=%v", reader.read, depth)
	}
	reader.read = 0
	if _, err := probeAudioNative(reader, reader.Size(), "flac"); err != nil || reader.read != len(data) {
		t.Fatalf("import probe read %d bytes: %v", reader.read, err)
	}
}
