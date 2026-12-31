package main

import (
	"encoding/binary"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"golang.org/x/text/encoding/unicode"
)

func TestEditionOverrides(t *testing.T) {
	for _, value := range []any{nil, "", "  "} {
		fields := object{"version": value, "part_number": nil}
		if err := validateMusicOverrides(fields); err != nil || fields["version"] != nil || fields["part_number"] != nil || len(fields) != 2 {
			t.Errorf("clear %q: %v %v", value, fields, err)
		}
	}
	version := strings.Repeat("版", 80)
	fields := object{"version": " " + version + " ", "part_number": json.Number("999"), "track_number": json.Number("1000")}
	if err := validateMusicOverrides(fields); err != nil || fields["version"] != version || fields["part_number"] != 999 || fields["track_number"] != 1000 {
		t.Fatalf("boundary values: %v %v", fields, err)
	}
	for _, invalid := range []object{
		{"version": version + "版"}, {"version": "A\x00B"}, {"version": 1},
		{"part_number": json.Number("0")}, {"part_number": json.Number("1000")},
		{"part_number": json.Number("1.5")}, {"part_number": "1"},
		{"split_source_id": "forged"}, {"split_children": []any{"forged"}},
	} {
		if err := validateMusicOverrides(invalid); err == nil {
			t.Errorf("accepted invalid overrides: %v", invalid)
		}
	}
}

// An ordinary parenthesized song name must not get grouped with another title.
func TestMusicEditionObservation(t *testing.T) {
	for _, suffix := range []string{"(纯享版)", "（Live 纯享版）", "[人工纯享版]", "【人工剪辑】", "［剪辑版］", "(纯享剪辑)", "(隐藏曲)", "(隐藏彩蛋)"} {
		tags := readMusicAudioTags(nil, "", map[string]string{"title": "她 (你) " + suffix})
		observed := object{}
		tags.observe(observed, "她（剪辑版）.flac", "")
		if observed["title"] != "她 (你)" || observed["version"] != strings.Trim(suffix, "()（）[]【】［］") {
			t.Errorf("suffix %s: %v", suffix, observed)
		}
	}
	for _, title := range []string{"她 (你)", "她（Live）", "她 [重制版]", "(隐藏彩蛋)", "她 (纯享版) 续", "她【纯享版)"} {
		observed := object{"version": "Previous", "part_number": 2}
		readMusicAudioTags(nil, "", map[string]string{"title": title}).observe(observed, "", "other.mp3")
		if observed["title"] != title || observed["version"] != nil || observed["part_number"] != nil {
			t.Errorf("changed ordinary title %s: %v", title, observed)
		}
	}
	for _, key := range []string{"SUBTITLE", "VERSION", "TIT3"} {
		observed := object{}
		readMusicAudioTags(nil, "", map[string]string{"title": "她 (纯享版)", key: "专辑版", "PARTNUMBER": "3", "TRACKNUMBER": "2/8"}).observe(observed, "01-1.她(隐藏曲).flac", "")
		if observed["title"] != "她 (纯享版)" || observed["version"] != "专辑版" || observed["part_number"] != 3 || observed["track_number"] != 2 {
			t.Errorf("explicit %s lost: %v", key, observed)
		}
	}
	for _, path := range []string{"01-1.她（剪辑版）.flac", "folder/01.1.她（剪辑版）.mp3"} {
		observed := object{}
		musicAudioTags{}.observe(observed, path, "unrelated.mp3")
		if observed["title"] != "她" || observed["title_source"] != "filename" || observed["version"] != "剪辑版" || observed["track_number"] != 1 || observed["part_number"] != 1 {
			t.Errorf("filename %s: %v", path, observed)
		}
	}
	observed := object{}
	readMusicAudioTags(nil, "", map[string]string{"title": "她 (你)", "PARTNUMBER": "1000"}).observe(observed, "", "她【隐藏曲】.flac")
	if observed["title"] != "她 (你)" || observed["version"] != "隐藏曲" || observed["part_number"] != nil {
		t.Errorf("filename fallback: %v", observed)
	}
}

