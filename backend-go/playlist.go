package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type playlistSummary struct {
	ID           string          `json:"id"`
	Name         string          `json:"name"`
	Kind         string          `json:"kind"`
	Definition   json.RawMessage `json:"definition"`
	Version      int             `json:"version"`
	TrackCount   int             `json:"track_count"`
	DurationMS   int64           `json:"duration_ms"`
	CoverTrackID *string         `json:"cover_track_id"`
	CoverID      *string         `json:"cover_id"`
	CreatedAt    string          `json:"created_at"`
	UpdatedAt    string          `json:"updated_at"`
}

func playlistArgs(r *http.Request, u user) []any {
	return []any{u.ID, u.Profile, "", r.URL.Query().Get("include_unavailable") == "true"}
}

func playlistSummaries(r *http.Request, db queryable, u user, id, q string, limit, offset int) ([]playlistSummary, int, error) {
	var items []playlistSummary
	var count int
	err := db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`), lists AS (
		SELECT id,name,kind,CASE WHEN kind='smart' THEN definition END AS definition,version,created_at,updated_at
		FROM playlists WHERE user_id=$1
		UNION ALL SELECT 'favorites-'||$1,'我喜欢','favorites',NULL,1,now(),now()
	), matched AS (
		SELECT * FROM lists WHERE ($5='' OR id=$5) AND strpos(lower(name),$6)>0
	), page AS (
		SELECT * FROM matched ORDER BY (kind='favorites') DESC,updated_at DESC,id LIMIT $7 OFFSET $8
	), members AS (
		SELECT p.id,pt.track_id FROM page p JOIN playlist_tracks pt ON pt.playlist_id=p.id WHERE p.kind='manual'
		UNION ALL
		SELECT p.id,s.track_id FROM page p JOIN user_track_state s ON s.user_id=$1 AND s.loved WHERE p.kind='favorites'
	), totals AS (
		SELECT m.id,count(*) AS track_count,sum((v.metadata->>'duration_ms')::bigint) AS duration_ms,min(v.id) AS cover_track_id
		FROM members m JOIN visible v ON v.id=m.track_id WHERE $4 OR v.metadata->>'status'='available' GROUP BY m.id
	)
	SELECT (SELECT count(*) FROM matched), coalesce(jsonb_agg(to_jsonb(p) || jsonb_build_object(
		'track_count',coalesce(t.track_count,0),'duration_ms',coalesce(t.duration_ms,0),'cover_track_id',t.cover_track_id,
		'cover_id',music_cover_id(c.library_id,c.cover_path))
		ORDER BY (p.kind='favorites') DESC,p.updated_at DESC,p.id),'[]'::jsonb)
	FROM page p LEFT JOIN totals t ON t.id=p.id LEFT JOIN tracks c ON c.id=t.cover_track_id`, append(playlistArgs(r, u), id, q, limit, offset)...).Scan(&count, &items)
	if err != nil {
		return nil, 0, err
	}
	for i := range items {
		item := &items[i]
		if item.Kind != "smart" {
			continue
		}
		// Smart playlists historically emit UTC timestamps. Keep the database's
		// original offset notation for manual lists and favorites.
		for _, stamp := range []*string{&item.CreatedAt, &item.UpdatedAt} {
			value, err := time.Parse(time.RFC3339Nano, *stamp)
			if err != nil {
				return nil, 0, err
			}
			*stamp = value.UTC().Format(time.RFC3339Nano)
		}
		plan, err := parseSmart(item.Definition)
		if err != nil {
			return nil, 0, err
		}
		query, args := smartSelection(plan, u)
		err = db.QueryRow(r.Context(), query+`, totals AS (
			SELECT count(*) AS tracks,coalesce(sum((metadata->>'duration_ms')::bigint),0) AS duration,
				coalesce(min(id) FILTER (WHERE (metadata->>'has_cover')::boolean),min(id)) AS cover_track_id FROM selected
		) SELECT t.tracks,t.duration,t.cover_track_id,music_cover_id(c.library_id,c.cover_path)
		FROM totals t LEFT JOIN tracks c ON c.id=t.cover_track_id`, args...).Scan(&item.TrackCount, &item.DurationMS, &item.CoverTrackID, &item.CoverID)
		if err != nil {
			return nil, 0, err
		}
	}
	return items, count, nil
}

func (s *server) playlists(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	items, count, err := playlistSummaries(r, s.db, u, "", normalize(r.URL.Query().Get("q")), limit, offset)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, count, limit, offset))
	return nil
}

