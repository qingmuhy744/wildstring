package main

import (
	"context"
	"encoding/json"
	"errors"
	"mime"
	"net/http"
	"path"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcasts(mux *http.ServeMux) {
	s.registerRSS(mux)
	s.registerOPML(mux)
	s.registerPodcastDownloads(mux)
	s.registerPodcastAutoDownloads(mux)
	s.registerPodcastResources(mux)
	s.registerPodcastPublishers(mux)
	s.registerPodcastAdmin(mux)
	s.registerPodcastIdentity(mux)
	mux.HandleFunc("GET /api/v1/podcasts/search-settings", s.protected(s.getDirectorySettings))
	mux.HandleFunc("PUT /api/v1/podcasts/search-settings", s.protected(s.updateDirectorySettings))
	mux.HandleFunc("GET /api/v1/podcasts/content-search", s.protected(s.searchPodcastContent))
	mux.HandleFunc("GET /api/v1/podcasts/search", s.protected(s.searchDirectory))
	mux.HandleFunc("GET /api/v1/podcasts/people/search", s.protected(s.searchPodcastSpeech))
	mux.HandleFunc("GET /api/v1/podcasts/discover", s.protected(s.discoverDirectory))
	mux.HandleFunc("GET /api/v1/podcasts/directory-cover/{key}", s.protected(s.directoryCover))
	mux.HandleFunc("GET /api/v1/podcasts/playback-settings", s.protected(s.podcastPlaybackSettings))
	mux.HandleFunc("PUT /api/v1/podcasts/playback-settings", s.protected(s.updatePodcastPlaybackSettings))
	mux.HandleFunc("GET /api/v1/podcasts", s.protected(s.podcasts))
	mux.HandleFunc("GET /api/v1/podcasts/{show}", s.protected(s.podcast))
	mux.HandleFunc("PUT /api/v1/podcasts/{show}/follow", s.protected(s.followPodcast))
	mux.HandleFunc("GET /api/v1/podcasts/{show}/{section}", s.protected(s.podcastSection))
	mux.HandleFunc("GET /api/v1/podcasts/episodes/{episode}/stream", s.protected(s.episodeStream))
	mux.HandleFunc("GET /api/v1/podcasts/episodes/{episode}/progress", s.protected(s.episodeProgress))
	mux.HandleFunc("PUT /api/v1/podcasts/episodes/{episode}/progress", s.protected(s.saveEpisodeProgress))
	mux.HandleFunc("GET /api/v1/podcasts/favorites/ids", s.protected(s.episodeFavoriteIDs))
	mux.HandleFunc("GET /api/v1/podcasts/favorites", s.protected(s.episodeFavorites))
	mux.HandleFunc("PUT /api/v1/podcasts/episodes/{episode}/favorite", s.protected(s.favoriteEpisode))
	mux.HandleFunc("GET /api/v1/podcasts/queue", s.protected(s.podcastQueue))
	mux.HandleFunc("PUT /api/v1/podcasts/queue", s.protected(s.savePodcastQueue))
	mux.HandleFunc("GET /api/v1/podcasts/queue/preferences", s.protected(s.getQueuePreferences))
	mux.HandleFunc("PUT /api/v1/podcasts/queue/preferences", s.protected(s.saveQueuePreferences))
	mux.HandleFunc("GET /api/v1/podcasts/resume-mode", s.protected(s.podcastResume))
	mux.HandleFunc("PUT /api/v1/podcasts/resume-mode", s.protected(s.savePodcastResume))
}

const showCoverField = `'cover_url',CASE WHEN coalesce(s.metadata->>'upstream_cover','')<>'' OR s.itunes_id IS NOT NULL OR EXISTS(SELECT 1 FROM podcast_show_artwork a WHERE a.show_id=s.id) OR EXISTS(SELECT FROM podcast_library_shows m JOIN podcast_library_members g USING(library_id) WHERE m.show_id=s.id AND g.user_id=$1 AND m.cover_path IS NOT NULL) THEN '/api/v1/podcasts/'||s.id||'/cover' ELSE '' END`

const showDocuments = showFields + " AND g.user_id IS NOT NULL" + showDetails
const showFields = `SELECT (s.metadata - 'upstream_cover' - 'description_override' - 'title_override' - 'rss_people') || jsonb_build_object('id',s.id,'title',s.title,
 'libraries', (SELECT coalesce(jsonb_agg(jsonb_build_object('id',l.id,'name',l.name,'role',coalesce(g.role,'')) ORDER BY l.name,l.id),'[]')
 FROM podcast_library_shows m JOIN podcast_libraries l ON l.id=m.library_id LEFT JOIN podcast_library_members g ON g.library_id=l.id AND g.user_id=$1 WHERE m.show_id=s.id`
const showDetails = `),
    'can_manage',EXISTS(SELECT FROM podcast_edit_access g WHERE g.show_id=s.id AND g.user_id=$1 AND g.role='manager'),
    'can_edit',EXISTS(SELECT FROM podcast_edit_access g WHERE g.show_id=s.id AND g.user_id=$1),
    'publisher_version',s.publisher_version,'publisher',(SELECT jsonb_build_object('id',pp.id,'name',pp.name) FROM podcast_publishers pp WHERE pp.id=s.publisher_id),
	'followed',f.user_id IS NOT NULL,` + showCoverField + `,
	'follower_count',(SELECT count(*) FROM podcast_active_follows WHERE show_id=s.id),
	'total_episodes',count(e.id),'downloaded_episodes',count(e.id) FILTER(WHERE e.relative_path<>''),
	'unplayed_episodes',count(e.id) FILTER(WHERE NOT coalesce(p.completed,false))) AS document
	FROM podcast_shows s LEFT JOIN podcast_follows f ON f.show_id=s.id AND f.user_id=$1
	LEFT JOIN podcast_episodes e ON e.show_id=s.id
	LEFT JOIN podcast_progress p ON p.episode_id=e.id AND p.user_id=$1`

const episodeDocuments = `SELECT (e.metadata - 'rss_hotwords') || jsonb_build_object(
	'audio_url',coalesce(nullif(e.upstream_audio,''),'/api/v1/podcasts/episodes/'||e.id||'/stream'),
	'download_status',coalesce(j.status,CASE WHEN e.relative_path<>'' THEN 'downloaded' ELSE 'none' END),
	'resource_saved',saved.user_id IS NOT NULL,'resource_automatic',automatic.user_id IS NOT NULL,
	'resource_playback_cached',cached.user_id IS NOT NULL,` + episodePlaybackFields + episodeJoins

const playbackEpisodes = `SELECT jsonb_build_object(
	'title',e.metadata->'title','duration_seconds',e.metadata->'duration_seconds','pub_date',e.metadata->'pub_date',
	'episode_number',e.metadata->'episode_number','season_number',e.metadata->'season_number',
	'created_at',e.metadata->'created_at',` + episodePlaybackFields + episodePlaybackJoins

const episodePlaybackFields = `
	'id',e.id,'podcast_id',e.show_id,'position_seconds',coalesce(p.position_seconds,0),
	'progress_version',coalesce(p.version,0),'completed',coalesce(p.completed,false),'favorite',f.user_id IS NOT NULL,
	'favorited',f.user_id IS NOT NULL,'loved',f.user_id IS NOT NULL,'favorited_at',f.created_at,
	'podcast_title',p_show.title,'author',p_show.metadata->>'author','cover_url',CASE WHEN coalesce(p_show.metadata->>'upstream_cover','')<>'' OR p_show.itunes_id IS NOT NULL OR EXISTS(SELECT 1 FROM podcast_show_artwork a WHERE a.show_id=p_show.id) OR EXISTS(SELECT FROM podcast_library_shows m JOIN podcast_library_members g USING(library_id) WHERE m.show_id=p_show.id AND g.user_id=$1 AND m.cover_path IS NOT NULL) THEN '/api/v1/podcasts/'||p_show.id||'/cover' ELSE '' END,'last_listened_at',p.updated_at)`

const episodePlaybackJoins = `
	FROM podcast_episodes e JOIN podcast_shows p_show ON p_show.id=e.show_id LEFT JOIN podcast_progress p ON p.episode_id=e.id AND p.user_id=$1
	LEFT JOIN podcast_favorites f ON f.episode_id=e.id AND f.user_id=$1`

const episodeJoins = episodePlaybackJoins + `
	LEFT JOIN podcast_saved_episodes saved ON saved.episode_id=e.id AND saved.user_id=$1
	LEFT JOIN podcast_automatic_saves automatic ON automatic.episode_id=e.id AND automatic.user_id=$1
	LEFT JOIN podcast_playback_cache cached ON cached.episode_id=e.id AND cached.user_id=$1
	LEFT JOIN podcast_download_jobs j ON j.episode_id=e.id`

func (s *server) podcasts(w http.ResponseWriter, r *http.Request, u user) error {
	return s.listPodcasts(w, r, u, false)
}

func (s *server) managePodcasts(w http.ResponseWriter, r *http.Request, u user) error {
	return s.listPodcasts(w, r, u, true)
}

func (s *server) listPodcasts(w http.ResponseWriter, r *http.Request, u user, manage bool) error {
	library := r.URL.Query().Get("library_id")
	query := showDocuments
	filter := `g.user_id=$1 AND g.displayed`
	if manage {
		if u.Profile == "owner" {
			query = showFields + showDetails
			filter = "true"
		} else {
			query = showFields + " AND g.role='manager'" + showDetails
			if _, err := s.podcastTaskLibraries(r, u); err != nil {
				return err
			}
			filter = "g.user_id=$1 AND g.role='manager'"
		}
	}
	rows, err := s.db.Query(r.Context(), query+` WHERE (NOT $2 OR f.user_id IS NOT NULL)
 AND EXISTS(SELECT FROM podcast_library_shows m LEFT JOIN podcast_library_members g ON g.library_id=m.library_id AND g.user_id=$1
 WHERE m.show_id=s.id AND ($3='' OR m.library_id=$3) AND `+filter+`)
 GROUP BY s.id,f.user_id ORDER BY s.title,s.id`, u.ID, r.URL.Query().Get("followed") == "true", library)
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, items)
	return nil
}

