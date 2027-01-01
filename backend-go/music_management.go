package main

import (
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

func (s *server) registerMusicManagement(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/libraries/folders", s.protected(s.musicFolders))
	mux.HandleFunc("POST /api/v1/libraries/folders", s.protected(s.createMusicFolder))
	mux.HandleFunc("DELETE /api/v1/libraries/{library}", s.protected(s.deleteMusicLibrary))
	mux.HandleFunc("GET /api/v1/manage/overview", s.protected(s.musicOverview))
	mux.HandleFunc("PUT /api/v1/manage/preferences", s.protected(s.updateMusicPreferences))
	mux.HandleFunc("GET /api/v1/manage/library/sources", s.protected(s.musicSourceList))
	mux.HandleFunc("GET /api/v1/manage/library/folders", s.protected(s.musicSourceFolders))
	mux.HandleFunc("POST /api/v1/manage/library/import/preview", s.protected(s.musicImportPreview))
	mux.HandleFunc("POST /api/v1/manage/library/import", s.protected(s.musicImportSelection))
	for _, action := range []string{"split/analyze", "split", "unsplit"} {
		mux.HandleFunc("POST /api/v1/manage/tracks/{track}/"+action, s.protected(s.musicSplit(action)))
	}
	mux.HandleFunc("POST /api/v1/manage/tag-writeback/preview", s.protected(s.previewTagWriteback))
	mux.HandleFunc("POST /api/v1/manage/reorganize-files/preview", s.protected(s.previewMusicReorganize))
	mux.HandleFunc("POST /api/v1/manage/jobs", s.protected(s.createMusicJob))
	mux.HandleFunc("GET /api/v1/manage/jobs", s.protected(s.musicJobs))
	mux.HandleFunc("GET /api/v1/manage/jobs/{job}", s.protected(s.musicJob))
}
func withinMusicPath(root, path string) bool {
	rel, err := filepath.Rel(root, path)
	return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
}
func validateMusicSource(root, media string) (string, error) {
	if !filepath.IsAbs(root) || filepath.Clean(root) != root {
		return "", failure(422, "invalid_source_root")
	}
	actual, err := filepath.EvalSymlinks(root)
	if err != nil || actual != root {
		return "", failure(422, "invalid_source_root")
	}
	source, err := os.OpenRoot(actual)
	if err != nil {
		return "", failure(422, "invalid_source_root")
	}
	source.Close()
	managed, err := filepath.EvalSymlinks(media)
	if err != nil {
		return "", err
	}
	managed, err = filepath.Abs(managed)
	if err != nil {
		return "", err
	}
	if withinMusicPath(root, managed) || withinMusicPath(managed, root) {
		return "", failure(422, "library_source_overlap")
	}
	return root, nil
}
func (s *server) prepareMusicSources(ctx context.Context, input localLibraryInput, except string) ([]string, error) {
	roots := make([]string, 0, len(input.SourceRoots))
	for _, root := range input.SourceRoots {
		v, err := validateMusicSource(root, s.media.Name())
		if err != nil {
			return nil, err
		}
		for _, old := range roots {
			if withinMusicPath(old, v) || withinMusicPath(v, old) {
				return nil, failure(422, "library_source_overlap")
			}
		}
		roots = append(roots, v)
	}
	for _, paused := range input.PausedSourceRoots {
		found := false
		for _, root := range roots {
			if root == paused {
				found = true
			}
		}
		if !found {
			return nil, failure(422, "invalid_source_root")
		}
	}
	rows, err := s.db.Query(ctx, "SELECT root FROM music_sources WHERE library_id<>$1 AND NOT(root=ANY($2::text[])) UNION ALL SELECT root FROM book_sources UNION ALL SELECT managed_root FROM book_libraries WHERE managed_root<>'' UNION ALL SELECT managed_root FROM music_library_storage WHERE managed_root<>'' UNION ALL SELECT recovery->>'old_root' FROM music_migration_jobs WHERE state->>'status'='completed' AND recovery->>'old_root'<>'' UNION ALL SELECT recovery->>'old_root' FROM book_migration_jobs WHERE state->>'status'='completed' AND recovery->>'old_root'<>''", except, roots)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var old string
		if err := rows.Scan(&old); err != nil {
			return nil, err
		}
		for _, root := range roots {
			if withinMusicPath(old, root) || withinMusicPath(root, old) {
				return nil, failure(422, "library_source_overlap")
			}
		}
	}
	return roots, rows.Err()
}
func saveMusicSources(ctx context.Context, tx pgx.Tx, id string, roots, paused []string) error {
	if _, err := tx.Exec(ctx, "DELETE FROM music_sources WHERE library_id=$1 AND NOT(root=ANY($2::text[]))", id, roots); err != nil {
		return err
	}
	for _, root := range roots {
		enabled := true
		for _, p := range paused {
			if root == p {
				enabled = false
			}
		}
		_, err := tx.Exec(ctx, `INSERT INTO music_sources(id,library_id,root,watch_enabled) VALUES($1,$2,$3,$4) ON CONFLICT(library_id,root) DO UPDATE SET watch_enabled=excluded.watch_enabled`, importID(id, root), id, root, enabled)
		if err != nil {
			return err
		}
	}
	return nil
}
func (s *server) musicFolders(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	purpose := r.URL.Query().Get("purpose")
	if purpose != "" && purpose != "music_source" && purpose != "music_managed" && purpose != "book_source" && purpose != "book_managed" {
		return failure(422, "invalid_folder_purpose")
	}
	root := r.URL.Query().Get("path")
	if root == "" {
		items := []object{}
		add := func(kind, root string) {
			if st, err := os.Stat(root); err == nil && st.IsDir() {
				items = append(items, object{"name": filepath.Base(root), "path": root, "kind": kind})
			}
		}
		if purpose == "" || purpose == "music_source" {
			add("music_source", environment("WILDSTRING_MUSIC_DIR", "/music"))
		}
		if purpose == "" || purpose == "music_managed" {
			add("music_managed_root", filepath.Join(s.media.Name(), "imported"))
		}
		if purpose == "" || purpose == "book_managed" {
			add("book_managed_root", filepath.Join(s.media.Name(), "books"))
		}
		add("server_root", "/")
		writeJSON(w, 200, object{"path": nil, "parent": nil, "items": items, "truncated": false, "can_create": false})
		return nil
	}
	result, err := s.musicFolderListing(r, root)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}
