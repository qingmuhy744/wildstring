package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
)

func (s *server) registerPersonal(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/missing-tracks", s.protected(s.missingTracks))
	mux.HandleFunc("DELETE /api/v1/missing-tracks/{entry}", s.protected(s.removeMissingTrack))
	mux.HandleFunc("PUT /api/v1/missing-tracks/{entry}", s.protected(s.replaceMissingTrack))
	mux.HandleFunc("GET /api/v1/favorites/ids", s.protected(s.favoriteIDs))
	mux.HandleFunc("PUT /api/v1/tracks/{track}/favorite", s.protected(s.favorite))
	mux.HandleFunc("GET /api/v1/listening/summary", s.protected(s.listeningSummary))
	mux.HandleFunc("POST /api/v1/listening", s.protected(s.listening))
	mux.HandleFunc("GET /api/v1/playback/state", s.protected(s.getPlaybackState))
	mux.HandleFunc("PUT /api/v1/playback/state", s.protected(s.putPlaybackState))
	mux.HandleFunc("GET /api/v1/playlists", s.protected(s.playlists))
	mux.HandleFunc("POST /api/v1/playlists", s.protected(s.createPlaylist))
	mux.HandleFunc("GET /api/v1/playlists/{playlist}", s.protected(s.playlist))
	mux.HandleFunc("GET /api/v1/playlists/{playlist}/tracks", s.protected(s.playlistTracks))
	mux.HandleFunc("POST /api/v1/playlists/{playlist}/tracks", s.protected(s.appendPlaylistTracks))
	mux.HandleFunc("PUT /api/v1/playlists/{playlist}", s.protected(s.renamePlaylist))
	mux.HandleFunc("DELETE /api/v1/playlists/{playlist}", s.protected(s.deletePlaylist))
	mux.HandleFunc("DELETE /api/v1/playlists/{playlist}/tracks", s.protected(s.removePlaylistTrack))
	mux.HandleFunc("DELETE /api/v1/playlists/{playlist}/tracks/{track}", s.protected(s.removePlaylistTrack))
	mux.HandleFunc("PUT /api/v1/playlists/{playlist}/order", s.protected(s.orderPlaylist))
	mux.HandleFunc("POST /api/v1/playlists/{playlist}/move", s.protected(s.movePlaylistTrack))
}

func (s *server) favoriteIDs(w http.ResponseWriter, r *http.Request, u user) error {
	var ids []string
	err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`)
		SELECT coalesce(array_agg(id ORDER BY id),'{}') FROM visible WHERE loved`, u.ID, u.Profile, "").Scan(&ids)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"ids": ids})
	return nil
}

