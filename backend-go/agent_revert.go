package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"time"

	"github.com/jackc/pgx/v5"
)

type agentRevertSnapshot struct {
	Kind           string   `json:"kind"`
	Action         string   `json:"action"`
	PlaylistID     string   `json:"playlist_id"`
	BeforeName     string   `json:"before_name"`
	BeforeTrackIDs []string `json:"before_track_ids"`
	BeforeVersion  int      `json:"before_version"`
	AppliedVersion int      `json:"applied_version"`
}
type agentRevertConflict struct {
	ObjectID string `json:"object_id"`
	Reason   string `json:"reason"`
	Expected int    `json:"expected_version"`
	Current  *int   `json:"current_version"`
}

func (e agentRevertConflict) Error() string { return "draft_revert_conflict" }

type agentRevertAlias struct{ logical, physical int }
type agentRevertRow struct {
	ID, Status, Title string
	Version           int
	Raw               json.RawMessage
	Updated           time.Time
	IsCover           bool
}

func (s *server) agentApproveDraft(w http.ResponseWriter, r *http.Request, u user) error {
	isBook, bookErr := s.agentHasBookDraft(r, u)
	if bookErr != nil {
		return bookErr
	}
	if isBook {
		return s.agentBookApproveDraft(w, r, u)
	}
	var body struct {
		Version       int     `json:"version"`
		PreviewDigest *string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	id := r.PathValue("draft")
	var isCover bool
	if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2)`, id, u.ID).Scan(&isCover); err != nil {
		return err
	}
	if isCover {
		if err := agentReviewPermission(u); err != nil {
			return err
		}
		tx, err := s.db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		draft, err := s.agentCoverDraft(ctx, tx, u, id, true)
		if err != nil {
			return err
		}
		if draft.Version != body.Version || draft.Status != "pending" {
			return failure(409, "draft_version_conflict")
		}
		if body.PreviewDigest == nil || *body.PreviewDigest != draft.PreviewDigest {
			return failure(409, "draft_preview_required")
		}
		if _, err = s.agentValidateCover(ctx, tx, r, u, draft); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET status='approved',approved_version=version,updated_at=now() WHERE id=$1`, id); err != nil {
			return err
		}
		if err = tx.Commit(ctx); err != nil {
			return err
		}
		return s.agentGetDraft(w, r, u)
	}
	var preview *string
	err := s.db.QueryRow(ctx, `SELECT preview_digest FROM go_agent_drafts d WHERE id=$1 AND user_id=$2 AND kind IN ('lyrics_revision','podcast_transcript_review','album_metadata','metadata_batch','book_transcript_review') AND `+visibleRevision, id, u.ID).Scan(&preview)
	if err == nil {
		if r.Header.Get("Authorization") != "" {
			return failure(403, "draft_session_required")
		}
		if body.PreviewDigest == nil || preview == nil || *body.PreviewDigest != *preview {
			return failure(409, "draft_preview_required")
		}
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	result, err := s.db.Exec(ctx, `UPDATE go_agent_drafts d SET status='approved',approved_version=version,updated_at=now() WHERE id=$1 AND user_id=$2 AND version=$3 AND status='pending' AND `+visibleRevision, id, u.ID, body.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		if _, err = s.agentDraft(ctx, u, id); err != nil {
			return err
		}
		return failure(409, "draft_version_conflict")
	}
	return s.agentGetDraft(w, r, u)
}
func (s *server) agentRevertOne(ctx context.Context, tx pgx.Tx, u user, row agentRevertRow, version int, alias map[string]agentRevertAlias) error {
	if row.Status == "reverted" {
		return failure(409, "draft_already_reverted")
	}
	if row.Version != version {
		return failure(409, "draft_version_conflict")
	}
	if row.Status != "applied" {
		return failure(409, "draft_not_applied")
	}
	if len(row.Raw) == 0 || string(row.Raw) == "null" {
		return failure(409, "draft_not_revertible")
	}
	var snapshot agentRevertSnapshot
	if err := json.Unmarshal(row.Raw, &snapshot); err != nil {
		return err
	}
	if snapshot.Kind == albumDraftKind {
		return revertDraftAlbum(ctx, tx, u, row, alias)
	}
	if snapshot.Kind == reviewKindBookTranscript {
		return restoreBookReview(ctx, tx, u, row, alias)
	}
	if snapshot.Kind == reviewKindPodcastTranscript {
		return restorePodcastReview(ctx, tx, u, row)
	}
	if snapshot.Kind == "metadata" || snapshot.Kind == "metadata_batch" {
		return s.agentRevertMetadata(ctx, tx, u, row, alias)
	}
	if snapshot.Kind == "lyrics_batch" {
		return s.agentRevertLyricBatch(ctx, tx, u, row, alias)
	}
	if snapshot.Kind == "lyrics" || snapshot.Kind == reviewKindLyricsRevision {
		return s.agentRevertLyric(ctx, tx, u, row, alias)
	}
	if snapshot.Kind != "playlist" || (snapshot.Action != "create" && snapshot.Action != "update") {
		return failure(409, "draft_not_revertible")
	}
	var current int
	err := tx.QueryRow(ctx, `SELECT version FROM playlists WHERE id=$1 AND user_id=$2 FOR UPDATE`, snapshot.PlaylistID, u.ID).Scan(&current)
	if errors.Is(err, pgx.ErrNoRows) {
		return agentRevertConflict{ObjectID: snapshot.PlaylistID, Reason: "version_conflict", Expected: snapshot.AppliedVersion}
	}
	if err != nil {
		return err
	}
	logical := current
	if entry, ok := alias[snapshot.PlaylistID]; ok {
		if entry.physical != current {
			return agentRevertConflict{ObjectID: snapshot.PlaylistID, Reason: "version_conflict", Expected: snapshot.AppliedVersion, Current: &current}
		}
		logical = entry.logical
	}
	if logical != snapshot.AppliedVersion {
		return agentRevertConflict{ObjectID: snapshot.PlaylistID, Reason: "version_conflict", Expected: snapshot.AppliedVersion, Current: &logical}
	}
	if snapshot.Action == "create" {
		if _, err = tx.Exec(ctx, `DELETE FROM playlists WHERE id=$1 AND user_id=$2`, snapshot.PlaylistID, u.ID); err != nil {
			return err
		}
		delete(alias, snapshot.PlaylistID)
	} else {
		var count int
		if err = tx.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE id=ANY($1::text[])`, snapshot.BeforeTrackIDs).Scan(&count); err != nil {
			return err
		}
		if count != len(snapshot.BeforeTrackIDs) {
			return agentRevertConflict{ObjectID: snapshot.PlaylistID, Reason: "playlist_track_missing", Expected: snapshot.AppliedVersion, Current: &logical}
		}
		if _, err = tx.Exec(ctx, `UPDATE playlists SET name=$2,version=version+1,updated_at=now() WHERE id=$1`, snapshot.PlaylistID, snapshot.BeforeName); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `DELETE FROM playlist_tracks WHERE playlist_id=$1`, snapshot.PlaylistID); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO playlist_tracks(playlist_id,track_id,position) SELECT $1,id,ordinality FROM unnest($2::text[]) WITH ORDINALITY input(id,ordinality)`, snapshot.PlaylistID, snapshot.BeforeTrackIDs); err != nil {
			return err
		}
		alias[snapshot.PlaylistID] = agentRevertAlias{logical: snapshot.BeforeVersion, physical: current + 1}
	}
	return finishDraftRevert(ctx, tx, u, row, snapshot.PlaylistID)
}
func finishDraftRevert(ctx context.Context, tx pgx.Tx, u user, row agentRevertRow, objectID string) error {
	if _, err := tx.Exec(ctx, `UPDATE go_agent_drafts SET status='reverted',version=version+1,reverted_at=now(),revert_values=NULL,updated_at=now() WHERE id=$1`, row.ID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'revert',$3)`, u.ID, row.ID, objectID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type IN ('draft.pending','draft.applied')`, u.ID, row.ID); err != nil {
		return err
	}
	return agentNotify(ctx, tx, u.ID, "draft.reverted", "草案已撤销", row.Title, &row.ID, true)
}
func agentRevertFailure(w http.ResponseWriter, err error) error {
	var conflict agentRevertConflict
	if errors.As(err, &conflict) {
		writeJSON(w, 409, object{"detail": object{"code": "draft_revert_conflict", "conflicts": []agentRevertConflict{conflict}}})
		return nil
	}
	return err
}
func (s *server) agentRevertDraft(w http.ResponseWriter, r *http.Request, u user) error {
	isBook, bookErr := s.agentHasBookDraft(r, u)
	if bookErr != nil {
		return bookErr
	}
	if isBook {
		return s.agentBookRevertDraft(w, r, u)
	}
	var isCover bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2)`, r.PathValue("draft"), u.ID).Scan(&isCover); err != nil {
		return err
	}
	if isCover {
		return s.agentRevertCoverDraft(w, r, u)
	}
	var body struct {
		Version int `json:"version"`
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
	var row agentRevertRow
	err = tx.QueryRow(ctx, `SELECT id,status,title,version,revert_values,updated_at FROM go_agent_drafts WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("draft"), u.ID).Scan(&row.ID, &row.Status, &row.Title, &row.Version, &row.Raw, &row.Updated)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if err = s.agentRevertOne(ctx, tx, u, row, body.Version, map[string]agentRevertAlias{}); err != nil {
		return agentRevertFailure(w, err)
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	var snapshot agentLyricSnapshot
	if json.Unmarshal(row.Raw, &snapshot) == nil && (snapshot.Kind == "lyrics" || snapshot.Kind == reviewKindLyricsRevision) {
		s.refreshMusicPortable(ctx, snapshot.TrackID)
	}
	var batch agentLyricBatchSnapshot
	if json.Unmarshal(row.Raw, &batch) == nil && batch.Kind == "lyrics_batch" {
		ids := []string{}
		for _, item := range batch.Items {
			ids = append(ids, item.Snapshot.TrackID)
		}
		s.refreshMusicPortable(ctx, ids...)
	}
	var album albumDraftUndo
	if json.Unmarshal(row.Raw, &album) == nil && album.Kind == albumDraftKind {
		s.refreshMusicPortable(ctx, album.Tracks...)
	}
	var metadata agentMetadataSnapshot
	if json.Unmarshal(row.Raw, &metadata) == nil && (metadata.Kind == "metadata" || metadata.Kind == "metadata_batch") {
		ids := []string{}
		for _, item := range metadata.Items {
			ids = append(ids, item.TrackID)
		}
		s.refreshMusicPortable(ctx, ids...)
	}
	return s.agentGetDraft(w, r, u)
}
func (s *server) agentRevertBatch(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		DraftIDs []string `json:"draft_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.DraftIDs) == 0 || len(body.DraftIDs) > 50 {
		return failure(422, "agent_invalid_input")
	}
	seen := map[string]bool{}
	for _, id := range body.DraftIDs {
		if id == "" || seen[id] {
			return failure(422, "duplicate_draft_id")
		}
		seen[id] = true
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `SELECT id,status,title,version,revert_values,updated_at FROM go_agent_drafts WHERE id=ANY($1::text[]) AND user_id=$2 ORDER BY id FOR UPDATE`, body.DraftIDs, u.ID)
	if err != nil {
		return err
	}
	drafts := []agentRevertRow{}
	for rows.Next() {
		var row agentRevertRow
		if err = rows.Scan(&row.ID, &row.Status, &row.Title, &row.Version, &row.Raw, &row.Updated); err != nil {
			rows.Close()
			return err
		}
		drafts = append(drafts, row)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	coverRows, err := tx.Query(ctx, `SELECT id,status,title,version,revert_values,updated_at FROM go_agent_cover_drafts WHERE id=ANY($1::text[]) AND user_id=$2 ORDER BY id FOR UPDATE`, body.DraftIDs, u.ID)
	if err != nil {
		return err
	}
	for coverRows.Next() {
		var row agentRevertRow
		row.IsCover = true
		if err = coverRows.Scan(&row.ID, &row.Status, &row.Title, &row.Version, &row.Raw, &row.Updated); err != nil {
			coverRows.Close()
			return err
		}
		drafts = append(drafts, row)
	}
	err = coverRows.Err()
	coverRows.Close()
	if err != nil {
		return err
	}
	if len(drafts) != len(body.DraftIDs) {
		return failure(404, "draft_not_found")
	}
	sort.Slice(drafts, func(i, j int) bool {
		if drafts[i].Updated.Equal(drafts[j].Updated) {
			var a, b agentRevertSnapshot
			_ = json.Unmarshal(drafts[i].Raw, &a)
			_ = json.Unmarshal(drafts[j].Raw, &b)
			return a.AppliedVersion > b.AppliedVersion
		}
		return drafts[i].Updated.After(drafts[j].Updated)
	})
	ids := []string{}
	alias := map[string]agentRevertAlias{}
	for _, row := range drafts {
		if row.IsCover {
			if err = agentReviewPermission(u); err != nil {
				return err
			}
			draft, loadErr := s.agentCoverDraft(ctx, tx, u, row.ID, true)
			if loadErr != nil {
				return loadErr
			}
			err = s.agentRevertCoverOne(ctx, tx, r, u, draft, row.Version, alias)
		} else {
			err = s.agentRevertOne(ctx, tx, u, row, row.Version, alias)
		}
		if err != nil {
			return agentRevertFailure(w, err)
		}
		ids = append(ids, row.ID)
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	for _, row := range drafts {
		var batch agentLyricBatchSnapshot
		if json.Unmarshal(row.Raw, &batch) == nil && batch.Kind == "lyrics_batch" {
			ids := []string{}
			for _, item := range batch.Items {
				ids = append(ids, item.Snapshot.TrackID)
			}
			s.refreshMusicPortable(ctx, ids...)
		}
		var album albumDraftUndo
		if json.Unmarshal(row.Raw, &album) == nil && album.Kind == albumDraftKind {
			s.refreshMusicPortable(ctx, album.Tracks...)
		}
		var metadata agentMetadataSnapshot
		if json.Unmarshal(row.Raw, &metadata) == nil && (metadata.Kind == "metadata" || metadata.Kind == "metadata_batch") {
			ids := []string{}
			for _, item := range metadata.Items {
				ids = append(ids, item.TrackID)
			}
			s.refreshMusicPortable(ctx, ids...)
		}
		var snapshot agentLyricSnapshot
		if json.Unmarshal(row.Raw, &snapshot) == nil && (snapshot.Kind == "lyrics" || snapshot.Kind == reviewKindLyricsRevision) {
			s.refreshMusicPortable(ctx, snapshot.TrackID)
		}
	}
	items := []json.RawMessage{}
	for _, row := range drafts {
		if row.IsCover {
			draft, err := s.agentCoverDraft(ctx, s.db, u, row.ID, false)
			if err != nil {
				return err
			}
			doc, err := json.Marshal(coverDraftDoc(draft))
			if err != nil {
				return err
			}
			items = append(items, doc)
		} else {
			doc, err := s.agentDraft(ctx, u, row.ID)
			if err != nil {
				return err
			}
			items = append(items, doc)
		}
	}
	writeJSON(w, 200, object{"reverted_ids": ids, "items": items})
	return nil
}
