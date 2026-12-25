package main

import (
	"io"
	"strconv"
	"strings"
	"time"
)

type musicAudioTags struct {
	probe  map[string]string
	native map[string][]string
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
	}
	for key, values := range tags.native {
		tags.native[key] = uniqueMusicTagValues(values)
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

func musicTagValue(tags map[string]string, names ...string) string {
	for _, name := range names {
		if value := strings.TrimSpace(tags[name]); value != "" {
			return value
		}
	}
	return ""
}
func musicTagNumber(value string) any {
	value, _, _ = strings.Cut(value, "/")
	n, err := strconv.Atoi(strings.TrimSpace(value))
	if err != nil || n < 1 || n > 99999 {
		return nil
	}
	return n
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
func musicDetailedTags(tags map[string]string) map[string]any {
	return (musicAudioTags{probe: tags}).details()
}

func (tags musicAudioTags) details() map[string]any {
	detail := map[string]any{}
	for field, names := range map[string][]string{"composers": {"composer"}, "lyricists": {"lyricist", "writer"}, "arrangers": {"arranger"}, "vocalists": {"vocalist"}, "genres": {"genre"}, "tags": {"tags"}} {
		detail[field] = tags.list(names...)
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
