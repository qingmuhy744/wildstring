package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestApprovedLyricRevision(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	u := user{ID: "owner", Profile: "owner", editsMusic: true, managesMusic: true}
	sql := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, args...); err != nil {
			t.Fatal(err)
		}
	}
	sql(`INSERT INTO users(id,username,password_hash,profile) VALUES ('owner','owner','x','owner');
 INSERT INTO libraries(id,name) VALUES('lib','Music'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');`)
	path := filepath.Join(s.media.Name(), "synthetic.mp3")
	if err := os.WriteFile(path, []byte("x"), 0600); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	sql(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,metadata,sort_key,search_text,lyrics)
 VALUES('track','lib','synthetic.mp3',1,$1,'{"title":"Title","artists":["Artist"],"status":"available","format":"mp3","duration_ms":3000}','a','a',
 '{"source":"user","kind":"synced","lines":[{"text":"作词：甲","time_ms":0},{"text":"原文\ntranslation","time_ms":1000,"words":[{"start_ms":1000,"end_ms":1400,"text":"原文"}]}]}')`, info.ModTime().UnixNano())
	sql(`INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash,capabilities_json) VALUES('node','owner','Test','unit','test','{"job_types":["lyrics_align"]}');
 INSERT INTO worker_libraries VALUES('node','lib');`)
	sql(`INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('restricted','owner','limited',$1,now()+interval '1 day',ARRAY['drafts:write','notifications:read'])`, tokenHash("limited"))
	limited := httptest.NewRequest("POST", "/", nil)
	limited.Header.Set("Authorization", "Bearer limited")
	req := httptest.NewRequest("POST", "/", nil)
	var draft, job string
	call := func(fn actorHandler, body any, expected int) object {
		t.Helper()
		raw, _ := json.Marshal(body)
		r := httptest.NewRequest("POST", "/", bytes.NewReader(raw))
		r.SetPathValue("draft", draft)
		r.SetPathValue("track", "track")
		r.SetPathValue("job", job)
		rec := httptest.NewRecorder()
		if err := fn(rec, r, u); err != nil {
			writeError(rec, err)
		}
		if rec.Code != expected {
			t.Fatalf("got %d expected %d, %s", rec.Code, expected, rec.Body.String())
		}
		var out object
		if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		return out
	}
	read := func() (object, string) {
		result, err := s.agentScopedTool(req, u, "get_lyrics_for_review", json.RawMessage(`{"track_id":"track"}`))
		if err != nil {
			t.Fatal(err)
		}
		page := result.(object)
		lines := page["items"].([]lyricReviewLine)
		if len(lines) != 2 || lines[0].Sung || !lines[1].Sung || lines[1].Text != "原文" {
			t.Fatal(page)
		}
		return page, lines[1].LineID
	}
	for _, realign := range []bool{true, false} {
		page, line := read()
		patch := object{"line_id": line, "before": "原文", "after": "新文", "reason": "校对"}
		payload := object{"track_id": "track", "version": page["version"], "source_digest": page["source_digest"], "file_version": page["file_version"], "patches": []object{patch}}
		create := object{"kind": "lyrics_revision", "payload": payload, "evidence": []object{{"source": "fixture", "summary": "示例"}}, "title": "Revision", "idempotency_key": "revision-" + line + "-" + strconv.Itoa(page["version"].(int))}
		raw, _ := json.Marshal(create)
		created, err := s.agentScopedTool(req, u, "create_draft", raw)
		if err != nil {
			t.Fatal(err)
		}
		summary := created.(object)
		draft = summary["id"].(string)
		if summary["payload"] != nil || summary["patch_count"] != 1 {
			t.Fatal(summary)
		}
		repeat, err := s.agentScopedTool(req, u, "create_draft", raw)
		if err != nil || repeat.(object)["id"] != draft {
			t.Fatal("idempotency", err)
		}
		digest := summary["preview_digest"]
		if realign {
			if _, err := s.agentScopedTool(limited, u, "create_draft", raw); err == nil {
				t.Fatal("missing lyrics scope allowed revision creation")
			}
			detailArgs, _ := json.Marshal(object{"draft_id": draft})
			if _, err := s.agentScopedTool(limited, u, "get_draft", detailArgs); err == nil {
				t.Fatal("missing lyrics scope leaked revision")
			}
			for _, tool := range []string{"list_drafts", "list_notifications"} {
				result, err := s.agentScopedTool(limited, u, tool, json.RawMessage(`{}`))
				if err != nil {
					t.Fatal(err)
				}
				data, _ := json.Marshal(result)
				if bytes.Contains(data, []byte(draft)) {
					t.Fatal("private revision leaked via", tool)
				}
			}
			ref := object{"draft_id": draft, "draft_version": 1, "preview_digest": digest}
			input := object{"version": page["version"], "source_digest": page["source_digest"], "file_version": page["file_version"], "revision": ref, "mode": "calibrate"}
			call(s.createLyricsAlignment, input, 409)
			call(s.agentApproveDraft, object{"version": 1, "preview_digest": "wrong"}, 409)
			call(s.agentApproveDraft, object{"version": 1, "preview_digest": digest}, 200)
			apply, _ := json.Marshal(object{"draft_id": draft, "version": 1, "preview_digest": digest, "idempotency_key": "external-use"})
			if _, err = s.agentScopedTool(req, u, "apply_draft", apply); err == nil {
				t.Fatal("MCP bypassed confirmation")
			}
			job = call(s.createLyricsAlignment, input, 202)["job_id"].(string)
			var queued alignmentPayload
			if err = s.db.QueryRow(ctx, "SELECT extra_options_json FROM compute_jobs WHERE id=$1", job).Scan(&queued); err != nil || queued.IDs[0] != line || queued.Text != "[00:01.000]新文" {
				t.Fatal("wrong approved input", err, queued)
			}
			sql(`UPDATE compute_jobs SET status='running',worker_id='node',lease_expires_at=now()+interval '10 minutes' WHERE id=$1`, job)
			output := object{"job_type": "lyrics_align", "lyrics_result": object{"bundle": object{"kind": "synced", "lines": []object{{"text": "新文", "time_ms": 1200, "end_ms": 1600}}}, "line_diagnostics": []object{{"line_id": line, "confidence": .9, "low_confidence": false}}}}
			raw, _ = json.Marshal(output)
			r := httptest.NewRequest(http.MethodPost, "/", bytes.NewReader(raw))
			r.SetPathValue("job_id", job)
			if err = s.transcriptionJobComplete(httptest.NewRecorder(), r, workerIdentity{ID: "node"}); err != nil {
				t.Fatal(err)
			}
			preview := call(s.getLyricsAlignment, nil, 200)
			call(s.applyLyricsAlignment, object{"version": page["version"], "source_digest": page["source_digest"], "file_version": page["file_version"], "strategy": "align", "preview_digest": preview["preview_digest"], "idempotency_key": "apply"}, 200)
		} else {
			call(s.agentAcceptDraft, object{"version": 1, "preview_digest": digest, "idempotency_key": "approve-revision"}, 200)
		}
		detail := call(s.agentGetDraft, nil, 200)
		if detail["status"] != "applied" || detail["revertible"] != true || detail["mcp_revertible"] != false {
			t.Fatal(detail)
		}
		doc := call(s.musicLyricsEditor, nil, 200)
		raw, _ = json.Marshal(doc["effective"])
		if !strings.Contains(string(raw), `新文\ntranslation`) || strings.Contains(string(raw), `"words"`) {
			t.Fatal(string(raw))
		}
		call(s.agentRevertDraft, object{"version": 1}, 200)
		doc = call(s.musicLyricsEditor, nil, 200)
		raw, _ = json.Marshal(doc["effective"])
		if !strings.Contains(string(raw), `原文\ntranslation`) || !strings.Contains(string(raw), `"words"`) {
			t.Fatal(string(raw))
		}
	}
}
