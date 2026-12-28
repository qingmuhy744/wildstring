package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

// The Python service stored both the requested and the old covers in a
// generic draft. Only a standalone, applied selection has its own undo.
type importedCover struct {
	ID      string
	Source  string
	Payload struct {
		Suggestion    string                      `json:"suggestion_id"`
		Key           string                      `json:"candidate_key"`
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
	return d.move(ctx, tx, agentCoverDraft{SourceTrack: d.Source, SourceVersion: p.Version, CandidateDigest: p.Key, Targets: targets, ImagePath: image}, undo)
}

func (d importedCover) move(ctx context.Context, tx pgx.Tx, cover agentCoverDraft, undo any) (bool, error) {
	cmd, err := tx.Exec(ctx, `INSERT INTO go_agent_cover_drafts(id,user_id,title,suggestion_id,candidate_digest,
 source_track_id,source_version,provider,release_id,targets,image_path,image_sha256,preview_digest,
 before_values,evidence,status,version,approved_version,result,revert_values,idempotency_key,created_at,updated_at)
 SELECT id,user_id,title,coalesce(payload->>'suggestion_id',''),$2,
 $3,$4,coalesce(before_values->>'provider',''),$5,$6,$7,$8,$9,
 before_values,evidence,CASE WHEN status='applied' THEN status ELSE 'pending' END,version,
 CASE WHEN status='applied' THEN approved_version END,result,$10,idempotency_key,created_at,updated_at
 FROM go_agent_drafts WHERE id=$1 ON CONFLICT DO NOTHING`, d.ID, cover.CandidateDigest,
		cover.SourceTrack, cover.SourceVersion, cover.Release, cover.Targets, cover.ImagePath, d.Payload.Image, cover.PreviewDigest, undo)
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

// The Python cover key uses json.dumps(..., ensure_ascii=False) with a
// space between scalars. The fields and match strings must stay byte-exact.
func legacyCoverKey(values ...any) string {
	var encoded strings.Builder
	encoder := json.NewEncoder(&encoded)
	encoder.SetEscapeHTML(false)
	for _, value := range values {
		_ = encoder.Encode(value)
	}
	return tokenHash("[" + strings.ReplaceAll(strings.TrimSuffix(encoded.String(), "\n"), "\n", ", ") + "]")
}

func (imp *sqliteImporter) previewBatchCover(ctx context.Context, tx pgx.Tx, actor user, library, parent, id string) (agentCoverDraft, error) {
	d := importedCover{ID: id}
	c := agentCoverDraft{ID: id, Status: "pending"}
	invalid := failure(409, "cover_candidate_changed")
	if err := agentReviewPermission(actor); err != nil {
		return c, err
	}
	var payload json.RawMessage
	err := tx.QueryRow(ctx, `SELECT coalesce(c.before_values->>'track_id',''), coalesce(c.before_values->>'provider',''), c.payload
 FROM go_agent_drafts c JOIN go_agent_drafts p ON p.id=$1 AND p.user_id=c.user_id
 WHERE c.id=$2 AND c.kind='cover' AND c.status IN ('pending','approved','preview')
 AND c.payload=p.payload->'cover_snapshot'`, parent, id).Scan(&c.SourceTrack, &c.Provider, &payload)
	if errors.Is(err, pgx.ErrNoRows) {
		return c, invalid
	}
	if err != nil {
		return c, err
	}
	if json.Unmarshal(payload, &d.Payload) != nil || c.Provider == "" {
		return c, invalid
	}
	p := d.Payload
	c.SuggestionID, c.SourceVersion, c.ImageSHA = p.Suggestion, p.Version, p.Image
	reuse := p.SourceTrack != ""
	if reuse {
		if c.Provider != "album_track" || p.Suggestion != "" || legacyCoverKey("album_track", p.SourceTrack, p.SourceVersion, p.Image) != p.Key {
			return c, invalid
		}
		c.SourceTrack, c.SourceVersion = p.SourceTrack, p.SourceVersion
	} else if len(p.Targets) == 0 {
		p.Targets = []agentCoverRequestedTarget{{TrackID: c.SourceTrack, MetadataVersion: p.Version}}
	}
	catalog := []any{actor.ID, actor.Profile, library}
	source, err := findTrack(ctx, tx, catalog, c.SourceTrack)
	if err != nil {
		return c, err
	}
	c.Targets, err = pendingCoverTargets(ctx, tx, source, c.SourceTrack, p.Targets, reuse)
	if err != nil {
		return c, err
	}
	archive := coverArchive{media: imp.opts.mediaDir, importer: imp}
	c.ImagePath, err = archive.image(p.Image, c.SourceTrack)
	if err != nil {
		return c, err
	}
	if c.ImagePath == "" {
		return c, invalid
	}
	root, err := os.OpenRoot(imp.opts.mediaDir)
	if err != nil {
		return c, err
	}
	defer root.Close()
	s := server{media: root}
	if reuse {
		if source.CoverPath == nil {
			return c, invalid
		}
		data, err := root.ReadFile(c.ImagePath)
		if err != nil {
			return c, err
		}
		c.CandidateDigest = tokenHash(*source.CoverPath + "\x00" + string(data))
	} else {
		item := agentMetadataItem{TrackID: c.SourceTrack, MetadataVersion: p.Version, SourceID: p.Suggestion, SourceDigest: p.Key}
		candidate, err := imp.importDraftCandidate(ctx, tx, item, true)
		if err != nil {
			return c, err
		}
		var match struct {
			Release string `json:"release_id"`
		}
		if candidate.Provider != c.Provider || json.Unmarshal(candidate.Match, &match) != nil {
			return c, invalid
		}
		c.CandidateDigest, c.Release = candidate.Digest, match.Release
	}
	if _, err = s.agentValidateCover(ctx, tx, catalog, c); err != nil {
		return c, err
	}
	c.PreviewDigest = coverPreviewDigest(c.SuggestionID, c.CandidateDigest, c.SourceVersion, c.ImageSHA, c.Targets)
	ok, err := d.move(ctx, tx, c, nil)
	if err != nil {
		return c, err
	}
	if !ok {
		return c, invalid
	}
	return s.agentCoverDraft(ctx, tx, actor, id, false)
}

// The original review covered one album. Online selections included the
// source track, while reusing its cover only changed other tracks.
func pendingCoverTargets(ctx context.Context, tx pgx.Tx, source trackRecord, sourceID string, requested []agentCoverRequestedTarget, reuse bool) ([]agentCoverTarget, error) {
	invalid := failure(409, "cover_candidate_changed")
	targets := make([]agentCoverTarget, 0, len(requested))
	var album struct {
		ID string `json:"album_id"`
	}
	if source.Status != "available" || json.Unmarshal(source.Metadata, &album) != nil || album.ID == "" {
		return nil, invalid
	}
	seen := map[string]bool{}
	for _, target := range requested {
		if seen[target.TrackID] {
			return nil, invalid
		}
		seen[target.TrackID] = true
		t := agentCoverTarget{TrackID: target.TrackID, MetadataVersion: target.MetadataVersion}
		err := tx.QueryRow(ctx, `SELECT cover_path,metadata->'cover_source',coalesce((metadata->>'has_cover')::boolean,false),
 EXISTS(SELECT FROM music_cover_overrides WHERE track_id=t.id)
 FROM tracks t WHERE id=$1 AND library_id=$2 AND metadata->>'album_id'=$3`, t.TrackID, source.LibraryID, album.ID).Scan(&t.CoverPath, &t.CoverSource, &t.HasCover, &t.HadOverride)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, invalid
		}
		if err != nil {
			return nil, err
		}
		targets = append(targets, t)
	}
	if len(targets) == 0 || seen[sourceID] == reuse {
		return nil, invalid
	}
	return targets, nil
}
