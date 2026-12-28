package main

import (
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestImportSQLiteMusicDrafts(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	fx := buildSQLiteFixture(t)
	db, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := db.Exec(query, args...); err != nil {
			t.Fatal(err)
		}
	}
	first, second, third := fx.TrackIDs[0], fx.TrackIDs[1], fx.TrackIDs[2]
	// The source digest and immutable creation fingerprint were encoded with
	// the released Python serializer (UTF-8 candidate, ASCII creation request).
	const sourceDigest = "be51c422e6e44e7c2e03017616687a67f573cc6daaa43598afabe12fd7c4c085"
	const original = "5d8a3e430812f4c4fa445011e9825a16c5abbeea64c895ccbc4815fe3c066336"
	exec(`INSERT INTO provider_jobs(id,track_id,metadata_version,status,created_at,updated_at) VALUES('lookup',?,1,'succeeded',1,1)`, first)
	exec(`INSERT INTO metadata_suggestions(id,track_id,job_id,metadata_version,provider,source_url,fields,match,created_at)
 VALUES('suggestion',?,'lookup',1,'test','https://example.test/source','{"release_date":"2025"}','{"input_fingerprint":"835ed51182c4376d3b9a6c27084a7103a43de2ed3d473ac674414366b1ebb9a6","release_id":"A"}',1)`, first)
	exec(`INSERT INTO album_release_locks(album_id,library_id,provider,release_id,created_at,updated_at) SELECT album_id,library_id,'test','A',datetime('now'),datetime('now') FROM tracks LIMIT 1`)
	change := object{"items": []object{{"track_id": first, "metadata_version": 1, "overrides": object{"release_date": "2025"}, "source_suggestion_id": "suggestion", "source_digest": sourceDigest}}}
	raw, _ := json.Marshal(change)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,version,approved_version,created_at,updated_at,trace_id,creation_key,creation_fingerprint)
 SELECT 'batch','admin',id,'metadata_batch','Edited',?,'[]','{}','approved',2,2,datetime('now'),datetime('now'),'trace','original-request',? FROM libraries`, string(raw), original)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,created_at,updated_at,trace_id)
 SELECT 'plain','admin',id,'metadata_batch','Plain',json_object('items',json_array(json_object('track_id',?,'metadata_version',1,'overrides',json_object('title','New')))),'[]','{}','pending',datetime('now'),datetime('now'),'plain' FROM libraries`, second)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,created_at,updated_at,trace_id)
 SELECT 'intro','admin',library_id,'album_metadata','Intro',json_object('album_id',album_id,'metadata_version',0,'description','About'),'[]','{}','pending',datetime('now'),datetime('now'),'intro' FROM tracks LIMIT 1`)
	exec(`UPDATE track_metadata SET version=2,overrides='{"title":"Current"}' WHERE track_id=?`, third)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,created_at,updated_at,trace_id,revert_values)
 SELECT 'applied','admin',id,'metadata','Old',json_object('track_id',?,'metadata_version',1,'overrides',json_object('title','Current')),'[]','{}','applied',datetime('now'),datetime('now'),'history',
 json_object('kind','metadata','track_id',?,'before_version',1,'applied_version',2,'before_overrides',json_object('title','Previous')) FROM libraries`, third, third)
	exec(`INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,status,created_at,updated_at,trace_id)
 SELECT 'unavailable','admin',library_id,'metadata_batch','Gone',json_set(payload,'$.items[0].source_digest',?),'[]','{}','pending',datetime('now'),datetime('now'),'unavailable' FROM agent_drafts WHERE id='batch'`, strings.Repeat("0", 64))
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	if _, err = importSQLite(ctx, s.db, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name()}); err != nil {
		t.Fatal(err)
	}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	grantImportedMusic(t, s.db)
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	retry := object{"kind": "metadata_batch", "title": "旧提案", "payload": change, "idempotency_key": "original-request"}
	doc := client.request("POST", "/agent/drafts", retry, 200)
	if doc["id"] != "batch" || doc["title"] != "Edited" || doc["approved_version"] != nil || doc["status"] != "pending" {
		t.Fatal(doc)
	}
	retry["title"] = "Different"
	client.request("POST", "/agent/drafts", retry, 409)
	if got := client.request("GET", "/agent/drafts/unavailable", nil, 200); got["preview_digest"] != nil {
		t.Fatal(got)
	}
	for _, id := range []string{"intro", "plain", "batch"} {
		path := "/agent/drafts/" + id
		doc := client.request("GET", path, nil, 200)
		if doc["preview_digest"] == nil || doc["status"] != "pending" {
			t.Fatal(doc)
		}
		accept := object{"version": doc["version"], "preview_digest": doc["preview_digest"], "idempotency_key": "accept-" + id}
		for range 2 {
			if current := client.request("POST", path+"/accept", accept, 200); current["status"] != "applied" {
				t.Fatal(current)
			}
		}
		client.request("POST", path+"/revert", object{"version": doc["version"]}, 200)
	}
	client.request("POST", "/agent/drafts/applied/revert", object{"version": 1}, 200)
	var title string
	if err = s.db.QueryRow(ctx, "SELECT overrides->>'title' FROM music_metadata WHERE track_id=$1", third).Scan(&title); err != nil || title != "Previous" {
		t.Fatal(title, err)
	}
}
