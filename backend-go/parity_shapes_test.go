package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func assertHasKeys(t *testing.T, label string, m map[string]any, keys ...string) {
	t.Helper()
	for _, k := range keys {
		if _, ok := m[k]; !ok {
			t.Errorf("%s: missing key %q (have: %v)", label, k, m)
		}
	}
}

func assertNoKeys(t *testing.T, label string, m map[string]any, keys ...string) {
	t.Helper()
	for _, k := range keys {
		if _, ok := m[k]; ok {
			t.Errorf("%s: unexpected extra key %q", label, k)
		}
	}
}

func assertRawFloat(t *testing.T, label string, raw []byte, path ...string) {
	t.Helper()
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var cur any
	if err := dec.Decode(&cur); err != nil {
		t.Fatalf("%s: decode error: %v", label, err)
	}
	for _, p := range path {
		obj, ok := cur.(map[string]any)
		if !ok {
			t.Fatalf("%s: expected object at %q", label, p)
		}
		cur, ok = obj[p]
		if !ok {
			t.Fatalf("%s: missing key %q", label, p)
		}
	}
	num, ok := cur.(json.Number)
	if !ok {
		t.Fatalf("%s: expected JSON number at %v, got %T (%v)", label, path, cur, cur)
	}
	if !strings.ContainsAny(num.String(), ".eE") {
		t.Errorf("%s: expected float representation at %v, got integer %s", label, path, num.String())
	}
}

func TestParityShapesPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const release = "1.2.3-test"
	t.Setenv("WILDSTRING_APP_VERSION", release)
	t.Setenv("WILDSTRING_BUILD_NUMBER", "247")
	t.Setenv("WILDSTRING_COMMIT_SHA", strings.Repeat("AC", 20))
	t.Setenv("WILDSTRING_COMMIT_TIME", "2026-12-24T01:02:03+08:00")
	t.Setenv("WILDSTRING_DIRTY", "1")
	t.Setenv("WILDSTRING_CONNECTION_POLICY", "mixed")
	t.Setenv("WILDSTRING_GO_ADDR", "0.0.0.0:8000")
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	s.dataDir = t.TempDir()
	const password = "parity-test-password-123"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	s.dummyHash = hash
	if err := s.startDiagnostics(ctx); err != nil {
		t.Fatal(err)
	}
	h := s.handler(t.TempDir())

	call := func(method, path, body string, cookie *http.Cookie, bearer string, want int) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequest(method, "http://wildstring.test"+path, strings.NewReader(body))
		req.Host = "wildstring.test"
		req.Header.Set("X-Wildstring-Client", "web")
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if cookie != nil {
			req.AddCookie(cookie)
		}
		if bearer != "" {
			req.Header.Set("Authorization", "Bearer "+bearer)
		}
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != want {
			t.Fatalf("%s %s: status %d want %d, body=%s", method, path, rec.Code, want, rec.Body.String())
		}
		return rec
	}

	decode := func(t *testing.T, label string, rec *httptest.ResponseRecorder) map[string]any {
		t.Helper()
		var out map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
			t.Fatalf("%s: invalid JSON %q: %v", label, rec.Body.String(), err)
		}
		return out
	}

	// 1. /health and /health/ready
	health := decode(t, "health", call("GET", "/health", "", nil, "", 200))
	assertHasKeys(t, "health", health, "status", "version")

	ready := decode(t, "health_ready", call("GET", "/health/ready", "", nil, "", 200))
	assertHasKeys(t, "health_ready", ready, "status", "checks")
	checks := ready["checks"].(map[string]any)
	assertHasKeys(t, "health_ready.checks", checks, "data_directory", "music_directory", "database")

	// 2. auth_login, auth_status, user_create, user_update
	loginRec := call("POST", "/api/v1/auth/login", `{"username":"admin","password":"`+password+`"}`, nil, "", 200)
	cookie := loginRec.Result().Cookies()[0]
	login := decode(t, "auth_login", loginRec)
	assertHasKeys(t, "auth_login", login, "id", "username", "display_name", "email", "enabled", "language", "profile", "version")
	if _, ok := login["display_name"].(string); !ok {
		t.Errorf("auth_login.display_name want string, got %T", login["display_name"])
	}
	if _, ok := login["email"].(string); !ok {
		t.Errorf("auth_login.email want string, got %T", login["email"])
	}

	status := decode(t, "auth_status", call("GET", "/api/v1/auth/status", "", cookie, "", 200))
	assertHasKeys(t, "auth_status", status, "authenticated", "build", "capabilities", "configured", "language", "server", "user", "version")
	assertHasKeys(t, "auth_status.build", status["build"].(map[string]any), "build_number", "commit_sha", "commit_time", "dirty")
	if _, ok := status["user"].(map[string]any)["display_name"].(string); !ok {
		t.Errorf("auth_status.user.display_name want string")
	}

	createdUser := decode(t, "user_create", call("POST", "/api/v1/manage/users", `{"username":"listener1","password":"listener-password-123","profile":"user"}`, cookie, "", 201))
	if _, ok := createdUser["display_name"].(string); !ok {
		t.Errorf("user_create.display_name want string, got %T", createdUser["display_name"])
	}
	if _, ok := createdUser["email"].(string); !ok {
		t.Errorf("user_create.email want string, got %T", createdUser["email"])
	}
	uid := createdUser["id"].(string)
	updatedUser := decode(t, "user_update", call("PUT", "/api/v1/manage/users/"+uid, `{"version":1,"profile":"user","enabled":true}`, cookie, "", 200))
	if _, ok := updatedUser["display_name"].(string); !ok {
		t.Errorf("user_update.display_name want string, got %T", updatedUser["display_name"])
	}

	// 3. diagnostics_status
	diag := decode(t, "diagnostics_status", call("GET", "/api/v1/manage/diagnostics/status", "", cookie, "", 200))
	assertHasKeys(t, "diagnostics_status", diag, "agent_available", "build", "external_services", "logging", "schema_version", "version")
	assertHasKeys(t, "diagnostics_status.build", diag["build"].(map[string]any), "build_number", "commit_sha", "commit_time", "dirty")
	assertHasKeys(t, "diagnostics_status.logging", diag["logging"].(map[string]any), "dropped_events", "level", "capture_stack", "debug_module", "debug_until", "degraded", "max_bytes", "retention_days")

	overview := decode(t, "overview", call("GET", "/api/v1/manage/overview", "", cookie, "", 200))
	deployment := overview["deployment"].(map[string]any)
	if deployment["host"] != "0.0.0.0" || deployment["port"] != float64(8000) || deployment["connection_policy"] != "mixed" {
		t.Errorf("deployment does not reflect server configuration: %v", deployment)
	}
	var schema float64
	if err := s.db.QueryRow(ctx, "SELECT max(version) FROM schema_migrations").Scan(&schema); err != nil {
		t.Fatal(err)
	}
	if diag["schema_version"] != schema || overview["schema_version"] != schema {
		t.Errorf("expected application schema %v, got diagnostics %v, overview %v", schema, diag["schema_version"], overview["schema_version"])
	}
	for name, response := range map[string]map[string]any{"auth": status, "diagnostics": diag, "overview": overview} {
		build, _ := response["build"].(map[string]any)
		if build["build_number"] != float64(247) || build["commit_sha"] != strings.Repeat("ac", 20) || build["commit_time"] != "2026-12-23T17:02:03Z" || build["dirty"] != true {
			t.Errorf("%s: incorrect build metadata: %v", name, build)
		}
	}

	// 4. cast devices & nodes
	castDevs := decode(t, "cast_devices", call("GET", "/api/v1/cast/devices", "", cookie, "", 200))
	assertHasKeys(t, "cast_devices", castDevs, "devices", "nodes", "states")
	castNodes := decode(t, "cast_nodes", call("GET", "/api/v1/cast/nodes", "", cookie, "", 200))
	assertHasKeys(t, "cast_nodes", castNodes, "items")
	assertNoKeys(t, "cast_nodes", castNodes, "nodes")

	// 5. playback gain floats
	gainRec := call("GET", "/api/v1/playback/gain-settings", "", cookie, "", 200)
	assertRawFloat(t, "playback_gain_settings.preamp_db", gainRec.Body.Bytes(), "preamp_db")

	// Seed a synthetic library + track for track/playlist/metadata/history/lyrics/release-lock tests
	_, err = s.db.Exec(ctx, `
		INSERT INTO libraries(id,name,enabled) VALUES('lib1','Test Lib',true); INSERT INTO user_library_access(user_id,library_id,role) VALUES('admin','lib1','manager');
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,metadata,lyrics,sort_key,search_text)
		VALUES('trk1','lib1','test.flac',100,1000,'{"id":"trk1","library_id":"lib1","album_id":"alb1","title":"Song A","title_source":"tag","artists":["Artist A"],"album":"Test Album","album_artists":["Artist A"],"track_number":1,"disc_number":1,"duration_ms":180000,"format":"flac","sample_rate":44100,"channels":2,"has_cover":false,"size_bytes":100,"status":"available","added_at":"2026-01-01T00:00:00Z","artist_credit":"Artist A","album_artist_credit":"Artist A","composers":[],"lyricists":[],"arrangers":[],"vocalists":[],"genres":[],"track_total":null,"disc_total":null,"release_date":null,"original_date":null,"external_ids":{},"label":"","catalog_number":"","description":"","tags":[]}'::jsonb,'{"kind":"none","source":null,"lines":[]}'::jsonb,'song a','song a artist a');
	`)
	if err != nil {
		t.Fatal(err)
	}

	trackGainRec := call("GET", "/api/v1/tracks/trk1/playback-gain", "", cookie, "", 200)
	assertRawFloat(t, "track_playback_gain.applied_db", trackGainRec.Body.Bytes(), "applied_db")
	assertRawFloat(t, "track_playback_gain.factor", trackGainRec.Body.Bytes(), "factor")
	assertRawFloat(t, "track_playback_gain.settings.preamp_db", trackGainRec.Body.Bytes(), "settings", "preamp_db")

	// 6. playlists created_at / updated_at
	plCreate := decode(t, "playlist_create", call("POST", "/api/v1/playlists", `{"name":"My List"}`, cookie, "", 201))
	assertHasKeys(t, "playlist_create", plCreate, "id", "name", "kind", "version", "track_count", "duration_ms", "cover_track_id", "definition", "created_at", "updated_at")
	pid := plCreate["id"].(string)
	plGet := decode(t, "playlist_get", call("GET", "/api/v1/playlists/"+pid, "", cookie, "", 200))
	assertHasKeys(t, "playlist_get", plGet, "created_at", "updated_at")
	plList := decode(t, "playlists_list", call("GET", "/api/v1/playlists", "", cookie, "", 200))
	for _, raw := range plList["items"].([]any) {
		assertHasKeys(t, "playlists_list.item", raw.(map[string]any), "created_at", "updated_at")
	}
	plSmart := decode(t, "smart_playlist_create", call("POST", "/api/v1/playlists", `{"name":"Smart List","kind":"smart","definition":{"all":[{"contains":{"title":"Song"}}]}}`, cookie, "", 201))
	assertHasKeys(t, "smart_playlist_create", plSmart, "created_at", "updated_at")

	// 7. manage track metadata & history (has_entries = true!) & restore
	metaGet := decode(t, "metadata_get", call("GET", "/api/v1/manage/tracks/trk1/metadata", "", cookie, "", 200))
	assertNoKeys(t, "metadata_get.effective", metaGet["effective"].(map[string]any), "id", "library_id", "added_at", "duration_ms", "relative_path", "status")
	assertNoKeys(t, "metadata_get.observed", metaGet["observed"].(map[string]any), "added_at", "album_id", "duration_ms", "relative_path", "status")
	metaPut := decode(t, "metadata_put", call("PUT", "/api/v1/manage/tracks/trk1/metadata", `{"version":1,"overrides":{"title":"Edited Song A"}}`, cookie, "", 200))
	assertHasKeys(t, "metadata_put.origins", metaPut["origins"].(map[string]any), "title")

	histList := decode(t, "history_list", call("GET", "/api/v1/manage/tracks/trk1/history", "", cookie, "", 200))
	histItems := histList["items"].([]any)
	if len(histItems) == 0 {
		t.Fatalf("history_list: expected at least 1 entry after metadata edit, got 0")
	}
	firstHist := histItems[0].(map[string]any)
	assertHasKeys(t, "history_list.item", firstHist, "id", "object_kind", "object_id", "user_id", "username", "source", "source_ref", "before_version", "after_version", "summary", "created_at")
	assertHasKeys(t, "history_list.summary", firstHist["summary"].(map[string]any), "changed_fields")
	entryID := firstHist["id"].(string)

	histDetail := decode(t, "history_detail", call("GET", "/api/v1/manage/tracks/trk1/history/"+entryID, "", cookie, "", 200))
	assertHasKeys(t, "history_detail", histDetail, "before_snapshot", "after_snapshot", "object_kind", "source", "source_ref", "before_version", "after_version", "summary", "user_id", "username", "created_at")

	restoreURL := "/api/v1/manage/tracks/trk1/history/" + entryID + "/restore"
	call("POST", restoreURL, `{"target":"before","version":1}`, cookie, "", 409)
	restorePayload, _ := json.Marshal(object{"target": "before", "version": metaPut["version"]})
	histRestore := decode(t, "history_restore", call("POST", restoreURL, string(restorePayload), cookie, "", 200))
	assertHasKeys(t, "history_restore", histRestore, "object_kind", "track_id", "restored", "record")
	assertHasKeys(t, "history_restore.record", histRestore["record"].(map[string]any), "track_id", "version", "observed", "overrides", "effective", "origins", "path", "source_filename", "source_stem", "source_path", "album_id")

	// 8. album release lock
	albID := histRestore["record"].(map[string]any)["album_id"].(string)
	lockGet := decode(t, "release_lock_get_unlocked", call("GET", "/api/v1/manage/albums/"+albID+"/release-lock", "", cookie, "", 200))
	assertHasKeys(t, "release_lock_get_unlocked", lockGet, "album_id", "locked")
	assertNoKeys(t, "release_lock_get_unlocked", lockGet, "release_lock")
	if lockGet["locked"] != false {
		t.Errorf("expected locked=false, got %v", lockGet["locked"])
	}
	lockPut := decode(t, "release_lock_put", call("PUT", "/api/v1/manage/albums/"+albID+"/release-lock", `{"provider":"musicbrainz","release_id":"mbid-1","snapshot":{"title":"Test Album"}}`, cookie, "", 200))
	assertHasKeys(t, "release_lock_put", lockPut, "album_id", "library_id", "provider", "release_id", "source_url", "snapshot", "version", "created_at", "updated_at", "locked")
	if lockPut["locked"] != true {
		t.Errorf("expected locked=true, got %v", lockPut["locked"])
	}
	lockDel := decode(t, "release_lock_delete", call("DELETE", "/api/v1/manage/albums/"+albID+"/release-lock?version=1", "", cookie, "", 200))
	assertHasKeys(t, "release_lock_delete", lockDel, "album_id", "cleared")

	// 9. manage track lyrics & alignments
	lyricsGet := decode(t, "manage_track_lyrics", call("GET", "/api/v1/manage/tracks/trk1/lyrics", "", cookie, "", 200))
	assertHasKeys(t, "manage_track_lyrics", lyricsGet, "track_id", "version", "file_version", "override", "selected_candidate", "observed", "observed_text", "effective", "source_digest", "text")
	alignList := decode(t, "lyrics_alignments_list", call("GET", "/api/v1/manage/tracks/trk1/lyrics/alignments", "", cookie, "", 200))
	assertHasKeys(t, "lyrics_alignments_list", alignList, "job_id")
	assertNoKeys(t, "lyrics_alignments_list", alignList, "items")

	// 10. transcription workers CRUD
	twList := decode(t, "transcription_workers_list", call("GET", "/api/v1/podcasts/transcription-workers", "", cookie, "", 200))
	assertHasKeys(t, "transcription_workers_list", twList, "workers", "libraries", "book_libraries", "queue")
	assertHasKeys(t, "transcription_workers_list.queue", twList["queue"].(map[string]any), "transcribe", "audiobook", "voiceprint_only", "lyrics_align", "text_embed", "paused", "retry", "expired", "prefetched")

	twCreate := decode(t, "transcription_worker_create", call("POST", "/api/v1/podcasts/transcription-workers", `{"name":"worker-1"}`, cookie, "", 200))
	assertHasKeys(t, "transcription_worker_create", twCreate, "token", "worker")
	twWorker := twCreate["worker"].(map[string]any)
	assertHasKeys(t, "transcription_worker_create.worker", twWorker, "id", "name", "token_prefix", "capabilities", "protocol_version", "online", "created_at", "last_seen_at")
	if _, hasJT := twWorker["capabilities"].(map[string]any)["job_types"]; hasJT {
		t.Errorf("transcription_worker_create.worker.capabilities should not default job_types")
	}
	twID := twWorker["id"].(string)
	twDel := decode(t, "transcription_worker_delete", call("DELETE", "/api/v1/podcasts/transcription-workers/"+twID, "", cookie, "", 200))
	assertHasKeys(t, "transcription_worker_delete", twDel, "id", "status")
	assertNoKeys(t, "transcription_worker_delete", twDel, "deleted")

	// 11. agent conversations DELETE 200, credentials version + DELETE 200, notifications keys
	conv := decode(t, "agent_conversation_create", call("POST", "/api/v1/agent/conversations", `{"title":"parity"}`, cookie, "", 200))
	convDel := decode(t, "agent_conversation_delete", call("DELETE", "/api/v1/agent/conversations/"+conv["id"].(string), "", cookie, "", 200))
	assertHasKeys(t, "agent_conversation_delete", convDel, "ok")

	cred := decode(t, "agent_credential_create", call("POST", "/api/v1/agent/credentials", `{"name":"parity-cred","scopes":["library:read"],"expires_in_days":1}`, cookie, "", 200))
	assertHasKeys(t, "agent_credential_create", cred, "id", "name", "scopes", "created_at", "expires_at", "revoked_at", "version", "token")
	bearer := cred["token"].(string)

	// 12. MCP initialize & tools/list
	initResp := decode(t, "mcp_initialize", call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"parity","version":"1"}}}`, nil, bearer, 200))
	initRes := initResp["result"].(map[string]any)
	caps := initRes["capabilities"].(map[string]any)
	assertHasKeys(t, "mcp.capabilities.tools", caps["tools"].(map[string]any), "listChanged")
	assertHasKeys(t, "mcp.capabilities.prompts", caps["prompts"].(map[string]any), "listChanged")
	assertHasKeys(t, "mcp.capabilities.resources", caps["resources"].(map[string]any), "listChanged", "subscribe")
	serverInfo := initRes["serverInfo"].(map[string]any)
	for name, response := range map[string]map[string]any{"health": health, "auth": status, "diagnostics": diag, "overview": overview, "MCP": serverInfo} {
		if response["version"] != release {
			t.Errorf("%s version %v, want %s", name, response["version"], release)
		}
	}
	icons, ok := serverInfo["icons"].([]any)
	if !ok || len(icons) < 2 {
		t.Fatalf("mcp.serverInfo.icons expected >=2 icons, got %v", serverInfo["icons"])
	}
	assertHasKeys(t, "mcp.serverInfo.icon[0]", icons[0].(map[string]any), "src", "mimeType", "sizes")

	toolsResp := decode(t, "mcp_tools_list", call("POST", "/mcp", `{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}`, nil, bearer, 200))
	tools := toolsResp["result"].(map[string]any)["tools"].([]any)
	if len(tools) == 0 {
		t.Fatal("mcp tools/list returned 0 tools")
	}
	for _, raw := range tools {
		tool := raw.(map[string]any)
		assertHasKeys(t, "mcp.tool", tool, "name", "description", "inputSchema", "annotations")
		assertHasKeys(t, "mcp.tool.annotations", tool["annotations"].(map[string]any), "readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint")
	}

	credDel := decode(t, "agent_credential_revoke", call("DELETE", "/api/v1/agent/credentials/"+cred["id"].(string), "", cookie, "", 200))
	assertHasKeys(t, "agent_credential_revoke", credDel, "ok")

	// Seed a notification and assert all 22 item keys
	_, err = s.db.Exec(ctx, `INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,severity) VALUES('n1','admin','draft.pending','Title','Summary','info')`)
	if err != nil {
		t.Fatal(err)
	}
	notif := decode(t, "agent_notifications_list", call("GET", "/api/v1/agent/notifications", "", cookie, "", 200))
	notifItems := notif["items"].([]any)
	if len(notifItems) != 1 {
		t.Fatalf("expected 1 notification, got %d", len(notifItems))
	}
	assertHasKeys(t, "agent_notifications.item", notifItems[0].(map[string]any),
		"id", "event_id", "event_type", "title", "summary", "severity", "task_id",
		"draft_id", "draft_status", "draft_kind", "draft_version", "draft_revertible",
		"trace_id", "created_at", "read_at", "version", "detail_route", "counts", "actions",
	)
	assertHasKeys(t, "agent_notifications.item.counts", notifItems[0].(map[string]any)["counts"].(map[string]any), "completed", "total")
}