func (s *server) showDocument(r *http.Request, u user) (json.RawMessage, error) {
	ctx := r.Context()
	id := r.PathValue("show")
	var show json.RawMessage
	query, group := showDocuments, ` GROUP BY s.id,f.user_id`
	if r.PathValue("section") == "playback" {
		query = `SELECT jsonb_build_object('id',s.id,'title',s.title,'author',s.metadata->'author',` + showCoverField + `) FROM podcast_shows s`
		group = ""
	}
	err := s.db.QueryRow(ctx, query+` WHERE s.id=$2 AND
        EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=s.id AND a.user_id=$1)`+group, u.ID, id).Scan(&show)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "podcast_not_found")
	}
	if err != nil {
		return nil, err
	}
	return show, nil
}

func (s *server) podcast(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("show")
	show, err := s.showDocument(r, u)
	if err != nil {
		return err
	}
	query := episodeDocuments
	if r.PathValue("section") == "playback" {
		query = playbackEpisodes
	}
	rows, err := s.db.Query(ctx, query+` WHERE e.show_id=$2 ORDER BY e.published_at DESC,e.id`, u.ID, id)
	if err != nil {
		return err
	}
	episodes, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"podcast": show, "episodes": episodes})
	return nil
}

func (s *server) followPodcast(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Followed *bool `json:"followed"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Followed == nil {
		return failure(422, "invalid_request")
	}
	id := r.PathValue("show")
	ctx := r.Context()
	var exists bool
	if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM podcast_shows s WHERE id=$1 AND
		EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=s.id AND a.user_id=$2))`,
		id, u.ID).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return failure(404, "podcast_not_found")
	}
	if *body.Followed {
		if err := s.followRSS(ctx, u.ID, id); err != nil {
			return err
		}
	} else {
		tx, err := s.beginEvents(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		if err := lockPodcastResources(ctx, tx); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, "DELETE FROM podcast_follows WHERE user_id=$1 AND show_id=$2", u.ID, id); err != nil {
			return err
		}
		if err := reconcilePodcastDownloads(ctx, tx, id, u.ID); err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
	}
	writeJSON(w, 200, object{"followed": *body.Followed})
	return nil
}