func (s *server) favorite(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Loved *bool `json:"loved"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Loved == nil {
		return failure(422, "invalid_request")
	}
	id := r.PathValue("track")
	result, err := s.db.Exec(r.Context(), `WITH visible AS (`+visibleTracks+`)
		INSERT INTO user_track_state(user_id,track_id,loved,loved_at)
		SELECT $1,id,$5,CASE WHEN $5 THEN now() END FROM visible WHERE id=$4
		ON CONFLICT(user_id,track_id) DO UPDATE SET loved=excluded.loved,
		loved_at=CASE WHEN excluded.loved AND NOT user_track_state.loved THEN now() WHEN NOT excluded.loved THEN NULL ELSE user_track_state.loved_at END`,
		u.ID, u.Profile, selectedLibrary(r), id, *body.Loved)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "track_not_found")
	}
	writeJSON(w, 200, object{"track_id": id, "loved": *body.Loved})
	return nil
}

func (s *server) listeningSummary(w http.ResponseWriter, r *http.Request, u user) error {
	var summary json.RawMessage
	err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`)
		SELECT jsonb_build_object('play_count',coalesce(sum(play_count),0),
		'listened_ms',coalesce(sum(listened_ms),0),'tracks_played',count(last_played_at),
		'favorites',count(*) FILTER(WHERE loved AND metadata->>'status'='available'),
		'last_played_at',max(last_played_at)) FROM visible`, catalogArgs(r, u)...).Scan(&summary)
	if err != nil {
		return err
	}
	writeJSON(w, 200, summary)
	return nil
}

func (s *server) listening(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		SessionID  string   `json:"session_id"`
		TrackID    string   `json:"track_id"`
		ListenedMS *int64   `json:"listened_ms"`
		StartedAt  *float64 `json:"started_at"`
		State      string   `json:"state"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	var id pgtype.UUID
	if err := id.Scan(body.SessionID); err != nil || !id.Valid || body.TrackID == "" ||
		body.ListenedMS == nil || *body.ListenedMS < 0 || *body.ListenedMS > 86_400_000 ||
		(body.StartedAt != nil && *body.StartedAt < 0) {
		return failure(422, "invalid_listening_report")
	}
	if body.State == "" {
		body.State = "paused"
	}
	if body.State != "playing" && body.State != "paused" && body.State != "ended" {
		return failure(422, "invalid_listening_report")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	track, err := findTrack(ctx, tx, catalogArgs(r, u), body.TrackID)
	if err != nil {
		return err
	}
	clock := time.Now()
	if _, err := tx.Exec(ctx, `INSERT INTO listening_sessions(id,user_id,track_id,started_at)
		VALUES($1,$2,$3,$4) ON CONFLICT(id) DO NOTHING`, id, u.ID, body.TrackID,
		clock.Add(-time.Duration(min(*body.ListenedMS, 10000))*time.Millisecond)); err != nil {
		return err
	}
	var userID, trackID string
	var started time.Time
	var clientStarted *time.Time
	var previous int64
	var counted bool
	err = tx.QueryRow(ctx, `SELECT user_id,track_id,started_at,reported_ms,counted,client_started_at
		FROM listening_sessions WHERE id=$1 FOR UPDATE`, id).Scan(&userID, &trackID, &started, &previous, &counted, &clientStarted)
	if err != nil {
		return err
	}
	if userID != u.ID || trackID != body.TrackID {
		return failure(409, "listening_session_conflict")
	}
	if body.StartedAt != nil && clientStarted == nil && *body.StartedAt >= float64(started.Unix()-60) && *body.StartedAt <= float64(started.Unix()+60) {
		value := time.Unix(int64(*body.StartedAt), 0)
		clientStarted = &value
	}
	accepted := max(previous, min(*body.ListenedMS, max(0, clock.Sub(started).Milliseconds())+1000, 21_600_000))
	increment := 0
	if accepted > 0 && !counted && accepted >= min((track.Duration+1)/2, 240_000) {
		increment = 1
		counted = true
	}
	if _, err := tx.Exec(ctx, `UPDATE listening_sessions SET reported_ms=$2,counted=$3,playback_state=$4,client_started_at=$5 WHERE id=$1`, id, accepted, counted, body.State, clientStarted); err != nil {
		return err
	}
	var count, listened int64
	err = tx.QueryRow(ctx, `INSERT INTO user_track_state(user_id,track_id,play_count,listened_ms,last_played_at)
		VALUES($1,$2,$3,$4,CASE WHEN $4::bigint>0 THEN now() END)
		ON CONFLICT(user_id,track_id) DO UPDATE SET play_count=user_track_state.play_count+excluded.play_count,
			listened_ms=user_track_state.listened_ms+excluded.listened_ms,
			last_played_at=coalesce(excluded.last_played_at,user_track_state.last_played_at)
		RETURNING play_count,listened_ms`, u.ID, body.TrackID, increment, accepted-previous).Scan(&count, &listened)
	if err != nil {
		return err
	}
	if clientStarted != nil {
		if err := queueLastfmListening(ctx, tx, u.ID, id, track, body.State == "playing" && accepted > previous, *clientStarted, accepted); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"play_count": count, "listened_ms": listened, "accepted_ms": accepted})
	return nil
}

type playbackSnapshot struct {
	LongForm   object     `json:"long_form,omitempty"`
	Version    int        `json:"version"`
	DeviceID   string     `json:"device_id"`
	TrackIDs   []string   `json:"track_ids"`
	Index      int        `json:"index"`
	PositionMS int64      `json:"position_ms"`
	Mode       string     `json:"mode"`
	State      string     `json:"playback_state"`
	UpdatedAt  *time.Time `json:"updated_at"`
	PausedAt   *time.Time `json:"paused_at"`
	Supported  bool       `json:"handoff_supported"`
	Eligible   bool       `json:"handoff_eligible"`
}

func loadPlayback(r *http.Request, db queryable, u user) (playbackSnapshot, error) {
	result := playbackSnapshot{Mode: "sequential", State: "unknown", TrackIDs: []string{}, Supported: true}
	err := db.QueryRow(r.Context(), "SELECT snapshot FROM playback_states WHERE user_id=$1", u.ID).Scan(&result)
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	return result, err
}

func playbackEligible(state playbackSnapshot) bool {
	if state.State != "paused" || state.PausedAt == nil || len(state.TrackIDs) == 0 {
		return false
	}
	elapsed := time.Since(*state.PausedAt)
	return elapsed >= 0 && elapsed <= 30*time.Minute
}

type rowsQuerier interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

