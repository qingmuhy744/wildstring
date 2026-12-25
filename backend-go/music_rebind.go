package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
)

type musicRebindChoice struct {
	TrackID    string `json:"track_id"`
	SourceID   string `json:"source_id"`
	SourcePath string `json:"source_path"`
	Token      string `json:"token,omitempty"`
	BindOnly   bool   `json:"bind_only,omitempty"`
}
type musicRebindInput struct {
	Version     int                 `json:"version"`
	ManagedRoot *string             `json:"managed_root"`
	TargetMode  *string             `json:"target_storage_mode"`
	Choice      *musicRebindChoice  `json:"choice"`
	Selections  []musicRebindChoice `json:"selections"`
}
type musicRebindPlan struct {
	TrackID         string `json:"track_id"`
	Title           string `json:"title"`
	Path            string `json:"path"`
	SourceID        string `json:"source_id"`
	SourcePath      string `json:"source_path"`
	Action          string `json:"action"`
	Reason          any    `json:"reason"`
	Changes         object `json:"changes"`
	Token           string `json:"token"`
	SourceRoot      string `json:"-"`
	SourceHash      string `json:"-"`
	ManagedHash     string `json:"-"`
	Size            int64  `json:"-"`
	Mtime           int64  `json:"-"`
	MetadataVersion int    `json:"-"`
	LyricsVersion   int    `json:"-"`
}

