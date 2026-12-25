package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

const agentDraftSchema = `
CREATE TABLE IF NOT EXISTS go_agent_application_policies (user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,mode text NOT NULL,kinds text[] NOT NULL,version integer NOT NULL);
CREATE TABLE IF NOT EXISTS go_agent_drafts (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 title text NOT NULL, payload jsonb NOT NULL, evidence jsonb NOT NULL DEFAULT '[]',
 status text NOT NULL DEFAULT 'pending', version integer NOT NULL DEFAULT 1, approved_version integer,
 result jsonb, idempotency_key text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
ALTER TABLE go_agent_drafts ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'playlist';
ALTER TABLE go_agent_drafts ADD COLUMN IF NOT EXISTS preview_digest text;
ALTER TABLE go_agent_drafts ADD COLUMN IF NOT EXISTS creation_fingerprint text;
ALTER TABLE go_agent_drafts ADD COLUMN IF NOT EXISTS before_values jsonb NOT NULL DEFAULT '{}';
ALTER TABLE go_agent_drafts ADD COLUMN IF NOT EXISTS revert_values jsonb;
ALTER TABLE go_agent_drafts ADD COLUMN IF NOT EXISTS reverted_at timestamptz;
CREATE TABLE IF NOT EXISTS go_agent_draft_audit (id bigserial PRIMARY KEY,user_id text NOT NULL REFERENCES users ON DELETE CASCADE,draft_id text NOT NULL,action text NOT NULL,object_id text NOT NULL,created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS go_agent_drafts_user ON go_agent_drafts(user_id,updated_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS go_agent_draft_application_key ON go_agent_drafts(user_id,idempotency_key) WHERE idempotency_key IS NOT NULL;
ALTER TABLE go_agent_runs ADD COLUMN IF NOT EXISTS draft_ids jsonb NOT NULL DEFAULT '[]';
`

type agentEvidence struct {
	Source  string `json:"source"`
	Summary string `json:"summary"`
	URL     string `json:"url,omitempty"`
}
type agentPlaylistPayload struct {
	Operation       string   `json:"operation,omitempty"`
	Name            string   `json:"name,omitempty"`
	TrackIDs        []string `json:"track_ids,omitempty"`
	AddTrackIDs     []string `json:"add_track_ids,omitempty"`
	RemoveTrackIDs  []string `json:"remove_track_ids,omitempty"`
	PlaylistID      string   `json:"playlist_id,omitempty"`
	PlaylistVersion *int     `json:"playlist_version,omitempty"`
}
type agentDraftInput struct {
	Kind      string               `json:"kind"`
	LibraryID string               `json:"library_id,omitempty"`
	Title     string               `json:"title"`
	Payload   agentPlaylistPayload `json:"payload"`
	Evidence  []agentEvidence      `json:"evidence"`
}

