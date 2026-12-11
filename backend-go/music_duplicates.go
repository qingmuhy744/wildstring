package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

// A second source with identical bytes can share the already managed track when
// it carries no separate portable metadata or track-specific lyric sidecar.
func (s *server) duplicateMusicSource(ctx context.Context, source, storage *os.Root, library, name string, info os.FileInfo) (string, error) {
	folder := musicAlbumFolder(name)
	if _, err := source.Lstat(filepath.Join(folder, portableDir, "manifest.json")); err == nil || !errors.Is(err, fs.ErrNotExist) {
		return "", nil
	}
	stem := strings.TrimSuffix(filepath.Base(name), filepath.Ext(name))
	entries, err := fs.ReadDir(source.FS(), filepath.Dir(name))
	if err != nil {
		return "", err
	}
	for _, entry := range entries {
		for _, ext := range []string{".lrc", ".lryc", ".txt"} {
			if strings.EqualFold(entry.Name(), stem+ext) {
				return "", nil
			}
		}
	}
	file, err := source.Open(name)
	if err != nil {
		return "", err
	}
	defer file.Close()
	hash := sha256.New()
	if _, err = io.Copy(hash, file); err != nil {
		return "", err
	}
	after, err := file.Stat()
	if err != nil || after.Size() != info.Size() || !after.ModTime().Equal(info.ModTime()) {
		return "", errors.New("source_changed")
	}
	digest := hex.EncodeToString(hash.Sum(nil))
	rows, err := s.db.Query(ctx, `SELECT id,relative_path FROM tracks WHERE library_id=$1 AND source_sha256=$2 AND NOT trashed AND metadata->>'status'='available' ORDER BY id`, library, digest)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	missing := false
	for rows.Next() {
		var id, path string
		if err = rows.Scan(&id, &path); err != nil {
			return "", err
		}
		managed, err := storage.Open(path)
		if errors.Is(err, fs.ErrNotExist) {
			missing = true
			continue
		}
		if err != nil {
			return "", err
		}
		sum := sha256.New()
		_, copyErr := io.Copy(sum, managed)
		stat, statErr := managed.Stat()
		managed.Close()
		if copyErr != nil {
			return "", copyErr
		}
		if statErr == nil && stat.Mode().IsRegular() && hex.EncodeToString(sum.Sum(nil)) == digest {
			return id, nil
		}
	}
	if err := rows.Err(); err != nil {
		return "", err
	}
	if missing {
		return "", errors.New("managed_copy_missing")
	}
	return "", nil
}
