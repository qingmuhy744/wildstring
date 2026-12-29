package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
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
	if _, err := db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','user');
 INSERT INTO sessions VALUES($1,'owner',now()+interval '1 hour'),($2,'listener',now()+interval '1 hour');
 INSERT INTO libraries(id,name) VALUES('lib','Fixture'),('hidden','Hidden'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager'),('owner','hidden','manager');INSERT INTO user_library_access VALUES('listener','lib');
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
		ID    string                    `json:"id"`
		Items []recommendationCandidate `json:"items"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &batch); err != nil || batch.ID == "" {
		t.Fatal(w.Body.String(), err)
	}
	for _, item := range batch.Items {
		if item.Track["library_id"] != "lib" || item.Track["duration_ms"] != float64(100000) || item.Track["path"] != item.Track["id"] {
			t.Fatal("daily item is missing playback metadata")
		}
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
	// Five eligible tracks remain. The listener heard b for 800 ms without
	// a counted play, and the other four have no listening history.
	_, err = db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
 ('d','lib','d',1,1,'d','d','{"title":"海岸","artists":["甲乐团"],"album":"春季","status":"available"}'),
 ('e','lib','e',1,1,'e','e','{"title":"白昼","artists":["乙乐团"],"composers":["甲乐团"],"lyricists":["丙乐团"],"arrangers":["丁乐团"],"genres":["民谣"],"album":"春季","release_date":"1994-05-01","status":"available"}'),
 ('f','lib','f',1,1,'f','f','{"title":"星光","artists":["丙乐团"],"album":"寒冬","genres":["民谣"],"release_date":"2004","status":"available","format":"mp3","duration_ms":100000}'),
 ('g','lib','g',1,1,'g','g','{"title":"雨后","artists":["丁乐团"],"album":"寒冬","status":"available"}');
 INSERT INTO user_track_state(user_id,track_id,loved) VALUES('listener','g',true)`)
	if err != nil {
		t.Fatal(err)
	}
	const prompt = "两首没听过的，排除甲乐团"
	discover := func(prompt, connection string, limit int) object {
		t.Helper()
		body, _ := json.Marshal(object{"prompt": prompt, "connection_id": connection, "limit": limit})
		w := call("POST", "/api/v1/ai/discover", string(body), "listener")
		var response object
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &response) != nil {
			t.Fatal(w.Code, w.Body.String())
		}
		return response
	}
	checkSelection := func(response object, mode string) {
		t.Helper()
		items := recList(response["items"])
		if response["mode"] != mode || len(items) != 2 {
			t.Fatalf("%s: expected two tracks in %s mode, got %v", prompt, mode, items)
		}
		for _, item := range items {
			id := stringField(recMap(recMap(item)["track"]), "id")
			if !slices.Contains([]string{"e", "f", "g"}, id) {
				t.Fatalf("ineligible track %s in %s selection", id, mode)
			}
		}
	}
	checkSelection(discover(prompt, "local", 10), "local")
	for _, tc := range []struct{ query, ids string }{
		{"播放星光", "f"}, {"春季的歌", "de"}, {"民谣", "ef"}, {"我喜欢的歌", "g"},
		{"不要收藏里的歌曲", "bdef"}, {"甲乐团作曲的歌", "e"}, {"丙乐团作词的歌", "e"}, {"丁乐团编曲", "e"},
		{"甲乐团和乙乐团", "de"}, {"不要甲乐团但想听乙乐团", "e"}, {"排除甲乐团，民谣", "ef"}, {"甲乐团的民谣", ""},
		{"找90年代的歌", "e"}, {"2004年的歌", "f"}, {"找1980年的歌", ""},
		{"最近没听的歌", "defg"}, {"三首没听过的，排除甲乐团", "efg"},
	} {
		got := discover(tc.query, "local", 10)
		var ids []string
		for _, item := range recList(got["items"]) {
			ids = append(ids, stringField(recMap(recMap(item)["track"]), "id"))
		}
		slices.Sort(ids)
		if strings.Join(ids, "") != tc.ids || tc.ids == "" && got["warning"] != "no_local_matches" {
			t.Errorf("%s: got %v (%v), want %s", tc.query, ids, got["warning"], tc.ids)
		}
	}
	if got := discover("3 songs", "local", 1); len(recList(got["items"])) != 1 {
		t.Fatal("prompt increased the API limit", got)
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
			return
		}
		var input struct {
			Prompt     string
			Limit      int
			Candidates []object
		}
		if err := json.Unmarshal([]byte(request.Messages[1].Content), &input); err != nil {
			t.Error(err)
			return
		}
		content := `{"title":"Synthetic","items":[{"track_id":"b"},{"track_id":"fake"}]}`
		if input.Prompt == prompt {
			var ids []string
			for _, candidate := range input.Candidates {
				ids = append(ids, stringField(candidate, "track_id"))
			}
			slices.Sort(ids)
			if input.Limit != 2 || strings.Join(ids, "") != "efg" {
				t.Errorf("model received limit %d and candidates %v", input.Limit, ids)
			}
			content = `{"items":[{"track_id":"d"},{"track_id":"b"},{"track_id":"e"},{"track_id":"f"},{"track_id":"g"}]}`
		}
		_ = json.NewEncoder(w).Encode(object{"choices": []object{{"message": object{"role": "assistant", "content": content}}}})
	}))
	defer model.Close()
	_, err = db.Exec(ctx, `INSERT INTO go_agent_connections(id,shared,name,base_url,model,timeout,daily_call_budget,enabled,options) VALUES('model',true,'test',$1,'mock',5,2,true,'{"protocol":"chat_completions","provider":"generic","max_output_tokens":256}')`, pgx.QueryExecModeSimpleProtocol, model.URL+"/v1")
	if err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/ai/discover", `{"prompt":"Denied","connection_id":"model"}`, "listener")
	if w.Code != 403 || !strings.Contains(w.Body.String(), "ai_access_denied") {
		t.Fatalf("unauthorized discovery: %d %s", w.Code, w.Body.String())
	}
	if _, err := db.Exec(ctx, "UPDATE users SET ai_enabled=true WHERE id='listener'"); err != nil {
		t.Fatal(err)
	}
	w = call("PUT", "/api/v1/recommendations/preferences", `{"version":2,"connection_id":"model","daily_enabled":true}`, "listener")
	if w.Code != 403 || !strings.Contains(w.Body.String(), "ai_background_denied") {
		t.Fatalf("unauthorized schedule: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/ai/discover", `{"prompt":"Second","connection_id":"model"}`, "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"mode":"ai"`) || !strings.Contains(w.Body.String(), "Second") || strings.Contains(w.Body.String(), "fake") {
		t.Fatal(w.Code, w.Body.String())
	}
	checkSelection(discover(prompt, "model", 10), "ai")
	fallback := discover(prompt, "model", 10)
	checkSelection(fallback, "local")
	if fallback["degraded"] != true || fallback["warning"] != "ai_unavailable_local_fallback" || len(recList(fallback["warnings"])) != 1 || recMap(recList(fallback["warnings"])[0])["code"] != "ai_daily_budget_exhausted" {
		t.Fatal("missing model degradation", fallback)
	}
	// The same prompt keeps the sampling seed fixed. The two folk tracks
	// start close enough for one feedback event to change the winner.
	for i, tc := range []struct{ action, first string }{
		{"", "e"}, {"accept", "f"}, {"skip", "e"}, {"complete", "f"},
	} {
		if tc.action != "" {
			body := fmt.Sprintf(`{"event_id":"55555555-5555-4555-8555-%012d","track_id":"f","action":%q}`, i, tc.action)
			if w := call("POST", "/api/v1/recommendations/feedback", body, "listener"); w.Code != 200 {
				t.Fatal(w.Body.String())
			}
		}
		items := recList(discover("给我民谣", "local", 1)["items"])
		if len(items) != 1 || recMap(recMap(items[0])["track"])["id"] != tc.first {
			t.Errorf("after %q: expected %s, got %v", tc.action, tc.first, items)
		}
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
	settings.Sources = []string{"discovery"}
	settings.Count = 1
	settings.DailyEnabled = true
	settings.DailyTime = "00:00"
	if _, err := db.Exec(ctx, "INSERT INTO music_recommendation_preferences(user_id,scope,settings) VALUES('owner','lib',$1)", settings); err != nil {
		t.Fatal(err)
	}
	if err := s.stepScheduledRecommendations(ctx); err != nil {
		t.Fatal(err)
	}
	var previous string
	if err := db.QueryRow(ctx, "SELECT batch#>>'{items,0,track,id}' FROM music_recommendation_daily WHERE user_id='owner' AND scope='lib'").Scan(&previous); err != nil {
		t.Fatal("scheduled recommendation missing", err)
	}
	w = call("POST", "/api/v1/recommendations/daily/refresh", "{}", "owner")
	var refreshed object
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &refreshed) != nil {
		t.Fatal(w.Code, w.Body.String())
	}
	ownersItems := recList(refreshed["items"])
	if len(ownersItems) != 1 || recMap(recMap(ownersItems[0])["track"])["id"] == previous {
		t.Fatal("previous batch repeated despite alternatives", previous, refreshed)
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
	// "Fewer" hides the clicked track in this batch, but it can still be
	// selected in a new batch if it's the only match.
	w = call("POST", "/api/v1/recommendations/daily/refresh", `{"connection_id":"local","sources":["community"]}`, "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Second") {
		t.Fatal("artist was permanently blocked", w.Body.String())
	}
	w = call("GET", "/api/v1/recommendations/daily/cached", "", "listener")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Second") {
		t.Fatal("new batch lost selected artist", w.Body.String())
	}
	// Over 80 highly ranked favorites would displace the 1994 track if
	// the model's candidate cap were applied before the prompt filters.
	_, err = db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		SELECT n::text,'lib',n::text,1,1,n::text,'',jsonb_build_object('title','曲目'||n,'status','available')
		FROM generate_series(1,100) n;
		INSERT INTO user_track_state(user_id,track_id,loved,play_count,last_played_at)
		SELECT 'listener',n::text,true,16,now()-interval '40 days' FROM generate_series(1,100) n`)
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		query string
		count int
	}{{"1994年的歌", 1}, {"十一首歌", 11}, {"21 TRACKS", 21}, {"没听过的", 4}, {"最近没听的", 50}} {
		if got := len(recList(discover(tc.query, "local", 50)["items"])); got != tc.count {
			t.Errorf("%s: got %d, expected %d", tc.query, got, tc.count)
		}
	}
}

func TestDailyRanking(t *testing.T) {
	// The second and third highest scores repeat the first artist and
	// album respectively. A separate edition shares its recording ID.
	recording := object{"recording": "11111111-1111-4111-8111-111111111111"}
	items := []recommendationCandidate{
		{score: 8, artists: []string{"a"}, Track: object{"id": "first", "album_id": "A", "external_ids": recording}},
		{score: 7.9, artists: []string{"a"}, Track: object{"id": "same-artist", "album_id": "B"}},
		{score: 7.8, artists: []string{"b"}, Track: object{"id": "same-album", "album_id": "A"}},
		{score: 7.7, artists: []string{"c"}, Track: object{"id": "other", "album_id": "C"}},
		{score: 7.6, artists: []string{"a"}, Track: object{"id": "edition", "album_id": "D", "external_ids": recording}},
	}
	for _, daily := range []bool{true, false} {
		var ids []string
		for _, item := range rankRecommendations(items, daily) {
			ids = append(ids, stringField(item.Track, "id"))
		}
		want := []string{"first", "other", "same-album", "same-artist"}
		if !daily {
			want = append(want, "edition")
		}
		if !slices.Equal(ids, want) {
			t.Fatalf("daily=%t: %v, expected %v", daily, ids, want)
		}
	}
}

func TestRecommendationHome(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES ('u','u','x','user'),('other','other','x','user');
 INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'u',now()+interval '1 hour');
 INSERT INTO libraries(id,name) VALUES ('l','Music'),('private','Private');
 INSERT INTO user_library_access(user_id,library_id) VALUES ('u','l');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
 ('t','l','t',1,1,'t','t','{"title":"Song","artists":["Someone"],"album":"Old","album_id":"old","album_artists":["Someone"],"added_at":"2026-01-01","duration_ms":60000,"status":"available"}'),
 ('s','l','s',1,1,'s','s','{"title":"Two","album":"New","album_id":"new","album_artists":["Someone"],"added_at":"2026-01-02","duration_ms":60000,"status":"available"}'),
 ('x','private','x',1,1,'x','x','{"title":"Hidden","album":"Hidden","album_id":"hidden","added_at":"2026-01-03","status":"available"}');
 INSERT INTO playback_states VALUES('u',1,'{"track_ids":["x","t"],"index":1,"position_ms":1234,"playback_state":"paused"}');
 INSERT INTO book_libraries(id,name) VALUES('b','Books');
 INSERT INTO book_library_grants(library_id,user_id) VALUES('b','u'),('b','other');
 INSERT INTO books(id,library_id,title,path,sha256,authors,chapters,total_chars,added_at)
 VALUES('old','b','Old','old.txt','old','[]','[]',0,NULL), ('done','b','Done','done.txt','done','[]','[]',0,now());
 INSERT INTO book_reading_progress VALUES('old','u','{"updated_at":2,"completed":false}',1,'s','d',1),
 ('done','u','{"updated_at":4,"completed":true}',1,'s','d',1),('done','other','{"updated_at":9,"completed":false}',1,'s','d',1);
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title)
 VALUES ('old',0,'a',1,1,'a.mp3','a.mp3',5000,'mp3',1,0,'One');
 INSERT INTO book_listening_progress VALUES('old','u','{"chapter_index":0,"book_position_ms":1200,"updated_at":3,"completed":false}',1,'s','d',1);
 INSERT INTO podcast_shows(id,title,metadata) VALUES ('p','Show','{}'),('not-followed','Other','{}');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('family','u');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','p'),('family','not-followed');
 INSERT INTO podcast_follows VALUES('u','p');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES
 ('e','p','e',now(),'{"title":"Continue"}'),('update','p','up',now(),'{"title":"Update"}'),('outside','not-followed','un',now(),'{}');
 INSERT INTO podcast_progress VALUES('u','e',1,'s','d',1,15,120,false,now()),('other','update',1,'s','d',1,55,120,true,now());`, pgx.QueryExecModeSimpleProtocol, tokenHash("home"))
	mux := http.NewServeMux()
	s.registerRecommendations(mux)
	type response struct {
		Track                   object `json:"resume_track"`
		PositionMS              int    `json:"position_ms"`
		Episode                 object `json:"resume_episode"`
		Book                    object `json:"resume_book"`
		Episodes, Books, Albums []object
	}
	home := func() response {
		t.Helper()
		r := httptest.NewRequest("GET", "/api/v1/recommendations/home?library_id=private", nil)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "home"})
		r.Header.Set("X-Wildstring-Library", "private")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var v response
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &v) != nil {
			t.Fatal(w.Code, w.Body.String())
		}
		return v
	}
	h := home()
	if h.Track["id"] != "t" || h.PositionMS != 1234 || h.Episode["id"] != "e" || h.Book["resume_kind"] != "listening" {
		t.Fatal(h)
	}
	if len(h.Episodes) != 1 || h.Episodes[0]["id"] != "update" ||
		len(h.Books) != 1 || h.Books[0]["id"] != "done" ||
		len(h.Albums) != 2 || h.Albums[0]["id"] != "new" || h.Albums[1]["id"] != "old" {
		t.Fatal(h)
	}
	exec(`UPDATE books SET added_at=now()+interval '1 day' WHERE id='old'`)
	h = home()
	if len(h.Books) != 2 || h.Books[0]["id"] != "old" || h.Books[0]["resume_kind"] != "listening" || h.Book["resume_kind"] != "listening" {
		t.Fatal(h)
	}
	exec(`UPDATE book_listening_progress SET state=state||'{"completed":true}' WHERE book_id='old';
 UPDATE user_library_access SET displayed=false WHERE user_id='u';
 DELETE FROM podcast_library_members WHERE user_id='u';`)
	h = home()
	if h.Track != nil || h.PositionMS != 0 || len(h.Albums) != 0 ||
		h.Episode != nil || len(h.Episodes) != 0 || h.Book["resume_kind"] != "reading" {
		t.Fatal(h)
	}
	exec(`UPDATE book_library_grants SET displayed=false WHERE user_id='u'`)
	h = home()
	if h.Book != nil || h.Books == nil || len(h.Books) != 0 {
		t.Fatal(h)
	}
}
