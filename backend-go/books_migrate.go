package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

type bookMigrationInput struct {
	Version     int     `json:"version"`
	TargetMode  *string `json:"target_storage_mode"`
	ManagedRoot *string `json:"managed_root"`
}
type bookMigrationRecovery struct {
	OldRoot    string                      `json:"old_root"`
	NewRoot    string                      `json:"new_root"`
	TargetMode string                      `json:"target_mode"`
	Version    int                         `json:"version"`
	Files      []bookMigrationRecoveryFile `json:"files"`
}
type bookMigrationRecoveryFile struct {
	Path   string `json:"path"`
	Stage  string `json:"stage"`
	Backup string `json:"backup"`
}
type bookMigrationFile struct {
	path                   string
	sourceRoot, sourceName *string
	size                   int64
	stage, backup          string
	published, backed      bool
}

func (s *server) bookMigrations(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	library := r.PathValue("library")
	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT state FROM book_migration_jobs WHERE library_id=$1 ORDER BY created_at DESC`, library)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var item object
		if err = rows.Scan(&item); err != nil {
			return err
		}
		items = append(items, item)
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) submitBookMigration(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	library := r.PathValue("library")
	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	var body bookMigrationInput
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	return s.startBookMigration(w, r, library, body, "")
}
func (s *server) retryBookMigration(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	library := r.PathValue("library")
	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	var body bookMigrationInput
	var state object
	err := s.db.QueryRow(r.Context(), `SELECT request,state FROM book_migration_jobs WHERE id=$1 AND library_id=$2`, r.PathValue("job"), library).Scan(&body, &state)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_migration_not_found")
	}
	if err != nil {
		return err
	}
	if state["status"] != "failed" {
		return failure(409, "library_migration_retry_invalid")
	}
	return s.startBookMigration(w, r, library, body, r.PathValue("job"))
}
func (s *server) startBookMigration(w http.ResponseWriter, r *http.Request, library string, input bookMigrationInput, retryID string) error {
	if input.Version < 1 {
		return failure(422, "invalid_request")
	}
	var currentMode, currentRoot, mode string
	var version int
	var remote bool
	if err := s.db.QueryRow(r.Context(), `SELECT l.storage_mode,l.managed_root,l.version,EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=l.id),l.mode FROM book_libraries l WHERE l.id=$1`, library).Scan(&currentMode, &currentRoot, &version, &remote, &mode); err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_local_operation")
	}
	if version != input.Version {
		return failure(409, "library_version_conflict")
	}
	targetMode := currentMode
	if input.TargetMode != nil {
		targetMode = *input.TargetMode
	}
	if targetMode == "hardlink" && mode == "collaboration" {
		return failure(409, "local_copy_required")
	}
	if targetMode != "copy" && targetMode != "hardlink" {
		return failure(422, "invalid_request")
	}
	displayRoot := filepath.Join(s.media.Name(), "books", library)
	if currentRoot != "" {
		displayRoot = currentRoot
	}
	targetRoot := currentRoot
	if input.ManagedRoot != nil && strings.TrimSpace(*input.ManagedRoot) != "" && filepath.Clean(*input.ManagedRoot) != displayRoot {
		oldBase := s.media.Name()
		if currentRoot != "" {
			oldBase = currentRoot
		}
		if bookPathsOverlap(filepath.Clean(*input.ManagedRoot), oldBase) {
			return failure(422, "library_destination_overlap")
		}
		sources, err := s.bookSources(r, library)
		if err != nil {
			return err
		}
		targetRoot, err = s.validateBookDestination(r, *input.ManagedRoot, sources, library)
		if err != nil {
			return err
		}
	}
	if targetMode == currentMode && targetRoot == currentRoot {
		return failure(422, "library_migration_no_change")
	}
	lockValue, _ := bookScanLocks.LoadOrStore(library, &sync.Mutex{})
	lock := lockValue.(*sync.Mutex)
	if !lock.TryLock() {
		return failure(409, "library_migration_busy")
	}
	defer lock.Unlock()
	oldStorage, closeOld, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return err
	}
	defer closeOld()
	targetStorage := oldStorage
	closeTarget := func() {}
	if targetRoot != currentRoot {
		targetStorage, err = os.OpenRoot(targetRoot)
		if err != nil {
			return failure(503, "library_storage_unavailable")
		}
		closeTarget = func() { targetStorage.Close() }
	}
	defer closeTarget()
	if targetMode == "hardlink" {
		sources, err := s.bookSources(r, library)
		if err != nil {
			return err
		}
		if err = preflightBookHardlink(targetStorage.Name(), sources); err != nil {
			return err
		}
	}
	files, err := s.bookMigrationFiles(r, library, oldStorage)
	if err != nil {
		return err
	}
	job := retryID
	if job == "" {
		job = importID("book-migration", library, time.Now().UTC().Format(time.RFC3339Nano))
	}
	state := object{"id": job, "status": "running", "target_root": displayRoot, "target_storage_mode": targetMode, "copied_files": 0, "total_files": len(files), "copied_bytes": int64(0), "total_bytes": int64(0), "relinked_files": 0, "reclaimed_bytes": 0, "kept_standalone_files": 0, "sidecars_written": 0, "error": nil}
	if targetRoot != currentRoot {
		state["target_root"] = targetRoot
	}
	for _, file := range files {
		state["total_bytes"] = state["total_bytes"].(int64) + file.size
	}
	recovery := bookMigrationRecovery{OldRoot: currentRoot, NewRoot: targetRoot, TargetMode: targetMode, Version: version, Files: []bookMigrationRecoveryFile{}}
	_, err = s.db.Exec(r.Context(), `INSERT INTO book_migration_jobs(id,library_id,state,request,recovery) VALUES($1,$2,$3,$4,$5) ON CONFLICT(id) DO UPDATE SET state=excluded.state,request=excluded.request,recovery=excluded.recovery`, job, library, state, input, recovery)
	if err != nil {
		return err
	}
	err = s.performBookMigration(r, library, job, currentRoot, targetRoot, targetMode, version, oldStorage, targetStorage, files, state)
	if err != nil {
		state["status"] = "failed"
		state["error"] = "library_migration_failed"
	} else {
		state["status"] = "completed"
	}
	if _, dbErr := s.db.Exec(r.Context(), `UPDATE book_migration_jobs SET state=$2 WHERE id=$1`, job, state); dbErr != nil {
		return dbErr
	}
	writeJSON(w, 202, state)
	return nil
}
func (s *server) bookMigrationFiles(r *http.Request, library string, storage *os.Root) ([]bookMigrationFile, error) {
	rows, err := s.db.Query(r.Context(), `SELECT b.path,s.root,e.source_path FROM books b LEFT JOIN book_ebook_sources e ON e.book_id=b.id LEFT JOIN book_sources s ON s.id=e.source_id WHERE b.library_id=$1 AND b.path<>'' UNION ALL SELECT f.managed_path,s.root,f.source_key FROM book_audio_files f JOIN books b ON b.id=f.book_id LEFT JOIN book_audio_groups g ON g.book_id=b.id LEFT JOIN book_sources s ON s.id=g.source_id WHERE b.library_id=$1 UNION ALL SELECT b.cover_path,NULL,NULL FROM books b WHERE b.library_id=$1 AND b.cover_path IS NOT NULL
    UNION ALL SELECT path,NULL,NULL FROM media_submissions WHERE kind='book' AND library_id=$1 AND status IN ('pending','returned')`, library)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	files := []bookMigrationFile{}
	seen := map[string]bool{}
	for rows.Next() {
		var item bookMigrationFile
		if err = rows.Scan(&item.path, &item.sourceRoot, &item.sourceName); err != nil {
			return nil, err
		}
		if seen[item.path] {
			continue
		}
		seen[item.path] = true
		file, err := storage.Open(item.path)
		if err != nil {
			return nil, failure(409, "book_managed_path_conflict")
		}
		info, err := file.Stat()
		file.Close()
		if err != nil || !info.Mode().IsRegular() {
			return nil, failure(409, "book_managed_path_conflict")
		}
		item.size = info.Size()
		files = append(files, item)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	rows.Close()
	ids, err := s.db.Query(r.Context(), `SELECT id FROM books WHERE library_id=$1`, library)
	if err != nil {
		return nil, err
	}
	defer ids.Close()
	for ids.Next() {
		var id string
		if err = ids.Scan(&id); err != nil {
			return nil, err
		}
		for _, name := range []string{"manifest.json", "cover.jpg"} {
			path := filepath.Join("books", library, id, ".wildstring", name)
			info, e := storage.Stat(path)
			if errors.Is(e, fs.ErrNotExist) {
				continue
			}
			if e != nil || !info.Mode().IsRegular() {
				return nil, failure(409, "book_managed_path_conflict")
			}
			files = append(files, bookMigrationFile{path: path, size: info.Size()})
		}
	}
	return files, ids.Err()
}
func migrationFilesEqual(a, b *os.File) (bool, error) {
	aHash := sha256.New()
	bHash := sha256.New()
	if _, err := io.Copy(aHash, a); err != nil {
		return false, err
	}
	if _, err := io.Copy(bHash, b); err != nil {
		return false, err
	}
	return string(aHash.Sum(nil)) == string(bHash.Sum(nil)), nil
}
func (s *server) performBookMigration(r *http.Request, library, job, oldRoot, newRoot, targetMode string, version int, oldStorage, target *os.Root, files []bookMigrationFile, state object) error {
	stageDir := "books/" + library + "/.migration-" + job
	if err := target.MkdirAll(stageDir, 0700); err != nil {
		return err
	}
	sameRoot := oldRoot == newRoot
	if !sameRoot {
		defer pruneBookMigrationDirs(target, library, files)
	}
	defer target.RemoveAll(stageDir)
	rollback := func() {
		for i := len(files) - 1; i >= 0; i-- {
			file := &files[i]
			if file.published {
				_ = target.Remove(file.path)
			}
			if file.backed {
				_ = target.Rename(file.backup, file.path)
			}
		}
	}
	for i := range files {
		if err := r.Context().Err(); err != nil {
			return err
		}
		item := &files[i]
		item.stage = fmt.Sprintf("%s/new-%d", stageDir, i)
		item.backup = fmt.Sprintf("%s/old-%d", stageDir, i)
		managed, err := oldStorage.Open(item.path)
		if err != nil {
			return err
		}
		linked := false
		if targetMode == "hardlink" && item.sourceRoot != nil && item.sourceName != nil {
			source, openErr := os.OpenRoot(*item.sourceRoot)
			if openErr == nil {
				original, openErr := source.Open(*item.sourceName)
				if openErr == nil {
					same, e := migrationFilesEqual(managed, original)
					if e != nil {
						original.Close()
						source.Close()
						managed.Close()
						return e
					}
					if same {
						if e = safeBookHardlink(source, *item.sourceName, filepath.Join(target.Name(), item.stage), original); e != nil {
							original.Close()
							source.Close()
							managed.Close()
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
			if _, err = managed.Seek(0, io.SeekStart); err != nil {
				managed.Close()
				return err
			}
			out, err := target.OpenFile(item.stage, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
			if err != nil {
				managed.Close()
				return err
			}
			_, copyErr := io.Copy(out, managed)
			syncErr := out.Sync()
			closeErr := out.Close()
			if err = errors.Join(copyErr, syncErr, closeErr); err != nil {
				managed.Close()
				return err
			}
			state["kept_standalone_files"] = state["kept_standalone_files"].(int) + 1
		} else {
			state["relinked_files"] = state["relinked_files"].(int) + 1
		}
		managed.Close()
		state["copied_files"] = state["copied_files"].(int) + 1
		state["copied_bytes"] = state["copied_bytes"].(int64) + item.size
	}
	recovery := bookMigrationRecovery{OldRoot: oldRoot, NewRoot: newRoot, TargetMode: targetMode, Version: version, Files: make([]bookMigrationRecoveryFile, 0, len(files))}
	for _, item := range files {
		recovery.Files = append(recovery.Files, bookMigrationRecoveryFile{Path: item.path, Stage: item.stage, Backup: item.backup})
	}
	if _, err := s.db.Exec(r.Context(), `UPDATE book_migration_jobs SET recovery=$2 WHERE id=$1`, job, recovery); err != nil {
		return err
	}
	for i := range files {
		item := &files[i]
		if err := target.MkdirAll(filepath.Dir(item.path), 0700); err != nil {
			rollback()
			return err
		}
		if sameRoot {
			if err := target.Rename(item.path, item.backup); err != nil {
				rollback()
				return err
			}
			item.backed = true
		} else {
			if f, err := target.Open(item.path); err == nil {
				f.Close()
				rollback()
				return failure(409, "book_file_conflict")
			} else if !errors.Is(err, fs.ErrNotExist) {
				rollback()
				return err
			}
		}
		if err := target.Rename(item.stage, item.path); err != nil {
			rollback()
			return err
		}
		item.published = true
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		rollback()
		return err
	}
	result, err := tx.Exec(r.Context(), `UPDATE book_libraries SET managed_root=$2,storage_mode=$3,version=version+1 WHERE id=$1 AND version=$4`, library, newRoot, targetMode, version)
	if err != nil || result.RowsAffected() != 1 {
		_ = tx.Rollback(r.Context())
		rollback()
		if err != nil {
			return err
		}
		return failure(409, "library_version_conflict")
	}
	if _, err := tx.Exec(r.Context(), `INSERT INTO migration_commits(job_id,kind) VALUES($1,'book') ON CONFLICT(job_id) DO NOTHING`, job); err != nil {
		_ = tx.Rollback(r.Context())
		rollback()
		return err
	}
	if err := tx.Commit(r.Context()); err != nil {
		rollback()
		return err
	}
	if !sameRoot {
		for _, item := range files {
			_ = oldStorage.Remove(item.path)
		}
	}
	return nil
}
func (s *server) recoverBookMigrations(ctx context.Context) error {
	rows, err := s.db.Query(ctx, `SELECT id,library_id,recovery FROM book_migration_jobs WHERE state->>'status'='running' ORDER BY created_at`)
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
	for _, job := range jobs {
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
		old, closeOld, err := open(job.recovery.OldRoot)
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
		err = s.db.QueryRow(ctx, `SELECT l.managed_root,l.storage_mode,l.version,EXISTS(SELECT 1 FROM migration_commits mc WHERE mc.job_id=$2 AND mc.kind='book') FROM book_libraries l WHERE l.id=$1`, job.library, job.id).Scan(&root, &mode, &version, &guardCommitted)
		if err != nil {
			closeTarget()
			closeOld()
			return err
		}
		committed := guardCommitted || (root == job.recovery.NewRoot && mode == job.recovery.TargetMode && version >= job.recovery.Version+1)
		for i := len(job.recovery.Files) - 1; i >= 0; i-- {
			file := job.recovery.Files[i]
			if committed {
				if job.recovery.OldRoot != job.recovery.NewRoot {
					if err = old.Remove(file.Path); err != nil && !errors.Is(err, fs.ErrNotExist) {
						closeTarget()
						closeOld()
						return err
					}
				}
			} else if job.recovery.OldRoot == job.recovery.NewRoot {
				if f, e := target.Open(file.Backup); e == nil {
					f.Close()
					if e = target.Remove(file.Path); e != nil && !errors.Is(e, fs.ErrNotExist) {
						closeTarget()
						closeOld()
						return e
					}
					if e = target.Rename(file.Backup, file.Path); e != nil {
						closeTarget()
						closeOld()
						return e
					}
				} else if !errors.Is(e, fs.ErrNotExist) {
					closeTarget()
					closeOld()
					return e
				}
			} else {
				if e := target.Remove(file.Path); e != nil && !errors.Is(e, fs.ErrNotExist) {
					closeTarget()
					closeOld()
					return e
				}
			}
		}
		if err = target.RemoveAll("books/" + job.library + "/.migration-" + job.id); err != nil {
			closeTarget()
			closeOld()
			return err
		}
		if !committed && job.recovery.OldRoot != job.recovery.NewRoot {
			tmp := make([]bookMigrationFile, 0, len(job.recovery.Files))
			for _, file := range job.recovery.Files {
				tmp = append(tmp, bookMigrationFile{path: file.Path})
			}
			pruneBookMigrationDirs(target, job.library, tmp)
		}
		closeTarget()
		closeOld()
		status := "failed"
		var reason any = "library_migration_interrupted"
		if committed {
			status = "completed"
			reason = nil
		}
		if _, err = s.db.Exec(ctx, `UPDATE book_migration_jobs SET state=jsonb_set(jsonb_set(state,'{status}',to_jsonb($2::text)),'{error}',COALESCE(to_jsonb($3::text),'null'::jsonb)) WHERE id=$1`, job.id, status, reason); err != nil {
			return err
		}
	}
	return nil
}
func pruneBookMigrationDirs(root *os.Root, library string, files []bookMigrationFile) {
	dirs := map[string]bool{"books/" + library: true, "books": true}
	for _, file := range files {
		dir := filepath.Dir(file.path)
		for strings.HasPrefix(dir, "books/"+library) {
			dirs[dir] = true
			next := filepath.Dir(dir)
			if next == dir {
				break
			}
			dir = next
		}
	}
	ordered := make([]string, 0, len(dirs))
	for dir := range dirs {
		ordered = append(ordered, dir)
	}
	sort.Slice(ordered, func(i, j int) bool { return len(ordered[i]) > len(ordered[j]) })
	for _, dir := range ordered {
		_ = root.Remove(dir)
	}
}
