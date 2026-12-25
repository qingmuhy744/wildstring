package main

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
)

// Repeated pauses and seeks keep the original invitation time. A seek by
// itself never claims playback, and only a committed change wakes peers.
func recordLongPause(ctx context.Context, tx pgx.Tx, actor, kind, id, device, session string, version int64, event, source string) (bool, error) {
	if event != "pause" && event != "paused" && event != "seek" {
		tag, err := tx.Exec(ctx, `DELETE FROM long_form_pauses WHERE user_id=$1 AND kind=$2 AND content_id=$3 AND version=$4`, actor, kind, id, version-1)
		return tag.RowsAffected() > 0, err
	}
	tag, err := tx.Exec(ctx, `UPDATE long_form_pauses SET version=$6,source=nullif($7,'')
  WHERE user_id=$1 AND kind=$2 AND content_id=$3 AND device_id=$4 AND session_id=$5 AND version=$6-1`,
		actor, kind, id, device, session, version, source)
	if err != nil || event == "seek" || tag.RowsAffected() > 0 {
		return tag.RowsAffected() > 0, err
	}
	_, err = tx.Exec(ctx, `INSERT INTO long_form_pauses(user_id,kind,content_id,device_id,session_id,version,source)
 VALUES($1,$2,$3,$4,$5,$6,nullif($7,'')) ON CONFLICT(user_id) DO UPDATE SET kind=excluded.kind,
 content_id=excluded.content_id,device_id=excluded.device_id,session_id=excluded.session_id,
 version=excluded.version,source=excluded.source,paused_at=excluded.paused_at`, actor, kind, id, device, session, version, source)
	return err == nil, err
}

func (s *server) longPause(r *http.Request, u user, music playbackSnapshot) (object, error) {
	var kind, id, device string
	var version int64
	var source *string
	var paused time.Time
	var title, subtitle string
	var position int64
	var chapter *int
	var rate float64
	// Resolve the pointer and permissions together. A replaced session, removed
	// recording or lost grant cannot surface a stale or inaccessible title.
	err := s.db.QueryRow(r.Context(), `SELECT p.kind,p.content_id,p.device_id,p.version,p.source,p.paused_at,
 coalesce(sh.title,b.title),coalesce(e.metadata->>'title',''),coalesce(g.position_seconds*1000,(a.state->>'chapter_position_ms')::bigint,0),
 (a.state->>'chapter_index')::int,coalesce((a.state->>'playback_rate')::float8,1)
 FROM long_form_pauses p
 LEFT JOIN podcast_progress g ON p.kind='podcast' AND (g.user_id,g.episode_id,g.session_id,g.device_id,g.version)=(p.user_id,p.content_id,p.session_id,p.device_id,p.version) AND NOT g.completed
 LEFT JOIN podcast_episodes e ON e.id=g.episode_id
 LEFT JOIN podcast_shows sh ON sh.id=e.show_id
 LEFT JOIN book_listening_progress a ON p.kind='audiobook' AND (a.user_id,a.book_id,a.session_id,a.device_id,a.version)=(p.user_id,p.content_id,p.session_id,p.device_id,p.version) AND NOT coalesce((a.state->>'completed')::boolean,false)
 LEFT JOIN books b ON b.id=a.book_id
 LEFT JOIN book_libraries l ON l.id=b.library_id
 WHERE p.user_id=$1 AND p.paused_at BETWEEN now()-interval '30 minutes' AND now()
 AND ((sh.id IS NOT NULL AND ($3 OR EXISTS(SELECT 1 FROM podcast_catalog_access c WHERE c.user_id=$1 AND c.show_id=sh.id))) OR (l.id IS NOT NULL AND `+visibleBookLibrary+`))`, u.ID, u.Profile, managesPodcasts(u)).Scan(&kind, &id, &device, &version, &source, &paused, &title, &subtitle, &position, &chapter, &rate)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if music.Eligible && !paused.After(*music.PausedAt) {
		return nil, nil
	}
	if kind == "audiobook" {
		files, err := s.bookAudioFiles(r, id)
		if err != nil {
			return nil, err
		}
		chapters := bookAudioChapters(files)
		if chapter == nil || *chapter < 0 || *chapter >= len(chapters) || chapters[*chapter].Hidden {
			return nil, nil
		}
		subtitle = chapters[*chapter].Title
	}
	return object{"kind": kind, "content_id": id, "device_id": device, "version": version, "source": source, "paused_at": paused.UTC(), "title": title, "subtitle": subtitle, "position_ms": position, "chapter_index": chapter, "playback_rate": rate}, nil
}
