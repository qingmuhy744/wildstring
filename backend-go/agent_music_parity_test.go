package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
)

func TestMusicMCPTransport(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('curator','curator','x','user');
    INSERT INTO libraries(id,name) VALUES('access','A'),('private','B');
    INSERT INTO user_library_access(user_id,library_id,role) VALUES('curator','access','viewer');
    INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics)
    VALUES('a','access','private.flac',1,1,'a','song','{"title":"Song","album":"First","album_id":"one","status":"available","format":"flac","duration_ms":1000,"composers":["Singer"],"tags":["Rain"],"genres":["Rock"],"label":"Label A"}','{"kind":"plain","lines":[{"text":"private lyric"}]}'),
    ('b','access','b.flac',1,1,'b','song','{"title":"Other","album":"First","album_id":"one","status":"available","format":"flac","duration_ms":1000,"vocalists":["Singer"]}',null),
    ('hidden','private','c.flac',1,1,'c','song','{"title":"Secret","status":"available","format":"flac","duration_ms":1000,"tags":["Rain"]}',null);
    INSERT INTO artists(id,name,sort_key,search_text) VALUES('artist','Singer','singer','singer');
    INSERT INTO track_artists(track_id,artist_id,role) VALUES('a','artist','composer'),('b','artist','vocalist');`)
	const credential = "ws_synthetic_music_credential"
	exec(`INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('mcp','curator','test',$1,now()+interval '1 day',ARRAY['drafts:write','drafts:apply','library:read'])`, tokenHash(credential))
	mux := http.NewServeMux()
	s.registerAgentMCP(mux)
	remote := httptest.NewServer(mux)
	defer remote.Close()
	t.Setenv("WILDSTRING_MCP_URL", remote.URL)
	t.Setenv("WILDSTRING_MCP_TOKEN", credential)
	rpc := func(method string, params object) string {
		t.Helper()
		request, _ := json.Marshal(object{"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
		var response strings.Builder
		if err := mcpStdio(strings.NewReader(string(request)), &response); err != nil {
			t.Fatal(err)
		}
		return response.String()
	}
	call := func(name string, args object, expected string) object {
		t.Helper()
		response := rpc("tools/call", object{"name": name, "arguments": args})
		var envelope struct {
			Result struct {
				IsError bool `json:"isError"`
				Content struct {
					Value object `json:"result"`
				} `json:"structuredContent"`
			} `json:"result"`
		}
		if json.Unmarshal([]byte(response), &envelope) != nil || envelope.Result.IsError != (expected != "") || !strings.Contains(response, expected) || (expected == "" && envelope.Result.Content.Value == nil) || strings.Contains(response, "private.flac") || strings.Contains(response, "private lyric") || strings.Contains(response, "revert_values") {
			t.Fatalf("%s want %q, got %s", name, expected, response)
		}
		return envelope.Result.Content.Value
	}
	list := rpc("tools/list", object{})
	t.Logf("tools/list %d bytes", len(list))
	for _, field := range []string{"tag", "genre", "label", "role", "shared_overrides", "source_digest", "summary", "idempotency_key"} {
		if !strings.Contains(list, `"`+field+`"`) {
			t.Errorf("schema missing %s", field)
		}
	}
	for _, args := range []object{{"artist_id": "artist", "role": "composer"}, {"role": "composer"}, {"tag": " ＲＡＩＮ "}, {"genre": "rock"}, {"label": "label a"}} {
		result := call("search_tracks", args, "")
		if result["total"] != float64(1) || result["items"].([]any)[0].(map[string]any)["id"] != "a" {
			t.Fatal(result)
		}
	}
	call("search_tracks", object{"role": "unsupported"}, "issues")
	call("get_track", object{"track_id": "hidden"}, "track_not_found")
	call("list_metadata_values", object{"fields": `["tags"]`}, "")
	call("list_metadata_values", object{"fields": `"[\"tags\"]"`}, "issues")
	track := call("get_track", object{"track_id": "a"}, "")
	if track["metadata_version"] != float64(1) || track["metadata"] == nil || track["has_lyrics"] != true || track["composers"] == nil || track["genres"] == nil {
		t.Fatal(track)
	}
	session := func(handler actorHandler, id, body string, code int) object {
		t.Helper()
		req := httptest.NewRequest("PATCH", "/", strings.NewReader(body))
		req.SetPathValue("draft", id)
		w := httptest.NewRecorder()
		if err := handler(w, req, user{ID: "curator", Profile: "user", editsMusic: true}); err != nil {
			writeError(w, err)
		}
		var doc object
		if w.Code != code || json.Unmarshal(w.Body.Bytes(), &doc) != nil {
			t.Fatalf("session %d %s", w.Code, w.Body.String())
		}
		return doc
	}
	for _, kind := range []string{"playlist", "metadata", "metadata_batch"} {
		payload := object{"name": "A", "track_ids": []string{"a", "b"}}
		if kind == "metadata" {
			payload = object{"track_id": "a", "metadata_version": 1, "overrides": object{"title": "Proposal"}}
		}
		if kind == "metadata_batch" {
			payload = object{"items": []object{{"track_id": "a", "metadata_version": 1}, {"track_id": "b", "metadata_version": 1, "overrides": object{"tags": []string{"Other"}}}}, "shared_overrides": object{"tags": []string{"Shared"}}, "album_ids": []string{"one"}}
		}
		raw, _ := json.Marshal(payload)
		input := object{"kind": kind, "title": "Proposal", "idempotency_key": "music-key-" + kind, "payload": string(raw)}
		if kind == "metadata" {
			call("create_draft", input, "admin_required")
			exec(`UPDATE user_library_access SET role='manager' WHERE user_id='curator' AND library_id='access'`)
		}
		draft := call("create_draft", input, "")
		if draft["payload"] != nil || draft["before"] != nil || draft["status"] != "pending" || (kind != "metadata" && draft["track_count"] != float64(2)) {
			t.Fatal(draft)
		}
		id := draft["id"].(string)
		input["summary"], input["payload"] = false, payload
		full := call("create_draft", input, "")
		if full["id"] != id || full["payload"] == nil || full["before"] == nil {
			t.Fatal(full)
		}
		if kind == "metadata_batch" {
			serialized, _ := json.Marshal(full["payload"])
			if strings.Contains(string(serialized), "shared_overrides") || !strings.Contains(string(serialized), `"tags":["Shared"]`) || !strings.Contains(string(serialized), `"tags":["Other"]`) {
				t.Fatal(full)
			}
		}
		session(s.agentPatchDraft, id, `{"title":"Edited","version":1}`, 200)
		input["evidence"] = []object{{"source": "fixture", "summary": "retry"}}
		if got := call("create_draft", input, ""); got["id"] != id || got["version"] != float64(2) || got["title"] != "Edited" {
			t.Fatal(got)
		}
		input["title"] = "Different"
		call("create_draft", input, "draft_idempotency_conflict")
	}

	// The same album-level change must be refused without evidence or with
	// evidence from another edition, including when a lock changes after approval.
	exec(`INSERT INTO music_album_release_locks(library_id,album_id,provider,release_id,source_url) VALUES('access','one','test','A','');
    INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options) VALUES('job','a',1,'succeeded','{}')`)
	var metadata map[string]any
	if err := s.db.QueryRow(ctx, "SELECT metadata FROM tracks WHERE id='a'").Scan(&metadata); err != nil {
		t.Fatal(err)
	}
	for _, release := range []string{"A", "B"} {
		exec(`INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match)
 VALUES($1,'job','a',1,'test','https://example.test/release','{"release_date":"2025"}',$2)`, release, object{"release_id": release, "input_fingerprint": agentLookupFingerprint(metadata)})
	}
	single := object{"kind": "metadata", "title": "Edition", "payload": object{"track_id": "a", "metadata_version": 1, "overrides": object{"release_date": "2025"}}}
	call("create_draft", single, "album_release_lock_requires_source")
	digests := map[string]any{}
	for _, entry := range call("get_metadata_suggestions", object{"track_id": "a"}, "")["items"].([]any) {
		c := entry.(map[string]any)
		digests[c["id"].(string)] = c["candidate_digest"]
	}
	changes := object{"release_date": "2025"}
	item := object{"track_id": "a", "metadata_version": 1, "overrides": changes}
	proposal := object{"kind": "metadata_batch", "title": "Edition", "idempotency_key": "edition-key", "payload": object{"items": []object{item}}}
	call("create_draft", proposal, "album_release_lock_requires_source")
	item["source_suggestion_id"], item["source_digest"] = "B", digests["B"]
	call("create_draft", proposal, "album_release_lock_conflict")
	item["source_suggestion_id"] = "A"
	call("create_draft", proposal, "metadata_candidate_changed")
	item["source_digest"] = digests["A"]
	changes["release_date"] = "2024"
	call("create_draft", proposal, "metadata_candidate_changed")
	changes["release_date"] = "2025"
	draft := call("create_draft", proposal, "")
	id := draft["id"].(string)
	session(s.agentPatchDraft, id, `{"version":1,"payload":{"items":[{"track_id":"a","metadata_version":1,"overrides":{"release_date":"2025"}}]}}`, 409)
	session(s.agentApproveDraft, id, `{"version":1,"preview_digest":"wrong"}`, 409)
	body, _ := json.Marshal(object{"version": 1, "preview_digest": draft["preview_digest"]})
	session(s.agentApproveDraft, id, string(body), 200)
	apply := object{"draft_id": id, "version": 1, "idempotency_key": "apply-edition", "preview_digest": "wrong"}
	call("apply_draft", apply, "draft_preview_required")
	apply["preview_digest"] = draft["preview_digest"]
	exec(`UPDATE music_album_release_locks SET release_id='B'`)
	call("apply_draft", apply, "album_release_lock_conflict")
	exec(`UPDATE music_album_release_locks SET release_id='A';
    UPDATE music_provider_suggestions SET status='rejected' WHERE id='A'`)
	call("apply_draft", apply, "metadata_candidate_changed")
	exec(`UPDATE music_provider_suggestions SET status='pending' WHERE id='A'`)
	applied := call("apply_draft", apply, "")
	result := applied["result"].(map[string]any)
	if applied["status"] != "applied" || applied["mcp_revertible"] != true || applied["payload"] != nil || result["track_count"] != float64(1) || result["track_ids"] != nil {
		t.Fatal(applied)
	}
	if retry := call("create_draft", proposal, ""); retry["status"] != "applied" || retry["id"] != id {
		t.Fatal(retry)
	}
	track = call("get_track", object{"track_id": "a"}, "")
	if track["metadata_version"] != float64(2) || track["metadata"].(map[string]any)["origins"].(map[string]any)["release_date"] != "agent_draft" {
		t.Fatal(track)
	}
	call("revert_draft", object{"draft_id": id, "version": 1}, "")
	var count int
	if err := s.db.QueryRow(ctx, `SELECT count(*) FROM track_edit_history WHERE track_id='a' AND note::jsonb->>'source_ref'=$1 AND note::jsonb->>'source' IN ('agent_draft','agent_revert')`, id).Scan(&count); err != nil || count != 2 {
		t.Fatalf("history count=%d: %v", count, err)
	}
	exec(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
    SELECT 'song-'||n,'access','song-'||n,1,1,'a','song','{"title":"Song","status":"available","format":"flac","duration_ms":1000}' FROM generate_series(1,500) n`)
	items := make([]object, 500)
	for i := range items {
		items[i] = object{"track_id": "song-" + strconv.Itoa(i+1), "metadata_version": 1}
	}
	large := object{"kind": "metadata_batch", "title": "Bulk", "payload": object{"items": items, "shared_overrides": object{"tags": []string{"Bulk"}}}}
	summary := call("create_draft", large, "")
	compact, _ := json.Marshal(summary)
	full, _ := json.Marshal(call("get_draft", object{"draft_id": summary["id"]}, ""))
	t.Logf("500 tracks: summary=%d, full=%d bytes", len(compact), len(full))
	if summary["track_count"] != float64(500) || len(compact) > 1024 || len(full) <= len(compact) {
		t.Fatal(summary)
	}
	exec(`DELETE FROM user_library_access WHERE user_id='curator'`)
	call("get_draft", object{"draft_id": id}, "draft_not_found")
	call("create_draft", proposal, "admin_required")
}
