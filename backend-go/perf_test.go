package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"time"
)

func absFloat(x float64) float64 {
	if x < 0 {
		return -x
	}
	return x
}

func makeTestJPEG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := range h {
		for x := range w {
			img.Set(x, y, color.RGBA{R: uint8(x % 256), G: uint8(y % 256), B: 180, A: 255})
		}
	}
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, img, &jpeg.Options{Quality: 85}); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func ffprobeInfo(t *testing.T, path string) (duration float64, rate, channels int, codec string) {
	t.Helper()
	out, err := exec.Command("ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", path).Output()
	if err != nil {
		t.Fatalf("ffprobe %s: %v", path, err)
	}
	var p probeResult
	if err := json.Unmarshal(out, &p); err != nil {
		t.Fatal(err)
	}
	duration, _ = strconv.ParseFloat(p.Format.Duration, 64)
	for _, s := range p.Streams {
		if s.Type == "audio" {
			channels = s.Channels
			rate, _ = strconv.Atoi(s.SampleRate)
			codec = s.Codec
			break
		}
	}
	return
}

func TestNativeAudioProbeMatchesFFprobe(t *testing.T) {
	if _, err := exec.LookPath("ffprobe"); err != nil {
		t.Skip("ffprobe unavailable")
	}
	cases := []struct {
		path   string
		format string
		tol    float64
	}{
		{filepath.Join("..", "tests", "fixtures", "audio", "playback.mp3"), "mp3", 0.05},
		{filepath.Join("..", "tests", "fixtures", "audio", "silence.mp3"), "mp3", 0.05},
		{filepath.Join("..", "tests", "fixtures", "audio", "lossless.flac"), "flac", 0.01},
		{filepath.Join("..", "tests", "fixtures", "audio", "silence.flac"), "flac", 0.01},
		{filepath.Join("..", "tests", "fixtures", "audio", "aac-full.m4a"), "m4a", 0.05},
		{filepath.Join("..", "tests", "fixtures", "audio", "aac-tail-6000.m4a"), "m4a", 0.05},
		{filepath.Join("..", "tests", "fixtures", "audio", "silence.m4a"), "m4a", 0.05},
	}

	tmp := t.TempDir()
	if _, err := exec.LookPath("ffmpeg"); err == nil {
		srcWav := filepath.Join(tmp, "tone.wav")
		if err := exec.Command("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2.5", "-ar", "44100", "-ac", "2", srcWav).Run(); err == nil {
			cases = append(cases, struct {
				path   string
				format string
				tol    float64
			}{srcWav, "wav", 0.01})

			oggPath := filepath.Join(tmp, "tone.ogg")
			if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", srcWav, "-c:a", "libvorbis", "-metadata", "TITLE=OggTitle", "-metadata", "ARTIST=OggArtist", "-metadata", "ALBUM=OggAlbum", "-metadata", "ALBUMARTIST=OggAA", "-metadata", "LYRICS=hello ogg", oggPath).Run(); err == nil {
				cases = append(cases, struct {
					path   string
					format string
					tol    float64
				}{oggPath, "ogg", 0.05})
			}

			opusPath := filepath.Join(tmp, "tone.opus")
			if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", srcWav, "-c:a", "libopus", "-metadata", "TITLE=OpusTitle", "-metadata", "ARTIST=OpusArtist", opusPath).Run(); err == nil {
				cases = append(cases, struct {
					path   string
					format string
					tol    float64
				}{opusPath, "opus", 0.05})
			}

			alacPath := filepath.Join(tmp, "tone.m4a")
			if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", srcWav, "-c:a", "alac", alacPath).Run(); err == nil {
				cases = append(cases, struct {
					path   string
					format string
					tol    float64
				}{alacPath, "m4a", 0.02})
			}
		}
	}

	for _, tc := range cases {
		t.Run(filepath.Base(tc.path), func(t *testing.T) {
			f, err := os.Open(tc.path)
			if err != nil {
				t.Fatal(err)
			}
			defer f.Close()
			st, err := f.Stat()
			if err != nil {
				t.Fatal(err)
			}
			got, err := probeAudioNative(f, st.Size(), tc.format)
			if err != nil {
				t.Fatalf("probeAudioNative failed: %v", err)
			}
			wantDur, wantRate, wantCh, wantCodec := ffprobeInfo(t, tc.path)
			if absFloat(got.Duration-wantDur) > tc.tol {
				t.Fatalf("duration mismatch: got %.4f want %.4f (tol %.4f)", got.Duration, wantDur, tc.tol)
			}
			if got.SampleRate != wantRate {
				t.Fatalf("sample_rate mismatch: got %d want %d", got.SampleRate, wantRate)
			}
			if got.Channels != wantCh {
				t.Fatalf("channels mismatch: got %d want %d", got.Channels, wantCh)
			}
			if got.Codec != wantCodec {
				t.Fatalf("codec mismatch: got %q want %q", got.Codec, wantCodec)
			}
			if got.BitRate <= 0 {
				t.Fatalf("expected positive bitrate, got %d", got.BitRate)
			}
		})
	}
}

