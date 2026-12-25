package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
)

func init() {
	text := object{"type": "string"}
	integer := object{"type": "integer", "minimum": 1}
	number := object{"type": "integer", "minimum": 0}
	flag := object{"type": "boolean"}
	array := object{"type": "array", "items": text}
	add := func(name, description, scope string, read bool, properties object, required []string) {
		schema := object{"type": "object", "properties": properties, "additionalProperties": false}
		if len(required) > 0 {
			schema["required"] = required
		}
		agentTools = append(agentTools, object{"name": name, "description": description, "scope": scope, "read_only": read, "input_schema": schema})
	}
	paging := func() object { return object{"limit": integer, "offset": number} }
	add("get_personal_library", "Read your own playlists, favorites, or listening history.", "personal:read", true, object{"kind": text, "limit": integer, "offset": number}, []string{"kind"})
	add("get_playlist", "Read an owned playlist and accessible tracks.", "personal:read", true, object{"playlist_id": text, "q": text, "limit": integer, "offset": number}, []string{"playlist_id"})
	add("get_application_policy", "Read your application policy.", "drafts:write", true, object{}, nil)
	add("get_draft", "Read your draft.", "drafts:write", true, object{"draft_id": text}, []string{"draft_id"})
	props := paging()
	props["status"], props["summary"] = text, flag
	add("list_drafts", "List your drafts.", "drafts:write", true, props, nil)
	add("create_draft", "Create a playlist draft; its returned status reflects the user application policy and the credential scope.", "drafts:write", false, object{"kind": text, "library_id": text, "title": text, "payload": object{"type": "object"}, "evidence": object{"type": "array", "items": object{"type": "object"}}}, []string{"kind", "title", "payload"})
	add("reject_draft", "Reject your pending draft.", "drafts:write", false, object{"draft_id": text, "version": integer}, []string{"draft_id", "version"})
	add("apply_draft", "Apply a previously session-approved draft.", "drafts:apply", false, object{"draft_id": text, "version": integer, "idempotency_key": text, "preview_digest": text}, []string{"draft_id", "version", "idempotency_key"})
	add("revert_draft", "Revert an eligible recently applied draft.", "drafts:apply", false, object{"draft_id": text, "version": integer}, []string{"draft_id", "version"})
	add("submit_inspection", "Start a bounded authorized inspection.", "tasks:write", false, object{"scope": text, "track_ids": array, "max_tracks": integer, "max_calls": number, "connection_id": text, "use_ai": flag, "rules": array, "library_id": text}, nil)
	props = paging()
	props["summary"] = flag
	add("list_tasks", "List your inspection tasks.", "tasks:write", true, props, nil)
	add("get_task", "Read your inspection task.", "tasks:write", true, object{"task_id": text, "result_offset": number, "limit": integer, "group_by_issue": flag, "issue": text, "only_issues": flag}, []string{"task_id"})
	add("cancel_task", "Cancel your active inspection.", "tasks:write", false, object{"task_id": text}, []string{"task_id"})
	add("resume_task", "Resume your interrupted inspection.", "tasks:write", false, object{"task_id": text}, []string{"task_id"})
	props = paging()
	props["cursor"] = text
	add("list_notifications", "Read your notifications.", "notifications:read", true, props, nil)
}
func decodeScopedArgs(raw json.RawMessage, dst any) error {
	if len(raw) == 0 {
		raw = json.RawMessage(`{}`)
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	decoder.UseNumber()
	if decoder.Decode(dst) != nil || decoder.Decode(new(any)) != io.EOF {
		return failure(422, "agent_invalid_input")
	}
	return nil
}
func agentCallHandler(r *http.Request, u user, handler actorHandler, path, body string, values map[string]string, query url.Values) (any, error) {
	clone := r.Clone(r.Context())
	clone.URL.Path = path
	clone.URL.RawQuery = query.Encode()
	clone.Body = io.NopCloser(strings.NewReader(body))
	for key, value := range values {
		clone.SetPathValue(key, value)
	}
	rec := httptest.NewRecorder()
	if err := handler(rec, clone, u); err != nil {
		return nil, err
	}
	if rec.Code >= 400 {
		var payload struct {
			Detail json.RawMessage `json:"detail"`
		}
		if json.Unmarshal(rec.Body.Bytes(), &payload) == nil {
			var code string
			if json.Unmarshal(payload.Detail, &code) == nil {
				return nil, failure(rec.Code, code)
			}
			var structured struct {
				Code string `json:"code"`
			}
			if json.Unmarshal(payload.Detail, &structured) == nil && structured.Code != "" {
				return nil, failure(rec.Code, structured.Code)
			}
		}
		return nil, failure(rec.Code, "agent_tool_failed")
	}
	if rec.Body.Len() == 0 {
		return object{"ok": true}, nil
	}
	return json.RawMessage(rec.Body.Bytes()), nil
}
func scopedPageQuery(limit, offset int) (url.Values, error) {
	if limit < 0 || limit > 100 || offset < 0 || offset > 1000000 {
		return nil, failure(422, "agent_invalid_input")
	}
	q := url.Values{}
	if limit > 0 {
		q.Set("limit", strconv.Itoa(limit))
	}
	if offset > 0 {
		q.Set("offset", strconv.Itoa(offset))
	}
	return q, nil
}
func (s *server) agentScopedTool(r *http.Request, u user, name string, raw json.RawMessage) (any, error) {
	scope := agentToolScope(name)
	if scope == "" {
		return nil, failure(404, "agent_tool_not_found")
	}
	if err := s.agentRequireScope(r, u, scope); err != nil {
		return nil, err
	}
	switch name {
	case "get_application_policy":
		var args struct{}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		return agentApplicationPolicyFor(r.Context(), s.db, u, false)
	case "get_personal_library":
		var args struct {
			Kind   string `json:"kind"`
			Limit  int    `json:"limit"`
			Offset int    `json:"offset"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		q, err := scopedPageQuery(args.Limit, args.Offset)
		if err != nil {
			return nil, err
		}
		if args.Kind == "playlists" {
			return agentCallHandler(r, u, s.playlists, "/api/v1/playlists", "", nil, q)
		}
		if args.Kind != "favorites" && args.Kind != "history" {
			return nil, failure(422, "agent_invalid_input")
		}
		limit := args.Limit
		if limit == 0 {
			limit = 50
		}
		condition, order := "loved", "sort_key COLLATE \"C\",id"
		if args.Kind == "history" {
			condition = "last_played_at IS NOT NULL"
			order = "last_played_at DESC,id"
		}
		var total int
		var items []json.RawMessage
		err = s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`),matched AS (SELECT * FROM visible WHERE metadata->>'status'='available' AND `+condition+`),listed AS (SELECT * FROM matched ORDER BY `+order+` LIMIT $4 OFFSET $5) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(jsonb_build_object('id',id,'title',metadata->>'title','artists',metadata->'artists','album',metadata->>'album','album_id',metadata->>'album_id','duration_ms',metadata->'duration_ms','loved',loved,'play_count',play_count,'last_played_at',last_played_at) ORDER BY `+order+`),'[]'::jsonb) FROM listed`, u.ID, u.Profile, selectedLibrary(r), limit, args.Offset).Scan(&total, &items)
		if err != nil {
			return nil, err
		}
		return page(items, total, limit, args.Offset), nil
	case "get_playlist":
		var args struct {
			PlaylistID string `json:"playlist_id"`
			Q          string `json:"q"`
			Limit      int    `json:"limit"`
			Offset     int    `json:"offset"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		if args.PlaylistID == "" || len(args.Q) > 256 {
			return nil, failure(422, "agent_invalid_input")
		}
		if _, err := scopedPageQuery(args.Limit, args.Offset); err != nil {
			return nil, err
		}
		doc, err := playlistDocument(r, s.db, u, args.PlaylistID)
		if err != nil {
			return nil, err
		}
		q, _ := scopedPageQuery(args.Limit, args.Offset)
		q.Set("q", args.Q)
		raw, err := agentCallHandler(r, u, s.playlistTracks, "/api/v1/playlists/"+args.PlaylistID+"/tracks", "", map[string]string{"playlist": args.PlaylistID}, q)
		if err != nil {
			return nil, err
		}
		var result object
		if err = json.Unmarshal(raw.(json.RawMessage), &result); err != nil {
			return nil, err
		}
		items, _ := result["items"].([]any)
		for i, value := range items {
			track, _ := value.(map[string]any)
			filtered := object{}
			for _, key := range []string{"id", "library_id", "title", "artists", "album", "album_id", "duration_ms", "loved", "play_count", "last_played_at"} {
				if field, ok := track[key]; ok {
					filtered[key] = field
				}
			}
			items[i] = filtered
		}
		result["playlist"] = doc
		return result, nil
	case "create_draft":
		var discriminator struct {
			Kind string `json:"kind"`
		}
		if err := json.Unmarshal(raw, &discriminator); err != nil {
			return nil, failure(422, "agent_invalid_input")
		}
		if discriminator.Kind == albumDraftKind {
			return s.createAlbumDraft(r, u, raw, true)
		}
		if discriminator.Kind == "book_curation" || discriminator.Kind == "book_curation_batch" || discriminator.Kind == "book_rule" {
			doc, _, err := s.agentCreateBookDraft(r, u, raw)
			return doc, err
		}
		if discriminator.Kind == "intake" {
			doc, id, err := s.agentCreateIntakeDraft(r, u, raw)
			if err != nil {
				return nil, err
			}
			return s.agentMaybeAutoApply(r, u, id, "intake", doc)
		}
		if discriminator.Kind == "metadata" || discriminator.Kind == "metadata_batch" {
			doc, id, err := s.agentCreateMetadataDraft(r, u, raw)
			if err != nil {
				return nil, err
			}
			return s.agentMaybeAutoApply(r, u, id, discriminator.Kind, doc)
		}
		if discriminator.Kind == "cover" {
			doc, err := agentCallHandler(r, u, s.agentPrepareCoverDraft, "/api/v1/agent/metadata-review/cover", string(raw), nil, nil)
			if err != nil {
				return nil, err
			}
			var cover struct {
				ID string `json:"id"`
			}
			data, _ := json.Marshal(doc)
			if err = json.Unmarshal(data, &cover); err != nil {
				return nil, err
			}
			return s.agentMaybeAutoApply(r, u, cover.ID, "cover", doc)
		}
		if discriminator.Kind == reviewKindPodcastTranscript {
			return s.createPodcastReview(r, u, raw, true)
		}
		if discriminator.Kind == reviewKindLyricsRevision {
			return s.createLyricRevision(r, u, raw, true)
		}
		if discriminator.Kind == "lyrics_batch" {
			doc, _, err := s.agentCreateLyricBatch(r, u, raw)
			return doc, err
		}
		if discriminator.Kind == "lyrics" {
			doc, id, err := s.agentCreateLyricDraft(r, u, raw)
			if err != nil {
				return nil, err
			}
			return s.agentMaybeAutoApply(r, u, id, "lyrics", doc)
		}
		var body agentDraftInput
		if err := decodeScopedArgs(raw, &body); err != nil {
			return nil, err
		}
		doc, id, err := s.agentCreateDraft(r.Context(), u, body, nil)
		if err != nil {
			return nil, err
		}
		return s.agentMaybeAutoApply(r, u, id, "playlist", doc)
	case "get_draft":
		var args struct {
			DraftID string `json:"draft_id"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		return agentCallHandler(r, u, s.agentGetDraft, "/api/v1/agent/drafts/"+args.DraftID, "", map[string]string{"draft": args.DraftID}, nil)
	case "list_drafts":
		var args struct {
			Status  string `json:"status"`
			Summary *bool  `json:"summary"`
			Limit   int    `json:"limit"`
			Offset  int    `json:"offset"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		q, err := scopedPageQuery(args.Limit, args.Offset)
		if err != nil {
			return nil, err
		}
		if args.Status != "" {
			q.Set("status", args.Status)
		}
		raw, err := agentCallHandler(r, u, s.agentDrafts, "/api/v1/agent/drafts", "", nil, q)
		if err != nil || (args.Summary != nil && !*args.Summary) {
			return raw, err
		}
		var result object
		if err = json.Unmarshal(raw.(json.RawMessage), &result); err != nil {
			return nil, err
		}
		for _, value := range result["items"].([]any) {
			item := value.(map[string]any)
			delete(item, "payload")
			delete(item, "before")
			delete(item, "before_values")
		}
		return result, nil
	case "reject_draft", "apply_draft", "revert_draft":
		var args struct {
			DraftID        string `json:"draft_id"`
			Version        int    `json:"version"`
			IdempotencyKey string `json:"idempotency_key"`
			PreviewDigest  string `json:"preview_digest"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		if args.DraftID == "" || args.Version < 1 {
			return nil, failure(422, "agent_invalid_input")
		}
		var revision, review bool
		if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM go_agent_drafts WHERE id=$1 AND user_id=$2 AND kind='lyrics_revision'),EXISTS(SELECT 1 FROM go_agent_drafts WHERE id=$1 AND user_id=$2 AND kind='podcast_transcript_review')`, args.DraftID, u.ID).Scan(&revision, &review); err != nil {
			return nil, err
		}
		if review {
			if err := s.agentRequireScope(r, u, "library:manage"); err != nil {
				return nil, err
			}
		}
		if revision {
			return nil, failure(403, "draft_session_required")
		}
		if name == "revert_draft" {
			var recent bool
			err := s.db.QueryRow(r.Context(), `SELECT updated_at>=now()-interval '7 days' FROM (SELECT updated_at FROM go_agent_drafts WHERE id=$1 AND user_id=$2 AND kind IN ('playlist','metadata','metadata_batch','album_metadata','podcast_transcript_review') UNION ALL SELECT updated_at FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2) drafts`, args.DraftID, u.ID).Scan(&recent)
			if errors.Is(err, pgx.ErrNoRows) {
				return nil, failure(404, "draft_not_found")
			}
			if err != nil {
				return nil, err
			}
			if !recent {
				return nil, failure(409, "draft_revert_window_expired")
			}
		}
		handler := s.agentRejectDraft
		action := "reject"
		if name == "apply_draft" {
			handler = s.agentAcceptDraft
			action = "apply"
		} else if name == "revert_draft" {
			handler = s.agentRevertDraft
			action = "revert"
		}
		body, _ := json.Marshal(object{"version": args.Version})
		if name == "apply_draft" {
			body, _ = json.Marshal(object{"version": args.Version, "idempotency_key": args.IdempotencyKey, "preview_digest": args.PreviewDigest})
		}
		return agentCallHandler(r, u, handler, "/api/v1/agent/drafts/"+args.DraftID+"/"+action, string(body), map[string]string{"draft": args.DraftID}, nil)
	case "submit_inspection":
		var args struct {
			agentInspection
			LibraryID string `json:"library_id"`
		}
		args.Scope = "recent"
		args.MaxTracks = 500
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		if err := validateAgentInspection(&args.agentInspection); err != nil {
			return nil, err
		}
		if err := agentCheckTaskConnection(r.Context(), s.db, u, args.agentInspection, true); err != nil {
			return nil, err
		}
		clone := r.Clone(r.Context())
		if args.LibraryID != "" {
			clone.Header.Set("X-Wildstring-Library", args.LibraryID)
		}
		body, _ := json.Marshal(args.agentInspection)
		return agentCallHandler(clone, u, s.agentSubmitTask, "/api/v1/agent/tasks", string(body), nil, nil)
	case "list_tasks", "list_notifications":
		var args struct {
			Limit   int    `json:"limit"`
			Offset  int    `json:"offset"`
			Summary *bool  `json:"summary"`
			Cursor  string `json:"cursor"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		q, err := scopedPageQuery(args.Limit, args.Offset)
		if err != nil {
			return nil, err
		}
		if args.Cursor != "" {
			q.Set("cursor", args.Cursor)
		}
		handler := s.agentTasks
		if name == "list_notifications" {
			handler = s.agentNotifications
		}
		raw, err := agentCallHandler(r, u, handler, "/api/v1/agent/"+name, "", nil, q)
		if err != nil || name != "list_tasks" || (args.Summary != nil && !*args.Summary) {
			return raw, err
		}
		var result object
		if err = json.Unmarshal(raw.(json.RawMessage), &result); err != nil {
			return nil, err
		}
		for _, value := range result["items"].([]any) {
			item := value.(map[string]any)
			delete(item, "parameters")
			delete(item, "analyses")
			delete(item, "checkpoint")
		}
		return result, nil
	case "get_task", "cancel_task", "resume_task":
		var args struct {
			TaskID       string `json:"task_id"`
			ResultOffset *int   `json:"result_offset"`
			Limit        int    `json:"limit"`
			GroupByIssue bool   `json:"group_by_issue"`
			Issue        string `json:"issue"`
			OnlyIssues   bool   `json:"only_issues"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		if args.TaskID == "" {
			return nil, failure(422, "agent_invalid_input")
		}
		q, err := scopedPageQuery(args.Limit, 0)
		if err != nil {
			return nil, err
		}
		if args.ResultOffset != nil {
			if *args.ResultOffset < 0 {
				return nil, failure(422, "agent_invalid_input")
			}
			q.Set("result_offset", strconv.Itoa(*args.ResultOffset))
		}
		if args.GroupByIssue {
			q.Set("group_by_issue", "true")
		}
		if args.Issue != "" {
			q.Set("issue", args.Issue)
		}
		if args.OnlyIssues {
			q.Set("only_issues", "true")
		}
		handler := s.agentGetTask
		body := ""
		if name == "cancel_task" {
			handler = s.agentCancelTask
			body = "{}"
		} else if name == "resume_task" {
			handler = s.agentResumeTask
			body = "{}"
		}
		return agentCallHandler(r, u, handler, "/api/v1/agent/tasks/"+args.TaskID, body, map[string]string{"task": args.TaskID}, q)
	default:
		if handler := extendedAgentTools[name]; handler != nil {
			return handler(s, r, u, raw)
		}
		args, err := agentParseArguments(name, raw)
		if err != nil {
			return nil, err
		}
		return s.agentTool(r, u, name, args)
	}
}
