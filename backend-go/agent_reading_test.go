package main

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAgentReadingMCP(t *testing.T) {
	s, _ := readerTestServer(t)
	archiveFixture(t, s)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(t.Context(), sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	const token = "ws_reading_fixture"
	exec(`INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('reader','listener','Reading',$1,now()+interval '1 hour',ARRAY['library:read'])`, tokenHash(token))
	exec(`INSERT INTO user_library_access(user_id,library_id,role) VALUES('listener','m','viewer');
    UPDATE tracks SET lyrics=jsonb_set(lyrics,'{layers}','{"translation":[{"time_ms":23,"text":"独立层"}]}') WHERE id='song';
    INSERT INTO user_track_state(user_id,track_id,loved,play_count,last_played_at) VALUES('listener','song',true,12,now());
    INSERT INTO book_library_grants(library_id,user_id) VALUES('b','listener');
    INSERT INTO podcast_library_members(library_id,user_id) VALUES('a','listener'),('b','listener');
    INSERT INTO podcast_progress VALUES('listener','one',1,'session','device',1,15,120,false,now());
    UPDATE podcast_episodes SET metadata=jsonb_set(metadata,'{description}',to_jsonb(repeat('海',4001)||'末尾🌈')) WHERE id='two';
    UPDATE podcast_episode_transcripts SET polished_segments_json=polished_segments_json||'[{"text":"End","start":2,"end":3,"speaker_override":"Guest"}]' WHERE episode_id='one';
    UPDATE books SET chapters='[{"title":"First","blocks":[{"text":"first block"},{"text":"second block"}]},{"title":"Next","blocks":[{"text":"spoiler ebook"}]}]' WHERE id='book';
    INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars)
    VALUES('pdf','b','PDF','[]','gdrive/private.pdf',repeat('a',64),'[{},{}]',42);
    INSERT INTO book_personal_items VALUES
     ('mark','listener','book','bookmarks','{"note":"my bookmark","kind":"audio","chapter_index":0,"position_ms":123}',now()),
     ('annotation','listener','book','annotations','{"note":"my annotation","spine_index":0}',now());
    INSERT INTO book_pdf_stickies VALUES('pdf','listener',repeat('a',64),0,gen_random_uuid(),0.2,0.3,'sticky note','[]',1);
    INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,version,strokes_json) VALUES('pdf','listener',repeat('a',64),0,2,'[{}]'),('pdf','listener',repeat('a',64),1,3,'[{}]');
    INSERT INTO book_pdf_ink_notes(book_id,user_id,sha256,page,language,ink_version,recognized_text,manual_text,updated_at)
      VALUES('pdf','listener',repeat('a',64),0,'en',2,'recognition','my correction',3),('pdf','listener',repeat('a',64),1,'en',2,'stale text',NULL,4);
    INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256)
      VALUES('book',1,'next',1,1,'file','file',20000,'mp3',1,20000,'Later','next');
    INSERT INTO compute_jobs(id,status,book_id,chapter_index,extra_options_json,result_json)
      VALUES('next','completed','book',1,'{"sha256":"next","start_file_ms":0,"end_file_ms":20000}','{"raw":[{"start":0,"end":1,"text":"spoiler audio","embedding":"sensitive"}]}');`)
	if err := s.media.MkdirAll("cache/pdf-text", 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile("cache/pdf-text/"+strings.Repeat("a", 64)+".json", []byte(`["前文🌈","spoiler PDF"]`), 0600); err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(s.handler(t.TempDir()))
	defer srv.Close()
	t.Setenv("WILDSTRING_MCP_URL", srv.URL+"/mcp")
	t.Setenv("WILDSTRING_MCP_TOKEN", token)
	for _, stdio := range []bool{false, true} {
		rpc := agentReadingRPC(t, srv, token, stdio)
		call := func(name string, args object, want string) object {
			t.Helper()
			data := rpc("tools/call", object{"name": name, "arguments": args})
			var wire struct {
				Result struct {
					IsError           bool
					StructuredContent struct{ Result object }
				}
			}
			body := string(data)
			if json.Unmarshal(data, &wire) != nil || wire.Result.IsError != (want != "") || !strings.Contains(body, want) || (want == "" && wire.Result.StructuredContent.Result == nil) {
				t.Fatalf("%s %v expected %q, got %s", name, args, want, body)
			}
			for _, private := range []string{"private.", "private/", "private tide memo", "sensitive", "device_id", "session_id", "stale text"} {
				if strings.Contains(body, private) {
					t.Fatalf("leaked %q from %s", private, name)
				}
			}
			if name == "get_media_text" || name == "get_book_text" {
				t.Logf("stdio=%t %s %v %s %d bytes", stdio, name, args["kind"], want, len(data))
			}
			return wire.Result.StructuredContent.Result
		}
		exec(`UPDATE go_agent_credentials SET scopes=ARRAY['library:read'];
          DELETE FROM book_reading_progress; DELETE FROM book_listening_progress;
          UPDATE book_library_grants SET displayed=true;
          UPDATE podcast_library_members SET displayed=true`)
		catalog := string(rpc("tools/list", object{}))
		for _, private := range []string{"get_book_notes", "get_book_text", "get_personal_library", "get_playlist", "list_podcast_transcripts"} {
			if strings.Contains(catalog, `"name":"`+private+`"`) {
				t.Fatalf("ungranted %s", private)
			}
		}
		media := func(kind, id string, offset, limit int) object {
			t.Helper()
			a := object{"kind": kind, "offset": offset, "limit": limit}
			if id != "" {
				a["id"] = id
			}
			return call("get_media_text", a, "")
		}
		first := func(p object) map[string]any { return p["items"].([]any)[0].(map[string]any) }
		if p := media("podcasts", "", 0, 1); p["total"] != 1.0 || first(p)["podcast_id"] != "show" {
			t.Fatal(p)
		}
		if p := media("episodes", "show", 0, 3); p["total"] != 34.0 || p["next_offset"] != 3.0 {
			t.Fatal(p)
		}
		if p := media("show_notes", "two", 4001, 30); p["text"] != "末尾🌈" || p["has_more"] != false {
			t.Fatal(p)
		}
		if p := media("show_notes", "two", 0, 4000); p["next_offset"] != 4000.0 || p["total"] != 4004.0 {
			t.Fatal(p["total"])
		}
		if layers := media("lyrics", "song", 0, 1)["layers"].(map[string]any); first(layers["translation"].(map[string]any))["time_ms"] != 23.0 {
			t.Fatal(layers)
		}
		if p := media("lyrics", "song", 5, 1); first(p)["time_ms"] != 1234.0 || !strings.Contains(first(p)["text"].(string), "tide") {
			t.Fatal(p)
		}
		for _, kind := range []string{"ebook_toc", "audiobook_toc"} {
			if p := media(kind, "book", 1, 1); p["total"] != 2.0 || p["has_more"] != false {
				t.Fatal(p)
			}
		}
		call("get_media_text", object{"kind": "lyrics", "id": "song", "limit": 101}, `"field":"limit"`)
		call("get_media_text", object{"kind": "lyrics", "id": "secret"}, "track_not_found")
		call("get_media_text", object{"kind": "lyrics", "id": "missing"}, "track_not_found")
		call("get_media_text", object{"kind": "episodes", "id": "secret"}, "podcast_not_found")
		call("get_media_text", object{"kind": "show_notes", "id": "hidden"}, "podcast_episode_not_found")
		p := call("get_podcast_transcript", object{"episode_id": "one", "limit": 1}, "")
		if first(p)["speaker"] != "Kai" || first(p)["start"] != 1.25 || p["has_more"] != true {
			t.Fatal(p)
		}
		if second := first(call("get_podcast_transcript", object{"episode_id": "one", "offset": 1, "transcript_version": p["transcript_version"]}, "")); second["speaker"] != "Guest" || second["end"] != 3.0 {
			t.Fatal(second)
		}
		call("get_podcast_transcript", object{"episode_id": "one", "transcript_version": 42}, "podcast_transcript_conflict")
		call("get_podcast_transcript", object{"episode_id": "two"}, "podcast_transcript_not_found")
		if tr := call("get_track", object{"track_id": "song"}, ""); tr["play_count"] != nil || tr["loved"] != nil || tr["last_played_at"] != nil {
			t.Fatal(tr)
		}
		call("get_personal_library", object{"kind": "podcast_progress"}, "permission_required")
		call("get_playlist", object{"playlist_id": "favorites-listener"}, "permission_required")
		call("get_book_notes", object{"book_id": "book"}, "permission_required")
		call("get_book_text", object{"book_id": "book", "kind": "ebook", "index": 0, "allow_spoilers": true}, "permission_required")
		call("search_archive", object{"q": "spoiler", "kinds": []string{"ebook"}}, "permission_required")
		exec(`UPDATE go_agent_credentials SET scopes=ARRAY['notes:read']`)
		if notes := call("get_book_notes", object{"book_id": "book"}, ""); notes["total"] != 2.0 {
			t.Fatal(notes)
		}
		if notes := call("get_book_notes", object{"book_id": "pdf"}, ""); notes["total"] != 2.0 || first(notes)["text"] != "my correction" || notes["items"].([]any)[1].(map[string]any)["text"] != "sticky note" {
			t.Fatal(notes)
		}
		call("get_book_text", object{"book_id": "book", "kind": "ebook", "index": 0}, "permission_required")
		exec(`UPDATE go_agent_credentials SET scopes=ARRAY['library:read','books:text','personal:read']`)
		call("get_book_notes", object{"book_id": "book"}, "permission_required")
		if p := call("get_personal_library", object{"kind": "podcast_progress"}, ""); first(p)["position_seconds"] != 15.0 {
			t.Fatal(p)
		}
		if p := call("get_personal_library", object{"kind": "history"}, ""); first(p)["play_count"] != 12.0 {
			t.Fatal(p)
		}
		if p := call("get_playlist", object{"playlist_id": "favorites-listener"}, ""); first(p)["id"] != "song" {
			t.Fatal(p)
		}
		book := func(kind string, index int, allow bool) object {
			t.Helper()
			id := "book"
			if kind == "pdf" {
				id = "pdf"
			}
			args := object{"book_id": id, "kind": kind, "index": index, "limit": 1}
			if allow {
				args["allow_spoilers"] = true
			}
			return call("get_book_text", args, "")
		}
		if got := first(book("ebook", 1, false))["text"]; got != "spoiler ebook" {
			t.Fatal(got)
		}
		exec(`INSERT INTO book_reading_progress VALUES('book','listener','{"spine_index":0,"completed":false,"device_id":"sensitive"}',1,'s','d',1),('pdf','listener','{"spine_index":0,"completed":false}',1,'s','d',1)`)
		if p := book("audiobook", 0, false); p["spoiler_protected"] != true || p["total"] != 0.0 {
			t.Fatal(p)
		}
		exec(`INSERT INTO book_listening_progress VALUES('book','listener','{"chapter_index":0,"completed":false}',1,'s','d',1)`)
		if p := call("get_personal_library", object{"kind": "book_progress", "id": "book"}, ""); first(p)["reading_progress"] == nil || first(p)["listening_progress"] == nil {
			t.Fatal(p)
		}
		if p := book("ebook", 0, false); p["has_more"] != true || first(p)["text"] != "first block" {
			t.Fatal(p)
		}
		if p := book("pdf", 0, false); p["text"] != "前" {
			t.Fatal(p)
		}
		if p := book("audiobook", 0, false); first(p)["start"] != 4.5 {
			t.Fatal(p)
		}
		for _, kind := range []string{"ebook", "audiobook", "pdf"} {
			if p := book(kind, 1, false); p["spoiler_protected"] != true || p["progress_boundary"].(map[string]any)["redacted"] != nil || p["hint"] != agentSpoilerHint || p["total"] != 0.0 {
				t.Fatal(p)
			}
			if p := book(kind, 1, true); p["spoiler_protected"] == true || p["total"] == 0.0 {
				t.Fatal(p)
			}
		}
		if p := call("search_archive", object{"q": "spoiler"}, ""); p["count"] != 0.0 || p["spoiler_protected"] != true || p["hint"] != agentSpoilerHint {
			t.Fatal(p)
		}
		if p := call("search_archive", object{"q": "spoiler", "allow_spoilers": true}, ""); p["count"] != 3.0 {
			t.Fatal(p)
		}
		exec(`UPDATE go_agent_credentials SET scopes=ARRAY['library:read','books:text']`)
		if p := book("ebook", 1, false); p["spoiler_protected"] != true || p["progress_boundary"].(map[string]any)["redacted"] != true || len(p["progress_boundary"].(map[string]any)) != 1 {
			t.Fatal(p)
		}
		if p := call("search_archive", object{"q": "spoiler"}, ""); p["count"] != 0.0 || p["spoiler_protected"] != true || p["progress_boundaries"] != nil {
			t.Fatal(p)
		}
		exec(`UPDATE book_reading_progress SET state=state||'{"completed":true}'; UPDATE book_listening_progress SET state=state||'{"completed":true}'`)
		if got := first(book("audiobook", 1, false))["text"]; got != "spoiler audio" {
			t.Fatal(got)
		}
		if got := first(book("ebook", 1, false))["text"]; got != "spoiler ebook" {
			t.Fatal(got)
		}
		exec(`UPDATE book_library_grants SET displayed=false; UPDATE podcast_library_members SET displayed=false`)
		call("get_book_text", object{"kind": "ebook", "index": 1, "book_id": "book", "allow_spoilers": true}, "book_not_found")
		call("get_podcast_transcript", object{"episode_id": "one"}, "podcast_transcript_not_found")
	}
}
