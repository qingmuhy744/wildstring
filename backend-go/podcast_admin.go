package main

import (
	"context"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcastAdmin(mux *http.ServeMux) {
	mux.HandleFunc("DELETE /api/v1/podcasts/{show}", s.protected(s.deletePodcast))
	mux.HandleFunc("POST /api/v1/podcasts/downloads/retry-failed", s.protected(s.retryPodcastDownloads))
	mux.HandleFunc("POST /api/v1/podcasts/downloads/clear-completed", s.protected(s.clearPodcastDownloads))
}

func (s *server) retryPodcastDownloads(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(403, "podcast_catalog_management_required")
	}
	result, err := s.db.Exec(r.Context(), `UPDATE podcast_download_jobs SET status='queued',queued_at=now(),error=NULL WHERE status='failed'`)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "ok", "retried_count": result.RowsAffected()})
	return nil
}

func (s *server) clearPodcastDownloads(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(403, "podcast_catalog_management_required")
	}
	if _, err := s.db.Exec(r.Context(), "DELETE FROM podcast_download_history"); err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "ok"})
	return nil
}

func (s *server) deletePodcast(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	id := r.PathValue("show")
	if err := s.podcastRole(r, u, id, true); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	var found, busy bool
	err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM podcast_shows WHERE id=$1),EXISTS(
		SELECT 1 FROM podcast_episodes e WHERE e.show_id=$1 AND `+podcastResourceActive+`)`, id).Scan(&found, &busy)
	if err != nil {
		return err
	}
	if !found {
		return failure(404, "podcast_not_found")
	}
	if busy {
		return failure(409, "podcast_delete_busy")
	}
	rows, err := tx.Query(ctx, `SELECT DISTINCT e.relative_path FROM podcast_episodes e WHERE e.show_id=$1
		AND e.relative_path LIKE 'podcasts/%' AND NOT EXISTS(
			SELECT 1 FROM podcast_episodes other WHERE other.relative_path=e.relative_path AND other.show_id<>$1)`, id)
	if err != nil {
		return err
	}
	paths, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	if err := rewritePodcastQueue(ctx, tx, id, nil); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_shows WHERE id=$1", id); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for _, relative := range paths {
		if strings.HasPrefix(relative, "podcasts/") {
			_ = s.media.Remove(relative)
		}
	}
	writeJSON(w, 200, object{"id": id, "status": "deleted"})
	return nil
}

func rewritePodcastQueue(ctx context.Context, tx pgx.Tx, show string, replacements map[string]string) error {
	rows, err := tx.Query(ctx, `SELECT user_id,items FROM podcast_queues q WHERE EXISTS (
		SELECT 1 FROM jsonb_array_elements(q.items) item JOIN podcast_episodes e ON e.id=item->>'episode_id'
		WHERE e.show_id=$1) ORDER BY user_id FOR UPDATE`, show)
	if err != nil {
		return err
	}
	type queue struct {
		id    string
		items []queueItem
	}
	queues, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (queue, error) {
		var value queue
		err := row.Scan(&value.id, &value.items)
		return value, err
	})
	if err != nil {
		return err
	}
	rows, err = tx.Query(ctx, "SELECT id FROM podcast_episodes WHERE show_id=$1", show)
	if err != nil {
		return err
	}
	episodes, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	removed := map[string]bool{}
	for _, id := range episodes {
		removed[id] = true
	}
	for _, value := range queues {
		out := make([]queueItem, 0, len(value.items))
		seen := map[string]bool{}
		changed := false
		for _, item := range value.items {
			if replacement, ok := replacements[item.EpisodeID]; ok {
				item.EpisodeID = replacement
				changed = true
			} else if removed[item.EpisodeID] {
				if replacements == nil {
					changed = true
					continue
				}
			}
			if seen[item.EpisodeID] {
				changed = true
				continue
			}
			seen[item.EpisodeID] = true
			out = append(out, item)
		}
		if changed {
			if _, err := tx.Exec(ctx, `UPDATE podcast_queues SET items=$2,version=version+1,updated_at=$3 WHERE user_id=$1`,
				value.id, out, time.Now()); err != nil {
				return err
			}
		}
	}
	return nil
}
