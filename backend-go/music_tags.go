package main

import (
	"io"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/dhowden/tag"
)

type musicAudioTags struct {
	probe  map[string]string
	native map[string][]string
}

func readDhowdenTags(file io.ReaderAt) map[string][]string {
	if file == nil {
		return nil
	}
	rs, ok := file.(io.ReadSeeker)
	if !ok {
		return nil
	}
	pos, _ := rs.Seek(0, io.SeekCurrent)
	defer func() { _, _ = rs.Seek(pos, io.SeekStart) }()
	_, _ = rs.Seek(0, io.SeekStart)
	m, err := tag.ReadFrom(rs)
	if err != nil || m == nil {
		return nil
	}
	out := map[string][]string{}
	add := func(k, v string) {
		v = strings.TrimSpace(v)
		if v != "" {
			out[k] = append(out[k], v)
		}
	}
	add("title", m.Title())
	add("artist", m.Artist())
	add("album", m.Album())
	add("album_artist", m.AlbumArtist())
	add("composer", m.Composer())
	add("genre", m.Genre())
	add("comment", m.Comment())
	if y := m.Year(); y > 0 {
		add("date", strconv.Itoa(y))
	}
	if tr, total := m.Track(); tr > 0 {
		add("track", strconv.Itoa(tr))
		if total > 0 {
			add("tracktotal", strconv.Itoa(total))
		}
	}
	if d, total := m.Disc(); d > 0 {
		add("disc", strconv.Itoa(d))
		if total > 0 {
			add("disctotal", strconv.Itoa(total))
		}
	}
	for rawKey, rawVal := range m.Raw() {
		key := strings.ToLower(strings.TrimSpace(rawKey))
		switch v := rawVal.(type) {
		case string:
			add(key, v)
		case []string:
			for _, item := range v {
				add(key, item)
			}
		}
	}
	return out
}

func readMusicAudioTags(file io.ReaderAt, format string, probe map[string]string) musicAudioTags {
	tags := musicAudioTags{probe: make(map[string]string, len(probe))}
	for key, value := range probe {
		tags.probe[strings.ToLower(key)] = strings.TrimSpace(value)
	}
	switch format {
	case "flac":
		tags.native = flacMusicTags(file)
	case "mp3":
		tags.native = id3MusicTags(file)
	case "ogg", "opus":
		tags.native = oggMusicTags(file)
		if len(tags.native) == 0 {
			tags.native = readDhowdenTags(file)
		}
	case "m4a", "mp4":
		if mp4, err := readMP4MusicFile(file); err == nil {
			tags.native = mp4.values
		}
	}
	if len(tags.native) == 0 && file != nil {
		tags.native = readDhowdenTags(file)
	}
	for key, values := range tags.native {
		tags.native[key] = uniqueMusicTagValues(values)
	}
	// Preserve embedded lyrics into probe map for readSidecarWithTags when ffprobe is skipped.
	for _, key := range []string{"syncedlyrics", "lyrics", "unsyncedlyrics", "unsynced lyrics"} {
		if tags.probe[key] == "" {
			if vals := tags.native[key]; len(vals) > 0 {
				tags.probe[key] = vals[0]
			}
		}
	}
	if tags.probe["lyrics"] == "" {
		for _, alt := range []string{"©lyr", "\xa9lyr", "uslt"} {
			if vals := tags.native[alt]; len(vals) > 0 {
				tags.probe["lyrics"] = vals[0]
				break
			}
		}
	}
	return tags
}

func uniqueMusicTagValues(values []string) []string {
	out := []string{}
	seen := map[string]bool{}
	for _, value := range values {
		value = strings.TrimSpace(strings.TrimPrefix(strings.ToValidUTF8(value, "\ufffd"), "\ufeff"))
		value = strings.ReplaceAll(value, "\x00", "")
		if value != "" && !seen[value] {
			seen[value] = true
			out = append(out, value)
		}
	}
	return out
}

func musicTagList(value string) []string {
	return uniqueMusicTagValues(strings.Split(value, ";"))
}

func (tags musicAudioTags) first(names ...string) string {
	for _, name := range names {
		if values := tags.native[name]; len(values) > 0 {
			return values[0]
		}
		if value := tags.probe[name]; value != "" {
			return value
		}
	}
	return ""
}

func (tags musicAudioTags) list(names ...string) []string {
	for _, name := range names {
		if values := tags.native[name]; len(values) > 0 {
			return values
		}
		if value := tags.probe[name]; value != "" {
			return musicTagList(value)
		}
	}
	return []string{}
}

func (tags musicAudioTags) artistLists() (artists, albumArtists []string) {
	artists = tags.list("artists")
	if len(artists) == 0 {
		artists = tags.native["artist"]
		if len(artists) == 0 {
			artists = uniqueMusicTagValues([]string{tags.probe["artist"]})
		}
	}
	albumArtists = tags.list("albumartists")
	if len(albumArtists) == 0 {
		albumArtists = tags.native["album_artist"]
		if len(albumArtists) == 0 {
			albumArtists = uniqueMusicTagValues([]string{tags.probe["album_artist"]})
		}
	}
	return artists, albumArtists
}

