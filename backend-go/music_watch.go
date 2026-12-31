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
		for _, file := range files {
			parts := markers[file.group]
			sort.Strings(parts)
			signature := importID(fmt.Sprint(file.size), fmt.Sprint(file.mtime), strings.Join(parts, "\x00"))
			var oldSize, oldMtime int64
			cueSignature := cueSignatures[filepath.Dir(file.name)]
			var status, prior, previousPortable, previousCue string
			var observed time.Time
			err = s.db.QueryRow(ctx, `SELECT size_bytes,mtime_ns,status,observation,observed_at,portable_observation,cue_observation
				FROM music_source_files WHERE source_id=$1 AND path=$2`, item.id, file.name).
				Scan(&oldSize, &oldMtime, &status, &prior, &observed, &previousPortable, &previousCue)
			if errors.Is(err, pgx.ErrNoRows) {
				_, err = s.db.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,observation,portable_observation,cue_observation)
					VALUES($1,$2,$3,$4,'waiting',$5,$6,$7) ON CONFLICT DO NOTHING`, item.id, file.name, file.size, file.mtime, signature, portable[file.group], cueSignature)
				if err != nil {
					return err
				}
				continue
			}
			if err != nil {
				return err
			}
			if oldSize != file.size || oldMtime != file.mtime || (status == "waiting" && prior != signature) ||
				(status != "ignored" && (previousPortable != portable[file.group] || previousCue != cueSignature)) {
				_, err = s.db.Exec(ctx, `UPDATE music_source_files SET size_bytes=$3,mtime_ns=$4,status='waiting',observation=$5,
					portable_observation=$6,cue_observation=$7,observed_at=now(),version=version+1,error_code=NULL WHERE source_id=$1 AND path=$2`,
					item.id, file.name, file.size, file.mtime, signature, portable[file.group], cueSignature)
				if err != nil {
					return err
				}
				continue
			}
			if status != "waiting" || len(parts) > 0 && item.policy.WaitForAlbum || time.Since(observed) < time.Duration(item.stable)*time.Second {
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
			id := importID(item.id, file.name, time.Now().UTC().Format(time.RFC3339Nano))
			created, err := s.db.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path) VALUES($1,$2,$3,'import',false,$4,$5) ON CONFLICT DO NOTHING`, id, item.library, owner, item.id, file.name)
			if err != nil {
				return err
			}
			if created.RowsAffected() > 0 {
				s.publishMusicJob(ctx, id)
			}
			break
		}
	}
	return nil
}