func (s *server) musicFolderListing(r *http.Request, root string) (object, error) {
	if !filepath.IsAbs(root) || filepath.Clean(root) != root {
		return nil, failure(422, "folder_path_invalid")
	}
	actual, err := filepath.EvalSymlinks(root)
	if err != nil || actual != root {
		return nil, failure(404, "folder_not_found")
	}
	directory, err := os.OpenRoot(actual)
	if err != nil {
		return nil, failure(404, "folder_not_found")
	}
	defer directory.Close()
	entries, err := fs.ReadDir(directory.FS(), ".")
	if err != nil {
		return nil, failure(404, "folder_not_found")
	}
	items := []object{}
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), ".") || entry.Type()&os.ModeSymlink != 0 || !entry.IsDir() {
			continue
		}
		items = append(items, object{"name": entry.Name(), "path": filepath.Join(root, entry.Name())})
		if len(items) == 1000 {
			break
		}
	}
	var parent any
	if root != "/" {
		parent = filepath.Dir(root)
	}
	reason, err := s.musicFolderCreationReason(r, root)
	if err != nil {
		return nil, err
	}
	var why any
	if reason != "" {
		why = reason
	}
	return object{"path": root, "parent": parent, "items": items, "truncated": len(items) == 1000, "can_create": reason == "", "creation_blocked_reason": why}, nil
}
func (s *server) musicFolderCreationReason(r *http.Request, root string) (string, error) {
	rows, err := s.db.Query(r.Context(), "SELECT root FROM music_sources UNION ALL SELECT root FROM book_sources")
	if err != nil {
		return "", err
	}
	defer rows.Close()
	for rows.Next() {
		var source string
		if err := rows.Scan(&source); err != nil {
			return "", err
		}
		if withinMusicPath(source, root) {
			return "read_only_source", nil
		}
	}
	if err := rows.Err(); err != nil {
		return "", err
	}
	if err := syscall.Access(root, 2); err != nil {
		return "not_writable", nil
	}
	return "", nil
}
func (s *server) createMusicFolder(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Parent string `json:"parent_path"`
		Name   string `json:"name"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	name := strings.TrimSpace(body.Name)
	if name == "" || name != body.Name || strings.HasPrefix(name, ".") || strings.ContainsAny(name, "/\\") || len([]rune(name)) > 255 || strings.IndexFunc(name, unicode.IsControl) >= 0 {
		return failure(422, "folder_name_invalid")
	}
	listing, err := s.musicFolderListing(r, body.Parent)
	if err != nil {
		return err
	}
	if listing["can_create"] != true {
		if listing["creation_blocked_reason"] == "read_only_source" {
			return failure(403, "folder_source_read_only")
		}
		return failure(403, "folder_not_writable")
	}
	root, err := os.OpenRoot(body.Parent)
	if err != nil {
		return failure(404, "folder_not_found")
	}
	defer root.Close()
	if err := root.Mkdir(name, 0700); err != nil {
		if errors.Is(err, fs.ErrExist) {
			return failure(409, "folder_already_exists")
		}
		return failure(403, "folder_not_writable")
	}
	result, err := s.musicFolderListing(r, filepath.Join(body.Parent, name))
	if err != nil {
		return err
	}
	writeJSON(w, 201, result)
	return nil
}

const musicJobDoc = `jsonb_build_object(
	'id',id,'library_id',library_id,'kind',kind,'full',full_scan,'status',status,'automatic',0,'created_by',user_id,
	'source_id',nullif(source_id,''),'scope_path',CASE WHEN kind='reorganize' THEN nullif(reorganize->>'folder','') ELSE nullif(source_path,'') END,
	'import_id',CASE WHEN kind='import' THEN result->'id' END,
	'scan_id',CASE WHEN kind='import' THEN result->'scan'->'id' WHEN kind='scan' THEN result->'id' END,
	'created_at',created_at,'started_at',started_at,'finished_at',finished_at,'error',error,
	'result',result,
	'import',CASE WHEN kind='import' THEN result-'id'-'scan' END,
	'scan',CASE WHEN kind='import' THEN result->'scan' WHEN kind='scan' THEN result END
)`

func (s *server) createMusicJob(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	var body struct {
		Kind       string           `json:"kind"`
		Full       bool             `json:"full"`
		SourceID   string           `json:"source_id"`
		Path       string           `json:"path"`
		Reorganize *musicReorganize `json:"reorganize"`
		Writeback  *tagWriteOptions `json:"tag_writeback"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	lib := selectedLibrary(r)
	if body.Kind == "tag_writeback" {
		if body.Writeback == nil || body.Writeback.Token == "" || body.Reorganize != nil || body.Full || body.SourceID != "" || body.Path != "" {
			return failure(422, "invalid_job")
		}
		if _, err := s.tagWritePlan(r.Context(), lib, *body.Writeback); err != nil {
			return err
		}
	} else if body.Writeback != nil {
		return failure(422, "invalid_job")
	} else if body.Kind == "reorganize" {
		opts := body.Reorganize
		if opts == nil || opts.Token == "" || (opts.Folder != "" && !fs.ValidPath(opts.Folder)) || body.Full || body.SourceID != "" || body.Path != "" {
			return failure(422, "invalid_job")
		}
	} else if body.Reorganize != nil || (body.Kind != "import" && body.Kind != "scan") {
		return failure(422, "invalid_job")
	}
	if lib == "" {
		return failure(409, "music_library_required")
	}
	var found bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM libraries l WHERE l.id=$3 AND `+allowedLibrary+` AND NOT EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=l.id))`, u.ID, u.Profile, lib).Scan(&found); err != nil {
		return err
	}
	if !found {
		return failure(404, "library_not_found")
	}
	if body.Path == "" {
		body.Path = "."
	}
	if body.SourceID != "" {
		if _, err := s.resolveMusicSource(r, u, body.SourceID, body.Path); err != nil {
			return err
		}
	} else if body.Path != "." {
		return failure(422, "invalid_source_folder")
	}
	id := importID(lib, u.ID, time.Now().UTC().Format(time.RFC3339Nano))
	var doc json.RawMessage
	err := s.db.QueryRow(r.Context(), `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path,reorganize,tag_writeback) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) RETURNING `+musicJobDoc, id, lib, u.ID, body.Kind, body.Full, body.SourceID, body.Path, body.Reorganize, body.Writeback).Scan(&doc)
	if err == nil {
		s.publishMusicJob(r.Context(), id)
	}
	var pgerr *pgconn.PgError
	if errors.As(err, &pgerr) && pgerr.Code == "23505" {
		err = s.db.QueryRow(r.Context(), `SELECT `+musicJobDoc+` FROM music_jobs WHERE library_id=$1 AND status IN ('queued','running') AND kind=$2 AND full_scan=$3 AND source_id=$4 AND source_path=$5 AND reorganize IS NOT DISTINCT FROM $6 AND tag_writeback IS NOT DISTINCT FROM $7`, lib, body.Kind, body.Full, body.SourceID, body.Path, body.Reorganize, body.Writeback).Scan(&doc)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(409, "library_busy")
		}
	}
	if err != nil {
		return err
	}
	writeJSON(w, 202, doc)
	return nil
}
func (s *server) musicJobs(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	lib := selectedLibrary(r)
	var total int
	var docs []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH selected AS (SELECT j.* FROM music_jobs j JOIN libraries l ON l.id=j.library_id WHERE `+allowedLibrary+` AND `+canManageMusic+` AND ($3='' OR l.id=$3)), numbered AS (SELECT `+musicJobDoc+` AS doc,row_number() OVER(ORDER BY created_at DESC,id) AS pos FROM selected) SELECT (SELECT count(*) FROM numbered),coalesce(jsonb_agg(doc ORDER BY pos),'[]') FROM numbered WHERE pos>$4 AND pos<=$4::bigint+$5::bigint`, u.ID, u.Profile, lib, offset, limit).Scan(&total, &docs)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(docs, total, limit, offset))
	return nil
}
func (s *server) musicJob(w http.ResponseWriter, r *http.Request, u user) error {
	var doc json.RawMessage
	err := s.db.QueryRow(r.Context(), `SELECT `+musicJobDoc+` FROM (SELECT j.* FROM music_jobs j JOIN libraries l ON l.id=j.library_id WHERE j.id=$3 AND ($4='' OR l.id=$4) AND `+allowedLibrary+` AND `+canManageMusic+`) selected`, u.ID, u.Profile, r.PathValue("job"), selectedLibrary(r)).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "job_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) runMusicJobs(ctx context.Context) {
	_, _ = s.db.Exec(ctx, `UPDATE music_jobs SET status='interrupted',finished_at=now(),error='server_restarted' WHERE status='running'`)
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		if err := s.workMusicJob(ctx); err != nil && ctx.Err() != nil {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
func (s *server) workMusicJob(ctx context.Context) error {
	return s.performMusicJob(ctx, "")
}

func (s *server) performMusicJob(ctx context.Context, requested string) (retErr error) {
	var id, lib, kind, userID, sourceID, sourcePath string
	var full bool
	var started time.Time
	var reorganize *musicReorganize
	var writeback *tagWriteOptions
	err := s.db.QueryRow(ctx, `UPDATE music_jobs SET status='running',started_at=now() WHERE id=(SELECT id FROM music_jobs
		WHERE status='queued' AND ($1='' OR id=$1) ORDER BY created_at FOR UPDATE SKIP LOCKED LIMIT 1)
		RETURNING id,library_id,user_id,kind,full_scan,source_id,source_path,started_at,reorganize,tag_writeback`, requested).Scan(&id, &lib, &userID, &kind, &full, &sourceID, &sourcePath, &started, &reorganize, &writeback)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	s.publishMusicJob(ctx, id)
	progress := jobProgress(func() { s.publishMusicJob(ctx, id) })
	defer func() {
		if retErr != nil && ctx.Err() == nil {
			retErr = errors.Join(retErr, s.finishMusicJob(ctx, id, kind, "failed", nil))
		}
	}()
	scanCounts := map[string]int{
		"visited": 0, "added": 0, "updated": 0, "unchanged": 0, "errors": 0, "missing": 0, "skipped": 0,
	}
	counts := scanCounts
	if kind == "import" {
		counts = map[string]int{
			"copied": 0, "skipped": 0, "duplicates": 0, "conflicts": 0, "unchanged": 0, "errors": 0,
			"converted": 0, "assets_copied": 0, "review": 0, "waiting": 0,
		}
	}
	items := []object{}
	addError := func(path string, err error) {
		code := "import_failed"
		if kind == "scan" {
			code = "file_unreadable"
		}
		switch err.Error() {
		case "source_content_conflict", "sidecar_content_conflict":
			code = err.Error()
			counts["conflicts"]++
		case "managed_copy_missing":
			code = err.Error()
			counts["errors"]++
		default:
			counts["errors"]++
		}
		if len(items) < 100 {
			items = append(items, object{"path": path, "code": code})
		}
	}
	var allowed bool
	err = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM libraries l JOIN users u ON u.id=$2 WHERE l.id=$1 AND l.enabled AND u.enabled AND (EXISTS(SELECT 1 FROM user_library_access a WHERE a.user_id=u.id AND a.library_id=l.id AND a.role='manager')))`, lib, userID).Scan(&allowed)
	if err != nil || !allowed {
		if _, updateErr := s.db.Exec(ctx, "UPDATE music_jobs SET status='failed',error='library_access_required',finished_at=now() WHERE id=$1", id); updateErr != nil {
			return updateErr
		}
		s.publishMusicJob(ctx, id)
		return err
	}
	if kind == "tag_writeback" {
		return s.runTagWriteback(ctx, id, lib, userID, *writeback)
	}
	if kind == "reorganize" {
		return s.runMusicReorganize(ctx, id, lib, *reorganize)
	}
	if kind == "import" {
		rows, e := s.db.Query(ctx, "SELECT id,root FROM music_sources WHERE library_id=$1 AND ($2='' OR id=$2) ORDER BY root", lib, sourceID)
		if e != nil {
			return e
		}
		type sourceRecord struct{ id, root string }
		var roots []sourceRecord
		for rows.Next() {
			var source sourceRecord
			if e = rows.Scan(&source.id, &source.root); e != nil {
				break
			}
			roots = append(roots, source)
		}
		if e == nil {
			e = rows.Err()
		}
		rows.Close()
		if e != nil {
			return e
		}
		if sourceID != "" && len(roots) == 0 {
			addError(".", errors.New("source_not_found"))
		}
		target, e := s.openMusicImportTarget(ctx, lib)
		if e != nil {
			return e
		}
		defer target.release()
		// Import indexes new managed files inline. Count each target once even if
		// several source names map to the same recording.
		scanned := map[string]bool{}
		recordTarget := func(id string, added int) {
			if scanned[id] {
				return
			}
			scanned[id] = true
			if added > 0 {
				scanCounts["added"] += added
				scanCounts["visited"] += added
			} else {
				scanCounts["unchanged"]++
				scanCounts["visited"]++
			}
		}
		for _, item := range roots {
			root := item.root
			if _, err := validateMusicSource(root, s.media.Name()); err != nil {
				addError(".", err)
				continue
			}
			source, e := os.OpenRoot(root)
			if e != nil {
				addError(".", e)
				continue
			}
			reviewCtx := withMusicAlbumArtistScan(ctx, source)
			e = fs.WalkDir(source.FS(), sourcePath, func(name string, entry fs.DirEntry, walkErr error) error {
				if walkErr != nil {
					addError(name, walkErr)
					return nil
				}
				if ctx.Err() != nil {
					return ctx.Err()
				}
				if name != "." && strings.HasPrefix(entry.Name(), ".") {
					if entry.IsDir() {
						return fs.SkipDir
					}
					counts["skipped"]++
					return nil
				}
				if entry.IsDir() {
					return nil
				}
				format := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
				if !entry.Type().IsRegular() || mediaTypes[format].media == "" {
					counts["skipped"]++
					return nil
				}
				progress()
				info, err := entry.Info()
				if err != nil {
					addError(name, err)
					return nil
				}
				var oldSize, oldMtime int64
				var oldStatus string
				var mappedTrack *string
				err = s.db.QueryRow(ctx, "SELECT size_bytes,mtime_ns,status,track_id FROM music_source_files WHERE source_id=$1 AND path=$2", item.id, name).
					Scan(&oldSize, &oldMtime, &oldStatus, &mappedTrack)
				if err != nil && !errors.Is(err, pgx.ErrNoRows) {
					return err
				}
				if err == nil && oldStatus == "imported" && oldSize == info.Size() && oldMtime == info.ModTime().UnixNano() {
					if mappedTrack != nil {
						recordTarget(*mappedTrack, 0)
					}
					counts["unchanged"]++
					return nil
				}
				cue, err := findMusicCue(source, name)
				if err != nil {
					addError(name, err)
					_, err = s.db.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,error_code)
						VALUES($1,$2,$3,$4,'failed',$5) ON CONFLICT(source_id,path) DO UPDATE SET status='failed',error_code=excluded.error_code,
						version=music_source_files.version+1`, item.id, name, info.Size(), info.ModTime().UnixNano(), err.Error())
					return err
				}
				trackID := importID(lib, root, name)
				if mappedTrack != nil {
					trackID = *mappedTrack
				}
				var exists bool
				if err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM tracks WHERE id=$1)", trackID).Scan(&exists); err != nil {
					return err
				}
				importSource := source
				var assetsCopied int
				options := target.sourceOptions(source)
				options.identityID = trackID
				options.assetsCopied = &assetsCopied
				var stage *os.Root
				var reviewID string
				if !exists {
					review, reviewErr := readMusicReview(s.db.QueryRow(ctx, "SELECT "+musicReviewColumns+" FROM music_intake_reviews WHERE source_id=$1 AND source_path=$2", item.id, name))
					if reviewErr != nil && !errors.Is(reviewErr, pgx.ErrNoRows) {
						return reviewErr
					}
					if reviewErr == nil && review.Size == info.Size() && review.Mtime == info.ModTime().UnixNano() && (review.State == "review" || review.State == "ignored") {
						if review.State == "review" {
							counts["review"]++
						} else {
							counts["unchanged"]++
						}
						return nil
					}
					if reviewErr == nil && review.State == "approved" {
						if !matchesMusicReviewSource(source, review) {
							_, _ = s.db.Exec(ctx, "UPDATE music_intake_reviews SET state='conflict',version=version+1,updated_at=now() WHERE id=$1", review.ID)
							addError(name, errors.New("source_content_conflict"))
							return nil
						}
						stage, err = s.media.OpenRoot(review.Stage)
						if err != nil {
							addError(name, err)
							return nil
						}
						if !matchesMusicReviewStage(stage, review) {
							stage.Close()
							_, _ = s.db.Exec(ctx, "UPDATE music_intake_reviews SET state='conflict',version=version+1,updated_at=now() WHERE id=$1", review.ID)
							addError(name, errors.New("intake_snapshot_changed"))
							return nil
						}
						importSource = stage
						options.review = review.Overrides
						reviewID = review.ID
					} else {
						staged, err := s.stageMusicReview(reviewCtx, source, lib, item.id, name, info, cue)
						if err != nil {
							addError(name, err)
							_, _ = s.db.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,error_code) VALUES($1,$2,$3,$4,'failed','import_failed') ON CONFLICT(source_id,path) DO UPDATE SET status='failed',error_code='import_failed',version=music_source_files.version+1`, item.id, name, info.Size(), info.ModTime().UnixNano())
							return nil
						}
						if staged != nil {
							counts["review"]++
							_, err = s.db.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status) VALUES($1,$2,$3,$4,'review') ON CONFLICT(source_id,path) DO UPDATE SET size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,status='review',version=music_source_files.version+1`, item.id, name, info.Size(), info.ModTime().UnixNano())
							return err
						}
					}
				}
				var addedTracks int
				var importErr error
				duplicate := ""
				if !exists && mappedTrack == nil && reviewID == "" && cue == nil && format != "wav" {
					duplicate, importErr = s.duplicateMusicSource(ctx, source, target.storage, lib, name, info)
				}
				if duplicate != "" {
					trackID = duplicate
					importErr = restoreImportedTracks(ctx, s.db, []string{trackID})
					exists = true
				} else if importErr == nil {
					addedTracks, importErr = s.importIntakeTrack(ctx, importSource, target.storage.Name(), target.managed, lib, root, name, format, options, cue)
				}
				if stage != nil {
					stage.Close()
				}
				if reviewID != "" {
					state := "imported"
					if importErr != nil {
						state = "failed"
					}
					_, _ = s.db.Exec(ctx, "UPDATE music_intake_reviews SET state=$2,version=version+1,updated_at=now() WHERE id=$1", reviewID, state)
				}
				status := "imported"
				if importErr != nil {
					status = "failed"
					if importErr.Error() == "source_content_conflict" || importErr.Error() == "managed_copy_missing" {
						status = "conflict"
					}
					addError(name, importErr)
				} else if exists {
					if duplicate != "" {
						counts["duplicates"]++
					} else {
						counts["unchanged"]++
					}
					recordTarget(trackID, 0)
				} else {
					counts["copied"] += addedTracks
					counts["assets_copied"] += assetsCopied
					if format == "wav" || (cue != nil && len(cue.Songs) > 1) {
						counts["converted"]++
					}
					recordTarget(trackID, addedTracks)
				}
				after, statErr := source.Stat(name)
				if statErr == nil && after.Size() == info.Size() && after.ModTime().UnixNano() == info.ModTime().UnixNano() {
					var mapped any
					if importErr == nil {
						mapped = trackID
					}
					var errorCode any
					if importErr != nil {
						errorCode = "import_failed"
						if importErr.Error() == "source_content_conflict" {
							errorCode = "source_content_conflict"
						} else if importErr.Error() == "managed_copy_missing" {
							errorCode = "managed_copy_missing"
						}
					}
					_, err = s.db.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,track_id,error_code) VALUES($1,$2,$3,$4,$5,$6,$7) ON CONFLICT(source_id,path) DO UPDATE SET size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,status=excluded.status,track_id=coalesce(excluded.track_id,music_source_files.track_id),error_code=excluded.error_code,version=music_source_files.version+1`, item.id, name, info.Size(), info.ModTime().UnixNano(), status, mapped, errorCode)
					if err != nil {
						return err
					}
				}
				return nil
			})
			source.Close()
			if e != nil {
				addError(".", e)
			}
		}
	} else {
		rows, e := s.db.Query(ctx, "SELECT id,relative_path,size_bytes,mtime_ns FROM tracks WHERE library_id=$1 AND NOT trashed", lib)
		if e != nil {
			return e
		}
		type record struct {
			id, path    string
			size, mtime int64
		}
		records := []record{}
		for rows.Next() {
			var item record
			if e = rows.Scan(&item.id, &item.path, &item.size, &item.mtime); e != nil {
				break
			}
			records = append(records, item)
		}
		if e == nil {
			e = rows.Err()
		}
		rows.Close()
		if e != nil {
			return e
		}
		storage, release, _, err := s.musicStorageRoot(ctx, lib)
		if err != nil {
			return err
		}
		defer release()
		// Legacy shared storage also holds other libraries, books and podcasts.
		if storage != s.media {
			known := make(map[string]bool, len(records))
			for _, track := range records {
				known[track.path] = true
			}
			err = fs.WalkDir(storage.FS(), ".", func(name string, entry fs.DirEntry, walkErr error) error {
				if ctx.Err() != nil {
					return ctx.Err()
				}
				if walkErr != nil {
					addError(name, walkErr)
					return nil
				}
				if name != "." && (strings.HasPrefix(entry.Name(), ".") || name == "trash") {
					if entry.IsDir() {
						return fs.SkipDir
					}
					return nil
				}
				if !entry.Type().IsRegular() || known[name] {
					return nil
				}
				format := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
				if mediaTypes[format].media == "" {
					return nil
				}
				counts["visited"]++
				p := prepareTrackImport(ctx, storage, storage.Name(), storage.Name(), lib, "managed", name, format, importOverrides{inPlace: true}, nil)
				if p.err != nil {
					addError(name, p.err)
					return nil
				}
				if err := commitPreparedTrack(ctx, s.db, storage.Name(), p); err != nil {
					addError(name, err)
					return nil
				}
				counts["added"]++
				progress()
				return nil
			})
			if err != nil {
				return err
			}
			if counts["added"] > 0 {
				s.invalidateCatalogCache()
			}
		}
		var profile string
		if err := s.db.QueryRow(ctx, "SELECT profile FROM users WHERE id=$1", userID).Scan(&profile); err != nil {
			return err
		}
		for _, track := range records {
			if ctx.Err() != nil {
				break
			}
			progress()
			counts["visited"]++
			file, e := storage.Open(track.path)
			if e != nil {
				status := "unreadable"
				if errors.Is(e, fs.ErrNotExist) {
					status = "missing"
				}
				if _, err := s.db.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{status}',to_jsonb($2::text)) WHERE id=$1`, track.id, status); err != nil {
					addError(track.path, err)
				} else if status == "missing" {
					counts["missing"]++
				} else {
					addError(track.path, e)
				}
				continue
			}
			info, e := file.Stat()
			file.Close()
			if e != nil || !info.Mode().IsRegular() {
				addError(track.path, errors.New("managed_copy_unavailable"))
				continue
			}
			if !full && info.Size() == track.size && info.ModTime().UnixNano() == track.mtime {
				if _, e = s.db.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{status}','"available"'::jsonb) WHERE id=$1`, track.id); e != nil {
					addError(track.path, e)
				} else {
					counts["unchanged"]++
				}
				continue
			}
			t, e := findTrack(ctx, s.db, []any{userID, profile, lib}, track.id)
			if e == nil {
				var changed bool
				changed, e = s.scanMusicTrack(ctx, track.id, t)
				if e == nil {
					if changed || full {
						counts["updated"]++
					} else {
						counts["unchanged"]++
					}
				}
			}
			if e != nil {
				addError(track.path, e)
				_, _ = s.db.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{status}','"unreadable"'::jsonb) WHERE id=$1`, track.id)
			}
		}

	}
	status := "completed"
	if counts["errors"] > 0 || counts["conflicts"] > 0 {
		status = "completed_with_errors"
	}
	result := object{"id": id, "status": status, "counts": counts, "errors": items}
	scan := result
	if kind == "import" {
		scan = object{"id": importID(id, "scan"), "status": "completed", "counts": scanCounts, "errors": []object{}}
		result["scan"] = scan
	}
	scan["started_at"], scan["finished_at"] = started, time.Now().UTC()
	return s.finishMusicJob(ctx, id, kind, status, result)
}

