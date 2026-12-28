package main

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPodcastReviewPermissionsVersionsAndUndo(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	u := user{ID: "owner", Profile: "owner", editsPodcasts: true}
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner');
	INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Example','{}');
	INSERT INTO podcast_directory_members(library_id,user_id,role) VALUES('family','owner','manager');
 INSERT INTO podcast_publications(show_id,library_id,title) SELECT id,'family',title FROM podcast_shows;
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES('episode','show','episode.mp3',now(),'{"title":"Interview"}');
	INSERT INTO podcast_episode_transcripts(episode_id,status,segment_count,speaker_count,raw_segments_json,polished_segments_json,speaker_map_json)
	VALUES('episode','ready',2,1,'[{"text":"Original"}]',
	'[{"start":0,"end":1,"chunk":1,"speaker":"A","text":"Intro"},{"start":1,"end":2,"chunk":1,"speaker":"A","text":"Question"}]','{"1:A":"Old"}')`)
	if err != nil {
		t.Fatal(err)
	}
	_, err = s.db.Exec(ctx, `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('limited','owner','limited',$1,now()+interval '1 day',ARRAY['drafts:write','notifications:read'])`, tokenHash("limited"))
	if err != nil {
		t.Fatal(err)
	}
	limited := httptest.NewRequest("POST", "/", nil)
	limited.Header.Set("Authorization", "Bearer limited")
	req := httptest.NewRequest("POST", "/", nil)
	create := json.RawMessage(`{"kind":"podcast_transcript_review","title":"Opening","idempotency_key":"opening-1","payload":{"episode_id":"episode","review_scope":"partial","transcript_version":1,"speaker_aliases":[{"cluster_id":"1:A","speaker":"Host"}],"patches":[{"index":1,"speaker":"Guest","text":"Answer"}]},"evidence":[{"source":"Episode","summary":"Introduction"}]}`)
	created, err := s.agentScopedTool(req, u, "create_draft", create)
	if err != nil {
		t.Fatal(err)
	}
	draft := created.(object)
	if draft["status"] != "pending" || draft["payload"] != nil || draft["before"] != nil || draft["patch_count"] != float64(1) || draft["alias_count"] != float64(1) {
		t.Fatal(draft)
	}
	id := draft["id"].(string)
	detail, _ := json.Marshal(object{"draft_id": id})
	for tool, arguments := range map[string]json.RawMessage{"get_draft": detail, "create_draft": create} {
		if _, err = s.agentScopedTool(limited, u, tool, arguments); err == nil {
			t.Fatalf("%s allowed without library:manage", tool)
		}
	}
	for _, tool := range []string{"list_notifications", "list_drafts"} {
		result, err := s.agentScopedTool(limited, u, tool, json.RawMessage(`{}`))
		if err != nil {
			t.Fatal(err)
		}
		data, _ := json.Marshal(result)
		if strings.Contains(string(data), id) {
			t.Fatalf("%s exposed private review", tool)
		}
	}
	call := func(handler actorHandler, body object, code int) {
		t.Helper()
		raw, _ := json.Marshal(body)
		r := httptest.NewRequest("POST", "/", strings.NewReader(string(raw)))
		r.SetPathValue("draft", id)
		rec := httptest.NewRecorder()
		if err := handler(rec, r, u); err != nil {
			writeError(rec, err)
		}
		if rec.Code != code {
			t.Fatalf("want %d, got %d %s", code, rec.Code, rec.Body.String())
		}
	}
	call(s.agentApproveDraft, object{"version": 1}, 409)
	accept := object{"version": 1, "idempotency_key": "accept-1", "preview_digest": "stale"}
	call(s.agentAcceptDraft, accept, 409)
	accept["preview_digest"] = draft["preview_digest"]
	call(s.agentAcceptDraft, accept, 200)
	call(s.agentAcceptDraft, accept, 200)
	retry, err := s.agentScopedTool(req, u, "create_draft", create)
	if err != nil || retry.(object)["status"] != "applied" || retry.(object)["id"] != id {
		t.Fatal("retry", err, retry)
	}
	read := func(version int, first, second, text string) {
		t.Helper()
		result, err := s.agentScopedTool(req, u, "get_podcast_transcript", json.RawMessage(`{"episode_id":"episode"}`))
		if err != nil {
			t.Fatal(err)
		}
		state := result.(object)
		lines := state["items"].([]object)
		if state["transcript_version"] != version || lines[0]["cluster_id"] != "1:A" || lines[0]["speaker"] != first || lines[1]["speaker"] != second || lines[1]["text"] != text {
			t.Fatal(state)
		}
	}
	read(2, "Host", "Guest", "Answer")
	if _, err := s.agentScopedTool(req, u, "create_draft", json.RawMessage(strings.Replace(string(create), "opening-1", "late-draft", 1))); err == nil {
		t.Fatal("stale review accepted")
	}
	call(s.agentRevertDraft, object{"version": 1}, 200)
	read(3, "Old", "Old", "Question")
	if _, err := s.db.Exec(ctx, `INSERT INTO go_agent_application_policies VALUES('owner','automatic',ARRAY['podcast_transcript_review'],1)`); err != nil {
		t.Fatal(err)
	}
	complete := json.RawMessage(`{"kind":"podcast_transcript_review","title":"Checked","payload":{"episode_id":"episode","review_scope":"complete","transcript_version":3},"evidence":[{"source":"Interview","summary":"Full episode"}]}`)
	review, err := s.agentScopedTool(req, u, "create_draft", complete)
	if err != nil || review.(object)["status"] != "applied" {
		t.Fatal(review, err)
	}
	id = review.(object)["id"].(string)
	if _, err = s.db.Exec(ctx, `UPDATE podcast_episode_transcripts SET transcript_version=5 WHERE episode_id='episode'`); err != nil {
		t.Fatal(err)
	}
	call(s.agentRevertDraft, object{"version": 1}, 409)
	var original string
	if err := s.db.QueryRow(ctx, `SELECT raw_segments_json->0->>'text' FROM podcast_episode_transcripts WHERE episode_id='episode'`).Scan(&original); err != nil || original != "Original" {
		t.Fatal("ASR result changed", err)
	}
}