func TestRepeatedMusicTagsImportAndScan(t *testing.T) {
	if _, err := exec.LookPath("ffprobe"); err != nil {
		t.Skip("ffprobe unavailable")
	}
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('tags','Tag fixture')"); err != nil {
		t.Fatal(err)
	}
	for _, format := range []string{"flac", "mp3"} {
		t.Run(format, func(t *testing.T) {
			audio, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence."+format))
			if err != nil {
				t.Fatal(err)
			}
			if format == "flac" {
				comments := []string{
					"TITLE=First Title", "TITLE=Second Title", "ALBUM=Tag Fixture",
					"VERSION=人工剪辑", "PARTNUMBER=2",
					"ARTIST=Credited Artist", "ARTISTS=甲;乙", "ARTISTS=丙", "ARTISTS=丙",
					"ALBUMARTIST=First Credit", "ALBUMARTIST=Second Credit",
					"COMPOSER=Composer; One", "COMPOSER=Composer Two",
				}
				block := binary.LittleEndian.AppendUint32(nil, 0)
				block = binary.LittleEndian.AppendUint32(block, uint32(len(comments)))
				for _, comment := range comments {
					block = binary.LittleEndian.AppendUint32(block, uint32(len(comment)))
					block = append(block, comment...)
				}
				streamInfoEnd := 8 + int(audio[5])<<16 + int(audio[6])<<8 + int(audio[7])
				commentEnd := streamInfoEnd + 4 + int(audio[streamInfoEnd+1])<<16 + int(audio[streamInfoEnd+2])<<8 + int(audio[streamInfoEnd+3])
				header := []byte{4, byte(len(block) >> 16), byte(len(block) >> 8), byte(len(block))}
				retagged := append([]byte{}, audio[:streamInfoEnd]...)
				retagged = append(retagged, header...)
				retagged = append(retagged, block...)
				audio = append(retagged, audio[commentEnd:]...)
			} else {
				encodeSize := func(size int) []byte {
					return []byte{byte(size >> 21 & 0x7f), byte(size >> 14 & 0x7f), byte(size >> 7 & 0x7f), byte(size & 0x7f)}
				}
				frames := []struct{ id, value string }{
					{"TIT2", "First Title\x00Second Title"},
					{"TIT3", "人工剪辑"},
					{"TXXX", "PARTNUMBER\x002"},
					{"TALB", "Tag Fixture"},
					{"TPE1", "Credited Artist"},
					{"TXXX", "Artists\x00甲;乙\x00丙\x00丙"},
					{"TPE2", "First Credit\x00Second Credit"},
					{"TCOM", "Composer; One\x00Composer Two"},
				}
				var tag []byte
				for _, frame := range frames {
					payload, err := unicode.UTF16(unicode.LittleEndian, unicode.UseBOM).NewEncoder().Bytes([]byte(frame.value))
					if err != nil {
						t.Fatal(err)
					}
					tag = append(tag, frame.id...)
					tag = append(tag, encodeSize(len(payload)+1)...)
					tag = append(tag, 0, 0, 1)
					tag = append(tag, payload...)
				}
				header := append([]byte{'I', 'D', '3', 4, 0, 0}, encodeSize(len(tag))...)
				originalTagSize := int(audio[6])<<21 | int(audio[7])<<14 | int(audio[8])<<7 | int(audio[9])
				audio = append(append(header, tag...), audio[10+originalTagSize:]...)
			}
			dir := t.TempDir()
			name := "fixture." + format
			if err := os.WriteFile(filepath.Join(dir, name), audio, 0600); err != nil {
				t.Fatal(err)
			}
			if err := importMusic(ctx, s.db, s.media.Name(), "tags", dir); err != nil {
				t.Fatal(err)
			}
			id := importID("tags", dir, name)
			track := trackRecord{LibraryID: "tags"}
			check := func() {
				t.Helper()
				var actual struct {
					Title             string   `json:"title"`
					Version           string   `json:"version"`
					Part              int      `json:"part_number"`
					ArtistCredit      string   `json:"artist_credit"`
					AlbumArtistCredit string   `json:"album_artist_credit"`
					Artists           []string `json:"artists"`
					AlbumArtists      []string `json:"album_artists"`
					Composers         []string `json:"composers"`
				}
				var search string
				err := s.db.QueryRow(ctx, "SELECT relative_path,size_bytes,mtime_ns,metadata,search_text FROM tracks WHERE id=$1", id).Scan(
					&track.RelativePath, &track.Size, &track.Mtime, &actual, &search,
				)
				if err != nil {
					t.Fatal(err)
				}
				if actual.Title != "First Title" || actual.Version != "人工剪辑" || actual.Part != 2 ||
					actual.ArtistCredit != "Credited Artist" || actual.AlbumArtistCredit != "First Credit" ||
					!reflect.DeepEqual(actual.Artists, []string{"甲;乙", "丙"}) ||
					!reflect.DeepEqual(actual.AlbumArtists, []string{"First Credit", "Second Credit"}) ||
					!reflect.DeepEqual(actual.Composers, []string{"Composer; One", "Composer Two"}) {
					t.Fatalf("incorrect repeated tags: %+v", actual)
				}
				if !strings.Contains(search, "丙") || !strings.Contains(search, "composer two") {
					t.Fatalf("repeated values missing from search: %q", search)
				}
			}
			check()
			// Force a new observation. Saving it must leave the split links
			// on the effective metadata, outside the editable field list.
			link := object{"split_source_id": "master"}
			if format == "mp3" {
				link = object{"split_children": []string{"one", "two"}}
			}
			if _, err := s.db.Exec(ctx, `UPDATE tracks SET metadata=(metadata-'version'-'part_number')||$2::jsonb WHERE id=$1`, id, link); err != nil {
				t.Fatal(err)
			}
			if changed, err := s.scanMusicTrack(ctx, id, track); err != nil || !changed {
				t.Fatalf("rescan did not restore version and part: %t %v", changed, err)
			}
			if err := importMusic(ctx, s.db, s.media.Name(), "tags", dir); err != nil {
				t.Fatal(err)
			}
			var preserved bool
			if err := s.db.QueryRow(ctx, `SELECT metadata @> $2::jsonb FROM tracks WHERE id=$1`, id, link).Scan(&preserved); err != nil || !preserved {
				t.Fatalf("lost split link: %v %v", link, err)
			}
			check()
		})
	}
}
