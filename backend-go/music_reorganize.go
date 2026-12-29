package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"maps"
	"net/http"
	"os"
	"path/filepath"
	"slices"
)

type musicReorganize struct {
	Folder       string `json:"folder"`
	CompleteOnly *bool  `json:"complete_only"`
	Token        string `json:"preview_token"`
}

type musicMove struct {
	id    string
	track trackRecord
	files []musicMoveFile
}

type musicReorderPlan struct {
	Counts  map[string]int `json:"counts"`
	Samples []object       `json:"samples"`
	Errors  []object       `json:"errors"`
	Token   string         `json:"preview_token"`
	moves   []musicMove
}

func (plan *musicReorderPlan) problem(path, code string) {
	plan.Counts["errors"]++
	if len(plan.Errors) < 100 {
		plan.Errors = append(plan.Errors, object{"path": path, "code": code})
	}
}

func (s *server) previewMusicReorganize(w http.ResponseWriter, r *http.Request, u user) error {
	ctx, library := r.Context(), selectedLibrary(r)
	if err := musicManager(ctx, s.db, u, library); err != nil {
		return err
	}
	var options musicReorganize
	if err := readJSON(w, r, &options); err != nil {
		return err
	}
	if options.Folder != "" && !fs.ValidPath(options.Folder) {
		return failure(422, "invalid_folder")
	}
	var remote bool
	if err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT FROM drive_music_libraries WHERE library_id=$1)", library).Scan(&remote); err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_read_only")
	}
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	plan, err := s.planMusicReorganize(ctx, storage, library, options)
	if err != nil {
		return err
	}
	writeJSON(w, 200, plan)
	return nil
}

func (s *server) planMusicReorganize(ctx context.Context, storage *os.Root, library string, options musicReorganize) (*musicReorderPlan, error) {
	rows, err := s.db.Query(ctx, `SELECT v.id,v.relative_path,v.size_bytes,v.mtime_ns,v.metadata
	  FROM tracks v WHERE v.library_id=$1 AND NOT v.trashed AND v.metadata->>'status'='available'
	  AND v.relative_path NOT LIKE 'gdrive/%' AND ($2='' OR `+musicParentSQL+`=$2)
	  ORDER BY v.relative_path`, library, options.Folder)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	plan := &musicReorderPlan{
		Counts:  map[string]int{"organized": 0, "missing_metadata": 0, "conflicts": 0, "errors": 0},
		Samples: []object{}, Errors: []object{},
	}
	completeOnly := options.CompleteOnly == nil || *options.CompleteOnly
	var candidates []musicMove
	targets := map[string]int{}
	for rows.Next() {
		var m musicMove
		t := &m.track
		t.LibraryID = library
		if err := rows.Scan(&m.id, &t.RelativePath, &t.Size, &t.Mtime, &t.Metadata); err != nil {
			return nil, err
		}
		target, complete := suggestedMusicPath(library, *t)
		if completeOnly && !complete {
			plan.Counts["missing_metadata"]++
			continue
		}
		if t.RelativePath == target {
			plan.Counts["organized"]++
			continue
		}
		m.files, err = musicMoveFiles(storage, *t, target)
		if err != nil {
			plan.problem(t.RelativePath, "file_changed")
			continue
		}
		t.Metadata = nil
		for _, file := range m.files {
			targets[file.to]++
		}
		candidates = append(candidates, m)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	// The unique path constraint includes missing tracks with no file on disk.
	var reserved []string
	if err := s.db.QueryRow(ctx, `SELECT ARRAY(SELECT relative_path FROM tracks
		WHERE library_id=$1 AND relative_path=ANY($2::text[]))`, library, slices.Collect(maps.Keys(targets))).Scan(&reserved); err != nil {
		return nil, err
	}
	for _, path := range reserved {
		targets[path]++
	}
	// Exclude both sides of collisions. The worker may only move the same set
	// of files into the same destinations that the manager previewed.
	digest := sha256.New()
	fmt.Fprintf(digest, "%q %q %t\n", library, options.Folder, completeOnly)
next:
	for _, m := range candidates {
		for _, file := range m.files {
			if _, err := storage.Lstat(file.to); targets[file.to] > 1 || err == nil {
				plan.Counts["conflicts"]++
				continue next
			} else if !errors.Is(err, fs.ErrNotExist) {
				plan.problem(m.track.RelativePath, "managed_path_unavailable")
				continue next
			}
		}
		fmt.Fprintf(digest, "%q %d %d %q\n", m.id, m.track.Size, m.track.Mtime, m.files)
		plan.moves = append(plan.moves, m)
		if len(plan.Samples) < 3 {
			plan.Samples = append(plan.Samples, object{"old_path": m.track.RelativePath, "new_path": m.files[0].to})
		}
	}
	plan.Counts["movable"] = len(plan.moves)
	plan.Token = hex.EncodeToString(digest.Sum(nil))
	return plan, nil
}

func (s *server) runMusicReorganize(ctx context.Context, id, library string, options musicReorganize) error {
	storage, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	plan, err := s.planMusicReorganize(ctx, storage, library, options)
	if err != nil {
		return err
	}
	status := "completed"
	plan.Counts["moved"] = 0
	folders, old := map[string]bool{}, map[string]bool{}
	if plan.Token != options.Token {
		status = "failed"
		plan.problem(options.Folder, "reorganize_preview_changed")
	} else {
		for _, m := range plan.moves {
			if err := ctx.Err(); err != nil {
				return err
			}
			moved, err := s.moveMusicTrack(ctx, storage, m.id, m.track, m.files)
			if moved != nil {
				plan.Counts["moved"]++
				old[filepath.Dir(m.track.RelativePath)] = true
				folders[musicAlbumFolder(m.track.RelativePath)] = true
				folders[musicAlbumFolder(m.files[0].to)] = true
			}
			if err != nil {
				plan.problem(m.track.RelativePath, "reorganize_move_failed")
			}
		}
		if len(folders) > 0 {
			if _, err := s.writeMusicPortable(ctx, library, folders); err != nil {
				plan.problem(options.Folder, "reorganize_sidecar_failed")
			}
			for folder := range old {
				for dir := folder; dir != "." && dir != "imported" && dir != filepath.Join("imported", importID(library)); dir = filepath.Dir(dir) {
					if err := storage.Remove(dir); err != nil {
						break
					}
				}
			}
		}
		if plan.Counts["errors"] > 0 {
			status = "completed_with_errors"
		}
	}
	delete(plan.Counts, "movable")
	result := object{"id": id, "status": status, "counts": plan.Counts, "errors": plan.Errors}
	return s.finishMusicJob(ctx, id, "reorganize", status, result)
}
