package main

import (
	"database/sql"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"slices"
	"testing"
	"time"
)

func TestPodcastSQLiteSettingsAndDelivery(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	fx := buildSQLiteFixture(t)
	src, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	_, err = src.Exec(`
		UPDATE podcast_search_settings SET regions='JP,tw,jp',filter_explicit=1,version=7;
		UPDATE podcasts SET last_updated_at='2021-01-02T10:11:12+08:00',update_interval_minutes=90;
		INSERT INTO podcasts(id,title,feed_url,created_at,auto_update,last_updated_at) VALUES
			('b','B','https://example.com/b',datetime('now'),1,NULL),
			('c','C','https://example.com/c',datetime('now'),1,NULL),
			('d','D','https://example.com/d',datetime('now'),0,NULL),
			('e','E','https://example.com/e',datetime('now'),1,datetime('now'));
		INSERT INTO podcast_follows SELECT 'admin',id,datetime('now') FROM podcasts WHERE id IN ('b','d','e');
		UPDATE podcast_queue_prefs SET action='queue_next',episode_order='asc',skip_completed=0;
		INSERT INTO podcast_queue_prefs VALUES ('admin','','ignore',0,'follow',1,0);
	`)
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	if _, err := importSQLite(ctx, s.db, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name()}); err != nil {
		t.Fatal(err)
	}
	due, err := s.readRefreshIDs(ctx, "")
	if err != nil || !slices.Equal(due, []string{"show-1", "b"}) {
		t.Errorf("scheduled refreshes %v: %v", due, err)
	}
	var scheduled time.Time
	if err := s.db.QueryRow(ctx, "SELECT refresh_at FROM podcast_shows WHERE id='show-1'").Scan(&scheduled); err != nil || !scheduled.Equal(time.Date(2021, 1, 2, 3, 41, 12, 0, time.UTC)) {
		t.Errorf("next refresh %v: %v", scheduled, err)
	}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	owner := newRSSFixtureClient(t, app.URL)
	owner.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	directory := owner.request("GET", "/podcasts/search-settings", nil, 200)
	if directory["version"] != float64(7) || directory["custom_regions"] != true || directory["filter_explicit"] != true || !reflect.DeepEqual(directory["regions"], []any{"jp", "tw"}) {
		t.Errorf("directory settings %v", directory)
	}
	prefs := owner.request("GET", "/podcasts/queue/preferences", nil, 200)
	want := map[string]any{"action": "queue_next", "order": "asc", "auto_limit": float64(5), "skip_completed": false, "auto_continue": true}
	if prefs["default_action"] != "ignore" || prefs["auto_limit"] != float64(0) || prefs["auto_continue"] != false || !reflect.DeepEqual(prefs["shows"], map[string]any{"show-1": want}) {
		t.Errorf("queue preferences %v", prefs)
	}
	for _, id := range []string{"show-1", "b"} {
		feed := loadedFeed{title: id, episodes: []feedEpisode{{guid: "new", metadata: object{"guid": "new"}, published: time.Now()}}}
		if err := s.refreshFeed(ctx, feed, id); err != nil {
			t.Fatalf("refresh %s: %v", id, err)
		}
	}
	items := owner.request("GET", "/podcasts/queue", nil, 200)["items"].([]any)
	if len(items) != 2 || items[0].(map[string]any)["episode_id"] != importID("show-1", "new") || items[1].(map[string]any)["episode_id"] != "ep-1" {
		t.Fatalf("queue after refresh %v", items)
	}
}