func musicTagNumber(value string) any {
	value, _, _ = strings.Cut(value, "/")
	n, err := strconv.Atoi(strings.TrimSpace(value))
	if err != nil || n < 1 || n > 99999 {
		return nil
	}
	return n
}

var musicPartPrefix = regexp.MustCompile(`^([0-9]{1,5})[-.]([0-9]{1,3})\.\s*(.+)$`)

func musicBracketSuffix(title string) (string, string) {
	title = strings.TrimSpace(title)
	for _, pair := range [][2]string{{"(", ")"}, {"（", "）"}, {"[", "]"}, {"［", "］"}, {"【", "】"}} {
		body, ok := strings.CutSuffix(title, pair[1])
		if !ok {
			continue
		}
		start := strings.LastIndex(body, pair[0])
		if start < 0 || strings.TrimSpace(body[:start]) == "" {
			break
		}
		if suffix := strings.TrimSpace(body[start+len(pair[0]):]); suffix != "" {
			return strings.TrimSpace(body[:start]), suffix
		}
	}
	return title, ""
}

func musicVersionSuffix(title string) (string, string) {
	name, version := musicBracketSuffix(title)
	switch version {
	case "纯享版", "Live 纯享版", "人工纯享版", "人工剪辑", "剪辑版", "纯享剪辑", "隐藏曲", "隐藏彩蛋":
		return name, version
	}
	return title, ""
}

// Use the source name for fallbacks, even after a managed copy is reorganized.
func (tags musicAudioTags) observeTrack(next map[string]any, path string) {
	stem := strings.TrimSpace(strings.TrimSuffix(filepath.Base(path), filepath.Ext(path)))
	track := musicTagNumber(tags.first("track", "tracknumber"))
	part, _ := strconv.Atoi(tags.first("partnumber"))
	if match := musicPartPrefix.FindStringSubmatch(stem); match != nil {
		n, _ := strconv.Atoi(match[1])
		p, _ := strconv.Atoi(match[2])
		if n > 0 && p > 0 && strings.TrimSpace(match[3]) != "" {
			stem = strings.TrimSpace(match[3])
			if track == nil {
				track = n
			}
			if part == 0 {
				part = p
			}
		}
	}
	title, source := tags.first("title"), "tag"
	if title == "" {
		title, source = stem, "filename"
	}
	version := tags.first("subtitle", "version", "tit3")
	if version == "" {
		title, version = musicVersionSuffix(title)
		if version == "" && source == "tag" {
			_, version = musicVersionSuffix(stem)
		}
	}
	next["title"], next["title_source"] = title, source
	next["track_number"], next["disc_number"] = track, musicTagNumber(tags.first("disc", "discnumber"))
	next["version"], next["part_number"] = nil, nil
	if version != "" && utf8.RuneCountInString(version) <= musicVersionLimit {
		next["version"] = version
	}
	if part >= 1 && part <= musicPartLimit {
		next["part_number"] = part
	}
}

func musicTagDate(value string) any {
	value = strings.TrimSpace(value)
	if len(value) != 4 && len(value) != 7 && len(value) != 10 {
		return nil
	}
	full := value
	if len(full) == 4 {
		full += "-01-01"
	} else if len(full) == 7 {
		full += "-01"
	}
	if _, err := time.Parse("2006-01-02", full); err != nil {
		return nil
	}
	return value
}
func (tags musicAudioTags) details() map[string]any {
	detail := map[string]any{}
	for field, names := range map[string][]string{"composers": {"composer"}, "lyricists": {"lyricist", "writer"}, "arrangers": {"arranger"}, "vocalists": {"vocalist"}, "genres": {"genre"}, "tags": {"tags"}} {
		detail[field] = tags.list(names...)
	}
	switch strings.ToLower(tags.first("compilation")) {
	case "true", "1":
		detail["compilation"] = true
	case "false", "0":
		detail["compilation"] = false
	}
	detail["label"] = tags.first("label", "organization")
	detail["catalog_number"] = tags.first("catalognumber", "catalog_number")
	detail["release_date"] = musicTagDate(tags.first("date", "releasedate", "year"))
	detail["original_date"] = musicTagDate(tags.first("originaldate", "originalyear"))
	detail["description"] = tags.first("description", "comment")
	total := func(explicit, combined string) any {
		if v := musicTagNumber(explicit); v != nil {
			return v
		}
		_, v, ok := strings.Cut(combined, "/")
		if !ok {
			return nil
		}
		return musicTagNumber(v)
	}
	detail["track_total"] = total(tags.first("tracktotal", "totaltracks"), tags.first("track", "tracknumber"))
	detail["disc_total"] = total(tags.first("disctotal", "totaldiscs"), tags.first("disc", "discnumber"))
	ids := object{}
	for key, tag := range map[string]string{"recording": "musicbrainz_trackid", "release_track": "musicbrainz_releasetrackid", "release": "musicbrainz_albumid", "release_group": "musicbrainz_releasegroupid", "artists": "musicbrainz_artistid", "album_artists": "musicbrainz_albumartistid", "works": "musicbrainz_workid"} {
		if values := tags.list(tag); len(values) > 0 {
			if key == "artists" || key == "album_artists" || key == "works" {
				ids[key] = values
			} else {
				ids[key] = values[0]
			}
		}
	}
	detail["external_ids"] = ids
	return detail
}
