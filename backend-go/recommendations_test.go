package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func TestRecommendationsHTTP(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	schemaName := fmt.Sprintf("rec_test_%d", time.Now().UnixNano())
	quoted := pgx.Identifier{schemaName}.Sanitize()
	if _, err := base.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, schema+musicSchema+agentSchema+agentModelSchema+providerSchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','listener');
 INSERT INTO sessions VALUES($1,'owner',now()+interval '1 hour'),($2,'listener',now()+interval '1 hour');
 INSERT INTO libraries(id,name) VALUES('lib','Fixture'),('hidden','Hidden');INSERT INTO user_library_access VALUES('listener','lib');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
 ('a','lib','a',1,1,'a','first one','{"title":"First","artists":["One"],"album":"Album","status":"available","format":"mp3","duration_ms":100000}'),
 ('b','lib','b',1,1,'b','second two','{"title":"Second","artists":["Two"],"album":"Album","status":"available","format":"mp3","duration_ms":100000}'),
 ('c','hidden','c',1,1,'c','hidden','{"title":"Hidden","artists":["Three"],"album":"Hidden","status":"available","format":"mp3","duration_ms":100000}');
 INSERT INTO user_track_state(user_id,track_id,loved,play_count,listened_ms,last_played_at) VALUES('listener','a',true,1,60000,now()),('owner','b',false,2,90000,now()),('listener','b',false,0,800,now());
 INSERT INTO listening_sessions(id,track_id,user_id,started_at,reported_ms,counted) VALUES('11111111-1111-1111-1111-111111111111','a','listener',now()-interval '2 days',60000,true),('22222222-2222-2222-2222-222222222222','b','owner',now()-interval '2 days',90000,true),('33333333-3333-3333-3333-333333333333','a','listener',now()-interval '40 days',1000,false),('44444444-4444-4444-4444-444444444444','b','listener',now(),800,false)`, pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), tokenHash("listener"))
	if err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerRecommendations(mux)
	call := func(method, path, body, who string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("X-Wildstring-Library", "lib")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	for _, period := range []string{"7d", "all"} {
		path := "/api/v1/recommendations/rankings?scope=personal&period=" + period
		w := call("GET", path+"&metric=plays", "", "listener")
		if w.Code != 200 || !strings.Contains(w.Body.String(), "First") || strings.Contains(w.Body.String(), "Second") {
			t.Fatal(period, w.Code, w.Body.String())
		}
		w = call("GET", path+"&metric=listened_ms", "", "listener")
		if w.Code != 200 || !strings.Contains(w.Body.String(), "Second") {
			t.Fatal(period, w.Code, w.Body.String())
		}
	}
	w := call("GET", "/api/v1/recommendations/rankings?scope=community&period=all", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Second") || strings.Contains(w.Body.String(), "Hidden") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/daily/cached", "", "listener")
	if w.Code != 204 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/daily", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "First") || !strings.Contains(w.Body.String(), "Second") || strings.Contains(w.Body.String(), "Hidden") {
		t.Fatal(w.Code, w.Body.String())
	}
	var batch struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &batch); err != nil || batch.ID == "" {
		t.Fatal(w.Body.String(), err)
	}
	event := `{"event_id":"77777777-7777-4777-8777-777777777777","track_id":"a","action":"dismiss_track"}`
	w = call("POST", "/api/v1/recommendations/feedback", event, "listener")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/recommendations/feedback", event, "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"duplicate":true`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/daily/cached", "", "listener")
	if w.Code != 200 || strings.Contains(w.Body.String(), "First") || !strings.Contains(w.Body.String(), batch.ID) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", "/api/v1/recommendations/preferences", `{"version":1,"external_enabled":true,"external_refresh_days":0,"external_sources":["lastfm_charts"],"external_call_limit":1}`, "listener")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", "/api/v1/recommendations/preferences", `{"version":1,"count":3}`, "listener")
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/external", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"manual"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := root.MkdirAll(".provider-secrets", 0700); err != nil {
		t.Fatal(err)
	}
	if err := root.WriteFile(".provider-secrets/test", []byte(`{"api_key":"synthetic"}`), 0600); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `UPDATE music_provider_settings SET settings=settings||'{"enabled":true}'::jsonb,credentials='.provider-secrets/test' WHERE id=1`)
	if err != nil {
		t.Fatal(err)
	}
	s.providerTransport = contractTransport(func(r *http.Request) (*http.Response, error) {
		if r.URL.Query().Get("method") != "chart.getTopTracks" {
			t.Errorf("unexpected request: %s", r.URL.Path)
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"tracks":{"track":[{"name":"Second","artist":{"name":"Two"},"url":"https://www.last.fm/music/Two/_/Second"},{"name":"Outside","artist":{"name":"Other"},"url":"https://last.fm/music/Other/_/Outside"}]}}`))}, nil
	})
	w = call("POST", "/api/v1/recommendations/external/refresh", `{}`, "listener")
	budget := &recommendationBudget{remaining: 0}
	cachedItems, err := s.collectLastFM(ctx, "lastfm_charts", nil, nil, budget)
	if err != nil || len(cachedItems) != 2 {
		t.Fatal("cached Last.fm should not spend budget", cachedItems, err)
	}
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"matched":1`) || strings.Contains(w.Body.String(), "_source_candidates") || !strings.Contains(w.Body.String(), "Outside") || strings.Contains(w.Body.String(), `"name":"Second"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	var external struct {
		Items []struct {
			ID string `json:"external_id"`
		} `json:"items"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &external); err != nil || len(external.Items) != 1 {
		t.Fatal(w.Body.String(), err)
	}
	feedback, _ := json.Marshal(object{"external_id": external.Items[0].ID, "action": "want"})
	w = call("POST", "/api/v1/recommendations/external/feedback", string(feedback), "listener")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/external", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"wanted":true`) {
		t.Fatal(w.Code, w.Body.String())
	}
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var request struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		}
		if err := json.NewDecoder(r.Body).Decode(&request); err != nil {
			t.Error(err)
			return
		}
		if len(request.Messages) < 2 || strings.Contains(request.Messages[1].Content, "Hidden") {
			t.Error("invalid model candidates")
		}
		content := `{"title":"Synthetic","items":[{"track_id":"b"},{"track_id":"fake"}]}`
		_ = json.NewEncoder(w).Encode(object{"choices": []object{{"message": object{"role": "assistant", "content": content}}}})
	}))
	defer model.Close()
	_, err = db.Exec(ctx, `UPDATE go_agent_endpoint_policy SET allowed_hosts=ARRAY['127.0.0.1'],allow_private=true; INSERT INTO go_agent_connections(id,user_id,name,base_url,model,timeout,daily_call_budget,enabled,options) VALUES('model','listener','test',$1,'mock',5,1,true,'{"protocol":"chat_completions","provider":"generic","max_output_tokens":256}')`, pgx.QueryExecModeSimpleProtocol, model.URL+"/v1")
	if err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/ai/discover", `{"prompt":"Second","connection_id":"model"}`, "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"mode":"ai"`) || !strings.Contains(w.Body.String(), "Second") || strings.Contains(w.Body.String(), "fake") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/ai/discover", `{"prompt":"Second","connection_id":"model"}`, "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"mode":"local"`) || !strings.Contains(w.Body.String(), "ai_daily_budget_exhausted") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", "/api/v1/recommendations/preferences", `{"version":2,"connection_id":"model"}`, "listener")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := db.Exec(ctx, "UPDATE go_agent_connections SET enabled=false WHERE id='model'"); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/recommendations/daily/cached", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "saved_ai_connection_unavailable") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/external", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "saved_ai_connection_unavailable") {
		t.Fatal(w.Code, w.Body.String())
	}
	settings := defaultRecommendationPreferences()
	settings.DailyEnabled = true
	settings.DailyTime = "00:00"
	if _, err := db.Exec(ctx, "INSERT INTO music_recommendation_preferences(user_id,scope,settings) VALUES('owner','lib',$1)", settings); err != nil {
		t.Fatal(err)
	}
	if err := s.stepScheduledRecommendations(ctx); err != nil {
		t.Fatal(err)
	}
	var exists bool
	if err := db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM music_recommendation_daily WHERE user_id='owner' AND scope='lib')").Scan(&exists); err != nil || !exists {
		t.Fatal("scheduled recommendation missing", err)
	}
	less := `{"event_id":"88888888-8888-4888-8888-888888888888","track_id":"b","action":"less_artist"}`
	w = call("POST", "/api/v1/recommendations/feedback", less, "listener")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/daily/cached", "", "listener")
	if w.Code != 200 || strings.Contains(w.Body.String(), "Second") {
		t.Fatal(w.Code, w.Body.String())
	}
}
