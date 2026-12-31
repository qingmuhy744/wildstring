package main

import (
	"bytes"
	"encoding/binary"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func mp4TestFile(t *testing.T, data []byte) *os.File {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.m4a")
	if err := os.WriteFile(path, data, 0600); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { f.Close() })
	return f
}

// Reading only the first data box loses freeform lists. Check the complete
// values, date precision and the high bytes of trkn/disk without ffprobe.
func TestWriteMP4TagsRoundTrip(t *testing.T) {
	base := filepath.Join("..", "tests", "fixtures", "audio")
	audio, err := os.ReadFile(filepath.Join(base, "silence.m4a"))
	if err != nil {
		t.Fatal(err)
	}
	cover, err := os.ReadFile(filepath.Join(base, "cover.png"))
	if err != nil {
		t.Fatal(err)
	}
	src := mp4TestFile(t, audio)
	tags := map[string][]string{
		"title": {"新曲"}, "artist": {"甲 feat. 乙"}, "artists": {"甲", "乙"},
		"album": {"新专辑"}, "album_artist": {"AC/DC"}, "albumartists": {"AC/DC", "丁"},
		"composer": {"A; B", "C"}, "lyricist": {"丁", "戊"}, "genre": {"Rock", "Jazz"},
		"date": {"2026-03-05"}, "track": {"256/999"}, "disc": {"2/300"},
		"compilation": {"1"}, "lyrics": {"一行\n又一行"},
	}
	want := append(slices.Collect(maps.Keys(tags)), "cover")
	slices.Sort(want)
	preview, err := writeMP4Tags(src, nil, tags, cover)
	if err != nil || !slices.Equal(preview, want) {
		t.Fatalf("preview %v, %v", preview, err)
	}
	var out bytes.Buffer
	changes, err := writeMP4Tags(src, &out, tags, cover)
	if err != nil || !slices.Equal(changes, preview) {
		t.Fatalf("write %v, %v", changes, err)
	}
	result := mp4TestFile(t, out.Bytes())
	read := readMusicAudioTags(result, "m4a", nil)
	for key, values := range tags {
		if got := read.list(key); !slices.Equal(got, values) {
			t.Errorf("%s: got %q, want %q", key, got, values)
		}
	}
	if read.first("\xa9too") == "" || read.first("\xa9too") != readMusicAudioTags(src, "mp4", nil).first("\xa9too") {
		t.Error("lost encoder")
	}
	info, err := probeAudioNative(result, int64(out.Len()), "m4a")
	if err != nil || !bytes.Equal(info.CoverData, cover) || info.Lyrics != tags["lyrics"][0] {
		t.Fatalf("probe lost cover or lyrics: %v", err)
	}
	if preview, err = writeMP4Tags(result, nil, tags, cover); err != nil || len(preview) != 0 {
		t.Fatalf("repeat preview %v, %v", preview, err)
	}
	// Editing just the number must not clear an existing total.
	out.Reset()
	tags["compilation"] = []string{"0"}
	tags["track"] = []string{"257"}
	tags["disc"] = []string{"2"}
	changes, err = writeMP4Tags(result, &out, tags, cover)
	if err != nil || !slices.Equal(changes, []string{"compilation", "track"}) {
		t.Fatalf("change number and compilation %v, %v", changes, err)
	}
	next := readMusicAudioTags(bytes.NewReader(out.Bytes()), "m4a", nil)
	if next.first("compilation") != "0" || next.first("track") != "257/999" || next.first("disc") != "2/300" {
		t.Fatalf("lost compilation or totals: %v", next.native)
	}
	noOp := mp4TestFile(t, out.Bytes())
	out.Reset()
	if changes, err = writeMP4Tags(noOp, &out, tags, cover); err != nil || len(changes) > 0 || out.Len() != 0 {
		t.Fatalf("repeat write %v, %v, %d bytes", changes, err, out.Len())
	}
}

// A larger front-loaded moov must not shift stco/co64 targets. A later edit
// must reuse the relocated moov rather than leave a new hole each time.
func TestWriteMP4FastStart(t *testing.T) {
	ftyp := mp4Atom("ftyp", []byte("M4A \x00\x00\x00\x00M4A "))
	mdat := mp4Atom("mdat", []byte("unchanged audio"))
	moov := mp4Atom("moov", mp4Atom("trak", []byte("unchanged offsets")))
	for _, tc := range []struct {
		name      string
		padding   []byte
		wantFront bool
	}{
		{"grow", nil, false},
		{"reuse", mp4Atom("free", make([]byte, 200)), true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			audio := bytes.Join([][]byte{ftyp, moov, tc.padding, mdat}, nil)
			size := 0
			for _, title := range []string{"first", "again"} {
				var out bytes.Buffer
				_, err := writeMP4Tags(mp4TestFile(t, audio), &out, map[string][]string{"title": {title}}, nil)
				if err != nil {
					t.Fatal(err)
				}
				if bytes.Index(out.Bytes(), mdat) != bytes.Index(audio, mdat) || !bytes.Contains(out.Bytes(), moov[8:]) {
					t.Fatal("media moved or trak changed")
				}
				if front := bytes.Index(out.Bytes(), []byte("moov")) < bytes.Index(out.Bytes(), mdat); front != tc.wantFront {
					t.Fatalf("unexpected moov location: front=%t", front)
				}
				if size > 0 && out.Len() != size {
					t.Fatalf("same length edit grew %d to %d", size, out.Len())
				}
				audio, size = out.Bytes(), out.Len()
				if got := readMusicAudioTags(bytes.NewReader(audio), "m4a", nil).first("title"); got != title {
					t.Fatalf("got %q", got)
				}
			}
		})
	}
}