func TestNativeEmbeddedCoverAndOggTags(t *testing.T) {
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	tmp := t.TempDir()
	jpg := makeTestJPEG(t, 64, 64)
	coverFile := filepath.Join(tmp, "cover.jpg")
	if err := os.WriteFile(coverFile, jpg, 0600); err != nil {
		t.Fatal(err)
	}
	wavFile := filepath.Join(tmp, "base.wav")
	if err := exec.Command("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=duration=1", "-ar", "44100", "-ac", "2", wavFile).Run(); err != nil {
		t.Fatal(err)
	}

	// MP3 with APIC cover & synthetic USLT lyrics
	mp3WithCover := filepath.Join(tmp, "cover.mp3")
	if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", wavFile, "-i", coverFile, "-map", "0:0", "-map", "1:0", "-c:a", "libmp3lame", "-id3v2_version", "3", "-metadata:s:v", "comment=Cover (front)", mp3WithCover).Run(); err == nil {
		f, _ := os.Open(mp3WithCover)
		st, _ := f.Stat()
		info, err := probeAudioNative(f, st.Size(), "mp3")
		f.Close()
		if err != nil {
			t.Fatalf("mp3 probe failed: %v", err)
		}
		if len(info.CoverData) == 0 {
			t.Fatal("expected native MP3 APIC cover extraction")
		}
	}
	// Inject a real ID3v2.3 USLT frame and verify native USLT lyrics extraction.
	mp3Base, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence.mp3"))
	if err != nil {
		t.Fatal(err)
	}
	usltPayload := []byte{3, 'e', 'n', 'g', 0} // UTF-8, lang eng, empty desc
	usltPayload = append(usltPayload, []byte("Line 1\nLine 2")...)
	var id3Buf bytes.Buffer
	frameSize := len(usltPayload)
	tagSize := 10 + frameSize
	id3Buf.Write([]byte{'I', 'D', '3', 3, 0, 0, byte(tagSize >> 21 & 0x7f), byte(tagSize >> 14 & 0x7f), byte(tagSize >> 7 & 0x7f), byte(tagSize & 0x7f)})
	id3Buf.Write([]byte{'U', 'S', 'L', 'T', byte(frameSize >> 24), byte(frameSize >> 16), byte(frameSize >> 8), byte(frameSize), 0, 0})
	id3Buf.Write(usltPayload)
	// Strip existing ID3 tag if present.
	audioStart := 0
	if len(mp3Base) > 10 && string(mp3Base[:3]) == "ID3" {
		audioStart = 10 + (int(mp3Base[6])<<21 | int(mp3Base[7])<<14 | int(mp3Base[8])<<7 | int(mp3Base[9]))
	}
	id3Buf.Write(mp3Base[audioStart:])
	usltInfo, err := probeAudioNative(bytes.NewReader(id3Buf.Bytes()), int64(id3Buf.Len()), "mp3")
	if err != nil {
		t.Fatalf("mp3 USLT probe failed: %v", err)
	}
	if !strings.Contains(usltInfo.Lyrics, "Line 1") {
		t.Fatalf("expected native MP3 USLT lyrics, got %q", usltInfo.Lyrics)
	}

	// FLAC with PICTURE block
	flacBase := filepath.Join(tmp, "base.flac")
	if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", wavFile, flacBase).Run(); err != nil {
		t.Fatal(err)
	}
	flacBytes, err := os.ReadFile(flacBase)
	if err != nil {
		t.Fatal(err)
	}
	// Inject a FLAC PICTURE block (type 6) with the JPEG bytes.
	var pic bytes.Buffer
	_ = binary.Write(&pic, binary.BigEndian, uint32(3)) // front cover
	mime := "image/jpeg"
	_ = binary.Write(&pic, binary.BigEndian, uint32(len(mime)))
	pic.WriteString(mime)
	_ = binary.Write(&pic, binary.BigEndian, uint32(0)) // desc len
	_ = binary.Write(&pic, binary.BigEndian, uint32(64))
	_ = binary.Write(&pic, binary.BigEndian, uint32(64))
	_ = binary.Write(&pic, binary.BigEndian, uint32(24))
	_ = binary.Write(&pic, binary.BigEndian, uint32(0))
	_ = binary.Write(&pic, binary.BigEndian, uint32(len(jpg)))
	pic.Write(jpg)
	picBytes := pic.Bytes()
	var withPic bytes.Buffer
	withPic.Write(flacBytes[:4])
	// Clear last-block flag on STREAMINFO (and any subsequent blocks until last).
	off := 4
	for off+4 <= len(flacBytes) {
		hdr := [4]byte{flacBytes[off], flacBytes[off+1], flacBytes[off+2], flacBytes[off+3]}
		isLast := hdr[0]&0x80 != 0
		hdr[0] &^= 0x80
		blen := int(hdr[1])<<16 | int(hdr[2])<<8 | int(hdr[3])
		withPic.Write(hdr[:])
		withPic.Write(flacBytes[off+4 : off+4+blen])
		off += 4 + blen
		if isLast {
			break
		}
	}
	withPic.Write([]byte{0x80 | 6, byte(len(picBytes) >> 16), byte(len(picBytes) >> 8), byte(len(picBytes))})
	withPic.Write(picBytes)
	withPic.Write(flacBytes[off:])

	info, err := probeAudioNative(bytes.NewReader(withPic.Bytes()), int64(withPic.Len()), "flac")
	if err != nil {
		t.Fatalf("flac probe with picture failed: %v", err)
	}
	if len(info.CoverData) == 0 {
		t.Fatal("expected native FLAC PICTURE cover extraction")
	}

	// M4A with covr atom
	m4aWithCover := filepath.Join(tmp, "cover.m4a")
	if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", wavFile, "-i", coverFile, "-map", "0:0", "-map", "1:0", "-c:a", "aac", "-c:v", "mjpeg", "-disposition:v:0", "attached_pic", m4aWithCover).Run(); err == nil {
		f, _ := os.Open(m4aWithCover)
		st, _ := f.Stat()
		info, err := probeAudioNative(f, st.Size(), "m4a")
		f.Close()
		if err != nil {
			t.Fatalf("m4a probe with cover failed: %v", err)
		}
		if len(info.CoverData) == 0 {
			t.Fatal("expected native MP4 covr extraction")
		}
	}

	// Ogg Vorbis with VorbisComment tags (ffmpeg keeps last duplicate -metadata key, so test both ffmpeg tags and raw repeated VorbisComment block).
	oggFile := filepath.Join(tmp, "tags.ogg")
	if err := exec.Command("ffmpeg", "-v", "error", "-y", "-i", wavFile, "-c:a", "libvorbis", "-metadata", "TITLE=Test Ogg", "-metadata", "ARTIST=Primary", "-metadata", "ALBUM=OggLP", oggFile).Run(); err == nil {
		f, _ := os.Open(oggFile)
		tags := readMusicAudioTags(f, "ogg", nil)
		f.Close()
		if tags.first("title") != "Test Ogg" || tags.first("album") != "OggLP" || tags.first("artist") != "Primary" {
			t.Fatalf("unexpected ogg tags: %+v", tags.native)
		}
	}
	// Verify repeated VorbisComment tags (ARTISTS=A1, ARTISTS=A2, ALBUMARTIST=AA).
	var vc bytes.Buffer
	writeVC := func(s string) {
		_ = binary.Write(&vc, binary.LittleEndian, uint32(len(s)))
		vc.WriteString(s)
	}
	writeVC("vendor")
	_ = binary.Write(&vc, binary.LittleEndian, uint32(4))
	writeVC("TITLE=Multi")
	writeVC("ARTISTS=A1")
	writeVC("ARTISTS=A2")
	writeVC("ALBUMARTIST=AA")
	vcTags, _, _ := parseVorbisCommentBlock(vc.Bytes())
	if !reflect.DeepEqual(vcTags["artists"], []string{"A1", "A2"}) || vcTags["album_artist"][0] != "AA" {
		t.Fatalf("expected repeated VorbisComment ARTISTS tags, got %+v", vcTags)
	}
}

