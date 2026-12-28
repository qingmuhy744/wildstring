package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"

	"github.com/jackc/pgx/v5"
)

// Rebuild previews only after album metadata, release locks and track versions
// have reached their final values. Never apply a draft as part of import.
func (imp *sqliteImporter) migrateMusicDrafts(ctx context.Context, tx pgx.Tx) error {
	if tx == nil {
		return nil
	}
	if ok, err := imp.sqliteHasTable(ctx, "agent_drafts"); err != nil || !ok {
		return err
	}
	rows, err := imp.sdb.QueryContext(ctx, `SELECT id,coalesce(library_id,'') FROM agent_drafts WHERE kind IN ('metadata','metadata_batch','album_metadata') AND status IN ('pending','approved','applied')`)
	if err != nil {
		return err
	}
	defer rows.Close()
	var refs [][2]string
	for rows.Next() {
		var ref [2]string
		if err = rows.Scan(&ref[0], &ref[1]); err != nil {
			return err
		}
		refs = append(refs, ref)
	}
	if err = rows.Err(); err != nil {
		return err
	}
	skipped := 0
	for _, ref := range refs {
		id, library := ref[0], ref[1]
		var actor user
		var kind, status string
		var raw, old json.RawMessage
		err = tx.QueryRow(ctx, `SELECT d.user_id,u.profile,d.kind,d.status,d.payload - 'cover_snapshot',d.revert_values FROM go_agent_drafts d JOIN users u ON u.id=d.user_id WHERE d.id=$1`, id).Scan(&actor.ID, &actor.Profile, &kind, &status, &raw, &old)
		if errors.Is(err, pgx.ErrNoRows) {
			skipped++
			continue
		}
		if err != nil {
			return err
		}
		var payload, before, snapshot any
		var digest string
		if kind == albumDraftKind {
			payload, before, snapshot, digest, err = sqliteAlbumDraft(ctx, tx, actor, library, status, raw, old)
		} else {
			payload, before, snapshot, digest, err = imp.sqliteMetadataDraft(ctx, tx, actor, id, library, kind, status, raw, old)
		}
		if err != nil {
			var api apiError
			if !errors.As(err, &api) {
				return err
			}
			if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET preview_digest=NULL,
 revert_values=CASE WHEN kind='metadata_batch' AND status='applied' AND payload ? 'cover_snapshot' THEN revert_values END WHERE id=$1`, id); err != nil {
				return err
			}
			skipped++
			continue
		}
		if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET payload=$2,before_values=coalesce($3,before_values),revert_values=$4,preview_digest=nullif($5,'') WHERE id=$1`, id, payload, before, snapshot, digest); err != nil {
			return err
		}
	}
	if len(refs) > 0 {
		imp.record("assistant", "music_draft_previews", len(refs), len(refs)-skipped, skipped, "skipped drafts need a fresh review of their source material")
	}
	return nil
}

func sqliteAlbumDraft(ctx context.Context, tx pgx.Tx, actor user, library, status string, raw, old json.RawMessage) (any, any, any, string, error) {
	change, err := parseAlbumDraft(raw)
	if err != nil {
		return nil, nil, nil, "", err
	}
	state, err := readDraftAlbum(ctx, tx, actor, library, change.Album, visibleTracks)
	if err != nil {
		return nil, nil, nil, "", err
	}
	if status != "applied" {
		digest, err := albumDraftPreview(state, change)
		return change, state, nil, digest, err
	}
	var snapshot struct {
		Kind        string  `json:"kind"`
		Album       string  `json:"album_id"`
		Version     int     `json:"before_version"`
		Applied     int     `json:"applied_version"`
		Description *string `json:"before_description"`
	}
	if json.Unmarshal(old, &snapshot) != nil || snapshot.Kind != albumDraftKind || snapshot.Album != change.Album || snapshot.Version != change.Version || snapshot.Applied != change.Version+1 || state.Version < snapshot.Applied || snapshot.Description == nil {
		return nil, nil, nil, "", failure(409, "draft_not_revertible")
	}
	state.Description, state.Version = *snapshot.Description, snapshot.Version
	undo := albumDraftUndo{Kind: albumDraftKind, Before: state.albumDraftChange, Library: state.Library, Tracks: state.Tracks}
	return change, state, undo, "", nil
}

func (imp *sqliteImporter) sqliteMetadataDraft(ctx context.Context, tx pgx.Tx, actor user, id, library, kind, status string, raw, old json.RawMessage) (any, any, any, string, error) {
	batch, err := parseAgentMetadata(kind, raw)
	if err != nil {
		return nil, nil, nil, "", err
	}
	if status == "applied" {
		archive := coverArchive{media: imp.opts.mediaDir, importer: imp}
		undo, err := archive.metadataUndo(ctx, tx, id, kind, batch, old)
		return raw, nil, undo, "", err
	}
	for i, item := range batch.Items {
		if item.SourceID != "" {
			candidate, err := imp.importDraftCandidate(ctx, tx, item, false)
			if err != nil {
				return nil, nil, nil, "", err
			}
			batch.Items[i].SourceDigest = candidate.Digest
		}
	}
	payload, before, err := batch.preview(ctx, tx, actor, library, kind, findTrack)
	if err != nil {
		return nil, nil, nil, "", err
	}
	if batch.CoverDraftID != "" {
		cover, err := imp.previewBatchCover(ctx, tx, actor, library, id, batch.CoverDraftID)
		if err != nil {
			return nil, nil, nil, "", err
		}
		before["cover"] = coverDraftDoc(cover)
	}
	return payload, before, nil, alignmentDigest([]any{before, payload}), nil
}

