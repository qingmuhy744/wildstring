package main

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestAgentAccessMigration(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `
 INSERT INTO users(id,username,profile,password_hash) VALUES ('admin','admin','owner','x'),('member','member','user','x');
 ALTER TABLE go_agent_connections ADD COLUMN scope text NOT NULL DEFAULT 'personal',ADD COLUMN user_id text NOT NULL REFERENCES users;
 INSERT INTO go_agent_connections(id,user_id,scope,shared,name,base_url,model,secret_ref,timeout,daily_call_budget,enabled,options)
 SELECT id,actor,scope,true,id,'http://localhost','m',id,10,10,true,'{}' FROM (VALUES
 ('server','admin','instance'),('mine','admin','personal'),('theirs','member','personal'),('former','member','instance')) x(id,actor,scope);
 INSERT INTO go_agent_connection_usage SELECT id,current_date,7 FROM go_agent_connections;
 CREATE TABLE go_agent_endpoint_policy(singleton boolean);
 DROP TABLE go_agent_search_settings,go_agent_search_usage;
 CREATE TABLE go_agent_search_settings(user_id text PRIMARY KEY REFERENCES users,secret_ref text);
 CREATE TABLE go_agent_search_usage(user_id text REFERENCES users,day date,requests int,PRIMARY KEY(user_id,day));
 INSERT INTO go_agent_search_settings VALUES('admin','private-search');
 INSERT INTO go_agent_conversations(id,user_id,title,connection_id) VALUES('chat','member','saved','theirs');
 `); err != nil {
		t.Fatal(err)
	}
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	var ok bool
	if err := s.db.QueryRow(ctx, `SELECT (SELECT array_agg(secret_ref) FROM go_agent_connections)=ARRAY['server']
 AND (SELECT sum(calls) FROM go_agent_connection_usage)=7
 AND (SELECT title FROM go_agent_conversations WHERE id='chat')='saved'
 AND to_regclass('go_agent_endpoint_policy') IS NULL
 AND NOT EXISTS(SELECT FROM go_agent_search_settings)
 AND NOT EXISTS(SELECT FROM go_agent_access WHERE id='member' AND enabled)`).Scan(&ok); err != nil || !ok {
		t.Fatalf("unexpected migrated agent access: %v %v", ok, err)
	}
}