func (s *server) podcastSection(w http.ResponseWriter, r *http.Request, u user) error {
	if r.PathValue("show") == "episodes" {
		r.SetPathValue("episode", r.PathValue("section"))
		return s.episode(w, r, u)
	}
	if r.PathValue("section") == "download-settings" {
		return s.downloadPreferences(w, r, u)
	}
	if r.PathValue("section") == "cover" {
		return s.programmeCover(w, r, u)
	}
	if r.PathValue("section") == "storage" {
		return s.podcastStorage(w, r, u)
	}
	if r.PathValue("section") == "people" {
		r.SetPathValue("podcast_id", r.PathValue("show"))
		return s.listPodcastPeople(w, r, u)
	}
	if r.PathValue("section") == "episode-selection" || r.PathValue("section") == "episodes" {
		return s.podcastEpisodesList(w, r, u)
	}
	if r.PathValue("section") == "playback" {
		return s.podcast(w, r, u)
	}
	return failure(404, "route_not_found")
}

func (s *server) episode(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireEpisode(r, s.db, u, r.PathValue("episode")); err != nil {
		return err
	}
	var episode json.RawMessage
	err := s.db.QueryRow(r.Context(), episodeDocuments+` WHERE e.id=$2`, u.ID, r.PathValue("episode")).Scan(&episode)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_episode_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, episode)
	return nil
}

