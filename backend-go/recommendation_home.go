package main

import (
	"encoding/json"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

// Home uses the account's displayed libraries even when a list is filtered
// temporarily. Do not change the queue, mark items played or generate a daily mix.
func (s *server) recommendationHome(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	state, err := loadPlayback(r, s.db, u)
	if err != nil {
		return err
	}
	var track, episode json.RawMessage
	var position int64
	if state.Index >= 0 && state.Index < len(state.TrackIDs) && state.PositionMS > 0 && state.State != "ended" {
		err = s.db.QueryRow(ctx, `WITH visible AS (`+displayedTracks+`)
			SELECT `+recTrackJSON+` FROM visible v WHERE v.id=$4 AND metadata->>'status'='available'
			AND (metadata->>'duration_ms')::bigint>$5`, u.ID, u.Profile, "", state.TrackIDs[state.Index], state.PositionMS).Scan(&track)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		if track != nil {
			position = state.PositionMS
		}
	}

	// Limit the expensive artwork and artist aggregation to the newest albums.
	rows, err := s.db.Query(ctx, `WITH visible AS NOT MATERIALIZED (`+displayedTracks+` AND t.metadata->>'status'='available'),
		recent AS (
			SELECT metadata->>'album_id' AS id, max(metadata->>'added_at') AS added_at
			FROM visible WHERE coalesce(metadata->>'album_id','')<>'' AND metadata->>'album' IS NOT NULL
			GROUP BY 1 ORDER BY added_at DESC NULLS LAST, id LIMIT 6
		),
		matched AS (SELECT v.* FROM visible v JOIN recent a ON a.id=v.metadata->>'album_id'),
		listed AS (`+albumListing+` GROUP BY metadata->>'album_id')
		SELECT document FROM listed ORDER BY added_at DESC NULLS LAST,id`, u.ID, u.Profile, "")
	if err != nil {
		return err
	}
	albums, err := collectJSON(rows)
	if err != nil {
		return err
	}

	const accessibleEpisodes = playbackEpisodes + `
		JOIN podcast_displayed_access access ON access.show_id=e.show_id AND access.user_id=$1 `
	err = s.db.QueryRow(ctx, accessibleEpisodes+`
		WHERE p.position_seconds>0 AND NOT p.completed
		ORDER BY p.updated_at DESC,e.id LIMIT 1`, u.ID).Scan(&episode)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	rows, err = s.db.Query(ctx, accessibleEpisodes+`
		JOIN podcast_follows follow ON follow.show_id=e.show_id AND follow.user_id=$1
		WHERE NOT coalesce(p.completed,false) AND coalesce(p.position_seconds,0)=0
		ORDER BY e.published_at DESC,e.id LIMIT 6`, u.ID)
	if err != nil {
		return err
	}
	episodes, err := collectJSON(rows)
	if err != nil {
		return err
	}

	// Compare unfinished reading and listening progress, not the last sync of a completed edition.
	book, err := scanBookSummary(s.db.QueryRow(ctx, `WITH unfinished AS (
			SELECT book_id,state FROM book_reading_progress WHERE user_id=$1
			UNION ALL SELECT book_id,state FROM book_listening_progress WHERE user_id=$1
		), recent AS (
			SELECT book_id,max((state->>'updated_at')::float) AS stamp FROM unfinished
			WHERE NOT coalesce((state->>'completed')::boolean,false) GROUP BY book_id
		) `+bookSummarySelect+` JOIN recent ON recent.book_id=b.id
		WHERE b.trashed_at IS NULL AND g.displayed
		ORDER BY recent.stamp DESC NULLS LAST,b.id LIMIT 1`, u.ID, u.Profile))
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	if book != nil {
		if err := s.enrichAudioBook(r, u, book["id"].(string), book); err != nil {
			return err
		}
		if book["resume_kind"] == nil {
			book = nil
		}
	}
	rows, err = s.db.Query(ctx, bookSummaryQuery+` AND g.displayed AND b.added_at IS NOT NULL
		ORDER BY b.added_at DESC,b.id LIMIT 6`, u.ID, u.Profile)
	if err != nil {
		return err
	}
	books, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (object, error) { return scanBookSummary(row) })
	if err != nil {
		return err
	}
	for _, item := range books {
		if err := s.enrichAudioBook(r, u, item["id"].(string), item); err != nil {
			return err
		}
	}
	writeJSON(w, 200, object{
		"resume_track": track, "position_ms": position, "resume_episode": episode, "resume_book": book,
		"albums": albums, "episodes": episodes, "books": books,
	})
	return nil
}
