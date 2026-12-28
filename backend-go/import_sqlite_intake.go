package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (imp *sqliteImporter) migrateIntakeSettings(ctx context.Context, tx pgx.Tx) error {
	rows, err := imp.sdb.QueryContext(ctx, "SELECT library_id,version,enabled,interval_seconds,stable_seconds,download_policy FROM intake_settings")
	if err != nil {
		return err
	}
	defer rows.Close()
	count := 0
	for rows.Next() {
		var library, policy string
		settings := defaultMusicIntakeSettings()
		if err = rows.Scan(&library, &settings.Version, &settings.Enabled, &settings.Interval, &settings.Stable, &policy); err != nil {
			return err
		}
		// Legacy rows may store {} to request the default partial file suffixes.
		if err = json.Unmarshal([]byte(policy), &settings.DownloadPolicy); err != nil {
			return err
		}
		if tx != nil {
			_, err = tx.Exec(ctx, `INSERT INTO music_intake_settings(library_id,version,enabled,interval_seconds,stable_seconds,download_policy)
				VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT DO NOTHING`, library, settings.Version, settings.Enabled, settings.Interval, settings.Stable, settings.DownloadPolicy)
			if err != nil {
				return err
			}
		}
		count++
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("music", "music_intake_settings", count, count, 0, "")
	return nil
}

func (imp *sqliteImporter) migrateIntakeItems(ctx context.Context, tx pgx.Tx) error {
	// Python's audio fingerprint is [device, inode, size, mtime_ns]. Read
	// the integer elements directly so nanosecond precision survives.
	rows, err := imp.sdb.QueryContext(ctx, `SELECT i.id,i.library_id,coalesce(s.id,''),i.source_path,
		json_extract(i.signature,'$.audio[2]'),json_extract(i.signature,'$.audio[3]'),
		coalesce(i.staged,''),coalesce(i.staged_sha256,''),i.state,i.version,
		i.metadata,i.overrides,i.issues,json_extract(i.issues,'$[0]'),i.changed_at,i.updated_at
		FROM intake_items i LEFT JOIN library_sources s ON s.library_id=i.library_id AND s.root=i.source_root`)
	if err != nil {
		return err
	}
	defer rows.Close()
	total, skipped, reviews := 0, 0, 0
	for rows.Next() {
		var item musicReview
		var staged, metadata, overrides, issues string
		var issue *string
		var changed, updated float64
		if err = rows.Scan(&item.ID, &item.Library, &item.SourceID, &item.Path, &item.Size, &item.Mtime, &staged, &item.Hash, &item.State, &item.Version,
			&metadata, &overrides, &issues, &issue, &changed, &updated); err != nil {
			return err
		}
		total++
		if item.SourceID == "" {
			skipped++
			continue
		}
		if !fs.ValidPath(item.Path) || item.Path == "." {
			return fmt.Errorf("invalid intake source path for %s", item.ID)
		}
		if item.State != "imported" && (staged != "" || item.State == "review" || item.State == "approved") {
			if err = imp.copyIntakeStage(&item, staged); err != nil {
				return fmt.Errorf("intake item %s: %w", item.ID, err)
			}
		}
		// Approved jobs are not replayed during import. The normal watcher
		// rechecks the source and download markers before queuing them.
		status := item.State
		if status == "ready" || status == "approved" || status == "retry" {
			status = "waiting"
		}
		needsReview := item.Stage != "" || item.State == "ignored" || item.State == "conflict"
		if needsReview {
			reviews++
		}
		if tx == nil {
			continue
		}
		observation := importID(fmt.Sprint(item.Size), fmt.Sprint(item.Mtime), "")
		if issue != nil && *issue == "download_incomplete" {
			observation = ""
		}
		// Keep any existing imported_files mapping and its track ID.
		_, err = tx.Exec(ctx, `INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,version,error_code,observed_at,observation)
			VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT DO NOTHING`,
			item.SourceID, item.Path, item.Size, item.Mtime, status, item.Version, issue, time.Unix(0, int64(changed*1e9)), observation)
		if err != nil {
			return err
		}
		if needsReview {
			_, err = tx.Exec(ctx, `INSERT INTO music_intake_reviews(`+musicReviewColumns+`,updated_at)
				VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14) ON CONFLICT DO NOTHING`,
				item.ID, item.Library, item.SourceID, item.Path, item.Size, item.Mtime, item.Hash, item.Stage, item.State, item.Version, metadata, overrides, issues, time.Unix(0, int64(updated*1e9)))
			if err != nil {
				return err
			}
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("music", "intake_items", total, total-skipped, skipped, fmt.Sprintf("reviews: %d, unbound sources: %d", reviews, skipped))
	return nil
}

func (imp *sqliteImporter) copyIntakeStage(item *musicReview, staged string) error {
	if !fs.ValidPath(staged) || !strings.HasPrefix(staged, item.ID+"/") || !portableDigest.MatchString(item.Hash) {
		return fmt.Errorf("invalid intake snapshot reference")
	}
	root, err := os.OpenRoot(filepath.Join(imp.opts.dataDir, "intake"))
	if err != nil {
		return err
	}
	defer root.Close()
	if !matchesMusicReviewStage(root, musicReview{Path: staged, Size: item.Size, Hash: item.Hash}) {
		return fmt.Errorf("missing or changed intake snapshot")
	}
	item.Stage = filepath.Join("intake", "music", importID(item.SourceID, item.Path), item.Hash)
	target := filepath.Join(item.Stage, item.Path)
	if _, err = imp.transferMedia(filepath.Join(root.Name(), staged), target); err != nil {
		return err
	}

	// Python names the staged file source.ext, whereas Go opens the
	// original relative filename inside a private stage directory.
	dir := filepath.Dir(staged)
	files, err := fs.ReadDir(root.FS(), dir)
	if err != nil {
		return err
	}
	for _, file := range files {
		if !file.Type().IsRegular() {
			continue
		}
		name := file.Name()
		ext := filepath.Ext(name)
		switch ext {
		case ".lrc", ".lryc", ".txt", ".cue", ".jpg", ".jpeg", ".png", ".webp":
		default:
			continue
		}
		var dest string
		switch strings.TrimSuffix(name, ext) {
		case "source":
			dest = strings.TrimSuffix(target, filepath.Ext(target)) + ext
		case "cover":
			dest = filepath.Join(filepath.Dir(target), name)
		default:
			continue
		}
		if _, err = imp.transferMedia(filepath.Join(root.Name(), dir, name), dest); err != nil {
			return err
		}
	}
	return nil
}