func playlistDocument(r *http.Request, db queryable, u user, id string) (json.RawMessage, error) {
	items, _, err := playlistSummaries(r, db, u, id, "", 1, 0)
	if err != nil {
		return nil, err
	}
	if len(items) == 0 {
		return nil, failure(404, "playlist_not_found")
	}
	return json.Marshal(items[0])
}

func (s *server) playlist(w http.ResponseWriter, r *http.Request, u user) error {
	doc, err := playlistDocument(r, s.db, u, r.PathValue("playlist"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}

func (s *server) playlistTracks(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 200)
	if err != nil {
		return err
	}
	id := r.PathValue("playlist")
	if _, err := playlistDocument(r, s.db, u, id); err != nil {
		return err
	}
	var kind string
	var definition json.RawMessage
	if id != "favorites-"+u.ID {
		if err := s.db.QueryRow(r.Context(), "SELECT kind,definition FROM playlists WHERE id=$1 AND user_id=$2", id, u.ID).Scan(&kind, &definition); err != nil {
			return err
		}
	}
	if kind == "smart" {
		plan, err := parseSmart(definition)
		if err != nil {
			return err
		}
		query, args := smartSelection(plan, u)
		args = append(args, normalize(r.URL.Query().Get("q")), offset, limit)
		qidx := len(args) - 2
		offidx := len(args) - 1
		limidx := len(args)
		sql := fmt.Sprintf(query+`, filtered AS (SELECT *,row_number() OVER(ORDER BY smart_position) AS position FROM selected WHERE strpos(search_text,$%d)>0) SELECT (SELECT count(*) FROM filtered),coalesce(jsonb_agg(`+trackJSON+` ORDER BY position),'[]'::jsonb) FROM filtered WHERE position>$%d AND position<=$%d::bigint+$%d::bigint`, qidx, offidx, offidx, limidx)
		var count int
		var tracks []json.RawMessage
		if err := s.db.QueryRow(r.Context(), sql, args...).Scan(&count, &tracks); err != nil {
			return err
		}
		writeJSON(w, 200, page(tracks, count, limit, offset))
		return nil
	}

	var count int
	var tracks []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`), numbered AS (
		SELECT `+trackJSON+` AS document,
			row_number() OVER(ORDER BY pt.position,visible.sort_key,visible.id) AS position
		FROM visible LEFT JOIN playlist_tracks pt ON pt.track_id=visible.id AND pt.playlist_id=$5
		WHERE ($4 OR visible.metadata->>'status'='available') AND strpos(visible.search_text,$6)>0
		AND (pt.playlist_id IS NOT NULL OR ($5='favorites-'||$1 AND visible.loved))
	) SELECT (SELECT count(*) FROM numbered),coalesce(jsonb_agg(document ORDER BY position),'[]'::jsonb)
	FROM numbered WHERE position>$7 AND position<=$7::bigint+$8::bigint`,
		append(playlistArgs(r, u), id, normalize(r.URL.Query().Get("q")), offset, limit)...).Scan(&count, &tracks)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(tracks, count, limit, offset))
	return nil
}

type playlistInput struct {
	TrackIDs      []string `json:"track_ids"`
	SourceID      string   `json:"source_playlist_id"`
	SourceVersion int      `json:"source_version"`
}

