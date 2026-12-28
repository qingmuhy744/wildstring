package main

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAgentMusicTools(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','user'); INSERT INTO libraries(id,name) VALUES('library','Fixture'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','library','manager'); INSERT INTO user_library_access(user_id,library_id) VALUES('listener','library')`); err != nil {
		t.Fatal(err)
	}
	source := t.TempDir()
	if err := os.WriteFile(filepath.Join(source, "new.mp3"), []byte("synthetic"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO music_sources(id,library_id,root) VALUES('source','library',$1)`, source); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile("song.mp3", []byte("synthetic"), 0600); err != nil {
		t.Fatal(err)
	}
	info, err := s.media.Stat("song.mp3")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics) VALUES('song','library','song.mp3',$1,$2,'song','song','{"title":"Fixture","artists":["Artist"],"album_id":"album","duration_ms":1000,"status":"available","format":"mp3"}','{"kind":"plain","source":"embedded","lines":[{"text":"Hello"}]}')`, info.Size(), info.ModTime().UnixNano()); err != nil {
		t.Fatal(err)
	}
	owner := user{ID: "owner", Profile: "owner", editsMusic: true, managesMusic: true, Enabled: true}
	listener := user{ID: "listener", Profile: "user", Enabled: true}
	r := httptest.NewRequest("POST", "/api/v1/agent/tools/call", nil)
	call := func(name string, args object, actor user) map[string]any {
		t.Helper()
		handler, ok := extendedAgentTools[name]
		if !ok {
			t.Fatalf("missing %s", name)
		}
		raw, _ := json.Marshal(args)
		got, err := handler(s, r, actor, raw)
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		data, err := json.Marshal(got)
		if err != nil {
			t.Fatal(err)
		}
		var out map[string]any
		if err = json.Unmarshal(data, &out); err != nil {
			t.Fatal(name, err, string(data))
		}
		return out
	}
	lib := object{"library_id": "library"}
	settings := call("get_import_settings", lib, owner)
	if settings["version"] != float64(1) {
		t.Fatal(settings)
	}
	settings = call("set_import_settings", object{"library_id": "library", "version": 1, "enabled": true, "interval_seconds": 60, "stable_seconds": 120}, owner)
	if settings["version"] != float64(2) {
		t.Fatal(settings)
	}
	discovered := call("discover_imports", lib, owner)
	items := discovered["items"].([]any)
	if len(items) != 1 {
		t.Fatal(discovered)
	}
	item := items[0].(map[string]any)
	if item["state"] != "waiting" {
		t.Fatal(item)
	}
	if got := call("get_intake_item", object{"library_id": "library", "item_id": item["id"]}, owner); got["id"] != item["id"] {
		t.Fatal(got)
	}
	if got := call("list_intake_items", lib, owner); got["total"] != float64(1) {
		t.Fatal(got)
	}
	job := call("submit_library_task", object{"library_id": "library", "kind": "scan", "full": true}, owner)
	id, ok := job["id"].(string)
	if !ok {
		t.Fatal(job)
	}
	if got := call("get_library_task", object{"library_id": "library", "task_id": id}, owner); got["id"] != id {
		t.Fatal(got)
	}
	if got := call("list_library_tasks", lib, owner); got["total"] != float64(1) {
		t.Fatal(got)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('other','Other'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','other','manager'); INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,status) VALUES('other-job','other','owner','scan',false,'completed')`); err != nil {
		t.Fatal(err)
	}
	wrongScope, _ := json.Marshal(object{"library_id": "library", "task_id": "other-job"})
	if _, err := extendedAgentTools["get_library_task"](s, r, owner, wrongScope); err == nil {
		t.Fatal("cross-library task disclosed")
	}

	if got := call("get_lyric_candidates", object{"library_id": "library", "track_id": "song"}, owner); len(got["items"].([]any)) != 0 {
		t.Fatal(got)
	}
	if got := call("list_lyric_scans", lib, owner); got["total"] != float64(0) {
		t.Fatal(got)
	}
	if got := call("get_lyric_scan_settings", object{}, owner); got["version"] != float64(1) {
		t.Fatal(got)
	}
	if got := call("set_lyric_scan_settings", object{"version": 1, "default_profile": "low", "low_seconds": 10, "medium_seconds": 5, "high_seconds": 2}, owner); got["version"] != float64(2) {
		t.Fatal(got)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO source_plugins(id,manifest,package,enabled) VALUES('fixture','{"id":"fixture","name":"Fixture","version":"1.0.0","capabilities":["lyrics"]}','',true)`); err != nil {
		t.Fatal(err)
	}
	if got := call("request_lyrics_lookup", object{"library_id": "library", "track_id": "song"}, owner); got["status"] != "queued" {
		t.Fatal(got)
	}
	scan := call("submit_lyric_scan", object{"library_id": "library", "scope": "library"}, owner)
	scanID, ok := scan["id"].(string)
	if !ok {
		t.Fatal(scan)
	}
	if got := call("get_lyric_scan", object{"library_id": "library", "task_id": scanID}, owner); got["id"] != scanID {
		t.Fatal(got)
	}
	if got := call("control_lyric_scan", object{"library_id": "library", "task_id": scanID, "action": "pause"}, owner); got["status"] != "paused" {
		t.Fatal(got)
	}
	if got := call("list_lyric_scans", lib, owner); got["total"] != float64(1) {
		t.Fatal(got)
	}
	qualityArgs := object{"library_id": "library", "track_id": "song"}
	if got := call("get_lyrics_quality", qualityArgs, listener); len(got["lines"].([]any)) != 1 || got["truncated"] != false || got["omitted_middle_lines"] != float64(0) || got["quality"].(map[string]any)["timeline_monotonic"] != nil {
		t.Fatal(got)
	}
	// A missing timestamp and an out-of-order timestamp only in the omitted
	// middle must affect whole-song metrics without exposing the middle text.
	if _, err = s.db.Exec(ctx, `UPDATE tracks SET lyrics=(SELECT jsonb_build_object('kind','synced','lines',
        jsonb_agg(jsonb_build_object('time_ms',case i when 12 then 1 when 13 then null else i end,
         'text',case i when 14 then ' ' else i::text end,'words',jsonb_build_array(jsonb_build_object('text','hidden'))) ORDER BY i))
        FROM generate_series(1,25) i) WHERE id='song'`); err != nil {
		t.Fatal(err)
	}
	got := call("get_lyrics_quality", qualityArgs, listener)
	lines := got["lines"].([]any)
	quality := got["quality"].(map[string]any)
	if len(lines) != 10 || lines[4].(map[string]any)["text"] != "5" || lines[5].(map[string]any)["text"] != "21" || lines[9].(map[string]any)["text"] != "25" ||
		lines[0].(map[string]any)["word_count"] != float64(1) || lines[0].(map[string]any)["words"] != nil || got["omitted_middle_lines"] != float64(15) || got["truncated"] != true ||
		quality["lines"] != float64(24) || quality["timeline_monotonic"] != false || quality["timed_coverage"] != 23.0/24 {
		t.Fatal(got)
	}
	if got := call("get_loudness", object{"library_id": "library", "track_id": "song"}, listener); got["track_id"] != "song" {
		t.Fatal(got)
	}
	if got := call("get_gain_settings", object{}, listener); got["version"] != float64(0) {
		t.Fatal(got)
	}
	if got := call("set_gain_settings", object{"version": 0, "mode": "track", "preamp_db": 1, "prevent_clipping": true}, listener); got["version"] != float64(1) {
		t.Fatal(got)
	}
	if got := call("adjust_gain", object{"library_id": "library", "track_id": "song", "adjustment": object{"version": 0, "scope": "track", "gain_db": 2}}, listener); got["track_id"] != "song" {
		t.Fatal(got)
	}
	if got := call("request_loudness_analysis", object{"library_id": "library", "track_ids": []string{"song", "song"}}, owner); len(got["items"].([]any)) != 1 {
		t.Fatal(got)
	}
	denied, _ := json.Marshal(lib)
	if _, err := extendedAgentTools["get_import_settings"](s, r, listener, denied); err == nil {
		t.Fatal("listener gained management access")
	}
	if _, err := extendedAgentTools["get_import_settings"](s, r, owner, json.RawMessage(`{"library_id":"library","unexpected":1}`)); err == nil {
		t.Fatal("unknown arguments accepted")
	}
}

func TestAgentMetadataValues(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('listener','listener','x','user'),('owner','owner','x','owner');
        INSERT INTO libraries(id,name) VALUES('lib','Music'),('other','Other'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager'),('owner','other','manager');
        INSERT INTO user_library_access VALUES('listener','lib');
        INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
        ('a','lib','a.flac',1,1,'a','a','{"status":"available","genres":["Jazz"," Jazz ","Blues"],"tags":["首选"],"release_date":"2021-09-01"}'),
        ('b','lib','b.flac',1,1,'b','b','{"status":"available","genres":["Jazz"],"tags":["古风"],"release_date":"2022"}'),
        ('c','lib','c.flac',1,1,'c','c','{"status":"missing","genres":["Pop"]}'),
        ('d','other','d.flac',1,1,'d','d','{"status":"available","genres":["Rock"]}')`)
	if err != nil {
		t.Fatal(err)
	}
	const token = "ws_test_metadata_scope"
	if _, err = s.db.Exec(ctx, `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes)
        VALUES('test','owner','Test',$1,now()+interval '1 hour',ARRAY['library:read','personal:read'])`, tokenHash(token)); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("POST", "/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	s.agentMCP(w, r)
	var catalog struct {
		Result struct {
			Tools []struct {
				Name        string
				InputSchema struct{ Properties map[string]json.RawMessage }
			}
		}
	}
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &catalog) != nil {
		t.Fatalf("MCP list: %d", w.Code)
	}
	found := false
	for _, tool := range catalog.Result.Tools {
		switch tool.Name {
		case "list_metadata_values":
			found = tool.InputSchema.Properties["fields"] != nil
		case "get_lyrics_for_review", "get_book_transcript_for_review":
			t.Fatalf("review tool %s visible to a library-only credential", tool.Name)
		}
	}
	if !found {
		t.Fatal("metadata query fields absent in tools/list")
	}
	owner := user{ID: "owner", Profile: "owner", editsMusic: true, managesMusic: true, Enabled: true}
	for _, name := range []string{"get_lyrics_for_review", "get_book_transcript_for_review"} {
		if _, err = s.agentScopedTool(r, owner, name, json.RawMessage(`{}`)); err != failure(403, "permission_required") {
			t.Fatalf("%s: %v", name, err)
		}
	}
	r = httptest.NewRequest("POST", "/mcp", nil)
	listener := user{ID: "listener", Profile: "user", Enabled: true}
	call := func(raw string) object {
		t.Helper()
		result, err := s.agentScopedTool(r, listener, "list_metadata_values", json.RawMessage(raw))
		if err != nil {
			t.Fatal(err)
		}
		return result.(object)
	}
	result := call(`{}`)
	fields := result["fields"].(object)
	genres := fields["genres"].(object)
	top := genres["items"].([]object)[0]
	if result["tracks_total"] != 2 || len(fields) != 2 || fields["tags"] == nil || genres["total_distinct"] != 2 || top["value"] != "Jazz" || top["count"] != 2 {
		t.Fatal(result)
	}
	result = call(`{"q":"ＢＬＵＥ","fields":["genres","genres"],"limit":200}`)
	genres = result["fields"].(object)["genres"].(object)
	if genres["total_distinct"] != 1 || genres["tracks_with_value"] != 2 || genres["items"].([]object)[0]["value"] != "Blues" {
		t.Fatal(result)
	}
	years := call(`{"fields":["release_year"],"limit":1}`)["fields"].(object)["release_year"].(object)
	if years["truncated"] != true || years["total_distinct"] != 2 || years["items"].([]object)[0]["value"] != "2021" {
		t.Fatal(years)
	}
	for _, tc := range []struct {
		raw    string
		status int
	}{
		{`{"library_id":"other"}`, 404}, {`{"fields":["secret"]}`, 422}, {`{"fields":[]}`, 422}, {`{"limit":201}`, 422},
	} {
		_, err := s.agentScopedTool(r, listener, "list_metadata_values", json.RawMessage(tc.raw))
		if problem, ok := err.(apiError); !ok || problem.status != tc.status {
			t.Fatalf("%s: %v", tc.raw, err)
		}
	}
	if _, err = s.db.Exec(ctx, `DELETE FROM user_library_access WHERE user_id='listener'`); err != nil {
		t.Fatal(err)
	}
	empty := call(`{}`)
	if empty["tracks_total"] != 0 || len(empty["fields"].(object)["genres"].(object)["items"].([]object)) != 0 {
		t.Fatal(empty)
	}
}
