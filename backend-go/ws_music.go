package main

import (
	"errors"
	"fmt"
	"io/fs"
	"net/url"
	"os"
	"path/filepath"
	"strings"
)

type wsSong struct {
	path, relative, lyrics string
}

func wsMusicFiles(input string) ([]wsSong, error) {
	info, err := os.Stat(input)
	if err != nil {
		return nil, err
	}
	root := input
	if !info.IsDir() {
		root = filepath.Dir(input)
	}
	var songs []wsSong
	lyrics := map[string]string{}
	err = filepath.WalkDir(input, func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if !entry.Type().IsRegular() {
			return nil
		}
		ext := strings.ToLower(filepath.Ext(name))
		rel, err := filepath.Rel(root, name)
		if err != nil {
			return err
		}
		switch ext {
		case ".lrc", ".lryc", ".txt":
			if info.IsDir() {
				lyrics[strings.ToLower(name)] = name
				return nil
			}
		default:
			if ext == ".wav" || mediaTypes[strings.TrimPrefix(ext, ".")].media == "" {
				return nil
			}
		}
		songs = append(songs, wsSong{path: name, relative: filepath.ToSlash(rel)})
		return nil
	})
	if err != nil {
		return nil, err
	}
	if len(songs) == 0 {
		return nil, errors.New("no supported music files")
	}
	for i, song := range songs {
		stem := strings.ToLower(strings.TrimSuffix(song.path, filepath.Ext(song.path)))
		for _, ext := range []string{".lrc", ".lryc", ".txt"} {
			if file := lyrics[stem+ext]; file != "" {
				songs[i].lyrics = file
				break
			}
		}
	}
	return songs, nil
}

func (c wsClient) music(input, library string, opts map[string]string) (object, error) {
	songs, err := wsMusicFiles(input)
	if err != nil {
		return nil, err
	}
	endpoint := "/manage/library/upload?library_id=" + url.QueryEscape(library)
	results := make([]object, 0, len(songs))
	failed, imported := 0, 0
	for i, song := range songs {
		fields := map[string]string{"relative_path": song.relative, "override_artist": opts["--artist"], "override_album": opts["--album"]}
		doc, err := c.upload(endpoint, song.path, song.lyrics, fields)
		if err != nil {
			failed++
			doc = object{"status": "failed", "error": strings.ReplaceAll(err.Error(), c.token, "[redacted]")}
		} else if doc["status"] == "imported" {
			imported++
		}
		line := fmt.Sprintf("[%d/%d] %q %v", i+1, len(songs), song.relative, doc["status"])
		fmt.Fprintln(c.progress, strings.ReplaceAll(line, c.token, "[redacted]"))
		results = append(results, object{"file": song.relative, "id": doc["id"], "status": doc["status"], "error": doc["error"], "lyrics": song.lyrics != ""})
	}
	summary := object{"total": len(songs), "imported": imported, "failed": failed, "items": results}
	if opts["--auto-scan"] != "" && imported > 0 {
		scan, err := c.tool("submit_library_task", object{"library_id": library, "kind": "scan", "full": false})
		if err != nil {
			return summary, fmt.Errorf("uploads finished, scan failed: %w", err)
		}
		summary["scan"] = scan
	}
	if failed > 0 {
		return summary, fmt.Errorf("%d upload(s) failed", failed)
	}
	return summary, nil
}