func TestPodcastPreviousPostgresImport(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `
		INSERT INTO users(id,username,password_hash,profile) VALUES
			('a','a','','owner'),('b','b','','user'),('c','c','','user');
		INSERT INTO podcast_shows(id,title,feed_url,metadata,refresh_at) VALUES
			('one','One','https://example.com/1','{"serial":true,"auto_update":true,"last_updated_at":"2021-01-02T10:11:12+08:00","update_interval_minutes":90}',NULL),
			('two','Two','https://example.com/2','{"serial":true,"auto_update":true,"update_interval_minutes":60}','2030-01-01T00:00:00Z'),
			('off','Off','https://example.com/3','{"auto_update":false}',NULL);
		CREATE TABLE podcast_directories AS SELECT 'family' AS id,'家庭电台' AS name,true AS require_confirmation;
        CREATE TABLE podcast_directory_members AS SELECT 'family' AS library_id,'b' AS user_id,'editor' AS role,false AS displayed;
        CREATE TABLE podcast_publications AS SELECT 'family' AS library_id,'one' AS show_id,now() AS published_at;
        CREATE TABLE podcast_catalog_access AS SELECT 'c' AS user_id,'off' AS show_id;
        INSERT INTO podcast_follows VALUES('a','one'),('b','one'),('b','two'),('c','two');
		INSERT INTO podcast_queue_prefs VALUES
			('a','{"":{"action":"ignore","auto_limit":0,"episode_order":"follow","skip_completed":true,"auto_continue":false},
				"one":{"action":"queue_next","auto_limit":3,"episode_order":"off","skip_completed":false,"auto_continue":false}}'),
			('b','{"default_action":"queue_next","auto_limit":0,"auto_continue":false,
				"shows":{"one":{"action":"queue_last","auto_limit":0,"order":"desc","skip_completed":false,"auto_continue":false}}}');
	`)
	if err != nil {
		t.Fatal(err)
	}
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	for _, check := range []string{
		`SELECT count(*)=3 FROM podcast_library_shows WHERE library_id='family'`,
		`SELECT require_confirmation FROM podcast_libraries WHERE id='family'`,
		`SELECT count(*)=3 AND bool_and(role=CASE user_id WHEN 'a' THEN 'manager' WHEN 'b' THEN 'editor' ELSE 'viewer' END AND displayed=(user_id<>'b')) FROM podcast_library_members`,
		`SELECT count(*)=4 FROM podcast_active_follows`,
		`SELECT to_regclass('podcast_directories') IS NULL AND to_regclass('podcast_catalog_access') IS NULL`,
		`SELECT refresh_at='2021-01-02T03:41:12Z' FROM podcast_shows WHERE id='one'`,
		`SELECT refresh_at='2030-01-01T00:00:00Z' FROM podcast_shows WHERE id='two'`,
		`SELECT refresh_at IS NULL FROM podcast_shows WHERE id='off'`,
		`SELECT preferences='{"default_action":"ignore","auto_limit":0,"auto_continue":false,
			"shows":{"one":{"action":"queue_next","auto_limit":3,"order":"off","skip_completed":false,"auto_continue":false}}}' FROM podcast_queue_prefs WHERE user_id='a'`,
		`SELECT preferences @> '{"default_action":"queue_next","auto_limit":0,"auto_continue":false,
			"shows":{"one":{"action":"queue_last","order":"desc","auto_continue":false},"two":{"action":"ignore","order":"asc"}}}' FROM podcast_queue_prefs WHERE user_id='b'`,
		`SELECT preferences @> '{"default_action":"queue_last","auto_continue":true,
			"shows":{"two":{"action":"ignore","order":"asc","skip_completed":true,"auto_continue":true}}}' FROM podcast_queue_prefs WHERE user_id='c'`,
	} {
		var ok bool
		if err := s.db.QueryRow(ctx, check).Scan(&ok); err != nil || !ok {
			t.Errorf("%s: %v, %v", check, ok, err)
		}
	}
	if _, err := s.db.Exec(ctx, "UPDATE podcast_queue_prefs SET preferences=preferences #- '{shows,two}' WHERE user_id='c'"); err != nil {
		t.Fatal(err)
	}
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	var empty bool
	if err := s.db.QueryRow(ctx, "SELECT preferences->'shows'='{}' FROM podcast_queue_prefs WHERE user_id='c'").Scan(&empty); err != nil || !empty {
		t.Fatalf("restart re-applied a removed serial default: %v", err)
	}
}
