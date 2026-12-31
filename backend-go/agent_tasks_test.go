package main

import (
	"context"
	"encoding/json"
	"fmt"
	"maps"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestInspectionTrackEditions(t *testing.T) {
	track := func(id string, duration int, fields object) inspectionTrack {
		m := object{"album_id": "album", "disc_number": 1, "track_number": 8, "title": "人民不需要自由", "duration_ms": duration}
		maps.Copy(m, fields)
		return inspectionTrack{ID: id, Metadata: m}
	}
	original := track("original", 312000, object{"split_children": []any{"listed-child"}})
	edit := track("edit", 232000, object{"version": "人工纯享版"})
	tracks := []inspectionTrack{
		original, edit,
		track("part", 90000, object{"part_number": 2}),
		track("child", 180000, object{"split_source_id": original.ID}),
		track("listed-child", 132000, nil),
		track("conflict", 305000, object{"split_source_id": "other-source"}),
	}
	index := &inspectionIndex{
		tracks:    map[string]inspectionTrack{original.ID: original, edit.ID: edit},
		positions: map[string][]inspectionTrack{inspectionPositionKey(original): tracks},
		titles:    map[string][]inspectionTrack{inspectionKey(original): tracks},
	}
	rules := []string{"track_number_conflict", "same_title_versions", "possible_duplicate_recording"}
	if result := agentInspectTrack(edit, index, rules); len(result["issues"].([]string)) != 0 {
		t.Fatalf("explicit edit reported as a conflict: %v", result)
	}
	result := agentInspectTrack(original, index, rules)
	if !slices.Equal(result["issues"].([]string), rules[:2]) {
		t.Fatalf("missed conflicting track: %v", result)
	}
	findings := result["findings"].([]object)
	for _, finding := range findings {
		if !slices.Equal(finding["related_track_ids"].([]string), []string{"conflict", original.ID}) {
			t.Errorf("unrelated editions in finding: %v", finding)
		}
	}
	if !slices.Equal(findings[1]["duration_range_ms"].([]int), []int{305000, 312000}) {
		t.Errorf("duration range includes other editions: %v", findings[1])
	}
}

func TestInspectionAppendedTracks(t *testing.T) {
	for _, tc := range []struct {
		title, version, source string
		outOfRange             bool
	}{
		{"尾声", "隐藏彩蛋", "", false},
		{"尾声", "隐藏曲", "", false},
		{"尾声（隐藏曲）", "", "", false},
		{"尾声 (隐藏彩蛋)", "", "", false},
		{"尾声", "", "master", false},
		{"隐藏曲的故事", "现场版", "", true},
		{"尾声", "", "", true},
	} {
		track := inspectionTrack{ID: "tail", Metadata: object{"track_number": 12, "track_total": 10, "title": tc.title, "version": tc.version, "split_source_id": tc.source}}
		result := agentInspectTrack(track, &inspectionIndex{}, []string{"track_number_out_of_range"})
		if (len(result["issues"].([]string)) > 0) != tc.outOfRange {
			t.Errorf("unexpected range check for %+v: %v", tc, result)
		}
	}
}

func TestInspectionTasksAndSchedules(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("set WILDSTRING_TEST_POSTGRES_DSN to an isolated PostgreSQL database")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, serverSettingsSchema, musicSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema, agentCoverDraftSchema, agentTaskSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	prefix, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	owner, listener, library := prefix+"owner", prefix+"listener", prefix+"library"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1 OR id=$2`, owner, listener)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1`, library)
	for _, item := range []struct {
		sql  string
		args []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner'),($2,$2,'x','user')`, []any{owner, listener}},
		{`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 day'),($3,$4,now()+interval '1 day')`, []any{tokenHash(prefix + "owner-session"), owner, tokenHash(prefix + "listener-session"), listener}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Inspection')`, []any{library}},
		{`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager')`, []any{owner, library}},
	} {
		if _, err = db.Exec(ctx, item.sql, item.args...); err != nil {
			t.Fatal(err)
		}
	}
	for i := 1; i <= 2; i++ {
		meta := object{"title": "Same title", "artists": []string{"Artist"}, "album": "Album", "album_id": prefix + "album", "album_artists": []string{"Artist"}, "track_number": 1, "disc_number": 1, "duration_ms": 100000 + i*5000, "status": "available", "format": "flac", "has_cover": false}
		if _, err = db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES($1,$2,$3,1,1,$1,'synthetic',$4)`, fmt.Sprintf("%strack-%d", prefix, i), library, fmt.Sprintf("%d.flac", i), meta); err != nil {
			t.Fatal(err)
		}
	}
	s := &server{db: db}
	stopBackground := s.startBackground()
	defer stopBackground()
	mux := http.NewServeMux()
	s.registerAgentTasks(mux)
	s.registerAgentNotifications(mux)
	call := func(method, path, body, cookie string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("X-Wildstring-Library", library)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: cookie})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	session := prefix + "owner-session"
	w := call("POST", "/api/v1/agent/tasks", `{"scope":"library","max_calls":0,"use_ai":false}`, prefix+"listener-session")
	if w.Code != 403 {
		t.Fatalf("listener task: %d", w.Code)
	}
	// Editing the library grants local inspection, but cannot override either
	// server permission by manually submitting a background model task.
	if _, err = db.Exec(ctx, `INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'editor')`, listener, library); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_connections(id,name,shared,enabled,base_url,model,timeout,daily_call_budget,options) VALUES($1,'Shared',true,true,'http://localhost','mock',5,1,'{}')`, prefix); err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, `DELETE FROM go_agent_connections WHERE id=$1`, prefix)
	request := fmt.Sprintf(`{"scope":"library","max_calls":1,"use_ai":true,"connection_id":%q}`, prefix)
	for _, state := range []struct {
		active, account, connection bool
		code                        string
	}{
		{false, true, true, "ai_access_denied"},
		{true, false, true, "ai_background_denied"},
		{true, true, false, "ai_background_denied"},
	} {
		if _, err = db.Exec(ctx, `UPDATE users SET ai_enabled=$2,ai_background_allowed=$3 WHERE id=$1`, listener, state.active, state.account); err != nil {
			t.Fatal(err)
		}
		if _, err = db.Exec(ctx, `UPDATE go_agent_connections SET background_allowed=$2 WHERE id=$1`, prefix, state.connection); err != nil {
			t.Fatal(err)
		}
		w = call("POST", "/api/v1/agent/tasks", request, prefix+"listener-session")
		if w.Code != 403 || !strings.Contains(w.Body.String(), state.code) {
			t.Fatalf("inspection bypass: %d %s", w.Code, w.Body.String())
		}
	}
	w = call("POST", "/api/v1/agent/tasks", `{"scope":"library","max_calls":0,"use_ai":false}`, session)
	if w.Code != 200 {
		t.Fatalf("submit: %d %s", w.Code, w.Body.String())
	}
	var task struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &task); err != nil {
		t.Fatal(err)
	}
	await := func(id string) *httptest.ResponseRecorder {
		t.Helper()
		deadline := time.Now().Add(5 * time.Second)
		for {
			result := call("GET", "/api/v1/agent/tasks/"+id+"?group_by_issue=true&result_offset=0", "", session)
			if result.Code != 200 {
				t.Fatalf("task status: %d %s", result.Code, result.Body.String())
			}
			if strings.Contains(result.Body.String(), `"status":"succeeded"`) || strings.Contains(result.Body.String(), `"status":"failed"`) || strings.Contains(result.Body.String(), `"status":"partial"`) {
				return result
			}
			if time.Now().After(deadline) {
				t.Fatalf("task did not finish: %s", result.Body.String())
			}
			time.Sleep(20 * time.Millisecond)
		}
	}
	w = await(task.ID)
	if !strings.Contains(w.Body.String(), `"status":"succeeded"`) || !strings.Contains(w.Body.String(), `"processed":2`) || !strings.Contains(w.Body.String(), "track_number_conflict") || !strings.Contains(w.Body.String(), "same_title_versions") {
		t.Fatalf("inspection findings: %s", w.Body.String())
	}
	w = call("GET", "/api/v1/agent/notifications", "", session)
	if !strings.Contains(w.Body.String(), task.ID) {
		t.Fatalf("task notification: %s", w.Body.String())
	}
	schedule := `{"name":"Hourly","enabled":false,"interval_hours":1,"timezone":"Asia/Shanghai","parameters":{"scope":"library","max_tracks":500,"max_calls":0,"use_ai":false}}`
	w = call("POST", "/api/v1/agent/schedules", schedule, session)
	if w.Code != 200 {
		t.Fatalf("schedule create: %d %s", w.Code, w.Body.String())
	}
	var saved struct {
		ID      string `json:"id"`
		Version int    `json:"version"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &saved); err != nil {
		t.Fatal(err)
	}
	w = call("PATCH", "/api/v1/agent/schedules/"+saved.ID, `{"version":1,"enabled":true}`, session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"enabled":true`) {
		t.Fatalf("enable schedule: %d %s", w.Code, w.Body.String())
	}
	w = call("PATCH", "/api/v1/agent/schedules/"+saved.ID, `{"version":1,"enabled":false}`, session)
	if w.Code != 409 {
		t.Fatalf("stale schedule edit: %d", w.Code)
	}
	if _, err = db.Exec(ctx, `UPDATE go_agent_schedules SET next_run_at=now()-interval '1 hour' WHERE id=$1`, saved.ID); err != nil {
		t.Fatal(err)
	}
	s.agentDueSchedules(ctx)
	var scheduledID string
	if err = db.QueryRow(ctx, `SELECT id FROM go_agent_tasks WHERE schedule_id=$1`, saved.ID).Scan(&scheduledID); err != nil {
		t.Fatal(err)
	}
	w = await(scheduledID)
	if !strings.Contains(w.Body.String(), `"status":"succeeded"`) {
		t.Fatalf("scheduled task: %s", w.Body.String())
	}
	// A due cycle cannot create a duplicate while this schedule already has active work.
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_tasks(id,user_id,library_id,schedule_id,status,parameters,track_ids) VALUES($1,$2,$3,$4,'running','{}','{}')`, prefix+"active", owner, library, saved.ID); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `UPDATE go_agent_schedules SET next_run_at=now()-interval '1 hour' WHERE id=$1`, saved.ID); err != nil {
		t.Fatal(err)
	}
	s.agentDueSchedules(ctx)
	var count int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM go_agent_tasks WHERE schedule_id=$1`, saved.ID).Scan(&count); err != nil || count != 2 {
		t.Fatalf("duplicate schedule: %d %v", count, err)
	}
	if err = s.recoverAgentTasks(ctx); err != nil {
		t.Fatal(err)
	}
	var status string
	if err = db.QueryRow(ctx, `SELECT status FROM go_agent_tasks WHERE id=$1`, prefix+"active").Scan(&status); err != nil || status != "interrupted" {
		t.Fatalf("task recovery: %s %v", status, err)
	}
	w = call("DELETE", "/api/v1/agent/schedules/"+saved.ID, "", session)
	if w.Code != 200 {
		t.Fatalf("delete schedule: %d", w.Code)
	}
}
