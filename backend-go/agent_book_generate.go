package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"time"
)

func (s *server) registerAgentBook(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/agent/books/{book}/curation-draft", s.protected(s.agentGenerateBookDraft))
	mux.HandleFunc("POST /api/v1/agent/book-libraries/{library}/rule-draft", s.protected(s.agentGenerateBookRule))
	mux.HandleFunc("POST /api/v1/agent/book-libraries/{library}/curate-batch", s.protected(s.agentGenerateBookBatch))
	mux.HandleFunc("GET /api/v1/agent/book-curation-jobs/{job}", s.protected(s.agentGetBookJob))
}

type agentBookGenerateInput struct {
	Connection   string `json:"connection_id"`
	Instructions string `json:"instructions"`
	MaxCalls     int    `json:"max_calls"`
	Locale       string `json:"locale"`
	SourceDraft  string `json:"source_draft_id"`
	Apply        bool   `json:"apply_to_existing"`
}

func (s *server) agentBookModel(r *http.Request, u user, connection, prompt string, context any) (object, error) {
	if connection == "" {
		id, err := defaultAgentConnection(r.Context(), s.db, u.ID, "deep")
		if err != nil {
			return nil, err
		}
		if id == nil {
			return nil, failure(422, "ai_connection_required")
		}
		connection = *id
	}
	c, err := s.agentConnection(r.Context(), u, connection)
	if err != nil {
		return nil, err
	}
	encoded, err := json.Marshal(context)
	if err != nil {
		return nil, err
	}
	reply, err := s.agentModelCall(r.Context(), u, c, []object{{"role": "system", "content": prompt}, {"role": "user", "content": string(encoded)}}, false, nil)
	if err != nil {
		return nil, err
	}
	content, ok := reply["content"].(string)
	if !ok {
		return nil, failure(502, "book_curation_model_response_invalid")
	}
	content = strings.TrimSpace(content)
	if strings.HasPrefix(content, "```") {
		content = strings.TrimSpace(strings.TrimSuffix(strings.TrimPrefix(strings.TrimPrefix(content, "```json"), "```"), "```"))
	}
	var out object
	if json.Unmarshal([]byte(content), &out) != nil || out == nil {
		return nil, failure(502, "book_curation_model_response_invalid")
	}
	return out, nil
}
func (s *server) agentGenerateBookDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireClient(r); err != nil {
		return err
	}
	var input agentBookGenerateInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	if len([]rune(input.Instructions)) > 1000 || input.MaxCalls < 0 || input.MaxCalls > 8 || (input.Locale != "" && input.Locale != "zh" && input.Locale != "en") {
		return failure(422, "agent_invalid_input")
	}
	trace, err := agentID()
	if err != nil {
		return err
	}
	id := r.PathValue("book")
	if err := s.requireBookAccess(r, u, "edit"); err != nil {
		return err
	}
	state, digest, err := s.agentBookState(r, u, id)
	if err != nil {
		return err
	}
	proposal, err := s.agentBookModel(r, u, input.Connection, "Return a JSON object with optional metadata and chapters to correct only evidenced book information. Return {} if no changes. Do not include paths or private data.", object{"book": state, "instructions": input.Instructions})
	if err != nil {
		return err
	}
	if len(proposal) == 0 {
		writeJSON(w, 200, object{"draft": nil, "summary": "No changes suggested.", "tool_calls": 0, "trace_id": trace})
		return nil
	}
	proposal["book_id"] = id
	proposal["state_digest"] = digest
	raw, _ := json.Marshal(object{"kind": "book_curation", "title": "Book curation", "payload": proposal})
	draft, _, err := s.agentCreateBookDraft(r, u, raw)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"draft": draft, "summary": "Draft ready for review.", "tool_calls": 0, "trace_id": trace})
	return nil
}
func (s *server) agentGenerateBookRule(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireClient(r); err != nil {
		return err
	}
	var input agentBookGenerateInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	library := r.PathValue("library")
	if len([]rune(input.Instructions)) > 1000 || input.MaxCalls < 0 || input.MaxCalls > 8 || (input.Locale != "" && input.Locale != "zh" && input.Locale != "zh-CN" && input.Locale != "en") {
		return failure(422, "agent_invalid_input")
	}
	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	var rules object
	var version int
	if err := s.db.QueryRow(r.Context(), `SELECT book_rules,version FROM book_libraries WHERE id=$1`, library).Scan(&rules, &version); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,title,extra_metadata FROM books WHERE library_id=$1 AND trashed_at IS NULL ORDER BY id LIMIT 200`, library)
	if err != nil {
		return err
	}
	books := []object{}
	for rows.Next() {
		var id, title string
		var extra object
		if err = rows.Scan(&id, &title, &extra); err != nil {
			rows.Close()
			return err
		}
		books = append(books, object{"book_id": id, "title": title, "series_name": extra["series_name"], "series_index": extra["series_index"]})
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	trace, err := agentID()
	if err != nil {
		return err
	}
	accepted := []object{}
	if input.SourceDraft != "" {
		err := s.db.QueryRow(r.Context(), `SELECT coalesce(jsonb_agg(jsonb_build_object('book_id',item->>'book_id','series_name',item->'metadata'->'series_name','series_index',item->'metadata'->'series_index')),'[]'::jsonb)
		FROM go_agent_book_drafts d CROSS JOIN LATERAL jsonb_array_elements(d.payload->'items') item JOIN books b ON b.id=item->>'book_id' AND b.library_id=$3 AND b.trashed_at IS NULL
		WHERE d.id=$1 AND d.user_id=$2 AND d.kind='book_curation_batch' AND d.status='applied' AND d.before_values->>'library_id'=$3`, input.SourceDraft, u.ID, library).Scan(&accepted)
		if err != nil {
			return err
		}
		if len(accepted) == 0 {
			return failure(404, "draft_not_found")
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), 150*time.Second)
	defer cancel()
	r = r.WithContext(ctx)
	proposal, err := s.agentBookModel(r, u, input.Connection, "Return a JSON object with proposed_rules containing series_aliases and noise_words, and book_ids containing evidence. Return {} when no change is justified.", object{"rules": rules, "books": books, "instructions": input.Instructions, "accepted": accepted})
	if err != nil {
		return err
	}
	if len(proposal) == 0 {
		writeJSON(w, 200, object{"status": "skipped_clean", "trace_id": trace})
		return nil
	}
	var now int
	if err = s.db.QueryRow(r.Context(), `SELECT version FROM book_libraries WHERE id=$1`, library).Scan(&now); err != nil {
		return err
	}
	if now != version {
		return failure(409, "book_rule_preview_stale")
	}
	proposal["library_id"] = library
	proposal["apply_to_existing"] = input.Apply
	title := "系列识别规则"
	if input.Locale == "en" {
		title = "Series recognition rules"
	}
	raw, _ := json.Marshal(object{"kind": "book_rule", "title": title, "payload": proposal})
	draft, _, err := s.agentCreateBookDraft(r, u, raw)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "pending", "draft": draft, "trace_id": trace})
	return nil
}
func (s *server) agentGenerateBookBatch(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireClient(r); err != nil {
		return err
	}
	var input struct {
		Mode         string   `json:"mode"`
		BookIDs      []string `json:"book_ids"`
		SeedIDs      []string `json:"seed_book_ids"`
		Connection   string   `json:"connection_id"`
		Instructions string   `json:"instructions"`
		MaxCalls     int      `json:"max_calls"`
		Locale       string   `json:"locale"`
	}
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	library := r.PathValue("library")
	if input.Mode != "scan" && input.Mode != "selection" || len(input.BookIDs) > 50 || input.Mode == "selection" && len(input.BookIDs) == 0 || len([]rune(input.Instructions)) > 1000 || input.MaxCalls < 0 || input.MaxCalls > 24 || (input.Locale != "" && input.Locale != "zh" && input.Locale != "zh-CN" && input.Locale != "en") {
		return failure(422, "agent_invalid_input")
	}
	if err := s.requireBookCuration(r, u, library, input.Mode == "scan"); err != nil {
		return err
	}
	ids := input.BookIDs
	reasons := map[string]any{}
	if input.Mode == "scan" {
		candidates, err := s.agentBookCandidates(r, library, input.SeedIDs)
		if err != nil {
			return err
		}
		for _, candidate := range candidates {
			id := candidate["book_id"].(string)
			ids = append(ids, id)
			reasons[id] = candidate["reasons"]
		}
	}
	if len(ids) == 0 {
		writeJSON(w, 200, object{"job_id": nil, "status": "skipped_clean", "candidate_count": 0, "draft_ids": []string{}, "summary": "No books need review."})
		return nil
	}
	if input.Connection == "" {
		id, err := defaultAgentConnection(context.WithValue(r.Context(), agentBackgroundKey{}, true), s.db, u.ID, "deep")
		if err != nil {
			return err
		}
		if id == nil {
			return failure(404, "ai_connection_not_found")
		}
		input.Connection = *id
	}
	unique := []string{}
	seen := map[string]bool{}
	for _, id := range ids {
		if !seen[id] {
			seen[id] = true
			unique = append(unique, id)
		}
	}
	ids = unique
	states := []object{}
	digests := map[string]string{}
	for _, id := range append(append([]string{}, ids...), input.SeedIDs...) {
		state, digest, e := s.agentBookState(r, u, id)
		if e != nil {
			return e
		}
		if state["library_id"] != library {
			return failure(404, "book_not_found")
		}
		if seen[id] {
			if _, ok := digests[id]; !ok {
				if reason, ok := reasons[id]; ok {
					state["curation_reasons"] = reason
				}
				states = append(states, state)
				digests[id] = digest
			}
		}
	}
	if _, err := s.agentConnection(context.WithValue(r.Context(), agentBackgroundKey{}, true), u, input.Connection); err != nil {
		return err
	}
	job, err := agentID()
	if err != nil {
		return err
	}
	doc := object{"job_id": job, "library_id": library, "mode": input.Mode, "status": "running", "candidate_count": len(ids), "draft_ids": []string{}, "summary": "", "error_code": nil, "tool_calls": 0, "trace_id": job}
	if _, err = s.db.Exec(r.Context(), `INSERT INTO go_agent_book_jobs(id,user_id,state) VALUES($1,$2,$3)`, job, u.ID, doc); err != nil {
		return err
	}
	writeJSON(w, 202, doc)
	s.spawn(func(base context.Context) {
		ctx, cancel := context.WithTimeout(base, 150*time.Second)
		defer cancel()
		request := r.Clone(context.WithValue(ctx, agentBackgroundKey{}, true))
		drafts := []string{}
		status := "completed"
		var errorCode any
		actor, e := s.agentRunActor(ctx, u.ID)
		if e == nil {
			e = s.requireBookCuration(request, actor, library, input.Mode == "scan")
		}
		if e == nil {
			var proposal object
			proposal, e = s.agentBookModel(request, actor, input.Connection, "Return JSON with an items array of corrections. Each item must contain an observed book_id and optional metadata and chapters. Omit books with no justified change. Return {\"items\":[]} if none.", object{"books": states, "instructions": input.Instructions})
			if e == nil {
				items, ok := proposal["items"].([]any)
				if !ok {
					e = failure(502, "book_curation_model_response_invalid")
				} else {
					used := map[string]bool{}
					for _, raw := range items {
						item, ok := raw.(map[string]any)
						if !ok {
							e = failure(502, "book_curation_model_response_invalid")
							break
						}
						id, _ := item["book_id"].(string)
						digest, ok := digests[id]
						if !ok || used[id] {
							e = failure(502, "book_curation_model_response_invalid")
							break
						}
						used[id] = true
						item["state_digest"] = digest
					}
					if e == nil && len(items) > 0 {
						data, _ := json.Marshal(object{"kind": "book_curation_batch", "title": "Book curation", "payload": object{"items": items}})
						_, draft, createErr := s.agentCreateBookDraft(request, actor, data)
						if createErr != nil {
							e = createErr
						} else {
							drafts = append(drafts, draft)
						}
					}
				}
			}
		}
		if e != nil {
			status = "failed"
			errorCode = "book_curation_failed"
		}
		finished := object{"job_id": job, "library_id": library, "mode": input.Mode, "status": status, "candidate_count": len(ids), "draft_ids": drafts, "summary": "Book curation finished.", "error_code": errorCode, "tool_calls": 0, "trace_id": job}
		finish, done := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
		defer done()
		_, _ = s.db.Exec(finish, `UPDATE go_agent_book_jobs SET state=$3 WHERE id=$1 AND user_id=$2`, job, u.ID, finished)
	})
	return nil
}
func (s *server) agentGetBookJob(w http.ResponseWriter, r *http.Request, u user) error {
	var doc object
	if err := s.db.QueryRow(r.Context(), `SELECT state FROM go_agent_book_jobs WHERE id=$1 AND user_id=$2`, r.PathValue("job"), u.ID).Scan(&doc); err != nil {
		return failure(404, "book_curation_job_not_found")
	}
	writeJSON(w, 200, doc)
	return nil
}

// recoverAgentBookJobs marks interrupted background work so clients never poll a stranded job forever.
func (s *server) recoverAgentBookJobs(ctx context.Context) error {
	_, err := s.db.Exec(ctx, `UPDATE go_agent_book_jobs SET state=state||'{"status":"failed","error_code":"book_curation_interrupted","summary":"Book curation was interrupted; start it again."}'::jsonb WHERE state->>'status'='running'`)
	return err
}
