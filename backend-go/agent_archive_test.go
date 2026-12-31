package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"unicode/utf8"
)

func archiveFixture(t *testing.T, s *server) {
	t.Helper()
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(t.Context(), sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO libraries(id,name) VALUES('m','Music'),('x','Other');
 INSERT INTO user_library_access(library_id,user_id,role) VALUES('m','owner','manager');
 INSERT INTO book_libraries(id,name) VALUES('b','Books');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('b','owner','manager');`)

	exec(`INSERT INTO podcast_libraries(id,name) VALUES ('a','A'),('b','B'),('x','Other');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('a','owner'),('b','owner');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Science','{}'),('secret','Secret','{}');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES ('a','show'),('b','show'),('x','secret');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES
 ('one','show','private.mp3',now(),'{"title":"Interview"}'),
 ('two','show','',now(),'{"title":"News","description":"<p>Ocean <em>tide</em></p>"}'),
 ('three','show','',now(),'{"title":"Tide table"}'),
 ('hidden','secret','',now(),'{"title":"Secret tide"}');
 INSERT INTO podcast_episode_transcripts(episode_id,status,raw_segments_json,polished_segments_json,speaker_map_json) VALUES
 ('one','ready','[{"text":"old spelling","start":1}]','[{"text":"High tide","start":1.25,"cluster_id":"c"}]','{"c":"Kai"}'),
 ('two','pending','[{"text":"tide","start":4}]',NULL,'{}');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics)
 SELECT id,lib,'private/'||id,1,1,id,'song',jsonb_build_object('format','mp3','duration_ms',10000,'status',status,'artists',jsonb_build_array('Artist'),'title','Song','album_id','album'),
 jsonb_build_object('kind','synced','lines',(SELECT jsonb_agg(jsonb_build_object('time_ms',1234+(i-6)*100,
 'text',CASE WHEN i=6 THEN repeat('海',300)||'tide'||repeat('浪',300) ELSE 'line' END) ORDER BY i) FROM generate_series(1,11) i))
 FROM (VALUES ('song','m','available'),('secret','x','available'),('missing','m','missing')) t(id,lib,status);
 INSERT INTO books(id,library_id,title,path,authors,sha256,reader_revision,chapters,total_chars)
 VALUES('book','b','Journal','private.txt','[]','abc','rev1','[{"blocks":[{"text":"tide"}]}]',4);
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256)
 VALUES('book',0,'k',1,1,'audio','audio',20000,'mp3',1,0,'Storm','sound');
 INSERT INTO compute_jobs(id,status,book_id,chapter_index,extra_options_json,result_json)
 VALUES('job','completed','book',0,'{"sha256":"sound","start_file_ms":0,"end_file_ms":20000}','{"raw":[{"start":4.5,"text":"tide forecast"}]}');
 INSERT INTO book_personal_items VALUES('memo','owner','book','annotations',
 '{"note":"private tide memo","spine_index":0,"start_block_index":0,"start_char_offset":0}',now());`)
	exec(`INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata)
 SELECT 'bulk-'||i,'show','',now(),jsonb_build_object('title','bulk '||i,'description','bulk '||repeat('水',300))
 FROM generate_series(1,31) i`)
}

func agentReadingRPC(t *testing.T, srv *httptest.Server, token string, stdio bool) func(string, object) []byte {
	t.Helper()
	return func(method string, params object) []byte {
		t.Helper()
		data, _ := json.Marshal(object{"jsonrpc": "2.0", "method": method, "params": params, "id": 1})
		if stdio {
			var out bytes.Buffer
			if err := mcpStdio(bytes.NewReader(data), &out); err != nil {
				t.Fatal(err)
			}
			return out.Bytes()
		}
		r := httptest.NewRequest("POST", "/mcp", bytes.NewReader(data))
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		srv.Config.Handler.ServeHTTP(w, r)
		return w.Body.Bytes()
	}
}

func TestArchiveMCP(t *testing.T) {
	s, _ := readerTestServer(t)
	archiveFixture(t, s)
	const token = "ws_archive_fixture"
	if _, err := s.db.Exec(t.Context(), `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('archive','owner','Archive',$1,now()+interval '1 hour',$2)`, tokenHash(token), agentSupportedScopes); err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(s.handler(t.TempDir()))
	defer srv.Close()
	t.Setenv("WILDSTRING_MCP_URL", srv.URL+"/mcp")
	t.Setenv("WILDSTRING_MCP_TOKEN", token)
	for _, stdio := range []bool{false, true} {
		if _, err := s.db.Exec(t.Context(), "UPDATE go_agent_credentials SET scopes=$1", agentSupportedScopes); err != nil {
			t.Fatal(err)
		}
		rpc := agentReadingRPC(t, srv, token, stdio)
		data := rpc("tools/list", object{})
		var catalog struct{ Result struct{ Tools []object } }
		if err := json.Unmarshal(data, &catalog); err != nil {
			t.Fatal(err)
		}
		t.Logf("stdio=%t tools=%d bytes=%d", stdio, len(catalog.Result.Tools), len(data))
		if len(data) > 70000 {
			t.Fatalf("tools/list exceeded 70000 bytes: %d", len(data))
		}
		if len(catalog.Result.Tools) != 74 {
			t.Fatalf("catalog size = %d", len(catalog.Result.Tools))
		}
		for _, tool := range catalog.Result.Tools {
			switch tool["name"] {
			case "search_archive", "get_media_text", "get_book_text", "get_book_notes", "get_podcast_transcript", "get_personal_library":
				annotations := tool["annotations"].(map[string]any)
				if annotations["readOnlyHint"] != true || annotations["destructiveHint"] != false || annotations["idempotentHint"] != true || annotations["openWorldHint"] != false {
					t.Fatal(annotations)
				}
				schema, _ := json.Marshal(tool["inputSchema"])
				t.Logf("%s schema %d bytes: %s", tool["name"], len(schema), schema)
			}
		}
		// Measure the old task with the candidate IDs already known.
		size := 0
		for name, params := range map[string]object{"search_tracks": {"q": "tide"}, "list_books": {"q": "tide"}, "get_book_detail": {"book_id": "book"}, "get_lyrics_quality": {"track_id": "song"}} {
			data := rpc("tools/call", object{"name": name, "arguments": params})
			if !bytes.Contains(data, []byte(`"structuredContent"`)) || bytes.Contains(data, []byte(`"isError":true`)) {
				t.Fatal(name, string(data))
			}
			size += len(data)
		}
		t.Logf("4 legacy calls: %d bytes", size)
		call := func(args object) string {
			return string(rpc("tools/call", object{"name": "search_archive", "arguments": args}))
		}
		for _, bad := range []object{{}, {"q": 3}, {"q": " "}, {"q": strings.Repeat("海", 201)}, {"q": "a", "limit": 31}, {"q": "a", "limit": 0}, {"q": "a", "limit": nil}, {"q": "a", "kinds": []string{"note", "note"}}, {"q": "a", "kinds": []string{"unknown"}}, {"q": "a", "kinds": nil}, {"q": "a", "extra": 1}} {
			got := call(bad)
			if !strings.Contains(got, `"error":"agent_invalid_input"`) || !strings.Contains(got, `"issues":[{"field":`) {
				t.Fatalf("bad arguments %v: %s", bad, got)
			}
			if bad["q"] == 3 && !strings.Contains(got, `"field":"q"`) {
				t.Fatal(got)
			}
			if bad["q"] == " " {
				t.Logf("invalid q: %d bytes", len(got))
			}
		}
		search := func(args object) archiveResult {
			t.Helper()
			got := call(args)
			var reply struct {
				Result struct {
					StructuredContent struct{ Result archiveResult }
				}
			}
			if err := json.Unmarshal([]byte(got), &reply); err != nil || reply.Result.StructuredContent.Result.Items == nil || strings.Contains(got, "private/") || strings.Contains(got, "private.mp3") {
				t.Fatal(got)
			}
			result := reply.Result.StructuredContent.Result
			t.Logf("stdio=%t archive count=%d bytes=%d", stdio, result.Count, len(got))
			return result
		}
		all := search(object{"q": " TIDE "})
		if !all.NotesIncluded || all.Count != 7 || all.Limit != 12 || all.Truncated {
			t.Fatal(all)
		}
		for _, hit := range all.Items {
			snippet := hit["snippet"].(string)
			if utf8.RuneCountInString(snippet) > 240 || !strings.Contains(strings.ToLower(snippet), "tide") {
				t.Fatal(hit)
			}
			switch hit["kind"] {
			case "podcast":
				if hit["episode_id"] == "two" && snippet != "Ocean tide" {
					t.Errorf("show notes markup: %q", snippet)
				}
				if hit["podcast_id"] != "show" || (hit["episode_id"] == "one" && (hit["start_sec"] != 1.25 || hit["speaker"] != "Kai")) || (hit["episode_id"] != "one" && hit["start_sec"] != nil) {
					t.Fatal(hit)
				}
			case "lyrics":
				if hit["track_id"] != "song" || hit["start_ms"] != float64(1234) || hit["artist"] != "Artist" || hit["album_id"] != "album" {
					t.Fatal(hit)
				}
			case "ebook", "audiobook", "note":
				if hit["book_id"] != "book" {
					t.Fatal(hit)
				}
			default:
				t.Fatal(hit)
			}
		}
		if got := search(object{"q": "old spelling", "kinds": `["podcast"]`}); got.Count != 0 {
			t.Fatal(got)
		}
		if got := search(object{"q": "bulk", "limit": 30}); got.Count != 30 || !got.Truncated {
			t.Fatal(got)
		}
		if _, err := s.db.Exec(t.Context(), "UPDATE go_agent_credentials SET scopes=ARRAY['library:read']"); err != nil {
			t.Fatal(err)
		}
		if got := search(object{"q": "tide"}); got.Count != 4 || got.NotesIncluded {
			t.Fatal(got)
		}
		if got := search(object{"q": "tide", "limit": 1}); got.Count != 1 || !got.Truncated {
			t.Fatal(got)
		}
		if got := call(object{"q": "tide", "kinds": []string{"podcast", "note"}}); !strings.Contains(got, "permission_required") {
			t.Fatal(got)
		}
	}
	r := httptest.NewRequest("POST", "/api/v1/agent/tools/search_archive", strings.NewReader(`{"q":"tide","kinds":["note"]}`))
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	srv.Config.Handler.ServeHTTP(w, r)
	if w.Code != 403 {
		t.Fatal(w.Code, w.Body)
	}
}

func TestArchiveChatReferences(t *testing.T) {
	s, mux := readerTestServer(t)
	archiveFixture(t, s)
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		message := object{"role": "assistant"}
		if bytes.Contains(data, []byte(`"role":"tool"`)) {
			if bytes.Contains(data, []byte("agent_tool_not_available")) || bytes.Contains(data, []byte("permission_required")) || !bytes.Contains(data, []byte("favorites-owner")) {
				t.Error("cookie chat could not read personal library")
			}
			if !bytes.Contains(data, []byte("private tide memo")) {
				t.Error("cookie chat missed personal note")
			}
			message["content"] = "Found it"
		} else {
			for _, name := range []string{"search_archive", "get_media_text", "get_podcast_transcript", "get_personal_library", "get_playlist", "get_book_text", "get_book_notes"} {
				if !bytes.Contains(data, []byte(`"name":"`+name+`"`)) {
					t.Errorf("%s missing from model catalog", name)
				}
			}
			calls := []object{}
			for i, q := range []string{"tide", "tide", "bulk"} {
				args, _ := json.Marshal(object{"q": q, "limit": 5})
				calls = append(calls, object{"id": string(rune('a' + i)), "type": "function", "function": object{"name": "search_archive", "arguments": string(args)}})
			}
			for name, args := range map[string]object{
				"get_playlist":         {"playlist_id": "favorites-owner"},
				"get_personal_library": {"kind": "book_progress"},
				"get_book_text":        {"kind": "ebook", "book_id": "book", "index": 0},
				"get_book_notes":       {"book_id": "book"},
				"get_media_text":       {"kind": "podcasts"},
			} {
				raw, _ := json.Marshal(args)
				calls = append(calls, object{"id": name, "type": "function", "function": object{"name": name, "arguments": string(raw)}})
			}
			message["tool_calls"] = calls
		}
		writeJSON(w, 200, object{"choices": []object{{"message": message}}})
	}))
	defer model.Close()
	call := func(method, path string, body object) string {
		t.Helper()
		data, _ := json.Marshal(body)
		req := httptest.NewRequest(method, "/api/v1/agent/"+path, bytes.NewReader(data))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		req.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != 200 {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body)
		}
		return w.Body.String()
	}
	create := func(path string, body object) string {
		t.Helper()
		var result struct{ ID string }
		if err := json.Unmarshal([]byte(call("POST", path, body)), &result); err != nil {
			t.Fatal(err)
		}
		return result.ID
	}
	connection := create("connections", object{"name": "fixture", "model": "archive", "base_url": model.URL, "stream_output": false})
	chat := "conversations/" + create("conversations", object{"connection_id": connection})
	stream := call("POST", chat+"/messages?stream=1", object{"content": "tide", "max_calls": 2})
	_, finish, ok := strings.Cut(stream, "event: run.finished")
	if !ok || !strings.Contains(finish, "Found it") || !strings.Contains(finish, "private tide memo") {
		t.Fatal(stream)
	}
	history := call("GET", chat, nil)
	var doc struct {
		Messages []struct {
			Hits []object `json:"archive_hits"`
		}
	}
	if json.Unmarshal([]byte(history), &doc) != nil || len(doc.Messages) != 2 || len(doc.Messages[1].Hits) != 6 || !strings.Contains(history, "bulk ") {
		t.Fatal(history)
	}
	if _, err := s.db.Exec(t.Context(), `UPDATE book_audio_files SET hidden=true`); err != nil {
		t.Fatal(err)
	}
	if got := call("GET", chat, nil); strings.Contains(got, "tide forecast") || !strings.Contains(got, "private tide memo") {
		t.Error("hidden chapter survived or reading note disappeared")
	}
	if _, err := s.db.Exec(t.Context(), `UPDATE books SET path=''`); err != nil {
		t.Fatal(err)
	}
	if got := call("GET", chat, nil); strings.Contains(got, "private tide memo") {
		t.Error("deleted ebook still referenced")
	}
	if _, err := s.db.Exec(t.Context(), `DELETE FROM book_library_grants; UPDATE podcast_library_members SET displayed=false; DELETE FROM user_library_access`); err != nil {
		t.Fatal(err)
	}
	if got := call("GET", chat, nil); strings.Contains(got, "private tide memo") || strings.Contains(got, `"snippet"`) {
		t.Fatal(got)
	}
}

func TestArchiveDeduplicateCoordinates(t *testing.T) {
	var refs agentReferences
	refs.addArchiveHits([]map[string]any{{"kind": "ebook", "book_id": "b", "page": 0, "match_kind": "exact"}, {"kind": "ebook", "book_id": "b", "page": 0.0, "match_kind": "semantic"}})
	if len(refs.archiveHits) != 1 {
		t.Fatal(refs.archiveHits)
	}
}
