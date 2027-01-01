package main

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type musicWatchFile struct {
	name, group string
	size, mtime int64
}

var musicDiscDir = regexp.MustCompile(`(?i)^(?:cd|disc|disk|碟)[ _-]*\d+$`)

func musicAlbumFolder(name string) string {
	folder := filepath.Dir(name)
	if musicDiscDir.MatchString(filepath.Base(folder)) {
		return filepath.Dir(folder)
	}
	return folder
}
func (s *server) runMusicWatches(ctx context.Context) {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			_ = s.scanMusicWatches(ctx)
		}
	}
}

const musicWatchBatchSize = 500

type observedSourceFile struct {
	size, mtime   int64
	status, prior string
	portable, cue string
	observed      time.Time
}

type musicWatchChange struct {
	path, signature, portable, cue string
	size, mtime                    int64
}

func watchPathInGroup(path, group string) bool {
	if group == "." {
		return true
	}
	return strings.HasPrefix(path, group+"/")
}

func watchGroupHasMarker(markers map[string][]string, group string) bool {
	for markerGroup, parts := range markers {
		if len(parts) == 0 {
			continue
		}
		if group == "." || markerGroup == group || strings.HasPrefix(markerGroup, group+"/") {
			return true
		}
	}
	return false
}

// Promote a batch dispatch to the album folder only when every audio file
// inside that folder is either ready now or already imported and unchanged,
// and no partial download markers exist under it.
func pickMusicWatchScope(ready []musicWatchFile, all []musicWatchFile, existing map[string]observedSourceFile, changed map[string]bool, readySet map[string]bool, markers map[string][]string) string {
	first := ready[0]
	group := first.group
	readyInGroup := 0
	for _, f := range ready {
		if f.group == group {
			readyInGroup++
		}
	}
	if readyInGroup < 2 || watchGroupHasMarker(markers, group) {
		return first.name
	}
	for _, f := range all {
		if !watchPathInGroup(f.name, group) {
			continue
		}
		if readySet[f.name] {
			continue
		}
		old, found := existing[f.name]
		if !found || changed[f.name] || old.status != "imported" {
			return first.name
		}
	}
	return group
}

