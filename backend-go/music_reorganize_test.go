package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5"
)

func TestMusicReorganize(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	source := t.TempDir()
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('viewer','viewer','x','user');
	  INSERT INTO sessions VALUES($1,'owner',now()+interval '1 hour'),($2,'viewer',now()+interval '1 hour');
	  INSERT INTO libraries(id,name) VALUES('music','Music'),('drive','Drive');
	  INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','music','manager'),('viewer','music','viewer'),('owner','drive','manager');
	  INSERT INTO drive_accounts(id,name,scope_mode,client_id) VALUES('cloud','Cloud','drive_file','example');
	  INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name) VALUES('drive','cloud','root','Drive');
	  INSERT INTO music_sources(id,library_id,root) VALUES('src','music',$3)`, tokenHash("owner"), tokenHash("viewer"), source)
	mux := http.NewServeMux()
	s.registerMusicManagement(mux)
	s.registerMusicBatch(mux)
	s.registerMusicEdits(mux)
	s.registerMusicFiles(mux)
	call := func(method, path, body string, status int) map[string]any {
		t.Helper()
		r := httptest.NewRequest(method, "/api/v1/manage/"+path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("X-Wildstring-Library", "music")
		who := "owner"
		if status == 403 {
			who = "viewer"
		}
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s: %d %s", method, path, w.Code, w.Body.String())
		}
		var doc map[string]any
		if status != 204 {
			if err := json.Unmarshal(w.Body.Bytes(), &doc); err != nil {
				t.Fatal(err)
			}
		}
		return doc
	}
	const folders = "metadata/folders"
	const preview = "reorganize-files/preview"
	call("POST", preview, "{}", 403)
	call("POST", preview+"?library_id=drive", "{}", 409)
	call("POST", preview, `{"folder":"../src"}`, 422)
	call("POST", "jobs", `{"kind":"reorganize"}`, 422)
	write := func(path string, data []byte) os.FileInfo {
		t.Helper()
		if err := s.media.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := s.media.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
		info, err := s.media.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		return info
	}
	add := func(id, path, title, album string) os.FileInfo {
		t.Helper()
		info := write(path, []byte("synthetic "+id))
		exec(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		  VALUES($1,'music',$2,$3,$4,'','',jsonb_build_object('status','available','artists',array['Artist'],'album_artists',array['Artist'],
		  'album',$5,'album_id',$5,'title',$6,'track_number',1,'duration_ms',500,'format','mp3'))`, id, path, info.Size(), info.ModTime().UnixNano(), album, title)
		return info
	}
	root := filepath.Join("imported", importID("music"))
	old := add("one", "flat/one.mp3", "First", "Record")
	write("flat/one.lrc", []byte("[00:01.00]first"))
	add("two", "flat/two.mp3", "Second", "Record")
	add("three", "flat/three.mp3", "Third", "Another")
	write("flat/.wildstring/manifest.json", []byte("{}"))
	write("flat/.wildstring/lyrics/"+strings.Repeat("a", 64)+".lrc", []byte("old"))
	if err := os.Link(filepath.Join(s.media.Name(), "flat/one.mp3"), filepath.Join(source, "original.mp3")); err != nil {
		t.Fatal(err)
	}
	exec(`INSERT INTO user_track_state(user_id,track_id,loved,play_count) VALUES('owner','one',true,9);
	 INSERT INTO playlists(id,user_id,name) VALUES('list','owner','Test');
	 INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES('list','one',0);
	 INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,track_id) VALUES('src','original.mp3',1,2,'imported','one')`)
	add("missing", "other/none.mp3", "Song", "")
	add("fallback", "other/name.mp3", "from file", "Album")
	exec(`UPDATE tracks SET metadata=metadata || '{"title_source":"filename"}' WHERE id='fallback'`)
	add("duplicate1", "other/a.mp3", "Collision", "Album")
	add("duplicate2", "other/b.mp3", "Collision", "Album")
	add("occupied", "other/taken.mp3", "Taken", "Album")
	taken := filepath.Join(root, "Artist/Album/CD01/01 - Taken.mp3")
	write(taken, []byte("protected"))
	add("reserved", "other/reserved.mp3", "Reserved", "Album")
	exec(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 VALUES('offline','music',$1,10,1,'','','{"status":"missing"}')`, filepath.Join(root, "Artist/Album/CD01/01 - Reserved.mp3"))
	add("ok", filepath.Join(root, "Artist/Album/CD01/01 - Good.mp3"), "Good", "Album")
	add("another", "flat/child/child.mp3", "Child", "Album")
	// Manual exclusions are library-local and reversible. Even a request for
	// one old member must not bypass the folder protection.
	checkMixed := func(mixed bool) {
		t.Helper()
		doc := call("GET", folders+"?folder=flat", "", 200)
		if doc["warning"] == mixed || doc["mixed"] != mixed || doc["marked_mixed"] != mixed || doc["track_count"] != float64(3) {
			t.Fatal(doc)
		}
	}
	checkMixed(false)
	call("PUT", folders+"/mixed", `{"folder":"flat","mixed":true}`, 403)
	call("PUT", folders+"/mixed", `{"folder":"flat","mixed":true}`, 204)
	checkMixed(true)
	call("PUT", folders, `{"folder":"flat","tracks":[{"track_id":"one","version":1}],"overrides":{"album":"Oops"}}`, 409)
	call("PUT", folders+"/mixed", `{"folder":"flat","mixed":false}`, 204)
	checkMixed(false)

	// A manual title on a filename-only observation is complete metadata.
	exec(`UPDATE tracks SET metadata=metadata || '{"title_source":"filename"}' WHERE id='three'`)
	call("PUT", "tracks/three/metadata", `{"version":1,"overrides":{"title":"Manual","album":"Edited","album_artists":["Maker"]}}`, 200)
	doc := call("POST", preview, "{}", 200)
	counts := doc["counts"].(map[string]any)
	if counts["movable"] != float64(4) || counts["missing_metadata"] != float64(2) || counts["conflicts"] != float64(4) || counts["organized"] != float64(1) {
		t.Fatal(doc)
	}
	if call("POST", preview, `{"complete_only":false}`, 200)["counts"].(map[string]any)["movable"] != float64(6) {
		t.Fatal("opt-in fallback paths were skipped")
	}
	scope := call("POST", preview, `{"folder":"flat"}`, 200)
	if len(scope["samples"].([]any)) != 3 {
		t.Fatal(scope)
	}
	job := fmt.Sprintf(`{"kind":"reorganize","reorganize":{"folder":"flat","preview_token":"%s"}}`, scope["preview_token"])
	id := call("POST", "jobs", job, 202)["id"].(string)
	if call("POST", "jobs", job, 202)["id"] != id {
		t.Fatal("job not deduplicated")
	}
	call("POST", "jobs", `{"kind":"scan"}`, 409)
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	status := call("GET", "jobs/"+id, "", 200)
	if status["status"] != "completed" || status["scan"] != nil || status["result"].(map[string]any)["counts"].(map[string]any)["moved"] != float64(3) {
		t.Fatal(status)
	}
	file := call("GET", "tracks/three/file-info", "", 200)
	if file["in_sync"] != true || file["path"] != filepath.Join(root, "Maker/Edited/CD01/01 - Manual.mp3") || call("GET", folders+"?folder=flat", "", 200) != nil {
		t.Fatal("manual path or folder did not refresh", file)
	}
	var path string
	if err := s.db.QueryRow(ctx, `SELECT t.relative_path FROM tracks t JOIN user_track_state u ON u.track_id=t.id
	 JOIN playlist_tracks p ON p.track_id=t.id JOIN music_source_files f ON f.track_id=t.id
	 WHERE t.id='one' AND u.loved AND u.play_count=9 AND p.position=0 AND f.path='original.mp3'`).Scan(&path); err != nil {
		t.Fatal(err)
	}
	info, err := s.media.Stat(path)
	if err != nil || !os.SameFile(old, info) || path != filepath.Join(root, "Artist/Record/CD01/01 - First.mp3") {
		t.Fatal(path, err)
	}
	if sourceInfo, err := os.Stat(filepath.Join(source, "original.mp3")); err != nil || !os.SameFile(sourceInfo, info) {
		t.Fatal("source changed", err)
	}
	if _, err := s.media.Stat(strings.TrimSuffix(path, ".mp3") + ".lrc"); err != nil {
		t.Fatal(err)
	}
	if _, err := s.media.Stat("flat/.wildstring"); !os.IsNotExist(err) {
		t.Fatal("stale sidecars left", err)
	}
	if data, err := s.media.ReadFile(taken); err != nil || string(data) != "protected" {
		t.Fatal("overwritten", err)
	}
	if manifest, err := s.media.ReadFile(filepath.Join(musicAlbumFolder(path), ".wildstring/manifest.json")); err != nil || !strings.Contains(string(manifest), "First") || !strings.Contains(string(manifest), "Second") {
		t.Fatal("incomplete manifest", err)
	}
	// The previous library-wide preview is now stale. Re-previewing safely
	// finishes the remaining nested directory and removes both empty parents.
	run := func(token any, want string) {
		t.Helper()
		job := fmt.Sprintf(`{"kind":"reorganize","reorganize":{"preview_token":"%s"}}`, token)
		id := call("POST", "jobs", job, 202)["id"].(string)
		if err := s.workMusicJob(ctx); err != nil {
			t.Fatal(err)
		}
		if actual := call("GET", "jobs/"+id, "", 200); actual["status"] != want {
			t.Fatal(actual)
		}
	}
	run(doc["preview_token"], "failed")
	if _, err := s.media.Stat("flat/child/child.mp3"); err != nil {
		t.Fatal(err)
	}
	run(call("POST", preview, "{}", 200)["preview_token"], "completed")
	if _, err := s.media.Stat("flat"); !os.IsNotExist(err) {
		t.Fatal("old directory not cleaned", err)
	}

	add("single", "old/album/CD01/song.mp3", "Solo", "Single")
	write("old/keep.txt", []byte("keep"))
	call("POST", "tracks/single/reorganize-file", "", 200)
	if _, err := s.media.Stat("old/album"); !os.IsNotExist(err) {
		t.Fatal("single-track move left empty album folders", err)
	}
	if data, err := s.media.ReadFile("old/keep.txt"); err != nil || string(data) != "keep" {
		t.Fatal("single-track move removed unrelated files", err)
	}

	for _, tc := range []struct {
		count, albums int
		mixed         bool
	}{{200, 10, false}, {201, 1, true}, {11, 11, true}, {1001, 1, true}} {
		exec(`DELETE FROM tracks WHERE relative_path LIKE 'big/%';
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		  SELECT 'big'||i,'music','big/'||i||'.mp3',1,1,'','',jsonb_build_object('status','available','album','Album '||(i%$1),'duration_ms',1)
		  FROM generate_series(1,$2) i`, tc.albums, tc.count)
		detail := call("GET", folders+"?folder=big", "", 200)
		if detail["automatic_mixed"] != tc.mixed || (tc.mixed && (detail["warning"] != false || len(detail["tracks"].([]any)) != 0)) {
			t.Fatalf("mixed classification: %+v -> %v", tc, detail["mixed"])
		}
		if tc.mixed {
			call("PUT", folders, `{"folder":"big","tracks":[{"track_id":"big1","version":1}],"overrides":{"album":"Oops"}}`, 409)
		}
	}
}
