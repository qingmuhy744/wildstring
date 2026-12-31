package main

import (
	"bytes"
	"encoding/binary"
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func id3TestFile(t *testing.T, data []byte) *os.File {
	t.Helper()
	path := filepath.Join(t.TempDir(), "tagged.mp3")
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

func TestWriteID3Tags(t *testing.T) {
	audio, err := os.ReadFile("../tests/fixtures/audio/silence.mp3")
	if err != nil {
		t.Fatal(err)
	}
	audio = audio[10+synchsafeMusicSize(audio[6:]):]
	cover, err := os.ReadFile("../tests/fixtures/audio/cover.png")
	if err != nil {
		t.Fatal(err)
	}
	for _, version := range []byte{3, 4} {
		t.Run(map[byte]string{3: "v2.3", 4: "v2.4"}[version], func(t *testing.T) {
			var frames []byte
			frame := func(id, data string) {
				frames = append(frames, id...)
				if version == 3 {
					frames = binary.BigEndian.AppendUint32(frames, uint32(len(data)))
				} else {
					frames = append(frames, id3Size(len(data))...)
				}
				frames = append(frames, 0, 0)
				frames = append(frames, data...)
			}
			// Long v2.3 payloads need a new synchsafe size but identical contents.
			kept := map[string]string{
				"TXXX": "\x00My custom field\x00" + string(bytes.Repeat([]byte{'x'}, 160)),
				"UFID": "http://musicbrainz.org\x00an-id",
				"SYLT": "\x00eng\x02\x01\x00Time\x00\x00\x00\x00\x07",
				"XABC": "\xff\x01opaque",
				"APIC": "\x00image/jpeg\x00\x04back\x00back image",
				"USLT": "\x00eng\x00Translation",
				"TALB": "\x00Unselected album",
				"TIT2": "\x00Same title\x00",
			}
			for id, payload := range kept {
				frame(id, payload)
			}
			frame("APIC", "\x00image/jpeg\x00\x03front\x00old front")
			frame("USLT", "\x00und\x00old lyrics")
			frame("USLT", "\x00undnotes\x00extra lyrics")
			frame("TXXX", "\x00ARTISTS\x00old credit")
			frame("TXXX", "\x00Arranger\x00legacy custom credit")
			frame("TXXX", "\x00version\x00old edition")
			frame("TXXX", "\x00PartNumber\x004")
			frame("TIT3", "\x00Studio")
			people := "TIPL"
			if version == 3 {
				people = "IPLS"
				frame("TYER", "\x001990")
			}
			frame(people, "\x00producer\x00A\x00Arranger\x00old arranger\x00engineer\x00B\x00")
			frames = append(frames, make([]byte, 23)...)
			header := append([]byte{'I', 'D', '3', version, 0, 0}, id3Size(len(frames))...)
			src := id3TestFile(t, bytes.Join([][]byte{header, frames, audio}, nil))
			tags := map[string][]string{
				"title": {"Same title"}, "artists": {"甲", "AC/DC"}, "albumartists": {"乙", "丙"},
				"arranger": {"丁", "戊"}, "compilation": {"0"}, "date": {"2001-02"},
				"lyrics": {"新歌词\n第二行"}, "subtitle": {"Studio"}, "partnumber": {"3"},
			}
			want := []string{"albumartists", "arranger", "artists", "compilation", "cover", "date", "lyrics", "partnumber", "subtitle"}
			preview, err := writeID3Tags(src, nil, tags, cover)
			if err != nil || !slices.Equal(preview, want) {
				t.Fatalf("preview %v, %v", preview, err)
			}
			var dst bytes.Buffer
			changed, err := writeID3Tags(src, &dst, tags, cover)
			if err != nil || !slices.Equal(changed, preview) {
				t.Fatalf("write %v, %v", changed, err)
			}
			out := dst.Bytes()
			if string(out[:6]) != "ID3\x04\x00\x00" || !bytes.Equal(out[10+synchsafeMusicSize(out[6:]):], audio) {
				t.Fatal("wrong ID3 version or altered MPEG stream")
			}
			result := id3TestFile(t, out)
			got := readMusicAudioTags(result, "mp3", nil)
			for key, values := range tags {
				if !slices.Equal(got.native[key], values) {
					t.Errorf("%s: got %q, want %q", key, got.native[key], values)
				}
			}
			info, err := probeMP3Native(result, int64(len(out)))
			if err != nil || info.Lyrics != tags["lyrics"][0] || !bytes.Equal(info.CoverData, cover) {
				t.Fatalf("cover or lyrics not selected, lyrics %q, err %v", info.Lyrics, err)
			}
			kept["TIPL"] = "\x03producer\x00A\x00engineer\x00B\x00arranger\x00丁\x00arranger\x00戊"
			kept["TDRC"] = "\x032001-02"
			kept["TIT3"] = "\x03Studio"
			for id, payload := range kept {
				header := append(append([]byte(id), id3Size(len(payload))...), 0, 0)
				if !bytes.Contains(out, append(header, payload...)) {
					t.Errorf("missing %s payload", id)
				}
			}
			for _, old := range []string{"old credit", "old front", "old lyrics", "old arranger", "old edition", "PartNumber\x004", "1990"} {
				if bytes.Contains(out, []byte(old)) {
					t.Errorf("stale %q retained", old)
				}
			}
			if !bytes.Contains(out, []byte("undnotes\x00extra lyrics")) {
				t.Error("lost described lyric")
			}
			if !bytes.Contains(out, []byte("Arranger\x00legacy custom credit")) {
				t.Error("lost custom field shadowed by TIPL")
			}
			if again, err := writeID3Tags(result, nil, tags, cover); err != nil || len(again) != 0 {
				t.Fatalf("repeat preview %v, %v", again, err)
			}
		})
	}
}

func TestWriteID3NumbersKeepTotals(t *testing.T) {
	src, err := os.Open("../tests/fixtures/audio/silence.mp3")
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	tags := map[string][]string{"track": {"3"}, "disc": {"2"}}
	var dst bytes.Buffer
	if _, err := writeID3Tags(src, &dst, tags, nil); err != nil {
		t.Fatal(err)
	}
	result := id3TestFile(t, dst.Bytes())
	got := readMusicAudioTags(result, "mp3", nil)
	if got.first("track") != "3/8" || got.first("disc") != "2/2" {
		t.Fatalf("lost track or disc total: %v", got.native)
	}
	if again, err := writeID3Tags(result, nil, tags, nil); err != nil || len(again) != 0 {
		t.Fatalf("repeat preview %v, %v", again, err)
	}
}

func TestWriteID3RefusesUnsafeTags(t *testing.T) {
	for name, data := range map[string]string{
		"version":      "ID3\x02\x00\x00\x00\x00\x00\x00",
		"extended":     "ID3\x04\x00\x40\x00\x00\x00\x00",
		"flags":        "ID3\x04\x00\x00\x00\x00\x00\x0bTIT2\x00\x00\x00\x01\x00\x04a",
		"overrun":      "ID3\x04\x00\x00\x00\x00\x00\x0bTIT2\x00\x00\x00\x07\x00\x00a",
		"padding":      "ID3\x04\x00\x00\x00\x00\x00\x03\x00\x00x",
		"wrong format": "fLaC\x01\x02\x03\x04",
	} {
		t.Run(name, func(t *testing.T) {
			src := id3TestFile(t, []byte(data+"\xff\xfb\x50\x00"))
			var dst bytes.Buffer
			if _, err := writeID3Tags(src, &dst, map[string][]string{"title": {"New"}}, nil); err == nil || dst.Len() > 0 {
				t.Fatalf("unexpected rewrite: err %v, %d bytes", err, dst.Len())
			}
		})
	}
}
