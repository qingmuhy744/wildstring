package main

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

// Organize a newly imported managed copy without touching its source.
func organizeImportedMusic(ctx context.Context, tx pgx.Tx, media, library, id, oldPath, digest string) (func(bool), error) {
	var metadata []byte
	if err := tx.QueryRow(ctx, `SELECT metadata FROM tracks WHERE id=$1`, id).Scan(&metadata); err != nil {
		return nil, err
	}
	desired, _ := suggestedMusicPath(library, trackRecord{RelativePath: oldPath, Metadata: metadata})
	storage, err := os.OpenRoot(media)
	if err != nil {
		return nil, err
	}
	closeRoot := true
	defer func() {
		if closeRoot {
			storage.Close()
		}
	}()
	if err = storage.MkdirAll(filepath.Dir(desired), 0700); err != nil {
		return nil, err
	}
	oldStem := strings.TrimSuffix(oldPath, filepath.Ext(oldPath))
	sidecars := []string{}
	for _, ext := range []string{".lrc", ".lryc", ".txt"} {
		if _, e := storage.Lstat(oldStem + ext); e == nil {
			sidecars = append(sidecars, ext)
		} else if !errors.Is(e, fs.ErrNotExist) {
			return nil, e
		}
	}
	var linked []string
	var destination string
	for _, length := range []int{0, 8, 16, 32, 64} {
		candidate := desired
		if length > 0 {
			ext := filepath.Ext(desired)
			candidate = strings.TrimSuffix(desired, ext) + fmt.Sprintf(" [%s]", digest[:length]) + ext
		}
		names := []struct{ old, new string }{{oldPath, candidate}}
		stem := strings.TrimSuffix(candidate, filepath.Ext(candidate))
		for _, ext := range sidecars {
			names = append(names, struct{ old, new string }{oldStem + ext, stem + ext})
		}
		made := []string{}
		var attempt error
		for _, entry := range names {
			if attempt = storage.Link(entry.old, entry.new); attempt != nil {
				break
			}
			made = append(made, entry.new)
		}
		if attempt == nil {
			linked = made
			destination = candidate
			break
		}
		for _, path := range made {
			_ = storage.Remove(path)
		}
		if !errors.Is(attempt, fs.ErrExist) {
			return nil, attempt
		}
	}
	if destination == "" {
		return nil, failure(409, "managed_path_conflict")
	}
	if _, err = tx.Exec(ctx, `UPDATE tracks SET relative_path=$2 WHERE id=$1`, id, destination); err != nil {
		for _, path := range linked {
			_ = storage.Remove(path)
		}
		return nil, err
	}
	closeRoot = false
	return func(committed bool) {
		defer storage.Close()
		if !committed {
			for _, path := range linked {
				_ = storage.Remove(path)
			}
			return
		}
		_ = storage.Remove(oldPath)
		for _, ext := range sidecars {
			_ = storage.Remove(oldStem + ext)
		}
	}, nil
}
