package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAlbumDraftTransportAndVersionChecks(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('curator','curator','x','user');
 INSERT INTO libraries(id,name) VALUES('access','A'),('private','B');
 INSERT INTO user_library_access(user_id,library_id,role) VALUES('curator','access','viewer');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 VALUES('a','access','a.flac',1,1,'a','a','{"title":"A","album":"First","album_artists":["Singer"],"album_id":"one","status":"available","description":"track text"}'),
 ('b','private','b.flac',1,1,'b','b','{"title":"B","album":"Second","album_id":"two","status":"available"}')`)
	if err != nil {
		t.Fatal(err)
	}
	const token = "ws_synthetic_album_credential"
	if _, err = s.db.Exec(ctx, `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('album','curator','test',$1,now()+interval '1 day',ARRAY['drafts:write','drafts:apply','library:read'])`, tokenHash(token)); err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s.registerAgentMCP(mux)
	remote := httptest.NewServer(mux)
	defer remote.Close()
	t.Setenv("WILDSTRING_MCP_URL", remote.URL)
	t.Setenv("WILDSTRING_MCP_TOKEN", token)
	invoke := func(args string) string {
		t.Helper()
		var response strings.Builder
		rpc := `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_draft","arguments":` + args + `}}`
		if err := mcpStdio(strings.NewReader(rpc), &response); err != nil {
			t.Fatal(err)
		}
		return response.String()
	}
	const input = `{"kind":"album_metadata","title":"Description","idempotency_key":"album-test","payload":{"album_id":"one","metadata_version":0,"description":"first draft"}}`
	if got := invoke(strings.Replace(input, "one", "two", 1)); !strings.Contains(got, "admin_required") {
		t.Fatal(got)
	}
	if got := invoke(input); !strings.Contains(got, "admin_required") {
		t.Fatal("read-only album accepted for editing", got)
	}
	if _, err = s.db.Exec(ctx, `UPDATE user_library_access SET role='editor' WHERE user_id='curator' AND library_id='access'`); err != nil {
		t.Fatal(err)
	}
	if got := invoke(strings.Replace(input, "one", "two", 1)); !strings.Contains(got, "album_not_found") {
		t.Fatal(got)
	}
	if got := invoke(strings.Replace(input, `"metadata_version":0,`, "", 1)); !strings.Contains(got, "issues") {
		t.Fatal(got)
	}
	response := invoke(input)
	var envelope struct {
		Result struct {
			Content struct {
				Draft object `json:"result"`
			} `json:"structuredContent"`
		} `json:"result"`
	}
	if err = json.Unmarshal([]byte(response), &envelope); err != nil {
		t.Fatal(err)
	}
	draft := envelope.Result.Content.Draft
	if draft["status"] != "pending" || draft["preview_digest"] == nil || draft["payload"] != nil || draft["before"] != nil {
		t.Fatal(response)
	}
	id := draft["id"].(string)
	if got := invoke(strings.Replace(input, "first draft", "different", 1)); !strings.Contains(got, "draft_idempotency_conflict") {
		t.Fatal(got)
	}
	req := httptest.NewRequest("POST", "/", nil)
	curator := user{ID: "curator", Profile: "user", editsMusic: true}
	if _, _, err = s.agentCreateModelDraft(req, curator, json.RawMessage(input), map[string]bool{}); err != failure(422, "agent_album_not_observed") {
		t.Fatalf("unobserved album was not rejected: %v", err)
	}
	if _, draftID, err := s.agentCreateModelDraft(req, curator, json.RawMessage(strings.Replace(input, "album-test", "model-album", 1)), map[string]bool{"one": true}); err != nil || draftID == "" {
		t.Fatalf("model could not propose a visible album: %v", err)
	}
	call := func(handler actorHandler, body object, code int) object {
		t.Helper()
		data, _ := json.Marshal(body)
		r := httptest.NewRequest("POST", "/", strings.NewReader(string(data)))
		r.SetPathValue("draft", id)
		w := httptest.NewRecorder()
		if err := handler(w, r, curator); err != nil {
			writeError(w, err)
		}
		if w.Code != code {
			t.Fatalf("expected %d, got %d %s", code, w.Code, w.Body.String())
		}
		var doc object
		if err := json.Unmarshal(w.Body.Bytes(), &doc); err != nil {
			t.Fatal(err)
		}
		return doc
	}
	newer := call(s.agentPatchDraft, object{"version": 1, "payload": albumDraftChange{"one", 0, "new draft"}}, 200)
	if got := invoke(input); !strings.Contains(got, id) || !strings.Contains(got, newer["preview_digest"].(string)) {
		t.Fatal(got)
	}
	call(s.agentApproveDraft, object{"version": 2, "preview_digest": draft["preview_digest"]}, 409)
	accepted := call(s.agentAcceptDraft, object{"version": 2, "preview_digest": newer["preview_digest"], "idempotency_key": "album-accept"}, 200)
	if accepted["status"] != "applied" || accepted["revert_values"] != nil {
		t.Fatal(accepted)
	}
	views, err := s.agentCatalogTool(req, curator, "get_album_tracks", agentArguments{AlbumID: "one"})
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := json.Marshal(views)
	if !strings.Contains(string(raw), `"metadata_version":1`) || !strings.Contains(string(raw), `"description":"new draft"`) {
		t.Fatal(string(raw))
	}
	if _, err = s.db.Exec(ctx, `UPDATE music_album_metadata SET description='later edit',version=version+1 WHERE album_id='one'`); err != nil {
		t.Fatal(err)
	}
	call(s.agentRevertDraft, object{"version": 2}, 409)
	if _, err = s.db.Exec(ctx, `DELETE FROM user_library_access WHERE user_id='curator'`); err != nil {
		t.Fatal(err)
	}
	call(s.agentGetDraft, object{}, 404)
}