func (s *server) finishMusicJob(ctx context.Context, id, kind, status string, result object) error {
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	updated, err := tx.Exec(ctx, `UPDATE music_jobs SET status=$2,result=$3,finished_at=now(),
        error=CASE WHEN $2='failed' THEN 'music_job_failed' END WHERE id=$1 AND status='running'`, id, status, result)
	if err != nil || updated.RowsAffected() == 0 {
		return err
	}
	tx.musicJob = id
	if err := notifyMusicJob(ctx, tx, id, kind, status); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if kind == "import" || kind == "scan" {
		s.providerWake.notify()
	}
	return nil
}

func (s *server) deleteMusicLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	id := r.PathValue("library")
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var exists string
	err = tx.QueryRow(ctx, "SELECT id FROM libraries WHERE id=$1 FOR UPDATE", id).Scan(&exists)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	var busy, remote bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM music_jobs WHERE library_id=$1 AND status IN ('queued','running')),EXISTS(SELECT 1 FROM drive_music_libraries WHERE library_id=$1)`, id).Scan(&busy, &remote); err != nil {
		return err
	}
	if busy {
		return failure(409, "library_busy")
	}
	trashRows, err := tx.Query(ctx, "SELECT id FROM music_trash WHERE library_id=$1", id)
	if err != nil {
		return err
	}
	trashIDs := []string{}
	for trashRows.Next() {
		var trashID string
		if err := trashRows.Scan(&trashID); err != nil {
			trashRows.Close()
			return err
		}
		trashIDs = append(trashIDs, trashID)
	}
	err = trashRows.Err()
	trashRows.Close()
	if err != nil {
		return err
	}
	storage := s.media
	if !remote {
		var release func()
		storage, release, _, err = s.musicStorageRoot(ctx, id)
		if err != nil {
			return err
		}
		defer release()
	}
	if remote {
		driveCacheMu.Lock()
		defer driveCacheMu.Unlock()
		if err := (&driveService{s: s}).trimCache(r, "music", id, 0); err != nil {
			return err
		}
	}
	staged, err := tx.Query(ctx, `DELETE FROM media_submissions WHERE kind='music' AND library_id=$1 RETURNING id`, id)
	if err != nil {
		return err
	}
	submissions, err := pgx.CollectRows(staged, pgx.RowTo[string])
	if err != nil {
		return err
	}
	if err = transferRemovedTracks(ctx, tx, id, nil); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, "DELETE FROM libraries WHERE id=$1", id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	for _, sub := range submissions {
		if err = s.media.RemoveAll(filepath.Join("submissions", sub)); err != nil {
			return err
		}
	}
	if !remote {
		if err = storage.RemoveAll(filepath.Join("imported", importID(id))); err != nil {
			return err
		}
	}
	for _, trashID := range trashIDs {
		if err := storage.RemoveAll(filepath.Join("trash", "music", trashID)); err != nil {
			return err
		}
	}
	w.WriteHeader(http.StatusNoContent)
	return nil
}
