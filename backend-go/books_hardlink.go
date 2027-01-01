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

	"github.com/jackc/pgx/v5"
	"golang.org/x/sys/unix"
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
	target, err := os.OpenRoot(media)
	if err != nil {
		return err
	}
	defer target.Close()
	info, err := target.Stat(".")
	if err != nil {
		return err
	}
	targetDev, ok := bookDevice(info)
	if !ok {
		return failure(422, "hardlink_not_supported")
	}
	for _, source := range sources {
		if err := probeBookHardlink(source.Root, target, targetDev); err != nil {
			return err
		}
	}
	return nil
}

func probeBookHardlink(path string, target *os.Root, targetDev uint64) error {
	source, err := os.OpenRoot(path)
	if err != nil {
		return failure(422, "hardlink_not_supported")
	}
	defer source.Close()
	info, err := source.Stat(".")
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
	var sample string
	err = fs.WalkDir(source.FS(), ".", func(name string, entry fs.DirEntry, e error) error {
		if e != nil {
			return e
		}
		if entry.IsDir() {
			if name != "." && strings.HasPrefix(entry.Name(), ".") {
				return fs.SkipDir
			}
			return nil
		}
		ext := strings.ToLower(filepath.Ext(name))
		if entry.Type().IsRegular() && (bookAudioExtension(ext) || ext == ".epub" || ext == ".txt" || ext == ".pdf") {
			sample = name
			return fs.SkipAll
		}
		return nil
	})
	if err != nil {
		return failure(422, "hardlink_not_supported")
	}
	if sample == "" {
		return nil
	}
	file, err := source.Open(sample)
	if err != nil {
		return failure(422, "hardlink_not_supported")
	}
	defer file.Close()
	suffix, err := driveRandom(12)
	if err != nil {
		return err
	}
	name := ".book-link-test-" + suffix
	if err = linkBookFile(source, sample, target, name, file); err != nil {
		return err
	}
	return target.Remove(name)
}

// Migration and music import callers provide a full managed target path.
func safeBookHardlink(source *os.Root, sourceName, target string, opened *os.File) error {
	parent := filepath.Dir(target)
	actual, err := filepath.EvalSymlinks(parent)
	if err != nil || parent != actual || filepath.Clean(target) != target {
		return failure(409, "book_managed_path_conflict")
	}
	dir, err := os.OpenRoot(parent)
	if err != nil {
		return failure(422, "hardlink_not_supported")
	}
	defer dir.Close()
	return linkBookFile(source, sourceName, dir, filepath.Base(target), opened)
}

// os.Root.Link only links within one root. Resolve both parents inside their own
// roots and pass only leaf names to linkat, including for the preflight probe.
func linkBookFile(source *os.Root, sourceName string, target *os.Root, targetName string, opened *os.File) error {
	if !filepath.IsLocal(sourceName) || !filepath.IsLocal(targetName) {
		return failure(409, "book_scan_file_unavailable")
	}
	before, err := opened.Stat()
	if err != nil {
		return err
	}
	from, err := source.Open(filepath.Dir(sourceName))
	if err != nil {
		return failure(409, "book_scan_file_unavailable")
	}
	defer from.Close()
	to, err := target.Open(filepath.Dir(targetName))
	if err != nil {
		return failure(409, "book_managed_path_conflict")
	}
	defer to.Close()
	err = unix.Linkat(int(from.Fd()), filepath.Base(sourceName), int(to.Fd()), filepath.Base(targetName), 0)
	created := err == nil
	if err != nil && !errors.Is(err, fs.ErrExist) {
		if errors.Is(err, syscall.EXDEV) {
			return failure(422, "hardlink_cross_device")
		}
		return failure(422, "hardlink_not_supported")
	}
	after, err := target.Lstat(targetName)
	if err != nil || !after.Mode().IsRegular() || !os.SameFile(before, after) {
		if created {
			_ = target.Remove(targetName)
		}
		return failure(409, "book_scan_file_unavailable")
	}
	return nil
}

func (s *server) bookStorageRoot(ctx context.Context, library string) (*os.Root, func(), error) {
	return s.bookStorageRootWith(ctx, s.db, library)
}

func (s *server) bookStorageRootWith(ctx context.Context, db queryable, library string) (*os.Root, func(), error) {
	var configured string
	if err := db.QueryRow(ctx, `SELECT managed_root FROM book_libraries WHERE id=$1`, library).Scan(&configured); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, nil, failure(404, "book_library_not_found")
		}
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
	parentPath, name := filepath.Dir(clean), filepath.Base(clean)
	actual, err := filepath.EvalSymlinks(parentPath)
	if err != nil || actual != parentPath || !filepath.IsLocal(name) {
		return "", failure(422, "library_destination_invalid")
	}
	parent, err := os.OpenRoot(parentPath)
	if err != nil {
		return "", failure(422, "library_destination_invalid")
	}
	defer parent.Close()
	info, err := parent.Lstat(name)
	missing := errors.Is(err, fs.ErrNotExist)
	if !missing {
		if err != nil || !info.IsDir() {
			return "", failure(422, "library_destination_invalid")
		}
		entries, err := fs.ReadDir(parent.FS(), name)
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
		if err = parent.Mkdir(name, 0700); err != nil {
			return "", failure(422, "library_destination_invalid")
		}
	}
	return clean, nil
}
