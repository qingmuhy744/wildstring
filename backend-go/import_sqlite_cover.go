package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"

	"github.com/jackc/pgx/v5"
)

// The Python service stored both the requested and the old covers in a
// generic draft. Only a standalone, applied selection has its own undo.
type importedCover struct {
	ID      string
	Source  string
	Payload struct {
		Image         string                      `json:"image_sha256"`
		Version       int                         `json:"metadata_version"`
		SourceTrack   string                      `json:"source_track_id"`
		SourceVersion int                         `json:"source_metadata_version"`
		Targets       []agentCoverRequestedTarget `json:"targets"`
	}
	Snapshot importedCoverSnapshot
}

type importedCoverSnapshot struct {
	ID      string `json:"cover_draft_id"`
	Version int    `json:"cover_draft_version"`
	Kind    string `json:"kind"`
	Targets []struct {
		ID       string `json:"track_id"`
		Before   int    `json:"before_version"`
		Applied  int    `json:"applied_version"`
		Chosen   bool   `json:"had_choice"`
		Filename string `json:"filename"`
		URL      string `json:"source_url"`
		HadCover bool   `json:"before_has_cover"`
		Joint    bool   `json:"metadata_reverted_by_items"`
	} `json:"targets"`
}

// The initial import can recover a draft image from the backup. A later
// PostgreSQL upgrade only has access to files in managed storage.
type coverArchive struct {
	media    string
	importer *sqliteImporter
}

func (a coverArchive) image(key, track string) (string, error) {
	if !portableDigest.MatchString(key) {
		return "", nil
	}
	path := "provider-covers/" + key + ".jpg"
	ok, err := matchesMusicArtwork(key, filepath.Join(a.media, path))
	if err != nil {
		return "", err
	}
	if ok {
		return path, nil
	}
	if a.importer == nil {
		return "", nil
	}
	return a.importer.copyMusicArtwork(key, track)
}

func restoreImportedCoverDrafts(ctx context.Context, tx pgx.Tx) error {
	archive := coverArchive{media: goMediaDir(os.Getenv("WILDSTRING_DATA_DIR"))}
	_, _, err := archive.convertDrafts(ctx, tx)
	return err
}

func (imp *sqliteImporter) migrateCoverDrafts(ctx context.Context, tx pgx.Tx) error {
	if tx == nil {
		return nil
	}
	archive := coverArchive{media: imp.opts.mediaDir, importer: imp}
	total, converted, err := archive.convertDrafts(ctx, tx)
	if total > 0 {
		imp.record("assistant", "cover_draft_snapshots", total, converted, total-converted, "unverified selections remain in history without undo")
	}
	return err
}

func (a coverArchive) convertDrafts(ctx context.Context, tx pgx.Tx) (int, int, error) {
	rows, err := tx.Query(ctx, `SELECT id,coalesce(before_values->>'track_id',''),payload,revert_values
 FROM go_agent_drafts WHERE kind='cover' AND status='applied' AND revert_values IS NOT NULL AND result->'combined_review' IS DISTINCT FROM 'true'::jsonb`)
	if err != nil {
		return 0, 0, err
	}
	drafts, err := pgx.CollectRows(rows, pgx.RowToStructByPos[importedCover])
	if err != nil {
		return 0, 0, err
	}
	converted := 0
	for _, d := range drafts {
		ok, err := a.convert(ctx, tx, d, nil)
		if err != nil {
			return 0, 0, err
		}
		if ok {
			converted++
		}
	}
	return len(drafts), converted, nil
}

