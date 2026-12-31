package main

import (
	"cmp"
	"context"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"reflect"
	"strings"
	"time"
)

var rebindTagFields = map[string]string{
	"subtitle": "version", "version": "version", "tit3": "version", "partnumber": "part_number",
	"title": "title", "artist": "artists", "artists": "artists", "album": "album", "albumartist": "album_artists", "albumartists": "album_artists", "album_artist": "album_artists",
	"track": "track_number", "tracknumber": "track_number", "disc": "disc_number", "discnumber": "disc_number",
	"tracktotal": "track_total", "totaltracks": "track_total", "disctotal": "disc_total", "totaldiscs": "disc_total",
	"composer": "composers", "lyricist": "lyricists", "arranger": "arrangers", "vocalist": "vocalists", "genre": "genres",
	"date": "release_date", "year": "release_date", "releasedate": "release_date", "originaldate": "original_date", "originalyear": "original_date",
	"label": "label", "organization": "label", "catalognumber": "catalog_number", "catalog_number": "catalog_number",
}

func flacProtectedBlocks(file *os.File) ([][]byte, error) {
	return readFLACBlocks(file, func(kind byte) bool {
		return kind != 0 && kind != 1 && kind != 3 && kind != 4
	})
}
func flacProbe(ctx context.Context, file *os.File) (map[string]string, string, error) {
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		return nil, "", err
	}
	c, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	cmd := exec.CommandContext(c, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", "/dev/fd/3")
	cmd.ExtraFiles = []*os.File{file}
	raw, err := cmd.Output()
	if err != nil {
		return nil, "", err
	}
	var probe struct {
		Format struct {
			Tags map[string]string `json:"tags"`
		} `json:"format"`
		Streams []struct {
			Type       string `json:"codec_type"`
			SampleRate string `json:"sample_rate"`
			Channels   int    `json:"channels"`
			Bits       int    `json:"bits_per_raw_sample,string"`
		} `json:"streams"`
	}
	if err = json.Unmarshal(raw, &probe); err != nil {
		return nil, "", err
	}
	shape := ""
	for _, stream := range probe.Streams {
		if stream.Type == "audio" {
			data, _ := json.Marshal([]any{stream.SampleRate, stream.Channels, stream.Bits})
			shape = string(data)
			break
		}
	}
	tags := map[string]string{}
	for k, v := range probe.Format.Tags {
		tags[strings.ToLower(k)] = strings.TrimSpace(v)
	}
	return tags, shape, nil
}
func flacPCMHash(ctx context.Context, file *os.File) (string, error) {
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		return "", err
	}
	c, cancel := context.WithTimeout(ctx, 120*time.Second)
	defer cancel()
	cmd := exec.CommandContext(c, "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-f", "flac", "-i", "/dev/fd/3", "-map", "0:a:0", "-c:a", "pcm_s32le", "-f", "hash", "-hash", "sha256", "-")
	cmd.ExtraFiles = []*os.File{file}
	result, err := cmd.Output()
	return strings.TrimSpace(string(result)), err
}
func musicFLACEquivalent(ctx context.Context, managed, source *os.File, effective map[string]any) (object, string) {
	oldBlocks, err := flacProtectedBlocks(managed)
	if err != nil {
		return nil, "unsupportedTags"
	}
	newBlocks, err := flacProtectedBlocks(source)
	if err != nil || !reflect.DeepEqual(oldBlocks, newBlocks) {
		return nil, "unsupportedTags"
	}
	oldTags, oldShape, err := flacProbe(ctx, managed)
	if err != nil {
		return nil, "unsupportedTags"
	}
	newTags, newShape, err := flacProbe(ctx, source)
	if err != nil || oldShape == "" || oldShape != newShape {
		return nil, "differentAudio"
	}

	keys := map[string]bool{}
	for k := range oldTags {
		keys[k] = true
	}
	for k := range newTags {
		keys[k] = true
	}
	changes := object{}
	lyricsKeys := map[string]bool{"syncedlyrics": true, "lyrics": true, "unsyncedlyrics": true, "unsynced lyrics": true}
	lyricChanged := false
	for key := range keys {
		if oldTags[key] == newTags[key] {
			continue
		}
		if key == "encoder" || strings.HasPrefix(key, "replaygain_") {
			continue
		}
		if lyricsKeys[key] {
			lyricChanged = true
			continue
		}
		field, ok := rebindTagFields[key]
		if !ok {
			switch key {
			case "musicbrainz_trackid", "musicbrainz_releasetrackid", "musicbrainz_albumid", "musicbrainz_releasegroupid", "musicbrainz_artistid", "musicbrainz_albumartistid", "musicbrainz_workid":
				field, ok = "external_ids", true
			}
		}
		if !ok {
			return nil, "unsupportedTags"
		}
		old, ok := effective[field]
		if !ok {
			return nil, "unsupportedTags"
		}
		sourceValue := newTags[key]
		if field == "version" {
			sourceValue = cmp.Or(newTags["subtitle"], newTags["version"], newTags["tit3"])
		}
		changes[field] = object{"value": old, "source": sourceValue}
		credit := ""
		if key == "artist" {
			credit = "artist_credit"
		}
		if key == "albumartist" || key == "album_artist" {
			credit = "album_artist_credit"
		}
		if credit != "" {
			if value, exists := effective[credit]; exists {
				changes[credit] = object{"value": value, "source": newTags[key]}
			}
		}
	}
	if lyricChanged {
		oldLyrics, newLyrics := []string{}, []string{}
		for key := range lyricsKeys {
			if oldTags[key] != "" {
				oldLyrics = append(oldLyrics, oldTags[key])
			}
			if newTags[key] != "" {
				newLyrics = append(newLyrics, newTags[key])
			}
		}
		if len(oldLyrics) != 1 || len(newLyrics) > 1 || portableMarkup.MatchString(oldLyrics[0]) {
			return nil, "unsupportedTags"
		}
		parsed, err := parseMusicLyrics(oldLyrics[0])
		if err != nil || parsed.Kind == "none" {
			return nil, "unsupportedTags"
		}
		var source any
		if len(newLyrics) == 1 {
			source = newLyrics[0]
		}
		changes["lyrics"] = object{"value": oldLyrics[0], "source": source}
	}
	oldPCM, err := flacPCMHash(ctx, managed)
	if err != nil {
		return nil, "differentAudio"
	}
	newPCM, err := flacPCMHash(ctx, source)
	if err != nil || oldPCM == "" || oldPCM != newPCM {
		return nil, "differentAudio"
	}
	return changes, ""
}