func (s *server) episodeStream(w http.ResponseWriter, r *http.Request, u user) error {
	f, release, origin, title, err := s.acquirePodcastMedia(r.Context(), r, u, r.PathValue("episode"))
	if err != nil {
		return err
	}
	if f != nil {
		defer release()
		info, err := f.Stat()
		if err != nil {
			return err
		}
		suffix := strings.ToLower(path.Ext(info.Name()))
		media := mime.TypeByExtension(suffix)
		if media == "" {
			media = "application/octet-stream"
		}
		w.Header().Set("Content-Type", media)
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Content-Security-Policy", "sandbox; default-src 'none'")
		if r.URL.Query().Get("download") == "1" {
			w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{
				"filename": title + suffix,
			}))
		}
		http.ServeContent(w, r, info.Name(), info.ModTime(), f)
		return nil
	}
	return origin.serve(s, w, r, title)
}

func (s *server) episodeFavoriteIDs(w http.ResponseWriter, r *http.Request, u user) error {
	var ids []string
	err := s.db.QueryRow(r.Context(), `SELECT coalesce(array_agg(episode_id ORDER BY episode_id),'{}')
		FROM podcast_favorites f JOIN podcast_episodes e ON e.id=f.episode_id WHERE f.user_id=$1
		AND EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$1)`, u.ID).Scan(&ids)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"ids": ids})
	return nil
}

func (s *server) episodeFavorites(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), episodeDocuments+` WHERE f.user_id IS NOT NULL AND
		EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$1)
		ORDER BY e.published_at DESC,e.id`, u.ID)
	if err != nil {
		return err
	}
	episodes, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, episodes)
	return nil
}

func (s *server) favoriteEpisode(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Favorite *bool `json:"favorite"`
		Loved    *bool `json:"loved"`
	}
	if r.ContentLength != 0 {
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
	}
	if body.Favorite == nil {
		body.Favorite = body.Loved
	}
	if body.Favorite == nil {
		value := true
		body.Favorite = &value
	}
	id := r.PathValue("episode")
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if err := requireEpisode(r, tx, u, id); err != nil {
		return err
	}
	query := "DELETE FROM podcast_favorites WHERE user_id=$1 AND episode_id=$2"
	if *body.Favorite {
		query = "INSERT INTO podcast_favorites(user_id,episode_id) VALUES($1,$2) ON CONFLICT DO NOTHING"
	}
	if _, err := tx.Exec(ctx, query, u.ID, id); err != nil {
		return err
	}
	if err := syncPodcastResourceState(ctx, tx, id, ""); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"episode_id": id, "favorite": *body.Favorite, "loved": *body.Favorite})
	return nil
}

func requireEpisode(r *http.Request, db queryable, u user, id string) error {
	var existing string
	err := db.QueryRow(r.Context(), `SELECT e.id FROM podcast_episodes e WHERE e.id=$1
		AND EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$2)`,
		id, u.ID).Scan(&existing)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_episode_not_found")
	}
	return err
}