func (s *server) loadObservedSourceFiles(ctx context.Context, sourceID string) (map[string]observedSourceFile, error) {
	rows, err := s.db.Query(ctx, `SELECT path,size_bytes,mtime_ns,status,observation,observed_at,portable_observation,cue_observation
		FROM music_source_files WHERE source_id=$1`, sourceID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	existing := make(map[string]observedSourceFile)
	for rows.Next() {
		var path string
		var obs observedSourceFile
		if err := rows.Scan(&path, &obs.size, &obs.mtime, &obs.status, &obs.prior, &obs.observed, &obs.portable, &obs.cue); err != nil {
			return nil, err
		}
		existing[path] = obs
	}
	return existing, rows.Err()
}

func (s *server) flushMusicWatchChanges(ctx context.Context, sourceID string, inserts, updates []musicWatchChange) error {
	send := func(batch *pgx.Batch) error {
		if batch.Len() == 0 {
			return nil
		}
		return s.db.SendBatch(ctx, batch).Close()
	}
	batch := &pgx.Batch{}
	for _, c := range inserts {
		batch.Queue(`INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,observation,portable_observation,cue_observation)
			VALUES($1,$2,$3,$4,'waiting',$5,$6,$7) ON CONFLICT DO NOTHING`,
			sourceID, c.path, c.size, c.mtime, c.signature, c.portable, c.cue)
		if batch.Len() >= musicWatchBatchSize {
			if err := send(batch); err != nil {
				return err
			}
			batch = &pgx.Batch{}
		}
	}
	for _, c := range updates {
		batch.Queue(`UPDATE music_source_files SET size_bytes=$3,mtime_ns=$4,status='waiting',observation=$5,
			portable_observation=$6,cue_observation=$7,observed_at=now(),version=version+1,error_code=NULL WHERE source_id=$1 AND path=$2`,
			sourceID, c.path, c.size, c.mtime, c.signature, c.portable, c.cue)
		if batch.Len() >= musicWatchBatchSize {
			if err := send(batch); err != nil {
				return err
			}
			batch = &pgx.Batch{}
		}
	}
	return send(batch)
}

func (s *server) scanMusicWatches(ctx context.Context) error {
	rows, err := s.db.Query(ctx, `SELECT ms.id,ms.library_id,ms.root,settings.stable_seconds,settings.download_policy FROM music_sources ms JOIN libraries l ON l.id=ms.library_id JOIN music_intake_settings settings ON settings.library_id=l.id WHERE ms.watch_enabled AND l.enabled AND settings.enabled AND (ms.watch_checked IS NULL OR ms.watch_checked<=now()-make_interval(secs=>settings.interval_seconds)) ORDER BY ms.id`)
	if err != nil {
		return err
	}
	type watched struct {
		id, library, root string
		stable            int
		policy            musicDownloadPolicy
	}
	sources := []watched{}
	for rows.Next() {
		var source watched
		if err := rows.Scan(&source.id, &source.library, &source.root, &source.stable, &source.policy); err != nil {
			rows.Close()
			return err
		}
		sources = append(sources, source)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, item := range sources {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if _, err := validateMusicSource(item.root, s.media.Name()); err != nil {
			continue
		}
		root, err := os.OpenRoot(item.root)
		if err != nil {
			continue
		}
		files := []musicWatchFile{}
		markers := map[string][]string{}
		portable := map[string]string{}
		cueFiles := map[string][]string{}
		err = fs.WalkDir(root.FS(), ".", func(name string, entry fs.DirEntry, walkErr error) error {
			if walkErr != nil {
				return walkErr
			}
			if ctx.Err() != nil {
				return ctx.Err()
			}
			if name != "." && strings.HasPrefix(entry.Name(), ".") && entry.IsDir() {
				return fs.SkipDir
			}
			if !entry.Type().IsRegular() {
				return nil
			}
			info, err := entry.Info()
			if err != nil {
				return err
			}
			lower := strings.ToLower(name)
			for _, suffix := range item.policy.PartialSuffixes {
				if strings.HasSuffix(lower, suffix) {
					group := musicAlbumFolder(name)
					markers[group] = append(markers[group], fmt.Sprintf("%s:%d:%d", name, info.Size(), info.ModTime().UnixNano()))
					return nil
				}
			}
			if strings.HasPrefix(entry.Name(), ".") {
				return nil
			}
			format := strings.TrimPrefix(strings.ToLower(filepath.Ext(name)), ".")
			if format == "cue" {
				folder := filepath.Dir(name)
				cueFiles[folder] = append(cueFiles[folder], fmt.Sprintf("%s:%d:%d", name, info.Size(), info.ModTime().UnixNano()))
				return nil
			}
			if mediaTypes[format].media != "" {
				group := musicAlbumFolder(name)
				if _, checked := portable[group]; !checked {
					payload, err := readPortableAsset(root, filepath.Join(group, portableDir, "manifest.json"), portableDataLimit)
					portable[group] = ""
					if err == nil {
						portable[group] = tokenHash(string(payload))
					}
				}
				files = append(files, musicWatchFile{name: name, group: group, size: info.Size(), mtime: info.ModTime().UnixNano()})
			}
			return nil
		})
		root.Close()
		if err != nil {
			continue
		}
		_, err = s.db.Exec(ctx, "UPDATE music_sources SET watch_checked=now() WHERE id=$1", item.id)
		if err != nil {
			return err
		}
		cueSignatures := map[string]string{}
		for folder, parts := range cueFiles {
			sort.Strings(parts)
			cueSignatures[folder] = importID(parts...)
		}
		existing, err := s.loadObservedSourceFiles(ctx, item.id)
		if err != nil {
			return err
		}
		var inserts, updates []musicWatchChange
		var ready []musicWatchFile
		changed := make(map[string]bool)
		readySet := make(map[string]bool)
		for _, file := range files {
			parts := markers[file.group]
			sort.Strings(parts)
			signature := importID(fmt.Sprint(file.size), fmt.Sprint(file.mtime), strings.Join(parts, "\x00"))
			cueSignature := cueSignatures[filepath.Dir(file.name)]
			old, found := existing[file.name]
			if !found {
				inserts = append(inserts, musicWatchChange{
					path: file.name, size: file.size, mtime: file.mtime,
					signature: signature, portable: portable[file.group], cue: cueSignature,
				})
				changed[file.name] = true
				continue
			}
			if old.size != file.size || old.mtime != file.mtime || (old.status == "waiting" && old.prior != signature) ||
				(old.status != "ignored" && (old.portable != portable[file.group] || old.cue != cueSignature)) {
				updates = append(updates, musicWatchChange{
					path: file.name, size: file.size, mtime: file.mtime,
					signature: signature, portable: portable[file.group], cue: cueSignature,
				})
				changed[file.name] = true
				continue
			}
			if old.status != "waiting" || len(parts) > 0 && item.policy.WaitForAlbum || time.Since(old.observed) < time.Duration(item.stable)*time.Second {
				continue
			}
			ready = append(ready, file)
			readySet[file.name] = true
		}
		if err = s.flushMusicWatchChanges(ctx, item.id, inserts, updates); err != nil {
			return err
		}
		if len(ready) == 0 {
			continue
		}
		var owner string
		err = s.db.QueryRow(ctx, "SELECT u.id FROM users u JOIN user_library_access g ON g.user_id=u.id WHERE g.role='manager' AND g.library_id=$1 AND u.enabled ORDER BY u.id LIMIT 1", item.library).Scan(&owner)
		if errors.Is(err, pgx.ErrNoRows) {
			continue
		}
		if err != nil {
			return err
		}
		scope := pickMusicWatchScope(ready, files, existing, changed, readySet, markers)
		id := importID(item.id, scope, time.Now().UTC().Format(time.RFC3339Nano))
		created, err := s.db.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path) VALUES($1,$2,$3,'import',false,$4,$5) ON CONFLICT DO NOTHING`, id, item.library, owner, item.id, scope)
		if err != nil {
			return err
		}
		if created.RowsAffected() > 0 {
			s.publishMusicJob(ctx, id)
		}
	}
	return nil
}
