package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

var musicMigrationLocks sync.Map

type musicMigrationRequest struct {
	bookMigrationInput
	Selections []musicRebindChoice `json:"selections,omitempty"`
}

func (s *server) registerMusicMigrations(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/libraries/{library}/{section}", s.protected(s.libraryReadSection))
	mux.HandleFunc("POST /api/v1/libraries/{library}/migrations", s.protected(s.submitMusicMigration))
	mux.HandleFunc("POST /api/v1/libraries/{library}/migrations/{job}/retry", s.protected(s.retryMusicMigration))
}

func (s *server) libraryReadSection(w http.ResponseWriter, r *http.Request, u user) error {
	if r.PathValue("library") == "access" {
		r.SetPathValue("user", r.PathValue("section"))
		return s.libraryAccess(w, r, u)
	}
	if r.PathValue("section") == "migrations" {
		return s.musicMigrations(w, r, u)
	}
	return failure(404, "not_found")
}
func (s *server) musicMigrations(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT state FROM music_migration_jobs WHERE library_id=$1 ORDER BY created_at DESC`, r.PathValue("library"))
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var item object
		if err := rows.Scan(&item); err != nil {
			return err
		}
		items = append(items, item)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) submitMusicMigration(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var input bookMigrationInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	return s.startMusicMigration(w, r, r.PathValue("library"), input, "", nil)
}
func (s *server) retryMusicMigration(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var request musicMigrationRequest
	var state object
	err := s.db.QueryRow(r.Context(), `SELECT request,state FROM music_migration_jobs WHERE id=$1 AND library_id=$2`, r.PathValue("job"), r.PathValue("library")).Scan(&request, &state)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_migration_not_found")
	}
	if err != nil {
		return err
	}
	if state["status"] != "failed" {
		return failure(409, "library_migration_not_retryable")
	}
	plans := []musicRebindPlan{}
	for _, choice := range request.Selections {
		plan, err := s.inspectMusicRebind(r.Context(), r.PathValue("library"), choice)
		if err != nil {
			return err
		}
		if plan.Token != choice.Token {
			return failure(409, "rebind_preview_changed")
		}
		if choice.BindOnly {
			plan.Action = "bind"
		}
		plans = append(plans, plan)
	}
	return s.startMusicMigration(w, r, r.PathValue("library"), request.bookMigrationInput, r.PathValue("job"), plans)
}
func (s *server) startMusicMigration(w http.ResponseWriter, r *http.Request, library string, input bookMigrationInput, retry string, plans []musicRebindPlan) error {
	ctx := r.Context()
	if input.Version < 1 {
		return failure(422, "invalid_request")
	}
	lockValue, _ := musicMigrationLocks.LoadOrStore(library, &sync.Mutex{})
	lock := lockValue.(*sync.Mutex)
	if !lock.TryLock() {
		return failure(409, "library_migration_busy")
	}
	defer lock.Unlock()
	var oldRoot, oldMode string
	var version int
	var remote, busy bool
	err := s.db.QueryRow(ctx, `SELECT coalesce(st.managed_root,''),coalesce(st.mode,'copy'),l.version,EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=l.id),EXISTS(SELECT 1 FROM music_jobs j WHERE j.library_id=l.id AND j.status IN ('running','queued')) FROM libraries l LEFT JOIN music_library_storage st ON st.library_id=l.id WHERE l.id=$1`, library).Scan(&oldRoot, &oldMode, &version, &remote, &busy)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_local_operation")
	}
	if busy {
		return failure(409, "library_task_busy")
	}
	if version != input.Version {
		return failure(409, "library_version_conflict")
	}
	mode := oldMode
	if input.TargetMode != nil {
		mode = *input.TargetMode
	}
	if mode != "copy" && mode != "hardlink" {
		return failure(422, "invalid_request")
	}
	rows, err := s.db.Query(ctx, `SELECT root FROM music_sources WHERE library_id=$1 ORDER BY root`, library)
	if err != nil {
		return err
	}
	roots := []string{}
	for rows.Next() {
		var root string
		if err = rows.Scan(&root); err != nil {
			rows.Close()
			return err
		}
		roots = append(roots, root)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	targetRoot := oldRoot
	if input.ManagedRoot != nil && strings.TrimSpace(*input.ManagedRoot) != "" && filepath.Clean(*input.ManagedRoot) != oldRoot && filepath.Clean(*input.ManagedRoot) != s.media.Name() {
		oldPath := oldRoot
		if oldPath == "" {
			oldPath = s.media.Name()
		}
		if bookPathsOverlap(filepath.Clean(*input.ManagedRoot), oldPath) {
			return failure(422, "library_destination_overlap")
		}
		targetRoot, err = s.validateMusicDestination(r, *input.ManagedRoot, roots, library)
		if err != nil {
			return err
		}
	} else if input.ManagedRoot != nil && filepath.Clean(*input.ManagedRoot) == s.media.Name() {
		targetRoot = ""
	}
	if mode == oldMode && targetRoot == oldRoot && len(plans) == 0 {
		return failure(422, "library_migration_no_change")
	}
	old, closeOld, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer closeOld()
	target := old
	closeTarget := func() {}
	if targetRoot != oldRoot {
		if targetRoot == "" {
			target = s.media
		} else {
			target, err = os.OpenRoot(targetRoot)
			if err != nil {
				return failure(503, "library_storage_unavailable")
			}
			closeTarget = func() { target.Close() }
		}
	}
	defer closeTarget()
	if mode == "hardlink" {
		if err = s.preflightMusicHardlink(target.Name(), roots); err != nil {
			return err
		}
	}
	for _, plan := range plans {
		fresh, checkErr := s.inspectMusicRebind(ctx, library, musicRebindChoice{TrackID: plan.TrackID, SourceID: plan.SourceID, SourcePath: plan.SourcePath})
		if checkErr != nil {
			return checkErr
		}
		if fresh.Token != plan.Token {
			return failure(409, "rebind_preview_changed")
		}
	}
	files, err := s.musicMigrationFiles(ctx, library, old)
	if err != nil {
		return err
	}
	for _, plan := range plans {
		for i := range files {
			if files[i].path != plan.Path {
				continue
			}
			files[i].sourceRoot, files[i].sourceName = nil, nil
			if plan.Action == "exact" || plan.Action == "linked" || plan.Action == "equivalent" {
				source, name := plan.SourceRoot, plan.SourcePath
				files[i].sourceRoot, files[i].sourceName = &source, &name
			}
		}
	}
	if targetRoot != oldRoot {
		for _, file := range files {
			if _, err := target.Lstat(file.path); err == nil {
				return failure(409, "library_file_conflict")
			} else if !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		}
	}
	job := retry
	if job == "" {
		job = importID("music-migration", library, time.Now().UTC().Format(time.RFC3339Nano))
	}
	state := object{"id": job, "status": "running", "rebind": len(plans) > 0, "target_root": target.Name(), "target_storage_mode": mode, "copied_files": 0, "total_files": len(files), "copied_bytes": int64(0), "total_bytes": int64(0), "relinked_files": 0, "kept_standalone_files": 0, "reclaimed_bytes": 0, "sidecars_written": 0, "error": nil}
	for _, f := range files {
		state["total_bytes"] = state["total_bytes"].(int64) + f.size
	}
	reservation := "migration-" + job + "-" + fmt.Sprintf("%x", time.Now().UnixNano())
	_, err = s.db.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,status,started_at) SELECT $1,$2,id,'migration',false,'running',now() FROM users WHERE profile='owner' AND enabled ORDER BY id LIMIT 1`, reservation, library)
	if err != nil {
		return failure(409, "library_task_busy")
	}
	defer s.db.Exec(context.Background(), `UPDATE music_jobs SET status='completed',finished_at=now() WHERE id=$1 AND status='running'`, reservation)
	request := musicMigrationRequest{bookMigrationInput: input}
	for _, plan := range plans {
		request.Selections = append(request.Selections, musicRebindChoice{TrackID: plan.TrackID, SourceID: plan.SourceID, SourcePath: plan.SourcePath, Token: plan.Token, BindOnly: plan.Action == "bind"})
	}
	recovery := bookMigrationRecovery{OldRoot: oldRoot, NewRoot: targetRoot, TargetMode: mode, Version: version, Files: []bookMigrationRecoveryFile{}}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_migration_jobs(id,library_id,state,request,recovery) VALUES($1,$2,$3,$4,$5) ON CONFLICT(id) DO UPDATE SET state=excluded.state,request=excluded.request,recovery=excluded.recovery`, job, library, state, request, recovery); err != nil {
		return err
	}
	err = s.performMusicMigration(ctx, library, job, oldRoot, targetRoot, mode, version, old, target, files, state, plans)
	if err != nil {
		state["status"] = "failed"
		state["error"] = "library_migration_failed"
	} else {
		state["status"] = "completed"
	}
	if _, dbErr := s.db.Exec(ctx, `UPDATE music_migration_jobs SET state=$2 WHERE id=$1`, job, state); dbErr != nil {
		return dbErr
	}
	writeJSON(w, 202, state)
	return nil
}
func (s *server) musicMigrationFiles(ctx context.Context, library string, root *os.Root) ([]bookMigrationFile, error) {
	sources := map[string]bookMigrationFile{}
	rows, err := s.db.Query(ctx, `SELECT t.relative_path,s.root,f.path FROM tracks t JOIN music_source_files f ON f.track_id=t.id JOIN music_sources s ON s.id=f.source_id WHERE t.library_id=$1 AND NOT t.trashed ORDER BY t.relative_path,s.root,f.path`, library)
	if err != nil {
		return nil, err
	}
	for rows.Next() {
		var p, src, name string
		if err = rows.Scan(&p, &src, &name); err != nil {
			rows.Close()
			return nil, err
		}
		if _, exists := sources[p]; exists {
			continue
		}
		root, openErr := os.OpenRoot(src)
		if openErr != nil {
			continue
		}
		file, openErr := openMusicRebindSource(root, name)
		if openErr != nil {
			root.Close()
			continue
		}
		file.Close()
		root.Close()
		sr, n := src, name
		sources[p] = bookMigrationFile{path: p, sourceRoot: &sr, sourceName: &n}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	paths := []string{filepath.Join("imported", importID(library))}
	trash, err := s.db.Query(ctx, `SELECT id FROM music_trash WHERE library_id=$1 AND status='trashed'`, library)
	if err != nil {
		return nil, err
	}
	for trash.Next() {
		var id string
		if err = trash.Scan(&id); err != nil {
			trash.Close()
			return nil, err
		}
		paths = append(paths, filepath.Join("trash", "music", id))
	}
	err = trash.Err()
	trash.Close()
	if err != nil {
		return nil, err
	}
	if root != s.media {
		// A dedicated library may have files indexed directly from its managed root.
		paths = []string{"."}
	}
	files := []bookMigrationFile{}
	for _, base := range paths {
		err = fs.WalkDir(root.FS(), base, func(p string, d fs.DirEntry, e error) error {
			if errors.Is(e, fs.ErrNotExist) {
				return nil
			}
			if e != nil {
				return e
			}
			if d.IsDir() {
				return nil
			}
			if !d.Type().IsRegular() {
				return failure(409, "library_migration_special_file")
			}
			info, e := d.Info()
			if e != nil {
				return e
			}
			f := sources[p]
			f.path = p
			f.size = info.Size()
			files = append(files, f)
			return nil
		})
		if err != nil {
			return nil, err
		}
	}
	return files, nil
}
func (s *server) performMusicMigration(ctx context.Context, library, job, oldRoot, newRoot, mode string, version int, old, target *os.Root, files []bookMigrationFile, state object, plans []musicRebindPlan) error {
	stageDir := filepath.Join(".music-migration-" + job)
	if err := target.MkdirAll(stageDir, 0700); err != nil {
		return err
	}
	defer target.RemoveAll(stageDir)
	sameRoot := oldRoot == newRoot
	rollback := func() {
		for i := len(files) - 1; i >= 0; i-- {
			f := &files[i]
			if f.published {
				_ = target.Remove(f.path)
			}
			if f.backed {
				_ = target.Rename(f.backup, f.path)
			}
		}
	}
	selected := map[string]musicRebindPlan{}
	for _, plan := range plans {
		selected[plan.Path] = plan
	}
	for i := range files {
		f := &files[i]
		f.stage = fmt.Sprintf("%s/new-%d", stageDir, i)
		f.backup = fmt.Sprintf("%s/old-%d", stageDir, i)
		in, err := old.Open(f.path)
		if err != nil {
			return err
		}
		before, err := in.Stat()
		if err != nil {
			in.Close()
			return err
		}
		linked := false
		if mode == "hardlink" && f.sourceRoot != nil && f.sourceName != nil {
			source, e := os.OpenRoot(*f.sourceRoot)
			if e == nil {
				original, e := source.Open(*f.sourceName)
				if e == nil {
					equal, e := migrationFilesEqual(in, original)
					if e != nil {
						original.Close()
						source.Close()
						in.Close()
						return e
					}
					if plan, ok := selected[f.path]; ok && plan.Action == "equivalent" {
						if _, e = in.Seek(0, io.SeekStart); e == nil {
							var value string
							value, _, e = musicRebindDigest(in)
							equal = e == nil && value == plan.ManagedHash
						}
						if equal {
							if _, e = original.Seek(0, io.SeekStart); e == nil {
								var value string
								value, _, e = musicRebindDigest(original)
								equal = e == nil && value == plan.SourceHash
							}
						}
						if e != nil || !equal {
							original.Close()
							source.Close()
							in.Close()
							return failure(409, "rebind_preview_changed")
						}
					}
					if equal {
						e = safeBookHardlink(source, *f.sourceName, filepath.Join(target.Name(), f.stage), original)
						if e != nil {
							original.Close()
							source.Close()
							in.Close()
							return e
						}
						linked = true
					}
					original.Close()
				}
				source.Close()
			}
		}
		if !linked {
			if _, err = in.Seek(0, io.SeekStart); err != nil {
				in.Close()
				return err
			}
			out, e := target.OpenFile(f.stage, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
			if e != nil {
				in.Close()
				return e
			}
			_, copyErr := io.Copy(out, in)
			syncErr := out.Sync()
			closeErr := out.Close()
			if e = errors.Join(copyErr, syncErr, closeErr); e != nil {
				in.Close()
				return e
			}
			state["kept_standalone_files"] = state["kept_standalone_files"].(int) + 1
		} else {
			state["relinked_files"] = state["relinked_files"].(int) + 1
		}
		after, err := in.Stat()
		if err != nil || after.Size() != before.Size() || !after.ModTime().Equal(before.ModTime()) {
			in.Close()
			return failure(409, "library_migration_source_changed")
		}
		if _, err = in.Seek(0, io.SeekStart); err != nil {
			in.Close()
			return err
		}
		staged, err := target.Open(f.stage)
		if err != nil {
			in.Close()
			return err
		}
		equal, err := migrationFilesEqual(in, staged)
		staged.Close()
		in.Close()
		if err != nil {
			return err
		}
		if !equal {
			plan, ok := selected[f.path]
			if !ok || plan.Action != "equivalent" {
				return failure(409, "library_migration_copy_mismatch")
			}
			verify, e := target.Open(f.stage)
			if e != nil {
				return e
			}
			digest, _, e := musicRebindDigest(verify)
			verify.Close()
			if e != nil || digest != plan.SourceHash {
				return failure(409, "rebind_preview_changed")
			}
		}
		if !linked {
			if err = os.Chtimes(filepath.Join(target.Name(), f.stage), before.ModTime(), before.ModTime()); err != nil {
				return err
			}
		}
		state["copied_files"] = state["copied_files"].(int) + 1
		state["copied_bytes"] = state["copied_bytes"].(int64) + f.size
	}
	recovery := bookMigrationRecovery{OldRoot: oldRoot, NewRoot: newRoot, TargetMode: mode, Version: version, Files: []bookMigrationRecoveryFile{}}
	for _, f := range files {
		recovery.Files = append(recovery.Files, bookMigrationRecoveryFile{Path: f.path, Stage: f.stage, Backup: f.backup})
	}
	if _, err := s.db.Exec(ctx, `UPDATE music_migration_jobs SET recovery=$2 WHERE id=$1`, job, recovery); err != nil {
		return err
	}
	for i := range files {
		f := &files[i]
		if err := target.MkdirAll(filepath.Dir(f.path), 0700); err != nil {
			rollback()
			return err
		}
		if sameRoot {
			if err := target.Rename(f.path, f.backup); err != nil {
				rollback()
				return err
			}
			f.backed = true
		} else if _, err := target.Lstat(f.path); err == nil {
			rollback()
			return failure(409, "library_file_conflict")
		} else if !errors.Is(err, fs.ErrNotExist) {
			rollback()
			return err
		}
		if err := target.Rename(f.stage, f.path); err != nil {
			rollback()
			return err
		}
		f.published = true
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		rollback()
		return err
	}
	defer tx.Rollback(ctx)
	result, err := tx.Exec(ctx, `UPDATE libraries SET version=version+1 WHERE id=$1 AND version=$2`, library, version)
	if err == nil && result.RowsAffected() != 1 {
		err = failure(409, "library_version_conflict")
	}
	if err == nil {
		_, err = tx.Exec(ctx, `INSERT INTO music_library_storage(library_id,managed_root,mode) VALUES($1,$2,$3) ON CONFLICT(library_id) DO UPDATE SET managed_root=excluded.managed_root,mode=excluded.mode`, library, newRoot, mode)
	}
	if err == nil {
		for _, plan := range plans {
			if err = applyMusicRebindOverrides(ctx, tx, plan); err != nil {
				break
			}
			if _, err = tx.Exec(ctx, `DELETE FROM music_source_files WHERE track_id=$1`, plan.TrackID); err != nil {
				break
			}
			if _, err = tx.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,track_id) VALUES($1,$2,$3,$4,'imported',$5) ON CONFLICT(source_id,path) DO UPDATE SET size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,status='imported',track_id=excluded.track_id`, plan.SourceID, plan.SourcePath, plan.Size, plan.Mtime, plan.TrackID); err != nil {
				break
			}
			if _, err = tx.Exec(ctx, `UPDATE tracks SET source_sha256=$2 WHERE id=$1`, plan.TrackID, plan.SourceHash); err != nil {
				break
			}
		}
	}
	if err == nil {
		for _, file := range files {
			info, statErr := target.Stat(file.path)
			if statErr != nil {
				err = statErr
				break
			}
			if _, err = tx.Exec(ctx, `UPDATE tracks SET size_bytes=$3,mtime_ns=$4 WHERE library_id=$1 AND relative_path=$2`, library, file.path, info.Size(), info.ModTime().UnixNano()); err != nil {
				break
			}
		}
	}
	if err == nil {
		_, err = tx.Exec(ctx, `INSERT INTO migration_commits(job_id,kind) VALUES($1,'music') ON CONFLICT(job_id) DO NOTHING`, job)
	}
	if err == nil {
		err = tx.Commit(ctx)
	}
	if err != nil {
		rollback()
		return err
	}
	ids := make([]string, 0, len(plans))
	for _, plan := range plans {
		ids = append(ids, plan.TrackID)
	}
	if len(ids) > 0 {
		s.refreshMusicPortable(ctx, ids...)
	}
	return nil
}

