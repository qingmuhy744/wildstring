package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"net/http"
	"strconv"

	"github.com/jackc/pgx/v5"
)

//go:embed missing_tracks.sql
var missingTrackMigration string

// Display preferences never revoke a grant. Check the affected user's
// membership even when a different user requested the delete or import.
const replacementTracks = `
	FROM user_library_access a JOIN libraries l ON l.id=a.library_id AND l.enabled
	JOIN tracks t ON t.library_id=l.id AND NOT t.trashed AND t.metadata->>'status'='available'`

// moveTrackRecords accepts a server-side query yielding one row per source:
// user, original track (nil for a missing item), personal state ID, replacement.
// A nil replacement detaches a slot for the library deletion snapshot.
// Group both upserts: multiple originals can resolve to one copy, and a
// single personal entry may belong to several playlists.
func moveTrackRecords(ctx context.Context, db queryable, pairs string, args ...any) (bool, error) {
	var moved bool
	err := db.QueryRow(ctx, `WITH pairs(user_id,old_id,state_id,new_id) AS (`+pairs+`),
	slots AS (
		SELECT pt.entry_id,m.state_id,m.new_id FROM pairs m
		JOIN playlists p ON p.user_id=m.user_id JOIN playlist_tracks pt ON pt.playlist_id=p.id AND pt.track_id=m.old_id
		UNION ALL
		SELECT pt.entry_id,m.state_id,m.new_id FROM pairs m JOIN playlist_tracks pt ON pt.missing_id=m.state_id
		WHERE m.old_id IS NULL
	), detached AS (
		UPDATE playlist_tracks pt SET track_id=NULL,missing_id=s.state_id
		FROM slots s WHERE pt.entry_id=s.entry_id AND s.new_id IS NULL RETURNING pt.playlist_id
	), removed AS (
		DELETE FROM playlist_tracks pt USING slots s WHERE pt.entry_id=s.entry_id AND s.new_id IS NOT NULL
		RETURNING pt.playlist_id,pt.position,s.new_id
	), rebound AS (
		INSERT INTO playlist_tracks(playlist_id,track_id,position)
		SELECT playlist_id,new_id,min(position) FROM removed GROUP BY playlist_id,new_id
		ON CONFLICT (playlist_id,track_id) DO UPDATE SET position=least(playlist_tracks.position,excluded.position)
	), changed AS (
		UPDATE playlists SET version=version+1,updated_at=now()
		WHERE id IN (SELECT playlist_id FROM removed UNION ALL SELECT playlist_id FROM detached)
	), sessions AS (
		UPDATE listening_sessions l SET track_id=m.new_id FROM pairs m
		WHERE l.user_id=m.user_id AND l.track_id=m.old_id AND m.new_id IS NOT NULL
	), consumed AS (
		DELETE FROM user_track_state s USING pairs m WHERE s.entry_id=m.state_id AND m.new_id IS NOT NULL
		RETURNING s.*,m.new_id
	), merged AS (
		INSERT INTO user_track_state AS target(user_id,track_id,loved,loved_at,play_count,listened_ms,last_played_at)
		SELECT user_id,new_id,bool_or(loved),max(loved_at),sum(play_count),sum(listened_ms),max(last_played_at)
		FROM consumed GROUP BY user_id,new_id
		ON CONFLICT (user_id,track_id) DO UPDATE SET
			loved=target.loved OR excluded.loved, loved_at=greatest(target.loved_at,excluded.loved_at),
			play_count=target.play_count+excluded.play_count, listened_ms=target.listened_ms+excluded.listened_ms,
			last_played_at=greatest(target.last_played_at,excluded.last_played_at)
		RETURNING 1
	) SELECT EXISTS(SELECT FROM merged)`, args...).Scan(&moved)
	return moved, err
}

