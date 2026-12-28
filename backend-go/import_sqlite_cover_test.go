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
	grantImportedMusic(t, s.db)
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
 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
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
	actor := user{ID: "owner", Profile: "owner", editsMusic: true, Enabled: true}
	draft, err := s.agentCoverDraft(ctx, s.db, actor, "old", false)
	if err != nil || draft.SourceTrack != "src" || draft.Version != 3 || draft.Status != "applied" {
		t.Fatal(draft, err)
	}
	if _, err = s.agentCoverDraft(ctx, s.db, user{ID: "other", Profile: "owner", Enabled: true}, "old", false); err != failure(404, "draft_not_found") {
		t.Fatalf("another account could access a migrated cover: %v", err)
	}
	req := httptest.NewRequest("POST", "/revert", strings.NewReader(`{"version":3}`))
	req.SetPathValue("draft", "old")
	if err = s.agentRevertDraft(httptest.NewRecorder(), req, user{ID: "owner", Profile: "user", Enabled: true}); err != failure(403, "admin_required") {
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

// Python kept the previous covers on the batch, not the applied child.
func TestImportCombinedCoverDraft(t *testing.T) {
	for _, mode := range []string{"sqlite", "previous_postgres"} {
		t.Run(mode, func(t *testing.T) { checkCombinedCoverDraft(t, mode == "previous_postgres") })
	}
}

func checkCombinedCoverDraft(t *testing.T, previousPG bool) {
	ctx, s := isolatedContractServer(t)
	check := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	t.Setenv("WILDSTRING_GO_MEDIA_DIR", s.media.Name())
	if !previousPG {
		check(runMigrations(ctx, s.db))
	}
	fx := buildSQLiteFixture(t)
	first, second := fx.TrackIDs[0], fx.TrackIDs[1]
	db, err := sql.Open("sqlite", fx.SQLitePath)
	check(err)
	exec := func(query string, args ...any) {
		t.Helper()
		_, err := db.Exec(query, args...)
		check(err)
	}
	applied, prior := makeTestJPEG(t, 18, 18), makeTestJPEG(t, 20, 20)
	key, previous := fmt.Sprintf("%x", sha256.Sum256(applied)), fmt.Sprintf("%x", sha256.Sum256(prior))
	folder := filepath.Join(fx.DataDir, "library", portableDir, "covers")
	check(os.MkdirAll(folder, 0700))
	check(os.WriteFile(filepath.Join(folder, key+".jpg"), applied, 0600))
	oldFile := prior
	if previousPG {
		oldFile = applied // Valid JPEG, wrong digest. The batch must remain history-only.
	}
	check(os.WriteFile(filepath.Join(folder, previous+".jpg"), oldFile, 0600))
	exec("UPDATE track_metadata SET version=2 WHERE track_id IN (?,?)", first, second)
	exec(`UPDATE track_metadata SET overrides='{"title":"Current"}' WHERE track_id=?`, first)
	exec(`INSERT INTO artwork_choices(track_id,filename,mode,version) SELECT id,?,'chosen',2 FROM tracks WHERE id IN (?,?)`, key, first, second)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,approved_version,created_at,updated_at,trace_id,result)
 SELECT 'art','admin',id,'cover','Art',json_object('suggestion_id','suggestion','metadata_version',1,'image_sha256',?1,
 'targets',json_array(json_object('track_id',?2,'metadata_version',1),json_object('track_id',?3,'metadata_version',1))),
 '[]',json_object('track_id',?2,'provider','test'),'applied',1,datetime('now'),datetime('now'),'art','{"combined_review":true}' FROM libraries`, key, first, second)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,created_at,updated_at,trace_id,revert_values)
 SELECT 'joint','admin',library_id,'metadata_batch','Joint',json_object('items',json_array(json_object('track_id',?1,'metadata_version',1,'overrides',json_object('title','Current'))),
 'cover_draft_id',id,'cover_snapshot',json(payload)),'[]','{}','applied',datetime('now'),datetime('now'),'batch',
 json_object('kind','metadata_batch','items',json_array(json_object('track_id',?1,'before_version',1,'applied_version',2,'before_overrides',json_object('title','Previous'))),
 'cover',json_object('cover_draft_id',id,'cover_draft_version',1,'targets',json_array(
 json_object('track_id',?1,'before_version',1,'applied_version',2,'metadata_reverted_by_items',json('true'),'had_choice',json('true'),'filename',?3),
 json_object('track_id',?2,'before_version',1,'applied_version',2,'metadata_reverted_by_items',json('false'),'had_choice',json('false'),'before_has_cover',json('true')))))
 FROM agent_drafts WHERE id='art'`, first, second, previous)
	check(db.Close())
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	reports, err := importSQLite(ctx, s.db, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name()})
	check(err)
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	grantImportedMusic(t, s.db)
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	if previousPG {
		skipped := false
		for _, r := range reports {
			if r.Table == "music_draft_previews" && r.Skipped == 1 {
				skipped = true
			}
		}
		doc := client.request("GET", "/agent/drafts/joint", nil, 200)
		if !skipped || doc["revertible"] != false || doc["mcp_revertible"] != false {
			t.Fatal("unverified cover should be reported without undo")
		}
		client.request("POST", "/agent/drafts/joint/revert", object{"version": 1}, 409)
		// Older imports kept Python JSON. Restore the verified image to the
		// managed directory and upgrade without access to the SQLite files.
		check(os.RemoveAll(fx.DataDir))
		check(s.media.WriteFile("provider-covers/"+previous+".jpg", prior, 0600))
		check(runMigrations(ctx, s.db))
		check(runMigrations(ctx, s.db))
	}
	for _, id := range []string{"joint", "art"} {
		doc := client.request("GET", "/agent/drafts/"+id, nil, 200)
		if doc["revertible"] != (id == "joint") {
			t.Fatalf("unexpected undo for %s: %v", id, doc["revertible"])
		}
	}
	version := object{"version": 1}
	client.request("POST", "/agent/drafts/art/revert", version, 409)
	_, err = s.db.Exec(ctx, "UPDATE music_metadata SET version=4 WHERE track_id=$1", first)
	check(err)
	client.request("POST", "/agent/drafts/joint/revert", version, 409)
	var unchanged bool
	check(s.db.QueryRow(ctx, `SELECT t.cover_path=$2 AND m.version=2 FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, second, "provider-covers/"+key+".jpg").Scan(&unchanged))
	if !unchanged {
		t.Fatal("metadata conflict left a partial cover revert")
	}
	_, err = s.db.Exec(ctx, "UPDATE music_metadata SET version=2 WHERE track_id=$1", first)
	check(err)
	client.request("POST", "/agent/drafts/joint/revert", version, 200)
	var restored bool
	check(s.db.QueryRow(ctx, `SELECT (SELECT overrides->>'title'='Previous' FROM music_metadata WHERE track_id=$1)
 AND (SELECT cover_path=$3 FROM tracks WHERE id=$1)
 AND (SELECT count(*)=2 FROM music_metadata WHERE track_id IN ($1,$2) AND version=3)
 AND (SELECT array_agg(track_id)=ARRAY[$1] FROM music_cover_overrides)
 AND (SELECT status='reverted' FROM go_agent_cover_drafts WHERE id='art')`, first, second, "provider-covers/"+previous+".jpg").Scan(&restored))
	if !restored {
		t.Fatal("batch did not restore both previous covers and title together")
	}
}

func TestImportPendingBatchCovers(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	check := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	check(runMigrations(ctx, s.db))
	fx := buildSQLiteFixture(t)
	db, err := sql.Open("sqlite", fx.SQLitePath)
	check(err)
	exec := func(sql string, args ...any) {
		t.Helper()
		_, err := db.Exec(sql, args...)
		check(err)
	}
	cover, err := os.ReadFile(filepath.Join(fx.DataDir, "library", "COVER.JPG"))
	check(err)
	digest := fmt.Sprintf("%x", sha256.Sum256(cover))
	check(os.MkdirAll(filepath.Join(fx.DataDir, "artwork"), 0700))
	check(os.WriteFile(filepath.Join(fx.DataDir, "artwork", digest), cover, 0600))
	first, second, source := fx.TrackIDs[0], fx.TrackIDs[1], fx.TrackIDs[2]
	exec(`INSERT INTO provider_jobs(id,track_id,metadata_version,status,created_at,updated_at) VALUES('lookup',?,1,'succeeded',1,1)`, first)
	exec(`INSERT INTO metadata_suggestions(id,track_id,job_id,metadata_version,provider,source_url,cover_url,fields,match,created_at)
 VALUES('picture',?,'lookup',1,'test','https://example.test/source','https://example.test/cover','{"title":"林声"}','{"input_fingerprint":"835ed51182c4376d3b9a6c27084a7103a43de2ed3d473ac674414366b1ebb9a6","release_id":"A"}',1)`, first)
	// Python used spaced JSON for cover keys and compact JSON for metadata keys.
	const key = "f526b9a5dce87ea5d9a91149189019c53afa3834627eb5115cb29e8d6a873f39"
	for _, id := range []string{"online", "reuse", "stale"} {
		track, provider := first, "test"
		payload := fmt.Sprintf(`{"suggestion_id":"picture","candidate_key":%q,"metadata_version":1,"image_sha256":%q}`, key, digest)
		if id == "reuse" {
			track, provider = second, "album_track"
			reuseKey := tokenHash(fmt.Sprintf(`["album_track", %q, 1, %q]`, source, digest))
			payload = fmt.Sprintf(`{"source_track_id":%q,"source_metadata_version":1,"candidate_key":%q,"targets":[{"track_id":%q,"metadata_version":1}],"image_sha256":%q}`, source, reuseKey, second, digest)
		} else if id == "stale" {
			payload = strings.Replace(payload, key, strings.Repeat("0", 64), 1)
		}
		exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,approved_version,created_at,updated_at,trace_id)
 SELECT ?||'-art','admin',id,'cover','Artwork',?,'[]',json_object('track_id',?,'provider',?),'approved',1,datetime('now'),datetime('now'),'art' FROM libraries`, id, payload, track, provider)
		exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,approved_version,created_at,updated_at,trace_id)
 SELECT ?1,user_id,library_id,'metadata_batch','Batch',json_object('items',json_array(json_object('track_id',?2,'metadata_version',1,'overrides',json_object('title','Corrected'))),'cover_draft_id',id,'cover_snapshot',json(payload)),'[]','{}','approved',1,datetime('now'),datetime('now'),'batch'
 FROM agent_drafts WHERE id=?1||'-art'`, id, track)
	}
	check(db.Close())
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	_, err = importSQLite(ctx, s.db, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name()})
	check(err)
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	grantImportedMusic(t, s.db)
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	if doc := client.request("GET", "/agent/drafts/stale", nil, 200); doc["preview_digest"] != nil {
		t.Fatal("changed candidate became actionable")
	}
	for _, id := range []string{"online", "reuse"} {
		path := "/agent/drafts/" + id
		doc := client.request("GET", path, nil, 200)
		child := remoteObject(remoteObject(doc["before"])["cover"])
		if doc["status"] != "pending" || doc["preview_digest"] == nil || child["status"] != "pending" || child["preview_digest"] == nil || child["approved_version"] != nil {
			t.Fatalf("%s: missing fresh preview or retained approval", id)
		}
		accept := object{"version": 1, "idempotency_key": "review-" + id}
		client.request("POST", path+"/accept", accept, 409)
		accept["preview_digest"] = doc["preview_digest"]
		client.request("POST", path+"/accept", accept, 200)
		client.request("POST", path+"/revert", object{"version": 1}, 200)
	}
}