func (s *server) recoverMusicMigrations(ctx context.Context) error {
	rows, err := s.db.Query(ctx, `SELECT id,library_id,recovery FROM music_migration_jobs WHERE state->>'status'='running' ORDER BY created_at`)
	if err != nil {
		return err
	}
	type pending struct {
		id, library string
		recovery    bookMigrationRecovery
	}
	jobs := []pending{}
	for rows.Next() {
		var job pending
		if err = rows.Scan(&job.id, &job.library, &job.recovery); err != nil {
			rows.Close()
			return err
		}
		jobs = append(jobs, job)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	open := func(path string) (*os.Root, func(), error) {
		if path == "" {
			return s.media, func() {}, nil
		}
		root, err := os.OpenRoot(path)
		if err != nil {
			return nil, nil, err
		}
		return root, func() { root.Close() }, nil
	}
	for _, job := range jobs {
		_, closeOld, err := open(job.recovery.OldRoot)
		if err != nil {
			return err
		}
		target, closeTarget, err := open(job.recovery.NewRoot)
		if err != nil {
			closeOld()
			return err
		}
		var root, mode string
		var version int
		var guardCommitted bool
		err = s.db.QueryRow(ctx, `SELECT coalesce(st.managed_root,''),coalesce(st.mode,'copy'),l.version,EXISTS(SELECT 1 FROM migration_commits mc WHERE mc.job_id=$2 AND mc.kind='music') FROM libraries l LEFT JOIN music_library_storage st ON st.library_id=l.id WHERE l.id=$1`, job.library, job.id).Scan(&root, &mode, &version, &guardCommitted)
		if err != nil {
			closeTarget()
			closeOld()
			return err
		}
		committed := guardCommitted || (root == job.recovery.NewRoot && mode == job.recovery.TargetMode && version >= job.recovery.Version+1)
		for i := len(job.recovery.Files) - 1; i >= 0; i-- {
			f := job.recovery.Files[i]
			if committed {
				err = nil
			} else if job.recovery.OldRoot == job.recovery.NewRoot {
				if _, e := target.Lstat(f.Backup); e == nil {
					err = target.Remove(f.Path)
					if err == nil || errors.Is(err, fs.ErrNotExist) {
						err = target.Rename(f.Backup, f.Path)
					}
				} else if !errors.Is(e, fs.ErrNotExist) {
					err = e
				}
			} else {
				err = target.Remove(f.Path)
			}
			if err != nil && !errors.Is(err, fs.ErrNotExist) {
				closeTarget()
				closeOld()
				return err
			}
		}
		if err = target.RemoveAll(".music-migration-" + job.id); err != nil {
			closeTarget()
			closeOld()
			return err
		}
		closeTarget()
		closeOld()
		status := "failed"
		var reason any = "library_migration_interrupted"
		if committed {
			status = "completed"
			reason = nil
		}
		if _, err = s.db.Exec(ctx, `UPDATE music_migration_jobs SET state=jsonb_set(jsonb_set(state,'{status}',to_jsonb($2::text)),'{error}',COALESCE(to_jsonb($3::text),'null'::jsonb)) WHERE id=$1`, job.id, status, reason); err != nil {
			return err
		}
	}
	return nil
}
