package main

import (
	"context"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcastAdmin(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/podcast-libraries", s.protected(s.createPodcastLibrary))
	mux.HandleFunc("DELETE /api/v1/podcast-libraries/{library}", s.protected(s.deletePodcastLibrary))
	mux.HandleFunc("GET /api/v1/manage/podcasts", s.protected(s.managePodcasts))
	mux.HandleFunc("DELETE /api/v1/podcasts/{show}", s.protected(s.deletePodcast))
	mux.HandleFunc("POST /api/v1/podcasts/downloads/retry-failed", s.protected(s.retryPodcastDownloads))
	mux.HandleFunc("POST /api/v1/podcasts/downloads/clear-completed", s.protected(s.clearPodcastDownloads))
}

func (s *server) podcastTaskLibraries(r *http.Request, u user) ([]string, error) {
	if r.Method == http.MethodPost && r.URL.Query().Get("library_id") == "" {
		return nil, failure(422, "library_required")
	}
	var ids []string
	err := s.db.QueryRow(r.Context(), `SELECT ARRAY(SELECT l.id FROM podcast_libraries l LEFT JOIN podcast_library_members g
 ON g.library_id=l.id AND g.user_id=$1 WHERE ($2 OR g.role='manager') AND ($3='' OR l.id=$3))`, u.ID, u.Profile == "owner" && r.Method == http.MethodGet, r.URL.Query().Get("library_id")).Scan(&ids)
	if err == nil && len(ids) == 0 && (u.Profile != "owner" || r.URL.Query().Get("library_id") != "") {
		return nil, failure(403, "podcast_catalog_management_required")
	}
	return ids, err
}

// A program can be mounted in multiple libraries. Notify managers of the
// programs actually changed by a bulk retry or clear, including shared mounts.
func (s *server) updatePodcastDownloads(ctx context.Context, query string, args ...any) (int, error) {
	rows, err := s.db.Query(ctx, query+" RETURNING episode_id", args...)
	if err != nil {
		return 0, err
	}
	episodes, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return 0, err
	}
	if len(episodes) > 0 {
		s.publishDownloads(ctx, "", episodes)
	}
	return len(episodes), nil
}

func (s *server) retryPodcastDownloads(w http.ResponseWriter, r *http.Request, u user) error {
	ids, err := s.podcastTaskLibraries(r, u)
	if err != nil {
		return err
	}
	count, err := s.updatePodcastDownloads(r.Context(), `UPDATE podcast_download_jobs SET status='queued',queued_at=now(),error=NULL WHERE status='failed'
 AND episode_id IN (SELECT e.id FROM podcast_episodes e JOIN podcast_library_shows p ON e.show_id=p.show_id WHERE p.library_id=ANY($1))`, ids)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "ok", "retried_count": count})
	return nil
}

func (s *server) clearPodcastDownloads(w http.ResponseWriter, r *http.Request, u user) error {
	ids, err := s.podcastTaskLibraries(r, u)
	if err != nil {
		return err
	}
	if _, err := s.updatePodcastDownloads(r.Context(), `DELETE FROM podcast_download_history WHERE episode_id IN
 (SELECT e.id FROM podcast_episodes e JOIN podcast_library_shows p ON e.show_id=p.show_id WHERE p.library_id=ANY($1))`, ids); err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "ok"})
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
