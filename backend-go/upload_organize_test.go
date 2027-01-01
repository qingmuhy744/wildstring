package main

import (
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
)

// A partial match must not turn a list of new uploads into a smaller batch
// (or an accidental whole-library scan), even after a successful preview.
func TestUploadedTrackBatchesPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "fixture-upload-manager"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	exec := func(sql string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO libraries(id,name) VALUES ('here','Here'),('other','Other');
	 INSERT INTO user_library_access(user_id,library_id,role) VALUES ('admin','here','manager'),('admin','other','manager');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,trashed,metadata)
	 SELECT id,lib,id,1,1,id,id,id='trash',jsonb_build_object('title',id,'album_id','album','status',CASE WHEN id='missing' THEN 'missing' ELSE 'available' END)
	 FROM (VALUES ('a','here'),('b','here'),('old','here'),('trash','here'),('missing','here'),('elsewhere','other')) fixture(id,lib)`)
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	const (
		scans   = "/manage/lyric-scans"
		refresh = "/manage/providers/refresh"
		lib     = "?library_id=here"
	)
	body := object{"scope": "tracks", "track_ids": []string{"b", "a", "b"}}
	client.request("POST", refresh+lib, body, 409)
	client.request("POST", scans+lib, body, 409)
	exec(`UPDATE music_provider_settings SET settings=settings||'{"enabled":true}';
	 INSERT INTO source_plugins(id,manifest,package,enabled) VALUES('fixture','{"id":"fixture","name":"Fixture","api_version":3,"runtime":"wasm","capabilities":["lyrics"]}','',true)`)

	endpoints := []string{scans + "/preview" + lib, scans + lib, refresh + lib}
	for _, path := range endpoints {
		for _, ids := range [][]string{nil, {}, {" "}, {strings.Repeat("x", 129)}, slices.Repeat([]string{"a"}, 501)} {
			client.request("POST", path, object{"scope": "tracks", "track_ids": ids}, 422)
		}
		client.request("POST", path, object{"scope": "library", "track_ids": []string{"a"}}, 422)
		for _, id := range []string{"trash", "missing", "unknown", "elsewhere"} {
			client.request("POST", path, object{"scope": "tracks", "track_ids": []string{"a", id}}, 404)
		}
	}
	for _, scope := range []object{{"scope": "library"}, {"scope": "album", "scope_id": "album"}} {
		if result := client.request("POST", scans+"/preview"+lib, scope, 200); result["total"] != float64(3) {
			t.Fatalf("library/album preview: %v", result)
		}
	}
	preview := client.request("POST", scans+"/preview"+lib, body, 200)
	if preview["total"] != float64(2) || len(remoteItems(remoteObject(preview["options"])["track_ids"])) != 2 {
		t.Fatalf("track preview: %v", preview)
	}
	scan := client.request("POST", scans+lib, body, 200)
	wake := s.providerWake.subscribe()
	batch := client.request("POST", refresh+lib, body, 200)
	select {
	case <-wake:
	default:
		t.Fatal("manual refresh did not wake automatic metadata lookup")
	}
	progress := client.request("GET", refresh+"/"+batch["batch_id"].(string)+lib, nil, 200)
	for _, result := range []object{scan, progress} {
		items := remoteItems(result["items"])
		if result["total"] != float64(2) || len(items) != 2 || remoteObject(items[0])["track_id"] != "a" || remoteObject(items[1])["track_id"] != "b" {
			t.Fatalf("unexpected batch members: %v", result)
		}
	}
	exec("UPDATE user_library_access SET role='viewer' WHERE library_id='here'")
	for _, path := range endpoints {
		client.request("POST", path, body, 403)
	}
	exec("DELETE FROM user_library_access WHERE library_id='here'")
	for _, path := range endpoints {
		client.request("POST", path, body, 404)
	}
	var count int
	if err := s.db.QueryRow(ctx, `SELECT (SELECT count(*) FROM go_lyric_batches)+(SELECT count(*) FROM music_provider_batches)`).Scan(&count); err != nil || count != 2 {
		t.Fatalf("unexpected batches after preview or rejection: %d, %v", count, err)
	}
}