func (s *server) createPlaylist(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		playlistInput
		Name       string          `json:"name"`
		Kind       string          `json:"kind"`
		Definition json.RawMessage `json:"definition"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Name = strings.TrimSpace(body.Name)
	if body.Name == "" || len([]rune(body.Name)) > 120 {
		return failure(422, "invalid_playlist_name")
	}
	if body.Kind == "" {
		body.Kind = "manual"
	}
	hasInput := body.TrackIDs != nil || body.SourceID != "" || body.SourceVersion != 0
	var definition any
	if body.Kind == "smart" {
		if hasInput {
			return failure(422, "invalid_playlist_tracks")
		}
		plan, err := parseSmart(body.Definition)
		if err != nil {
			return err
		}
		definition = plan.definition
	} else if body.Kind != "manual" || (len(body.Definition) > 0 && string(body.Definition) != "null") {
		return failure(422, "invalid_playlist_definition")
	}
	buf := make([]byte, 16)
	if _, err := rand.Read(buf); err != nil {
		return err
	}
	id := hex.EncodeToString(buf)
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, "INSERT INTO playlists(id,user_id,name,kind,definition) VALUES($1,$2,$3,$4,$5)", id, u.ID, body.Name, body.Kind, definition); err != nil {
		return err
	}
	if hasInput {
		if err := body.insert(ctx, tx, u, id); err != nil {
			return err
		}
	}
	doc, err := playlistDocument(r, tx, u, id)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 201, doc)
	return nil
}

func (s *server) mutatePlaylist(w http.ResponseWriter, r *http.Request, u user, version int,
	mutation func(pgx.Tx, string) error, deleted bool) error {
	id := r.PathValue("playlist")
	if version < 1 {
		return failure(422, "invalid_playlist_version")
	}
	if id == "favorites-"+u.ID {
		return failure(409, "favorites_playlist_readonly")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var current int
	err = tx.QueryRow(ctx, "SELECT version FROM playlists WHERE id=$1 AND user_id=$2 FOR UPDATE", id, u.ID).Scan(&current)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "playlist_not_found")
	}
	if err != nil {
		return err
	}
	if current != version {
		return failure(409, "playlist_version_conflict")
	}
	if err := mutation(tx, id); err != nil {
		return err
	}
	var doc json.RawMessage
	if !deleted {
		if _, err := tx.Exec(ctx, "UPDATE playlists SET version=version+1,updated_at=now() WHERE id=$1", id); err != nil {
			return err
		}
		doc, err = playlistDocument(r, tx, u, id)
		if err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if deleted {
		w.WriteHeader(204)
	} else {
		writeJSON(w, 200, doc)
	}
	return nil
}

func (s *server) appendPlaylistTracks(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version int `json:"version"`
		playlistInput
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	return s.mutatePlaylist(w, r, u, body.Version, func(tx pgx.Tx, id string) error {
		if err := requireManualPlaylist(r, tx, id); err != nil {
			return err
		}
		return body.insert(r.Context(), tx, u, id)
	}, false)
}

// Resolve the source from the same authorized, ordered set as playlist browsing,
// independent of any search or page currently displayed on the client.
func (input playlistInput) sourceTracks(ctx context.Context, tx pgx.Tx, u user) ([]string, error) {
	version := 1
	kind := "favorites"
	var definition json.RawMessage
	if input.SourceID != "favorites-"+u.ID {
		err := tx.QueryRow(ctx, "SELECT version,kind,definition FROM playlists WHERE id=$1 AND user_id=$2 FOR SHARE", input.SourceID, u.ID).Scan(&version, &kind, &definition)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, failure(404, "playlist_not_found")
		}
		if err != nil {
			return nil, err
		}
	}
	if version != input.SourceVersion {
		return nil, failure(409, "playlist_version_conflict")
	}
	var ids []string
	switch kind {
	case "manual":
		slots, err := playlistSlots(ctx, tx, u, input.SourceID)
		if err != nil {
			return nil, err
		}
		for _, slot := range slots {
			if slot.Available {
				ids = append(ids, slot.ID)
			}
		}
	case "smart":
		plan, err := parseSmart(definition)
		if err != nil {
			return nil, err
		}
		query, args := smartSelection(plan, u)
		if err := tx.QueryRow(ctx, query+" SELECT array_agg(id ORDER BY smart_position) FROM selected", args...).Scan(&ids); err != nil {
			return nil, err
		}
	case "favorites":
		err := tx.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`) SELECT ARRAY(SELECT id FROM visible WHERE loved AND metadata->>'status'='available' ORDER BY sort_key,id LIMIT 5001)`, u.ID, u.Profile, "").Scan(&ids)
		if err != nil {
			return nil, err
		}
	}
	return ids, nil
}

func (input playlistInput) insert(ctx context.Context, tx pgx.Tx, u user, id string) error {
	ids := input.TrackIDs
	if input.SourceID != "" {
		if input.SourceID == id || input.SourceVersion < 1 || ids != nil {
			return failure(422, "invalid_playlist_tracks")
		}
		var err error
		ids, err = input.sourceTracks(ctx, tx, u)
		if err != nil {
			return err
		}
		if len(ids) == 0 {
			return failure(422, "playlist_no_available_tracks")
		}
	} else {
		if len(ids) == 0 || len(ids) > 5000 || input.SourceVersion != 0 {
			return failure(422, "invalid_playlist_tracks")
		}
		available, err := visibleDurations(ctx, tx, u, ids)
		if err != nil {
			return err
		}
		for _, trackID := range ids {
			if _, ok := available[trackID]; !ok {
				return failure(404, "track_not_found")
			}
		}
	}
	var count int
	if err := tx.QueryRow(ctx, `SELECT count(*) FROM (SELECT track_id,missing_id FROM playlist_tracks WHERE playlist_id=$1 UNION SELECT unnest($2::text[]),NULL::bigint) members`, id, ids).Scan(&count); err != nil {
		return err
	}
	if count > 5000 {
		return failure(422, "playlist_track_limit")
	}
	_, err := tx.Exec(ctx, `INSERT INTO playlist_tracks(playlist_id,track_id,position)
		SELECT $1,input.id,base.pos+input.ordinality FROM unnest($2::text[]) WITH ORDINALITY input(id,ordinality)
		CROSS JOIN (SELECT coalesce(max(position),0) AS pos FROM playlist_tracks WHERE playlist_id=$1) base
		ON CONFLICT DO NOTHING`, id, ids)
	return err
}

func (s *server) renamePlaylist(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version    int             `json:"version"`
		Name       string          `json:"name"`
		Kind       string          `json:"kind"`
		Definition json.RawMessage `json:"definition"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Name = strings.TrimSpace(body.Name)
	if body.Name == "" || len([]rune(body.Name)) > 120 {
		return failure(422, "invalid_playlist_name")
	}
	return s.mutatePlaylist(w, r, u, body.Version, func(tx pgx.Tx, id string) error {
		var kind string
		if err := tx.QueryRow(r.Context(), "SELECT kind FROM playlists WHERE id=$1", id).Scan(&kind); err != nil {
			return err
		}
		if body.Kind != "" && body.Kind != kind {
			return failure(422, "invalid_playlist_definition")
		}
		var definition any
		if kind == "smart" {
			plan, err := parseSmart(body.Definition)
			if err != nil {
				return err
			}
			definition = plan.definition
		} else if len(body.Definition) > 0 && string(body.Definition) != "null" {
			return failure(422, "invalid_playlist_definition")
		}
		_, err := tx.Exec(r.Context(), "UPDATE playlists SET name=$2,definition=$3 WHERE id=$1", id, body.Name, definition)
		return err
	}, false)
}