func TestAgentQuotaAndRevocation(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,profile,password_hash,ai_enabled,ai_daily_limit) VALUES ('listener','listener','user','x',true,1);
 INSERT INTO go_agent_connections(id,name,base_url,model,timeout,daily_call_budget,enabled,shared,background_allowed,options)
 SELECT id,id,'http://localhost','m',10,1,true,true,true,'{"protocol":"chat_completions"}' FROM (VALUES ('one'),('two')) x(id);`)
	exec(`INSERT INTO go_agent_user_usage VALUES('listener',$1::date-1,9)`, agentUsageDay(time.Now()))
	u := user{ID: "listener", Profile: "user"}
	one, err := s.agentConnection(ctx, u, "one")
	if err != nil {
		t.Fatal(err)
	}
	two, err := s.agentConnection(ctx, u, "two")
	if err != nil {
		t.Fatal(err)
	}
	call := func(ctx context.Context, c modelConnection, want error) {
		t.Helper()
		_, err := s.agentModelCall(ctx, u, c, []object{{"role": "user", "content": "test"}}, false, nil)
		if err != want {
			t.Fatalf("model %s: got %v, want %v", c.ID, err, want)
		}
	}
	check := func(used int) {
		t.Helper()
		c, err := s.agentConnection(ctx, u, one.ID)
		if err != nil || c.DailyCallsUsed != used || c.DailyCallsRemaining != 1-used || c.Timezone != agentUsageZone.String() {
			t.Fatalf("connection after call: used=%d remaining=%d err=%v", c.DailyCallsUsed, c.DailyCallsRemaining, err)
		}
		a, err := s.loadAgentAccess(ctx, u.ID)
		if err != nil || a.Timezone != c.Timezone || a.UsedToday != used || a.Remaining == nil || *a.Remaining != 1-used {
			t.Fatalf("access after call: %+v %v", a, err)
		}
	}
	// A second model must observe an in-flight reservation on the same account.
	// Neither upstream failure nor cancellation consumes either limit.
	canceled, cancel := context.WithCancel(ctx)
	defer cancel()
	sent := 0
	s.agentTransport = contractTransport(func(req *http.Request) (*http.Response, error) {
		sent++
		switch sent {
		case 1:
			call(ctx, two, failure(429, "ai_daily_limit_exhausted"))
			return &http.Response{StatusCode: 503, Body: http.NoBody}, nil
		case 2:
			return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"choices":[]}`))}, nil
		case 3:
			cancel()
			return nil, context.DeadlineExceeded
		default:
			return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"ok"}}]}`))}, nil
		}
	})
	call(ctx, one, failure(502, "ai_request_failed"))
	check(0)
	call(ctx, one, failure(502, "ai_response_invalid"))
	check(0)
	call(canceled, one, failure(502, "ai_request_failed"))
	check(0)
	background := context.WithValue(ctx, agentBackgroundKey{}, true)
	call(background, one, failure(403, "ai_background_denied"))
	exec("UPDATE users SET ai_background_allowed=true")
	call(background, one, nil)
	check(1)
	call(ctx, two, failure(429, "ai_daily_limit_exhausted"))
	exec("UPDATE users SET ai_daily_limit=NULL")
	call(ctx, one, failure(429, "ai_daily_budget_exhausted"))
	exec("UPDATE users SET ai_enabled=false")
	call(ctx, two, failure(403, "ai_access_denied"))
	if sent != 4 {
		t.Fatalf("unexpected requests: %d", sent)
	}
	a, err := s.loadAgentAccess(ctx, u.ID)
	if err != nil || a.Enabled || a.UsedToday != 1 || a.Remaining != nil {
		t.Fatalf("revoked access: %+v %v", a, err)
	}
}

func TestAgentUsageDay(t *testing.T) {
	for _, tc := range []struct {
		tz, wantZone, wantDate string
	}{
		{"", "Asia/Shanghai", "2026-06-02"},
		{"invalid-zone", "Asia/Shanghai", "2026-06-02"},
		{"America/New_York", "America/New_York", "2026-06-01"},
		{"UTC", "UTC", "2026-06-01"},
	} {
		t.Setenv("TZ", tc.tz)
		zone := agentLocation()
		at := time.Date(2026, 6, 1, 16, 0, 0, 0, time.UTC)
		if zone.String() != tc.wantZone || at.In(zone).Format(time.DateOnly) != tc.wantDate {
			t.Errorf("TZ=%q: %s", tc.tz, at.In(zone))
		}
	}
	midnight := time.Date(2026, 6, 2, 0, 0, 0, 0, agentUsageZone)
	if agentUsageDay(midnight.Add(-time.Second)).Format(time.DateOnly) != "2026-06-01" || agentUsageDay(midnight).Format(time.DateOnly) != "2026-06-02" {
		t.Fatal("usage did not roll over at local midnight")
	}
}

func TestAssistantRetention(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	// Simulate an upgrade from jobs without timestamps. Their age is unknown.
	if _, err := s.db.Exec(ctx, `
 INSERT INTO users(id,username,profile,password_hash) VALUES ('owner','owner','owner','x');
 ALTER TABLE go_agent_book_jobs DROP COLUMN created_at;
 INSERT INTO go_agent_book_jobs VALUES ('legacy','owner','{"status":"completed"}');
 `+booksSchema+`
 INSERT INTO go_agent_book_jobs VALUES
 ('expired','owner','{"status":"completed"}',now()-interval '31 days'),
 ('failed','owner','{"status":"failed"}',now()-interval '31 days'),
 ('running','owner','{"status":"running"}',now()-interval '31 days');
 INSERT INTO go_agent_review_receipts(user_id,idempotency_key,fingerprint,result,created_at) VALUES
 ('owner','old','a','{}',now()-interval '181 days'),('owner','recent','b','{}',now()-interval '179 days');
 INSERT INTO go_agent_search_sources VALUES
 ('expired','owner','{}',now()-interval '1 minute'),('live','owner','{}',now()+interval '1 hour');
 INSERT INTO go_agent_connections(id,name,base_url,model,timeout,daily_call_budget,enabled,options)
 VALUES ('model','test','http://localhost','mock',10,1,true,'{}');
 INSERT INTO go_agent_user_usage VALUES ('owner','2026-06-01',1),('owner','2026-06-02',2);
 INSERT INTO go_agent_connection_usage SELECT 'model',day,calls FROM go_agent_user_usage;
 INSERT INTO go_agent_search_usage SELECT day,calls FROM go_agent_user_usage;
 `); err != nil {
		t.Fatal(err)
	}
	if err := s.pruneAssistantHistory(ctx, time.Date(2026, 6, 9, 0, 0, 0, 0, agentUsageZone)); err != nil {
		t.Fatal(err)
	}
	var ok bool
	if err := s.db.QueryRow(ctx, `SELECT
 (SELECT array_agg(id ORDER BY id) FROM go_agent_book_jobs)=ARRAY['legacy','running']
 AND (SELECT array_agg(idempotency_key) FROM go_agent_review_receipts)=ARRAY['recent']
 AND (SELECT array_agg(id) FROM go_agent_search_sources)=ARRAY['live']
 AND (SELECT sum(calls) FROM go_agent_user_usage)=2
 AND (SELECT sum(calls) FROM go_agent_connection_usage)=2
 AND (SELECT sum(requests) FROM go_agent_search_usage)=2`).Scan(&ok); err != nil || !ok {
		t.Fatalf("unexpected assistant retention: %v, %v", ok, err)
	}
}
