package main

import (
	"context"
	"errors"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"syscall"
)

func bookDevice(info fs.FileInfo) (uint64, bool) {
	value := reflect.ValueOf(info.Sys())
	if !value.IsValid() {
		return 0, false
	}
	if value.Kind() == reflect.Pointer {
		if value.IsNil() {
			return 0, false
		}
		value = value.Elem()
	}
	if value.Kind() != reflect.Struct {
		return 0, false
	}
	field := value.FieldByName("Dev")
	if !field.IsValid() {
		return 0, false
	}
	switch field.Kind() {
	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		return field.Uint(), true
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		return uint64(field.Int()), true
	}
	return 0, false
}
func preflightBookHardlink(media string, sources []bookSource) error {
	target, err := os.Stat(media)
	if err != nil {
		return err
	}
	targetDev, ok := bookDevice(target)
	if !ok {
		return failure(422, "hardlink_not_supported")
	}
	for _, source := range sources {
		info, err := os.Stat(source.Root)
		if err != nil {
			return failure(422, "hardlink_not_supported")
		}
		sourceDev, ok := bookDevice(info)
		if !ok {
			return failure(422, "hardlink_not_supported")
		}
		if sourceDev != targetDev {
			return failure(422, "hardlink_cross_device")
		}
		root, err := os.OpenRoot(source.Root)
		if err != nil {
			return failure(422, "hardlink_not_supported")
		}
		var sample string
		err = fs.WalkDir(root.FS(), ".", func(name string, entry fs.DirEntry, e error) error {
			if e != nil {
				return e
			}
			if entry.IsDir() {
				if name != "." && strings.HasPrefix(entry.Name(), ".") {
					return fs.SkipDir
				}
				return nil
			}
			if entry.Type().IsRegular() && (bookAudioExtension(strings.ToLower(filepath.Ext(name))) || strings.EqualFold(filepath.Ext(name), ".epub") || strings.EqualFold(filepath.Ext(name), ".txt")) {
				sample = name
				return fs.SkipAll
			}
			return nil
		})
		root.Close()
		if err != nil {
			return failure(422, "hardlink_not_supported")
		}
		if sample != "" {
			suffix, err := driveRandom(12)
			if err != nil {
				return err
			}
			targetPath := filepath.Join(media, ".book-link-test-"+suffix)
			err = os.Link(filepath.Join(source.Root, sample), targetPath)
			if err != nil {
				if errors.Is(err, syscall.EXDEV) {
					return failure(422, "hardlink_cross_device")
				}
				return failure(422, "hardlink_not_supported")
			}
			_ = os.Remove(targetPath)
		}
	}
	return nil
}
func safeBookHardlink(source *os.Root, sourceName, target string, opened *os.File) error {
	before, err := opened.Stat()
	if err != nil {
		return err
	}
	err = os.Link(filepath.Join(source.Name(), sourceName), target)
	created := err == nil
	if err != nil && !errors.Is(err, fs.ErrExist) {
		if errors.Is(err, syscall.EXDEV) {
			return failure(422, "hardlink_cross_device")
		}
		return failure(422, "hardlink_not_supported")
	}
	after, err := os.Lstat(target)
	if err != nil || !after.Mode().IsRegular() || !os.SameFile(before, after) {
		if created {
			_ = os.Remove(target)
		}
		return failure(409, "book_scan_file_unavailable")
	}
	return nil
}
func (s *server) bookStorageRoot(ctx context.Context, library string) (*os.Root, func(), error) {
	var configured string
	if err := s.db.QueryRow(ctx, `SELECT managed_root FROM book_libraries WHERE id=$1`, library).Scan(&configured); err != nil {
		return nil, nil, err
	}
	if configured == "" {
		return s.media, func() {}, nil
	}
	actual, err := filepath.EvalSymlinks(configured)
	if err != nil || actual != configured {
		return nil, nil, failure(503, "library_storage_unavailable")
	}
	root, err := os.OpenRoot(configured)
	if err != nil {
		return nil, nil, failure(503, "library_storage_unavailable")
	}
	return root, func() { root.Close() }, nil
}
func (s *server) validateBookDestination(r *http.Request, raw string, sources []bookSource, exclude string) (string, error) {
	if !filepath.IsAbs(raw) {
		return "", failure(422, "library_destination_invalid")
	}
	clean := filepath.Clean(raw)
	if clean != raw {
		return "", failure(422, "library_destination_invalid")
	}
	info, err := os.Lstat(clean)
	missing := errors.Is(err, fs.ErrNotExist)
	if missing {
		parent, err := filepath.EvalSymlinks(filepath.Dir(clean))
		if err != nil || parent != filepath.Dir(clean) {
			return "", failure(422, "library_destination_invalid")
		}
	} else {
		if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return "", failure(422, "library_destination_invalid")
		}
		actual, err := filepath.EvalSymlinks(clean)
		if err != nil || actual != clean {
			return "", failure(422, "library_destination_invalid")
		}
		entries, err := os.ReadDir(clean)
		if err != nil || len(entries) != 0 {
			return "", failure(422, "library_destination_not_empty")
		}
	}
	media, err := filepath.EvalSymlinks(s.media.Name())
	if err != nil {
		return "", err
	}
	media, err = filepath.Abs(media)
	if err != nil {
		return "", err
	}
	if bookPathsOverlap(clean, media) {
		return "", failure(422, "library_destination_overlap")
	}
	web := environment("WILDSTRING_WEB_DIR", "../frontend/web/dist")
	if web, err = filepath.Abs(web); err == nil {
		if actualWeb, e := filepath.EvalSymlinks(web); e == nil && bookPathsOverlap(clean, actualWeb) {
			return "", failure(422, "library_destination_overlap")
		}
	}
	for _, source := range sources {
		if bookPathsOverlap(clean, source.Root) {
			return "", failure(422, "library_destination_overlap")
		}
	}
	rows, err := s.db.Query(r.Context(), `SELECT root FROM book_sources UNION ALL SELECT root FROM music_sources UNION ALL SELECT managed_root FROM book_libraries WHERE managed_root<>'' AND id<>$1 UNION ALL SELECT managed_root FROM music_library_storage WHERE managed_root<>'' UNION ALL SELECT recovery->>'old_root' FROM music_migration_jobs WHERE state->>'status'='completed' AND coalesce(recovery->>'old_root','')<>''`, exclude)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	for rows.Next() {
		var other string
		if err = rows.Scan(&other); err != nil {
			return "", err
		}
		if bookPathsOverlap(clean, other) {
			return "", failure(422, "library_destination_overlap")
		}
	}
	if rows.Err() != nil {
		return "", rows.Err()
	}
	if missing {
		if err = os.Mkdir(clean, 0700); err != nil {
			return "", failure(422, "library_destination_invalid")
		}
	}
	return clean, nil
}