func (a coverArchive) convert(ctx context.Context, tx pgx.Tx, d importedCover, batch *agentMetadataSnapshot) (bool, error) {
	p := d.Payload
	if batch == nil && d.Snapshot.Kind != "cover" {
		return false, nil
	}
	if p.SourceTrack != "" {
		d.Source, p.Version = p.SourceTrack, p.SourceVersion
	} else if len(p.Targets) == 0 {
		p.Targets = []agentCoverRequestedTarget{{TrackID: d.Source, MetadataVersion: p.Version}}
	}
	if d.Source == "" || p.Version < 1 || len(p.Targets) == 0 || len(p.Targets) != len(d.Snapshot.Targets) {
		return false, nil
	}
	image, err := a.image(p.Image, p.Targets[0].TrackID)
	if err != nil || image == "" {
		return false, err
	}
	versions := map[string]int{}
	if batch != nil {
		for _, item := range batch.Items {
			versions[item.TrackID] = item.BeforeVersion
		}
	}
	targets := make([]agentCoverTarget, len(p.Targets))
	overrides := make(map[string]bool, len(p.Targets))
	for i, old := range d.Snapshot.Targets {
		want := p.Targets[i]
		version, joint := versions[old.ID]
		if old.Joint != joint || (joint && version != old.Before) {
			return false, nil
		}
		if _, duplicate := overrides[old.ID]; duplicate || old.ID == "" || old.ID != want.TrackID || old.Before != want.MetadataVersion || old.Before < 1 || old.Applied != old.Before+1 {
			return false, nil
		}
		target := agentCoverTarget{TrackID: old.ID, MetadataVersion: old.Before, HadOverride: old.Chosen}
		if old.Chosen {
			path, err := a.image(old.Filename, old.ID)
			if err != nil || path == "" {
				return false, err
			}
			target.CoverPath = &path
			target.HasCover = true
			target.CoverSource = json.RawMessage(`"user"`)
			if old.URL != "" {
				target.CoverSource = json.RawMessage(`"online"`)
			}
		} else {
			err := tx.QueryRow(ctx, `SELECT original_path,to_jsonb(original_source),original_has_cover FROM music_cover_overrides WHERE track_id=$1`, old.ID).Scan(&target.CoverPath, &target.CoverSource, &target.HasCover)
			if errors.Is(err, pgx.ErrNoRows) {
				return false, nil
			}
			if err != nil {
				return false, err
			}
			if (old.HadCover && !target.HasCover) || (target.HasCover && target.CoverPath == nil) {
				return false, nil
			}
			if target.CoverPath != nil {
				info, err := os.Stat(filepath.Join(a.media, *target.CoverPath))
				if errors.Is(err, os.ErrNotExist) {
					return false, nil
				}
				if err != nil {
					return false, err
				}
				if !info.Mode().IsRegular() {
					return false, nil
				}
			}
		}
		targets[i] = target
		overrides[old.ID] = old.Chosen
	}
	var undo any
	if batch == nil {
		undo = object{"kind": "cover", "targets": targets, "applied_path": image}
	} else {
		batch.Cover = &agentMetadataCoverSnapshot{ID: d.ID, Targets: targets, AppliedPath: image, HadOverride: overrides}
	}
	cmd, err := tx.Exec(ctx, `INSERT INTO go_agent_cover_drafts(id,user_id,title,suggestion_id,candidate_digest,
 source_track_id,source_version,provider,release_id,targets,image_path,image_sha256,preview_digest,
 before_values,evidence,status,version,approved_version,result,revert_values,idempotency_key,created_at,updated_at)
 SELECT id,user_id,title,coalesce(payload->>'suggestion_id',''),coalesce(payload->>'candidate_key',''),
 $2,$3,coalesce(before_values->>'provider',''),'', $4,$5,$6,'',
 before_values,evidence,status,version,approved_version,result,$7,idempotency_key,created_at,updated_at
 FROM go_agent_drafts WHERE id=$1 ON CONFLICT DO NOTHING`, d.ID, d.Source, p.Version, targets, image, p.Image, undo)
	if err != nil || cmd.RowsAffected() == 0 {
		return false, err
	}
	_, err = tx.Exec(ctx, "DELETE FROM go_agent_drafts WHERE id=$1", d.ID)
	return err == nil, err
}

// Older PostgreSQL imports can still have the original Python batch. Leave
// unverifiable snapshots intact for recovery from the original backup.
func restoreImportedBatchCovers(ctx context.Context, tx pgx.Tx) error {
	archive := coverArchive{media: goMediaDir(os.Getenv("WILDSTRING_DATA_DIR"))}
	rows, err := tx.Query(ctx, `SELECT id,payload-'cover_snapshot',revert_values FROM go_agent_drafts
 WHERE kind='metadata_batch' AND status='applied' AND payload ? 'cover_snapshot' AND revert_values IS NOT NULL`)
	if err != nil {
		return err
	}
	type savedBatch struct {
		ID                string
		Payload, Snapshot json.RawMessage
	}
	batches, err := pgx.CollectRows(rows, pgx.RowToStructByPos[savedBatch])
	if err != nil {
		return err
	}
	for _, b := range batches {
		batch, err := parseAgentMetadata("metadata_batch", b.Payload)
		if err != nil || batch.CoverDraftID == "" {
			continue
		}
		undo, err := archive.metadataUndo(ctx, tx, b.ID, "metadata_batch", batch, b.Snapshot)
		var invalid apiError
		if errors.As(err, &invalid) {
			continue
		}
		if err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET payload=$2,revert_values=$3 WHERE id=$1`, b.ID, b.Payload, undo); err != nil {
			return err
		}
	}
	return nil
}
