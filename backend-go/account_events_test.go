package main

import (
	"bufio"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"testing/synctest"
	"time"
)

func watchAccount(t *testing.T, h *castHub, id string) *sseSubscriber {
	t.Helper()
	sub, cancel := h.subscribe(id)
	t.Cleanup(cancel)
	return sub
}

// Write handlers publish synchronously after commit. Compare the entire batch,
// including absence of duplicate hints or additional payload fields.
func checkAccountEvents(t *testing.T, sub *sseSubscriber, want ...sseEvent) {
	t.Helper()
	var got []sseEvent
	for len(sub.ch) > 0 {
		got = append(got, <-sub.ch)
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("account events got %v, want %v", got, want)
	}
}

func TestAccountEventOverflow(t *testing.T) {
	h := newCastHub()
	slow := watchAccount(t, h, "one")
	fast := watchAccount(t, h, "one")
	other := watchAccount(t, h, "two")
	for range castEventQueueSize + 1 {
		h.publish("one", "notification.created", object{})
		checkAccountEvents(t, fast, sseEvent{"notification.created", object{}})
	}
	select {
	case <-slow.resync:
	default:
		t.Fatal("missed invalidation must force reconnect and resync")
	}
	checkAccountEvents(t, other)
}

func TestAccountEventProgress(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		sent := 0
		progress := jobProgress(func() { sent++ })
		for range 500 {
			time.Sleep(10 * time.Millisecond)
			progress()
		}
		if sent != 2 {
			t.Fatalf("500 checkpoints over 5s produced %d hints", sent)
		}
	})
}

func TestAccountEventsJobsAndInbox(t *testing.T) {
	s, mux := readerTestServer(t)
	ctx := t.Context()
	s.registerMusicManagement(mux)
	s.registerAgentTasks(mux)
	s.registerAgentNotifications(mux)
	exec := func(query string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('other','other','x','user');
		INSERT INTO libraries(id,name) VALUES('lib','Fixture'),('different','Other');
		INSERT INTO user_library_access(user_id,library_id,role)
		VALUES ('listener','lib','manager'),('owner','lib','manager'),('other','different','manager')`)
	h := s.getCastHub()
	owner := watchAccount(t, h, "owner")
	listener := watchAccount(t, h, "listener")
	other := watchAccount(t, h, "other")
	post := func(path, body string, status int) {
		t.Helper()
		r := httptest.NewRequest("POST", "/api/v1/"+path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("X-Wildstring-Library", "lib")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "listener"})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body)
		}
	}
	music := sseEvent{"job.updated", object{"kind": "music"}}
	agent := sseEvent{"job.updated", object{"kind": "agent"}}
	inbox := sseEvent{"notification.created", object{}}
	for _, kind := range []string{"scan", "import"} {
		for range 2 {
			post("manage/jobs", `{"kind":"`+kind+`"}`, 202)
		}
		for _, sub := range []*sseSubscriber{listener, owner} {
			checkAccountEvents(t, sub, music)
		}
		if err := s.workMusicJob(ctx); err != nil {
			t.Fatal(err)
		}
		for _, sub := range []*sseSubscriber{listener, owner} {
			checkAccountEvents(t, sub, music, music, inbox)
		}
	}
	post("manage/jobs", `{"kind":"scan"}`, 202)
	exec(`UPDATE user_library_access SET role='editor' WHERE user_id='listener'`)
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	checkAccountEvents(t, listener, music)
	checkAccountEvents(t, owner, music, music, music)

	// The manager of the same library must not receive a member's inspection.
	post("agent/tasks", `{"scope":"library"}`, 200)
	s.bgWG.Wait()
	checkAccountEvents(t, listener, agent, agent, inbox, agent)
	exec(`INSERT INTO go_agent_tasks(id,user_id,library_id,parameters,track_ids) VALUES
		('cancel','listener','lib','{}','{}'),('revoked','listener','lib','{}','{}')`)
	post("agent/tasks/cancel/cancel", "{}", 200)
	post("agent/tasks/cancel/cancel", "{}", 409)
	checkAccountEvents(t, listener, agent)
	post("agent/tasks/cancel/resume", "{}", 200)
	s.bgWG.Wait()
	checkAccountEvents(t, listener, agent, agent, inbox, agent)
	exec(`UPDATE user_library_access SET role='viewer' WHERE user_id='listener'`)
	s.agentProcessTask(ctx, "revoked")
	checkAccountEvents(t, listener)

	for _, commit := range []bool{false, true} {
		tx, err := s.beginEvents(ctx)
		if err != nil {
			t.Fatal(err)
		}
		for range 2 {
			if err := agentNotify(ctx, tx, "listener", "draft.pending", "private", "private", nil, false); err != nil {
				tx.Rollback(ctx)
				t.Fatal(err)
			}
		}
		checkAccountEvents(t, listener)
		if commit {
			if err := tx.Commit(ctx); err != nil {
				t.Fatal(err)
			}
			checkAccountEvents(t, listener, inbox)
		} else if err := tx.Rollback(ctx); err != nil {
			t.Fatal(err)
		}
	}
	for range 2 {
		post("agent/notifications/read-all", `{"high_watermark":1000000}`, 200)
	}
	checkAccountEvents(t, listener, inbox)
	checkAccountEvents(t, owner)
	checkAccountEvents(t, other)
}

func TestAccountEventsDownloadQueue(t *testing.T) {
	s, _ := readerTestServer(t)
	ctx := t.Context()
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES ('peer','peer','x','user'),('other','other','x','user');
		INSERT INTO podcast_libraries(id,name) VALUES('shared','Shared'),('other','Other');
		INSERT INTO podcast_library_members(library_id,user_id,role) VALUES
			('family','listener','manager'),('shared','peer','manager'),('other','other','manager'),('family','other','viewer');
		INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Private title','{}');
		INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','show'),('shared','show');
		INSERT INTO podcast_episodes(id,show_id,upstream_audio,relative_path,published_at,metadata)
			VALUES('episode','show','https://fixture.example.com/private.mp3','',now(),'{}')`); err != nil {
		t.Fatal(err)
	}
	h := s.getCastHub()
	owner := watchAccount(t, h, "owner")
	manager := watchAccount(t, h, "listener")
	peer := watchAccount(t, h, "peer")
	other := watchAccount(t, h, "other")
	download := sseEvent{"podcast_download.updated", object{}}
	call := func(fn actorHandler) {
		t.Helper()
		r := httptest.NewRequest("POST", "/?library_id=family", nil)
		r.SetPathValue("episode", "episode")
		if err := fn(httptest.NewRecorder(), r, user{ID: "listener", Profile: "user"}); err != nil {
			t.Fatal(err)
		}
	}
	call(s.savePodcastEpisode)
	call(s.savePodcastEpisode)
	for _, code := range []int{502, 200} {
		s.podcastHTTP.Transport = contractTransport(func(r *http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: code, Header: http.Header{"Content-Type": {"audio/mpeg"}}, Body: io.NopCloser(strings.NewReader("fixture"))}, nil
		})
		if err := s.processPodcastDownload(ctx); err != nil {
			t.Fatal(err)
		}
		for _, sub := range []*sseSubscriber{manager, owner, peer} {
			checkAccountEvents(t, sub, download, download, download)
		}
		if code == 502 {
			call(s.retryPodcastDownloads)
			call(s.retryPodcastDownloads)
		}
	}
	if _, err := s.db.Exec(ctx, `UPDATE podcast_library_members SET role='viewer' WHERE user_id='peer'`); err != nil {
		t.Fatal(err)
	}
	call(s.clearPodcastDownloads)
	call(s.clearPodcastDownloads)
	checkAccountEvents(t, manager, download)
	checkAccountEvents(t, owner, download)
	checkAccountEvents(t, peer)
	checkAccountEvents(t, other)
}