func transferLibraryTracks(ctx context.Context, tx pgx.Tx, library string) error {
	// A playlist item may never have been played or liked.
	if _, err := tx.Exec(ctx, `INSERT INTO user_track_state(user_id,track_id)
		SELECT p.user_id,t.id FROM playlist_tracks pt JOIN playlists p ON p.id=pt.playlist_id
		JOIN tracks t ON t.id=pt.track_id WHERE t.library_id=$1
		UNION
		SELECT l.user_id,t.id FROM listening_sessions l JOIN tracks t ON t.id=l.track_id WHERE t.library_id=$1
		ON CONFLICT DO NOTHING`, library); err != nil {
		return err
	}
	if _, err := moveTrackRecords(ctx, tx, `
		SELECT s.user_id,s.track_id,s.entry_id,min(candidate.id)
		FROM user_track_state s JOIN tracks old ON old.id=s.track_id
		LEFT JOIN (SELECT a.user_id,t.id,t.source_sha256`+replacementTracks+` WHERE t.library_id<>$1) candidate
			ON candidate.user_id=s.user_id AND candidate.source_sha256=nullif(old.source_sha256,'')
		WHERE old.library_id=$1 GROUP BY s.entry_id`, library); err != nil {
		return err
	}
	// Unreferenced history and unresolved sessions still cascade with the library.
	_, err := tx.Exec(ctx, `UPDATE user_track_state s SET track_id=NULL,
		snapshot=jsonb_build_object('title',coalesce(t.metadata->>'title',''),
			'artists',coalesce(nullif(t.metadata->'artists','null'),'[]'::jsonb),
			'album',coalesce(t.metadata->>'album',''),'duration_ms',coalesce((t.metadata->>'duration_ms')::bigint,0),
			'source_sha256',nullif(t.source_sha256,''))
		FROM tracks t WHERE t.id=s.track_id AND t.library_id=$1
		AND (s.loved OR EXISTS (SELECT 1 FROM playlist_tracks pt WHERE pt.missing_id=s.entry_id))`, library)
	return err
}

func restoreImportedTracks(ctx context.Context, db queryable, ids []string) error {
	_, err := moveTrackRecords(ctx, db, `SELECT s.user_id,s.track_id,s.entry_id,min(t.id)`+replacementTracks+`
		JOIN user_track_state s ON s.user_id=a.user_id AND s.track_id IS NULL
		WHERE t.id=ANY($1) AND t.source_sha256=s.snapshot->>'source_sha256'
		GROUP BY s.entry_id`, ids)
	return err
}

func (s *server) missingTracks(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 200)
	if err != nil {
		return err
	}
	var items []json.RawMessage
	var total int
	err = s.db.QueryRow(r.Context(), `WITH entries AS (
		SELECT s.snapshot-'source_sha256' || jsonb_build_object('id',s.entry_id::text,'loved',s.loved,
			'play_count',s.play_count,'listened_ms',s.listened_ms,'position',pt.position) AS item,
			row_number() OVER (ORDER BY pt.position,s.entry_id) AS n
		FROM user_track_state s LEFT JOIN playlist_tracks pt ON pt.missing_id=s.entry_id AND pt.playlist_id=$2
		WHERE s.user_id=$1 AND s.track_id IS NULL
			AND ($2='' OR ($2='favorites-'||$1 AND s.loved) OR pt.playlist_id IS NOT NULL)
	) SELECT (SELECT count(*) FROM entries),coalesce(jsonb_agg(item ORDER BY n),'[]'::jsonb)
	FROM entries WHERE n>$3 AND n<=$3::bigint+$4::bigint`, u.ID, r.URL.Query().Get("playlist_id"), offset, limit).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) replaceMissingTrack(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		TrackID string `json:"track_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	entry, err := strconv.ParseInt(r.PathValue("entry"), 10, 64)
	if err != nil || body.TrackID == "" {
		return failure(422, "invalid_request")
	}
	moved, err := moveTrackRecords(r.Context(), s.db, `SELECT s.user_id,s.track_id,s.entry_id,t.id`+replacementTracks+`
		JOIN user_track_state s ON s.user_id=a.user_id AND s.track_id IS NULL
		WHERE s.user_id=$1 AND s.entry_id=$2 AND t.id=$3`, u.ID, entry, body.TrackID)
	if err != nil {
		return err
	}
	if !moved {
		return failure(404, "track_not_found")
	}
	w.WriteHeader(http.StatusNoContent)
	return nil
}
