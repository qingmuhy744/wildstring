package main

import (
	"errors"
	"net/http"
	"os"
	"path/filepath"

	"github.com/jackc/pgx/v5"
)

type storageSample struct {
	ID, Root string
	Paths    []string
}

func (s *server) checkLibraryStorage(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	ctx, kind, library := r.Context(), r.PathValue("kind"), r.PathValue("library")
	if kind != "music" && kind != "book" {
		return failure(404, "library_not_found")
	}
	t := sharingTables[kind]
	var backend string
	err := s.db.QueryRow(ctx, "SELECT "+t.backend+" FROM "+t.libraries+" l WHERE l.id=$1", library).Scan(&backend)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	if backend != "local" {
		return failure(409, "remote_storage_local_operation")
	}

	// Try a few recorded paths in case one has disappeared. Never walk a source.
	var target *os.Root
	var closeTarget func()
	var query string
	if kind == "music" {
		target, closeTarget, _, err = s.musicStorageRoot(ctx, library)
		query = `SELECT s.id,s.root,ARRAY(
			SELECT path FROM music_source_files WHERE source_id=s.id ORDER BY path LIMIT 4
		) FROM music_sources s WHERE s.library_id=$1 ORDER BY s.id`
	} else {
		target, closeTarget, err = s.bookStorageRoot(ctx, library)
		query = `SELECT s.id,s.root,ARRAY(
			(SELECT source_path FROM book_ebook_sources WHERE source_id=s.id ORDER BY source_path LIMIT 4)
			UNION ALL
			(SELECT f.source_key FROM book_audio_groups g JOIN book_audio_files f ON f.book_id=g.book_id
			 WHERE g.library_id=s.library_id AND g.source_id=s.id LIMIT 4)
		) FROM book_sources s WHERE s.library_id=$1 ORDER BY s.id`
	}
	if err == nil {
		defer closeTarget()
	} else if !errors.Is(err, failure(503, "library_storage_unavailable")) {
		return err
	}
	rows, err := s.db.Query(ctx, query, library)
	if err != nil {
		return err
	}
	samples, err := pgx.CollectRows(rows, pgx.RowToStructByPos[storageSample])
	if err != nil {
		return err
	}
	sources := make([]object, 0, len(samples))
	for _, sample := range samples {
		sources = append(sources, object{"source_id": sample.ID, "reflink": sample.reflink(target, cloneFile)})
	}
	writeJSON(w, 200, object{"sources": sources})
	return nil
}

func (sample storageSample) reflink(target *os.Root, clone func(dst, src *os.File) (bool, error)) string {
	if target == nil || len(sample.Paths) == 0 {
		return "unknown"
	}
	actual, err := filepath.EvalSymlinks(sample.Root)
	if err != nil || actual != sample.Root {
		return "unknown"
	}
	source, err := os.OpenRoot(actual)
	if err != nil {
		return "unknown"
	}
	defer source.Close()
	for _, path := range sample.Paths {
		info, err := source.Lstat(path)
		if err != nil || !info.Mode().IsRegular() || info.Size() == 0 {
			continue
		}
		src, err := source.Open(path)
		if err != nil {
			continue
		}
		defer src.Close()
		name := newID(".reflink-check-")
		dst, err := target.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
		if err != nil {
			return "unknown"
		}
		cloned, err := clone(dst, src)
		if errors.Join(err, dst.Close(), target.Remove(name)) != nil {
			return "unknown"
		}
		if cloned {
			return "available"
		}
		return "fallback"
	}
	return "unknown"
}