func TestImportWithoutFFprobe(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('no-ffprobe','Pure Go Import')"); err != nil {
		t.Fatal(err)
	}
	src := t.TempDir()
	for _, name := range []string{"silence.mp3", "silence.flac", "silence.m4a"} {
		data, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", name))
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(src, name), data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	// Empty PATH guarantees neither ffprobe nor ffmpeg can be invoked.
	t.Setenv("PATH", t.TempDir())
	if err := importMusic(ctx, s.db, s.media.Name(), "no-ffprobe", src); err != nil {
		t.Fatalf("importMusic without ffprobe failed: %v", err)
	}
	var count int
	if err := s.db.QueryRow(ctx, "SELECT count(*) FROM tracks WHERE library_id='no-ffprobe'").Scan(&count); err != nil {
		t.Fatal(err)
	}
	if count != 3 {
		t.Fatalf("expected 3 imported tracks, got %d", count)
	}
}

func TestSearchTrgmAndBrowseCacheInvalidation(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	s.catalogCache = newCatalogCache()
	if _, err := s.db.Exec(ctx, `
		INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','hash','owner'), ('listener','listener','hash','user');
		INSERT INTO libraries(id,name) VALUES('pub','Public'), ('priv','Private'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','pub','manager'),('owner','priv','manager');
		INSERT INTO user_library_access(user_id,library_id) VALUES('listener','pub');
		INSERT INTO artists(id,name,sort_key,search_text) VALUES
			('a-lin','林声','11:linsheng:林声','林声'),
			('a-pct','100% Band','00:100% band:100% band','100% band');
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
			('t1','pub','1.flac',100,1,'03:chenjiandiantai:晨间电台','晨间电台 林声 城市采样','{"title":"晨间电台","album":"城市采样","album_id":"alb-city","album_sort_key":"03:chengshicaiyang:城市采样","album_artists":["林声"],"duration_ms":10000,"status":"available","has_cover":false}'),
			('t2','pub','2.flac',100,1,'25:yuzhongmanbu:雨中漫步','雨中漫步 林声 城市采样','{"title":"雨中漫步","album":"城市采样","album_id":"alb-city","album_sort_key":"03:chengshicaiyang:城市采样","album_artists":["林声"],"duration_ms":20000,"status":"available","has_cover":true}'),
			('t3','pub','3.flac',100,1,'00:100% pure:100% pure','100% pure 100% band special','{"title":"100% Pure","album":"Special","album_id":"alb-spec","album_sort_key":"19:special:special","album_artists":["100% Band"],"duration_ms":15000,"status":"available","has_cover":false}'),
			('t4','priv','4.flac',100,1,'01:secret:secret','secret hidden','{"title":"Secret","album":"Hidden","album_id":"alb-priv","album_sort_key":"08:hidden:hidden","album_artists":["林声"],"duration_ms":5000,"status":"available","has_cover":false}');
		INSERT INTO track_artists(track_id,artist_id,role) VALUES
			('t1','a-lin','artist'),('t2','a-lin','artist'),('t3','a-pct','artist'),('t4','a-lin','artist');
	`); err != nil {
		t.Fatal(err)
	}

	// Verify pg_trgm extension and indexes exist.
	var extExists bool
	if err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM pg_extension WHERE extname='pg_trgm')").Scan(&extExists); err != nil || !extExists {
		t.Fatalf("expected pg_trgm extension to exist: %v %v", extExists, err)
	}
	var idxCount int
	if err := s.db.QueryRow(ctx, "SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema() AND indexname IN ('tracks_search_trgm_idx','artists_search_trgm_idx','tracks_album_trgm_idx','tracks_available_sort_idx')").Scan(&idxCount); err != nil || idxCount != 4 {
		t.Fatalf("expected 4 perf indexes, got %d (err=%v)", idxCount, err)
	}

	owner := user{ID: "owner", Profile: "owner"}
	listener := user{ID: "listener", Profile: "user"}

	// Chinese album search matching 1 track title returns FULL album track_count=2!
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/api/v1/albums?q=%E6%99%A8%E9%97%B4", nil)
	if err := s.albums(rec, req, owner); err != nil {
		t.Fatal(err)
	}
	var albPage struct {
		Total int `json:"total"`
		Items []struct {
			ID          string   `json:"id"`
			Title       string   `json:"title"`
			LibraryID   string   `json:"library_id"`
			TrackCount  int      `json:"track_count"`
			DurationMS  int64    `json:"duration_ms"`
			AddedAt     *string  `json:"added_at"`
			ReleaseDate *string  `json:"release_date"`
			Label       *string  `json:"label"`
			Genres      []string `json:"genres"`
			Tags        []string `json:"tags"`
		} `json:"items"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &albPage); err != nil {
		t.Fatal(err)
	}
	if albPage.Total != 1 || len(albPage.Items) != 1 || albPage.Items[0].TrackCount != 2 || albPage.Items[0].DurationMS != 30000 {
		t.Fatalf("expected full album track_count=2 duration_ms=30000, got %s", rec.Body.String())
	}
	alb := albPage.Items[0]
	if alb.LibraryID != "pub" || alb.Label == nil || alb.Genres == nil || alb.Tags == nil {
		t.Fatalf("missing album parity keys in %s", rec.Body.String())
	}

	// Verify /tracks and /albums/{album}/tracks emit $.discs and $.items[].path.
	rec = httptest.NewRecorder()
	req = httptest.NewRequest(http.MethodGet, "/api/v1/albums/alb-city/tracks", nil)
	req.SetPathValue("album", "alb-city")
	if err := s.tracks(rec, req, owner); err != nil {
		t.Fatal(err)
	}
	var albTracks struct {
		Discs []struct {
			Number     int   `json:"number"`
			TrackCount int   `json:"track_count"`
			DurationMS int64 `json:"duration_ms"`
			Offset     int   `json:"offset"`
		} `json:"discs"`
		Items []struct {
			Path string `json:"path"`
		} `json:"items"`
		Total int `json:"total"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &albTracks); err != nil {
		t.Fatal(err)
	}
	if albTracks.Total != 2 || len(albTracks.Discs) != 1 || albTracks.Discs[0].TrackCount != 2 || albTracks.Discs[0].DurationMS != 30000 || albTracks.Discs[0].Offset != 0 {
		t.Fatalf("unexpected album discs: %s", rec.Body.String())
	}
	if len(albTracks.Items) != 2 || albTracks.Items[0].Path == "" {
		t.Fatalf("expected non-empty item path in %s", rec.Body.String())
	}

	// LIKE wildcard escaping: querying "100%" must only match t3, not everything.
	rec = httptest.NewRecorder()
	req = httptest.NewRequest(http.MethodGet, "/api/v1/tracks?q=100%25", nil)
	if err := s.tracks(rec, req, owner); err != nil {
		t.Fatal(err)
	}
	var trPage struct {
		Discs []any `json:"discs"`
		Total int   `json:"total"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &trPage); err != nil {
		t.Fatal(err)
	}
	if trPage.Total != 1 || trPage.Discs == nil {
		t.Fatalf("expected 1 track and non-nil discs for literal '100%%', got %d (%s)", trPage.Total, rec.Body.String())
	}

	// Browse index caching scoped by user.
	getBrowse := func(u user) int {
		t.Helper()
		r := httptest.NewRecorder()
		q := httptest.NewRequest(http.MethodGet, "/api/v1/browse-index?kind=tracks", nil)
		if err := s.browseIndex(r, q, u); err != nil {
			t.Fatal(err)
		}
		var out struct {
			Total int `json:"total"`
		}
		if err := json.Unmarshal(r.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		return out.Total
	}
	if got := getBrowse(owner); got != 4 {
		t.Fatalf("owner browse total = %d, want 4", got)
	}
	if got := getBrowse(listener); got != 3 {
		t.Fatalf("listener browse total = %d, want 3", got)
	}

	// Verify cache actually serves cached payload before invalidation.
	if _, err := s.db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		VALUES('t5','pub','5.flac',100,1,'26:zzz:zzz','zzz','{"title":"Zzz","status":"available","duration_ms":1000}')`); err != nil {
		t.Fatal(err)
	}
	if got := getBrowse(owner); got != 4 {
		t.Fatalf("expected cached owner browse total=4 before invalidation, got %d", got)
	}
	invalidateGlobalCatalogCache()
	if got := getBrowse(owner); got != 5 {
		t.Fatalf("expected fresh owner browse total=5 after invalidation, got %d", got)
	}
}

