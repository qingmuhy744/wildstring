package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
)

const agentBookDraftJSON = `jsonb_build_object('id',id,'can_apply',EXISTS(
 SELECT FROM book_library_grants g WHERE g.user_id=$1 AND g.library_id=before_values->>'library_id'
 AND (g.role='manager' OR (g.role='editor' AND kind<>'book_rule'))),'kind',kind,'title',title,'payload',payload,'before',before_values,'evidence',evidence,'status',status,'version',version,'approved_version',approved_version,'preview_digest',preview_digest,'result',result,'reverted_at',reverted_at,'revertible',(status='applied' AND revert_values IS NOT NULL),'created_at',created_at,'updated_at',updated_at,'trace_id',id)`

// A cross-library draft contains one indivisible preview. Check every target
// before returning its contents, counting it on a page or changing its state.
const visibleBookDraft = `user_id=$1 AND NOT EXISTS (
 SELECT FROM jsonb_array_elements(coalesce(before_values->'items',jsonb_build_array(before_values))) target
 WHERE NOT EXISTS (SELECT FROM book_libraries l WHERE l.id=target->>'library_id' AND ` + visibleBookLibrary + `
    AND (target->>'book_id' IS NULL OR EXISTS (SELECT FROM books b WHERE b.library_id=l.id AND b.id=target->>'book_id' AND b.trashed_at IS NULL)))
)`

