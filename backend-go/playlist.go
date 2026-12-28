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

const playlistList = `WITH visible AS (` + visibleTracks + `), members AS (
	SELECT pt.playlist_id,v.* FROM playlist_tracks pt JOIN visible v ON v.id=pt.track_id
	WHERE $4 OR v.metadata->>'status'='available'
), library_lists AS (
	SELECT p.id,p.name,'manual' AS kind,p.version,p.created_at,p.updated_at,count(m.id) AS track_count,
		coalesce(sum((m.metadata->>'duration_ms')::bigint),0) AS duration_ms,min(m.id) AS cover_track_id
	FROM playlists p LEFT JOIN members m ON p.id=m.playlist_id WHERE p.user_id=$1 GROUP BY p.id
	UNION ALL
	SELECT 'favorites-'||$1,'♥ 我喜欢','favorites',1,now(),now(),count(*),
		coalesce(sum((metadata->>'duration_ms')::bigint),0),min(id) FROM visible
	WHERE loved AND ($4 OR metadata->>'status'='available')
), listed AS (
	SELECT id,name,kind,updated_at,jsonb_build_object('id',id,'name',name,'kind',kind,
		'definition',NULL,'version',version,'track_count',track_count,'duration_ms',duration_ms,
		'cover_track_id',cover_track_id,'created_at',created_at,'updated_at',updated_at) AS document FROM library_lists
)`

func playlistArgs(r *http.Request, u user) []any {
	return []any{u.ID, u.Profile, "", r.URL.Query().Get("include_unavailable") == "true"}
}

func (s *server) playlists(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	q := normalize(r.URL.Query().Get("q"))
	var ids []string
	var count int
	err = s.db.QueryRow(r.Context(), `WITH listed AS (SELECT id,name,updated_at,false AS favorite FROM playlists WHERE user_id=$1 UNION ALL SELECT 'favorites-'||$1,'♥ 我喜欢',NULL,true), numbered AS (SELECT id,row_number() OVER (ORDER BY favorite DESC,updated_at DESC,id) AS position FROM listed WHERE strpos(lower(name),$2)>0) SELECT (SELECT count(*) FROM numbered), coalesce(array_agg(id ORDER BY position),'{}') FROM numbered WHERE position>$3 AND position<=$3::bigint+$4::bigint`, u.ID, q, offset, limit).Scan(&count, &ids)
	if err != nil {
		return err
	}
	items := []json.RawMessage{}
	for _, id := range ids {
		doc, err := playlistDocument(r, s.db, u, id)
		if err != nil {
			return err
		}
		items = append(items, doc)
	}
	writeJSON(w, 200, page(items, count, limit, offset))
	return nil
}

func playlistDocument(r *http.Request, db queryable, u user, id string) (json.RawMessage, error) {
	if id != "favorites-"+u.ID {
		var kind, name string
		var definition json.RawMessage
		var version int
		var createdAt, updatedAt time.Time
		err := db.QueryRow(r.Context(), "SELECT kind,name,definition,version,created_at,updated_at FROM playlists WHERE id=$1 AND user_id=$2", id, u.ID).Scan(&kind, &name, &definition, &version, &createdAt, &updatedAt)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, failure(404, "playlist_not_found")
		}
		if err != nil {
			return nil, err
		}
		if kind == "smart" {
			plan, err := parseSmart(definition)
			if err != nil {
				return nil, err
			}
			query, args := smartSelection(plan, u)
			var count int
			var duration int64
			var cover *string
			err = db.QueryRow(r.Context(), query+` SELECT count(*),coalesce(sum((metadata->>'duration_ms')::bigint),0),coalesce(min(id) FILTER (WHERE (metadata->>'has_cover')::boolean),min(id)) FROM selected`, args...).Scan(&count, &duration, &cover)
			if err != nil {
				return nil, err
			}
			return json.Marshal(object{"id": id, "name": name, "kind": "smart", "definition": definition, "version": version, "track_count": count, "duration_ms": duration, "cover_track_id": cover, "created_at": createdAt.UTC().Format(time.RFC3339Nano), "updated_at": updatedAt.UTC().Format(time.RFC3339Nano)})
		}
	}

	var doc json.RawMessage
	err := db.QueryRow(r.Context(), playlistList+` SELECT document FROM listed WHERE id=$5`,
		append(playlistArgs(r, u), id)...).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "playlist_not_found")
	}
	return doc, err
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

func (s *server) createPlaylist(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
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
	var definition any
	if body.Kind == "smart" {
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
	if _, err := s.db.Exec(r.Context(), "INSERT INTO playlists(id,user_id,name,kind,definition) VALUES($1,$2,$3,$4,$5)", id, u.ID, body.Name, body.Kind, definition); err != nil {
		return err
	}
	doc, err := playlistDocument(r, s.db, u, id)
	if err != nil {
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
		Version  int      `json:"version"`
		TrackIDs []string `json:"track_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.TrackIDs) == 0 || len(body.TrackIDs) > 5000 {
		return failure(422, "invalid_playlist_tracks")
	}
	return s.mutatePlaylist(w, r, u, body.Version, func(tx pgx.Tx, id string) error {
		if err := requireManualPlaylist(r, tx, id); err != nil {
			return err
		}
		available, err := visibleDurations(r.Context(), tx, u, body.TrackIDs)
		if err != nil {
			return err
		}
		for _, trackID := range body.TrackIDs {
			if _, ok := available[trackID]; !ok {
				return failure(404, "track_not_found")
			}
		}
		var count int
		if err := tx.QueryRow(r.Context(), `SELECT count(*) FROM (SELECT track_id,missing_id FROM playlist_tracks WHERE playlist_id=$1 UNION SELECT unnest($2::text[]),NULL::bigint) members`, id, body.TrackIDs).Scan(&count); err != nil {
			return err
		}
		if count > 5000 {
			return failure(422, "playlist_track_limit")
		}
		_, err = tx.Exec(r.Context(), `INSERT INTO playlist_tracks(playlist_id,track_id,position)
			SELECT $1,input.id,base.pos+input.ordinality FROM unnest($2::text[]) WITH ORDINALITY input(id,ordinality)
			CROSS JOIN (SELECT coalesce(max(position),0) AS pos FROM playlist_tracks WHERE playlist_id=$1) base
			ON CONFLICT DO NOTHING`, id, body.TrackIDs)
		return err
	}, false)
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
		_, err := tx.Exec(r.Context(), `DELETE FROM user_track_state s
			WHERE user_id=$1 AND track_id IS NULL AND NOT loved
			AND NOT EXISTS (SELECT 1 FROM playlist_tracks pt WHERE pt.missing_id=s.entry_id)`, u.ID)
		return err
	}, true)
}

func (s *server) removePlaylistTrack(w http.ResponseWriter, r *http.Request, u user) error {
	version, _ := strconv.Atoi(r.URL.Query().Get("version"))
	return s.mutatePlaylist(w, r, u, version, func(tx pgx.Tx, id string) error {
		if err := requireManualPlaylist(r, tx, id); err != nil {
			return err
		}
		result, err := tx.Exec(r.Context(), `WITH visible AS (`+visibleTracks+`)
 DELETE FROM playlist_tracks WHERE playlist_id=$4 AND track_id=$5 AND track_id IN (SELECT id FROM visible)`, u.ID, u.Profile, "", id, r.PathValue("track"))
		if err == nil && result.RowsAffected() == 0 {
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
