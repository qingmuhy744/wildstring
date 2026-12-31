package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestAudioTagWriteback(t *testing.T) {
	for _, tool := range []string{"ffprobe", "ffmpeg"} {
		if _, err := exec.LookPath(tool); err != nil {
			t.Skip(tool + " unavailable")
		}
	}
	cover, err := os.ReadFile("../tests/fixtures/audio/cover.png")
	if err != nil {
		t.Fatal(err)
	}
	for _, example := range []string{"lossless.flac", "playback.mp3", "aac-full.m4a"} {
		t.Run(example, func(t *testing.T) {
			run := func(cmd string, args ...string) []byte {
				t.Helper()
				result, err := exec.Command(cmd, args...).Output()
				if err != nil {
					t.Fatal(cmd, err)
				}
				return result
			}
			pcm := func(path string) string {
				return strings.TrimSpace(string(run("ffmpeg", "-v", "error", "-i", path, "-map", "0:a:0", "-c:a", "pcm_s32le", "-f", "md5", "-")))
			}
			format := filepath.Ext(example)[1:]
			in := "../tests/fixtures/audio/" + example
			if format == "m4a" {
				// The streaming fixture is fragmented. Use a regular faststart container, keeping the AAC packets.
				regular := filepath.Join(t.TempDir(), "regular.m4a")
				run("ffmpeg", "-v", "error", "-i", in, "-map", "0:a", "-c", "copy", "-movflags", "+faststart", regular)
				in = regular
			}
			old := pcm(in)
			src, err := os.Open(in)
			if err != nil {
				t.Fatal(err)
			}
			defer src.Close()
			dest := filepath.Join(t.TempDir(), example)
			output, err := os.Create(dest)
			if err != nil {
				t.Fatal(err)
			}
			fields := writebackTags(object{
				"title": "晨雾", "version": "Live 纯享版", "part_number": 3,
				"artist_credit": "林 / 夏", "artists": []string{"林", "夏"}, "album": "风景",
				"album_artist_credit": "合奏", "album_artists": []string{"林", "夏"},
				"track_number": 2, "track_total": 9, "disc_number": 1, "disc_total": 3, "release_date": "2012-09-01",
				"composers": []string{"甲"}, "lyricists": []string{"乙"}, "arrangers": []string{"丙"}, "genres": []string{"Jazz"}, "compilation": true,
			}, format, nil)
			fields["lyrics"] = []string{"第一行\n第二行"}
			writer := audioTagWriters[format]
			preview, err := writer(src, nil, fields, cover)
			if err != nil || !slices.Contains(preview, "subtitle") || !slices.Contains(preview, "partnumber") {
				t.Fatalf("version and part missing from preview: %v %v", preview, err)
			}
			if changed, err := writer(src, output, fields, cover); err != nil || !slices.Equal(changed, preview) {
				t.Fatalf("write %v %v, preview %v", changed, err, preview)
			}
			if err = output.Close(); err != nil {
				t.Fatal(err)
			}
			f, err := os.Open(dest)
			if err != nil {
				t.Fatal(err)
			}
			defer f.Close()
			if changes, err := audioTagWriters[format](f, nil, fields, cover); err != nil || len(changes) != 0 {
				t.Fatalf("not idempotent: %v %v", changes, err)
			}
			after := pcm(dest)
			if after != old {
				t.Fatalf("decoded samples changed: %s -> %s", old, after)
			}
			t.Logf("PCM s32le %s before and after", old)
			var probe probeResult
			if err = json.Unmarshal(run("ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", dest), &probe); err != nil {
				t.Fatal(err)
			}

			native := readMusicAudioTags(f, format, nil)
			external := readMusicAudioTags(nil, "", probe.Format.Tags)

			for k, want := range fields {
				if k == "track" || k == "disc" {
					continue
				}
				// ffprobe exposes the first NUL-separated ID3 value / MP4 data
				// atom, but joins repeated Vorbis comments with semicolons.
				got := external.first(k)
				display := want[0]
				if format == "flac" {
					display = strings.Join(want, ";")
				}
				if format == "mp3" {
					switch k {
					case "subtitle":
						got = external.first("tit3", "subtitle")
					case "lyrics":
						got = external.first("lyrics-und", "lyrics")
					case "lyricist":
						got = external.first("text", "lyricist")
					case "arranger":
						got = external.first("tipl")
						display = "arranger"
					}
				}
				if got != display {
					t.Errorf("ffprobe %q: got %q, want %q", k, got, display)
				}
				if !slices.Equal(native.list(k), want) {
					t.Errorf("native %q: %v, want %v", k, native.list(k), want)
				}
			}
			if len(probe.Streams) != 2 || probe.Streams[1].Disposition.AttachedPic != 1 {
				t.Errorf("expected embedded front cover: %v", probe.Streams)
			}
			for name, tags := range map[string]musicAudioTags{"native": native, "ffprobe": external} {
				observed := object{}
				tags.observe(observed, "", example)
				if observed["title"] != "晨雾" || observed["version"] != "Live 纯享版" || observed["part_number"] != 3 {
					t.Errorf("%s: incorrect edition fields: %v", name, observed)
				}
				if musicTagNumber(tags.first("track")) != 2 || musicTagNumber(tags.first("disc")) != 1 || tags.details()["track_total"] != 9 || tags.details()["disc_total"] != 3 {
					t.Errorf("%s: incorrect track/disc totals", name)
				}
			}
			// The default text-only pass must retain the previously embedded
			// artwork and lyrics, even as the title changes.
			var updated bytes.Buffer
			if _, err := audioTagWriters[format](f, &updated, map[string][]string{"title": {"晨雾·新版"}}, nil); err != nil {
				t.Fatal(err)
			}
			if !bytes.Contains(updated.Bytes(), cover) || !bytes.Contains(updated.Bytes(), []byte(fields["lyrics"][0])) {
				t.Fatal("text edit lost embedded artwork or lyrics")
			}
			// Clearing must remove both physical tags, without writing blank
			// frames that cause another edit on the next preview.
			clearTags := writebackTags(object{"version": nil, "part_number": nil}, format, nil)
			if changed, err := writer(f, nil, clearTags, nil); err != nil || !slices.Equal(changed, []string{"partnumber", "subtitle"}) {
				t.Fatalf("clear preview %v %v", changed, err)
			}
			cleared, err := os.Create(filepath.Join(t.TempDir(), example))
			if err != nil {
				t.Fatal(err)
			}
			defer cleared.Close()
			if _, err = writer(f, cleared, clearTags, nil); err != nil {
				t.Fatal(err)
			}
			read := readMusicAudioTags(cleared, format, nil)
			if read.first("subtitle", "version", "tit3", "partnumber") != "" || read.first("title") != "晨雾" {
				t.Fatalf("unexpected tags after clearing: %v", read.native)
			}
			if changes, err := writer(cleared, nil, clearTags, nil); err != nil || len(changes) != 0 || pcm(cleared.Name()) != old {
				t.Fatalf("clear was not idempotent or changed samples: %v %v", changes, err)
			}
		})
	}
}

