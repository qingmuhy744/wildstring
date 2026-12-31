package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBookTranscriptReview(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('editor','editor','x','user');
    INSERT INTO book_libraries(id,name) VALUES('spoken','Audio'),('print','Text');
    INSERT INTO book_library_grants(library_id,user_id,role) VALUES('spoken','editor','editor');
    INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
      ('book','spoken','Book','[]','','','[]',0),('paired','spoken','Paired','[]','','','[]',0),
      ('ref','print','Ref','[]','private.epub','r1','[{"title":"Intro","blocks":[{"text":"First chapter."}]}]',14);
    INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256)
      VALUES('book',0,'audio',0,0,'private.mp3','audio.mp3',10000,'mp3',1,0,'Opening','current');
    INSERT INTO compute_jobs(id,book_id,chapter_index,status,extra_options_json,result_json,created_at) VALUES
      ('job','book',0,'completed','{"sha256":"current","start_file_ms":0,"end_file_ms":10000}',
       '{"raw":[{"start":0,"end":1,"text":"Old","speaker":"A","embedding":"secret"}]}',now()-interval '1 minute'),
      ('old','book',0,'completed','{"sha256":"other","start_file_ms":0,"end_file_ms":10000}',
       '{"raw":[{"start":0,"end":1,"text":"Wrong edition"}]}',now())`)
	const token = "ws_synthetic_book_review"
	exec(`INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('key','editor','test',$1,now()+interval '1 day',ARRAY['library:read','drafts:write','drafts:apply','notifications:read'])`, tokenHash(token))
	mux := http.NewServeMux()
	s.registerAgentMCP(mux)
	remote := httptest.NewServer(mux)
	defer remote.Close()
	t.Setenv("WILDSTRING_MCP_URL", remote.URL)
	t.Setenv("WILDSTRING_MCP_TOKEN", token)
	call := func(name string, input object, expected string) object {
		t.Helper()
		data, _ := json.Marshal(object{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": object{"name": name, "arguments": input}})
		var out strings.Builder
		if err := mcpStdio(strings.NewReader(string(data)), &out); err != nil {
			t.Fatal(err)
		}
		var wire struct {
			Result struct {
				IsError           bool
				StructuredContent struct{ Result object }
			}
		}
		body := out.String()
		if json.Unmarshal([]byte(body), &wire) != nil || wire.Result.IsError != (expected != "") || !strings.Contains(body, expected) || expected == "" && wire.Result.StructuredContent.Result == nil ||
			strings.Contains(body, "private.") || strings.Contains(body, "secret") || strings.Contains(body, "revert_values") {
			t.Fatalf("%s want %q: %s", name, expected, body)
		}
		return wire.Result.StructuredContent.Result
	}
	exec(`UPDATE book_library_grants SET displayed=false WHERE library_id='spoken'`)
	for _, tool := range []string{"list_books", "list_book_libraries"} {
		if page := call(tool, object{}, ""); page["total"] != float64(0) {
			t.Fatalf("hidden library in %s: %v", tool, page)
		}
	}
	exec(`UPDATE book_library_grants SET displayed=true WHERE library_id='spoken'`)
	if page := call("list_books", object{}, ""); page["total"] != float64(2) {
		t.Fatal(page)
	}
	read := object{"book_id": "book", "transcript_chapter": 0}
	call("get_book_detail", read, "permission_required")
	exec(`UPDATE go_agent_credentials SET scopes=scopes||ARRAY['books:review']`)
	call("get_book_detail", read, "permission_required")
	exec(`UPDATE go_agent_credentials SET scopes=scopes||ARRAY['books:text']`)
	first := call("get_book_detail", read, "")
	if first["job_id"] != "job" || first["items"].([]any)[0].(map[string]any)["speaker"] != "A" {
		t.Fatal(first)
	}
	read["transcript_offset"] = 1
	call("get_book_detail", read, "issues")
	read["transcript_offset"] = 0
	read["reference_book_id"] = "ref"
	call("get_book_detail", read, "book_not_found")
	exec(`INSERT INTO book_library_grants(library_id,user_id) VALUES('print','editor')`)
	ref := call("get_book_detail", read, "")["reference"].(map[string]any)
	read["reference_spine"], read["reference_revision"] = 0, ref["reference_revision"]
	call("get_book_detail", read, "issues")
	read["job_id"], read["transcript_version"] = first["job_id"], first["transcript_version"]
	if sample := call("get_book_detail", read, "")["reference"].(map[string]any); sample["text"] != "First chapter." {
		t.Fatal(sample)
	}
	exec(`INSERT INTO book_reading_progress VALUES('ref','editor','{"spine_index":0,"completed":false}',1,'s','d',1);
        UPDATE books SET chapters=chapters||'[{"blocks":[{"text":"ending"}]}]' WHERE id='ref'`)
	read["reference_spine"] = 1
	for _, tool := range []string{"get_book_detail", "get_book_transcript_for_review"} {
		resp := call(tool, read, "")["reference"].(map[string]any)
		if resp["spoiler_protected"] != true || resp["hint"] != agentSpoilerHint || resp["text"] != nil || resp["progress_boundary"].(map[string]any)["redacted"] != true {
			t.Fatal(resp)
		}
		read["allow_spoilers"] = true
		if got := call(tool, read, "")["reference"].(map[string]any)["text"]; got != "ending" {
			t.Fatal(got)
		}
		delete(read, "allow_spoilers")
	}
	read["reference_spine"] = 0
	patch := object{"index": 0, "text": "New"}
	payload := object{"book_id": "book", "job_id": "job", "chapter_index": 0, "transcript_version": 1, "patches": []object{patch}, "reference_book_id": "ref", "reference_revision": ref["reference_revision"]}
	proposal := object{"kind": reviewKindBookTranscript, "title": "Correction", "payload": payload, "idempotency_key": "review-book-1", "evidence": []object{{"source": "reference", "summary": "fix"}}}
	patch["start"] = 0
	call("create_draft", proposal, "issues")
	delete(patch, "start")
	draft := call("create_draft", proposal, "")
	if draft["status"] != "pending" || draft["patch_count"] != float64(1) || draft["before"] != nil {
		t.Fatal(draft)
	}
	id := draft["id"].(string)
	req := httptest.NewRequest("POST", "/", strings.NewReader(`{"version":1}`))
	req.SetPathValue("draft", id)
	editor := user{ID: "editor", Profile: "user", editsBooks: true}
	if err := s.agentApproveDraft(httptest.NewRecorder(), req, editor); err != failure(409, "draft_preview_required") {
		t.Fatal(err)
	}
	exec(`INSERT INTO go_agent_application_policies VALUES('editor','automatic',ARRAY['book_transcript_review'],1);
    UPDATE books SET sha256='r2' WHERE id='ref'`)
	apply := object{"draft_id": id, "version": 1, "idempotency_key": "book-apply", "preview_digest": draft["preview_digest"]}
	call("apply_draft", apply, "reader_edition_changed")
	exec(`UPDATE books SET sha256='r1' WHERE id='ref';
    UPDATE go_agent_credentials SET scopes=array_remove(scopes,'books:review')`)
	call("apply_draft", apply, "permission_required")
	for _, tool := range []string{"list_notifications", "list_drafts"} {
		if got := call(tool, object{}, ""); got["total"] != float64(0) {
			t.Fatal(got)
		}
	}
	exec(`UPDATE go_agent_credentials SET scopes=scopes||ARRAY['books:review']`)
	applied := call("apply_draft", apply, "")
	if applied["status"] != "applied" || applied["mcp_revertible"] != true {
		t.Fatal(applied)
	}
	if retry := call("create_draft", proposal, ""); retry["id"] != id || retry["status"] != "applied" {
		t.Fatal(retry)
	}
	call("get_book_detail", read, "book_transcript_conflict")
	delete(proposal, "idempotency_key")
	call("create_draft", proposal, "book_transcript_conflict")
	payload["transcript_version"] = 2
	patch["text"] = "Later"
	next := call("create_draft", proposal, "")
	if next["status"] != "applied" {
		t.Fatal(next)
	}
	undo := object{"draft_id": id, "version": 1}
	call("revert_draft", undo, "draft_revert_conflict")
	exec(`UPDATE book_audio_files SET book_id='paired' WHERE book_id='book';
    UPDATE compute_jobs SET book_id='paired' WHERE book_id='book';
    DELETE FROM book_library_grants WHERE library_id='print'`)
	call("revert_draft", object{"draft_id": next["id"], "version": 1}, "")
	current := call("get_book_detail", object{"book_id": "paired", "transcript_chapter": 0}, "")
	if current["items"].([]any)[0].(map[string]any)["text"] != "New" || current["transcript_version"] != float64(4) {
		t.Fatal(current)
	}
	var original string
	if err := s.db.QueryRow(ctx, `SELECT result_json->'raw'->0->>'text' FROM compute_jobs WHERE id='job'`).Scan(&original); err != nil || original != "Old" {
		t.Fatal(original, err)
	}
	// Retain the global scope through a different library while losing this book.
	exec(`DELETE FROM book_library_grants WHERE library_id='spoken';
		INSERT INTO book_library_grants(library_id,user_id,role) VALUES('print','editor','editor')`)
	call("get_draft", object{"draft_id": id}, "draft_not_found")
	call("get_book_detail", object{"book_id": "paired", "transcript_chapter": 0}, "book_not_found")
}