func (s *server) registerAgentDrafts(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/application-policy", s.protected(s.agentGetApplicationPolicy))
	mux.HandleFunc("PUT /api/v1/agent/application-policy", s.protected(s.agentPutApplicationPolicy))
	mux.HandleFunc("GET /api/v1/agent/drafts", s.protected(s.agentDrafts))
	mux.HandleFunc("POST /api/v1/agent/drafts", s.protected(s.agentCreateDraftHTTP))
	mux.HandleFunc("GET /api/v1/agent/drafts/{draft}", s.protected(s.agentGetDraft))
	mux.HandleFunc("PATCH /api/v1/agent/drafts/{draft}", s.protected(s.agentPatchDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/reject", s.protected(s.agentRejectDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/approve", s.protected(s.agentApproveDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/apply", s.protected(s.agentAcceptDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/revert", s.protected(s.agentRevertDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/revert-batch", s.protected(s.agentRevertBatch))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/accept", s.protected(s.agentAcceptDraft))
}

const agentDraftJSON = `jsonb_build_object('id',id,'kind',kind,'title',title,'payload',payload,'evidence',evidence,
 'before',before_values,'preview_digest',preview_digest,'status',status,'version',version,'approved_version',approved_version,'result',result,'reverted_at',reverted_at,'revertible',(status='applied' AND revert_values IS NOT NULL),
 'created_at',created_at,'updated_at',updated_at,'trace_id',id)||CASE WHEN kind='album_metadata' THEN jsonb_build_object('mcp_revertible',status='applied' AND revert_values IS NOT NULL AND updated_at>=now()-interval '7 days') WHEN kind='podcast_transcript_review' THEN jsonb_build_object('alias_count',coalesce(jsonb_array_length(nullif(payload->'speaker_aliases','null')),0),'patch_count',jsonb_array_length(payload->'patches'),'mcp_revertible',status='applied' AND revert_values IS NOT NULL AND updated_at>=now()-interval '7 days') WHEN kind='lyrics_revision' THEN jsonb_build_object('patch_count',jsonb_array_length(payload->'patches'),'mcp_revertible',false) ELSE '{}'::jsonb END`

func (s *server) agentDraft(ctx context.Context, u user, id string) (json.RawMessage, error) {
	var doc json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT `+agentDraftJSON+` FROM go_agent_drafts WHERE id=$1 AND user_id=$2`, id, u.ID).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "draft_not_found")
	}
	return doc, err
}
func (s *server) agentHasBookDraft(r *http.Request, u user) (bool, error) {
	var exists bool
	err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM go_agent_book_drafts WHERE id=$1 AND user_id=$2)`, r.PathValue("draft"), u.ID).Scan(&exists)
	return exists, err
}
func (s *server) agentGetDraft(w http.ResponseWriter, r *http.Request, u user) error {
	isBook, bookErr := s.agentHasBookDraft(r, u)
	if bookErr != nil {
		return bookErr
	}
	if isBook {
		return s.agentBookGetDraft(w, r, u)
	}
	clause, err := s.revisionClause(r, u)
	if err != nil {
		return err
	}
	var doc json.RawMessage
	err = s.db.QueryRow(r.Context(), `SELECT `+agentDraftJSON+` FROM go_agent_drafts d WHERE id=$1 AND user_id=$2 AND `+clause, r.PathValue("draft"), u.ID).Scan(&doc)
	if err == pgx.ErrNoRows {
		err = failure(404, "draft_not_found")
	}
	if err != nil {
		var problem apiError
		if errors.As(err, &problem) && problem.status == 404 {
			cover, coverErr := s.agentCoverDraft(r.Context(), s.db, u, r.PathValue("draft"), false)
			if coverErr != nil {
				return coverErr
			}
			writeJSON(w, 200, coverDraftDoc(cover))
			return nil
		}
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentDrafts(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	status := r.URL.Query().Get("status")
	if status != "" && status != "pending" && status != "approved" && status != "applied" && status != "rejected" && status != "reverted" && status != "history" {
		return failure(422, "agent_invalid_input")
	}
	clause, err := s.revisionClause(r, u)
	if err != nil {
		return err
	}
	var total int
	if err = s.db.QueryRow(r.Context(), `SELECT count(*) FROM (SELECT status FROM go_agent_drafts d WHERE user_id=$1 AND `+clause+` UNION ALL SELECT status FROM go_agent_cover_drafts WHERE user_id=$1 UNION ALL SELECT status FROM go_agent_book_drafts WHERE user_id=$1) d WHERE ($2='' OR status=$2 OR ($2='history' AND status IN ('approved','applied','rejected','reverted')))`, u.ID, status).Scan(&total); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,kind FROM (SELECT id,status,updated_at,'playlist' kind FROM go_agent_drafts d WHERE user_id=$1 AND `+clause+` UNION ALL SELECT id,status,updated_at,'cover' kind FROM go_agent_cover_drafts WHERE user_id=$1 UNION ALL SELECT id,status,updated_at,'book' kind FROM go_agent_book_drafts WHERE user_id=$1) d WHERE ($2='' OR status=$2 OR ($2='history' AND status IN ('approved','applied','rejected','reverted'))) ORDER BY CASE WHEN status IN ('pending','approved') THEN 0 ELSE 1 END,updated_at DESC,id DESC LIMIT $3 OFFSET $4`, u.ID, status, limit, offset)
	if err != nil {
		return err
	}
	type draftRef struct{ id, kind string }
	refs := []draftRef{}
	for rows.Next() {
		var ref draftRef
		if err = rows.Scan(&ref.id, &ref.kind); err != nil {
			rows.Close()
			return err
		}
		refs = append(refs, ref)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	items := []json.RawMessage{}
	for _, ref := range refs {
		if ref.kind == "book" {
			var doc json.RawMessage
			doc, err = s.agentBookDraft(r.Context(), u, ref.id)
			if err == nil {
				items = append(items, doc)
			}
		} else if ref.kind == "playlist" {
			var doc json.RawMessage
			doc, err = s.agentDraft(r.Context(), u, ref.id)
			if err == nil {
				items = append(items, doc)
			}
		} else {
			var draft agentCoverDraft
			draft, err = s.agentCoverDraft(r.Context(), s.db, u, ref.id, false)
			if err == nil {
				var doc []byte
				doc, err = json.Marshal(coverDraftDoc(draft))
				items = append(items, doc)
			}
		}
		if err != nil {
			return err
		}
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func validateDraftInput(input *agentDraftInput) error {
	input.Title = strings.TrimSpace(input.Title)
	input.Payload.Name = strings.TrimSpace(input.Payload.Name)
	p := &input.Payload
	if input.Kind != "playlist" || input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || utf8.RuneCountInString(p.Name) > 100 || len(p.PlaylistID) > 128 {
		return failure(422, "agent_invalid_input")
	}
	if p.Operation != "" && p.Operation != "replace" && p.Operation != "patch" {
		return failure(422, "agent_invalid_input")
	}
	if p.PlaylistID != "" && (p.PlaylistVersion == nil || *p.PlaylistVersion < 1) {
		return failure(422, "playlist_version_required")
	}
	if p.Operation == "patch" {
		if p.TrackIDs != nil || p.PlaylistID == "" || (p.Name == "" && len(p.AddTrackIDs) == 0 && len(p.RemoveTrackIDs) == 0) {
			return failure(422, "agent_invalid_input")
		}
	} else if p.Name == "" || p.TrackIDs == nil || p.AddTrackIDs != nil || p.RemoveTrackIDs != nil {
		return failure(422, "agent_invalid_input")
	}
	if len(p.TrackIDs) > 5000 || len(p.AddTrackIDs) > 5000 || len(p.RemoveTrackIDs) > 5000 {
		return failure(422, "agent_invalid_input")
	}
	seen := map[string]bool{}
	for _, ids := range [][]string{p.TrackIDs, p.AddTrackIDs, p.RemoveTrackIDs} {
		for _, id := range ids {
			if id == "" || len(id) > 128 || seen[id] {
				return failure(422, "agent_invalid_input")
			}
			seen[id] = true
		}
	}

	if err := validateDraftEvidence(input.Evidence); err != nil {
		return err
	}
	if input.Evidence == nil {
		input.Evidence = []agentEvidence{}
	}
	return nil
}
func validateDraftEvidence(evidence []agentEvidence) error {
	if len(evidence) > 20 {
		return failure(422, "agent_invalid_input")
	}
	for _, e := range evidence {
		if strings.TrimSpace(e.Source) == "" || strings.TrimSpace(e.Summary) == "" || len(e.Source) > 200 || len(e.Summary) > 2000 {
			return failure(422, "agent_invalid_input")
		}
		if strings.TrimSpace(e.URL) != "" {
			parsed, err := url.Parse(e.URL)
			if err != nil || parsed.Scheme != "https" || parsed.Hostname() == "" || parsed.User != nil {
				return failure(422, "agent_invalid_input")
			}
		}
	}
	return nil
}
func visibleDraftTracks(ctx context.Context, db queryable, u user, ids []string, libraries ...string) error {
	library := ""
	if len(libraries) > 0 {
		library = libraries[0]
	}
	var count int
	err := db.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`) SELECT count(*) FROM visible WHERE id=ANY($4::text[]) AND metadata->>'status'='available'`, u.ID, u.Profile, library, ids).Scan(&count)
	if err != nil {
		return err
	}
	if count != len(ids) {
		return failure(404, "track_not_found")
	}
	return nil
}
func (s *server) agentCreateDraft(ctx context.Context, u user, input agentDraftInput, observed map[string]bool) (json.RawMessage, string, error) {
	if err := validateDraftInput(&input); err != nil {
		return nil, "", err
	}
	if observed != nil {
		for _, id := range append(append([]string{}, input.Payload.TrackIDs...), input.Payload.AddTrackIDs...) {
			if !observed[id] {
				return nil, "", failure(422, "agent_track_not_observed")
			}
		}
	}
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	payload, err := json.Marshal(input.Payload)
	if err != nil {
		return nil, "", err
	}
	evidence, err := json.Marshal(input.Evidence)
	if err != nil {
		return nil, "", err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(ctx)
	before, err := agentPlaylistBefore(ctx, tx, u, input.Payload, input.LibraryID)
	if err != nil {
		return nil, "", err
	}
	beforeRaw, err := json.Marshal(before)
	if err != nil {
		return nil, "", err
	}
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,title,payload,evidence,before_values) VALUES($1,$2,$3,$4,$5,$6)`, id, u.ID, input.Title, payload, evidence, beforeRaw)
	if err != nil {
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
func (s *server) agentCreateDraftHTTP(w http.ResponseWriter, r *http.Request, u user) error {
	var raw json.RawMessage
	if err := readJSON(w, r, &raw); err != nil {
		return err
	}
	var kind struct {
		Kind string `json:"kind"`
	}
	if err := json.Unmarshal(raw, &kind); err != nil {
		return failure(422, "agent_invalid_input")
	}
	if kind.Kind == albumDraftKind {
		doc, err := s.createAlbumDraft(r, u, raw, false)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == reviewKindPodcastTranscript {
		doc, err := s.createPodcastReview(r, u, raw, false)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == reviewKindLyricsRevision {
		doc, err := s.createLyricRevision(r, u, raw, false)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == "book_curation" || kind.Kind == "book_curation_batch" || kind.Kind == "book_rule" {
		doc, _, err := s.agentCreateBookDraft(r, u, raw)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == "intake" {
		doc, _, err := s.agentCreateIntakeDraft(r, u, raw)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == "metadata" || kind.Kind == "metadata_batch" {
		doc, _, err := s.agentCreateMetadataDraft(r, u, raw)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == "cover" {
		doc, err := agentCallHandler(r, u, s.agentPrepareCoverDraft, "/api/v1/agent/metadata-review/cover", string(raw), nil, nil)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == "lyrics_batch" {
		doc, _, err := s.agentCreateLyricBatch(r, u, raw)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	if kind.Kind == "lyrics" {
		doc, _, err := s.agentCreateLyricDraft(r, u, raw)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc)
		return nil
	}
	var input agentDraftInput
	if err := decodeScopedArgs(raw, &input); err != nil {
		return err
	}
	doc, _, err := s.agentCreateDraft(r.Context(), u, input, nil)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentPatchDraft(w http.ResponseWriter, r *http.Request, u user) error {
	isBook, err := s.agentHasBookDraft(r, u)
	if err != nil {
		return err
	}
	if isBook {
		return s.agentBookPatchDraft(w, r, u)
	}
	var isCover bool
	if err = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2)`, r.PathValue("draft"), u.ID).Scan(&isCover); err != nil {
		return err
	}
	if isCover {
		return s.agentPatchCoverDraft(w, r, u)
	}
	var draftKind string
	err = s.db.QueryRow(r.Context(), `SELECT kind FROM go_agent_drafts WHERE id=$1 AND user_id=$2`, r.PathValue("draft"), u.ID).Scan(&draftKind)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if draftKind == reviewKindLyricsRevision || draftKind == reviewKindPodcastTranscript {
		return failure(422, "draft_not_editable")
	}
	if draftKind != "playlist" {
		return s.agentPatchGeneralDraft(w, r, u)
	}

	var body struct {
		Version  int                   `json:"version"`
		Title    *string               `json:"title"`
		Payload  *agentPlaylistPayload `json:"payload"`
		Evidence *[]agentEvidence      `json:"evidence"`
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
	var input agentDraftInput
	var payload, evidence []byte
	var status string
	var version int
	err = tx.QueryRow(ctx, `SELECT title,payload,evidence,status,version FROM go_agent_drafts WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("draft"), u.ID).Scan(&input.Title, &payload, &evidence, &status, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if version != body.Version || status == "applied" || status == "reverted" {
		return failure(409, "draft_version_conflict")
	}
	input.Kind = "playlist"
	if err = json.Unmarshal(payload, &input.Payload); err != nil {
		return err
	}
	if err = json.Unmarshal(evidence, &input.Evidence); err != nil {
		return err
	}
	if body.Title != nil {
		input.Title = *body.Title
	}
	if body.Payload != nil {
		input.Payload = *body.Payload
	}
	if body.Evidence != nil {
		input.Evidence = *body.Evidence
	}
	if err = validateDraftInput(&input); err != nil {
		return err
	}
	before, err := agentPlaylistBefore(ctx, tx, u, input.Payload)
	if err != nil {
		return err
	}
	beforeRaw, _ := json.Marshal(before)
	payload, _ = json.Marshal(input.Payload)
	evidence, _ = json.Marshal(input.Evidence)
	_, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET title=$1,payload=$2,evidence=$3,before_values=$5,version=version+1,status='pending',approved_version=NULL,updated_at=now() WHERE id=$4`, input.Title, payload, evidence, r.PathValue("draft"), beforeRaw)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}
func (s *server) agentRejectDraft(w http.ResponseWriter, r *http.Request, u user) error {
	isBook, bookErr := s.agentHasBookDraft(r, u)
	if bookErr != nil {
		return bookErr
	}
	if isBook {
		return s.agentBookRejectDraft(w, r, u)
	}
	var isCover bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2)`, r.PathValue("draft"), u.ID).Scan(&isCover); err != nil {
		return err
	}
	if isCover {
		return s.agentRejectCoverDraft(w, r, u)
	}
	var body struct {
		Version       int     `json:"version"`
		PreviewDigest *string `json:"preview_digest"`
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
	id := r.PathValue("draft")
	var version int
	var status string
	err = tx.QueryRow(ctx, `SELECT version,status FROM go_agent_drafts d WHERE id=$1 AND user_id=$2 AND `+visibleRevision+` FOR UPDATE`, id, u.ID).Scan(&version, &status)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if version != body.Version || (status != "pending" && status != "approved") {
		return failure(409, "draft_version_conflict")
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET status='rejected',approved_version=NULL,updated_at=now() WHERE id=$1`, id); err != nil {
		return err
	}
	if err = agentSettleDraftNotification(ctx, tx, u.ID, id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}

func validDraftKey(key string) bool {
	if len(key) < 8 || len(key) > 128 {
		return false
	}
	for _, ch := range key {
		if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || strings.ContainsRune("_.:-", ch)) {
			return false
		}
	}
	return true
}

func (s *server) agentAcceptDraft(w http.ResponseWriter, r *http.Request, u user) error {
	isBook, bookErr := s.agentHasBookDraft(r, u)
	if bookErr != nil {
		return bookErr
	}
	if isBook {
		if strings.HasSuffix(r.URL.Path, "/apply") {
			var status string
			if err := s.db.QueryRow(r.Context(), `SELECT status FROM go_agent_book_drafts WHERE id=$1 AND user_id=$2`, r.PathValue("draft"), u.ID).Scan(&status); err != nil {
				return err
			}
			if status != "approved" && status != "applied" {
				return failure(409, "draft_approval_required")
			}
		}
		return s.agentBookAcceptDraft(w, r, u)
	}
	var coverExists bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2)`, r.PathValue("draft"), u.ID).Scan(&coverExists); err != nil {
		return err
	}
	if coverExists {
		return s.agentAcceptCoverDraft(w, r, u)
	}
	var body struct {
		Version        int     `json:"version"`
		IdempotencyKey string  `json:"idempotency_key"`
		PreviewDigest  *string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || !validDraftKey(body.IdempotencyKey) {
		return failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var status, title, kind string
	var version int
	var payload, beforeRaw []byte
	var key, previewDigest *string
	err = tx.QueryRow(ctx, `SELECT status,version,payload,idempotency_key,title,kind,before_values,preview_digest FROM go_agent_drafts WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("draft"), u.ID).Scan(&status, &version, &payload, &key, &title, &kind, &beforeRaw, &previewDigest)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if kind == reviewKindLyricsRevision && (r.Header.Get("Authorization") != "" || strings.HasSuffix(r.URL.Path, "/apply")) {
		return failure(403, "draft_session_required")
	}
	if status == "applied" && key != nil && *key == body.IdempotencyKey {
		if err = tx.Rollback(ctx); err != nil {
			return err
		}
		return s.agentGetDraft(w, r, u)
	}
	if status == "reverted" {
		return failure(409, "draft_already_reverted")
	}
	if version != body.Version {
		return failure(409, "draft_version_conflict")
	}
	automatic := r.Context().Value(agentAutomaticContext{}) != nil
	if strings.HasSuffix(r.URL.Path, "/apply") && status != "approved" {
		if status != "pending" {
			return failure(409, "draft_approval_required")
		}
		automatic = true
	} else if status != "pending" && status != "approved" {
		return failure(409, "draft_version_conflict")
	}
	if (kind == albumDraftKind || kind == "metadata_batch" || kind == "lyrics_batch" || kind == reviewKindLyricsRevision || kind == reviewKindPodcastTranscript) && (body.PreviewDigest == nil || previewDigest == nil || *body.PreviewDigest != *previewDigest) {
		return failure(409, "draft_preview_required")
	}
	applicationMode := "manual"
	var policyVersion int
	if automatic {
		if kind == "lyrics_batch" || kind == reviewKindLyricsRevision {
			return failure(409, "draft_approval_required")
		}
		policy, policyErr := agentApplicationPolicyFor(ctx, tx, u, true)
		if policyErr != nil {
			return policyErr
		}
		if policy.Mode != "automatic" || !containsAgentScope(policy.Kinds, kind) {
			return failure(409, "draft_approval_required")
		}
		if err = s.agentRequireScope(r, u, "drafts:apply"); err != nil {
			return err
		}
		applicationMode, policyVersion = "automatic", policy.Version
	}
	var objectID string
	var objectIDs []string
	var revertData []byte
	var revision lyricRevision
	var review podcastReview
	var albumChange albumDraftChange
	if kind == reviewKindPodcastTranscript {
		if err := s.agentRequireScope(r, u, "library:manage"); err != nil {
			return err
		}
		if err = json.Unmarshal(payload, &review); err != nil {
			return err
		}
		objectID = review.Episode
		revertData, err = review.apply(ctx, tx)
	} else if kind == reviewKindLyricsRevision {
		if err = json.Unmarshal(payload, &revision); err != nil {
			return err
		}
		objectID = revision.Track
		var current int
		if err = tx.QueryRow(ctx, "SELECT lyrics_version FROM tracks WHERE id=$1 FOR UPDATE", objectID).Scan(&current); err != nil {
			return err
		}
		request := r.Clone(ctx)
		request.SetPathValue("track", objectID)
		t, doc, readErr := s.alignmentState(request, u, tx)
		if readErr != nil {
			return readErr
		}
		proposed, _, reviewErr := revision.revise(doc, t)
		if reviewErr != nil {
			return reviewErr
		}
		snap := proposed.Snapshot
		preview := lyricPreview{Revision: &revisionReference{ID: r.PathValue("draft")}, Bundle: snap.Effective, Text: strings.Join(append(snap.Headers, musicLyricsText(snap.Effective)), "\n")}
		revertData, err = s.saveReviewedLyrics(request, tx, u, t, doc, preview, "agent_draft", r.PathValue("draft"))
	} else if kind == "lyrics" {
		objectID, revertData, err = s.agentApplyLyricDraft(ctx, tx, r, u, payload, beforeRaw)
	} else if kind == "intake" {
		var intake agentIntakePayload
		if err = decodeScopedArgs(payload, &intake); err != nil {
			return err
		}
		var before struct {
			LibraryID string `json:"library_id"`
		}
		if err = json.Unmarshal(beforeRaw, &before); err != nil {
			return err
		}
		_, err = s.approveMusicIntakeTx(ctx, tx, agentToolLibrary(r, before.LibraryID), u, intake.ItemID, before.LibraryID, intake.Version, intake.Overrides)
		objectID = intake.ItemID
	} else if kind == "lyrics_batch" {
		objectIDs, revertData, err = s.agentApplyLyricBatch(ctx, tx, r, u, payload, beforeRaw)
		if err == nil {
			objectID = objectIDs[0]
		}
	} else if kind == albumDraftKind {
		if err = json.Unmarshal(payload, &albumChange); err != nil {
			return err
		}
		objectID = albumChange.Album
		before, readErr := currentDraftAlbum(ctx, tx, u, selectedLibrary(r), objectID)
		if readErr != nil {
			return readErr
		}
		digest, checkErr := albumDraftPreview(before, albumChange)
		if checkErr != nil {
			return checkErr
		}
		if digest != *previewDigest {
			return failure(409, "draft_preview_required")
		}
		if err = saveAlbumDescription(ctx, tx, before.Library, objectID, albumChange.Description, &albumChange.Version, u.ID, "agent_draft", r.PathValue("draft")); err != nil {
			return err
		}
		objectIDs = before.Tracks
		revertData, err = json.Marshal(albumDraftUndo{kind, before.Library, before.albumDraftChange, objectIDs})
	} else if kind == "metadata" || kind == "metadata_batch" {
		objectIDs, revertData, err = s.agentApplyMetadataDraft(ctx, tx, r, u, kind, payload, beforeRaw)
		if err == nil {
			objectID = objectIDs[0]
		}
	} else if kind == "playlist" {
		var playlist agentPlaylistPayload
		if err = json.Unmarshal(payload, &playlist); err != nil {
			return err
		}
		var snapshot object
		objectID, snapshot, err = agentApplyPlaylist(ctx, tx, u, playlist)
		if err == nil {
			revertData, err = json.Marshal(snapshot)
		}
	} else {
		return failure(422, "agent_invalid_input")
	}
	if err != nil {
		return err
	}

	resultFields := object{"application_mode": applicationMode}
	if kind == reviewKindPodcastTranscript {
		resultFields["episode_id"], resultFields["transcript_version"], resultFields["review_scope"] = objectID, review.Version+1, review.Scope
		resultFields["alias_count"], resultFields["patch_count"] = len(review.Aliases), len(review.Patches)
	} else if kind == reviewKindLyricsRevision {
		resultFields["track_id"], resultFields["version"], resultFields["patch_count"] = objectID, revision.Version+1, len(revision.Patches)
	} else if kind == "intake" {
		resultFields["item_id"] = objectID
	} else if kind == albumDraftKind {
		resultFields["album_id"], resultFields["metadata_version"] = objectID, albumChange.Version+1
	} else if kind == "lyrics" || kind == "metadata" {
		resultFields["track_id"] = objectID
	} else if kind == "metadata_batch" || kind == "lyrics_batch" {
		resultFields["track_ids"] = objectIDs
	} else {
		resultFields["playlist_id"] = objectID
	}
	if applicationMode == "automatic" {
		resultFields["policy_version"] = policyVersion
	}
	result, _ := json.Marshal(resultFields)
	_, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET status='applied',approved_version=version,result=$1,idempotency_key=$2,revert_values=$4,updated_at=now() WHERE id=$3`, result, body.IdempotencyKey, r.PathValue("draft"), revertData)
	if err != nil {
		var pgErr *pgconn.PgError
		if errors.As(err, &pgErr) && pgErr.Code == "23505" {
			return failure(409, "agent_idempotency_conflict")
		}
		return err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'apply',$3)`, u.ID, r.PathValue("draft"), objectID); err != nil {
		return err
	}
	draftID := r.PathValue("draft")
	if err = agentSettleDraftNotification(ctx, tx, u.ID, draftID); err != nil {
		return err
	}
	if err = agentNotify(ctx, tx, u.ID, "draft.applied", "草案已应用", title, &draftID, !automatic && r.Header.Get("Authorization") == ""); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if kind == "lyrics" || kind == reviewKindLyricsRevision {
		s.refreshMusicPortable(ctx, objectID)
	}
	if kind == albumDraftKind || kind == "metadata" || kind == "metadata_batch" || kind == "lyrics_batch" {
		s.refreshMusicPortable(ctx, objectIDs...)
	}
	return s.agentGetDraft(w, r, u)
}
