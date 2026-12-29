package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func seedPreview(ctx context.Context, db *pgxpool.Pool, media string) error {
	adminPassword := os.Getenv("WILDSTRING_ADMIN_PASSWORD")
	listenerPassword := os.Getenv("WILDSTRING_PREVIEW_LISTENER_PASSWORD")
	if adminPassword == "" || listenerPassword == "" {
		return errors.New("set WILDSTRING_ADMIN_PASSWORD and WILDSTRING_PREVIEW_LISTENER_PASSWORD")
	}
	adminHash, err := hashPassword(adminPassword)
	if err != nil {
		return err
	}
	listenerHash, err := hashPassword(listenerPassword)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(media, 0700); err != nil {
		return err
	}
	type fixture struct {
		id, library, title, artistID, artist, album, albumID, titleKey, artistKey, albumKey string
		number, frequency                                                                   int
	}
	fixtures := []fixture{
		{"demo-01", "demo-public", "晨间电台", "demo-lin", "林声", "城市采样", "demo-city", browseSortKey("晨间电台"), browseSortKey("林声"), browseSortKey("城市采样"), 1, 220},
		{"demo-02", "demo-public", "雨中漫步", "demo-lin", "林声", "城市采样", "demo-city", browseSortKey("雨中漫步"), browseSortKey("林声"), browseSortKey("城市采样"), 2, 262},
		{"demo-03", "demo-public", "Blue Hour", "demo-river", "River Ensemble", "Night Windows", "demo-night", browseSortKey("Blue Hour"), browseSortKey("River Ensemble"), browseSortKey("Night Windows"), 1, 294},
		{"demo-04", "demo-public", "Window Lights", "demo-river", "River Ensemble", "Night Windows", "demo-night", browseSortKey("Window Lights"), browseSortKey("River Ensemble"), browseSortKey("Night Windows"), 2, 330},
		{"demo-05", "demo-private", "After Midnight", "demo-river", "River Ensemble", "Owner Sessions", "demo-owner", browseSortKey("After Midnight"), browseSortKey("River Ensemble"), browseSortKey("Owner Sessions"), 1, 392},
	}
	for _, track := range fixtures {
		path := filepath.Join(media, track.id+".mp3")
		if _, err := os.Stat(path); err == nil {
			continue
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
		temp, err := os.CreateTemp(media, ".seed-*.mp3")
		if err != nil {
			return err
		}
		temp.Close()
		output, err := exec.CommandContext(ctx, "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
			"-f", "lavfi", "-i", fmt.Sprintf("sine=frequency=%d:duration=45", track.frequency),
			"-af", "volume=0.12", "-c:a", "libmp3lame", "-b:a", "128k", temp.Name()).CombinedOutput()
		if err != nil {
			os.Remove(temp.Name())
			return fmt.Errorf("generate synthetic media: %w: %s", err, output)
		}
		if err := os.Rename(temp.Name(), path); err != nil {
			os.Remove(temp.Name())
			return err
		}
	}
	tx, err := db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile)
		VALUES('admin','admin',$1,'owner'),('demo-listener','listener',$2,'user') ON CONFLICT DO NOTHING`, adminHash, listenerHash); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('demo-public','合成曲库'),('demo-private','所有者曲库')
		ON CONFLICT DO NOTHING;
		INSERT INTO user_library_access(user_id,library_id,role) VALUES('demo-listener','demo-public','viewer'),('admin','demo-public','manager'),('admin','demo-private','manager') ON CONFLICT DO NOTHING`); err != nil {
		return err
	}
	for _, track := range fixtures {
		path := track.id + ".mp3"
		info, err := os.Stat(filepath.Join(media, path))
		if err != nil {
			return err
		}
		metadata := object{
			"id": track.id, "library_id": track.library, "title": track.title, "artists": []string{track.artist},
			"album_id": track.albumID, "album": track.album, "album_artists": []string{track.artist},
			"album_sort_key": track.albumKey, "track_number": track.number, "disc_number": 1, "track_total": nil,
			"disc_total": 1, "duration_ms": 45000, "format": "mp3", "sample_rate": 44100, "channels": 1,
			"bitrate_kbps": 128, "size_bytes": info.Size(), "relative_path": path, "title_source": "tag",
			"status": "available", "has_cover": false, "added_at": time.Now().UTC().Format(time.RFC3339),
			"artist_credit": track.artist, "album_artist_credit": track.artist, "composers": []string{},
			"lyricists": []string{}, "arrangers": []string{}, "vocalists": []string{}, "genres": []string{}, "tags": []string{},
			"release_date": nil, "original_date": nil, "external_ids": object{}, "description": "",
		}
		var lyrics any
		if track.id == "demo-01" {
			lyrics = object{"kind": "synced", "source": "sidecar_lrc", "lines": []object{
				{"time_ms": 0, "text": "清晨的电台"},
				{"time_ms": 15000, "text": "沿着城市的街道"},
				{"time_ms": 30000, "text": "听见窗外的风"},
			}}
		}
		if _, err := tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics)
			VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(id) DO NOTHING`, track.id, track.library, path,
			info.Size(), info.ModTime().UnixNano(), track.titleKey, normalize(track.title+" "+track.album+" "+track.artist), metadata, lyrics); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO artists VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, track.artistID, track.artist, track.artistKey, normalize(track.artist)); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO track_artists VALUES($1,$2,'artist'),($1,$2,'album_artist') ON CONFLICT DO NOTHING`, track.id, track.artistID); err != nil {
			return err
		}
	}

	now := time.Now().UTC()
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_shows(id,title,metadata) VALUES('demo-radio','合成电台',$1)
		ON CONFLICT DO NOTHING`, object{
		"author": "WildString", "description": "用合成音频体验播客播放和续听。",
		"feed_url": "", "cover_url": "", "auto_update": false, "update_interval_minutes": 60,
		"download_policy": "manual", "retention_policy": "keep", "last_updated_at": nil, "created_at": now, "storage_path": "",
	}); err != nil {
		return err
	}
	for n, title := range []string{"第一集 · 清晨", "第二集 · 夜色"} {
		id := fmt.Sprintf("demo-episode-%d", n+1)
		media := fmt.Sprintf("demo-%02d.mp3", n+1)
		published := now.AddDate(0, 0, n-2)
		if _, err := tx.Exec(ctx, `INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES($1,'demo-radio',$2,$3,$4)
			ON CONFLICT DO NOTHING`, id, media, published, object{"guid": id, "title": title, "description": "合成验收音频",
			"duration_seconds": 45, "episode_number": n + 1, "season_number": 1, "pub_date": published, "created_at": now}); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_follows VALUES('admin','demo-radio'),('demo-listener','demo-radio')
		ON CONFLICT DO NOTHING`); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_libraries(id,name) VALUES('family','家庭播客库') ON CONFLICT DO NOTHING;
	INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','demo-radio') ON CONFLICT DO NOTHING;
	INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family','admin','manager'),('family','demo-listener','viewer') ON CONFLICT DO NOTHING`); err != nil {
		return err
	}
	return tx.Commit(ctx)
}
