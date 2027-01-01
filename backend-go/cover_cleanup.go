package main

import (
	"context"
	"errors"
	"io/fs"
	"log"
	"regexp"
	"slices"
	"strings"
	"time"
)

const (
	coverCacheDir       = "cache/covers"
	coverCacheLimit     = 512 << 20
	coverCacheRetention = 30 * 24 * time.Hour
	coverWriteGrace     = 24 * time.Hour
)

func (s *server) runCoverCleanup(ctx context.Context) {
	tick := time.NewTicker(time.Hour)
	defer tick.Stop()
	for {
		now := time.Now()
		if err := s.pruneCoverCache(ctx, now, coverCacheLimit); err != nil && ctx.Err() == nil {
			log.Printf("cover thumbnail cleanup: %v", err)
		}
		if err := s.pruneCoverUploads(ctx, now); err != nil && ctx.Err() == nil {
			log.Printf("cover upload cleanup: %v", err)
		}
		if err := s.pruneProviderCovers(ctx, now); err != nil && ctx.Err() == nil {
			log.Printf("provider cover cleanup: %v", err)
		}
		if err := s.pruneEbookTTSCache(ctx, now, ebookTTSWriteGrace); err != nil && ctx.Err() == nil {
			log.Printf("ebook tts cache cleanup: %v", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}

func (s *server) pruneCoverCache(ctx context.Context, now time.Time, limit int64) error {
	entries, err := fs.ReadDir(s.media.FS(), coverCacheDir)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	var total int64
	var files []fs.FileInfo
	for _, e := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		info, err := e.Info()
		if err != nil || !info.Mode().IsRegular() {
			continue
		}
		if strings.HasPrefix(e.Name(), ".stage-") && now.Sub(info.ModTime()) > coverWriteGrace {
			_ = s.media.Remove(coverCacheDir + "/" + e.Name())
		} else if strings.HasSuffix(e.Name(), ".jpg") {
			files = append(files, info)
			total += info.Size()
		}
	}
	slices.SortFunc(files, func(a, b fs.FileInfo) int { return a.ModTime().Compare(b.ModTime()) })
	for _, f := range files {
		if total <= limit && now.Sub(f.ModTime()) <= coverCacheRetention {
			break
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := s.media.Remove(coverCacheDir + "/" + f.Name()); err == nil || errors.Is(err, fs.ErrNotExist) {
			total -= f.Size()
		}
	}
	return nil
}

// New uploads, artwork imported by digest, and copies made by album-track drafts.
var providerCoverName = regexp.MustCompile(`^([a-f0-9]{32}([a-f0-9]{32})?\.jpg|reuse-[a-f0-9]{32})$`)

// Keep both sides of history and all draft snapshots, including the previous
// cover restored by undoing a combined metadata and artwork review.
const providerCoverReferences = `WITH draft_snapshots(snapshot) AS (
 SELECT revert_values FROM go_agent_cover_drafts WHERE revert_values IS NOT NULL
 UNION ALL SELECT revert_values->'cover' FROM go_agent_drafts WHERE revert_values ? 'cover'
), paths(path) AS (
 SELECT cover_path FROM tracks
 UNION ALL SELECT original_path FROM music_cover_overrides
 UNION ALL SELECT cover_path FROM podcast_library_shows
 UNION ALL SELECT snapshot#>>'{cover,path}' FROM track_edit_history h
   CROSS JOIN LATERAL (VALUES(h.before_state),(h.after_state)) states(snapshot)
   WHERE h.action='track_metadata'
 UNION ALL SELECT item->>'filename' FROM album_edit_history h
   CROSS JOIN LATERAL (VALUES(h.before_state),(h.after_state)) states(snapshot)
   CROSS JOIN LATERAL jsonb_path_query(snapshot,'$.tracks[*]') item
   WHERE h.action='cover'
 UNION ALL SELECT image_path FROM go_agent_cover_drafts
 UNION ALL SELECT target->>'cover_path' FROM go_agent_cover_drafts d
   CROSS JOIN LATERAL jsonb_path_query(d.targets,'$[*]') target
 UNION ALL SELECT snapshot->>'applied_path' FROM draft_snapshots
 UNION ALL SELECT target->>'cover_path' FROM draft_snapshots
   CROSS JOIN LATERAL jsonb_path_query(snapshot,'$.targets[*]') target
) SELECT DISTINCT path FROM paths WHERE path LIKE 'provider-covers/%'`

func (s *server) pruneProviderCovers(ctx context.Context, now time.Time) error {
	entries, err := fs.ReadDir(s.media.FS(), "provider-covers")
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	orphans := make(map[string]bool)
	for _, e := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !providerCoverName.MatchString(e.Name()) {
			continue
		}
		if info, err := e.Info(); err == nil && info.Mode().IsRegular() && now.Sub(info.ModTime()) > coverWriteGrace {
			orphans["provider-covers/"+e.Name()] = true
		}
	}
	if len(orphans) == 0 {
		return nil
	}
	rows, err := s.db.Query(ctx, providerCoverReferences)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var path string
		if err := rows.Scan(&path); err != nil {
			return err
		}
		delete(orphans, path)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for path := range orphans {
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := s.media.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}
