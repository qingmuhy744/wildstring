package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type agentLyricBatchItem struct {
	ItemID      string `json:"item_id"`
	CandidateID string `json:"candidate_id"`
	Offset      int64  `json:"offset_ms"`
}
type agentLyricBatchPayload struct {
	ScanID string                `json:"scan_id"`
	Items  []agentLyricBatchItem `json:"items"`
}
type agentLyricBatchPreviewItem struct {
	ItemID         string                `json:"item_id"`
	TrackID        string                `json:"track_id"`
	CandidateLines []normalizedLyricLine `json:"candidate_lines"`
	Payload        agentLyricPayload     `json:"payload"`
	State          object                `json:"state"`
}
type agentLyricBatchPreview struct {
	Count int                          `json:"count"`
	Items []agentLyricBatchPreviewItem `json:"items"`
}
type agentLyricBatchSnapshotItem struct {
	ItemID   string             `json:"item_id"`
	Snapshot agentLyricSnapshot `json:"snapshot"`
}
type agentLyricBatchSnapshot struct {
	Kind  string                        `json:"kind"`
	Items []agentLyricBatchSnapshotItem `json:"items"`
}

func (s *server) agentCreateLyricBatch(r *http.Request, u user, raw json.RawMessage) (json.RawMessage, string, error) {
	if err := musicEditor(u); err != nil {
		return nil, "", err
	}
	var input struct {
		Kind      string                 `json:"kind"`
		Title     string                 `json:"title"`
		Payload   agentLyricBatchPayload `json:"payload"`
		Evidence  []agentEvidence        `json:"evidence"`
		LibraryID string                 `json:"library_id"`
	}
	if err := decodeScopedArgs(raw, &input); err != nil {
		return nil, "", err
	}
	input.Title = strings.TrimSpace(input.Title)
	if input.Kind != "lyrics_batch" || input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || input.Payload.ScanID == "" || len(input.Payload.Items) == 0 || len(input.Payload.Items) > 50 || len(input.Evidence) > 20 {
		return nil, "", failure(422, "agent_invalid_input")
	}
	for _, evidence := range input.Evidence {
		test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{evidence}}
		if err := validateDraftInput(&test); err != nil {
			return nil, "", err
		}
	}
	ctx := r.Context()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(ctx)
	preview, err := s.agentBuildLyricBatchPreview(r, tx, u, input.Payload, input.LibraryID)
	if err != nil {
		return nil, "", err
	}
	before, _ := json.Marshal(preview)
	digest := tokenHash(string(before))
	payload, _ := json.Marshal(input.Payload)
	evidence, _ := json.Marshal(input.Evidence)
	if input.Evidence == nil {
		evidence = []byte(`[]`)
	}
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values,preview_digest) VALUES($1,$2,'lyrics_batch',$3,$4,$5,$6,$7)`, id, u.ID, input.Title, payload, evidence, before, digest); err != nil {
		return nil, "", err
	}
	if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
		return nil, "", err
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, "", err
	}
	doc, err := s.agentDraft(ctx, u, id)
	return doc, id, err
}
func (s *server) agentBuildLyricBatchPreview(r *http.Request, tx pgx.Tx, u user, payload agentLyricBatchPayload, libraryID string) (agentLyricBatchPreview, error) {
	if payload.ScanID == "" || len(payload.Items) == 0 || len(payload.Items) > 50 {
		return agentLyricBatchPreview{}, failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	var err error
	var library string
	err = tx.QueryRow(ctx, `SELECT b.library_id FROM go_lyric_batches b JOIN user_library_access g USING(library_id,user_id)
 WHERE b.id=$1 AND b.user_id=$2 AND g.role IN ('editor','manager')`, payload.ScanID, u.ID).Scan(&library)
	if errors.Is(err, pgx.ErrNoRows) {
		return agentLyricBatchPreview{}, failure(404, "lyric_scan_not_found")
	}
	if err != nil {
		return agentLyricBatchPreview{}, err
	}
	if (libraryID != "" && libraryID != library) || (selectedLibrary(r) != "" && selectedLibrary(r) != library) {
		return agentLyricBatchPreview{}, failure(404, "lyric_scan_not_found")
	}
	preview := agentLyricBatchPreview{Items: []agentLyricBatchPreviewItem{}}
	seen, seenTracks := map[string]bool{}, map[string]bool{}
	for _, item := range payload.Items {
		if item.ItemID == "" || item.CandidateID == "" || item.Offset < -60000 || item.Offset > 60000 {
			return agentLyricBatchPreview{}, failure(422, "agent_invalid_input")
		}
		if seen[item.ItemID] {
			return agentLyricBatchPreview{}, failure(422, "duplicate_scan_item")
		}
		seen[item.ItemID] = true
		var trackID, status string
		var candidate *string
		var baseline lyricScanQuality
		var locked bool
		err = tx.QueryRow(ctx, `SELECT i.track_id,i.status,i.candidate_id,coalesce(i.baseline,'{}'),coalesce(l.locked,false) FROM go_lyric_items i LEFT JOIN go_lyric_locks l ON l.track_id=i.track_id WHERE i.id=$1 AND i.batch_id=$2`, item.ItemID, payload.ScanID).Scan(&trackID, &status, &candidate, &baseline, &locked)
		if errors.Is(err, pgx.ErrNoRows) {
			return agentLyricBatchPreview{}, failure(404, "lyric_scan_item_not_found")
		}
		if err != nil {
			return agentLyricBatchPreview{}, err
		}
		if status != "ready" || candidate == nil || *candidate != item.CandidateID {
			return agentLyricBatchPreview{}, failure(409, "lyric_scan_item_not_ready")
		}
		if locked {
			return agentLyricBatchPreview{}, failure(409, "lyrics_locked")
		}
		if seenTracks[trackID] {
			return agentLyricBatchPreview{}, failure(422, "duplicate_scan_item")
		}
		seenTracks[trackID] = true
		track, err := findTrack(ctx, tx, []any{u.ID, u.Profile, library}, trackID)
		if err != nil {
			return agentLyricBatchPreview{}, err
		}
		var version int
		if err = tx.QueryRow(ctx, `SELECT lyrics_version FROM tracks WHERE id=$1`, trackID).Scan(&version); err != nil {
			return agentLyricBatchPreview{}, err
		}
		if version != baseline.Version || pluginTrackVersion(trackID, track) != baseline.FileVersion {
			return agentLyricBatchPreview{}, failure(409, "lyrics_version_conflict")
		}
		var value normalizedPluginLyrics
		var candidateVersion int
		var candidateFile string
		err = tx.QueryRow(ctx, `SELECT normalized,(data->>'lyrics_version')::int,data->>'file_version' FROM plugin_lyric_candidates WHERE id=$1 AND track_id=$2`, item.CandidateID, trackID).Scan(&value, &candidateVersion, &candidateFile)
		if errors.Is(err, pgx.ErrNoRows) {
			return agentLyricBatchPreview{}, failure(404, "lyric_candidate_not_found")
		}
		if err != nil {
			return agentLyricBatchPreview{}, err
		}
		if candidateVersion != version || candidateFile != baseline.FileVersion {
			return agentLyricBatchPreview{}, failure(409, "lyrics_version_conflict")
		}
		state, err := s.musicLyricsState(r, trackID, track, tx)
		if err != nil {
			return agentLyricBatchPreview{}, err
		}
		preview.Items = append(preview.Items, agentLyricBatchPreviewItem{ItemID: item.ItemID, TrackID: trackID, CandidateLines: value.Lines, Payload: agentLyricPayload{CandidateID: item.CandidateID, Version: version, FileVersion: candidateFile, Offset: item.Offset}, State: state})
	}
	preview.Count = len(preview.Items)
	return preview, nil
}
func (s *server) agentApplyLyricBatch(ctx context.Context, tx pgx.Tx, r *http.Request, u user, raw, beforeRaw []byte) ([]string, []byte, error) {
	if err := musicEditor(u); err != nil {
		return nil, nil, err
	}
	var payload agentLyricBatchPayload
	var preview agentLyricBatchPreview
	if err := json.Unmarshal(raw, &payload); err != nil {
		return nil, nil, err
	}
	if err := json.Unmarshal(beforeRaw, &preview); err != nil {
		return nil, nil, err
	}
	if len(preview.Items) != len(payload.Items) {
		return nil, nil, failure(409, "draft_preview_required")
	}
	snapshots := agentLyricBatchSnapshot{Kind: "lyrics_batch", Items: []agentLyricBatchSnapshotItem{}}
	ids := []string{}
	for _, item := range preview.Items {
		var status string
		var candidate *string
		var locked bool
		err := tx.QueryRow(ctx, `SELECT i.status,i.candidate_id,coalesce(l.locked,false) FROM go_lyric_items i LEFT JOIN go_lyric_locks l ON l.track_id=i.track_id WHERE i.id=$1 AND i.batch_id=$2 FOR UPDATE OF i`, item.ItemID, payload.ScanID).Scan(&status, &candidate, &locked)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, nil, failure(404, "lyric_scan_item_not_found")
		}
		if err != nil {
			return nil, nil, err
		}
		if status != "ready" || candidate == nil || *candidate != item.Payload.CandidateID {
			return nil, nil, failure(409, "lyric_scan_item_not_ready")
		}
		if locked {
			return nil, nil, failure(409, "lyrics_locked")
		}
		itemRaw, _ := json.Marshal(item.Payload)
		stateRaw, _ := json.Marshal(item.State)
		trackID, snapshotRaw, err := s.agentApplyLyricDraft(ctx, tx, r, u, itemRaw, stateRaw)
		if err != nil {
			return nil, nil, err
		}
		var snapshot agentLyricSnapshot
		if err = json.Unmarshal(snapshotRaw, &snapshot); err != nil {
			return nil, nil, err
		}
		if _, err = tx.Exec(ctx, `UPDATE go_lyric_items SET status='applied',previous=$2,applied_version=$3,updated_at=now() WHERE id=$1`, item.ItemID, snapshot.Lyrics, snapshot.AppliedVersion); err != nil {
			return nil, nil, err
		}
		snapshots.Items = append(snapshots.Items, agentLyricBatchSnapshotItem{ItemID: item.ItemID, Snapshot: snapshot})
		ids = append(ids, trackID)
	}
	encoded, err := json.Marshal(snapshots)
	return ids, encoded, err
}
func (s *server) agentRevertLyricBatch(ctx context.Context, tx *eventTx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	var snapshot agentLyricBatchSnapshot
	if err := json.Unmarshal(row.Raw, &snapshot); err != nil {
		return err
	}
	for _, item := range snapshot.Items {
		if err := s.agentRestoreLyric(ctx, tx, u, item.Snapshot, alias); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `UPDATE go_lyric_items SET status='restored',updated_at=now() WHERE id=$1 AND status='applied'`, item.ItemID); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_drafts SET status='reverted',version=version+1,reverted_at=now(),revert_values=NULL,updated_at=now() WHERE id=$1`, row.ID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'revert',$3)`, u.ID, row.ID, snapshot.Items[0].Snapshot.TrackID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type IN ('draft.pending','draft.applied')`, u.ID, row.ID); err != nil {
		return err
	}
	return agentNotify(ctx, tx, u.ID, "draft.reverted", "草案已撤销", row.Title, &row.ID, true)
}