func visibleDurations(ctx context.Context, db rowsQuerier, u user, ids []string) (map[string]int64, error) {
	available := map[string]int64{}
	if len(ids) == 0 {
		return available, nil
	}
	rows, err := db.Query(ctx, `WITH visible AS (`+visibleTracks+`)
		SELECT id,(metadata->>'duration_ms')::bigint FROM visible WHERE id=ANY($4) AND metadata->>'status'='available'`,
		u.ID, u.Profile, "", ids)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id string
		var duration int64
		if err := rows.Scan(&id, &duration); err != nil {
			return nil, err
		}
		available[id] = duration
	}
	return available, rows.Err()
}

func (s *server) getPlaybackState(w http.ResponseWriter, r *http.Request, u user) error {
	state, err := loadPlayback(r, s.db, u)
	if err != nil {
		return err
	}
	durations, err := visibleDurations(r.Context(), s.db, u, state.TrackIDs)
	if err != nil {
		return err
	}
	tracks := []string{}
	index := 0
	for position, id := range state.TrackIDs {
		if duration, ok := durations[id]; ok {
			tracks = append(tracks, id)
			if position < state.Index {
				index++
			}
			if position == state.Index {
				state.PositionMS = min(state.PositionMS, duration)
			}
		} else if position == state.Index {
			state.PositionMS = 0
		}
	}
	state.TrackIDs = tracks
	state.Index = min(index, max(0, len(tracks)-1))
	state.Eligible = playbackEligible(state)
	state.LongForm, err = s.longPause(r, u, state)
	if err != nil {
		return err
	}
	if state.LongForm != nil {
		state.Eligible = false
	}
	writeJSON(w, 200, state)
	return nil
}

func (s *server) putPlaybackState(w http.ResponseWriter, r *http.Request, u user) error {
	var input struct {
		Version    *int     `json:"version"`
		DeviceID   string   `json:"device_id"`
		TrackIDs   []string `json:"track_ids"`
		Index      int      `json:"index"`
		PositionMS int64    `json:"position_ms"`
		Mode       string   `json:"mode"`
		State      string   `json:"playback_state"`
	}
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	if input.Version == nil || *input.Version < 0 || input.DeviceID == "" || len(input.DeviceID) > 128 ||
		input.TrackIDs == nil || len(input.TrackIDs) > 10000 || input.Index < 0 || input.PositionMS < 0 ||
		input.PositionMS > 86_400_000 || (len(input.TrackIDs) == 0 && (input.Index != 0 || input.PositionMS != 0)) ||
		(len(input.TrackIDs) > 0 && input.Index >= len(input.TrackIDs)) {
		return failure(422, "invalid_playback_state")
	}
	switch input.Mode {
	case "":
		input.Mode = "sequential"
	case "sequential", "repeat_all", "repeat_one", "shuffle":
	default:
		return failure(422, "invalid_playback_state")
	}
	switch input.State {
	case "":
		input.State = "unknown"
	case "unknown", "playing", "paused", "ended":
	default:
		return failure(422, "invalid_playback_state")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	// Serialize snapshots for this account, including the first write.
	if _, err := tx.Exec(ctx, "SELECT 1 FROM users WHERE id=$1 FOR UPDATE", u.ID); err != nil {
		return err
	}
	current, err := loadPlayback(r, tx, u)
	if err != nil {
		return err
	}
	if *input.Version != current.Version {
		return failure(409, "playback_version_conflict")
	}
	durations, err := visibleDurations(ctx, tx, u, input.TrackIDs)
	if err != nil {
		return err
	}
	for _, id := range input.TrackIDs {
		if _, ok := durations[id]; !ok {
			return failure(422, "playback_track_unavailable")
		}
	}
	if len(input.TrackIDs) > 0 && input.PositionMS > durations[input.TrackIDs[input.Index]] {
		return failure(422, "playback_position_invalid")
	}
	now := time.Now().UTC()
	result := playbackSnapshot{Version: current.Version + 1, DeviceID: input.DeviceID, TrackIDs: input.TrackIDs,
		Index: input.Index, PositionMS: input.PositionMS, Mode: input.Mode, State: input.State, UpdatedAt: &now, Supported: true}
	if result.State == "paused" {
		result.PausedAt = &now
		if result.DeviceID == current.DeviceID && current.State == "paused" && current.PausedAt != nil {
			result.PausedAt = current.PausedAt
		}
	}
	result.Eligible = playbackEligible(result)
	if _, err := tx.Exec(ctx, `INSERT INTO playback_states VALUES($1,$2,$3)
		ON CONFLICT(user_id) DO UPDATE SET version=excluded.version,snapshot=excluded.snapshot`, u.ID, result.Version, result); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if result.State == "paused" || current.State == "paused" {
		s.getCastHub().publish(u.ID, "playback.changed", object{"kind": "music", "version": result.Version})
	}
	writeJSON(w, 200, result)
	return nil
}
