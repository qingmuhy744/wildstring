package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"github.com/jackc/pgx/v5"
)

func TestTagWritebackPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	sql := func(q string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	sql(`INSERT INTO libraries(id,name) VALUES('lib','Local'),('remote','Cloud'),('links','Links');
 INSERT INTO music_library_storage(library_id,mode) VALUES('links','hardlink');
 INSERT INTO drive_accounts(id,name,scope_mode,client_id) VALUES('cloud','Cloud','drive_file','example');
 INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name) VALUES('remote','cloud','root','Drive')`)
	for _, role := range []string{"manager", "editor", "viewer"} {
		sql(`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','user');
   INSERT INTO user_library_access(user_id,library_id,role) SELECT $1,id,$1 FROM libraries;
   INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($2,$1,now()+interval '1 hour')`, role, tokenHash(role))
	}
	mux := http.NewServeMux()
	s.registerMusicManagement(mux)
	call := func(who, library, path string, data object, status int) object {
		t.Helper()
		raw, err := json.Marshal(data)
		if err != nil {
			t.Fatal(err)
		}
		method := "POST"
		if data == nil {
			method = "GET"
		}
		r := httptest.NewRequest(method, "/api/v1/manage/"+path, bytes.NewReader(raw))
		r.Header.Set("X-Wildstring-Library", library)
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result object
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &result) != nil {
			t.Fatalf("%s %s %s: got %d want %d %s", who, library, path, w.Code, status, w.Body.String())
		}
		return result
	}
	const preview = "tag-writeback/preview"
	library := object{"scope": "library"}
	job := func(selection object) object { return object{"kind": "tag_writeback", "tag_writeback": selection} }
	for _, role := range []string{"editor", "viewer"} {
		call(role, "lib", preview, library, 403)
		call(role, "lib", "jobs", job(library), 403)
	}
	read := func(name string) []byte {
		t.Helper()
		data, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	stat := func(name string) os.FileInfo {
		t.Helper()
		info, err := os.Stat(name)
		if err != nil {
			t.Fatal(err)
		}
		return info
	}
	dir := t.TempDir()
	source := filepath.Join(dir, "song.mp3")
	original := read("../tests/fixtures/audio/playback.mp3")
	if err := os.WriteFile(source, original, 0444); err != nil {
		t.Fatal(err)
	}
	before := stat(source)
	if err := os.Link(source, filepath.Join(s.media.Name(), "linked.mp3")); err != nil {
		t.Fatal(err)
	}
	sql(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 VALUES('linked','links','linked.mp3',$1,$2,'','','{"status":"available","title":"changed"}')`, before.Size(), before.ModTime().UnixNano())
	for lib, reason := range map[string]string{"links": "managed_copy_required", "remote": "remote_storage_read_only"} {
		for _, path := range []string{preview, "jobs"} {
			input := library
			if path == "jobs" {
				input = job(object{"scope": "library", "preview_token": "stale"})
			}
			if res := call("manager", lib, path, input, 409); res["detail"] != reason {
				t.Fatalf("%s: %v", path, res)
			}
		}
	}
	if err := importMusic(ctx, s.db, s.media.Name(), "lib", dir); err != nil {
		t.Fatal(err)
	}
	var id, rel, digest string
	if err := s.db.QueryRow(ctx, "SELECT id,relative_path,source_sha256 FROM tracks WHERE library_id='lib'").Scan(&id, &rel, &digest); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.media.Name(), rel)
	prior := stat(path)
	sql(`INSERT INTO playlists(id,user_id,name) VALUES ('list','manager','List');
 INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES ('list',$1,1);
 INSERT INTO user_track_state(user_id,track_id,loved,play_count,listened_ms) VALUES ('manager',$1,true,3,800);
 INSERT INTO music_metadata(track_id,version,observed,overrides) SELECT id,2,metadata,'{"title":"New title","version":"纯享版","part_number":1}' FROM tracks WHERE id=$1;
 UPDATE tracks SET metadata=metadata||'{"title":"New title","album_id":"record","album":"New record","version":"纯享版","part_number":1}',
 cover_path='front.png',lyrics='{"kind":"plain","lines":[{"text":"New words"}]}' WHERE id=$1;
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,trashed) VALUES
 ('trash','lib','trash.mp3',1,1,'','','{"status":"available"}',true),
 ('missing','lib','missing.mp3',1,1,'','','{"status":"missing"}',false),
 ('wav','lib','track.wav',1,1,'','','{"status":"available"}',false),
 ('cloud','lib','gdrive/cloud.mp3',1,1,'','','{"status":"available"}',false)`, id)
	if err := s.media.WriteFile("front.png", read("../tests/fixtures/audio/cover.png"), 0600); err != nil {
		t.Fatal(err)
	}
	tracks := func(ids ...string) object { return object{"scope": "tracks", "track_ids": ids} }
	if res := call("manager", "lib", preview, tracks("cloud"), 409); res["detail"] != "remote_storage_read_only" {
		t.Fatal(res)
	}
	sql("DELETE FROM tracks WHERE id='cloud'")
	for _, other := range []string{"trash", "missing", "linked"} {
		call("manager", "lib", preview, tracks(id, other), 404)
	}
	call("manager", "lib", preview, tracks(slices.Repeat([]string{id}, 501)...), 422)
	call("manager", "lib", "jobs", job(library), 422)
	plan := call("manager", "lib", preview, library, 200)
	if counts := remoteObject(plan["counts"]); counts["total"] != float64(2) || counts["unsupported"] != float64(1) || counts["changed"] != float64(1) {
		t.Fatal(plan)
	}
	single := tracks(id, id)
	single["preview_token"] = call("manager", "lib", preview, single, 200)["preview_token"]
	single["include_cover"] = true
	call("manager", "lib", "jobs", job(single), 409)
	delete(single, "include_cover")
	sql("UPDATE music_metadata SET version=version+1 WHERE track_id=$1", id)
	call("manager", "lib", "jobs", job(single), 409)
	scope := object{"scope": "album", "album_id": "record", "include_cover": true, "include_lyrics": true}
	selected := call("manager", "lib", preview, scope, 200)
	fields := stringList(remoteObject(remoteItems(selected["items"])[0])["fields"])
	for _, key := range []string{"title", "cover", "lyrics", "subtitle", "partnumber"} {
		if !slices.Contains(fields, key) {
			t.Fatalf("missing %s: %v", key, selected)
		}
	}
	scope["preview_token"] = selected["preview_token"]
	queued := call("manager", "lib", "jobs", job(scope), 202)
	if !os.SameFile(prior, stat(path)) {
		t.Fatal("write before worker")
	}
	if err := s.performMusicJob(ctx, queued["id"].(string)); err != nil {
		t.Fatal(err)
	}
	done := call("manager", "lib", "jobs/"+queued["id"].(string), nil, 200)
	if done["status"] != "completed" || remoteObject(remoteObject(done["result"])["counts"])["written"] != float64(1) {
		t.Fatal(done)
	}
	updated := stat(path)
	if os.SameFile(prior, updated) || updated.Mode().Perm() != prior.Mode().Perm() {
		t.Fatal("expected new inode with same permissions")
	}
	if !os.SameFile(before, stat(source)) || !os.SameFile(before, stat(filepath.Join(s.media.Name(), "linked.mp3"))) || sha256.Sum256(read(source)) != sha256.Sum256(original) {
		t.Fatal("read-only source changed")
	}
	var preserved bool
	if err := s.db.QueryRow(ctx, `SELECT t.relative_path=$2 AND t.source_sha256=$3 AND t.size_bytes=$4 AND t.mtime_ns=$5
 AND m.observed->>'title'='New title' AND m.observed->>'version'='纯享版' AND m.observed->'part_number'='1'::jsonb
 AND m.version=3 AND p.playlist_id='list' AND u.loved AND u.play_count=3 AND u.listened_ms=800
 FROM tracks t JOIN playlist_tracks p ON p.track_id=t.id JOIN music_metadata m ON m.track_id=t.id JOIN user_track_state u ON u.track_id=t.id WHERE t.id=$1`, id, rel, digest, updated.Size(), updated.ModTime().UnixNano()).Scan(&preserved); err != nil || !preserved {
		t.Fatal("track state changed", err)
	}
	if changed, err := s.scanMusicTrack(ctx, id, trackRecord{LibraryID: "lib", RelativePath: rel, Size: updated.Size(), Mtime: updated.ModTime().UnixNano()}); err != nil || changed {
		t.Fatal("unexpected rescan change", changed, err)
	}
	if err := importMusic(ctx, s.db, s.media.Name(), "lib", dir); err != nil {
		t.Fatal(err)
	}
	if result := uploadFixtureAudio(t, s, user{ID: "manager", Profile: "user"}, "lib", "copy/song.mp3", original); result["status"] != "duplicate" || result["id"] != id {
		t.Fatal(result)
	}
	plan = call("manager", "lib", preview, library, 200)
	if remoteObject(plan["counts"])["unchanged"] != float64(1) {
		t.Fatal(plan)
	}
	library["preview_token"] = plan["preview_token"]
	queued = call("manager", "lib", "jobs", job(library), 202)
	if err := s.performMusicJob(ctx, queued["id"].(string)); err != nil {
		t.Fatal(err)
	}
	done = call("manager", "lib", "jobs/"+queued["id"].(string), nil, 200)
	if report := remoteObject(done["result"]); len(remoteItems(report["items"])) != 2 || remoteObject(report["counts"])["unsupported"] != float64(1) || !os.SameFile(updated, stat(path)) {
		t.Fatal(done)
	}
	// A missing observation must not erase a tag on an unrelated write.
	sql(`UPDATE tracks SET metadata=metadata||'{"version":null,"part_number":null}' WHERE id=$1;
 UPDATE music_metadata SET overrides=overrides-'version'-'part_number' WHERE track_id=$1`, id)
	if res := call("manager", "lib", preview, tracks(id), 200); remoteObject(res["counts"])["unchanged"] != float64(1) {
		t.Fatalf("accidental removal: %v", res)
	}
	sql(`UPDATE music_metadata SET overrides=overrides||'{"version":null,"part_number":null}' WHERE track_id=$1`, id)
	clearPlan := call("manager", "lib", preview, tracks(id), 200)
	if changes := stringList(remoteObject(remoteItems(clearPlan["items"])[0])["fields"]); !slices.Equal(changes, []string{"partnumber", "subtitle"}) {
		t.Fatalf("expected explicit removal: %v", clearPlan)
	}
	sql(`UPDATE tracks SET metadata=metadata||'{"title":"Second change"}' WHERE id=$1`, id)
	fresh := tracks(id)
	fresh["preview_token"] = call("manager", "lib", preview, fresh, 200)["preview_token"]
	queued = call("manager", "lib", "jobs", job(fresh), 202)
	external := append(bytes.Clone(original), 1)
	if err := os.WriteFile(path, external, 0600); err != nil {
		t.Fatal(err)
	}
	if res := call("manager", "lib", "jobs", job(fresh), 409); res["detail"] != "tag_preview_changed" {
		t.Fatal(res)
	}
	if err := s.performMusicJob(ctx, queued["id"].(string)); err != nil {
		t.Fatal(err)
	}
	if res := call("manager", "lib", "jobs/"+queued["id"].(string), nil, 200); res["status"] != "failed" || !bytes.Equal(read(path), external) {
		t.Fatal(res)
	}
	if counts := remoteObject(call("manager", "lib", preview, tracks(id), 200)["counts"]); counts["conflicts"] != float64(1) {
		t.Fatal(counts)
	}
}
