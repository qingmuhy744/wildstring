package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type recommendationPreferences struct {
	Version             int      `json:"version"`
	UseAI               bool     `json:"use_ai"`
	UseLastFM           bool     `json:"use_lastfm"`
	Count               int      `json:"count"`
	ConnectionID        string   `json:"connection_id"`
	Sources             []string `json:"sources"`
	LastFMTags          []string `json:"lastfm_tags"`
	ExternalEnabled     bool     `json:"external_enabled"`
	ExternalRefreshDays int      `json:"external_refresh_days"`
	ExternalSources     []string `json:"external_sources"`
	ExternalUseAI       bool     `json:"external_use_ai"`
	ExternalCallLimit   int      `json:"external_call_limit"`
	DailyEnabled        bool     `json:"daily_enabled"`
	DailyTime           string   `json:"daily_time"`
}

func defaultRecommendationPreferences() recommendationPreferences {
	return recommendationPreferences{Version: 1, Count: 20, ConnectionID: "local", Sources: []string{"personal", "community", "discovery", "revisit"}, LastFMTags: []string{}, ExternalRefreshDays: 7, ExternalSources: []string{"lastfm_charts", "lastfm_tags", "lastfm_artists"}, ExternalCallLimit: 6, DailyTime: "00:00"}
}
func (s *server) registerRecommendations(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/recommendations/home", s.protected(s.recommendationHome))
	mux.HandleFunc("GET /api/v1/recommendations/preferences", s.protected(s.recommendationPreferences))
	mux.HandleFunc("PUT /api/v1/recommendations/preferences", s.protected(s.saveRecommendationPreferences))
	mux.HandleFunc("GET /api/v1/recommendations/rankings", s.protected(s.recommendationRankings))
	mux.HandleFunc("POST /api/v1/recommendations/feedback", s.protected(s.recommendationFeedback))
	mux.HandleFunc("GET /api/v1/recommendations/daily", s.protected(s.recommendationDaily))
	mux.HandleFunc("GET /api/v1/recommendations/daily/cached", s.protected(s.cachedRecommendationDaily))
	mux.HandleFunc("POST /api/v1/recommendations/daily/refresh", s.protected(s.refreshRecommendationDaily))
	mux.HandleFunc("POST /api/v1/ai/discover", s.protected(s.discoverRecommendations))
	mux.HandleFunc("GET /api/v1/recommendations/external", s.protected(s.externalRecommendations))
	mux.HandleFunc("POST /api/v1/recommendations/external/refresh", s.protected(s.refreshExternalRecommendations))
	mux.HandleFunc("POST /api/v1/recommendations/external/feedback", s.protected(s.externalRecommendationFeedback))
}
func (s *server) recommendationScope(ctx context.Context, u user, scope string) (bool, error) {
	var exists bool
	err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM libraries l WHERE `+displayedLibrary+` AND ($3='' OR l.id=$3))`, u.ID, u.Profile, scope).Scan(&exists)
	return exists, err
}
func loadRecommendations(ctx context.Context, db queryable, u user, scope string) (recommendationPreferences, error) {
	result := defaultRecommendationPreferences()
	var raw []byte
	err := db.QueryRow(ctx, "SELECT settings FROM music_recommendation_preferences WHERE user_id=$1 AND scope=$2", u.ID, scope).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return result, nil
	}
	if err != nil {
		return result, err
	}
	err = json.Unmarshal(raw, &result)
	return result, err
}
func (s *server) recommendationPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	v, err := loadRecommendations(r.Context(), s.db, u, selectedLibrary(r))
	if err != nil {
		return err
	}
	s.writeRecommendationPreferences(w, r, v)
	return nil
}

const (
	appleCharts    = "apple_music_charts"
	similarArtists = "listenbrainz_artists"
)

var localRecSources = []string{"personal", "community", "discovery", "revisit"}
var dailySources = slices.Concat(localRecSources, []string{appleCharts, similarArtists, "lastfm_similar", "lastfm_charts", "lastfm_tags"})
var externalSources = []string{appleCharts, "lastfm_charts", "lastfm_tags", "lastfm_artists", "lastfm_similar"}

func (p providerSettings) recommendationEnabled(source string, creds providerCredentials) bool {
	if slices.Contains(localRecSources, source) {
		return true
	}
	if !p.Enabled {
		return false
	}
	switch source {
	case appleCharts:
		return p.AppleMusic == nil || *p.AppleMusic
	case similarArtists:
		return p.ListenBrainz == nil || *p.ListenBrainz
	default:
		return strings.HasPrefix(source, "lastfm_") && p.LastFM && creds.APIKey != ""
	}
}

// Capabilities reflect instance policy at read time. Never persist them in user settings.
func (s *server) writeRecommendationPreferences(w http.ResponseWriter, r *http.Request, p recommendationPreferences) {
	cfg, creds, _, err := s.loadProviders(r.Context(), s.db, false)
	if err != nil {
		cfg = providerSettings{}
	}
	available := func(sources []string) []string {
		ids := []string{}
		for _, source := range sources {
			if cfg.recommendationEnabled(source, creds) {
				ids = append(ids, source)
			}
		}
		return ids
	}
	writeJSON(w, 200, struct {
		recommendationPreferences
		Capabilities object `json:"source_capabilities"`
	}{p, object{"sources": available(dailySources), "external_sources": available(externalSources)}})
}

var recommendationUUID = regexp.MustCompile(`(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
var recTime = regexp.MustCompile(`^(?:[01]\d|2[0-3]):[0-5]\d$`)

func validateRecommendationPreferences(p *recommendationPreferences) error {
	if p.Version < 1 || p.Count < 1 || p.Count > 50 || p.ExternalCallLimit < 1 || p.ExternalCallLimit > 8 || len(p.ConnectionID) > 128 || !recTime.MatchString(p.DailyTime) || len(p.LastFMTags) > 3 || len(p.Sources) > len(dailySources) || len(p.ExternalSources) > len(externalSources) {
		return failure(422, "invalid_recommendation_preferences")
	}
	if p.ExternalRefreshDays != 0 && p.ExternalRefreshDays != 1 && p.ExternalRefreshDays != 3 && p.ExternalRefreshDays != 7 && p.ExternalRefreshDays != 14 && p.ExternalRefreshDays != 30 {
		return failure(422, "invalid_recommendation_preferences")
	}
	dedupe := func(items []string, valid []string) ([]string, bool) {
		out := []string{}
		seen := map[string]bool{}
		for _, v := range items {
			if !slices.Contains(valid, v) {
				return nil, false
			}
			if !seen[v] {
				seen[v] = true
				out = append(out, v)
			}
		}
		return out, true
	}
	var ok bool
	p.Sources, ok = dedupe(p.Sources, dailySources)
	if !ok {
		return failure(422, "invalid_recommendation_preferences")
	}
	p.ExternalSources, ok = dedupe(p.ExternalSources, externalSources)
	if !ok {
		return failure(422, "invalid_recommendation_preferences")
	}
	tags := []string{}
	seen := map[string]bool{}
	for _, tag := range p.LastFMTags {
		tag = strings.TrimSpace(tag)
		if tag == "" || len([]rune(tag)) > 50 || strings.ContainsAny(tag, "\x00\r\n") {
			return failure(422, "invalid_recommendation_preferences")
		}
		if !seen[tag] {
			seen[tag] = true
			tags = append(tags, tag)
		}
	}
	p.LastFMTags = tags
	p.UseAI = p.ConnectionID != "local"
	p.UseLastFM = false
	for _, source := range p.Sources {
		if strings.HasPrefix(source, "lastfm_") {
			p.UseLastFM = true
		}
	}
	return nil
}
func (s *server) saveRecommendationPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	var patch map[string]json.RawMessage
	if err := readJSON(w, r, &patch); err != nil {
		return err
	}
	allowed := map[string]bool{"version": true, "use_ai": true, "use_lastfm": true, "count": true, "connection_id": true, "sources": true, "lastfm_tags": true, "external_enabled": true, "external_refresh_days": true, "external_sources": true, "external_use_ai": true, "external_call_limit": true, "daily_enabled": true, "daily_time": true}
	for k, v := range patch {
		if string(v) == "null" && k != "connection_id" {
			return failure(422, "invalid_recommendation_preferences")
		}
		if !allowed[k] {
			return failure(422, "invalid_recommendation_preferences")
		}
	}
	if _, ok := patch["version"]; !ok {
		return failure(422, "invalid_recommendation_preferences")
	}
	scope := selectedLibrary(r)
	exists, err := s.recommendationScope(r.Context(), u, scope)
	if err != nil {
		return err
	}
	if !exists {
		return failure(409, "music_library_required")
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", "recommendations:"+u.ID+":"+scope); err != nil {
		return err
	}
	settings, err := loadRecommendations(r.Context(), tx, u, scope)
	if err != nil {
		return err
	}
	var requestedVersion int
	if err := json.Unmarshal(patch["version"], &requestedVersion); err != nil {
		return failure(422, "invalid_recommendation_preferences")
	}
	if requestedVersion != settings.Version {
		return failure(409, "recommendation_version_conflict")
	}
	previous, _ := json.Marshal(settings)
	var merged map[string]json.RawMessage
	_ = json.Unmarshal(previous, &merged)
	for k, v := range patch {
		merged[k] = v
	}
	if string(merged["connection_id"]) == "null" {
		merged["connection_id"] = json.RawMessage(`"local"`)
	}
	if _, explicit := patch["connection_id"]; !explicit {
		if raw, ok := patch["use_ai"]; ok {
			var enabled bool
			if json.Unmarshal(raw, &enabled) != nil {
				return failure(422, "invalid_recommendation_preferences")
			}
			if enabled {
				return failure(422, "ai_connection_required")
			}
			merged["connection_id"] = json.RawMessage(`"local"`)
		}
	}
	if _, explicit := patch["sources"]; !explicit {
		if raw, ok := patch["use_lastfm"]; ok {
			var enabled bool
			if json.Unmarshal(raw, &enabled) != nil {
				return failure(422, "invalid_recommendation_preferences")
			}
			sources := []string{}
			for _, source := range settings.Sources {
				if source != "lastfm_similar" {
					sources = append(sources, source)
				}
			}
			if enabled {
				sources = append(sources, "lastfm_similar")
			}
			merged["sources"], _ = json.Marshal(sources)
		}
	}
	raw, _ := json.Marshal(merged)
	if err := json.Unmarshal(raw, &settings); err != nil {
		return failure(422, "invalid_recommendation_preferences")
	}
	if settings.ConnectionID == "" {
		settings.ConnectionID = "local"
	}
	if err := validateRecommendationPreferences(&settings); err != nil {
		return err
	}
	if settings.ConnectionID != "local" {
		ctx := r.Context()
		if settings.DailyEnabled {
			ctx = context.WithValue(ctx, agentBackgroundKey{}, true)
		}
		if _, err := loadAgentConnection(ctx, tx, settings.ConnectionID, u.ID, false); err != nil {
			return err
		}
	}
	settings.Version++
	_, err = tx.Exec(r.Context(), `INSERT INTO music_recommendation_preferences(user_id,scope,version,settings) VALUES($1,$2,$3,$4) ON CONFLICT(user_id,scope) DO UPDATE SET version=excluded.version,settings=excluded.settings`, u.ID, scope, settings.Version, settings)
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.writeRecommendationPreferences(w, r, settings)
	return nil
}

