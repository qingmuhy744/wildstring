package main

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

// The receipt only points to the history rows. The before/after cover and text
// are one edit per song, shared by the toast and history restore.
type reviewUndoItem struct {
	TrackID     string
	Version     int
	HistoryID   string
	Suggestions []string
}

func reviewTrackIDs(items []reviewUndoItem) []string {
	ids := make([]string, len(items))
	for i, item := range items {
		ids[i] = item.TrackID
	}
	return ids
}

func commitReview(ctx context.Context, tx pgx.Tx, actor, key, fingerprint string, response object, undo []reviewUndoItem) error {
	id, err := agentID()
	if err != nil {
		return err
	}
	if key == "" {
		key = "ignore/" + id
	}
	response["undo_id"] = id
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_review_receipts(user_id,idempotency_key,fingerprint,result,undo_id,undo_items) VALUES($1,$2,$3,$4,$5,$6)`, actor, key, fingerprint, response, id, undo)
	if err != nil {
		var e *pgconn.PgError
		if errors.As(err, &e) && e.Code == "23505" {
			return failure(409, "agent_idempotency_conflict")
		}
		return err
	}
	return tx.Commit(ctx)
}

func (s *server) agentReviewReject(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		AlbumID  string   `json:"album_id"`
		TrackIDs []string `json:"track_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if (body.AlbumID == "") == (len(body.TrackIDs) == 0) || len(body.TrackIDs) > 500 {
		return failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	args := append(catalogArgs(r, u), body.AlbumID, body.TrackIDs)
	pending, err := pendingProviderIDs(ctx, tx, args, displayedLibrary+` AND (($4<>'' AND t.metadata->>'album_id'=$4) OR t.id=ANY($5::text[]))`)
	if err != nil {
		return err
	}
	if len(pending) == 0 || len(body.TrackIDs) > 0 && len(pending) != len(body.TrackIDs) {
		return failure(409, "metadata_candidate_changed")
	}
	ids := []string{}
	for _, trackIDs := range pending {
		ids = append(ids, trackIDs...)
	}
	rows, err := tx.Query(ctx, `WITH ignored AS (
 UPDATE music_provider_suggestions SET status='rejected' WHERE id=ANY($1) AND status='pending'
 RETURNING id,track_id,metadata_version)
 SELECT t.library_id,t.id,i.metadata_version,array_agg(i.id) FROM tracks t JOIN ignored i ON i.track_id=t.id GROUP BY 1,2,3 ORDER BY t.id`, ids)
	if err != nil {
		return err
	}
	var undo []reviewUndoItem
	var library string
	count := 0
	for rows.Next() {
		var e reviewUndoItem
		var lib string
		if err = rows.Scan(&lib, &e.TrackID, &e.Version, &e.Suggestions); err != nil {
			rows.Close()
			return err
		}
		if library != "" && lib != library {
			rows.Close()
			return failure(422, "library_required")
		}
		library = lib
		undo = append(undo, e)
		count += len(e.Suggestions)
	}
	if err = rows.Err(); err != nil {
		return err
	}
	if count != len(ids) {
		return failure(409, "metadata_candidate_changed")
	}
	response := object{"status": "ignored", "ignored_count": count}
	if err = commitReview(ctx, tx, u.ID, "", "", response, undo); err != nil {
		return err
	}
	writeJSON(w, 200, response)
	return nil
}

type reviewArtwork struct {
	Path     *string `json:"path"`
	Source   string  `json:"source"`
	Present  bool    `json:"present"`
	Override bool    `json:"override"`
}

type reviewState struct {
	AlbumID   string         `json:"album_id,omitempty"`
	Overrides object         `json:"overrides"`
	Origins   object         `json:"origins"`
	Cover     *reviewArtwork `json:"cover,omitempty"`
}

func readReviewState(ctx context.Context, tx pgx.Tx, id string, track trackRecord, cover bool) (reviewState, error) {
	var before reviewState
	metadata, err := agentDecodeObject(track.Metadata)
	if err != nil {
		return before, err
	}
	before.AlbumID = stringField(metadata, "album_id")
	_, _, over, err := loadMetadataEdit(ctx, tx, id)
	if err != nil {
		return before, err
	}
	before.Overrides = over
	before.Origins, err = loadMetadataOrigins(ctx, tx, id, over)
	if err != nil {
		return before, err
	}
	if cover {
		before.Cover = &reviewArtwork{Path: track.CoverPath}
		err = tx.QueryRow(ctx, `SELECT coalesce(metadata->>'cover_source',''),coalesce((metadata->>'has_cover')::boolean,false),
   EXISTS(SELECT FROM music_cover_overrides WHERE track_id=$1) FROM tracks WHERE id=$1`, id).Scan(&before.Cover.Source, &before.Cover.Present, &before.Cover.Override)
	}
	return before, err
}

func recordReviewState(ctx context.Context, tx pgx.Tx, id, library, actor string, version int, before, after reviewState, source, ref string) (string, error) {
	changed := changedMetadataFields(before.Overrides, after.Overrides)
	if after.Cover != nil {
		changed = append(changed, "cover")
	}
	return insertTrackHistory(ctx, tx, id, library, actor, "track_metadata", before, after, historyNote(source, ref, version, changed))
}

