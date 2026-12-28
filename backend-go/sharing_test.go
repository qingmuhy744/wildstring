package main

import (
	"bytes"
	"encoding/json"
	"fmt"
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
	exec(`INSERT INTO users(id,username,profile,password_hash) VALUES('reviewer','reviewer','listener','x'),('manager','manager','listener','x'),('other','other','listener','x');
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
	const admin = `{"member":true,"can_add":false,"can_manage":true,"can_edit":false,"can_review":true}`
	const review = `{"member":true,"can_add":false,"can_manage":false,"can_edit":false,"can_review":true}`
	const read = `{"member":true,"can_add":false,"can_manage":false,"can_edit":false,"can_review":false}`
	const member = `{"member":true,"can_add":true,"can_manage":false,"can_edit":false,"can_review":false}`
	const club = "/sharing/music/club/"
	const directory = "/sharing/podcast/family/"
	const collaborate = `{"mode":"collaboration"}`
	call("owner", "PUT", club+"members/manager", admin, 200)
	call("owner", "PUT", club+"members/reviewer", review, 200)
	call("manager", "PUT", club+"members/listener", `{"can_add":true}`, 200)
	call("manager", "PUT", club+"members/listener", admin, 403)
	call("manager", "PUT", "/sharing/music/family/members/listener", `{"can_add":true}`, 403)
	call("manager", "PUT", club+"mode", collaborate, 403)
	call("owner", "PUT", club+"mode", collaborate, 200)
	call("manager", "POST", "/manage/jobs?library_id=club", `{"kind":"import"}`, 409)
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
	template := func(v object) string {
		return fmt.Sprintf(`{"version":%.0f,"preview_token":%q}`, v["version"], v["preview_token"])
	}
	doc := call("reviewer", "GET", path, "", 200)
	call("reviewer", "POST", path+"/approve", template(doc), 409)
	if !bytes.Equal(do("reviewer", "GET", path+"/preview", "", nil, 200), original) {
		t.Fatal("incorrect preview")
	}
	call("manager", "POST", path+"/edit", `{"version":1,"title":"Revision"}`, 200)
	call("manager", "POST", path+"/approve", `{"version":2}`, 403)
	call("reviewer", "POST", path+"/approve", template(doc), 409)
	call("owner", "PUT", club+"mode", `{"mode":"family"}`, 200)
	if call("other", "GET", "/tracks?library_id=club", "", 200)["total"] != float64(0) {
		t.Fatal("switching mode published an old submission")
	}
	doc = call("reviewer", "GET", path, "", 200)
	do("reviewer", "GET", path+"/preview", "", nil, 200)
	call("owner", "PUT", club+"members/reviewer", read, 200)
	call("reviewer", "POST", path+"/approve", template(doc), 404)
	call("owner", "PUT", club+"members/reviewer", review, 200)
	published := call("reviewer", "POST", path+"/approve", template(doc), 200)
	track := published["published_id"].(string)
	if got := call("other", "GET", "/tracks/"+track, "", 200)["title"]; got != "Revision" {
		t.Fatalf("published title: %v", got)
	}
	call("manager", "GET", "/manage/tracks/"+track+"/metadata", "", 200)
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
	call("owner", "PUT", directory+"members/reviewer", review, 200)
	call("owner", "PUT", directory+"mode", collaborate, 200)
	call("listener", "POST", "/podcasts/private/share", `{}`, 422)
	pod := call("listener", "POST", "/podcasts/public/share", `{}`, 202)
	path = "/sharing/submissions/" + pod["submission_id"].(string)
	call("other", "GET", "/podcasts/public", "", 404)
	doc = call("reviewer", "GET", path, "", 200)
	if string(do("reviewer", "GET", path+"/preview", "", nil, 200)) != "episode" {
		t.Fatal("sample unavailable")
	}
	call("reviewer", "GET", "/podcasts/public", "", 404)
	call("reviewer", "POST", path+"/approve", template(doc), 200)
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

// Simulate a pre-role PostgreSQL instance. Reopening it must not undo an
// owner's later choice to make a former librarian read-only.
func TestMediaRoleMigration(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES
 ('music','music','x','librarian'),('editor','editor','x','editor'),('reader','reader','x','listener');
 INSERT INTO libraries(id,name) VALUES('old','Old');
 INSERT INTO user_library_access(library_id,user_id,can_add) VALUES('old','music',false),('old','reader',true);
 INSERT INTO book_libraries(id,name,default_access) VALUES('open','Open','all'),('closed','Restricted','restricted');
 INSERT INTO book_library_grants(library_id,user_id) VALUES('closed','editor');`)
	if err != nil {
		t.Fatal(err)
	}
	check := func(kind, id, who, profile string, add, edit, manage bool) {
		t.Helper()
		a, e := s.space(ctx, user{ID: who, Profile: profile}, kind, id)
		if e != nil || a.Mode != "family" || a.CanManage != manage || a.CanEdit != edit || a.CanAdd != add || a.CanReview {
			t.Fatalf("scope %s/%s %s: %+v %v", kind, id, who, a, e)
		}
	}
	if err = runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	check("music", "old", "music", "librarian", true, true, true)
	check("music", "old", "reader", "listener", true, false, false)
	check("book", "open", "editor", "editor", false, true, false)
	check("book", "closed", "editor", "editor", false, true, false)
	if _, err = s.space(ctx, user{ID: "music", Profile: "librarian"}, "book", "closed"); err != failure(404, "library_not_found") {
		t.Fatal("unrelated library became visible", err)
	}
	_, err = s.db.Exec(ctx, `UPDATE user_library_access SET can_manage=false,can_edit=false WHERE user_id='music';
 INSERT INTO book_libraries(id,name,default_access) VALUES('new','New','all')`)
	if err != nil {
		t.Fatal(err)
	}
	if err = runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	check("music", "old", "music", "librarian", false, false, false)
	check("book", "new", "music", "librarian", false, false, false)
}
