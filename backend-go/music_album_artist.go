package main

import (
	"context"
	"encoding/json"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

func musicAlbumArtistAmbiguous(ctx context.Context, source *os.Root, name string, tags musicAudioTags) bool {
	album := tags.first("album")
	if album == "" || tags.first("album_artist", "albumartist", "albumartists") != "" {
		return false
	}
	entries, err := fs.ReadDir(source.FS(), filepath.Dir(name))
	if err != nil {
		return false
	}
	artists := map[string]bool{}
	for _, entry := range entries {
		if !entry.Type().IsRegular() || strings.HasPrefix(entry.Name(), ".") {
			continue
		}
		ext := strings.ToLower(filepath.Ext(entry.Name()))
		if ext != ".mp3" && ext != ".flac" && ext != ".m4a" {
			continue
		}
		path := filepath.Join(filepath.Dir(name), entry.Name())
		observed := tags
		if path != name {
			file, err := source.Open(path)
			if err != nil {
				continue
			}
			format := strings.TrimPrefix(ext, ".")
			var probe probeResult
			if st, statErr := file.Stat(); statErr == nil {
				if native, nativeErr := probeAudioNative(file, st.Size(), format); nativeErr == nil {
					probe = native.toProbeResult()
					_, _ = file.Seek(0, io.SeekStart)
				} else {
					_, _ = file.Seek(0, io.SeekStart)
					probeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
					cmd := exec.CommandContext(probeCtx, "ffprobe", "-v", "error", "-show_format", "-of", "json", "/dev/fd/3")
					cmd.ExtraFiles = []*os.File{file}
					raw, err := cmd.Output()
					cancel()
					if err != nil || json.Unmarshal(raw, &probe) != nil {
						file.Close()
						continue
					}
					_, _ = file.Seek(0, io.SeekStart)
				}
			}
			observed = readMusicAudioTags(file, format, probe.Format.Tags)
			file.Close()
		}
		if observed.first("album") != album {
			continue
		}
		names, _ := observed.artistLists()
		artists[strings.Join(names, "\x00")] = true
		if len(artists) > 1 {
			return true
		}
	}
	return false
}
