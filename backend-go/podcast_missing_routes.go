package main

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
)

func (s *server) resolvePodcastQueue(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		EpisodeIDs []string `json:"episode_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.EpisodeIDs) == 0 {
		writeJSON(w, http.StatusOK, object{"items": []any{}})
		return nil
	}
	rows, err := s.db.Query(r.Context(), episodeDocuments+` WHERE e.id=ANY($2)
		AND ($3 OR EXISTS(SELECT 1 FROM podcast_catalog_access a WHERE a.show_id=e.show_id AND a.user_id=$1))`,
		u.ID, body.EpisodeIDs, managesPodcasts(u))
	if err != nil {
		return err
	}
	docs, err := collectJSON(rows)
	if err != nil {
		return err
	}
	byID := make(map[string]json.RawMessage, len(docs))
	for _, raw := range docs {
		var meta struct {
			ID string `json:"id"`
		}
		if json.Unmarshal(raw, &meta) == nil && meta.ID != "" {
			byID[meta.ID] = raw
		}
	}
	ordered := make([]json.RawMessage, 0, len(body.EpisodeIDs))
	for _, id := range body.EpisodeIDs {
		if raw, ok := byID[id]; ok {
			ordered = append(ordered, raw)
		}
	}
	writeJSON(w, http.StatusOK, object{"items": ordered})
	return nil
}

func (s *server) podcastEpisodesList(w http.ResponseWriter, r *http.Request, u user) error {
	showID := r.PathValue("show")
	if !managesPodcasts(u) {
		var allowed bool
		if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM podcast_catalog_access WHERE show_id=$1 AND user_id=$2)`, showID, u.ID).Scan(&allowed); err != nil {
			return err
		}
		if !allowed {
			return failure(http.StatusNotFound, "podcast_not_found")
		}
	}
	limit := 50
	if raw := r.URL.Query().Get("limit"); raw != "" {
		if v, err := strconv.Atoi(raw); err == nil && v > 0 && v <= 500 {
			limit = v
		}
	}
	offset := 0
	if raw := r.URL.Query().Get("offset"); raw != "" {
		if v, err := strconv.Atoi(raw); err == nil && v >= 0 {
			offset = v
		}
	}
	filter := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("filter")))
	extraWhere := ""
	switch filter {
	case "unplayed":
		extraWhere = " AND NOT coalesce(p.completed,false)"
	case "downloaded":
		extraWhere = " AND e.relative_path<>''"
	case "favorites", "loved":
		extraWhere = " AND f.user_id IS NOT NULL"
	}
	rows, err := s.db.Query(r.Context(), episodeDocuments+` WHERE e.show_id=$2`+extraWhere+`
		ORDER BY e.published_at DESC, e.id LIMIT $3 OFFSET $4`, u.ID, showID, limit, offset)
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	var total int64
	if err := s.db.QueryRow(r.Context(), `SELECT count(*) FROM podcast_episodes WHERE show_id=$1`, showID).Scan(&total); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"items":  items,
		"total":  total,
		"limit":  limit,
		"offset": offset,
	})
	return nil
}

func (s *server) podcastPlaybackSummary(w http.ResponseWriter, r *http.Request, u user) error {
	showID := r.PathValue("show")
	var total, completed, inProgress int64
	err := s.db.QueryRow(r.Context(), `SELECT
		count(e.id),
		count(e.id) FILTER (WHERE coalesce(p.completed,false)),
		count(e.id) FILTER (WHERE NOT coalesce(p.completed,false) AND coalesce(p.position_seconds,0)>0)
		FROM podcast_episodes e
		LEFT JOIN podcast_progress p ON p.episode_id=e.id AND p.user_id=$1
		WHERE e.show_id=$2`, u.ID, showID).Scan(&total, &completed, &inProgress)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"podcast_id":  showID,
		"total":       total,
		"completed":   completed,
		"in_progress": inProgress,
		"unplayed":    total - completed,
	})
	return nil
}

func (s *server) podcastEpisodeSelection(w http.ResponseWriter, r *http.Request, u user) error {
	showID := r.PathValue("show")
	rows, err := s.db.Query(r.Context(), `SELECT e.id FROM podcast_episodes e
		WHERE e.show_id=$1 ORDER BY e.published_at DESC, e.id`, showID)
	if err != nil {
		return err
	}
	defer rows.Close()
	ids := []string{}
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return err
		}
		ids = append(ids, id)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"podcast_id": showID, "episode_ids": ids, "count": len(ids)})
	return nil
}

func (s *server) podcastEpisodeActions(w http.ResponseWriter, r *http.Request, u user) error {
	showID := r.PathValue("show")
	var body struct {
		Action     string   `json:"action"`
		EpisodeIDs []string `json:"episode_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.EpisodeIDs) == 0 {
		writeJSON(w, http.StatusOK, object{"ok": true, "updated": 0})
		return nil
	}
	ctx := r.Context()
	var updated int64
	switch body.Action {
	case "mark_played":
		tag, err := s.db.Exec(ctx, `INSERT INTO podcast_progress
			(user_id, episode_id, version, session_id, device_id, sequence, position_seconds, duration_seconds, completed, updated_at)
			SELECT $1, e.id, 1, 'batch', 'server', 1, 0, 0, true, now()
			FROM podcast_episodes e WHERE e.show_id=$2 AND e.id=ANY($3)
			ON CONFLICT (user_id, episode_id) DO UPDATE SET completed=true, version=podcast_progress.version+1, updated_at=now()`,
			u.ID, showID, body.EpisodeIDs)
		if err != nil {
			return err
		}
		updated = tag.RowsAffected()
	case "mark_unplayed":
		tag, err := s.db.Exec(ctx, `UPDATE podcast_progress p SET completed=false, position_seconds=0,
			version=p.version+1, updated_at=now()
			FROM podcast_episodes e WHERE p.episode_id=e.id AND e.show_id=$2 AND p.user_id=$1 AND p.episode_id=ANY($3)`,
			u.ID, showID, body.EpisodeIDs)
		if err != nil {
			return err
		}
		updated = tag.RowsAffected()
	case "favorite":
		tag, err := s.db.Exec(ctx, `INSERT INTO podcast_favorites(user_id, episode_id)
			SELECT $1, e.id FROM podcast_episodes e WHERE e.show_id=$2 AND e.id=ANY($3)
			ON CONFLICT DO NOTHING`, u.ID, showID, body.EpisodeIDs)
		if err != nil {
			return err
		}
		updated = tag.RowsAffected()
	case "unfavorite":
		tag, err := s.db.Exec(ctx, `DELETE FROM podcast_favorites f USING podcast_episodes e
			WHERE f.episode_id=e.id AND e.show_id=$2 AND f.user_id=$1 AND f.episode_id=ANY($3)`,
			u.ID, showID, body.EpisodeIDs)
		if err != nil {
			return err
		}
		updated = tag.RowsAffected()
	default:
		return failure(http.StatusUnprocessableEntity, "invalid_episode_action")
	}
	writeJSON(w, http.StatusOK, object{"ok": true, "action": body.Action, "updated": updated})
	return nil
}
