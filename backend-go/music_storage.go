package main

import (
	"context"
	"errors"
	"net/http"
	"os"
	"path/filepath"

	"github.com/jackc/pgx/v5"
)

func (s *server) musicStorageRoot(ctx context.Context, library string) (*os.Root, func(), string, error) {
	if library == "" {
		return s.media, func() {}, "copy", nil
	}
	var configured, mode string
	err := s.db.QueryRow(ctx, "SELECT managed_root,mode FROM music_library_storage WHERE library_id=$1", library).Scan(&configured, &mode)
	if errors.Is(err, pgx.ErrNoRows) {
		return s.media, func() {}, "copy", nil
	}
	if err != nil {
		return nil, nil, "", err
	}
	if configured == "" {
		return s.media, func() {}, mode, nil
	}
	actual, err := filepath.EvalSymlinks(configured)
	if err != nil || actual != configured {
		return nil, nil, "", failure(503, "library_storage_unavailable")
	}
	root, err := os.OpenRoot(configured)
	if err != nil {
		return nil, nil, "", failure(503, "library_storage_unavailable")
	}
	return root, func() { root.Close() }, mode, nil
}
func (s *server) validateMusicDestination(r *http.Request, raw string, roots []string, except string) (string, error) {
	if raw == "" {
		return "", nil
	}
	if !filepath.IsAbs(raw) || filepath.Clean(raw) != raw {
		return "", failure(422, "library_destination_invalid")
	}
	rows, err := s.db.Query(r.Context(), "SELECT managed_root FROM music_library_storage WHERE managed_root<>'' AND library_id<>$1 UNION ALL SELECT recovery->>'old_root' FROM music_migration_jobs WHERE state->>'status'='completed' AND recovery->>'old_root'<>'' UNION ALL SELECT recovery->>'old_root' FROM book_migration_jobs WHERE state->>'status'='completed' AND recovery->>'old_root'<>''", except)
	if err != nil {
		return "", err
	}
	for rows.Next() {
		var other string
		if err := rows.Scan(&other); err != nil {
			rows.Close()
			return "", err
		}
		if bookPathsOverlap(raw, other) {
			rows.Close()
			return "", failure(422, "library_destination_overlap")
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return "", err
	}
	sources := []bookSource{}
	for _, root := range roots {
		sources = append(sources, bookSource{Root: root})
	}
	return s.validateBookDestination(r, raw, sources, "")
}
func (s *server) preflightMusicHardlink(target string, roots []string) error {
	sources := []bookSource{}
	for _, root := range roots {
		sources = append(sources, bookSource{Root: root})
	}
	return preflightBookHardlink(target, sources)
}
