package main

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcastAutoDownloads(mux *http.ServeMux) {
	mux.HandleFunc("PUT /api/v1/podcasts/{show}/download-settings", s.protected(s.saveDownloadPreferences))
	mux.HandleFunc("POST /api/v1/podcasts/{show}/download-all", s.protected(s.saveAllEpisodes))
}

func (s *server) downloadPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	var doc object
	err := s.db.QueryRow(r.Context(), `SELECT jsonb_build_object(
		'download_policy',coalesce(p.download_policy,'none'),'retention_policy',coalesce(p.retention_policy,'keep'),
		'version',coalesce(p.version,1),'active',f.user_id IS NOT NULL,'slow_download',coalesce((s.metadata->>'slow_download')::boolean,false))
		FROM podcast_shows s LEFT JOIN podcast_download_preferences p ON p.show_id=s.id AND p.user_id=$1
		LEFT JOIN podcast_follows f ON f.show_id=s.id AND f.user_id=$1
		WHERE s.id=$2 AND EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=s.id AND a.user_id=$1)`,
		u.ID, r.PathValue("show")).Scan(&doc)
	if err == pgx.ErrNoRows {
		return failure(404, "podcast_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}

func (s *server) saveDownloadPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	var input struct {
		Version   int    `json:"version"`
		Download  string `json:"download_policy"`
		Retention string `json:"retention_policy"`
		Slow      *bool  `json:"slow_download"`
	}
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	if input.Retention == "" {
		input.Retention = "keep"
	}
	config := feedInput{DownloadPolicy: &input.Download, RetentionPolicy: &input.Retention}
	if input.Version < 1 || !config.valid() {
		return failure(422, "invalid_podcast_settings")
	}
	ctx := r.Context()
	show := r.PathValue("show")
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	var active, slow, manage bool
	err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM podcast_follows WHERE show_id=$2 AND user_id=$1),
		coalesce((s.metadata->>'slow_download')::boolean,false),
		EXISTS(SELECT FROM podcast_edit_access WHERE show_id=$2 AND user_id=$1 AND role='manager')
		FROM podcast_shows s JOIN podcast_visible_access a ON a.show_id=s.id AND a.user_id=$1 WHERE s.id=$2`, u.ID, show).Scan(&active, &slow, &manage)
	if err == pgx.ErrNoRows {
		return failure(404, "podcast_not_found")
	}
	if err != nil {
		return err
	}
	if !active && input.Download != "none" {
		return failure(409, "podcast_follow_required")
	}
	result, err := tx.Exec(ctx, `INSERT INTO podcast_download_preferences(user_id,show_id,version,download_policy,retention_policy)
		SELECT $1,$2,2,$4,$5 WHERE $3::int=1 OR EXISTS(
			SELECT 1 FROM podcast_download_preferences WHERE user_id=$1 AND show_id=$2)
		ON CONFLICT(user_id,show_id) DO UPDATE SET download_policy=excluded.download_policy,
			retention_policy=excluded.retention_policy,version=podcast_download_preferences.version+1
			WHERE podcast_download_preferences.version=$3`, u.ID, show, input.Version, input.Download, input.Retention)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "podcast_download_settings_conflict")
	}
	if input.Slow != nil && *input.Slow != slow {
		if !manage {
			return failure(403, "podcast_catalog_management_required")
		}
		if _, err := tx.Exec(ctx, `UPDATE podcast_shows SET metadata=metadata||jsonb_build_object('slow_download',$2::boolean) WHERE id=$1`,
			show, *input.Slow); err != nil {
			return err
		}
	}
	if err := reconcilePodcastDownloads(ctx, tx, show, u.ID); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	return s.downloadPreferences(w, r, u)
}

func reconcilePodcastDownloads(ctx context.Context, tx *eventTx, show, actor string) error {
	_, err := tx.Exec(ctx, `DELETE FROM podcast_automatic_saves a USING podcast_episodes e
		WHERE e.id=a.episode_id AND e.show_id=$1 AND ($2='' OR a.user_id=$2)`, show, actor)
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `WITH ranked AS (
		SELECT p.user_id,e.id,p.download_policy,p.retention_policy,coalesce(progress.completed,false) AS completed,
			row_number() OVER(PARTITION BY p.user_id ORDER BY e.published_at DESC,e.id) AS ordinal
		FROM podcast_download_preferences p JOIN podcast_active_follows f ON f.show_id=p.show_id AND f.user_id=p.user_id
		JOIN users u ON u.id=p.user_id AND u.enabled JOIN podcast_episodes e ON e.show_id=p.show_id
		LEFT JOIN podcast_progress progress ON progress.episode_id=e.id AND progress.user_id=p.user_id
		WHERE p.show_id=$1 AND ($2='' OR p.user_id=$2) AND p.download_policy<>'none'
	)
	INSERT INTO podcast_automatic_saves SELECT user_id,id FROM ranked WHERE
		(retention_policy<>'delete_after_played' OR NOT completed) AND (
			download_policy='all' OR (download_policy='unplayed' AND NOT completed) OR
			(download_policy='latest_3' AND ordinal<=3) OR (download_policy='latest_5' AND ordinal<=5) OR
			(download_policy='latest_10' AND ordinal<=10)) ON CONFLICT DO NOTHING`, show, actor)
	if err != nil {
		return err
	}
	queued, err := tx.Exec(ctx, `INSERT INTO podcast_download_jobs(episode_id,status) SELECT e.id,'queued'
		FROM podcast_episodes e WHERE e.show_id=$1 AND e.relative_path='' AND e.upstream_audio<>'' AND EXISTS(
			SELECT 1 FROM podcast_automatic_saves a WHERE a.episode_id=e.id)
		ON CONFLICT DO NOTHING`, show)
	if err != nil {
		return err
	}
	if queued.RowsAffected() > 0 {
		tx.downloadShow = show
	}
	return syncPodcastResourceState(ctx, tx, "", show)
}

func (s *server) saveAllEpisodes(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("show")
	if err := s.podcastRole(r, u, id, true); err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_saved_episodes SELECT $1,id FROM podcast_episodes
		WHERE show_id=$2 ON CONFLICT DO NOTHING`, u.ID, id); err != nil {
		return err
	}
	queued, err := tx.Exec(ctx, `INSERT INTO podcast_download_jobs(episode_id,status) SELECT id,'queued' FROM podcast_episodes
		WHERE show_id=$1 AND relative_path='' AND upstream_audio<>'' ON CONFLICT(episode_id) DO UPDATE
		SET status='queued',queued_at=now(),error=NULL WHERE podcast_download_jobs.status='failed'`, id)
	if err != nil {
		return err
	}
	if err := syncPodcastResourceState(ctx, tx, "", id); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if queued.RowsAffected() > 0 {
		s.publishDownloads(ctx, id, nil)
	}
	writeJSON(w, 200, object{"id": id, "status": "queued", "queued_episodes": queued.RowsAffected()})
	return nil
}