const recTrackJSON = `v.metadata || jsonb_build_object('id',v.id,'library_id',v.library_id,'path',v.relative_path,
 'cover_id',music_cover_id(v.library_id,v.cover_path),
 'label',coalesce(v.metadata->>'label',''),'catalog_number',coalesce(v.metadata->>'catalog_number',''),
 'loved',v.loved,'play_count',v.play_count,'listened_ms',v.listened_ms,'last_played_at',v.last_played_at)`

func (s *server) recommendationRankings(w http.ResponseWriter, r *http.Request, u user) error {
	q := r.URL.Query()
	scope, period, metric := q.Get("scope"), q.Get("period"), q.Get("metric")
	if scope == "" {
		scope = "personal"
	}
	if period == "" {
		period = "30d"
	}
	if metric == "" {
		metric = "plays"
	}
	if (scope != "personal" && scope != "community") || (period != "all" && period != "7d" && period != "30d" && period != "90d") || (metric != "plays" && metric != "listened_ms") {
		return failure(422, "invalid_ranking")
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	if !q.Has("limit") {
		limit = 20
	}
	if offset > 1_000_000 {
		return failure(422, "invalid_pagination")
	}
	source := `SELECT st.track_id,sum(st.play_count)::bigint AS plays,sum(st.listened_ms)::bigint AS listened FROM user_track_state st JOIN users usr ON usr.id=st.user_id WHERE usr.enabled AND ($4='community' OR st.user_id=$1) GROUP BY st.track_id`
	if period != "all" {
		source = `SELECT st.track_id,sum(CASE WHEN st.counted THEN 1 ELSE 0 END)::bigint AS plays,sum(st.reported_ms)::bigint AS listened FROM listening_sessions st JOIN users usr ON usr.id=st.user_id WHERE usr.enabled AND ($4='community' OR st.user_id=$1) AND st.started_at>=now()-($5::int*interval '1 day') GROUP BY st.track_id`
	}
	days := 0
	if period != "all" {
		days, _ = strconv.Atoi(strings.TrimSuffix(period, "d"))
	}
	order := "plays"
	if metric == "listened_ms" {
		order = "listened"
	}
	reason := "曲库用户汇总的"
	if scope == "personal" {
		reason = "你的"
	}
	if period == "all" {
		reason += "累计收听统计"
	} else {
		reason += fmt.Sprintf("近%d天实际收听记录", days)
	}
	if u.Language == "en" {
		reason = "Library-wide "
		if scope == "personal" {
			reason = "Your "
		}
		if period == "all" {
			reason += "all-time listening stats"
		} else {
			reason += fmt.Sprintf("listening in the last %d days", days)
		}
	}
	query := `WITH visible AS (` + displayedTracks + `), stats AS (` + source + `), numbered AS (SELECT ` + recTrackJSON + ` AS track,stats.plays,stats.listened,row_number() OVER(ORDER BY stats.` + order + ` DESC,stats.listened DESC,v.id) AS rank FROM visible v JOIN stats ON stats.track_id=v.id WHERE v.metadata->>'status'='available' AND stats.` + order + `>0) SELECT (SELECT count(*) FROM numbered),coalesce(jsonb_agg(jsonb_build_object('rank',rank,'track',track,'play_count',plays,'listened_ms',listened,'reason',$6::text) ORDER BY rank),'[]') FROM numbered WHERE rank>$7 AND rank<=$7::bigint+$8::bigint`
	// The all-time branch does not otherwise reference the interval parameter.
	if period == "all" {
		query = strings.Replace(query, "usr.enabled AND ($4=", "usr.enabled AND $5::int=0 AND ($4=", 1)
	}
	var total int
	var items []json.RawMessage
	if err := s.db.QueryRow(r.Context(), query, u.ID, u.Profile, selectedLibrary(r), scope, days, reason, offset, limit).Scan(&total, &items); err != nil {
		return err
	}
	evidence := "server_session_start_window"
	if period == "all" {
		evidence = "all_time_aggregate"
	}
	writeJSON(w, 200, object{"items": items, "total": total, "limit": limit, "offset": offset, "scope": scope, "period": period, "metric": metric, "generated_at": time.Now().UTC(), "evidence": evidence})
	return nil
}
func (s *server) recommendationFeedback(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		EventID string `json:"event_id"`
		TrackID string `json:"track_id"`
		Action  string `json:"action"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if !recommendationUUID.MatchString(body.EventID) {
		return failure(422, "invalid_recommendation_feedback")
	}
	switch body.Action {
	case "dismiss_track", "less_artist", "accept", "skip", "complete":
	default:
		return failure(422, "invalid_recommendation_feedback")
	}
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), body.TrackID)
	if err != nil {
		return err
	}
	if t.Status != "available" {
		return failure(404, "track_not_found")
	}
	var metadata struct {
		Artists []string `json:"artists"`
	}
	if err := json.Unmarshal(t.Metadata, &metadata); err != nil {
		return err
	}
	scope := selectedLibrary(r)
	result, err := s.db.Exec(r.Context(), `INSERT INTO music_recommendation_feedback(user_id,event_id,scope,track_id,action,artists) VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT DO NOTHING`, u.ID, body.EventID, scope, body.TrackID, body.Action, metadata.Artists)
	if err != nil {
		return err
	}
	duplicate := result.RowsAffected() == 0
	if duplicate {
		var oldTrack, oldAction, oldScope string
		err = s.db.QueryRow(r.Context(), "SELECT track_id,action,scope FROM music_recommendation_feedback WHERE user_id=$1 AND event_id=$2", u.ID, body.EventID).Scan(&oldTrack, &oldAction, &oldScope)
		if err != nil {
			return err
		}
		if oldTrack != body.TrackID || oldAction != body.Action || oldScope != scope {
			return failure(409, "recommendation_event_conflict")
		}
	}
	writeJSON(w, 200, object{"ok": true, "duplicate": duplicate})
	return nil
}
