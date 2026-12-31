package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"maps"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

func (s *server) scanMusicTrack(ctx context.Context, id string, t trackRecord) (bool, error) {
	storage, release, _, err := s.musicStorageRoot(ctx, t.LibraryID)
	if err != nil {
		return false, err
	}
	defer release()
	f, err := storage.Open(t.RelativePath)
	if err != nil {
		return false, err
	}
	defer f.Close()
	before, err := f.Stat()
	if err != nil || !before.Mode().IsRegular() {
		return false, errors.New("managed_copy_unavailable")
	}
	format := strings.TrimPrefix(strings.ToLower(filepath.Ext(t.RelativePath)), ".")
	nativeInfo, nativeErr := probeAudioNative(f, before.Size(), format)
	var probe probeResult
	if nativeErr == nil {
		probe = nativeInfo.toProbeResult()
	} else {
		probeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
		defer cancel()
		cmd := exec.CommandContext(probeCtx, "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", "/dev/fd/3")
		cmd.ExtraFiles = []*os.File{f}
		raw, err := cmd.Output()
		if err != nil {
			return false, errors.New("audio_probe_failed")
		}
		if err := json.Unmarshal(raw, &probe); err != nil {
			return false, err
		}
		duration, err := strconv.ParseFloat(probe.Format.Duration, 64)
		if err != nil || duration <= 0 || duration > 86400 {
			return false, errors.New("audio_probe_failed")
		}
		nativeInfo.Duration = duration
		nativeInfo.BitRate, _ = strconv.Atoi(probe.Format.BitRate)
		for _, stream := range probe.Streams {
			if stream.Type == "audio" {
				nativeInfo.Channels = stream.Channels
				nativeInfo.SampleRate, _ = strconv.Atoi(stream.SampleRate)
				nativeInfo.Codec = stream.Codec
				break
			}
		}
		if nativeInfo.Channels < 1 {
			return false, errors.New("audio_probe_failed")
		}
	}
	duration := nativeInfo.Duration
	channels, rate, codec := nativeInfo.Channels, nativeInfo.SampleRate, nativeInfo.Codec
	tags := readMusicAudioTags(f, format, probe.Format.Tags)
	if len(nativeInfo.Tags) > 0 && len(tags.native) == 0 {
		tags.native = nativeInfo.Tags
	}
	after, err := f.Stat()
	if err != nil || after.Size() != before.Size() || !after.ModTime().Equal(before.ModTime()) {
		return false, errors.New("track_changed")
	}
	parsedLyrics, err := readSidecarWithTags(storage, t.RelativePath, tags.probe)
	if err != nil {
		return false, err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer tx.Rollback(ctx)
	var currentRaw []byte
	var oldSize, oldMtime int64
	var lyricVersion int
	if err = tx.QueryRow(ctx, "SELECT metadata,size_bytes,mtime_ns,lyrics_version FROM tracks WHERE id=$1 AND NOT trashed FOR UPDATE", id).Scan(&currentRaw, &oldSize, &oldMtime, &lyricVersion); err != nil {
		return false, err
	}
	if oldSize != t.Size || oldMtime != t.Mtime {
		return false, errors.New("track_changed")
	}
	var current map[string]any
	if err = json.Unmarshal(currentRaw, &current); err != nil {
		return false, err
	}
	version, observed, overrides, err := loadMetadataEdit(ctx, tx, id)
	if err != nil {
		return false, err
	}
	next := maps.Clone(observed)
	tags.observe(next, stringField(current, "relative_path"), t.RelativePath)
	beforeFields := map[string]any{}
	afterFields := map[string]any{}
	for key := range metadataArrays {
		beforeFields[key] = observed[key]
		afterFields[key] = next[key]
	}
	for key := range metadataStrings {
		beforeFields[key] = observed[key]
		afterFields[key] = next[key]
	}
	for key := range metadataNumbers {
		beforeFields[key] = observed[key]
		afterFields[key] = next[key]
	}
	beforeFields["external_ids"], afterFields["external_ids"] = observed["external_ids"], next["external_ids"]
	beforeFields["title_source"] = observed["title_source"]
	afterFields["title_source"] = next["title_source"]
	a, _ := json.Marshal(beforeFields)
	b, _ := json.Marshal(afterFields)
	changed := !bytes.Equal(a, b)
	current["status"] = "available"
	current["duration_ms"] = int64(duration * 1000)
	current["size_bytes"] = before.Size()
	current["sample_rate"] = rate
	current["channels"] = channels
	current["codec"] = codec
	bitrate := nativeInfo.BitRate
	current["bitrate_kbps"] = bitrate / 1000
	if _, err = tx.Exec(ctx, "UPDATE tracks SET metadata=$2,size_bytes=$3,mtime_ns=$4 WHERE id=$1", id, current, before.Size(), before.ModTime().UnixNano()); err != nil {
		return false, err
	}
	if changed {
		_, err = tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed`, id, version, next, overrides)
		if err != nil {
			return false, err
		}
		if _, err = saveMetadataEdit(ctx, tx, id, version, overrides, t); err != nil {
			return false, err
		}
	}
	var previous []byte
	var override *string
	var overrideVersion *int
	err = tx.QueryRow(ctx, `SELECT CASE WHEN o.lyrics_version=t.lyrics_version THEN o.observed ELSE t.lyrics END,o.text,o.lyrics_version FROM tracks t LEFT JOIN music_lyric_overrides o ON o.track_id=t.id WHERE t.id=$1`, id).Scan(&previous, &override, &overrideVersion)
	if err != nil {
		return false, err
	}
	var nextLyrics any
	if parsedLyrics != nil {
		nextLyrics = parsedLyrics
	}
	newLyrics, _ := json.Marshal(nextLyrics)
	oldLyrics := previous
	if len(oldLyrics) == 0 {
		oldLyrics = []byte("null")
	}
	var oldValue, newValue any
	_ = json.Unmarshal(oldLyrics, &oldValue)
	_ = json.Unmarshal(newLyrics, &newValue)
	oldLyrics, _ = json.Marshal(oldValue)
	newLyrics, _ = json.Marshal(newValue)
	if !bytes.Equal(oldLyrics, newLyrics) {
		var existing struct {
			Source string `json:"source"`
		}
		_ = json.Unmarshal(oldLyrics, &existing)
		if override != nil && overrideVersion != nil && *overrideVersion == lyricVersion {
			if _, err = tx.Exec(ctx, `UPDATE music_lyric_overrides SET observed=$2,lyrics_version=$3 WHERE track_id=$1`, id, coalesceLyrics(nextLyrics), lyricVersion+1); err != nil {
				return false, err
			}
			_, err = tx.Exec(ctx, "UPDATE tracks SET lyrics_version=lyrics_version+1 WHERE id=$1", id)
		} else if existing.Source != "online" {
			_, err = tx.Exec(ctx, "UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1", id, nextLyrics)
		}
		if err != nil {
			return false, err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return false, err
	}
	s.invalidateCatalogCache()
	return changed || before.Size() != oldSize || before.ModTime().UnixNano() != oldMtime, nil
}
func coalesceLyrics(value any) any {
	if value == nil {
		return noneMusicLyrics()
	}
	return value
}

// Use the same field mapping for a verified replacement and a later full scan.
func (tags musicAudioTags) observe(next map[string]any, originalPath, managedPath string) {
	title := tags.first("title")
	titleSource := "tag"
	if title == "" {
		source := originalPath
		if source == "" {
			source = filepath.Base(managedPath)
		}
		title = strings.TrimSuffix(filepath.Base(source), filepath.Ext(source))
		titleSource = "filename"
	}
	artist, albumArtist := tags.first("artist"), tags.first("album_artist")
	if albumArtist == "" {
		albumArtist = artist
	}
	artists, albumArtists := tags.artistLists()
	if len(albumArtists) == 0 {
		albumArtists = artists
	}
	number := func(key string) any {
		value, _, _ := strings.Cut(tags.first(key), "/")
		n, err := strconv.Atoi(value)
		if err == nil && n > 0 {
			return n
		}
		return nil
	}
	next["title"], next["title_source"], next["artists"], next["album"], next["album_artists"], next["track_number"], next["disc_number"] = title, titleSource, artists, tags.first("album"), albumArtists, number("track"), number("disc")
	for key, value := range tags.details() {
		next[key] = value
	}
	next["artist_credit"], next["album_artist_credit"] = artist, albumArtist
}
