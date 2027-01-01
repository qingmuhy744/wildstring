package main

import (
	"context"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

type musicAlbumArtistScanKey struct{ source *os.Root }

type musicAlbumArtistScan struct {
	dirs     sync.Map // directory -> func() map[album]ambiguous
	readTags func(context.Context, *os.File, int64, string) (musicAudioTags, error)
}

func withMusicAlbumArtistScan(ctx context.Context, source *os.Root) context.Context {
	return context.WithValue(ctx, musicAlbumArtistScanKey{source}, &musicAlbumArtistScan{readTags: readMusicReviewTags})
}

func musicAlbumArtistAmbiguous(ctx context.Context, source *os.Root, name string, tags musicAudioTags) bool {
	album := tags.first("album")
	if album == "" || tags.first("album_artist", "albumartist", "albumartists") != "" {
		return false
	}
	scan, _ := ctx.Value(musicAlbumArtistScanKey{source}).(*musicAlbumArtistScan)
	if scan == nil {
		// Single-file checks can stop at the first conflicting credit.
		single := musicAlbumArtistScan{readTags: readMusicReviewTags}
		return single.scanDir(ctx, source, name, tags, album)[album]
	}
	load, _ := scan.dirs.LoadOrStore(filepath.Dir(name), sync.OnceValue(func() map[string]bool {
		return scan.scanDir(ctx, source, name, tags, "")
	}))
	return load.(func() map[string]bool)()[album]
}

func (scan *musicAlbumArtistScan) scanDir(ctx context.Context, source *os.Root, name string, tags musicAudioTags, target string) map[string]bool {
	dir := filepath.Dir(name)
	entries, err := fs.ReadDir(source.FS(), dir)
	if err != nil {
		return nil
	}
	// Keep only the ambiguous albums after this pass, not the full audio tags.
	first := map[string]string{}
	ambiguous := map[string]bool{}
	for _, entry := range entries {
		if !entry.Type().IsRegular() || strings.HasPrefix(entry.Name(), ".") {
			continue
		}
		ext := strings.ToLower(filepath.Ext(entry.Name()))
		if ext != ".mp3" && ext != ".flac" && ext != ".m4a" {
			continue
		}
		path := filepath.Join(dir, entry.Name())
		observed := tags
		if path != name {
			file, err := source.Open(path)
			if err != nil {
				continue
			}
			format := strings.TrimPrefix(ext, ".")
			if st, statErr := file.Stat(); statErr == nil {
				observed, err = scan.readTags(ctx, file, st.Size(), format)
			} else {
				observed = readMusicAudioTags(file, format, nil)
			}
			file.Close()
			if err != nil {
				continue
			}
		}
		album := observed.first("album")
		if album == "" || ambiguous[album] || target != "" && album != target {
			continue
		}
		names, _ := observed.artistLists()
		credit := strings.Join(names, "\x00")
		if artist, ok := first[album]; !ok {
			first[album] = credit
		} else if artist != credit {
			ambiguous[album] = true
			if target != "" {
				break
			}
		}
	}
	return ambiguous
}
