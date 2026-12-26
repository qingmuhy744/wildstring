package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf16"

	"github.com/jackc/pgx/v5"
)

const sqliteMusicExtrasSchema = `
ALTER TABLE music_cover_overrides ADD COLUMN IF NOT EXISTS choice_mode text;
ALTER TABLE music_cover_overrides ADD COLUMN IF NOT EXISTS choice_version integer;
ALTER TABLE music_cover_overrides ADD COLUMN IF NOT EXISTS source_url text;
`

func (imp *sqliteImporter) importTrackCover(ctx context.Context, path, managed, format string, size int64) (string, string, error) {
	source, err := os.OpenRoot(musicAlbumFolder(path))
	if err != nil {
		return "", "", err
	}
	defer source.Close()
	name, err := filepath.Rel(source.Name(), path)
	if err != nil {
		return "", "", err
	}
	audio, err := source.Open(name)
	if err != nil {
		return "", "", err
	}
	info, probe, native, probeErr := probeAudioWithFallback(ctx, audio, size, format, path)
	audio.Close()
	media := imp.opts.mediaDir
	if len(info.CoverData) > 0 {
		rel, err := saveNativeCoverBytes(managed, media, info.CoverData, info.CoverExt)
		return rel, "embedded", err
	}
	// A broken track can still have a valid sidecar.
	if !native && probeErr == nil {
		if data := readEmbeddedMusicCover(ctx, path, probe); len(data) > 0 {
			rel, err := saveNativeCoverBytes(managed, media, data, coverExt(data))
			return rel, "embedded", err
		}
	}
	rel, origin, err := importSidecarCover(source, managed, media, name)
	if err == nil && rel == "" && filepath.Dir(name) != "." {
		return importSidecarCover(source, managed, media, filepath.Base(name))
	}
	return rel, origin, err
}

func (imp *sqliteImporter) migrateMusicExtras(ctx context.Context, tx pgx.Tx) error {
	if err := imp.transferTables(ctx, tx, []sqliteTable{
		{"provider_seen", "music_provider_seen", "track_id"},
		{"recommendation_feedback", "music_recommendation_feedback", `user_id,event_id,library_id AS scope,track_id,action,artists,created_at`},
		{"recommendation_external_feedback", "music_recommendation_external_feedback", `user_id,library_id AS scope,external_id,action,item,updated_at`},
		{"recommendation_preferences", "music_recommendation_preferences", `user_id,library_id AS scope,version,json_object(
            'version',version,'count',count,'connection_id',connection_id,
            'use_ai',json(iif(use_ai,'true','false')),'use_lastfm',json(iif(use_lastfm,'true','false')),
            'sources',json(sources),'lastfm_tags',json(lastfm_tags),'external_sources',json(external_sources),
            'external_enabled',json(iif(external_enabled,'true','false')),'external_refresh_days',external_refresh_days,
            'external_use_ai',json(iif(external_use_ai,'true','false')),'external_call_limit',external_call_limit,
            'daily_enabled',json(iif(daily_enabled,'true','false')),'daily_time',daily_time) AS settings`},
		{"album_metadata", "music_album_metadata", "library_id,album_id,description,version,updated_at"},
		{"playback_gain_settings", "music_gain_settings", "user_id,mode,preamp_db,prevent_clipping,version"},
		{"playback_gain_adjustments", "music_gain_adjustments", "user_id,scope,target_id,gain_db,version"},
	}); err != nil {
		return err
	}

	for _, step := range []struct {
		name    string
		migrate func(context.Context, pgx.Tx) error
	}{
		{"artwork_choices", imp.migrateMusicArtwork},
		{"loudness_analysis", imp.migrateMusicLoudness},
		{"lastfm_users", imp.migrateLastfmUsers},
	} {
		ok, err := imp.sqliteHasTable(ctx, step.name)
		if err != nil {
			return err
		}
		if ok {
			if err = step.migrate(ctx, tx); err != nil {
				return fmt.Errorf("%s: %w", step.name, err)
			}
		}
	}
	return nil
}