type sqliteMetadataSnapshot struct {
	Track     string         `json:"track_id"`
	Before    int            `json:"before_version"`
	Applied   int            `json:"applied_version"`
	Overrides map[string]any `json:"before_overrides"`
}

func (a coverArchive) metadataUndo(ctx context.Context, tx pgx.Tx, id, kind string, batch agentMetadataBatch, raw json.RawMessage) (agentMetadataSnapshot, error) {
	undo := agentMetadataSnapshot{Kind: kind}
	invalid := failure(409, "draft_not_revertible")
	var saved struct {
		sqliteMetadataSnapshot
		Kind  string                   `json:"kind"`
		Items []sqliteMetadataSnapshot `json:"items"`
		Cover *importedCoverSnapshot   `json:"cover"`
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if decoder.Decode(&saved) != nil || saved.Kind != kind || (saved.Cover != nil) != (batch.CoverDraftID != "") {
		return undo, invalid
	}
	if kind == "metadata" {
		saved.Items = []sqliteMetadataSnapshot{saved.sqliteMetadataSnapshot}
	}
	if len(saved.Items) != len(batch.Items) {
		return undo, invalid
	}
	for i, item := range saved.Items {
		target := batch.Items[i]
		if item.Track != target.TrackID || item.Before != target.MetadataVersion || item.Applied != item.Before+1 || item.Overrides == nil || validateMusicOverrides(item.Overrides) != nil {
			return undo, invalid
		}
		undo.Items = append(undo.Items, agentMetadataSnapshotItem{TrackID: item.Track, BeforeVersion: item.Before, AppliedVersion: item.Applied, Overrides: item.Overrides})
		undo.AppliedVersion = max(undo.AppliedVersion, item.Applied)
	}
	if cover := saved.Cover; cover != nil {
		if cover.ID != batch.CoverDraftID || cover.Version < 1 {
			return undo, invalid
		}
		child := importedCover{ID: cover.ID, Snapshot: *cover}
		var payload json.RawMessage
		err := tx.QueryRow(ctx, `SELECT coalesce(c.before_values->>'track_id',''),c.payload
 FROM go_agent_drafts c JOIN go_agent_drafts p ON p.id=$1 AND p.user_id=c.user_id
 WHERE c.id=$2 AND c.kind='cover' AND c.status='applied' AND c.version=$3
 AND c.result->'combined_review'='true'::jsonb AND c.payload=p.payload->'cover_snapshot'`, id, cover.ID, cover.Version).Scan(&child.Source, &payload)
		if errors.Is(err, pgx.ErrNoRows) {
			return undo, invalid
		}
		if err != nil {
			return undo, err
		}
		if json.Unmarshal(payload, &child.Payload) != nil {
			return undo, invalid
		}
		ok, err := a.convert(ctx, tx, child, &undo)
		if err != nil {
			return undo, err
		}
		if !ok {
			return undo, invalid
		}
	}
	return undo, nil
}

// The released candidate digest covers the raw SQLite JSON strings. Verify it
// before converting them to jsonb, then bind the draft to the stored Go version.
func (imp *sqliteImporter) importDraftCandidate(ctx context.Context, tx pgx.Tx, item agentMetadataItem, forCover bool) (agentCandidate, error) {
	var job, provider, url, fields, match string
	var cover *string
	var created float64
	err := imp.sdb.QueryRowContext(ctx, `SELECT job_id,provider,source_url,fields,match,cover_url,created_at FROM metadata_suggestions
 WHERE id=? AND track_id=? AND metadata_version=? AND status='pending'`, item.SourceID, item.TrackID, item.MetadataVersion).Scan(&job, &provider, &url, &fields, &match, &cover, &created)
	invalid := failure(409, "metadata_candidate_changed")
	if errors.Is(err, sql.ErrNoRows) {
		return agentCandidate{}, invalid
	}
	if err != nil {
		return agentCandidate{}, err
	}
	if !json.Valid([]byte(fields)) || !json.Valid([]byte(match)) {
		return agentCandidate{}, invalid
	}
	if forCover {
		if cover == nil || *cover == "" || legacyCoverKey(item.SourceID, item.TrackID, item.MetadataVersion, provider, url, *cover, fields, match) != item.SourceDigest {
			return agentCandidate{}, invalid
		}
	} else {
		var encoded strings.Builder
		encoder := json.NewEncoder(&encoded)
		encoder.SetEscapeHTML(false)
		if err = encoder.Encode([]any{item.SourceID, item.TrackID, item.MetadataVersion, provider, url, fields, cover, match}); err != nil {
			return agentCandidate{}, err
		}
		if tokenHash(strings.TrimSuffix(encoded.String(), "\n")) != item.SourceDigest {
			return agentCandidate{}, invalid
		}
	}
	if _, err = tx.Exec(ctx, `INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options,created_at,updated_at) SELECT $1,$2,$3,'succeeded','{}',to_timestamp($4),to_timestamp($4) WHERE EXISTS(SELECT FROM tracks WHERE id=$2) ON CONFLICT DO NOTHING`, job, item.TrackID, item.MetadataVersion, created); err != nil {
		return agentCandidate{}, err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match,created_at)
 SELECT $1,$2,$3,$4,$5,$6,$7,$8,to_timestamp($9) WHERE EXISTS(SELECT FROM music_provider_jobs WHERE id=$2 AND track_id=$3) ON CONFLICT DO NOTHING`, item.SourceID, job, item.TrackID, item.MetadataVersion, provider, url, fields, match, created); err != nil {
		return agentCandidate{}, err
	}
	return agentReviewCandidate(ctx, tx, item.SourceID, item.TrackID, false)
}
