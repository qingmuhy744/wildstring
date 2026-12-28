package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const agentCoverDraftSchema = `
CREATE TABLE IF NOT EXISTS go_agent_cover_drafts (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 title text NOT NULL, suggestion_id text NOT NULL, candidate_digest text NOT NULL,
 source_track_id text NOT NULL, source_version integer NOT NULL, provider text NOT NULL, release_id text NOT NULL,
 targets jsonb NOT NULL, image_path text NOT NULL, image_sha256 text NOT NULL, preview_digest text NOT NULL,
 before_values jsonb NOT NULL, status text NOT NULL DEFAULT 'pending', version integer NOT NULL DEFAULT 1,
 result jsonb, idempotency_key text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
ALTER TABLE go_agent_cover_drafts ADD COLUMN IF NOT EXISTS evidence jsonb NOT NULL DEFAULT '[]';
ALTER TABLE go_agent_cover_drafts ADD COLUMN IF NOT EXISTS approved_version integer;
ALTER TABLE go_agent_cover_drafts ADD COLUMN IF NOT EXISTS revert_values jsonb;
ALTER TABLE go_agent_cover_drafts ADD COLUMN IF NOT EXISTS reverted_at timestamptz;
CREATE UNIQUE INDEX IF NOT EXISTS go_agent_cover_application_key ON go_agent_cover_drafts(user_id,idempotency_key) WHERE idempotency_key IS NOT NULL;
`

type agentCoverRequestedTarget struct {
	TrackID         string `json:"track_id"`
	MetadataVersion int    `json:"metadata_version"`
}
type agentCoverTarget struct {
	TrackID         string          `json:"track_id"`
	MetadataVersion int             `json:"metadata_version"`
	CoverPath       *string         `json:"cover_path"`
	CoverSource     json.RawMessage `json:"cover_source"`
	HasCover        bool            `json:"has_cover"`
	HadOverride     bool            `json:"had_override"`
}
type agentCoverDraft struct {
	CanApply                                                                                                                     bool
	ID, UserID, Title, SuggestionID, CandidateDigest, SourceTrack, Provider, Release, ImagePath, ImageSHA, PreviewDigest, Status string
	SourceVersion, Version                                                                                                       int
	Targets                                                                                                                      []agentCoverTarget
	Before                                                                                                                       json.RawMessage
	Evidence                                                                                                                     json.RawMessage
	Result                                                                                                                       json.RawMessage
	Approved                                                                                                                     *int
	RevertValues                                                                                                                 json.RawMessage
	RevertedAt                                                                                                                   *time.Time
	Idempotency                                                                                                                  *string
	Created, Updated                                                                                                             time.Time
}

func (s *server) registerAgentCoverDrafts(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/agent/metadata-review/cover", s.protected(s.agentPrepareCoverDraft))
	mux.HandleFunc("GET /api/v1/agent/drafts/{draft}/cover-preview", s.protected(s.agentCoverPreview))
}

const coverDraftAccess = ` JOIN LATERAL (
 SELECT g.role FROM tracks t JOIN libraries l ON l.id=t.library_id JOIN user_library_access g ON g.library_id=l.id
 WHERE t.id=c.source_track_id AND l.enabled AND g.user_id=c.user_id
) access ON true `