func TestFLACPreservesUnknownBlocks(t *testing.T) {
	f, err := os.Open("../tests/fixtures/audio/silence.flac")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	blocks, err := readFLACBlocks(f, func(byte) bool { return true })
	if err != nil {
		t.Fatal(err)
	}
	data := []byte("fLaC")
	offset := 4
	add := func(kind byte, b []byte) {
		data = append(data, kind, byte(len(b)>>16), byte(len(b)>>8), byte(len(b)))
		data = append(data, b...)
	}
	for _, block := range blocks {
		offset += len(block) + 3
		if block[0] != 4 {
			add(block[0], block[1:])
		}
	}
	custom := []string{"CUSTOM_NOTE=keep", "ReplayGain_TRACK_GAIN=-4.2 dB", "ARTISTS=previous", "vErSiOn=剪辑版", "TIT3=outdated"}
	b := binary.LittleEndian.AppendUint32([]byte{0, 0, 0, 0}, uint32(len(custom)))
	for _, tag := range custom {
		b = binary.LittleEndian.AppendUint32(b, uint32(len(tag)))
		b = append(b, tag...)
	}
	add(4, b)
	back := []byte{0, 0, 0, 4, 1, 2, 3}
	add(128|6, back)
	track, err := os.ReadFile(f.Name())
	if err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(t.TempDir(), "input.flac")
	if err = os.WriteFile(file, append(data, track[offset:]...), 0600); err != nil {
		t.Fatal(err)
	}
	src, err := os.Open(file)
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	cover, err := os.ReadFile("../tests/fixtures/audio/cover.png")
	if err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	tags := map[string][]string{"artists": {"A", "B"}, "composer": {"C", "D"}, "genre": {"X", "Y"}, "subtitle": {"剪辑版"}}
	if _, err = writeFLACTags(src, &out, tags, cover); err != nil {
		t.Fatal(err)
	}
	native := flacMusicTags(bytes.NewReader(out.Bytes()))
	if len(native["version"]) > 0 || len(native["tit3"]) > 0 {
		t.Fatalf("legacy version tag retained: %v", native)
	}
	for k, v := range tags {
		if !slices.Equal(native[k], v) {
			t.Errorf("%s: %v", k, native[k])
		}
	}
	for _, raw := range [][]byte{blocks[0][1:], back, []byte(custom[0]), []byte(custom[1]), cover} {
		if !bytes.Contains(out.Bytes(), raw) {
			t.Fatalf("lost block (%d bytes)", len(raw))
		}
	}
	if !bytes.HasSuffix(out.Bytes(), track[offset:]) {
		t.Fatal("audio frames changed")
	}
}