func (imp *sqliteImporter) copyMusicArtwork(key string, candidates []string) (string, error) {
	for _, candidate := range candidates {
		st, e := os.Stat(candidate)
		if e != nil || !st.Mode().IsRegular() || st.Size() > 8<<20 {
			continue
		}
		data, e := os.ReadFile(candidate)
		if e != nil {
			return "", e
		}
		sum := sha256.Sum256(data)
		if hex.EncodeToString(sum[:]) != key || !validMusicCover(data) {
			continue
		}
		return imp.transferMedia(candidate, filepath.Join("provider-covers", key+".jpg"))
	}
	return "", nil
}

func (imp *sqliteImporter) migrateMusicArtwork(ctx context.Context, tx pgx.Tx) error {
	rows, err := imp.sdb.QueryContext(ctx, `SELECT a.track_id,a.filename,a.mode,a.version,a.source_url,t.library_id,t.path
        FROM artwork_choices a JOIN tracks t ON t.id=a.track_id`)
	if err != nil {
		return err
	}
	defer rows.Close()
	copied := map[string]string{}
	total, skipped := 0, 0
	for rows.Next() {
		var id, mode, library, path string
		var filename, source *string
		var version int
		if err = rows.Scan(&id, &filename, &mode, &version, &source, &library, &path); err != nil {
			return err
		}
		total++
		if filename == nil || !portableDigest.MatchString(*filename) || !imp.trackIDs[id] {
			skipped++
			continue
		}
		key := *filename
		cover := copied[key]
		if cover == "" {
			folder := filepath.Join(imp.libRoots[library], musicAlbumFolder(path), portableDir)
			candidates := []string{filepath.Join(imp.opts.dataDir, "artwork", key)}
			if filepath.IsLocal(path) && imp.libRoots[library] != "" {
				candidates = append(candidates, filepath.Join(folder, "covers", key+".jpg"), filepath.Join(folder, "cover.jpg"))
			}
			cover, err = imp.copyMusicArtwork(key, candidates)
			if err != nil {
				return err
			}
			copied[key] = cover
		}
		if cover == "" {
			skipped++
			imp.mediaStats.missing++
			continue
		}
		if tx == nil {
			continue
		}
		if _, err = tx.Exec(ctx, `INSERT INTO music_cover_overrides(track_id,original_path,original_source,original_has_cover,choice_mode,choice_version,source_url)
            SELECT id,cover_path,metadata->>'cover_source',cover_path IS NOT NULL,$2,$3,$4 FROM tracks WHERE id=$1
            ON CONFLICT(track_id) DO UPDATE SET choice_mode=excluded.choice_mode,choice_version=excluded.choice_version,source_url=excluded.source_url`, id, mode, version, source); err != nil {
			return err
		}
		origin := "user"
		if source != nil && *source != "" {
			origin = "online"
		}
		if _, err = tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=metadata||jsonb_build_object('has_cover',true,'cover_source',$3::text) WHERE id=$1`, id, cover, origin); err != nil {
			return err
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("music", "music_cover_overrides", total, total-skipped, skipped, "")
	return nil
}

// Python hashes json.dumps([path, size, mtime_ns]). SQLite's json_quote escapes
// controls and quotes, but Python also escapes non-ASCII UTF-16 code units.
func sqliteLoudnessVersion(quoted string, size, mtime int64) string {
	var path strings.Builder
	for _, unit := range utf16.Encode([]rune(quoted)) {
		if unit >= 127 {
			fmt.Fprintf(&path, "\\u%04x", unit)
		} else {
			path.WriteByte(byte(unit))
		}
	}
	data := fmt.Sprintf("[%s, %d, %d]", path.String(), size, mtime)
	sum := sha256.Sum256([]byte(data))
	return hex.EncodeToString(sum[:])
}

func (imp *sqliteImporter) migrateMusicLoudness(ctx context.Context, tx pgx.Tx) error {
	rows, err := imp.sdb.QueryContext(ctx, `SELECT a.track_id,u.id,a.file_version,a.status,a.error,a.track_gain,a.track_peak,a.updated_at,
        json_quote(t.path),t.size_bytes,t.mtime_ns
        FROM loudness_analysis a JOIN tracks t ON t.id=a.track_id
        LEFT JOIN library_job_owners j ON j.kind='loudness_analysis' AND j.id=a.track_id AND j.library_id=t.library_id
        LEFT JOIN users u ON u.id=j.user_id`)
	if err != nil {
		return err
	}
	defer rows.Close()
	total, skipped := 0, 0
	for rows.Next() {
		var id, oldVersion, status, path string
		var owner, message *string
		var gain, peak *float64
		var updated float64
		var size, mtime int64
		if err = rows.Scan(&id, &owner, &oldVersion, &status, &message, &gain, &peak, &updated, &path, &size, &mtime); err != nil {
			return err
		}
		total++
		if owner == nil || !imp.trackIDs[id] || !imp.userIDs[*owner] {
			skipped++
			continue
		}
		if tx == nil {
			continue
		}
		// A stale analysis must stay stale. Translate only a matching version
		// to the path and timestamp of the newly managed file.
		version := oldVersion
		if oldVersion == sqliteLoudnessVersion(path, size, mtime) {
			var t trackRecord
			if err = tx.QueryRow(ctx, "SELECT relative_path,size_bytes,mtime_ns FROM tracks WHERE id=$1", id).Scan(&t.RelativePath, &t.Size, &t.Mtime); err != nil {
				return err
			}
			if size == t.Size {
				version = musicFileVersion(t)
			}
		}
		if status == "running" {
			status = "queued"
		}
		if _, err = tx.Exec(ctx, `INSERT INTO music_loudness(track_id,user_id,file_version,status,error,track_gain,track_peak,updated_at)
            VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT(track_id) DO UPDATE SET user_id=excluded.user_id,file_version=excluded.file_version,
            status=excluded.status,error=excluded.error,track_gain=excluded.track_gain,track_peak=excluded.track_peak,updated_at=excluded.updated_at`,
			id, *owner, version, status, message, gain, peak, time.Unix(0, int64(updated*1e9))); err != nil {
			return err
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("music", "music_loudness", total, total-skipped, skipped, "")
	return nil
}

func (imp *sqliteImporter) migrateLastfmUsers(ctx context.Context, tx pgx.Tx) error {
	rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id,username,credential_ref,scrobble,now_playing,version,needs_auth,enabled_since FROM lastfm_users`)
	if err != nil {
		return err
	}
	defer rows.Close()
	total, skipped, missing := 0, 0, 0
	secrets, err := imp.providerSecrets()
	if err != nil {
		return err
	}
	var target server
	for rows.Next() {
		if total == 0 && tx != nil {
			target.media, err = os.OpenRoot(imp.opts.mediaDir)
			if err != nil {
				return err
			}
			defer target.media.Close()
		}
		var user, name, ref string
		var scrobble, playing, needsAuth bool
		var version int
		var since float64
		if err = rows.Scan(&user, &name, &ref, &scrobble, &playing, &version, &needsAuth, &since); err != nil {
			return err
		}
		total++
		if !imp.userIDs[user] {
			skipped++
			continue
		}
		key := secrets[ref]
		if key == "" {
			needsAuth = true
			missing++
		}
		if tx == nil {
			continue
		}
		var credential string
		if key != "" {
			credential, err = target.writeProviderSecret(key)
			if err != nil {
				return errors.New("cannot store Last.fm session")
			}
		}
		if _, err = tx.Exec(ctx, `INSERT INTO go_lastfm_accounts(user_id,username,credential,scrobble,now_playing,version,needs_auth,enabled_since)
            VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT(user_id) DO UPDATE SET username=excluded.username,credential=excluded.credential,
            scrobble=excluded.scrobble,now_playing=excluded.now_playing,version=excluded.version,needs_auth=excluded.needs_auth,enabled_since=excluded.enabled_since`,
			user, name, credential, scrobble, playing, version, needsAuth, time.Unix(0, int64(since*1e9))); err != nil {
			return err
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("music", "go_lastfm_accounts", total, total-skipped, skipped, fmt.Sprintf("missing session credentials: %d", missing))
	return nil
}