func TestWriteMP4PreservesOtherMetadata(t *testing.T) {
	text := func(v string) []byte { return mp4Atom("data", []byte{0, 0, 0, 1, 0, 0, 0, 0}, []byte(v)) }
	custom := mp4Atom("----", mp4Atom("mean", make([]byte, 4), []byte("other.vendor")), mp4Atom("name", make([]byte, 4), []byte("ARTISTS")), text("private"))
	version := func(mean string) []byte {
		return mp4Atom("----", mp4Atom("mean", make([]byte, 4), []byte(mean)), mp4Atom("name", make([]byte, 4), []byte("VERSION")), text("Studio"))
	}
	vendorVersion := version("com.serato.dj")
	oldVersion := version("com.apple.iTunes")
	opaque := mp4Atom("abcd", []byte("opaque"))
	unknown := mp4Atom("data", []byte{0, 0, 0, 27, 0, 0, 0, 0}, []byte("bitmap"))
	front := mp4Atom("data", []byte{0, 0, 0, 13, 0, 0, 0, 0}, []byte("front"))
	secondary := mp4Atom("data", []byte{0, 0, 0, 13, 0, 0, 0, 0}, []byte("second image"))
	translation := mp4Atom("data", []byte{0, 0, 0, 1, 0, 0, 0, 1}, []byte("translation"))
	secondLyric := text("another version")
	ilst := mp4Atom("ilst", custom, vendorVersion, oldVersion, opaque, mp4Atom("covr", unknown, front, secondary), mp4Atom("\xa9lyr", text("old lyric"), translation, secondLyric))
	meta := mp4Atom("meta", make([]byte, 4), ilst)
	base := append(mp4Atom("mdat", []byte("audio")), mp4Atom("moov", mp4Atom("trak"), mp4Atom("udta", meta))...)
	tags := map[string][]string{"artists": {"first", "second"}, "lyrics": {"new lyric"}, "subtitle": {"Studio"}}
	var out bytes.Buffer
	cover := []byte("\xff\xd8\xffnew image")
	if _, err := writeMP4Tags(mp4TestFile(t, base), &out, tags, cover); err != nil {
		t.Fatal(err)
	}
	for _, keep := range [][]byte{custom, vendorVersion, opaque, unknown, secondary, translation, secondLyric} {
		if bytes.Count(out.Bytes(), keep) != 1 {
			t.Errorf("lost or duplicated %q", keep)
		}
	}
	if bytes.Contains(out.Bytes(), oldVersion) || readMusicAudioTags(bytes.NewReader(out.Bytes()), "m4a", nil).first("subtitle") != "Studio" {
		t.Fatal("expected only canonical iTunes subtitle")
	}
	if bytes.Contains(out.Bytes(), front) || bytes.Contains(out.Bytes(), text("old lyric")) {
		t.Fatal("left behind previous front cover or lyric")
	}
	if changes, err := writeMP4Tags(mp4TestFile(t, out.Bytes()), nil, tags, cover); err != nil || len(changes) > 0 {
		t.Fatalf("repeat preview %v, %v", changes, err)
	}
}

func TestWriteMP4RejectsUnsafeLayouts(t *testing.T) {
	mdat := mp4Atom("mdat", []byte("audio"))
	moov := mp4Atom("moov", mp4Atom("trak"))
	base := append(mdat, moov...)
	mdta := mp4Atom("meta", make([]byte, 4), mp4Atom("hdlr", make([]byte, 8), []byte("mdta")))
	openEnded := bytes.Clone(mdat)
	binary.BigEndian.PutUint32(openEnded, 0)
	for name, raw := range map[string][]byte{
		"truncated":       base[:len(base)-1],
		"fragmented":      append(base, mp4Atom("moof")...),
		"multiple movies": append(base, moov...),
		"keyed metadata":  append(mdat, mp4Atom("moov", mp4Atom("trak"), mp4Atom("udta", mdta))...),
		"open ended":      append(moov, openEnded...),
	} {
		if _, err := writeMP4Tags(mp4TestFile(t, raw), nil, map[string][]string{"title": {"title"}}, nil); err == nil {
			t.Errorf("accepted %s", name)
		}
	}
	if _, err := writeMP4Tags(mp4TestFile(t, base), nil, map[string][]string{"track": {"65536/99999"}}, nil); err == nil {
		t.Error("accepted overflowing trkn")
	}
}