func (s *server) agentBookDraft(ctx context.Context, u user, id string) (json.RawMessage, error) {
	var doc json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT `+agentBookDraftJSON+` FROM go_agent_book_drafts WHERE id=$3 AND `+visibleBookDraft, u.ID, u.Profile, id).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "draft_not_found")
	}
	return doc, err
}
func (s *server) agentBookGetDraft(w http.ResponseWriter, r *http.Request, u user) error {
	doc, err := s.agentBookDraft(r.Context(), u, r.PathValue("draft"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentBookState(r *http.Request, u user, id string) (object, string, error) {
	copyReq := r.Clone(r.Context())
	copyReq.SetPathValue("book", id)
	_, title, _, _, _, _, err := s.bookRecord(copyReq, u)
	if err != nil {
		return nil, "", err
	}
	var library string
	var authors []string
	var extra object
	var version int
	if err = s.db.QueryRow(r.Context(), `SELECT library_id,authors,extra_metadata,metadata_version FROM books WHERE id=$1`, id).Scan(&library, &authors, &extra, &version); err != nil {
		return nil, "", err
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return nil, "", err
	}
	chapters := []object{}
	for _, f := range bookAudioChapters(files) {
		chapters = append(chapters, object{"chapter_index": f.Index, "title": f.Title, "section_title": f.Section, "hidden": f.Hidden})
	}
	state := object{"book_id": id, "library_id": library, "title": title, "authors": authors, "metadata": extra, "metadata_version": version, "chapters": chapters}
	var skipped []object
	if err = s.db.QueryRow(r.Context(), `SELECT COALESCE(jsonb_agg(jsonb_build_object('id',id,'book_id',book_id,'status',status,'size',source_size,'mtime',source_mtime_ns) ORDER BY id),'[]'::jsonb) FROM book_skipped_files WHERE library_id=$1 AND (book_id=$2 OR book_id IS NULL)`, library, id).Scan(&skipped); err != nil {
		return nil, "", err
	}
	data, _ := json.Marshal([]any{state, skipped})
	sum := sha256.Sum256(data)
	return state, hex.EncodeToString(sum[:]), nil
}

type agentBookDraftInput struct {
	Kind     string   `json:"kind"`
	Title    string   `json:"title"`
	Payload  object   `json:"payload"`
	Evidence []object `json:"evidence"`
}

func (s *server) agentCreateBookDraft(r *http.Request, u user, raw json.RawMessage) (json.RawMessage, string, error) {
	var input agentBookDraftInput
	if json.Unmarshal(raw, &input) != nil || strings.TrimSpace(input.Title) == "" {
		return nil, "", failure(422, "agent_invalid_input")
	}
	before, err := s.prepareAgentBookDraft(r, u, &input)
	if err != nil {
		return nil, "", err
	}
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	if input.Evidence == nil {
		input.Evidence = []object{}
	}
	var preview any
	if input.Kind == "book_rule" {
		preview = input.Payload["preview_digest"]
	}
	if input.Kind == "book_curation_batch" {
		encoded, _ := json.Marshal(input.Payload)
		sum := sha256.Sum256(encoded)
		preview = hex.EncodeToString(sum[:])
	}
	tx, err := s.beginEvents(r.Context())
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(r.Context())
	_, err = tx.Exec(r.Context(), `INSERT INTO go_agent_book_drafts(id,user_id,kind,title,payload,before_values,evidence,preview_digest) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`, id, u.ID, input.Kind, input.Title, input.Payload, before, input.Evidence, preview)
	if err != nil {
		return nil, "", err
	}
	if err = agentNotify(r.Context(), tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
		return nil, "", err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return nil, "", err
	}
	doc, err := s.agentBookDraft(r.Context(), u, id)
	return doc, id, err
}

func (s *server) prepareAgentBookDraft(r *http.Request, u user, input *agentBookDraftInput) (object, error) {
	before := object{}
	switch input.Kind {
	case "book_curation":
		var err error
		before, err = s.agentCheckBookCuration(r, u, input.Payload, false)
		if err != nil {
			return nil, err
		}
	case "book_curation_batch":
		items, ok := input.Payload["items"].([]any)
		if !ok || len(items) == 0 || len(items) > 50 {
			return nil, failure(422, "agent_invalid_input")
		}
		befores := []object{}
		seen := map[string]bool{}
		skips := map[string]bool{}
		var library string
		patternIndex := -1
		var patternAdditions []string
		for _, raw := range items {
			item, ok := raw.(map[string]any)
			if !ok {
				return nil, failure(422, "agent_invalid_input")
			}
			id, _ := item["book_id"].(string)
			if id == "" || seen[id] {
				return nil, failure(422, "agent_invalid_input")
			}
			seen[id] = true
			values, err := s.agentCheckBookCuration(r, u, item, true)
			if err != nil {
				return nil, err
			}
			if library != "" && values["library_id"] != library {
				return nil, failure(422, "library_required")
			}
			library = values["library_id"].(string)
			if skipped, ok := values["skipped_files"].([]object); ok {
				for _, entry := range skipped {
					key := entry["id"].(string)
					if skips[key] {
						return nil, failure(422, "agent_invalid_input")
					}
					skips[key] = true
				}
			}
			if _, ok := values["ignore_patterns"]; ok {
				if patternIndex < 0 {
					patternIndex = len(befores)
				} else {
					delete(values, "ignore_patterns")
					delete(values, "library_version")
				}
				for _, raw := range item["skipped_files"].([]any) {
					change := raw.(map[string]any)
					if p, ok := change["add_pattern"].(string); ok {
						patternAdditions = append(patternAdditions, p)
					}
				}
				delete(item, "combined_patterns")
			}
			befores = append(befores, values)
		}
		if patternIndex >= 0 {
			first := befores[patternIndex]
			old := first["ignore_patterns"].([]string)
			combined, e := canonicalBookPatterns(append(old, patternAdditions...))
			if e != nil {
				return nil, e
			}
			items[patternIndex].(map[string]any)["combined_patterns"] = combined
			rows, e := s.db.Query(r.Context(), `SELECT id,book_id,status,relative_path FROM book_skipped_files WHERE library_id=$1 AND status='pending'`, library)
			if e != nil {
				return nil, e
			}
			resolved, _ := first["skipped_files"].([]object)
			for rows.Next() {
				var id, status, path string
				var linked *string
				if e = rows.Scan(&id, &linked, &status, &path); e != nil {
					rows.Close()
					return nil, e
				}
				if !skips[id] && bookPatternMatches(path, combined) {
					resolved = append(resolved, object{"id": id, "book_id": linked, "status": status, "relative_path": path})
					skips[id] = true
				}
			}
			e = rows.Err()
			rows.Close()
			if e != nil {
				return nil, e
			}
			first["skipped_files"] = resolved
		}
		before = object{"items": befores, "library_id": library}
	case "book_rule":
		library, _ := input.Payload["library_id"].(string)
		if err := s.requireBookLibraryManager(r, u, library); err != nil {
			return nil, err
		}
		var current object
		var version int
		if err := s.db.QueryRow(r.Context(), `SELECT book_rules,version FROM book_libraries WHERE id=$1`, library).Scan(&current, &version); err != nil {
			return nil, err
		}
		data, _ := json.Marshal(input.Payload["proposed_rules"])
		var rules bookRules
		if json.Unmarshal(data, &rules) != nil {
			return nil, failure(422, "agent_invalid_input")
		}
		rules, err := canonicalBookRules(rules)
		if err != nil {
			return nil, err
		}
		input.Payload["proposed_rules"] = rules
		if input.Payload["book_ids"] == nil {
			input.Payload["book_ids"] = []string{}
		}
		before = object{"library_id": library, "rules": current, "version": version}
		apply, _ := input.Payload["apply_to_existing"].(bool)
		preview, e := bookRulesPreview(r.Context(), s.db, library, rules, apply)
		if e != nil {
			return nil, e
		}
		input.Payload["base_rules"] = current
		input.Payload["version"] = version
		input.Payload["preview"] = preview
		input.Payload["preview_digest"] = preview["preview_digest"]
		if apply {
			items := []object{}
			for _, change := range preview["changes"].([]object) {
				var extra object
				var v int
				if e = s.db.QueryRow(r.Context(), `SELECT extra_metadata,metadata_version FROM books WHERE id=$1`, change["book_id"]).Scan(&extra, &v); e != nil {
					return nil, e
				}
				items = append(items, object{"book_id": change["book_id"], "extra": extra, "version": v})
			}
			before["books"] = items
		}
	default:
		return nil, failure(422, "agent_invalid_input")
	}
	return before, nil
}

func (s *server) agentCheckBookCuration(r *http.Request, u user, payload object, batch bool) (object, error) {
	id, _ := payload["book_id"].(string)
	state, digest, err := s.agentBookState(r, u, id)
	if err != nil {
		return nil, err
	}
	if supplied, ok := payload["state_digest"].(string); ok && supplied != digest {
		return nil, failure(409, "book_curation_conflict")
	}
	payload["state_digest"] = digest
	before := state
	metadata, hasMeta := payload["metadata"].(map[string]any)
	chapters, _ := payload["chapters"].([]any)
	skipped, _ := payload["skipped_files"].([]any)
	if (!hasMeta || len(metadata) == 0) && len(chapters) == 0 && len(skipped) == 0 {
		return nil, failure(422, "agent_invalid_input")
	}
	if len(skipped) > 64 {
		return nil, failure(422, "agent_invalid_input")
	}
	if err = s.requireBookCuration(r, u, state["library_id"].(string), len(skipped) > 0); err != nil {
		return nil, err
	}
	if len(skipped) > 0 {
		library := state["library_id"].(string)
		var remote bool
		if err = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, library).Scan(&remote); err != nil {
			return nil, err
		}
		if remote {
			return nil, failure(409, "remote_storage_local_operation")
		}
		if metadata == nil {
			metadata = map[string]any{}
			payload["metadata"] = metadata
		}
		seenItems := map[string]bool{}
		resolved := []object{}
		patterns := []string{}
		for _, raw := range skipped {
			change, ok := raw.(map[string]any)
			if !ok {
				return nil, failure(422, "agent_invalid_input")
			}
			item, _ := change["item_id"].(string)
			action, _ := change["action"].(string)
			if item == "" || seenItems[item] || (action != "ignore" && action != "absorb_description") {
				return nil, failure(422, "agent_invalid_input")
			}
			seenItems[item] = true
			var linked *string
			var status, path, preview, clean string
			e := s.db.QueryRow(r.Context(), `SELECT book_id,status,relative_path,preview_text,cleaned_preview FROM book_skipped_files WHERE id=$1 AND library_id=$2 AND (book_id=$3 OR book_id IS NULL)`, item, library, id).Scan(&linked, &status, &path, &preview, &clean)
			if errors.Is(e, pgx.ErrNoRows) {
				return nil, failure(404, "book_skipped_file_not_found")
			}
			if e != nil {
				return nil, e
			}
			if status != "pending" {
				return nil, failure(409, "book_skipped_file_resolved")
			}
			resolved = append(resolved, object{"id": item, "book_id": linked, "status": status, "relative_path": path})
			if action == "absorb_description" {
				if _, ok := metadata["description"]; ok {
					return nil, failure(422, "agent_invalid_input")
				}
				description, _ := change["description"].(string)
				if description == "" {
					description = clean
					if description == "" {
						description = preview
					}
				}
				if strings.TrimSpace(description) == "" || len([]rune(description)) > 4096 || !portableValueSafe(description) {
					return nil, failure(422, "book_skipped_file_description_invalid")
				}
				metadata["description"] = description
				change["description"] = description
				if _, ok := change["add_pattern"]; ok {
					return nil, failure(422, "agent_invalid_input")
				}
			} else {
				if _, ok := change["description"]; ok {
					return nil, failure(422, "agent_invalid_input")
				}
				if pattern, ok := change["add_pattern"].(string); ok {
					p, e := canonicalBookPatterns([]string{pattern})
					if e != nil || !bookPatternMatches(path, p) {
						return nil, failure(422, "book_ignore_pattern_invalid")
					}
					patterns = append(patterns, p...)
				}
			}
		}
		if len(patterns) > 0 {
			var old []string
			var libVersion int
			if err = s.db.QueryRow(r.Context(), `SELECT ignore_patterns,version FROM book_libraries WHERE id=$1`, library).Scan(&old, &libVersion); err != nil {
				return nil, err
			}
			combined, e := canonicalBookPatterns(append(old, patterns...))
			if e != nil {
				return nil, e
			}
			before["ignore_patterns"] = old
			before["library_version"] = libVersion
			payload["combined_patterns"] = combined
			if !batch {
				rows, e := s.db.Query(r.Context(), `SELECT id,book_id,status,relative_path FROM book_skipped_files WHERE library_id=$1 AND status='pending'`, library)
				if e != nil {
					return nil, e
				}
				for rows.Next() {
					var item, status, path string
					var linked *string
					if e = rows.Scan(&item, &linked, &status, &path); e != nil {
						rows.Close()
						return nil, e
					}
					if !seenItems[item] && bookPatternMatches(path, combined) {
						resolved = append(resolved, object{"id": item, "book_id": linked, "status": status, "relative_path": path})
						seenItems[item] = true
					}
				}
				e = rows.Err()
				rows.Close()
				if e != nil {
					return nil, e
				}
			}
		}
		before["skipped_files"] = resolved
	}
	for key, value := range metadata {
		kind, ok := bookMetadataFields[key]
		if !ok || !portableValueSafe(value) {
			return nil, failure(422, "agent_invalid_input")
		}
		if value == nil {
			if key == "title" {
				return nil, failure(422, "agent_invalid_input")
			}
			continue
		}
		switch kind {
		case "text", "nullable":
			v, ok := value.(string)
			if !ok || len([]rune(v)) > 4096 || (key == "title" && strings.TrimSpace(v) == "") {
				return nil, failure(422, "agent_invalid_input")
			}
		case "list":
			v, ok := value.([]any)
			if !ok || len(v) > 64 {
				return nil, failure(422, "agent_invalid_input")
			}
			for _, x := range v {
				if _, ok := x.(string); !ok {
					return nil, failure(422, "agent_invalid_input")
				}
			}
		case "number", "year":
			v, ok := value.(float64)
			if !ok || v < 0 || v > 9999 || (kind == "year" && v != float64(int(v))) {
				return nil, failure(422, "agent_invalid_input")
			}
		}
	}
	if len(chapters) > 5000 {
		return nil, failure(422, "agent_invalid_input")
	}
	seen := map[int]bool{}
	current := state["chapters"].([]object)
	for _, v := range chapters {
		item, ok := v.(map[string]any)
		if !ok {
			return nil, failure(422, "agent_invalid_input")
		}
		index, ok := item["chapter_index"].(float64)
		n := int(index)
		if !ok || index != float64(n) || n < 0 || n >= len(current) || seen[n] {
			return nil, failure(422, "agent_invalid_input")
		}
		seen[n] = true
		for key, val := range item {
			switch key {
			case "chapter_index":
			case "title":
				v, ok := val.(string)
				if !ok || strings.TrimSpace(v) == "" || !portableValueSafe(v) {
					return nil, failure(422, "agent_invalid_input")
				}
			case "section_title":
				if val != nil {
					if _, ok := val.(string); !ok || !portableValueSafe(val) {
						return nil, failure(422, "agent_invalid_input")
					}
				}
			case "hidden":
				if _, ok := val.(bool); !ok {
					return nil, failure(422, "agent_invalid_input")
				}
			default:
				return nil, failure(422, "agent_invalid_input")
			}
		}
	}
	return before, nil
}

func (s *server) requireBookCuration(r *http.Request, u user, library string, manage bool) error {
	space, err := s.space(r.Context(), u, "book", library)
	if err != nil {
		return err
	}
	if !space.canEdit() || manage && space.Role != "manager" {
		return failure(403, "permission_denied")
	}
	return nil
}

// A saved review may outlive any one of its author's library roles.
func (s *server) checkBookReview(r *http.Request, u user, kind string, before object, action string) error {
	if kind == "book_rule" {
		return s.requireBookLibraryManager(r, u, before["library_id"].(string))
	}
	items, ok := before["items"].([]any)
	if !ok {
		items = []any{map[string]any(before)}
	}
	library := items[0].(map[string]any)["library_id"].(string)
	manage := false
	for _, raw := range items {
		item := raw.(map[string]any)
		if item["library_id"] != library {
			return failure(422, "library_required")
		}
		manage = manage || item["skipped_files"] != nil
	}
	return s.requireBookCuration(r, u, library, action != "reject" && manage)
}

func (s *server) agentBookApproveDraft(w http.ResponseWriter, r *http.Request, u user) error {
	return s.agentBookTransition(w, r, u, "approve")
}
func (s *server) agentBookRejectDraft(w http.ResponseWriter, r *http.Request, u user) error {
	return s.agentBookTransition(w, r, u, "reject")
}
func (s *server) agentBookTransition(w http.ResponseWriter, r *http.Request, u user, action string) error {
	var body struct {
		Version       int     `json:"version"`
		PreviewDigest *string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("draft")
	var kind string
	var digest *string
	var before object
	err := s.db.QueryRow(r.Context(), `SELECT kind,preview_digest,before_values FROM go_agent_book_drafts WHERE id=$3 AND `+visibleBookDraft, u.ID, u.Profile, id).Scan(&kind, &digest, &before)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if err = s.checkBookReview(r, u, kind, before, action); err != nil {
		return err
	}
	if action == "approve" && (kind == "book_curation_batch" || kind == "book_rule") && (body.PreviewDigest == nil || digest == nil || *body.PreviewDigest != *digest) {
		return failure(409, "draft_preview_required")
	}
	status := "approved"
	if action == "reject" {
		status = "rejected"
	}
	tx, err := s.beginEvents(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	result, err := tx.Exec(r.Context(), `UPDATE go_agent_book_drafts SET status=$4,approved_version=CASE WHEN $4='approved' THEN version ELSE NULL END,updated_at=now() WHERE id=$1 AND user_id=$2 AND version=$3 AND status IN ('pending','approved')`, id, u.ID, body.Version, status)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "draft_version_conflict")
	}
	if action == "reject" {
		if err = agentSettleDraftNotification(r.Context(), tx, u.ID, id); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	return s.agentBookGetDraft(w, r, u)
}
func (s *server) agentBookAcceptDraft(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version     int    `json:"version"`
		Idempotency string `json:"idempotency_key"`
		Preview     string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("draft")
	var kind, status string
	var payload, before object
	var version int
	var key, previewDigest *string
	tx, err := s.beginEvents(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	err = tx.QueryRow(r.Context(), `SELECT kind,status,payload,before_values,version,idempotency_key,preview_digest FROM go_agent_book_drafts WHERE id=$3 AND `+visibleBookDraft+` FOR UPDATE`, u.ID, u.Profile, id).Scan(&kind, &status, &payload, &before, &version, &key, &previewDigest)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if key != nil && *key == body.Idempotency && status == "applied" {
		return s.agentBookGetDraft(w, r, u)
	}
	if version != body.Version || (status != "approved" && status != "pending") {
		return failure(409, "draft_version_conflict")
	}
	if strings.HasSuffix(r.URL.Path, "/apply") && status != "approved" {
		return failure(409, "draft_approval_required")
	}
	if len(body.Idempotency) < 8 || len(body.Idempotency) > 128 {
		return failure(422, "agent_invalid_input")
	}
	for _, ch := range body.Idempotency {
		if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || strings.ContainsRune("_.:-", ch)) {
			return failure(422, "agent_invalid_input")
		}
	}
	if (kind == "book_curation_batch" || kind == "book_rule") && (previewDigest == nil || body.Preview != *previewDigest) {
		return failure(409, "draft_preview_required")
	}

	if err = s.checkBookReview(r, u, kind, before, "accept"); err != nil {
		return err
	}
	result := object{"applied": true}
	if kind == "book_rule" {
		library := payload["library_id"].(string)
		expected := int(before["version"].(float64))
		apply, _ := payload["apply_to_existing"].(bool)
		data, _ := json.Marshal(payload["proposed_rules"])
		var rules bookRules
		if json.Unmarshal(data, &rules) != nil {
			return failure(422, "agent_invalid_input")
		}
		preview, e := bookRulesPreview(r.Context(), tx, library, rules, apply)
		if e != nil {
			return e
		}
		if preview["preview_digest"] != payload["preview_digest"] {
			return failure(409, "book_rule_preview_stale")
		}
		if apply {
			for _, change := range preview["changes"].([]object) {
				if _, e = tx.Exec(r.Context(), `UPDATE books SET extra_metadata=extra_metadata||$2::jsonb,metadata_version=metadata_version+1 WHERE id=$1`, change["book_id"], change["after"]); e != nil {
					return e
				}
			}
		}
		res, e := tx.Exec(r.Context(), `UPDATE book_libraries SET book_rules=$2,version=version+1,rules_updated_at=extract(epoch from now()) WHERE id=$1 AND version=$3`, library, payload["proposed_rules"], expected)
		if e != nil {
			return e
		}
		if res.RowsAffected() != 1 {
			return failure(409, "book_rule_preview_stale")
		}
		result["after_version"] = expected + 1
	} else if kind == "book_curation" {
		if err = s.agentApplyBookCuration(r, u, tx, payload, before, result); err != nil {
			return err
		}
		result["book_ids"] = []string{payload["book_id"].(string)}
		result["library_ids"] = []string{before["library_id"].(string)}
		if _, err = tx.Exec(r.Context(), `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'apply',$3)`, u.ID, id, payload["book_id"]); err != nil {
			return err
		}
	} else {
		items := payload["items"].([]any)
		befores := before["items"].([]any)
		results := []object{}
		for i, raw := range items {
			item := raw.(map[string]any)
			prior := befores[i].(map[string]any)
			resultItem := object{"book_id": item["book_id"]}
			if err = s.agentApplyBookCuration(r, u, tx, item, prior, resultItem); err != nil {
				return err
			}
			results = append(results, resultItem)
		}
		result["items"] = results
		bookIDs := []string{}
		for _, raw := range befores {
			item := raw.(map[string]any)
			book := item["book_id"].(string)
			bookIDs = append(bookIDs, book)
			if _, err = tx.Exec(r.Context(), `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'apply',$3)`, u.ID, id, book); err != nil {
				return err
			}
		}
		result["book_ids"] = bookIDs
		result["library_ids"] = []string{befores[0].(map[string]any)["library_id"].(string)}

	}
	if bookIDs, ok := result["book_ids"].([]string); ok {
		rows, e := tx.Query(r.Context(), `UPDATE go_agent_book_drafts SET status='rejected',result=jsonb_build_object('reason','book_state_changed','superseded_by',$2::text),updated_at=now() WHERE user_id=$1 AND id<>$2 AND status IN ('pending','approved') AND ((kind='book_curation' AND payload->>'book_id'=ANY($3::text[])) OR (kind='book_curation_batch' AND EXISTS(SELECT 1 FROM jsonb_array_elements(payload->'items') v WHERE v->>'book_id'=ANY($3::text[])))) RETURNING id`, u.ID, id, bookIDs)
		if e != nil {
			return e
		}
		stale := []string{}
		for rows.Next() {
			var staleID string
			if e = rows.Scan(&staleID); e != nil {
				rows.Close()
				return e
			}
			stale = append(stale, staleID)
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return e
		}
		for _, staleID := range stale {
			if e = agentSettleDraftNotification(r.Context(), tx, u.ID, staleID); e != nil {
				return e
			}
		}
		if len(stale) > 0 {
			result["superseded_draft_ids"] = stale
		}
	}
	if err = agentSettleDraftNotification(r.Context(), tx, u.ID, id); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE go_agent_book_drafts SET status='applied',result=$3,revert_values=before_values,idempotency_key=NULLIF($4,''),updated_at=now() WHERE id=$1 AND user_id=$2 AND version=$5 AND status IN ('pending','approved')`, id, u.ID, result, body.Idempotency, version); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	if ids, ok := result["book_ids"].([]string); ok {
		for _, book := range ids {
			s.exportChangedBook(r, book)
		}
	}
	if kind == "book_rule" {
		s.exportRuleBooks(r, before)
	}
	return s.agentBookGetDraft(w, r, u)
}

