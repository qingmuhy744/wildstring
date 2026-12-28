package main

import (
	"bytes"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func TestSubmissionPreviewResponseTypes(t *testing.T) {
	for _, tc := range []struct {
		code        int
		media, want string
	}{
		{0, "", "application/octet-stream"},
		{200, "text/html; charset=utf-8", "application/octet-stream"},
		{206, "audio/mpeg", "audio/mpeg"},
		{206, "multipart/byteranges; boundary=test", "multipart/byteranges; boundary=test"},
		{200, "text/plain", "text/plain"},
		{200, "application/pdf", "application/pdf"},
	} {
		out := httptest.NewRecorder()
		w := previewWriter{ResponseWriter: out}
		if tc.media != "" {
			w.Header().Set("Content-Type", tc.media)
		}
		if tc.code != 0 {
			w.WriteHeader(tc.code)
		}
		if _, err := w.Write([]byte("<title>Notes</title>")); err != nil {
			t.Fatal(err)
		}
		if got := out.Result().Header.Get("Content-Type"); got != tc.want {
			t.Errorf("preview %d %q: got %q, want %q", tc.code, tc.media, got, tc.want)
		}
	}
}

func TestSharingRolesAndPublication(t *testing.T) {
	s, _ := readerTestServer(t)
	ctx := t.Context()
	mux := s.handler(t.TempDir())
	exec := func(q string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,profile,password_hash) VALUES('reviewer','reviewer','user','x'),('manager','manager','user','x'),('other','other','user','x');
 INSERT INTO libraries(id,name) VALUES('club','Club'),('family','Family');
 INSERT INTO user_library_access(library_id,user_id) VALUES('club','listener'),('family','manager'),('club','other');
 INSERT INTO podcast_shows(id,title,feed_url,metadata) VALUES('public','Waves','https://radio.example.org/feed.xml','{"author":"Fixture"}'),('private','Private','https://radio.example.org/feed?token=private','{}');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES('episode','public','fixture.mp3',now(),'{"title":"Episode"}');
 INSERT INTO podcast_catalog_access VALUES('listener','public'),('listener','private');
 UPDATE podcast_catalog_settings SET allow_user_subscriptions=false;`)
	if err := s.media.WriteFile("fixture.mp3", []byte("episode"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"manager", "reviewer", "other"} {
		exec(`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1h')`, tokenHash(name), name)
	}
	do := func(who, method, path, kind string, body io.Reader, status int) []byte {
		t.Helper()
		r := httptest.NewRequest(method, "/api/v1"+path, body)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("Content-Type", kind)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s %s: want %d, got %d %s", who, method, path, status, w.Code, w.Body.String())
		}
		return w.Body.Bytes()
	}
	call := func(who, method, path, body string, status int) object {
		t.Helper()
		b := do(who, method, path, "application/json", strings.NewReader(body), status)
		var v object
		if len(b) > 0 && json.Unmarshal(b, &v) != nil {
			t.Fatalf("invalid response: %s", b)
		}
		return v
	}
	const admin = `{"role":"manager"}`
	const edit = `{"role":"editor"}`
	const read = `{"role":"viewer"}`
	const member = `{"role":"contributor"}`
	const club = "/sharing/music/club/"
	const directory = "/sharing/podcast/family/"
	const confirm = `{"require_confirmation":true}`
	call("owner", "PUT", club+"members/manager", admin, 200)
	call("owner", "PUT", club+"members/reviewer", edit, 200)
	call("manager", "PUT", club+"members/listener", member, 200)
	call("manager", "PUT", club+"members/listener", admin, 403)
	call("manager", "PUT", club+"members/reviewer", read, 403)
	call("manager", "PUT", "/sharing/music/family/members/listener", member, 403)
	call("manager", "PUT", club+"settings", confirm, 403)
	call("owner", "PUT", club+"settings", confirm, 200)
	call("owner", "GET", "/sharing/storage", "", 200)
	if got := call("owner", "GET", "/sharing", "", 200)["spaces"].([]any); len(got) != 0 {
		t.Fatal("storage owner automatically joined a library")
	}
	original, err := os.ReadFile("../tests/fixtures/audio/playback.mp3")
	if err != nil {
		t.Fatal(err)
	}
	var buf bytes.Buffer
	mp := multipart.NewWriter(&buf)
	part, err := mp.CreateFormFile("file", "music.mp3")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = part.Write(original); err != nil {
		t.Fatal(err)
	}
	if err = mp.Close(); err != nil {
		t.Fatal(err)
	}
	upload := func() object {
		t.Helper()
		data := do("listener", "POST", "/manage/library/upload?library_id=club", mp.FormDataContentType(), bytes.NewReader(buf.Bytes()), 202)
		var queued object
		if err = json.Unmarshal(data, &queued); err != nil {
			t.Fatal(err)
		}
		return queued
	}
	path := "/sharing/submissions/" + upload()["submission_id"].(string)
	call("other", "GET", path, "", 404)
	call("other", "GET", path+"/preview", "", 404)
	call("listener", "POST", path+"/approve", `{"version":1}`, 403)
	if call("other", "GET", "/tracks?library_id=club", "", 200)["total"] != float64(0) {
		t.Fatal("pending track visible")
	}
	call("reviewer", "POST", path+"/approve", `{"version":1}`, 403)
	if !bytes.Equal(do("reviewer", "GET", path+"/preview", "", nil, 200), original) {
		t.Fatal("incorrect preview")
	}
	call("manager", "POST", path+"/edit", `{"version":1,"title":"Revision"}`, 200)
	call("manager", "POST", path+"/approve", `{"version":1}`, 409)
	call("owner", "PUT", club+"members/listener", read, 200)
	call("manager", "POST", path+"/approve", `{"version":2}`, 409)
	call("owner", "PUT", club+"members/listener", member, 200)
	published := call("manager", "POST", path+"/approve", `{"version":2}`, 200)
	call("owner", "PUT", club+"settings", `{"require_confirmation":false}`, 200)
	track := published["published_id"].(string)
	if got := call("other", "GET", "/tracks/"+track, "", 200)["title"]; got != "Revision" {
		t.Fatalf("published title: %v", got)
	}
	call("manager", "GET", "/manage/tracks/"+track+"/metadata", "", 200)
	call("owner", "PUT", "/sharing/music/family/members/manager", admin, 200)
	call("owner", "PUT", "/sharing/music/family/settings", confirm, 200)
	// A manager uploads a byte-identical file to a second library. Searching and
	// browsing must keep both records even with confirmation enabled.
	do("manager", "POST", "/manage/library/upload?library_id=family", mp.FormDataContentType(), bytes.NewReader(buf.Bytes()), 200)
	exec(`UPDATE tracks SET metadata=jsonb_set(metadata,'{title}','"Revision"'),search_text='revision' WHERE library_id IN ('club','family')`)
	assertCount := func(query string, want float64) {
		t.Helper()
		if got := call("manager", "GET", "/tracks"+query, "", 200)["total"]; got != want {
			t.Fatalf("tracks%s count=%v want %v", query, got, want)
		}
	}
	assertCount("", 2)
	assertCount("?q=revision", 2)
	assertCount("?library_id=club", 1)
	call("manager", "GET", "/tracks?library_id=all", "", 422)
	call("manager", "PUT", club+"display", `{"displayed":false}`, 200)
	assertCount("", 1)
	assertCount("?q=revision", 1)
	call("manager", "PUT", "/sharing/music/family/display", `{"displayed":false}`, 200)
	assertCount("", 0)
	// Hiding a library is independent of playback authority and editing rights.
	call("manager", "GET", "/tracks/"+track, "", 200)
	call("manager", "PUT", club+"display", `{"displayed":true}`, 200)
	call("listener", "GET", "/manage/tracks/"+track+"/metadata", "", 403)
	conflict := upload()
	if conflict["status"] != "conflict" {
		t.Fatal(conflict)
	}
	conflictPath := "/sharing/submissions/" + conflict["submission_id"].(string)
	call("reviewer", "GET", conflictPath, "", 404)
	resolved := call("manager", "POST", conflictPath+"/resolve", `{"version":1,"title":"Other recording"}`, 200)
	if resolved["published_id"] == track || resolved["published_id"] == "" {
		t.Fatal("confirming independent version must preserve original")
	}
	if got := call("other", "GET", "/tracks/"+track, "", 200)["title"]; got != "Revision" {
		t.Fatal("original was overwritten")
	}
	call("owner", "PUT", club+"members/manager", read, 200)
	call("manager", "GET", "/manage/tracks/"+track+"/metadata", "", 403)
	call("owner", "PUT", directory+"members/manager", admin, 200)
	call("owner", "PUT", directory+"members/listener", member, 200)
	call("owner", "PUT", directory+"members/other", read, 200)
	call("owner", "PUT", directory+"members/reviewer", edit, 200)
	call("owner", "PUT", directory+"settings", confirm, 200)
	call("listener", "POST", "/podcasts/private/share", `{}`, 422)
	pod := call("listener", "POST", "/podcasts/public/share", `{}`, 202)
	path = "/sharing/submissions/" + pod["submission_id"].(string)
	call("other", "GET", "/podcasts/public", "", 404)
	call("reviewer", "GET", path, "", 200)
	if string(do("reviewer", "GET", path+"/preview", "", nil, 200)) != "episode" {
		t.Fatal("sample unavailable")
	}
	call("reviewer", "GET", "/podcasts/public", "", 404)
	call("manager", "POST", path+"/approve", `{"version":1}`, 200)
	if got := call("other", "GET", "/sharing", "", 200)["podcasts"].([]any); len(got) != 1 || got[0].(map[string]any)["followed"] != false {
		t.Fatal(got)
	}
	call("other", "PUT", "/podcasts/public/follow", `{"followed":true}`, 200)
	call("listener", "DELETE", "/sharing/podcasts/public", "", 403)
	call("manager", "DELETE", "/sharing/podcasts/public", "", 200)
	call("reviewer", "GET", "/podcasts/public", "", 404)
	if got := call("other", "GET", "/podcasts/public", "", 200)["podcast"].(map[string]any); got["followed"] != true {
		t.Fatal("lost independent access")
	}
}