type episodeBookmark struct {
	EpisodeID string     `json:"episode_id"`
	Version   int64      `json:"version"`
	SessionID string     `json:"session_id"`
	DeviceID  string     `json:"device_id"`
	Sequence  int64      `json:"sequence"`
	Position  int64      `json:"position_seconds"`
	Duration  int64      `json:"duration_seconds"`
	Completed bool       `json:"completed"`
	UpdatedAt *time.Time `json:"updated_at"`
}

func loadEpisodeProgress(r *http.Request, db queryable, u user) (episodeBookmark, error) {
	id := r.PathValue("episode")
	current := episodeBookmark{EpisodeID: id}
	if err := requireEpisode(r, db, u, id); err != nil {
		return current, err
	}
	err := db.QueryRow(r.Context(), `SELECT p.version,p.session_id,p.device_id,p.sequence,p.position_seconds,
		p.duration_seconds,p.completed,p.updated_at FROM podcast_progress p WHERE p.user_id=$1 AND p.episode_id=$2`, u.ID, id).
		Scan(&current.Version, &current.SessionID, &current.DeviceID, &current.Sequence,
			&current.Position, &current.Duration, &current.Completed, &current.UpdatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	if current.UpdatedAt != nil {
		t := current.UpdatedAt.UTC()
		current.UpdatedAt = &t
	}
	return current, err
}

func (s *server) episodeProgress(w http.ResponseWriter, r *http.Request, u user) error {
	current, err := loadEpisodeProgress(r, s.db, u)
	if err != nil {
		return err
	}
	writeJSON(w, 200, current)
	return nil
}

func (s *server) saveEpisodeProgress(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		SessionID string `json:"session_id"`
		DeviceID  string `json:"device_id"`
		Version   *int64 `json:"base_version"`
		Sequence  int64  `json:"sequence"`
		Position  *int64 `json:"position_seconds"`
		Duration  *int64 `json:"duration_seconds"`
		Event     string `json:"event"`
		Intent    string `json:"intent"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.SessionID, body.DeviceID = strings.TrimSpace(body.SessionID), strings.TrimSpace(body.DeviceID)
	if len(body.SessionID) < 16 || len(body.SessionID) > 128 || len(body.DeviceID) == 0 || len(body.DeviceID) > 128 ||
		body.Version == nil || *body.Version < 0 || body.Sequence < 1 || body.Position == nil || *body.Position < 0 ||
		*body.Position > 31_536_000 || body.Duration == nil || *body.Duration < 0 || *body.Duration > 31_536_000 ||
		(body.Intent != "" && body.Intent != "resume" && body.Intent != "restart") {
		return failure(422, "invalid_podcast_progress")
	}
	switch body.Event {
	case "play", "progress", "pause", "seek", "stop", "ended":
	default:
		return failure(422, "invalid_podcast_progress")
	}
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
	current, err := loadEpisodeProgress(r, tx, u)
	if err != nil {
		return err
	}
	same := current.SessionID == body.SessionID && current.DeviceID == body.DeviceID
	if !same && current.Version != *body.Version {
		writeJSON(w, 409, object{"detail": object{"code": "podcast_progress_conflict", "current": current}})
		return nil
	}
	if same && body.Sequence <= current.Sequence {
		writeJSON(w, 200, current)
		return nil
	}
	position, duration := *body.Position, *body.Duration
	if duration == 0 {
		duration = current.Duration
	}
	if duration > 0 {
		position = min(position, duration)
	}
	tail := max(30, min(120, duration*5/100))
	stopping := body.Event == "pause" || body.Event == "stop" || body.Event == "ended"
	completed := (body.Event == "ended" && (duration == 0 || position >= duration-2)) ||
		(stopping && duration > tail && duration-position <= tail)
	if current.Completed && (body.Intent == "resume" ||
		(same && position == current.Position && (body.Event == "pause" || body.Event == "stop" || body.Event == "progress"))) {
		completed = true
	}
	now := time.Now().UTC().Truncate(time.Microsecond)
	next := episodeBookmark{EpisodeID: current.EpisodeID, Version: current.Version + 1, SessionID: body.SessionID,
		DeviceID: body.DeviceID, Sequence: body.Sequence, Position: position, Duration: duration, Completed: completed, UpdatedAt: &now}
	if err := writeEpisodeProgress(ctx, tx, u, next); err != nil {
		return err
	}
	if current.Completed != next.Completed {
		var show string
		if err := tx.QueryRow(ctx, "SELECT show_id FROM podcast_episodes WHERE id=$1", next.EpisodeID).Scan(&show); err != nil {
			return err
		}
		if err := reconcilePodcastDownloads(ctx, tx, show, u.ID); err != nil {
			return err
		}
	}
	source := r.Header.Get("X-Wildstring-Handoff")
	event := body.Event
	if next.Completed || (source != "queue" && source != "show") {
		event = ""
	}
	changed, err := recordLongPause(ctx, tx, u.ID, "podcast", next.EpisodeID, next.DeviceID, next.SessionID, next.Version, event, source)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if changed {
		s.getCastHub().publish(u.ID, "handoff.updated", object{"kind": "podcast", "version": next.Version})
	}
	writeJSON(w, 200, next)
	return nil
}

type queueItem struct {
	EpisodeID string     `json:"episode_id"`
	Origin    string     `json:"origin"`
	AddedAt   *time.Time `json:"added_at"`
}

type episodeQueue struct {
	Version   int64       `json:"version"`
	Items     []queueItem `json:"items"`
	DeviceID  string      `json:"device_id"`
	UpdatedAt *time.Time  `json:"updated_at"`
	Notice    string      `json:"notice"`
}

func loadPodcastQueue(r *http.Request, db queryable, u user) (episodeQueue, error) {
	result := episodeQueue{Items: []queueItem{}}
	// Filter the locked version, keeping surviving entries in their original order.
	err := db.QueryRow(r.Context(), `WITH original AS (
		SELECT * FROM podcast_queues WHERE user_id=$1 FOR UPDATE
	), visible AS (
		SELECT coalesce(jsonb_agg(
			CASE WHEN item->>'added_at' IS NULL THEN item || jsonb_build_object('added_at',q.updated_at)
			ELSE item END ORDER BY pos),'[]'::jsonb) AS items
		FROM original q CROSS JOIN jsonb_array_elements(q.items) WITH ORDINALITY i(item,pos)
		JOIN podcast_episodes e ON e.id=item->>'episode_id'
		WHERE EXISTS (SELECT 1 FROM podcast_visible_access a WHERE a.user_id=$1 AND a.show_id=e.show_id)
	), cleaned AS (
		UPDATE podcast_queues q SET items=v.items,version=q.version+1,updated_at=now()
		FROM visible v WHERE q.user_id=$1 AND jsonb_array_length(q.items)<>jsonb_array_length(v.items) RETURNING q.*
	)
	SELECT version,items,device_id,updated_at,notice FROM cleaned
	UNION ALL SELECT q.version,v.items,q.device_id,q.updated_at,q.notice FROM original q CROSS JOIN visible v WHERE NOT EXISTS(SELECT FROM cleaned)`, u.ID).
		Scan(&result.Version, &result.Items, &result.DeviceID, &result.UpdatedAt, &result.Notice)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	if result.UpdatedAt != nil {
		t := result.UpdatedAt.UTC()
		result.UpdatedAt = &t
	}
	return result, err
}

func (s *server) podcastQueue(w http.ResponseWriter, r *http.Request, u user) error {
	result, err := loadPodcastQueue(r, s.db, u)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) savePodcastQueue(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version  *int64      `json:"version"`
		Items    []queueItem `json:"items"`
		DeviceID string      `json:"device_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version == nil || *body.Version < 0 || body.Items == nil || len(body.Items) > 5000 ||
		body.DeviceID == "" || len(body.DeviceID) > 128 {
		return failure(422, "invalid_podcast_queue")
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
	if _, err := tx.Exec(ctx, "SELECT 1 FROM users WHERE id=$1 FOR UPDATE", u.ID); err != nil {
		return err
	}
	current, err := loadPodcastQueue(r, tx, u)
	if err != nil {
		return err
	}
	if current.Version != *body.Version {
		// Persist any access cleanup behind the version we return to the client.
		if err := tx.Commit(ctx); err != nil {
			return err
		}
		writeJSON(w, 409, object{"detail": object{"code": "podcast_queue_conflict", "current": object{"version": current.Version, "items": current.Items}}})
		return nil
	}
	previous := map[string]*time.Time{}
	for _, item := range current.Items {
		previous[item.EpisodeID] = item.AddedAt
	}
	ids := make([]string, 0, len(body.Items))
	for _, item := range body.Items {
		if item.EpisodeID == "" || len(item.EpisodeID) > 128 || (item.Origin != "manual" && item.Origin != "rule") {
			return failure(422, "invalid_podcast_queue")
		}
		ids = append(ids, item.EpisodeID)
	}
	var missing []string
	if err := tx.QueryRow(ctx, `SELECT coalesce(array_agg(id ORDER BY first_pos),'{}') FROM (
		SELECT id,min(pos) AS first_pos FROM unnest($1::text[]) WITH ORDINALITY ids(id,pos)
		WHERE NOT EXISTS(SELECT 1 FROM podcast_episodes e WHERE e.id=ids.id AND
		EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$2))
		GROUP BY id) unavailable`,
		ids, u.ID).Scan(&missing); err != nil {
		return err
	}
	if len(missing) > 0 {
		writeJSON(w, 422, object{"detail": object{"code": "episode_unavailable", "episode_id": missing[0], "dropped_episode_ids": missing}})
		return nil
	}
	now := time.Now().UTC().Truncate(time.Microsecond)
	result := episodeQueue{Version: current.Version + 1, Items: []queueItem{}, DeviceID: body.DeviceID, UpdatedAt: &now}
	seen := map[string]bool{}
	for _, item := range body.Items {
		if seen[item.EpisodeID] {
			continue
		}
		seen[item.EpisodeID] = true
		item.AddedAt = previous[item.EpisodeID]
		if item.AddedAt == nil {
			item.AddedAt = &now
		}
		result.Items = append(result.Items, item)
	}
	_, err = tx.Exec(ctx, `INSERT INTO podcast_queues(user_id,version,items,device_id,updated_at) VALUES($1,$2,$3,$4,$5)
		ON CONFLICT(user_id) DO UPDATE SET version=excluded.version,items=excluded.items,
		device_id=excluded.device_id,updated_at=excluded.updated_at,notice=''`, u.ID, result.Version, result.Items, result.DeviceID, now)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) podcastResume(w http.ResponseWriter, r *http.Request, u user) error {
	resume := "auto"
	err := s.db.QueryRow(r.Context(), "SELECT resume_mode FROM podcast_resume_prefs WHERE user_id=$1", u.ID).Scan(&resume)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	writeJSON(w, 200, object{"resume_mode": resume})
	return nil
}

func (s *server) savePodcastResume(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Mode string `json:"resume_mode"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	switch body.Mode {
	case "auto", "ask", "restart":
	default:
		return failure(422, "invalid_resume_mode")
	}
	if _, err := s.db.Exec(r.Context(), `INSERT INTO podcast_resume_prefs VALUES($1,$2)
		ON CONFLICT(user_id) DO UPDATE SET resume_mode=excluded.resume_mode`, u.ID, body.Mode); err != nil {
		return err
	}
	writeJSON(w, 200, body)
	return nil
}

func writeEpisodeProgress(ctx context.Context, tx pgx.Tx, u user, next episodeBookmark) error {
	_, err := tx.Exec(ctx, `INSERT INTO podcast_progress VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)
		ON CONFLICT(user_id,episode_id) DO UPDATE SET version=excluded.version,session_id=excluded.session_id,
		device_id=excluded.device_id,sequence=excluded.sequence,position_seconds=excluded.position_seconds,
		duration_seconds=excluded.duration_seconds,completed=excluded.completed,updated_at=excluded.updated_at`,
		u.ID, next.EpisodeID, next.Version, next.SessionID, next.DeviceID, next.Sequence, next.Position, next.Duration, next.Completed, next.UpdatedAt)
	if err != nil {
		return err
	}
	return nil
}