func (s *server) registerMusicRebind(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/libraries/{library}/rebind/preview", s.protected(s.previewMusicRebind))
	mux.HandleFunc("POST /api/v1/libraries/{library}/rebind", s.protected(s.submitMusicRebind))
}
func openMusicRebindSource(root *os.Root, name string) (*os.File, error) {
	if !filepath.IsLocal(name) || strings.Contains(name, "\\") {
		return nil, failure(422, "invalid_request")
	}
	parts := strings.Split(name, "/")
	for i, part := range parts {
		if strings.HasPrefix(part, ".") {
			return nil, failure(422, "invalid_request")
		}
		info, err := root.Lstat(filepath.Join(parts[:i+1]...))
		if err != nil || info.Mode()&os.ModeSymlink != 0 {
			return nil, failure(409, "rebind_file_unavailable")
		}
	}
	file, err := root.Open(name)
	if err != nil {
		return nil, failure(409, "rebind_file_unavailable")
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		file.Close()
		return nil, failure(409, "rebind_file_unavailable")
	}
	return file, nil
}
func musicRebindDigest(file *os.File) (string, os.FileInfo, error) {
	before, err := file.Stat()
	if err != nil {
		return "", nil, err
	}
	h := sha256.New()
	if _, err = io.Copy(h, file); err != nil {
		return "", nil, err
	}
	after, err := file.Stat()
	if err != nil || before.Size() != after.Size() || !before.ModTime().Equal(after.ModTime()) {
		return "", nil, failure(409, "rebind_file_unavailable")
	}
	return hex.EncodeToString(h.Sum(nil)), before, nil
}
func (s *server) inspectMusicRebind(ctx context.Context, library string, choice musicRebindChoice) (musicRebindPlan, error) {
	p := musicRebindPlan{TrackID: choice.TrackID, SourceID: choice.SourceID, SourcePath: choice.SourcePath, Action: "bind", Reason: "differentBytes", Changes: object{}}
	var metadata json.RawMessage
	var lyrics json.RawMessage
	var lyricOverride *string
	var existing *string
	err := s.db.QueryRow(ctx, `SELECT t.relative_path,t.metadata,coalesce(m.version,1),s.root,t.lyrics_version,t.lyrics,o.text,(SELECT track_id FROM music_source_files WHERE source_id=s.id AND path=$4) FROM tracks t JOIN music_sources s ON s.id=$3 AND s.library_id=t.library_id LEFT JOIN music_metadata m ON m.track_id=t.id LEFT JOIN music_lyric_overrides o ON o.track_id=t.id AND o.lyrics_version=t.lyrics_version WHERE t.id=$1 AND t.library_id=$2 AND NOT t.trashed AND t.metadata->>'status'='available'`, choice.TrackID, library, choice.SourceID, choice.SourcePath).Scan(&p.Path, &metadata, &p.MetadataVersion, &p.SourceRoot, &p.LyricsVersion, &lyrics, &lyricOverride, &existing)
	if errors.Is(err, pgx.ErrNoRows) {
		return p, failure(404, "rebind_file_unavailable")
	}
	if err != nil {
		return p, err
	}
	if existing != nil && *existing != "" && *existing != choice.TrackID {
		return p, failure(409, "rebind_source_in_use")
	}
	p.Title = stringField(providerMetadata(metadata), "title")
	root, closeRoot, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return p, err
	}
	defer closeRoot()
	managed, err := root.Open(p.Path)
	if err != nil {
		return p, failure(409, "rebind_file_unavailable")
	}
	defer managed.Close()
	sourceRoot, err := os.OpenRoot(p.SourceRoot)
	if err != nil {
		return p, failure(409, "rebind_file_unavailable")
	}
	defer sourceRoot.Close()
	source, err := openMusicRebindSource(sourceRoot, choice.SourcePath)
	if err != nil {
		return p, err
	}
	defer source.Close()
	p.ManagedHash, _, err = musicRebindDigest(managed)
	if err != nil {
		return p, err
	}
	var info os.FileInfo
	p.SourceHash, info, err = musicRebindDigest(source)
	if err != nil {
		return p, err
	}
	p.Size = info.Size()
	p.Mtime = info.ModTime().UnixNano()
	managedInfo, err := managed.Stat()
	if err != nil {
		return p, err
	}
	sourceStat, ok1 := info.Sys().(*syscall.Stat_t)
	targetStat, ok2 := managedInfo.Sys().(*syscall.Stat_t)
	if ok1 && ok2 && sourceStat.Dev != targetStat.Dev {
		p.Reason = "differentVolume"
	} else if !strings.EqualFold(filepath.Ext(p.Path), filepath.Ext(choice.SourcePath)) {
		p.Reason = "differentFormat"
	} else if p.SourceHash == p.ManagedHash {
		p.Action = "exact"
		p.Reason = nil
		if os.SameFile(info, managedInfo) {
			p.Action = "linked"
		}
	} else if strings.EqualFold(filepath.Ext(p.Path), ".flac") {
		changes, reason := musicFLACEquivalent(ctx, managed, source, providerMetadata(metadata))
		equivalent := reason == ""
		if equivalent {
			if _, changed := changes["lyrics"]; changed {
				if lyricOverride != nil {
					delete(changes, "lyrics")
				} else if lyricValue(lyrics).Source == nil || *lyricValue(lyrics).Source != "embedded" {
					equivalent = false
				}
			}
		}
		if equivalent {
			p.Action, p.Reason, p.Changes = "equivalent", nil, changes
		} else {
			if reason == "" {
				reason = "unsupportedTags"
			}
			p.Reason = reason
		}
	}
	signature, _ := json.Marshal([]any{library, p.TrackID, p.Path, p.SourceID, p.SourcePath, p.ManagedHash, p.SourceHash, p.Size, p.Mtime, p.MetadataVersion, p.LyricsVersion, p.Action})
	p.Token = tokenHash(string(signature))
	return p, nil
}
func (s *server) previewMusicRebind(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var in musicRebindInput
	if err := readJSON(w, r, &in); err != nil {
		return err
	}
	var version int
	err := s.db.QueryRow(r.Context(), `SELECT version FROM libraries WHERE id=$1`, r.PathValue("library")).Scan(&version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	if version != in.Version {
		return failure(409, "library_version_conflict")
	}
	if in.TargetMode != nil && *in.TargetMode == "copy" || in.TargetMode == nil && in.ManagedRoot != nil {
		return failure(422, "library_target_invalid")
	}
	items := []musicRebindPlan{}
	if in.Choice != nil {
		p, err := s.inspectMusicRebind(r.Context(), r.PathValue("library"), *in.Choice)
		if err != nil {
			return err
		}
		items = append(items, p)
	} else {
		items, err = s.batchMusicRebind(r.Context(), r.PathValue("library"))
		if err != nil {
			return err
		}

	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) batchMusicRebind(ctx context.Context, library string) ([]musicRebindPlan, error) {
	type candidate struct{ source, path string }
	byHash := map[string][]candidate{}
	flacCandidates := []candidate{}
	roots, err := s.db.Query(ctx, `SELECT id,root FROM music_sources WHERE library_id=$1 ORDER BY id`, library)
	if err != nil {
		return nil, err
	}
	type sourceRow struct{ id, root string }
	sources := []sourceRow{}
	for roots.Next() {
		var src sourceRow
		if err = roots.Scan(&src.id, &src.root); err != nil {
			roots.Close()
			return nil, err
		}
		sources = append(sources, src)
	}
	err = roots.Err()
	roots.Close()
	if err != nil {
		return nil, err
	}
	for _, src := range sources {
		root, err := os.OpenRoot(src.root)
		if err != nil {
			continue
		}
		_ = fs.WalkDir(root.FS(), ".", func(name string, entry fs.DirEntry, walkErr error) error {
			if walkErr != nil {
				return nil
			}
			if ctx.Err() != nil {
				return ctx.Err()
			}
			if name != "." && strings.HasPrefix(entry.Name(), ".") {
				if entry.IsDir() {
					return fs.SkipDir
				}
				return nil
			}
			if !entry.Type().IsRegular() {
				return nil
			}
			ext := strings.ToLower(filepath.Ext(name))
			if ext != ".mp3" && ext != ".flac" && ext != ".m4a" {
				return nil
			}
			file, err := openMusicRebindSource(root, name)
			if err != nil {
				return nil
			}
			hash, _, err := musicRebindDigest(file)
			file.Close()
			if err == nil {
				item := candidate{src.id, name}
				byHash[hash] = append(byHash[hash], item)
				if ext == ".flac" {
					flacCandidates = append(flacCandidates, item)
				}
			}
			return nil
		})
		root.Close()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(ctx, `SELECT t.id,t.relative_path,t.metadata,coalesce(f.source_id,''),coalesce(f.path,'') FROM tracks t LEFT JOIN LATERAL (SELECT source_id,path FROM music_source_files WHERE track_id=t.id ORDER BY source_id,path LIMIT 1) f ON true WHERE t.library_id=$1 AND NOT t.trashed AND t.metadata->>'status'='available' ORDER BY t.relative_path`, library)
	if err != nil {
		return nil, err
	}
	type trackRow struct {
		id, path     string
		metadata     json.RawMessage
		source, name string
	}
	tracks := []trackRow{}
	for rows.Next() {
		var t trackRow
		if err = rows.Scan(&t.id, &t.path, &t.metadata, &t.source, &t.name); err != nil {
			rows.Close()
			return nil, err
		}
		tracks = append(tracks, t)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	root, release, _, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return nil, err
	}
	defer release()
	out := []musicRebindPlan{}
	for _, track := range tracks {
		var binding *musicRebindPlan
		if track.source != "" {
			p, e := s.inspectMusicRebind(ctx, library, musicRebindChoice{TrackID: track.id, SourceID: track.source, SourcePath: track.name})
			if e == nil {
				if p.Action != "bind" {
					out = append(out, p)
					continue
				}
				binding = &p
			}
		}
		file, e := root.Open(track.path)
		if e != nil {
			out = append(out, musicRebindPlan{TrackID: track.id, Path: track.path, Title: stringField(providerMetadata(track.metadata), "title"), Action: "keep", Reason: "noSource", Changes: object{}})
			continue
		}
		hash, _, e := musicRebindDigest(file)
		file.Close()
		choices := []musicRebindPlan{}
		if e == nil {
			for _, c := range byHash[hash] {
				p, e := s.inspectMusicRebind(ctx, library, musicRebindChoice{TrackID: track.id, SourceID: c.source, SourcePath: c.path})
				if e == nil && p.Action != "bind" {
					choices = append(choices, p)
				}
			}
		}
		if len(choices) == 0 && strings.EqualFold(filepath.Ext(track.path), ".flac") {
			for _, c := range flacCandidates {
				p, e := s.inspectMusicRebind(ctx, library, musicRebindChoice{TrackID: track.id, SourceID: c.source, SourcePath: c.path})
				if e == nil && p.Action == "equivalent" {
					choices = append(choices, p)
				}
			}
		}
		if len(choices) == 1 {
			out = append(out, choices[0])
			continue
		}
		// A changed source can still be rebound without replacing the managed file.
		if len(choices) == 0 && binding != nil {
			out = append(out, *binding)
			continue
		}
		reason := "noSource"
		if len(choices) > 1 {
			reason = "ambiguous"
		}
		out = append(out, musicRebindPlan{TrackID: track.id, Path: track.path, Title: stringField(providerMetadata(track.metadata), "title"), Action: "keep", Reason: reason, Changes: object{}})
	}
	return out, nil
}
func (s *server) submitMusicRebind(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var in musicRebindInput
	if err := readJSON(w, r, &in); err != nil {
		return err
	}
	if len(in.Selections) == 0 || in.TargetMode == nil && len(in.Selections) != 1 {
		return failure(422, "rebind_selection_required")
	}
	if in.TargetMode != nil && *in.TargetMode != "hardlink" || in.TargetMode == nil && in.ManagedRoot != nil {
		return failure(422, "library_target_invalid")
	}
	ctx := r.Context()
	library := r.PathValue("library")
	lockValue, _ := musicMigrationLocks.LoadOrStore(library, &sync.Mutex{})
	lock := lockValue.(*sync.Mutex)
	if !lock.TryLock() {
		return failure(409, "library_migration_busy")
	}
	locked := true
	defer func() {
		if locked {
			lock.Unlock()
		}
	}()
	var version int
	err := s.db.QueryRow(ctx, `SELECT version FROM libraries WHERE id=$1`, library).Scan(&version)
	if err != nil {
		return err
	}
	if version != in.Version {
		return failure(409, "library_version_conflict")
	}
	plans := []musicRebindPlan{}
	paths := map[string]bool{}
	sources := map[string]bool{}
	for _, c := range in.Selections {
		p, err := s.inspectMusicRebind(ctx, library, c)
		if err != nil {
			return err
		}
		if p.Token != c.Token {
			return failure(409, "rebind_preview_changed")
		}
		key := c.SourceID + "\x00" + c.SourcePath
		if paths[p.Path] || sources[key] {
			return failure(409, "rebind_source_in_use")
		}
		paths[p.Path] = true
		sources[key] = true
		if c.BindOnly {
			p.Action = "bind"
		}
		plans = append(plans, p)
	}
	if in.TargetMode != nil {
		lock.Unlock()
		locked = false
		return s.startMusicMigration(w, r, library, bookMigrationInput{Version: in.Version, TargetMode: in.TargetMode, ManagedRoot: in.ManagedRoot}, "", plans)
	}
	storage, release, mode, err := s.musicStorageRoot(ctx, library)
	if err != nil {
		return err
	}
	defer release()
	var configured string
	_ = s.db.QueryRow(ctx, `SELECT managed_root FROM music_library_storage WHERE library_id=$1`, library).Scan(&configured)
	id := importID("music-rebind", library, time.Now().UTC().Format(time.RFC3339Nano))
	stageDir := ".music-migration-" + id
	if err = storage.MkdirAll(stageDir, 0700); err != nil {
		return err
	}
	defer storage.RemoveAll(stageDir)
	files := []bookMigrationFile{}
	recovery := bookMigrationRecovery{OldRoot: configured, NewRoot: configured, TargetMode: mode, Version: version, Files: []bookMigrationRecoveryFile{}}
	for _, p := range plans {
		if p.Action != "exact" && p.Action != "equivalent" {
			continue
		}
		source, err := os.OpenRoot(p.SourceRoot)
		if err != nil {
			return err
		}
		original, err := openMusicRebindSource(source, p.SourcePath)
		if err != nil {
			source.Close()
			return err
		}
		name := filepath.Join(stageDir, "new-"+p.TrackID)
		err = safeBookHardlink(source, p.SourcePath, filepath.Join(storage.Name(), name), original)
		original.Close()
		source.Close()
		if err != nil {
			return err
		}
		f := bookMigrationFile{path: p.Path, stage: name, backup: filepath.Join(stageDir, "old-"+p.TrackID)}
		files = append(files, f)
		recovery.Files = append(recovery.Files, bookMigrationRecoveryFile{Path: f.path, Stage: f.stage, Backup: f.backup})
	}
	for i, choice := range in.Selections {
		fresh, checkErr := s.inspectMusicRebind(ctx, library, choice)
		if checkErr != nil {
			return checkErr
		}
		if fresh.Token != plans[i].Token {
			return failure(409, "rebind_preview_changed")
		}
	}
	reservation := "migration-" + id
	if _, err = s.db.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,status,started_at) VALUES($1,$2,$3,'migration',false,'running',now())`, reservation, library, u.ID); err != nil {
		return failure(409, "library_task_busy")
	}
	defer s.db.Exec(context.Background(), `UPDATE music_jobs SET status='completed',finished_at=now() WHERE id=$1 AND status='running'`, reservation)
	state := object{"id": id, "status": "running", "target_root": storage.Name(), "target_storage_mode": mode, "error": nil}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_migration_jobs(id,library_id,state,request,recovery) VALUES($1,$2,$3,$4,$5)`, id, library, state, in, recovery); err != nil {
		return err
	}
	rollback := func() {
		for i := len(files) - 1; i >= 0; i-- {
			f := files[i]
			if f.published {
				_ = storage.Remove(f.path)
			}
			if f.backed {
				_ = storage.Rename(f.backup, f.path)
			}
		}
	}
	committed := false
	defer func() {
		if !committed {
			rollback()
			_, _ = s.db.Exec(context.Background(), `UPDATE music_migration_jobs SET state=jsonb_set(state,'{status}','"failed"') WHERE id=$1`, id)
		}
	}()
	for i := range files {
		f := &files[i]
		if err = storage.Rename(f.path, f.backup); err != nil {
			return err
		}
		f.backed = true
		if err = storage.Rename(f.stage, f.path); err != nil {
			return err
		}
		f.published = true
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	result, err := tx.Exec(ctx, `UPDATE libraries SET version=version+1 WHERE id=$1 AND version=$2`, library, version)
	if err != nil {
		return err
	}
	if result.RowsAffected() != 1 {
		err = failure(409, "library_version_conflict")
		return err
	}
	for _, p := range plans {
		if err = applyMusicRebindOverrides(ctx, tx, p); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `DELETE FROM music_source_files WHERE track_id=$1`, p.TrackID); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,track_id) VALUES($1,$2,$3,$4,'imported',$5) ON CONFLICT(source_id,path) DO UPDATE SET size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,status='imported',track_id=excluded.track_id`, p.SourceID, p.SourcePath, p.Size, p.Mtime, p.TrackID); err != nil {
			return err
		}
		info, e := storage.Stat(p.Path)
		if e != nil {
			err = e
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE tracks SET size_bytes=$2,mtime_ns=$3,source_sha256=$4 WHERE id=$1`, p.TrackID, info.Size(), info.ModTime().UnixNano(), p.SourceHash); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	ids := make([]string, 0, len(plans))
	for _, plan := range plans {
		ids = append(ids, plan.TrackID)
	}
	s.refreshMusicPortable(ctx, ids...)
	state["status"] = "completed"
	if _, err = s.db.Exec(ctx, `UPDATE music_migration_jobs SET state=$2 WHERE id=$1`, id, state); err != nil {
		return err
	}
	writeJSON(w, 202, state)
	return nil
}