func TestMediaRoleMigration(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `ALTER TABLE users DROP CONSTRAINT users_profile_check;
 ALTER TABLE users ADD CONSTRAINT users_profile_check CHECK(profile IN ('owner','librarian','editor','listener'));
 ALTER TABLE libraries ADD COLUMN default_access boolean NOT NULL DEFAULT true;
 ALTER TABLE book_libraries ADD COLUMN default_access text NOT NULL DEFAULT 'restricted';
 INSERT INTO users(id,username,password_hash,profile) VALUES
 ('music','music','x','librarian'),('editor','editor','x','editor'),('reader','reader','x','listener'),('admin','admin','x','owner');
 INSERT INTO libraries(id,name) VALUES('old','Old');
 INSERT INTO user_library_access(library_id,user_id,role) VALUES('old','music','editor'),('old','reader','viewer'),('old','admin','viewer');
 INSERT INTO podcast_directory_members(library_id,user_id) VALUES('family','admin');
 INSERT INTO book_libraries(id,name,default_access) VALUES('open','Open','all'),('public','Public','public'),('closed','Restricted','restricted');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('closed','editor','manager'),('closed','admin','viewer');`)
	if err != nil {
		t.Fatal(err)
	}
	if err = runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	var ok bool
	err = s.db.QueryRow(ctx, `SELECT (SELECT count(*) FROM users WHERE profile='user')=3 AND
 (SELECT count(*)=3 AND bool_and(role=CASE WHEN user_id='admin' THEN 'manager' ELSE 'viewer' END)
    FROM user_library_access) AND
 (SELECT count(*)=10 AND bool_and(role=CASE WHEN user_id='admin' THEN 'manager' ELSE 'viewer' END)
    FROM book_library_grants WHERE library_id<>'closed' OR user_id IN ('admin','editor')) AND
 (SELECT count(*) FROM book_library_grants WHERE library_id='closed')=2 AND
 (SELECT role='manager' FROM podcast_directory_members WHERE library_id='family' AND user_id='admin') AND
 NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid IN ('libraries'::regclass,'book_libraries'::regclass) AND attname='default_access')`).Scan(&ok)
	if err != nil || !ok {
		t.Fatal("migration changed access", err)
	}
	if _, err = s.db.Exec(ctx, `UPDATE user_library_access SET role='editor' WHERE user_id='music';
 UPDATE podcast_directory_members SET role='viewer' WHERE user_id='admin'`); err != nil {
		t.Fatal(err)
	}
	if err = runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	if a, e := s.space(ctx, user{ID: "music"}, "music", "old"); e != nil || a.Role != "editor" {
		t.Fatal("lost manual grant", a, e)
	}
	if a, e := s.space(ctx, user{ID: "admin"}, "podcast", "family"); e != nil || a.Role != "viewer" {
		t.Fatal("owner grant overwritten", a, e)
	}
	// No implicit music or public book grants for accounts created after the upgrade.
	for _, tc := range []struct {
		username, extra string
		want            int
	}{
		{"unassigned", "", 0},
		{"invited", `,"library_ids":["old"]`, 1},
	} {
		body := `{"username":"` + tc.username + `","password":"test-account-password"` + tc.extra + `}`
		r := httptest.NewRequest("POST", "/api/v1/manage/users", strings.NewReader(body))
		if err := s.createUser(httptest.NewRecorder(), r, user{ID: "admin", Profile: "owner"}); err != nil {
			t.Fatal(err)
		}
		err := s.db.QueryRow(ctx, `SELECT (SELECT count(*) FROM user_library_access WHERE user_id=u.id AND role='viewer')=$2
			AND NOT EXISTS(SELECT FROM book_library_grants WHERE user_id=u.id)
			AND NOT EXISTS(SELECT FROM podcast_directory_members WHERE user_id=u.id)
			FROM users u WHERE username=$1`, tc.username, tc.want).Scan(&ok)
		if err != nil || !ok {
			t.Fatal("unexpected grants for", tc.username, err)
		}
	}
}
