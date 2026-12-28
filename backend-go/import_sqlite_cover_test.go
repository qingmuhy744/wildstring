package main

import (
	"crypto/sha256"
	"database/sql"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// A history entry by itself doesn't prove that the owner can undo the draft.
func TestImportAppliedCoverDrafts(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	check := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	check(runMigrations(ctx, s.db))
	fx := buildSQLiteFixture(t)
	src, err := sql.Open("sqlite", fx.SQLitePath)
	check(err)
	folder := filepath.Join(fx.DataDir, "artwork")
	check(os.MkdirAll(folder, 0700))
	art := func(size int) string {
		data := makeTestJPEG(t, size, size)
		key := fmt.Sprintf("%x", sha256.Sum256(data))
		check(os.WriteFile(filepath.Join(folder, key), data, 0600))
		return key
	}
	applied, prior := art(18), art(20)
	for i, old := range []string{"", prior, strings.Repeat("f", 64)} {
		id := fx.TrackIDs[i]
		_, err = src.Exec(`UPDATE track_metadata SET version=2 WHERE track_id=?`, id)
		check(err)
		_, err = src.Exec(`INSERT INTO artwork_choices(track_id,filename,mode,version) VALUES(?,?,'chosen',2)`, id, applied)
		check(err)
		_, err = src.Exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,approved_version,created_at,updated_at,trace_id,result,revert_values)
 SELECT 'cover-'||id,'admin',library_id,'cover','Artwork',
 json_object('suggestion_id','candidate','candidate_key','reference','metadata_version',1,'image_sha256',?),'[]',
 json_object('track_id',id,'provider','test'),'applied',1,datetime('now'),datetime('now'),'trace',
 json_object('track_ids',json_array(id),'image_sha256',?),
 json_object('kind','cover','targets',json_array(json_object('track_id',id,
 'before_version',1,'applied_version',2,'had_choice',json(?),'filename',nullif(?,''),'before_has_cover',json('true'))))
 FROM tracks WHERE id=?`, applied, applied, fmt.Sprint(old != ""), old, id)
		check(err)
	}
	check(src.Close())
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	reports, err := importSQLite(ctx, s.db, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name()})
	check(err)
	_, err = s.db.Exec(ctx, `INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,draft_id)
 SELECT 'notice-'||id,'admin','draft.applied','Cover','Artwork','cover-'||id FROM tracks`)
	check(err)
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	notifications := client.request("GET", "/agent/notifications", nil, 200)
	undo := map[string]any{}
	for _, entry := range remoteItems(notifications["items"]) {
		notice := remoteObject(entry)
		if notice["draft_kind"] == "cover" {
			undo[notice["draft_id"].(string)] = notice["draft_revertible"]
		}
	}
	for i, id := range fx.TrackIDs {
		path := "/agent/drafts/cover-" + id
		doc := client.request("GET", path, nil, 200)
		if doc["kind"] != "cover" || doc["revertible"] != (i != 2) {
			t.Fatalf("imported draft %d: %v", i, doc)
		}
		if undo["cover-"+id] != doc["revertible"] {
			t.Errorf("cover %d: notification says undo=%v, detail says %v", i, undo["cover-"+id], doc["revertible"])
		}
		if i == 2 {
			client.request("POST", path+"/revert", object{"version": 1}, 409)
			continue
		}
		if i == 1 {
			_, err = s.db.Exec(ctx, "UPDATE music_metadata SET version=3 WHERE track_id=$1", id)
			check(err)
			client.request("POST", path+"/revert", object{"version": 1}, 409)
			_, err = s.db.Exec(ctx, "UPDATE music_metadata SET version=2 WHERE track_id=$1", id)
			check(err)
		}
		if d := client.request("POST", path+"/revert", object{"version": 1}, 200); d["status"] != "reverted" || d["revertible"] != false {
			t.Fatal(d)
		}
		var filename string
		var version int
		var chosen bool
		check(s.db.QueryRow(ctx, `SELECT t.cover_path,m.version,EXISTS(SELECT 1 FROM music_cover_overrides c WHERE c.track_id=t.id)
FROM tracks t JOIN music_metadata m ON t.id=m.track_id WHERE t.id=$1`, id).Scan(&filename, &version, &chosen))
		if version != 3 || chosen != (i == 1) || strings.Contains(filename, applied) || (chosen && filename != "provider-covers/"+prior+".jpg") {
			t.Fatalf("restored path=%s version=%d chosen=%v", filename, version, chosen)
		}
		_, err = s.media.Stat(filename)
		check(err)
	}
	for _, r := range reports {
		if r.Table == "cover_draft_snapshots" && r.Target == 2 && r.Skipped == 1 {
			return
		}
	}
	t.Fatal("missing cover draft import counts")
}

// A database already in use has no access to the former SQLite directory.
func TestPreviousPostgresCoverImport(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	t.Setenv("WILDSTRING_GO_MEDIA_DIR", s.media.Name())
	image := makeTestJPEG(t, 19, 19)
	digest := fmt.Sprintf("%x", sha256.Sum256(image))
	path := "provider-covers/" + digest + ".jpg"
	if err := s.media.MkdirAll("provider-covers", 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile(path, image, 0600); err != nil {
		t.Fatal(err)
	}
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','','owner');
 INSERT INTO libraries(id,name) VALUES('lib','Music');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path)
 VALUES ('src','lib','src.flac',1,1,'src','src','{"title":"Original"}',NULL),
 ('dest','lib','dest.flac',1,1,'dest','dest','{"title":"Unchanged","has_cover":true,"status":"available","format":"flac","duration_ms":10000}','`+path+`');
 INSERT INTO music_metadata(track_id,version,observed) VALUES('dest',2,'{}');
 INSERT INTO music_cover_overrides(track_id,original_has_cover) VALUES('dest',false);
 INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,before_values,status,version,revert_values)
 VALUES('old','owner','cover','Reuse',
 '{"source_track_id":"src","source_metadata_version":2,"targets":[{"track_id":"dest","metadata_version":1}],"image_sha256":"`+digest+`"}',
 '{"provider":"album_track","track_id":"dest"}','applied',3,
 '{"kind":"cover","targets":[{"track_id":"dest","before_version":1,"applied_version":2,"had_choice":false,"before_has_cover":false}]}')`)
	if err != nil {
		t.Fatal(err)
	}
	if err = runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	actor := user{ID: "owner", Profile: "owner", Enabled: true}
	draft, err := s.agentCoverDraft(ctx, s.db, actor, "old", false)
	if err != nil || draft.SourceTrack != "src" || draft.Version != 3 || draft.Status != "applied" {
		t.Fatal(draft, err)
	}
	if _, err = s.agentCoverDraft(ctx, s.db, user{ID: "other", Profile: "owner", Enabled: true}, "old", false); err != failure(404, "draft_not_found") {
		t.Fatalf("another account could access a migrated cover: %v", err)
	}
	req := httptest.NewRequest("POST", "/revert", strings.NewReader(`{"version":3}`))
	req.SetPathValue("draft", "old")
	if err = s.agentRevertDraft(httptest.NewRecorder(), req, user{ID: "owner", Profile: "listener", Enabled: true}); err != failure(403, "admin_required") {
		t.Fatalf("revoked owner can still undo: %v", err)
	}
	w := httptest.NewRecorder()
	if err = s.agentRevertDraft(w, req, actor); err != nil || w.Code != 200 {
		t.Fatal(err, w.Code, w.Body.String())
	}
	if err = runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	var preserved bool
	if err = s.db.QueryRow(ctx, `SELECT t.cover_path IS NULL AND t.metadata->>'title'='Unchanged' AND m.version=3
 AND NOT EXISTS(SELECT 1 FROM go_agent_drafts WHERE id='old') AND EXISTS(SELECT 1 FROM go_agent_cover_drafts WHERE id='old' AND status='reverted')
 FROM tracks t JOIN music_metadata m ON t.id=m.track_id WHERE t.id='dest'`).Scan(&preserved); err != nil || !preserved {
		t.Fatalf("restart changed the restored draft: %v", err)
	}
}