func (s *server) agentApplyBookCuration(r *http.Request, u user, tx pgx.Tx, payload, before, result object) error {
	book := payload["book_id"].(string)
	_, digest, e := s.agentBookState(r, u, book)
	if e != nil {
		return e
	}
	if digest != payload["state_digest"] {
		return failure(409, "book_curation_conflict")
	}
	var title string
	var authors []string
	var extra object
	var v int
	if e = tx.QueryRow(r.Context(), `SELECT title,authors,extra_metadata,metadata_version FROM books WHERE id=$1 FOR UPDATE`, book).Scan(&title, &authors, &extra, &v); e != nil {
		return e
	}
	if v != int(before["metadata_version"].(float64)) {
		return failure(409, "book_curation_conflict")
	}
	metadata, _ := payload["metadata"].(map[string]any)
	locks := map[string]bool{}
	if prior, ok := extra["locked_fields"].([]any); ok {
		for _, item := range prior {
			if k, ok := item.(string); ok {
				locks[k] = true
			}
		}
	}
	overrides, _ := extra["overrides"].(map[string]any)
	if overrides == nil {
		overrides = map[string]any{}
	}
	for k, value := range metadata {
		locks[k] = true
		overrides[k] = value
		switch k {
		case "title":
			title = value.(string)
		case "authors":
			authors = []string{}
			if list, ok := value.([]any); ok {
				for _, x := range list {
					authors = append(authors, x.(string))
				}
			}
		default:
			extra[k] = value
		}
	}
	names := []string{}
	for k := range locks {
		names = append(names, k)
	}
	sort.Strings(names)
	extra["locked_fields"] = names
	extra["overrides"] = overrides
	if _, e = tx.Exec(r.Context(), `UPDATE books SET title=$2,authors=$3,extra_metadata=$4,metadata_version=metadata_version+1 WHERE id=$1`, book, title, authors, extra); e != nil {
		return e
	}
	files, e := readBookAudioFiles(r.Context(), tx, book)
	if e != nil {
		return e
	}
	bookChapters := bookAudioChapters(files)
	changedFiles := map[int]bool{}
	if chapters, ok := payload["chapters"].([]any); ok {
		for _, raw := range chapters {
			change := raw.(map[string]any)
			index := int(change["chapter_index"].(float64))
			if index < 0 || index >= len(bookChapters) {
				return failure(409, "book_curation_conflict")
			}
			chapter := bookChapters[index]
			if chapter.PartIndex >= 0 {
				part := &files[chapter.FileIndex].Parts[chapter.PartIndex]
				if v, ok := change["title"].(string); ok {
					part.Title = v
				}
				if v, ok := change["section_title"]; ok {
					if v == nil {
						part.Section = nil
					} else {
						x := v.(string)
						part.Section = &x
					}
				}
				if v, ok := change["hidden"].(bool); ok {
					part.Hidden = v
				}
				changedFiles[chapter.FileIndex] = true
				continue
			}
			currentTitle := chapter.Title
			section := chapter.Section
			hidden := chapter.Hidden
			if v, ok := change["title"].(string); ok {
				currentTitle = v
			}
			if v, ok := change["section_title"]; ok {
				if v == nil {
					section = nil
				} else {
					x := v.(string)
					section = &x
				}
			}
			if v, ok := change["hidden"].(bool); ok {
				hidden = v
			}
			if _, e = tx.Exec(r.Context(), `UPDATE book_audio_files SET chapter_title=$3,section_title=$4,hidden=$5 WHERE book_id=$1 AND file_index=$2`, book, chapter.FileIndex, currentTitle, section, hidden); e != nil {
				return e
			}
		}
	}
	for index := range changedFiles {
		if _, e = tx.Exec(r.Context(), `UPDATE book_audio_files SET embedded_chapters=$3 WHERE book_id=$1 AND file_index=$2`, book, index, files[index].Parts); e != nil {
			return e
		}
	}

	if saved, ok := before["skipped_files"].([]any); ok {
		for _, raw := range saved {
			item := raw.(map[string]any)
			res, e := tx.Exec(r.Context(), `UPDATE book_skipped_files SET status='ignored',updated_at=extract(epoch from now()) WHERE id=$1 AND status='pending'`, item["id"])
			if e != nil {
				return e
			}
			if res.RowsAffected() != 1 {
				return failure(409, "book_curation_conflict")
			}
		}
		selected, _ := payload["skipped_files"].([]any)
		for _, raw := range selected {
			item := raw.(map[string]any)
			if item["action"] == "absorb_description" {
				if _, e = tx.Exec(r.Context(), `UPDATE book_skipped_files SET status='absorbed_description',book_id=$2 WHERE id=$1`, item["item_id"], book); e != nil {
					return e
				}
			}
		}
		after := []object{}
		for _, raw := range saved {
			item := raw.(map[string]any)
			var status string
			var linked *string
			if e = tx.QueryRow(r.Context(), `SELECT status,book_id FROM book_skipped_files WHERE id=$1`, item["id"]).Scan(&status, &linked); e != nil {
				return e
			}
			after = append(after, object{"id": item["id"], "status": status, "book_id": linked})
		}
		result["after_skipped"] = after
	}
	if patterns, ok := payload["combined_patterns"]; ok {
		library := before["library_id"].(string)
		expected := int(before["library_version"].(float64))
		res, e := tx.Exec(r.Context(), `UPDATE book_libraries SET ignore_patterns=$2,version=version+1 WHERE id=$1 AND version=$3`, library, patterns, expected)
		if e != nil {
			return e
		}
		if res.RowsAffected() != 1 {
			return failure(409, "book_curation_conflict")
		}
		result["after_library_version"] = expected + 1
	}
	afterFiles, e := readBookAudioFiles(r.Context(), tx, book)
	if e != nil {
		return e
	}
	afterChapters := agentBookChapterSnapshot(afterFiles)
	result["after_chapters"] = afterChapters
	result["after_version"] = v + 1
	return nil
}
func (s *server) agentBookRevertDraft(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version       int     `json:"version"`
		PreviewDigest *string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("draft")
	var kind, status string
	var before, result object
	var version int
	err := s.db.QueryRow(r.Context(), `SELECT kind,status,before_values,result,version FROM go_agent_book_drafts WHERE id=$3 AND `+visibleBookDraft, u.ID, u.Profile, id).Scan(&kind, &status, &before, &result, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if status != "applied" || version != body.Version {
		return failure(409, "draft_version_conflict")
	}
	if err = s.checkBookReview(r, u, kind, before, "revert"); err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if kind == "book_rule" {
		expected := int(result["after_version"].(float64))
		library := before["library_id"].(string)
		res, e := tx.Exec(r.Context(), `UPDATE book_libraries SET book_rules=$2,version=version+1,rules_updated_at=extract(epoch from now()) WHERE id=$1 AND version=$3`, library, before["rules"], expected)
		if e != nil {
			return e
		}
		if res.RowsAffected() != 1 {
			return failure(409, "draft_revert_conflict")
		}
		if books, ok := before["books"].([]any); ok {
			for _, raw := range books {
				item := raw.(map[string]any)
				v := int(item["version"].(float64)) + 1
				res, e := tx.Exec(r.Context(), `UPDATE books SET extra_metadata=$2,metadata_version=metadata_version+1 WHERE id=$1 AND metadata_version=$3`, item["book_id"], item["extra"], v)
				if e != nil {
					return e
				}
				if res.RowsAffected() != 1 {
					return failure(409, "draft_revert_conflict")
				}
			}
		}
	} else if kind == "book_curation" {
		if err = s.agentRevertBookCuration(r, u, tx, before, result); err != nil {
			return err
		}
	} else {
		befores := before["items"].([]any)
		results := result["items"].([]any)
		for i := len(befores) - 1; i >= 0; i-- {
			if err = s.agentRevertBookCuration(r, u, tx, befores[i].(map[string]any), results[i].(map[string]any)); err != nil {
				return err
			}
		}

	}
	if _, err = tx.Exec(r.Context(), `UPDATE go_agent_book_drafts SET status='reverted',reverted_at=now(),updated_at=now() WHERE id=$1 AND user_id=$2`, id, u.ID); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	if kind == "book_curation" {
		s.exportChangedBook(r, before["book_id"].(string))
	} else if kind == "book_curation_batch" {
		for _, raw := range before["items"].([]any) {
			s.exportChangedBook(r, raw.(map[string]any)["book_id"].(string))
		}
	} else if kind == "book_rule" {
		s.exportRuleBooks(r, before)
	}
	return s.agentBookGetDraft(w, r, u)
}

func (s *server) exportRuleBooks(r *http.Request, before object) {
	for _, raw := range remoteItems(before["books"]) {
		if id := remoteText(remoteObject(raw)["book_id"]); id != "" {
			s.exportChangedBook(r, id)
		}
	}
}

func (s *server) agentRevertBookCuration(r *http.Request, u user, tx pgx.Tx, before, result object) error {
	var err error
	expected := int(result["after_version"].(float64))
	book := before["book_id"].(string)
	copyReq := r.Clone(r.Context())
	copyReq.SetPathValue("book", book)
	if _, _, _, _, _, _, err = s.bookRecord(copyReq, u); err != nil {
		return err
	}
	res, e := tx.Exec(r.Context(), `UPDATE books SET title=$2,authors=$3,extra_metadata=$4,metadata_version=metadata_version+1 WHERE id=$1 AND metadata_version=$5`, book, before["title"], before["authors"], before["metadata"], expected)
	if e != nil {
		return e
	}
	if res.RowsAffected() != 1 {
		return failure(409, "draft_revert_conflict")
	}
	if saved, ok := before["skipped_files"].([]any); ok {
		after, _ := result["after_skipped"].([]any)
		for i, raw := range saved {
			item := raw.(map[string]any)
			prior := after[i].(map[string]any)
			res, e := tx.Exec(r.Context(), `UPDATE book_skipped_files SET status=$2,book_id=$3,updated_at=extract(epoch from now()) WHERE id=$1 AND status=$4 AND book_id IS NOT DISTINCT FROM $5`, item["id"], item["status"], item["book_id"], prior["status"], prior["book_id"])
			if e != nil {
				return e
			}
			if res.RowsAffected() != 1 {
				return failure(409, "draft_revert_conflict")
			}
		}
	}
	if patterns, ok := before["ignore_patterns"]; ok {
		library := before["library_id"].(string)
		expected := int(result["after_library_version"].(float64))
		res, e := tx.Exec(r.Context(), `UPDATE book_libraries SET ignore_patterns=$2,version=version+1 WHERE id=$1 AND version=$3`, library, patterns, expected)
		if e != nil {
			return e
		}
		if res.RowsAffected() != 1 {
			return failure(409, "draft_revert_conflict")
		}
	}
	files, e := readBookAudioFiles(r.Context(), tx, book)
	if e != nil {
		return e
	}
	currentChapters := agentBookChapterSnapshot(files)
	actual, _ := json.Marshal(currentChapters)
	saved, _ := json.Marshal(result["after_chapters"])
	if string(actual) != string(saved) {
		return failure(409, "draft_revert_conflict")
	}
	if chapters, ok := before["chapters"].([]any); ok {
		flattened := bookAudioChapters(files)
		changed := map[int]bool{}
		for _, raw := range chapters {
			c := raw.(map[string]any)
			idx := int(c["chapter_index"].(float64))
			if idx < 0 || idx >= len(flattened) {
				return failure(409, "draft_revert_conflict")
			}
			chapter := flattened[idx]
			if chapter.PartIndex >= 0 {
				part := &files[chapter.FileIndex].Parts[chapter.PartIndex]
				part.Title = c["title"].(string)
				part.Hidden, _ = c["hidden"].(bool)
				part.Section = nil
				if v, ok := c["section_title"].(string); ok {
					part.Section = &v
				}
				changed[chapter.FileIndex] = true
			} else {
				if _, e = tx.Exec(r.Context(), `UPDATE book_audio_files SET chapter_title=$3,section_title=$4,hidden=$5 WHERE book_id=$1 AND file_index=$2`, book, chapter.FileIndex, c["title"], c["section_title"], c["hidden"]); e != nil {
					return e
				}
			}
		}
		for index := range changed {
			if _, e = tx.Exec(r.Context(), `UPDATE book_audio_files SET embedded_chapters=$3 WHERE book_id=$1 AND file_index=$2`, book, index, files[index].Parts); e != nil {
				return e
			}
		}
	}

	return nil
}

func agentBookChapterSnapshot(files []bookAudioFile) []object {
	values := []object{}
	for _, c := range bookAudioChapters(files) {
		values = append(values, object{"chapter_index": c.Index, "title": c.Title, "section_title": c.Section, "hidden": c.Hidden})
	}
	return values
}
