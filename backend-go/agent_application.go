package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

type agentApplicationPolicy struct {
	Mode    string   `json:"mode"`
	Kinds   []string `json:"kinds"`
	Version int      `json:"version"`
	Allowed []string `json:"allowed_kinds"`
}
type agentAutomaticContext struct{}

func agentAllowedApplicationKinds(u user) []string {
	kinds := []string{"playlist"}
	if u.editsMusic {
		kinds = append(kinds, albumDraftKind, "metadata", "metadata_batch", "cover", "lyrics")
	} else if u.editsBooks || u.editsPodcasts {
		kinds = append(kinds, "cover")
	}
	if u.managesMusic {
		kinds = append(kinds, "intake")
	}
	if u.editsBooks {
		kinds = append(kinds, "book_curation", reviewKindBookTranscript)
	}
	if u.editsPodcasts {
		kinds = append(kinds, reviewKindPodcastTranscript)
	}
	return kinds
}
func agentApplicationPolicyFor(ctx context.Context, db queryable, u user, lock bool) (agentApplicationPolicy, error) {
	allowed := agentAllowedApplicationKinds(u)
	result := agentApplicationPolicy{Mode: "manual", Kinds: append([]string{}, allowed...), Version: 1, Allowed: allowed}
	query := `SELECT mode,kinds,version FROM go_agent_application_policies WHERE user_id=$1`
	if lock {
		query += ` FOR UPDATE`
	}
	err := db.QueryRow(ctx, query, u.ID).Scan(&result.Mode, &result.Kinds, &result.Version)
	if errors.Is(err, pgx.ErrNoRows) {
		return result, nil
	}
	if err != nil {
		return result, err
	}
	filtered := []string{}
	for _, kind := range result.Kinds {
		if containsAgentScope(allowed, kind) {
			filtered = append(filtered, kind)
		}
	}
	result.Kinds = filtered
	return result, nil
}
func (s *server) agentGetApplicationPolicy(w http.ResponseWriter, r *http.Request, u user) error {
	policy, err := agentApplicationPolicyFor(r.Context(), s.db, u, false)
	if err != nil {
		return err
	}
	writeJSON(w, 200, policy)
	return nil
}
func (s *server) agentPutApplicationPolicy(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Mode    string   `json:"mode"`
		Kinds   []string `json:"kinds"`
		Version int      `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if (body.Mode != "manual" && body.Mode != "automatic") || body.Kinds == nil || body.Version < 1 {
		return failure(422, "agent_invalid_input")
	}
	allowed := agentAllowedApplicationKinds(u)
	seen := map[string]bool{}
	for _, kind := range body.Kinds {
		if !containsAgentScope(allowed, kind) {
			return failure(403, "admin_required")
		}
		if seen[kind] {
			return failure(422, "agent_invalid_input")
		}
		seen[kind] = true
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	// A row exists before locking so first updates use the same version check as later ones.
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_application_policies(user_id,mode,kinds,version) VALUES($1,'manual',$2,1) ON CONFLICT(user_id) DO NOTHING`, u.ID, allowed)
	if err != nil {
		return err
	}
	current, err := agentApplicationPolicyFor(ctx, tx, u, true)
	if err != nil {
		return err
	}
	if current.Version != body.Version {
		return failure(409, "application_policy_version_conflict")
	}
	_, err = tx.Exec(ctx, `UPDATE go_agent_application_policies SET mode=$2,kinds=$3,version=version+1 WHERE user_id=$1`, u.ID, body.Mode, body.Kinds)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, agentApplicationPolicy{Mode: body.Mode, Kinds: body.Kinds, Version: body.Version + 1, Allowed: allowed})
	return nil
}
func (s *server) agentMaybeAutoApply(r *http.Request, u user, id, kind string, document any) (any, error) {
	policy, err := agentApplicationPolicyFor(r.Context(), s.db, u, false)
	if err != nil {
		return nil, err
	}
	if policy.Mode != "automatic" || !containsAgentScope(policy.Kinds, kind) {
		return document, nil
	}
	if err = s.agentRequireScope(r, u, "drafts:apply"); err != nil {
		var denied apiError
		if errors.As(err, &denied) && denied.status == http.StatusForbidden {
			return document, nil
		}
		return nil, err
	}
	clone := r.Clone(context.WithValue(r.Context(), agentAutomaticContext{}, true))
	arguments := object{"version": 1, "idempotency_key": "auto:" + id + ":1"}
	if kind == albumDraftKind || kind == "metadata_batch" || kind == "cover" || kind == reviewKindPodcastTranscript || kind == reviewKindBookTranscript {
		var draft struct {
			PreviewDigest string `json:"preview_digest"`
		}
		data, _ := json.Marshal(document)
		if err := json.Unmarshal(data, &draft); err != nil {
			return nil, err
		}
		arguments["preview_digest"] = draft.PreviewDigest
	}
	body, _ := json.Marshal(arguments)
	result, err := agentCallHandler(clone, u, s.agentAcceptDraft, "/api/v1/agent/drafts/"+id+"/accept", string(body), map[string]string{"draft": id}, nil)
	if err == nil {
		return result, nil
	}
	var problem apiError
	if !errors.As(err, &problem) {
		return nil, err
	}
	if kind == "cover" {
		data, _ := json.Marshal(object{"automatic_error": problem.code})
		if _, updateErr := s.db.Exec(r.Context(), `UPDATE go_agent_cover_drafts SET result=$3,updated_at=now() WHERE id=$1 AND user_id=$2 AND status='pending'`, id, u.ID, data); updateErr != nil {
			return nil, updateErr
		}
		draft, readErr := s.agentCoverDraft(r.Context(), s.db, u, id, false)
		if readErr != nil {
			return nil, readErr
		}
		return coverDraftDoc(draft), nil
	}
	data, _ := json.Marshal(object{"automatic_error": problem.code})
	if _, updateErr := s.db.Exec(r.Context(), `UPDATE go_agent_drafts SET result=$3,updated_at=now() WHERE id=$1 AND user_id=$2 AND status='pending'`, id, u.ID, data); updateErr != nil {
		return nil, updateErr
	}
	return s.agentDraft(r.Context(), u, id)
}
