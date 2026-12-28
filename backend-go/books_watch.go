package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

func (s *server) runBookWatches(ctx context.Context) {
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			_ = s.scanBookWatches(ctx)
		}
	}
}
func (s *server) scanBookWatches(ctx context.Context) error {
	rows, err := s.db.Query(ctx, `SELECT id,library_id,root,watch_snapshot FROM book_sources WHERE watch_enabled AND library_id IN (SELECT id FROM book_libraries WHERE mode='family') ORDER BY id`)
	if err != nil {
		return err
	}
	type watch struct {
		id, library, root string
		snapshot          *string
	}
	watches := []watch{}
	for rows.Next() {
		var v watch
		if err = rows.Scan(&v.id, &v.library, &v.root, &v.snapshot); err != nil {
			rows.Close()
			return err
		}
		watches = append(watches, v)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, item := range watches {
		if err = ctx.Err(); err != nil {
			return err
		}
		actual, err := filepath.EvalSymlinks(item.root)
		if err != nil || actual != item.root || bookPathsOverlap(actual, s.media.Name()) {
			continue
		}
		var patterns []string
		if err = s.db.QueryRow(ctx, `SELECT ignore_patterns FROM book_libraries WHERE id=$1`, item.library).Scan(&patterns); err != nil {
			return err
		}
		root, err := os.OpenRoot(item.root)
		if err != nil {
			continue
		}
		entries := []string{}
		err = fs.WalkDir(root.FS(), ".", func(name string, entry fs.DirEntry, walkErr error) error {
			if walkErr != nil {
				return walkErr
			}
			if err := ctx.Err(); err != nil {
				return err
			}
			if entry.IsDir() {
				if name != "." && strings.HasPrefix(entry.Name(), ".") {
					return fs.SkipDir
				}
				return nil
			}
			if !entry.Type().IsRegular() || strings.HasPrefix(entry.Name(), ".") {
				return nil
			}
			if bookPatternMatches(name, patterns) {
				return nil
			}
			ext := strings.ToLower(filepath.Ext(name))
			if ext != ".epub" && ext != ".txt" && ext != ".pdf" && ext != ".jpg" && ext != ".jpeg" && ext != ".png" && ext != ".webp" && !isBookAudioSuffix(ext) {
				return nil
			}
			info, err := entry.Info()
			if err != nil {
				return err
			}
			entries = append(entries, fmt.Sprintf("%s\x00%d\x00%d", name, info.Size(), info.ModTime().UnixNano()))
			return nil
		})
		root.Close()
		if err != nil {
			continue
		}
		sort.Strings(entries)
		sum := sha256.Sum256([]byte(strings.Join(entries, "\x00")))
		snapshot := hex.EncodeToString(sum[:])
		if item.snapshot != nil && *item.snapshot != snapshot {
			request, err := http.NewRequestWithContext(ctx, "POST", "http://localhost/api/v1/book-libraries/"+url.PathEscape(item.library)+"/scan?source_id="+url.QueryEscape(item.id), nil)
			if err != nil {
				return err
			}
			request.SetPathValue("library", item.library)
			response := httptest.NewRecorder()
			if err = s.scanBookLibrary(response, request, user{Profile: "owner"}); err != nil || response.Code != 200 {
				continue
			}
			var result struct {
				Errors int `json:"errors"`
			}
			if json.Unmarshal(response.Body.Bytes(), &result) != nil || result.Errors != 0 {
				continue
			}
		}
		_, err = s.db.Exec(ctx, `UPDATE book_sources SET watch_snapshot=$2 WHERE id=$1`, item.id, snapshot)
		if err != nil {
			return err
		}
	}
	return nil
}