func (s *server) deletePlaylist(w http.ResponseWriter, r *http.Request, u user) error {
	version, _ := strconv.Atoi(r.URL.Query().Get("version"))
	return s.mutatePlaylist(w, r, u, version, func(tx pgx.Tx, id string) error {
		if _, err := tx.Exec(r.Context(), "DELETE FROM playlists WHERE id=$1", id); err != nil {
			return err
		}
		return removeOrphanedSnapshots(r.Context(), tx, u.ID, nil)
	}, true)
}

func (s *server) removePlaylistTrack(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version  int      `json:"version"`
		TrackIDs []string `json:"track_ids"`
	}
	if track := r.PathValue("track"); track != "" {
		body.Version, _ = strconv.Atoi(r.URL.Query().Get("version"))
		body.TrackIDs = []string{track}
	} else {
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		if len(body.TrackIDs) == 0 || len(body.TrackIDs) > 5000 {
			return failure(422, "invalid_playlist_tracks")
		}
	}
	return s.mutatePlaylist(w, r, u, body.Version, func(tx pgx.Tx, id string) error {
		if err := requireManualPlaylist(r, tx, id); err != nil {
			return err
		}
		result, err := tx.Exec(r.Context(), `WITH visible AS (`+visibleTracks+`)
 DELETE FROM playlist_tracks WHERE playlist_id=$4 AND track_id=ANY($5) AND track_id IN (SELECT id FROM visible)`, u.ID, u.Profile, "", id, body.TrackIDs)
		if err == nil && result.RowsAffected() != int64(len(body.TrackIDs)) {
			return failure(404, "playlist_track_not_found")
		}
		return err
	}, false)
}

// Keep inaccessible references in place so restoring a grant restores their order.
type playlistSlot struct {
	ID                 string
	Visible, Available bool
}

func playlistSlots(ctx context.Context, db rowsQuerier, u user, id string) ([]playlistSlot, error) {
	rows, err := db.Query(ctx, `WITH visible AS (`+visibleTracks+`)
 SELECT coalesce(p.track_id,''),v.id IS NOT NULL,coalesce(v.metadata->>'status'='available',false)
 FROM playlist_tracks p LEFT JOIN visible v ON v.id=p.track_id
 WHERE p.playlist_id=$4 ORDER BY p.position,p.entry_id`, u.ID, u.Profile, "", id)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowToStructByPos[playlistSlot])
}

