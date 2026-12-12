package main

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestAgentMusicTools(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','listener'); INSERT INTO libraries(id,name) VALUES('library','Fixture'); INSERT INTO user_library_access(user_id,library_id) VALUES('listener','library')`); err != nil {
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
	owner := user{ID: "owner", Profile: "owner", Enabled: true}
	listener := user{ID: "listener", Profile: "listener", Enabled: true}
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
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('other','Other'); INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,status) VALUES('other-job','other','owner','scan',false,'completed')`); err != nil {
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
	if got := call("get_lyrics_quality", object{"library_id": "library", "track_id": "song"}, listener); len(got["lines"].([]any)) != 1 {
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