func (s *server) restoreReviewState(ctx context.Context, tx pgx.Tx, id string, track trackRecord, actor, ref string, version int, state reviewState) (object, error) {
	before, err := readReviewState(ctx, tx, id, track, state.Cover != nil)
	if err != nil {
		return nil, err
	}
	doc, err := saveMetadataEdit(ctx, tx, id, version, state.Overrides, track)
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `UPDATE music_metadata SET origins=$2 WHERE track_id=$1`, id, state.Origins)
	if err != nil {
		return nil, err
	}
	doc["origins"] = state.Origins
	// Imported albums may have an ID that cannot be regenerated from their title.
	if state.AlbumID != "" && state.AlbumID != doc["album_id"] {
		_, err = tx.Exec(ctx, `UPDATE tracks SET metadata=jsonb_set(metadata,'{album_id}',to_jsonb($2::text)) WHERE id=$1`, id, state.AlbumID)
		if err != nil {
			return nil, err
		}
		doc["album_id"] = state.AlbumID
	}
	if art := state.Cover; art != nil {
		if art.Path != nil {
			root := s.media
			if !strings.HasPrefix(*art.Path, "provider-covers/") {
				storage, release, _, err := s.musicStorageRoot(ctx, track.LibraryID)
				if err != nil {
					return nil, err
				}
				defer release()
				root = storage
			}
			if _, err = root.Stat(*art.Path); err != nil {
				return nil, failure(409, "cover_snapshot_unavailable")
			}
		}
		if art.Override {
			_, err = tx.Exec(ctx, `INSERT INTO music_cover_overrides(track_id,original_path,original_source,original_has_cover)
   SELECT id,cover_path,metadata->>'cover_source',coalesce((metadata->>'has_cover')::boolean,false) FROM tracks WHERE id=$1 ON CONFLICT DO NOTHING`, id)
		} else {
			_, err = tx.Exec(ctx, `DELETE FROM music_cover_overrides WHERE track_id=$1`, id)
		}
		if err != nil {
			return nil, err
		}
		_, err = tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=metadata||jsonb_build_object('has_cover',$3::boolean,'cover_source',nullif($4::text,'')) WHERE id=$1`, id, art.Path, art.Present, art.Source)
		if err != nil {
			return nil, err
		}
	}
	_, err = recordReviewState(ctx, tx, id, track.LibraryID, actor, version, before, state, "restore", ref)
	return doc, err
}

func (s *server) agentReviewUndo(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		ID string `json:"undo_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var items []reviewUndoItem
	err = tx.QueryRow(ctx, `SELECT undo_items FROM go_agent_review_receipts WHERE user_id=$1 AND undo_id=$2 FOR UPDATE`, u.ID, body.ID).Scan(&items)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "metadata_candidate_changed")
	}
	if err != nil {
		return err
	}
	refresh := []string{}
	for _, entry := range items {
		id := entry.TrackID
		track, err := findEditableTrack(ctx, tx, catalogArgs(r, u), id)
		if err != nil {
			return err
		}
		var version int
		if err = tx.QueryRow(ctx, `SELECT coalesce(m.version,1) FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1 FOR UPDATE OF t`, id).Scan(&version); err != nil {
			return err
		}
		if version != entry.Version {
			return failure(409, "metadata_version_conflict")
		}
		statuses := []string{"rejected"}
		if entry.HistoryID != "" {
			var state reviewState
			err = tx.QueryRow(ctx, `SELECT before_state FROM track_edit_history WHERE id=$1 AND track_id=$2 AND library_id=$3 AND actor_id=$4`, entry.HistoryID, id, track.LibraryID, u.ID).Scan(&state)
			if errors.Is(err, pgx.ErrNoRows) {
				return failure(409, "invalid_history_state")
			}
			if err != nil {
				return err
			}
			if _, err = s.restoreReviewState(ctx, tx, id, track, u.ID, entry.HistoryID, version, state); err != nil {
				return err
			}
			refresh = append(refresh, id)
			statuses = []string{"applied", "stale"}
			version++
			if len(entry.Suggestions) == 0 {
				if _, err = tx.Exec(ctx, `UPDATE music_provider_suggestions SET metadata_version=$2 WHERE track_id=$1 AND metadata_version=$3 AND status='pending'`, id, version, entry.Version); err != nil {
					return err
				}
				continue
			}
		}
		tag, err := tx.Exec(ctx, `UPDATE music_provider_suggestions SET status='pending',metadata_version=$2
    WHERE track_id=$1 AND id=ANY($3) AND status=ANY($4)`, id, version, entry.Suggestions, statuses)
		if err != nil {
			return err
		}
		if tag.RowsAffected() != int64(len(entry.Suggestions)) {
			return failure(409, "metadata_candidate_changed")
		}
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_review_receipts SET undo_id=NULL,undo_items=NULL WHERE undo_id=$1`, body.ID); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if len(refresh) > 0 {
		s.refreshMusicPortable(ctx, refresh...)
	}
	writeJSON(w, 200, object{"status": "undone"})
	return nil
}
