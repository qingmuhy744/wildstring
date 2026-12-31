package main

import (
	"encoding/json"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) resolvePodcastQueue(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		EpisodeIDs []string `json:"episode_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.EpisodeIDs) == 0 {
		writeJSON(w, http.StatusOK, []any{})
		return nil
	}
	rows, err := s.db.Query(r.Context(), playbackEpisodes+` WHERE e.id=ANY($2)
		AND EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$1)`,
		u.ID, body.EpisodeIDs)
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
	writeJSON(w, http.StatusOK, ordered)
	return nil
}

func (s *server) podcastEpisodesList(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	showID := r.PathValue("show")
	show, err := s.showDocument(r, u)
	if err != nil {
		return err
	}
	q := r.URL.Query()
	limit, err := strconv.Atoi(q.Get("limit"))
	if q.Get("limit") == "" {
		limit = 25
	} else if err != nil || limit < 1 || limit > 100 {
		return failure(422, "invalid_limit")
	}
	order, field, filter, scope := q.Get("order"), q.Get("sort"), q.Get("filter"), q.Get("scope")
	if !slices.Contains([]string{"", "asc", "desc"}, order) || !slices.Contains([]string{"", "pub_date", "episode_number", "duration", "title"}, field) ||
		!slices.Contains([]string{"", "all", "unplayed", "favorited"}, filter) || !slices.Contains([]string{"", "all", "downloaded", "saved"}, scope) {
		return failure(422, "invalid_request")
	}
	type item struct {
		ID                      string `json:"id"`
		Version                 int64  `json:"version"`
		Saved                   bool   `json:"saved"`
		Completed               bool   `json:"completed"`
		Favorite                bool   `json:"favorite"`
		kept, downloaded, match bool
		sortKey                 string
	}
	// Keep descriptions out of the sort and bulk selection. Resolve the cursor before
	// applying filters so a newly completed episode can still anchor the next page.
	number := `coalesce((e.metadata->>'episode_number')::bigint,left(substring(e.metadata->>'title' from '(?:#|第)\s*([0-9]+)'),18)::bigint,0)`
	sortKey := "e.published_at"
	switch field {
	case "episode_number":
		sortKey = number
	case "duration":
		sortKey = "coalesce((e.metadata->>'duration_seconds')::numeric,0)"
	}
	direction := " DESC"
	if order == "asc" {
		direction = " ASC"
	}
	tie := " DESC"
	if sortKey == "e.published_at" && field != "title" {
		tie = direction
	}
	rows, err := s.db.Query(ctx, `SELECT e.id,coalesce(p.version,0),saved.user_id IS NOT NULL,coalesce(p.completed,false),f.user_id IS NOT NULL,
 automatic.user_id IS NOT NULL OR cached.user_id IS NOT NULL,e.relative_path<>'',
 CASE WHEN $3='' THEN true ELSE strpos(lower(e.metadata->>'title'),lower($3))>0 OR strpos(lower(coalesce(e.metadata->>'description','')),lower($3))>0 END,
 coalesce(e.metadata->>'title','')`+
		episodeJoins+` WHERE e.show_id=$2 ORDER BY `+sortKey+direction+`,e.published_at`+tie+`,`+number+tie+`,e.metadata->>'created_at'`+tie+`,e.id`+tie, u.ID, showID, strings.TrimSpace(q.Get("q")))
	if err != nil {
		return err
	}
	defer rows.Close()
	all := []item{}
	savedCount := 0
	for rows.Next() {
		var ep item
		if err := rows.Scan(&ep.ID, &ep.Version, &ep.Saved, &ep.Completed, &ep.Favorite, &ep.kept, &ep.downloaded, &ep.match, &ep.sortKey); err != nil {
			return err
		}
		ep.kept = ep.kept || ep.Saved
		if ep.kept {
			savedCount++
		}
		if field == "title" {
			ep.sortKey = browseSortKey(ep.sortKey)
		}
		all = append(all, ep)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	if field == "title" {
		slices.SortStableFunc(all, func(a, b item) int {
			if order == "asc" {
				return strings.Compare(a.sortKey, b.sortKey)
			}
			return strings.Compare(b.sortKey, a.sortKey)
		})
	}
	selection := r.PathValue("section") == "episode-selection"
	after := q.Get("after")
	page := []item{}
	ids := []string{}
	count, remaining := 0, 0
	for _, ep := range all {
		if ep.match && (scope != "saved" || ep.kept) && (scope != "downloaded" || ep.downloaded) && (filter != "unplayed" || !ep.Completed) && (filter != "favorited" || ep.Favorite) {
			count++
			if after == "" {
				remaining++
			}
			if after == "" && (selection || len(page) < limit) {
				page = append(page, ep)
				ids = append(ids, ep.ID)
			}
		}
		if ep.ID == after {
			after = ""
		}
	}
	if after != "" {
		return failure(422, "invalid_episode_cursor")
	}
	if selection {
		writeJSON(w, 200, page)
		return nil
	}
	var resume string
	if len(all) > 0 {
		err = s.db.QueryRow(ctx, `SELECT e.id FROM podcast_episodes e LEFT JOIN podcast_progress p ON p.user_id=$1 AND p.episode_id=e.id
   WHERE e.show_id=$2 ORDER BY coalesce(p.completed,false),
   CASE WHEN p.position_seconds>0 and NOT p.completed THEN p.updated_at END DESC NULLS LAST,e.published_at DESC,e.id DESC LIMIT 1`, u.ID, showID).Scan(&resume)
		if err != nil {
			return err
		}
		ids = append(ids, resume)
	}
	docs, err := s.db.Query(ctx, episodeDocuments+` WHERE e.show_id=$2 AND e.id=ANY($3)`, u.ID, showID, ids)
	if err != nil {
		return err
	}
	defer docs.Close()
	details := map[string]object{}
	for docs.Next() {
		var doc object
		if err := docs.Scan(&doc); err != nil {
			return err
		}
		desc, _ := doc["description"].(string)
		text := []rune(desc)
		doc["description_truncated"] = len(text) > 160
		doc["description"] = string(text[:min(160, len(text))])
		details[doc["id"].(string)] = doc
	}
	if err := docs.Err(); err != nil {
		return err
	}
	episodes := make([]object, 0, len(page))
	for _, ep := range page {
		episodes = append(episodes, details[ep.ID])
	}
	var cursor any
	if len(page) == limit && remaining > len(page) {
		cursor = page[len(page)-1].ID
	}
	writeJSON(w, 200, object{"podcast": show, "episodes": episodes, "total": count, "saved_episodes": savedCount, "resume_episode": details[resume], "next_cursor": cursor})
	return nil
}

func (s *server) podcastEpisodeActions(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Action   string           `json:"action"`
		IDs      []string         `json:"episode_ids"`
		Versions map[string]int64 `json:"versions"`
		Device   string           `json:"device_id"`
	}
	body.Device = "web"
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.IDs) == 0 || len(body.Device) == 0 || len(body.Device) > 128 {
		return failure(422, "invalid_episode_action")
	}
	show := r.PathValue("show")
	ctx := r.Context()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "SELECT 1 FROM users WHERE id=$1 FOR UPDATE", u.ID); err != nil {
		return err
	}
	progress := []episodeBookmark{}
	conflicts := map[string]int64{}
	for _, id := range body.IDs {
		var duration int64
		if err := tx.QueryRow(ctx, `SELECT coalesce((metadata->>'duration_seconds')::numeric,0)::bigint FROM podcast_episodes
			WHERE id=$1 AND show_id=$2 AND EXISTS(SELECT FROM podcast_visible_access WHERE user_id=$3 AND show_id=$2)`, id, show, u.ID).Scan(&duration); err != nil {
			if err == pgx.ErrNoRows {
				return failure(404, "podcast_episode_not_found")
			}
			return err
		}
		switch body.Action {
		case "save":
			_, err = s.retainEpisode(ctx, tx, u, id)
		case "release":
			_, err = tx.Exec(ctx, "DELETE FROM podcast_saved_episodes WHERE user_id=$1 AND episode_id=$2", u.ID, id)
		case "favorite":
			_, err = tx.Exec(ctx, "INSERT INTO podcast_favorites(user_id,episode_id) VALUES($1,$2) ON CONFLICT DO NOTHING", u.ID, id)
		case "unfavorite":
			_, err = tx.Exec(ctx, "DELETE FROM podcast_favorites WHERE user_id=$1 AND episode_id=$2", u.ID, id)
		case "complete", "uncomplete":
			r.SetPathValue("episode", id)
			old, readErr := loadEpisodeProgress(r, tx, u)
			if readErr != nil {
				return readErr
			}
			completed := body.Action == "complete"
			if old.Completed == completed {
				continue
			}
			if v, ok := body.Versions[id]; !ok || v != old.Version {
				conflicts[id] = old.Version
				continue
			}
			if duration == 0 {
				duration = max(1, old.Duration)
			}
			now := time.Now().UTC()
			next := episodeBookmark{EpisodeID: id, Version: old.Version + 1, SessionID: newID(""), DeviceID: body.Device, Sequence: 1, Duration: duration, Completed: completed, UpdatedAt: &now}
			if completed {
				next.Position = duration
			}
			err = writeEpisodeProgress(ctx, tx, u, next)
			progress = append(progress, next)
		default:
			return failure(422, "invalid_episode_action")
		}
		if err != nil {
			return err
		}
		if body.Action == "release" || body.Action == "favorite" || body.Action == "unfavorite" {
			if err = syncPodcastResourceState(ctx, tx, id, ""); err != nil {
				return err
			}
		}
	}
	if len(progress) != 0 {
		if err := reconcilePodcastDownloads(ctx, tx, show, u.ID); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"progress": progress, "conflicts": conflicts})
	return nil
}