func TestImport5000TracksPerformance(t *testing.T) {
	if os.Getenv("WILDSTRING_TEST_POSTGRES_DSN") == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	ctx, s := isolatedContractServer(t)
	s.catalogCache = newCatalogCache()
	if _, err := s.db.Exec(ctx, `
		INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','hash','owner');
		INSERT INTO libraries(id,name) VALUES('perf5k','Perf 5000'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','perf5k','manager');
	`); err != nil {
		t.Fatal(err)
	}

	const totalTracks = 5000
	src := t.TempDir()
	// Load minimal valid silence fixtures for MP3, FLAC, M4A.
	mp3Base, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence.mp3"))
	if err != nil {
		t.Fatal(err)
	}
	flacBase, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence.flac"))
	if err != nil {
		t.Fatal(err)
	}
	m4aBase, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence.m4a"))
	if err != nil {
		t.Fatal(err)
	}

	genStart := time.Now()
	for i := range totalTracks {
		dir := filepath.Join(src, fmt.Sprintf("album-%03d", i/10))
		if i%10 == 0 {
			if err := os.MkdirAll(dir, 0700); err != nil {
				t.Fatal(err)
			}
		}
		switch i % 3 {
		case 0:
			// Minimal unique MP3 using filename title (append tiny ID3v1 tag so hashes differ).
			data := make([]byte, len(mp3Base)+128)
			copy(data, mp3Base)
			tag := data[len(mp3Base):]
			copy(tag[0:3], "TAG")
			copy(tag[3:33], fmt.Sprintf("Track %04d", i))
			copy(tag[33:63], fmt.Sprintf("Artist %03d", i%100))
			copy(tag[63:93], fmt.Sprintf("Album %03d", i/10))
			if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("track-%04d.mp3", i)), data, 0600); err != nil {
				t.Fatal(err)
			}
		case 1:
			if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("track-%04d.flac", i)), flacBase, 0600); err != nil {
				t.Fatal(err)
			}
		case 2:
			if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("track-%04d.m4a", i)), m4aBase, 0600); err != nil {
				t.Fatal(err)
			}
		}
	}
	t.Logf("generated %d synthetic files in %v", totalTracks, time.Since(genStart))

	// Import with empty PATH to prove zero ffprobe/ffmpeg calls!
	t.Setenv("PATH", t.TempDir())
	start := time.Now()
	if err := importMusic(ctx, s.db, s.media.Name(), "perf5k", src); err != nil {
		t.Fatalf("importMusic 5000 failed: %v", err)
	}
	elapsed := time.Since(start)
	t.Logf("imported %d tracks in %v (%.1f tracks/s)", totalTracks, elapsed, float64(totalTracks)/elapsed.Seconds())

	var count int
	if err := s.db.QueryRow(ctx, "SELECT count(*) FROM tracks WHERE library_id='perf5k'").Scan(&count); err != nil {
		t.Fatal(err)
	}
	if count != totalTracks {
		t.Fatalf("expected %d tracks in DB, got %d", totalTracks, count)
	}
	if elapsed >= 60*time.Second {
		t.Fatalf("5000-track import took %v, want < 60s", elapsed)
	}

	// Quick latency checks on 5000-track catalog.
	owner := user{ID: "owner", Profile: "owner"}
	qStart := time.Now()
	rec := httptest.NewRecorder()
	if err := s.tracks(rec, httptest.NewRequest(http.MethodGet, "/api/v1/tracks?limit=50&offset=0", nil), owner); err != nil {
		t.Fatal(err)
	}
	tracksDur := time.Since(qStart)

	qStart = time.Now()
	rec = httptest.NewRecorder()
	if err := s.browseIndex(rec, httptest.NewRequest(http.MethodGet, "/api/v1/browse-index?kind=tracks", nil), owner); err != nil {
		t.Fatal(err)
	}
	browseCold := time.Since(qStart)

	qStart = time.Now()
	rec = httptest.NewRecorder()
	if err := s.browseIndex(rec, httptest.NewRequest(http.MethodGet, "/api/v1/browse-index?kind=tracks", nil), owner); err != nil {
		t.Fatal(err)
	}
	browseWarm := time.Since(qStart)

	qStart = time.Now()
	rec = httptest.NewRecorder()
	if err := s.tracks(rec, httptest.NewRequest(http.MethodGet, "/api/v1/tracks?q=track-1234", nil), owner); err != nil {
		t.Fatal(err)
	}
	searchDur := time.Since(qStart)

	t.Logf("5k query latency: tracks_page=%v browse_cold=%v browse_warm=%v search=%v", tracksDur, browseCold, browseWarm, searchDur)
}
