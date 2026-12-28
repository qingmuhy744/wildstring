package main

import (
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func TestImportSQLiteAssistantAndInspections(t *testing.T) {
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
		INSERT INTO agent_preferences VALUES
			('admin','{"retention_days":14,"context_summary":false,"long_term_memory":false,"chat_max_calls":4,
				"telegram_enabled":true,"event_types":["draft.pending"],"min_severity":"error",
				"quiet_start":"22:00","quiet_end":"07:00","timezone":"Asia/Tokyo",
				"application_policy":{"mode":"automatic","kinds":["playlist"],"version":6}}'),
			('listener1','{"application_policy":{"mode":"automatic","kinds":["album_metadata","metadata"],"version":8}}');
		UPDATE users SET profile='librarian' WHERE id='listener1';
		UPDATE agent_connections SET base_url='http://127.0.0.1:1',enabled=1,daily_call_budget=0;
	`)
	if err != nil {
		t.Fatal(err)
	}
	ids := fx.TrackIDs
	params, _ := json.Marshal(object{"scope": "library", "track_ids": ids, "metadata_versions": map[string]int{ids[0]: 1, ids[1]: 99, ids[2]: 1}})
	first := object{"track_id": ids[0], "title": "Initial", "issues": []string{"missing_artist"}, "metadata_version": 1}
	for _, row := range []struct {
		id, status string
		results    []object
		checkpoint int
	}{
		{"complete", "succeeded", []object{first, {"track_id": ids[1], "issues": []string{}, "error_code": "track_not_found"}, {"track_id": ids[2], "issues": []string{}}, {"analysis": "Summary"}}, 3},
		{"resume", "cancelled", []object{first}, 1},
	} {
		results, _ := json.Marshal(row.results)
		_, err = src.Exec(`INSERT INTO agent_tasks(id,user_id,library_id,auth_version,status,parameters,checkpoint,counts,results,created_at,updated_at,trace_id)
			SELECT ?,'admin',id,1,?,?,?,json_object('issues',1,'processed',?,'total',3),?,datetime('now'),datetime('now'),'trace' FROM libraries`,
			row.id, row.status, string(params), row.checkpoint, row.checkpoint, string(results))
		if err != nil {
			t.Fatal(err)
		}
	}
	_, err = src.Exec(`
		INSERT INTO agent_tasks(id,user_id,library_id,auth_version,status,parameters,checkpoint,counts,results,created_at,updated_at,trace_id,credential_id,connection_version)
		SELECT scenario,'admin',library_id,1,'running',
			json_set(parameters,'$.use_ai',json('true'),'$._manual_ai_authorized',json('true'),'$.connection_id','conn-1','$.max_calls',1),
			3,json_set(counts,'$.calls',scenario='spent'),results,created_at,updated_at,trace_id,
			CASE WHEN scenario='tool' THEN 'old-credential' END, CASE WHEN scenario='changed' THEN 2 ELSE 1 END
		FROM agent_tasks CROSS JOIN (SELECT 'tool' AS scenario UNION ALL SELECT 'manual' UNION ALL SELECT 'changed' UNION ALL SELECT 'spent')
		WHERE id='complete'`)
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	if _, err := importSQLite(ctx, s.db, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name()}); err != nil {
		t.Fatal(err)
	}
	if err := s.startDiagnostics(ctx, ctx); err != nil {
		t.Fatal(err)
	}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	grantImportedMusic(t, s.db)
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	assistant := client.request("GET", "/agent/assistant-preferences", nil, 200)
	if assistant["retention_days"] != float64(14) || assistant["context_summary"] != false || assistant["long_term_memory"] != false || assistant["chat_max_calls"] != float64(4) {
		t.Errorf("assistant settings: %v", assistant)
	}
	notifications := client.request("GET", "/agent/notification-preferences", nil, 200)
	if notifications["telegram_enabled"] != true || notifications["min_severity"] != "error" || notifications["quiet_start"] != "22:00" || notifications["quiet_end"] != "07:00" || notifications["timezone"] != "Asia/Tokyo" || !reflect.DeepEqual(notifications["event_types"], []any{"draft.pending"}) {
		t.Errorf("notification settings: %v", notifications)
	}
	policy := client.request("GET", "/agent/application-policy", nil, 200)
	if policy["mode"] != "automatic" || policy["version"] != float64(6) || !reflect.DeepEqual(policy["kinds"], []any{"playlist"}) {
		t.Errorf("application settings: %v", policy)
	}
	other, err := agentApplicationPolicyFor(ctx, s.db, user{ID: "listener1", Profile: "user"}, false)
	if err != nil || other.Version != 8 || len(other.Kinds) != 0 {
		t.Errorf("unauthorized automatic kinds: %v, %v", other, err)
	}

	doc := client.request("GET", "/agent/tasks/complete?group_by_issue=true&result_offset=0&issue=inspection_failed", nil, 200)
	visible := doc["parameters"].(map[string]any)
	if visible["track_ids"] != nil || visible["metadata_versions"] != nil || visible["_manual_ai_authorized"] != nil || visible["_connection_version"] != nil || doc["result_total"] != float64(1) || len(doc["issue_groups"].([]any)) != 2 || len(doc["analyses"].([]any)) != 1 {
		t.Errorf("paged inspection: %v", doc)
	}
	resume := func(id string) map[string]any {
		t.Helper()
		path := "/agent/tasks/" + id
		client.request("POST", path+"/resume", object{}, 200)
		deadline := time.Now().Add(5 * time.Second)
		for {
			result := client.request("GET", path+"?result_offset=0", nil, 200)
			if (result["status"] != "running" && result["status"] != "queued") || time.Now().After(deadline) {
				return result
			}
			time.Sleep(20 * time.Millisecond)
		}
	}
	// A zero daily limit lets us distinguish a valid single-task grant
	// from a permission refusal without making any external request.
	for id, code := range map[string]string{
		"manual": "ai_daily_budget_exhausted", "tool": "background_authorization_changed",
		"changed": "background_authorization_changed", "spent": "agent_task_budget_exhausted",
	} {
		if task := resume(id); task["error_code"] != code {
			t.Errorf("resume %s expected %s: %v", id, code, task)
		}
	}
	doc = resume("resume")
	results := doc["results"].([]any)
	if len(results) != 3 || doc["checkpoint"] != float64(3) || doc["counts"].(map[string]any)["processed"] != float64(3) || doc["status"] != "partial" {
		t.Fatalf("resumed inspection: %v", doc)
	}
	for i, record := range results {
		if record.(map[string]any)["track_id"] != ids[i] {
			t.Fatalf("changed snapshot order: %v", results)
		}
	}
	if results[0].(map[string]any)["title"] != "Initial" || doc["counts"].(map[string]any)["skipped"] != float64(1) {
		t.Fatalf("lost prior result or changed track version: %v", doc)
	}
	client.request("POST", "/agent/tools/get_task_diagnostics", object{"task_id": "complete"}, 200)
	if _, err := s.db.Exec(ctx, "UPDATE libraries SET enabled=false"); err != nil {
		t.Fatal(err)
	}
	client.request("POST", "/agent/tools/get_task_diagnostics", object{"task_id": "complete"}, 404)
	client.request("GET", "/agent/tasks/complete?result_offset=0", nil, 404)
	if list := client.request("GET", "/agent/tasks", nil, 200); list["total"] != float64(0) {
		t.Fatalf("inspection visible after losing library access: %v", list)
	}
}

func TestPreviousPostgresInspectionImport(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `
		INSERT INTO users(id,username,password_hash,profile) VALUES('u','u','','owner');
		INSERT INTO go_agent_tasks(id,user_id,library_id,status,parameters,track_ids,checkpoint,results)
			SELECT task,'u','l','cancelled','{"track_ids":["b","a"],"metadata_versions":{"b":2,"a":1}}','{}',1,
				'[{"track_id":"b","issues":["missing_artist"]}]'
			FROM unnest(ARRAY['legacy','edited']) task;
		INSERT INTO go_agent_task_results VALUES('edited',0,'{"track_id":"b","issues":[],"title":"changed"}');
	`)
	if err != nil {
		t.Fatal(err)
	}
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	var ok bool
	err = s.db.QueryRow(ctx, `SELECT track_ids=ARRAY['b','a'] AND NOT (parameters ? 'track_ids')
		AND (SELECT result->'issues' ? 'missing_artist' FROM go_agent_task_results WHERE task_id='legacy' AND position=0)
		AND (SELECT result->>'title'='changed' FROM go_agent_task_results WHERE task_id='edited' AND position=0)
		FROM go_agent_tasks WHERE id='legacy'`).Scan(&ok)
	if err != nil || !ok {
		t.Fatalf("previous inspection import: %v, %v", ok, err)
	}
}