func applyMusicRebindOverrides(ctx context.Context, tx pgx.Tx, plan musicRebindPlan) error {
	if plan.Action != "equivalent" || len(plan.Changes) == 0 {
		return nil
	}
	var id string
	if err := tx.QueryRow(ctx, `SELECT id FROM tracks WHERE id=$1 FOR UPDATE`, plan.TrackID).Scan(&id); err != nil {
		return err
	}
	version, observed, overrides, err := loadMetadataEdit(ctx, tx, plan.TrackID)
	if err != nil {
		return err
	}
	if version != plan.MetadataVersion {
		return failure(409, "rebind_preview_changed")
	}
	for name, entry := range plan.Changes {
		if name == "lyrics" {
			continue
		}
		if _, exists := overrides[name]; exists {
			continue
		}
		value, ok := entry.(object)
		if ok {
			overrides[name] = value["value"]
		}
	}
	_, err = tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET version=excluded.version,overrides=excluded.overrides`, plan.TrackID, version+1, observed, overrides)
	if err != nil {
		return err
	}
	if entry, ok := plan.Changes["lyrics"].(object); ok {
		var current []byte
		var lyricVersion int
		var existing *string
		if err = tx.QueryRow(ctx, `SELECT t.lyrics,t.lyrics_version,o.text FROM tracks t LEFT JOIN music_lyric_overrides o ON o.track_id=t.id AND o.lyrics_version=t.lyrics_version WHERE t.id=$1`, plan.TrackID).Scan(&current, &lyricVersion, &existing); err != nil {
			return err
		}
		if lyricVersion != plan.LyricsVersion || existing != nil {
			return failure(409, "rebind_preview_changed")
		}
		text, ok := entry["value"].(string)
		if !ok {
			return failure(409, "rebind_preview_changed")
		}
		parsed, parseErr := parseMusicLyrics(text)
		if parseErr != nil {
			return parseErr
		}
		if _, err = tx.Exec(ctx, `INSERT INTO music_lyric_overrides(track_id,observed,text,lyrics_version) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,text=excluded.text,lyrics_version=excluded.lyrics_version`, plan.TrackID, current, text, lyricVersion+1); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1`, plan.TrackID, parsed); err != nil {
			return err
		}
	}
	return nil
}
