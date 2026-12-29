package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type importedTrackAssets struct {
	cover, origin string
	lyrics        *lyricsValue
}

func (imp *sqliteImporter) importTrackAssets(ctx context.Context, path, sidecarPath, target, format string, size int64) (importedTrackAssets, error) {
	var assets importedTrackAssets
	managed := filepath.Dir(target)
	source, err := os.OpenRoot(musicAlbumFolder(sidecarPath))
	if errors.Is(err, os.ErrNotExist) && path != sidecarPath {
		sidecarPath = path
		source, err = os.OpenRoot(musicAlbumFolder(path))
	}
	if err != nil {
		return assets, err
	}
	defer source.Close()
	name, err := filepath.Rel(source.Name(), sidecarPath)
	if err != nil {
		return assets, err
	}
	audio, err := os.Open(path)
	if err != nil {
		return assets, err
	}
	defer audio.Close()
	info, probe, native, probeErr := probeAudioWithFallback(ctx, audio, size, format)
	tags := readMusicAudioTags(audio, format, probe.Format.Tags)
	if err = copyMusicSidecars(source, managed, target, name, nil); err != nil {
		return assets, err
	}
	lyrics, err := readSidecarWithTags(source, name, tags.probe)
	if err != nil {
		return assets, err
	}
	if lyrics != nil {
		raw, err := json.Marshal(lyrics)
		if err != nil {
			return assets, err
		}
		if err = json.Unmarshal(raw, &assets.lyrics); err != nil {
			return assets, err
		}
	}
	media := imp.opts.mediaDir
	switch {
	case len(info.CoverData) > 0:
		assets.cover, err = saveNativeCoverBytes(managed, media, info.CoverData, info.CoverExt)
		assets.origin = "embedded"
	case !native && probeErr == nil:
		if data := readEmbeddedMusicCover(ctx, audio, probe); len(data) > 0 {
			assets.cover, err = saveNativeCoverBytes(managed, media, data, coverExt(data))
			assets.origin = "embedded"
		}
	}
	if assets.cover == "" && err == nil {
		assets.cover, assets.origin, err = importSidecarCover(source, managed, media, name)
		if err == nil && assets.cover == "" && filepath.Dir(name) != "." {
			assets.cover, assets.origin, err = importSidecarCover(source, managed, media, filepath.Base(name))
		}
	}
	return assets, err
}

type importedTrash struct {
	id, library, album, actor, created string
	paths                              map[string]string
	tracks                             []musicTrashTrack
}

func (imp *sqliteImporter) importTrashIndex(ctx context.Context) (map[string]*importedTrash, error) {
	index := map[string]*importedTrash{}
	if ok, err := imp.sqliteHasTable(ctx, "library_trash"); !ok || err != nil {
		return index, err
	}
	rows, err := imp.sdb.QueryContext(ctx, "SELECT id,library_id,album_id,created_by,created_at,entries FROM library_trash WHERE status='trashed'")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		bin := &importedTrash{paths: map[string]string{}}
		var data string
		if err = rows.Scan(&bin.id, &bin.library, &bin.album, &bin.actor, &bin.created, &data); err != nil {
			return nil, err
		}
		if !validSecretRef(bin.id) {
			return nil, errors.New("invalid trash directory")
		}
		var files []struct {
			Track string `json:"track_id"`
			Path  string `json:"path"`
		}
		if err = json.Unmarshal([]byte(data), &files); err != nil {
			return nil, err
		}
		for _, entry := range files {
			if index[entry.Track] != nil {
				return nil, fmt.Errorf("duplicate active trash entry for %s", entry.Track)
			}
			bin.paths[entry.Track] = entry.Path
			index[entry.Track] = bin
		}
	}
	return index, rows.Err()
}

func (b *importedTrash) appendTrack(root, id, original, destination string) error {
	files := []musicTrashFile{{Original: original, Trash: destination}}
	for _, ext := range []string{".lrc", ".lryc", ".txt"} {
		trash := strings.TrimSuffix(destination, filepath.Ext(destination)) + ext
		if _, err := os.Stat(filepath.Join(root, trash)); errors.Is(err, os.ErrNotExist) {
			continue
		} else if err != nil {
			return err
		}
		files = append(files, musicTrashFile{Original: strings.TrimSuffix(original, filepath.Ext(original)) + ext, Trash: trash})
	}
	b.tracks = append(b.tracks, musicTrashTrack{TrackID: id, Files: files})
	return nil
}

func (imp *sqliteImporter) finishCatalogImport(ctx context.Context, tx pgx.Tx, trash map[string]*importedTrash) error {
	if imp.opts.dryRun {
		return nil
	}
	seen := map[string]bool{}
	for id, bin := range trash {
		if _, ok := imp.trackDirs[id]; !ok {
			return fmt.Errorf("missing track for active trash entry %s", id)
		}
		if seen[bin.id] {
			continue
		}
		seen[bin.id] = true
		created := parseSQLiteTime(sql.NullString{String: bin.created, Valid: true}, time.Now().UTC())
		if _, err := tx.Exec(ctx, `INSERT INTO music_trash(id,library_id,album_id,created_by,created_at,entries) VALUES($1,$2,$3,$4,$5,$6)
  ON CONFLICT(id) DO UPDATE SET entries=excluded.entries,status='trashed'`, bin.id, bin.library, bin.album, bin.actor, created, bin.tracks); err != nil {
			return err
		}
	}
	imp.record("catalog", "music_trash", len(seen), len(seen), 0, "active groups")
	if ok, err := imp.sqliteHasTable(ctx, "metadata_origins"); !ok || err != nil {
		return err
	}
	rows, err := imp.sdb.QueryContext(ctx, `SELECT track_id,json_group_object(field,source) FROM metadata_origins GROUP BY track_id`)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var id, origins string
		if err = rows.Scan(&id, &origins); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, "UPDATE music_metadata SET origins=$2::jsonb WHERE track_id=$1", id, origins); err != nil {
			return err
		}
	}
	return rows.Err()
}
