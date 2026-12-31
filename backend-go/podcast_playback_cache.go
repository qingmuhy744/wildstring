package main

import (
	"context"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

type podcastPlaybackPrefs struct {
	UserID  string `json:"user_id"`
	Cache   bool   `json:"auto_cache_current"`
	Next    bool   `json:"prefetch_next"`
	Network string `json:"network_policy"`
	Version int    `json:"version"`
}

func readPodcastPlaybackPrefs(ctx context.Context, db queryable, id string) (podcastPlaybackPrefs, error) {
	value := podcastPlaybackPrefs{UserID: id, Cache: true, Network: "wifi", Version: 1}
	err := db.QueryRow(ctx, `SELECT auto_cache_current,prefetch_next,network_policy,version
		FROM podcast_playback_settings WHERE user_id=$1`, id).
		Scan(&value.Cache, &value.Next, &value.Network, &value.Version)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	return value, err
}

func (s *server) podcastPlaybackSettings(w http.ResponseWriter, r *http.Request, u user) error {
	value, err := readPodcastPlaybackPrefs(r.Context(), s.db, u.ID)
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func (s *server) updatePodcastPlaybackSettings(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Cache   *bool  `json:"auto_cache_current"`
		Next    *bool  `json:"prefetch_next"`
		Network string `json:"network_policy"`
		Version int    `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.Cache == nil || body.Next == nil || (body.Network != "wifi" && body.Network != "off" && body.Network != "any") {
		return failure(422, "invalid_podcast_network_policy")
	}
	value := podcastPlaybackPrefs{UserID: u.ID}
	err := s.db.QueryRow(r.Context(), `INSERT INTO podcast_playback_settings(user_id,auto_cache_current,prefetch_next,network_policy,version)
		SELECT $1,$2,$3,$4,2 WHERE $5::int=1 OR EXISTS(SELECT 1 FROM podcast_playback_settings WHERE user_id=$1)
		ON CONFLICT(user_id) DO UPDATE SET auto_cache_current=excluded.auto_cache_current,prefetch_next=excluded.prefetch_next,
			network_policy=excluded.network_policy,version=podcast_playback_settings.version+1
		WHERE podcast_playback_settings.version=$5 RETURNING auto_cache_current,prefetch_next,network_policy,version`,
		u.ID, *body.Cache, *body.Next, body.Network, body.Version).
		Scan(&value.Cache, &value.Next, &value.Network, &value.Version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "podcast_playback_settings_conflict")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func queuePodcastPlaybackCache(ctx context.Context, tx *eventTx, episode, user, network string) error {
	prefs, err := readPodcastPlaybackPrefs(ctx, tx, user)
	if err != nil {
		return err
	}
	if !prefs.Cache || prefs.Network == "off" || (prefs.Network == "wifi" && network != "wifi") {
		return nil
	}
	ids := []string{episode}
	if prefs.Next {
		var next string
		err := tx.QueryRow(ctx, `SELECT next.id FROM podcast_episodes current
			JOIN podcast_episodes next ON next.show_id=current.show_id AND (next.published_at,next.id)<(current.published_at,current.id)
			WHERE current.id=$1 ORDER BY next.published_at DESC,next.id DESC LIMIT 1`, episode).Scan(&next)
		if err == nil {
			ids = append(ids, next)
		} else if !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_playback_cache SELECT $1,id FROM podcast_episodes WHERE id=ANY($2) ON CONFLICT DO NOTHING`, user, ids); err != nil {
		return err
	}
	queued, err := tx.Exec(ctx, `INSERT INTO podcast_download_jobs(episode_id,status)
		SELECT id,'queued' FROM podcast_episodes e WHERE e.id=ANY($1) AND e.relative_path='' AND e.upstream_audio<>''
		ON CONFLICT DO NOTHING`, ids)
	if queued.RowsAffected() > 0 {
		tx.downloadEpisodes = ids
	}
	return err
}