func (s *server) agentCoverDraft(ctx context.Context, db queryable, u user, id string, lock bool) (agentCoverDraft, error) {
	var c agentCoverDraft
	var targets []byte
	query := `SELECT id,user_id,title,suggestion_id,candidate_digest,source_track_id,source_version,provider,release_id,targets,image_path,image_sha256,preview_digest,before_values,evidence,status,version,approved_version,result,revert_values,reverted_at,idempotency_key,created_at,updated_at,
    access.role IN ('editor','manager') FROM go_agent_cover_drafts c` + coverDraftAccess + ` WHERE id=$1 AND user_id=$2`
	if lock {
		query += " FOR UPDATE OF c"
	}
	err := db.QueryRow(ctx, query, id, u.ID).Scan(&c.ID, &c.UserID, &c.Title, &c.SuggestionID, &c.CandidateDigest, &c.SourceTrack, &c.SourceVersion, &c.Provider, &c.Release, &targets, &c.ImagePath, &c.ImageSHA, &c.PreviewDigest, &c.Before, &c.Evidence, &c.Status, &c.Version, &c.Approved, &c.Result, &c.RevertValues, &c.RevertedAt, &c.Idempotency, &c.Created, &c.Updated, &c.CanApply)
	if errors.Is(err, pgx.ErrNoRows) {
		return c, failure(404, "draft_not_found")
	}
	if err != nil {
		return c, err
	}
	err = json.Unmarshal(targets, &c.Targets)
	return c, err
}
func coverDraftDoc(c agentCoverDraft) object {
	targets := []object{}
	for _, target := range c.Targets {
		targets = append(targets, object{"track_id": target.TrackID, "metadata_version": target.MetadataVersion})
	}
	var result any
	if len(c.Result) > 0 && string(c.Result) != "null" {
		result = c.Result
	}
	payload := object{"suggestion_id": c.SuggestionID, "metadata_version": c.SourceVersion, "targets": targets, "image_sha256": c.ImageSHA}
	if c.Provider == "album_track" {
		delete(payload, "suggestion_id")
		delete(payload, "metadata_version")
		payload["source_track_id"] = c.SourceTrack
		payload["source_metadata_version"] = c.SourceVersion
	}
	return object{"id": c.ID, "can_apply": c.CanApply, "kind": "cover", "title": c.Title, "payload": payload, "before": c.Before, "evidence": c.Evidence, "status": c.Status, "version": c.Version, "approved_version": c.Approved, "reverted_at": c.RevertedAt, "revertible": c.Status == "applied" && len(c.RevertValues) > 0 && string(c.RevertValues) != "null", "preview_digest": c.PreviewDigest, "result": result, "created_at": c.Created, "updated_at": c.Updated, "trace_id": c.ID}
}
func (s *server) agentPrepareCoverDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		Kind      string          `json:"kind"`
		LibraryID string          `json:"library_id,omitempty"`
		Title     string          `json:"title"`
		Evidence  []agentEvidence `json:"evidence"`
		Payload   struct {
			SuggestionID          string                      `json:"suggestion_id"`
			MetadataVersion       int                         `json:"metadata_version"`
			SourceTrackID         string                      `json:"source_track_id"`
			SourceMetadataVersion int                         `json:"source_metadata_version"`
			Targets               []agentCoverRequestedTarget `json:"targets"`
		} `json:"payload"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Kind != "cover" || body.Title == "" || len([]rune(body.Title)) > 200 || len(body.Payload.Targets) > 500 {
		return failure(422, "agent_invalid_input")
	}
	if body.LibraryID != "" {
		r = agentToolLibrary(r, body.LibraryID)
	}
	if len(body.Evidence) > 20 {
		return failure(422, "agent_invalid_input")
	}
	for _, evidence := range body.Evidence {
		test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{evidence}}
		if err := validateDraftInput(&test); err != nil {
			return err
		}
	}
	if body.Payload.SourceTrackID != "" {
		if body.Payload.SuggestionID != "" || body.Payload.SourceMetadataVersion < 1 || len(body.Payload.Targets) == 0 {
			return failure(422, "agent_invalid_input")
		}
		doc, err := s.agentPrepareReusedCover(r, u, body.Title, body.Payload.SourceTrackID, body.Payload.SourceMetadataVersion, body.Payload.Targets, body.Evidence)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if body.Payload.SuggestionID == "" || body.Payload.MetadataVersion < 1 {
		return failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	candidate, err := s.loadProviderCover(ctx, r, u, body.Payload.SuggestionID)
	if err != nil {
		return err
	}
	if candidate.Version != body.Payload.MetadataVersion {
		return failure(409, "metadata_version_conflict")
	}
	if len(body.Payload.Targets) == 0 {
		body.Payload.Targets = append(body.Payload.Targets, agentCoverRequestedTarget{candidate.Track, candidate.Version})
	}
	source, err := findTrack(ctx, s.db, catalogArgs(r, u), candidate.Track)
	if err != nil {
		return err
	}
	var sourceMetadata map[string]any
	if err = json.Unmarshal(source.Metadata, &sourceMetadata); err != nil {
		return err
	}
	saved, err := agentReviewCandidate(ctx, s.db, candidate.ID, candidate.Track, false)
	if err != nil {
		return err
	}
	if saved.Status != "pending" || !agentCandidateMatches(saved, sourceMetadata) {
		return failure(409, "metadata_candidate_changed")
	}
	targets := []agentCoverTarget{}
	seen := map[string]bool{}
	for _, target := range body.Payload.Targets {
		if target.TrackID == "" || target.MetadataVersion < 1 || seen[target.TrackID] {
			return failure(422, "agent_invalid_input")
		}
		seen[target.TrackID] = true
		track, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), target.TrackID)
		if err != nil {
			return err
		}
		var metadata map[string]any
		if err = json.Unmarshal(track.Metadata, &metadata); err != nil {
			return err
		}
		if track.Status != "available" || track.LibraryID != source.LibraryID {
			return failure(409, "cover_candidate_changed")
		}
		version, _, _, err := loadMetadataEdit(ctx, s.db, target.TrackID)
		if err != nil {
			return err
		}
		if version != target.MetadataVersion {
			return failure(409, "metadata_version_conflict")
		}
		source, _ := json.Marshal(metadata["cover_source"])
		hasCover, _ := metadata["has_cover"].(bool)
		targets = append(targets, agentCoverTarget{TrackID: target.TrackID, MetadataVersion: target.MetadataVersion, CoverPath: track.CoverPath, CoverSource: source, HasCover: hasCover})
	}
	path, err := s.prepareProviderCover(ctx, candidate)
	if err != nil {
		return err
	}
	keep := false
	defer func() {
		if !keep {
			_ = s.media.Remove(path)
		}
	}()
	before := object{"track_id": candidate.Track, "title": sourceMetadata["title"], "provider": candidate.Provider, "has_cover": sourceMetadata["has_cover"]}
	doc, err := s.agentSaveCoverDraft(ctx, u, body.Title, candidate, saved.Digest, targets, path, before, body.Evidence)
	if err != nil {
		return err
	}
	keep = true
	writeJSON(w, 200, doc)
	return nil
}

func coverPreviewDigest(id, digest string, version int, imageSHA string, targets []agentCoverTarget) string {
	snapshot, _ := json.Marshal([]any{id, digest, version, imageSHA, targets})
	return tokenHash(string(snapshot))
}

func (s *server) agentSaveCoverDraft(ctx context.Context, u user, title string, candidate providerCoverSuggestion, candidateDigest string, targets []agentCoverTarget, path string, before object, suppliedEvidence ...[]agentEvidence) (object, error) {
	image, err := s.media.ReadFile(path)
	if err != nil {
		return nil, err
	}
	sum := sha256.Sum256(image)
	imageSHA := hex.EncodeToString(sum[:])
	id, err := agentID()
	if err != nil {
		return nil, err
	}
	for i := range targets {
		if err = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM music_cover_overrides WHERE track_id=$1)`, targets[i].TrackID).Scan(&targets[i].HadOverride); err != nil {
			return nil, err
		}
	}
	rawTargets, err := json.Marshal(targets)
	if err != nil {
		return nil, err
	}
	rawBefore, err := json.Marshal(before)
	if err != nil {
		return nil, err
	}
	evidence := []agentEvidence{}
	if len(suppliedEvidence) > 0 && suppliedEvidence[0] != nil {
		evidence = suppliedEvidence[0]
	}
	rawEvidence, _ := json.Marshal(evidence)
	digest := coverPreviewDigest(candidate.ID, candidateDigest, candidate.Version, imageSHA, targets)
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_cover_drafts(id,user_id,title,suggestion_id,candidate_digest,source_track_id,source_version,provider,release_id,targets,image_path,image_sha256,preview_digest,before_values,evidence) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15)`, id, u.ID, title, candidate.ID, candidateDigest, candidate.Track, candidate.Version, candidate.Provider, candidate.Release, rawTargets, path, imageSHA, digest, rawBefore, rawEvidence)
	if err != nil {
		return nil, err
	}
	if ctx.Value(agentCoverPatchContext{}) == nil {
		if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", title, &id, false); err != nil {
			return nil, err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, err
	}
	draft, err := s.agentCoverDraft(ctx, s.db, u, id, false)
	if err != nil {
		return nil, err
	}
	return coverDraftDoc(draft), nil
}
func (s *server) agentCoverPreview(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	draft, err := s.agentCoverDraft(r.Context(), s.db, u, r.PathValue("draft"), false)
	if err != nil {
		return err
	}
	if _, err = findTrack(r.Context(), s.db, catalogArgs(r, u), draft.SourceTrack); err != nil {
		return err
	}
	data, err := s.media.ReadFile(draft.ImagePath)
	if err != nil {
		return failure(404, "cover_preview_not_found")
	}
	sum := sha256.Sum256(data)
	if hex.EncodeToString(sum[:]) != draft.ImageSHA {
		return failure(409, "cover_candidate_changed")
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, "cover.jpg", draft.Created, bytes.NewReader(data))
	return nil
}
func (s *server) agentValidateCover(ctx context.Context, tx pgx.Tx, catalog []any, draft agentCoverDraft) (providerCoverSuggestion, error) {
	return s.validateCoverTargets(ctx, tx, catalog, draft, findEditableTrack)
}
func (s *server) validateCoverTargets(ctx context.Context, tx pgx.Tx, catalog []any, draft agentCoverDraft, lookup lookupDraftTrack) (providerCoverSuggestion, error) {
	if draft.Status != "pending" && draft.Status != "approved" {
		return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
	}
	source, err := findTrack(ctx, tx, catalog, draft.SourceTrack)
	if err != nil {
		return providerCoverSuggestion{}, err
	}
	var metadata map[string]any
	if err = json.Unmarshal(source.Metadata, &metadata); err != nil {
		return providerCoverSuggestion{}, err
	}
	if draft.Provider == "album_track" {
		if source.CoverPath == nil {
			return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
		}
		version, _, _, err := loadMetadataEdit(ctx, tx, draft.SourceTrack)
		if err != nil {
			return providerCoverSuggestion{}, err
		}
		if version != draft.SourceVersion {
			return providerCoverSuggestion{}, failure(409, "metadata_version_conflict")
		}
		image, err := s.media.ReadFile(*source.CoverPath)
		if err != nil {
			return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
		}
		if tokenHash(*source.CoverPath+"\x00"+string(image)) != draft.CandidateDigest {
			return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
		}
	} else {
		candidate, err := agentReviewCandidate(ctx, tx, draft.SuggestionID, draft.SourceTrack, true)
		if err != nil {
			return providerCoverSuggestion{}, err
		}
		if candidate.Status != "pending" || candidate.MetadataVersion != draft.SourceVersion || candidate.Digest != draft.CandidateDigest || !agentCandidateMatches(candidate, metadata) {
			return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
		}
	}
	for _, target := range draft.Targets {
		track, err := lookup(ctx, tx, []any{catalog[0], catalog[1], source.LibraryID}, target.TrackID)
		if err != nil {
			return providerCoverSuggestion{}, err
		}
		version, _, _, err := loadMetadataEdit(ctx, tx, target.TrackID)
		if err != nil {
			return providerCoverSuggestion{}, err
		}
		if track.Status != "available" || version != target.MetadataVersion || !sameOptionalString(track.CoverPath, target.CoverPath) {
			return providerCoverSuggestion{}, failure(409, "metadata_version_conflict")
		}
	}
	image, err := s.media.ReadFile(draft.ImagePath)
	if err != nil {
		return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
	}
	sum := sha256.Sum256(image)
	if hex.EncodeToString(sum[:]) != draft.ImageSHA {
		return providerCoverSuggestion{}, failure(409, "cover_candidate_changed")
	}
	return providerCoverSuggestion{ID: draft.SuggestionID, Track: draft.SourceTrack, Provider: draft.Provider, Release: draft.Release, Version: draft.SourceVersion}, nil
}
func sameOptionalString(a, b *string) bool {
	if a == nil || b == nil {
		return a == nil && b == nil
	}
	return *a == *b
}
func (s *server) agentApplyCover(ctx context.Context, tx pgx.Tx, draft agentCoverDraft, candidate providerCoverSuggestion, metadataUpdated map[string]bool, notificationRead bool) error {
	for _, target := range draft.Targets {
		version := target.MetadataVersion
		if metadataUpdated[target.TrackID] {
			version++
		}
		if draft.Provider == "album_track" {
			var current int
			if err := tx.QueryRow(ctx, `SELECT coalesce(m.version,1) FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1 FOR UPDATE OF t`, target.TrackID).Scan(&current); err != nil {
				return err
			}
			if current != version {
				return failure(409, "metadata_version_conflict")
			}
			if _, err := tx.Exec(ctx, `INSERT INTO music_cover_overrides(track_id,original_path,original_source,original_has_cover) SELECT id,cover_path,metadata->>'cover_source',coalesce((metadata->>'has_cover')::boolean,false) FROM tracks WHERE id=$1 ON CONFLICT(track_id) DO NOTHING`, target.TrackID); err != nil {
				return err
			}
			if _, err := tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=metadata||'{"cover_source":"album_track","has_cover":true}'::jsonb WHERE id=$1`, target.TrackID, draft.ImagePath); err != nil {
				return err
			}
		} else if err := setProviderCover(ctx, tx, target.TrackID, version, candidate, draft.ImagePath); err != nil {
			return err
		}
		if !metadataUpdated[target.TrackID] {
			_, err := tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) SELECT id,$2+1,metadata,'{}'::jsonb FROM tracks WHERE id=$1 ON CONFLICT(track_id) DO UPDATE SET version=music_metadata.version+1`, target.TrackID, version)
			if err != nil {
				return err
			}
		}
	}
	var revert any
	if len(metadataUpdated) == 0 {
		raw, err := json.Marshal(object{"kind": "cover", "targets": draft.Targets, "applied_path": draft.ImagePath})
		if err != nil {
			return err
		}
		revert = raw
	}
	_, err := tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET status='applied',approved_version=version,updated_at=now(),result=jsonb_build_object('track_ids',$2::text[],'application_mode','manual'),revert_values=$3 WHERE id=$1`, draft.ID, coverTargetIDs(draft.Targets), revert)
	if err != nil {
		return err
	}
	if err = agentSettleDraftNotification(ctx, tx, draft.UserID, draft.ID); err != nil {
		return err
	}
	return agentNotify(ctx, tx, draft.UserID, "draft.applied", "草案已应用", draft.Title, &draft.ID, notificationRead)
}
func coverTargetIDs(targets []agentCoverTarget) []string {
	ids := make([]string, 0, len(targets))
	for _, target := range targets {
		ids = append(ids, target.TrackID)
	}
	return ids
}
func (s *server) agentAcceptCoverDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		Version        int    `json:"version"`
		IdempotencyKey string `json:"idempotency_key"`
		PreviewDigest  string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || len(body.IdempotencyKey) < 8 || len(body.IdempotencyKey) > 128 {
		return failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	draft, err := s.agentCoverDraft(ctx, tx, u, r.PathValue("draft"), true)
	if err != nil {
		return err
	}
	if draft.Status == "applied" && draft.Idempotency != nil && *draft.Idempotency == body.IdempotencyKey {
		if err = tx.Rollback(ctx); err != nil {
			return err
		}
		writeJSON(w, 200, coverDraftDoc(draft))
		return nil
	}
	if draft.Version != body.Version {
		return failure(409, "draft_version_conflict")
	}
	automatic := r.Context().Value(agentAutomaticContext{}) != nil
	if strings.HasSuffix(r.URL.Path, "/apply") && draft.Status != "approved" {
		if draft.Status != "pending" {
			return failure(409, "draft_approval_required")
		}
		automatic = true
	}
	var policyVersion int
	if automatic {
		policy, policyErr := agentApplicationPolicyFor(ctx, tx, u, true)
		if policyErr != nil {
			return policyErr
		}
		if policy.Mode != "automatic" || !containsAgentScope(policy.Kinds, "cover") {
			return failure(409, "draft_approval_required")
		}
		if err = s.agentRequireScope(r, u, "drafts:apply"); err != nil {
			return err
		}
		policyVersion = policy.Version
	}
	if body.PreviewDigest != draft.PreviewDigest {
		return failure(409, "draft_preview_required")
	}
	candidate, err := s.agentValidateCover(ctx, tx, catalogArgs(r, u), draft)
	if err != nil {
		return err
	}
	if err = s.agentApplyCover(ctx, tx, draft, candidate, map[string]bool{}, !automatic && r.Header.Get("Authorization") == ""); err != nil {
		return err
	}
	if automatic {
		if _, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET result=result||jsonb_build_object('application_mode','automatic','policy_version',$2::int) WHERE id=$1`, draft.ID, policyVersion); err != nil {
			return err
		}
	}
	_, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET idempotency_key=$1 WHERE id=$2`, body.IdempotencyKey, draft.ID)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	saved, err := s.agentCoverDraft(ctx, s.db, u, draft.ID, false)
	if err != nil {
		return err
	}
	writeJSON(w, 200, coverDraftDoc(saved))
	return nil
}