// Empty IDs only appear in server-side order lists. Missing slots stay in
// relative order, including when a draft removes tracks before them.
func setPlaylistOrder(ctx context.Context, tx pgx.Tx, id string, ids []string, replace bool) error {
	if replace {
		if _, err := tx.Exec(ctx, `DELETE FROM playlist_tracks WHERE playlist_id=$1 AND track_id IS NOT NULL`, id); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO playlist_tracks(playlist_id,track_id,position)
			SELECT $1,id,ordinality FROM unnest($2::text[]) WITH ORDINALITY tracks(id,ordinality) WHERE id<>''`, id, ids); err != nil {
			return err
		}
	} else if _, err := tx.Exec(ctx, `UPDATE playlist_tracks p SET position=input.position
		FROM unnest($2::text[]) WITH ORDINALITY input(track_id,position)
		WHERE p.playlist_id=$1 AND p.track_id=input.track_id`, id, ids); err != nil {
		return err
	}
	if !slices.Contains(ids, "") {
		return nil
	}
	_, err := tx.Exec(ctx, `WITH missing AS (
		SELECT entry_id,row_number() OVER (ORDER BY position,entry_id) AS n
		FROM playlist_tracks WHERE playlist_id=$1 AND track_id IS NULL
	) UPDATE playlist_tracks p SET position=positions[missing.n]
	FROM missing, (SELECT array_positions($2::text[],'') AS positions) input WHERE p.entry_id=missing.entry_id`, id, ids)
	return err
}

func (s *server) orderPlaylist(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version  int      `json:"version"`
		TrackIDs []string `json:"track_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.TrackIDs == nil || len(body.TrackIDs) > 5000 {
		return failure(422, "invalid_playlist_tracks")
	}
	return s.mutatePlaylist(w, r, u, body.Version, func(tx pgx.Tx, id string) error {
		if err := requireManualPlaylist(r, tx, id); err != nil {
			return err
		}
		slots, err := playlistSlots(r.Context(), tx, u, id)
		if err != nil {
			return err
		}
		visible, available := 0, 0
		for _, slot := range slots {
			if slot.Visible {
				visible++
			}
			if slot.Available {
				available++
			}
		}
		full := len(body.TrackIDs) == visible
		if !full && len(body.TrackIDs) != available {
			return failure(409, "playlist_order_conflict")
		}
		ids := make([]string, len(slots))
		allowed := map[string]bool{}
		n := 0
		for i, slot := range slots {
			ids[i] = slot.ID
			if slot.Available || (full && slot.Visible) {
				allowed[slot.ID] = true
				ids[i] = body.TrackIDs[n]
				n++
			}
		}
		for _, track := range body.TrackIDs {
			if !allowed[track] {
				return failure(409, "playlist_order_conflict")
			}
			delete(allowed, track)
		}
		return setPlaylistOrder(r.Context(), tx, id, ids, false)
	}, false)
}

func (s *server) movePlaylistTrack(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version   int    `json:"version"`
		TrackID   string `json:"track_id"`
		Direction int    `json:"direction"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.TrackID == "" || len(body.TrackID) > 128 || (body.Direction != -1 && body.Direction != 1) {
		return failure(422, "invalid_playlist_move")
	}
	return s.mutatePlaylist(w, r, u, body.Version, func(tx pgx.Tx, id string) error {
		if err := requireManualPlaylist(r, tx, id); err != nil {
			return err
		}
		slots, err := playlistSlots(r.Context(), tx, u, id)
		if err != nil {
			return err
		}
		includeMissing := r.URL.Query().Get("include_unavailable") == "true"
		index := -1
		ids := make([]string, len(slots))
		var positions []int
		for i, slot := range slots {
			ids[i] = slot.ID
			if slot.Available || (includeMissing && slot.Visible) {
				if slot.ID == body.TrackID {
					index = len(positions)
				}
				positions = append(positions, i)
			}
		}
		if index < 0 {
			return failure(404, "playlist_track_not_found")
		}
		target := index + body.Direction
		if target >= 0 && target < len(positions) {
			from, to := positions[index], positions[target]
			ids[from], ids[to] = ids[to], ids[from]
		}
		return setPlaylistOrder(r.Context(), tx, id, ids, false)
	}, false)
}

func requireManualPlaylist(r *http.Request, tx pgx.Tx, id string) error {
	var kind string
	if err := tx.QueryRow(r.Context(), "SELECT kind FROM playlists WHERE id=$1", id).Scan(&kind); err != nil {
		return err
	}
	if kind != "manual" {
		return failure(409, "smart_playlist_tracks_readonly")
	}
	return nil
}
