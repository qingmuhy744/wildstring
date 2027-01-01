package main

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func musicAlbumArtistFixture(t *testing.T) (*os.Root, func(name, album, artists, albumArtist string) musicAudioTags) {
	t.Helper()
	source, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { source.Close() })
	audio, err := os.Open("../tests/fixtures/audio/silence.mp3")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { audio.Close() })
	return source, func(name, album, artists, albumArtist string) musicAudioTags {
		t.Helper()
		var out bytes.Buffer
		_, err := writeID3Tags(audio, &out, map[string][]string{
			"album": {album}, "artist": strings.Split(artists, ";"), "album_artist": {albumArtist},
		}, nil)
		if err != nil {
			t.Fatal(err)
		}
		if err := source.WriteFile(name, out.Bytes(), 0600); err != nil {
			t.Fatal(err)
		}
		return readMusicAudioTags(bytes.NewReader(out.Bytes()), "mp3", nil)
	}
}

// Mixed albums in one folder must agree with a standalone check for each track.
func TestMusicAlbumArtistScan(t *testing.T) {
	source, write := musicAlbumArtistFixture(t)
	if err := source.Mkdir("child", 0700); err != nil {
		t.Fatal(err)
	}
	tracks := []struct {
		path, album, artists, albumArtist string
		want                              bool
	}{
		{"a.mp3", "Solo", "甲", "", false},
		{"b.MP3", "Solo", "甲", "", false},
		{"c.mp3", "solo", "乙", "", false},
		{"d.mp3", "Mix", "Band", "", true},
		{"e.mp3", "Mix", "band", "", true},
		{"f.mp3", "Duo", "甲;乙", "", true},
		{"g.mp3", "Duo", "乙;甲", "", true},
		{"h.mp3", "Credits", "甲", "", true},
		{"i.mp3", "Credits", "乙", "Various", false},
		{"j.mp3", "Incomplete", "", "", true},
		{"k.mp3", "Incomplete", "甲", "", true},
		{"l.mp3", "", "甲", "", false},
		{"child/song.mp3", "Mix", "丙", "", false},
	}
	tags := map[string]musicAudioTags{}
	for _, track := range tracks {
		tags[track.path] = write(track.path, track.album, track.artists, track.albumArtist)
	}
	write(".hidden.mp3", "Solo", "乙", "")
	write("ignored.wav", "Solo", "乙", "")
	if err := source.Symlink(".hidden.mp3", "link.mp3"); err != nil {
		t.Fatal(err)
	}
	ctx := withMusicAlbumArtistScan(t.Context(), source)
	for _, track := range tracks {
		single := musicAlbumArtistAmbiguous(t.Context(), source, track.path, tags[track.path])
		cached := musicAlbumArtistAmbiguous(ctx, source, track.path, tags[track.path])
		if single != track.want || cached != single {
			t.Errorf("%s: standalone %v, cached %v, want %v", track.path, single, cached, track.want)
		}
	}
	write("b.MP3", "Solo", "乙", "")
	next := withMusicAlbumArtistScan(t.Context(), source)
	if musicAlbumArtistAmbiguous(ctx, source, "a.mp3", tags["a.mp3"]) ||
		!musicAlbumArtistAmbiguous(next, source, "a.mp3", tags["a.mp3"]) {
		t.Fatal("album observations must be scoped to one scan")
	}
}

// Simultaneous first checks must share a single directory pass, even on failed probes.
func TestMusicAlbumArtistScanReadCount(t *testing.T) {
	for _, n := range []int{16, 128} {
		t.Run(fmt.Sprint(n), func(t *testing.T) {
			source, write := musicAlbumArtistFixture(t)
			tracks := map[string]musicAudioTags{}
			for i := range n {
				name := fmt.Sprintf("%03d.mp3", i)
				album, artist := "Solo", "甲"
				if i >= n/2 {
					album, artist = "Mix", fmt.Sprint(i%2)
				}
				tracks[name] = write(name, album, artist, "")
			}
			if err := source.WriteFile("broken.flac", nil, 0600); err != nil {
				t.Fatal(err)
			}
			var mu sync.Mutex
			reads := map[string]int{}
			scan := &musicAlbumArtistScan{readTags: func(ctx context.Context, f *os.File, size int64, format string) (musicAudioTags, error) {
				name := filepath.Base(f.Name())
				mu.Lock()
				reads[name]++
				mu.Unlock()
				return readMusicReviewTags(ctx, f, size, format)
			}}
			ctx := context.WithValue(t.Context(), musicAlbumArtistScanKey{source}, scan)
			for _, key := range []string{"album_artist", "ALBUMARTIST", "albumartists"} {
				musicAlbumArtistAmbiguous(ctx, source, "000.mp3", readMusicAudioTags(nil, "", map[string]string{"ALBUM": "Solo", key: "甲"}))
			}
			if len(reads) != 0 {
				t.Fatal("explicit album artist triggered sibling reads")
			}
			var wg sync.WaitGroup
			for name, tags := range tracks {
				wg.Go(func() {
					if got := musicAlbumArtistAmbiguous(ctx, source, name, tags); got != (tags.first("album") == "Mix") {
						t.Errorf("%s: ambiguous = %v", name, got)
					}
				})
			}
			wg.Wait()
			// One supplied tag replaces one probe, and the damaged file adds one.
			if len(reads) != n || reads["broken.flac"] != 1 {
				t.Fatalf("expected %d distinct sibling reads including broken.flac, got %v", n, reads)
			}
			for name, count := range reads {
				if count != 1 {
					t.Errorf("%s probed %d times", name, count)
				}
			}
		})
	}
}