func TestAccountEventsGrantNarrowing(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerSharing(mux)
	if _, err := s.db.Exec(t.Context(), `INSERT INTO libraries(id,name) VALUES('lib','Music');
		INSERT INTO user_library_access(user_id,library_id,role) VALUES ('listener','lib','manager');
		INSERT INTO podcast_library_members(library_id,user_id,role) VALUES ('family','listener','manager')`); err != nil {
		t.Fatal(err)
	}
	h := s.getCastHub()
	other := watchAccount(t, h, "owner")
	member := watchAccount(t, h, "listener")
	for _, tc := range []struct {
		space, role string
		reconnect   bool
	}{
		{"music/lib", "manager", false},
		{"music/lib", "editor", true},
		{"music/lib", "editor", false},
		{"music/lib", "viewer", true},
		{"podcast/family", "viewer", true},
		{"podcast/family", "viewer", false},
	} {
		r := httptest.NewRequest("PUT", "/api/v1/sharing/"+tc.space+"/members/listener", strings.NewReader(`{"role":"`+tc.role+`"}`))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != 200 || (len(member.resync) > 0) != tc.reconnect || len(other.resync) > 0 {
			t.Fatalf("change %+v: %d member=%d owner=%d", tc, w.Code, len(member.resync), len(other.resync))
		}
		if tc.reconnect {
			member = watchAccount(t, h, "listener")
		}
	}
}

func TestAccountEventsHandoffAndRevocation(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerMainParity(mux)
	app := httptest.NewServer(mux)
	defer app.Close()
	client := app.Client()
	client.Timeout = 5 * time.Second
	req, err := http.NewRequest("GET", app.URL+"/api/v1/events", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.AddCookie(&http.Cookie{Name: cookieName, Value: "listener"})
	res, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	reader := bufio.NewReader(res.Body)
	frame := func() string {
		t.Helper()
		var result string
		for {
			line, err := reader.ReadString('\n')
			if err != nil {
				t.Fatal(err)
			}
			if line == "\n" {
				return result
			}
			result += line
		}
	}
	if got := frame(); !strings.HasPrefix(got, "event: ready\n") {
		t.Fatalf("expected ready, got %q", got)
	}
	other := watchAccount(t, s.getCastHub(), "owner")
	put := func() error {
		r := httptest.NewRequest("PUT", "/", strings.NewReader(`{"version":0,"device_id":"private","track_ids":[],"playback_state":"paused"}`))
		return s.putPlaybackState(httptest.NewRecorder(), r, user{ID: "listener", Profile: "user"})
	}
	if err := put(); err != nil {
		t.Fatal(err)
	}
	if got := frame(); got != "event: handoff.updated\ndata: {\"kind\":\"music\",\"version\":1}\n" {
		t.Fatalf("unexpected handoff frame %q", got)
	}
	if err := put(); err == nil {
		t.Fatal("expected stale playback write to fail")
	}
	logout := httptest.NewRequest("POST", "/", nil)
	logout.AddCookie(&http.Cookie{Name: cookieName, Value: "listener"})
	logout.Header.Set("X-Wildstring-Client", "web")
	s.logout(httptest.NewRecorder(), logout)
	if rest, err := io.ReadAll(reader); err != nil || len(rest) != 0 {
		t.Fatalf("revoked stream received %q, err=%v", rest, err)
	}
	checkAccountEvents(t, other)
}