func (s *server) agentRevertCoverDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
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
	draft, err := s.agentCoverDraft(ctx, tx, u, r.PathValue("draft"), true)
	if err != nil {
		return err
	}
	if err = s.agentRevertCoverOne(ctx, tx, r, u, draft, body.Version, map[string]agentRevertAlias{}); err != nil {
		return agentRevertFailure(w, err)
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	saved, err := s.agentCoverDraft(ctx, s.db, u, draft.ID, false)
	if err != nil {
		return err
	}
	writeJSON(w, 200, coverDraftDoc(saved))
	return nil
}

func (s *server) agentRevertCoverOne(ctx context.Context, tx pgx.Tx, r *http.Request, u user, draft agentCoverDraft, expectedVersion int, alias map[string]agentRevertAlias) error {
	var err error
	if draft.Status == "reverted" {
		return failure(409, "draft_already_reverted")
	}
	if draft.Version != expectedVersion {
		return failure(409, "draft_version_conflict")
	}
	if draft.Status != "applied" {
		return failure(409, "draft_not_applied")
	}
	if len(draft.RevertValues) == 0 || string(draft.RevertValues) == "null" {
		return failure(409, "draft_not_revertible")
	}
	var snapshot struct {
		Kind        string             `json:"kind"`
		Targets     []agentCoverTarget `json:"targets"`
		AppliedPath string             `json:"applied_path"`
	}
	if err = json.Unmarshal(draft.RevertValues, &snapshot); err != nil {
		return err
	}
	if snapshot.Kind != "cover" {
		return failure(409, "draft_not_revertible")
	}
	for _, target := range snapshot.Targets {
		track, findErr := findEditableTrack(ctx, tx, catalogArgs(r, u), target.TrackID)
		if findErr != nil {
			return findErr
		}
		var current int
		err = tx.QueryRow(ctx, `SELECT coalesce(m.version,1) FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1 FOR UPDATE OF t`, target.TrackID).Scan(&current)
		if err != nil {
			return err
		}
		expected := target.MetadataVersion + 1
		logical := current
		if entry, ok := alias["metadata:"+target.TrackID]; ok {
			if entry.physical != current {
				return agentRevertConflict{ObjectID: target.TrackID, Reason: "version_conflict", Expected: expected, Current: &current}
			}
			logical = entry.logical
		}
		if logical != expected || track.CoverPath == nil || *track.CoverPath != snapshot.AppliedPath {
			return agentRevertConflict{ObjectID: target.TrackID, Reason: "version_conflict", Expected: expected, Current: &logical}
		}
		if target.CoverPath != nil {
			if _, err = s.media.Stat(*target.CoverPath); err != nil {
				return failure(409, "cover_snapshot_unavailable")
			}
		}
	}
	for _, target := range snapshot.Targets {
		source := target.CoverSource
		if len(source) == 0 {
			source = json.RawMessage(`null`)
		}
		_, err = tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=jsonb_set(jsonb_set(metadata,'{has_cover}',to_jsonb($3::boolean),true),'{cover_source}',$4::jsonb,true) WHERE id=$1`, target.TrackID, target.CoverPath, target.HasCover, source)
		if err != nil {
			return err
		}
		if !target.HadOverride {
			if _, err = tx.Exec(ctx, `DELETE FROM music_cover_overrides WHERE track_id=$1`, target.TrackID); err != nil {
				return err
			}
		}
		var version int
		if err = tx.QueryRow(ctx, `UPDATE music_metadata SET version=version+1 WHERE track_id=$1 RETURNING version`, target.TrackID).Scan(&version); err != nil {
			return err
		}
		alias["metadata:"+target.TrackID] = agentRevertAlias{logical: target.MetadataVersion, physical: version}
		if _, err = tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'revert',$3)`, u.ID, draft.ID, target.TrackID); err != nil {
			return err
		}
	}
	_, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET status='reverted',version=version+1,reverted_at=now(),revert_values=NULL,updated_at=now() WHERE id=$1`, draft.ID)
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type IN ('draft.pending','draft.applied')`, u.ID, draft.ID); err != nil {
		return err
	}
	if err = agentNotify(ctx, tx, u.ID, "draft.reverted", "草案已撤销", draft.Title, &draft.ID, true); err != nil {
		return err
	}
	return nil
}

func (s *server) agentRejectCoverDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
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
	draft, err := s.agentCoverDraft(ctx, tx, u, r.PathValue("draft"), true)
	if err != nil {
		return err
	}
	if draft.Version != body.Version || (draft.Status != "pending" && draft.Status != "approved") {
		return failure(409, "draft_version_conflict")
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET status='rejected',approved_version=NULL,updated_at=now() WHERE id=$1`, draft.ID); err != nil {
		return err
	}
	if err = agentSettleDraftNotification(ctx, tx, u.ID, draft.ID); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}
