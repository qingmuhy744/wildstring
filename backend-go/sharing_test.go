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
	"path/filepath"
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
 UPDATE podcast_episodes SET upstream_audio='https://radio.example.org/one.mp3' WHERE id='episode';`)
	s.podcastHTTP = &http.Client{Transport: contractTransport(func(r *http.Request) (*http.Response, error) {
		if r.URL.Path != "/one.mp3" {
			t.Errorf("unexpected request %s", r.URL.Path)
		}
		return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": {"audio/mpeg"}}, Body: io.NopCloser(strings.NewReader("episode"))}, nil
	})}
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
	// An account may manage a library without acquiring server administration.
	for _, route := range []string{
		"/sharing/storage", "/manage/users", "/manage/access", "/manage/server", "/libraries/folders",
		"/libraries/club/migrations", "/book-libraries/club/migrations", "/compute/workers?track_id=track", "/podcasts/transcription-workers",
		"/manage/overview?library_id=family",
	} {
		call("manager", "GET", route, "", 403)
	}
	for _, route := range []string{"/libraries", "/book-libraries", "/podcast-libraries"} {
		call("manager", "POST", route, `{"name":"No creation"}`, 403)
		call("manager", "DELETE", route+"/club", "", 403)
	}
	if _, err := s.alignmentTarget(httptest.NewRequest("GET", "/", nil), user{ID: "manager", Profile: "user"}, "club", alignmentSchedule{Mode: "dedicated", Worker: "private"}); err == nil {
		t.Fatal("library manager assigned a server worker")
	}
	call("owner", "PUT", club+"settings", confirm, 200)
	call("owner", "GET", "/sharing/storage", "", 200)
	if got := call("owner", "GET", "/sharing", "", 200)["spaces"].([]any); len(got) != 0 {
		t.Fatal("storage owner automatically joined a library")
	}
	original, err := os.ReadFile("../tests/fixtures/audio/playback.mp3")
	if err != nil {
		t.Fatal(err)
	}
	cover, err := os.ReadFile("../tests/fixtures/audio/cover.png")
	if err != nil {
		t.Fatal(err)
	}
	lyrics := []byte("[00:01.00]Original")
	upload := func(who, library string, audio, text, image []byte, status int) object {
		t.Helper()
		var buf bytes.Buffer
		mp := multipart.NewWriter(&buf)
		if err := mp.WriteField("intent", "add"); err != nil {
			t.Fatal(err)
		}
		for _, file := range []struct {
			field, name string
			data        []byte
		}{{"file", "music.mp3", audio}, {"lyrics", "Music.LRYC", text}, {"cover", "Folder" + strings.ToUpper(coverExt(image)), image}} {
			part, err := mp.CreateFormFile(file.field, file.name)
			if err != nil {
				t.Fatal(err)
			}
			if _, err = part.Write(file.data); err != nil {
				t.Fatal(err)
			}
		}
		if err := mp.Close(); err != nil {
			t.Fatal(err)
		}
		data := do(who, "POST", "/manage/library/upload?library_id="+library, mp.FormDataContentType(), &buf, status)
		var result object
		if err := json.Unmarshal(data, &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	assertImported := func(id string, text, image []byte) {
		t.Helper()
		var audioPath, coverPath, firstLine string
		err := s.db.QueryRow(ctx, `SELECT relative_path,cover_path,lyrics->'lines'->0->>'text' FROM tracks WHERE id=$1`, id).Scan(&audioPath, &coverPath, &firstLine)
		if err != nil || firstLine == "" || !strings.HasSuffix(string(text), firstLine) {
			t.Fatal("missing imported lyrics", id, firstLine, err)
		}
		for path, want := range map[string][]byte{strings.TrimSuffix(audioPath, ".mp3") + ".lryc": text, coverPath: image} {
			if got, err := s.media.ReadFile(path); err != nil || !bytes.Equal(got, want) {
				t.Fatalf("incorrect sidecar %s: %v", path, err)
			}
		}
	}
	assertClean := func() {
		t.Helper()
		for _, pattern := range []string{"wildstring-upload-*", "submissions/*"} {
			if found, err := filepath.Glob(filepath.Join(s.media.Name(), pattern)); err != nil || len(found) != 0 {
				t.Fatalf("upload left staged files %v: %v", found, err)
			}
		}
	}
	upload("listener", "club", []byte("bad audio"), lyrics, cover, 422)
	upload("listener", "club", original, []byte{0}, cover, 422)
	upload("listener", "club", original, lyrics, []byte("bad image"), 422)
	upload("listener", "club", original, make([]byte, (512<<10)+1), cover, 413)
	assertClean()
	pending := upload("listener", "club", original, lyrics, cover, 202)
	if pending["status"] != "pending" || upload("listener", "club", original, lyrics, cover, 200)["status"] != "duplicate" {
		t.Fatal("repeated upload created a second submission")
	}
	path := "/sharing/submissions/" + pending["submission_id"].(string)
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
	call("manager", "POST", path+"/return", `{"version":1,"reason":"Check title"}`, 200)
	call("listener", "POST", path+"/resubmit", `{"version":2,"title":"New title"}`, 200)
	call("manager", "POST", path+"/edit", `{"version":3,"title":"Revision"}`, 200)
	call("manager", "POST", path+"/approve", `{"version":1}`, 409)
	call("owner", "PUT", club+"members/listener", read, 200)
	call("manager", "POST", path+"/approve", `{"version":4}`, 409)
	call("owner", "PUT", club+"members/listener", member, 200)
	published := call("manager", "POST", path+"/approve", `{"version":4}`, 200)
	call("owner", "PUT", club+"settings", `{"require_confirmation":false}`, 200)
	track := published["published_id"].(string)
	assertImported(track, lyrics, cover)
	assertClean()
	if got := call("other", "GET", "/tracks/"+track, "", 200)["title"]; got != "Revision" {
		t.Fatalf("published title: %v", got)
	}
	exec(`INSERT INTO music_sources(id,library_id,root) VALUES('private-source','club','/private/import')`)
	exec(`INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,track_id) VALUES('private-source','source.mp3',1,1,'imported',$1)`, track)
	endpoint := "/manage/tracks/" + track
	originalMeta := call("manager", "GET", endpoint+"/metadata", "", 200)
	editedMeta := call("manager", "PUT", endpoint+"/metadata", fmt.Sprintf(`{"version":%v,"overrides":{"title":"Updated"}}`, originalMeta["version"]), 200)
	var editID string
	if err := s.db.QueryRow(ctx, "SELECT id FROM track_edit_history WHERE track_id=$1 ORDER BY created_at DESC LIMIT 1", track).Scan(&editID); err != nil {
		t.Fatal(err)
	}
	restoredMeta := call("manager", "POST", endpoint+"/history/"+editID+"/restore", fmt.Sprintf(`{"version":%v}`, editedMeta["version"]), 200)
	for _, doc := range []object{originalMeta, editedMeta, remoteObject(restoredMeta["record"])} {
		if p, _ := doc["source_path"].(string); p == "" || filepath.IsAbs(p) {
			t.Fatalf("unexpected manager source path %q", p)
		}
	}
	if got := call("manager", "GET", endpoint+"/file-info", "", 200); got["library_root"] != nil || got["absolute_path"] != nil || got["source_path"] != nil {
		t.Fatal("source details exposed to a manager")
	}
	exec(`DELETE FROM music_sources WHERE id='private-source'`)
	call("owner", "PUT", "/sharing/music/family/members/manager", admin, 200)
	call("owner", "PUT", "/sharing/music/family/settings", confirm, 200)
	// Force the organizer to fail after preparing the audio, lyrics and cover.
	// Retrying with a corrected sidecar must not hit a stale-file conflict.
	folder := filepath.Join("imported", importID("family"))
	if err = s.media.MkdirAll(folder, 0700); err != nil {
		t.Fatal(err)
	}
	blocker := filepath.Join(folder, "野弦测试")
	if err = s.media.WriteFile(blocker, []byte("fixture"), 0600); err != nil {
		t.Fatal(err)
	}
	upload("manager", "family", original, []byte("Draft"), cover, 503)
	if err = s.media.Remove(blocker); err != nil {
		t.Fatal(err)
	}
	if left, err := os.ReadDir(filepath.Join(s.media.Name(), folder)); err != nil || len(left) != 0 {
		t.Fatalf("failed import left managed files: %v %v", left, err)
	}
	// A manager uploads a byte-identical file to a second library. Searching and
	// browsing must keep both records even with confirmation enabled.
	direct := upload("manager", "family", original, lyrics, cover, 200)
	assertImported(direct["id"].(string), lyrics, cover)
	assertClean()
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
	otherLyrics, otherCover := []byte("[00:02.00]Other"), makeTestJPEG(t, 20, 20)
	otherAudio := append(bytes.Clone(original), 0)
	for _, who := range []string{"listener", "manager"} {
		if duplicate := upload(who, "club", original, otherLyrics, otherCover, 200); duplicate["status"] != "duplicate" {
			t.Fatal(duplicate)
		}
	}
	withdraw := upload("manager", "club", otherAudio, otherLyrics, otherCover, 202)
	call("manager", "POST", "/sharing/submissions/"+withdraw["submission_id"].(string)+"/withdraw", `{"version":1}`, 200)
	assertClean()
	conflict := upload("listener", "club", otherAudio, otherLyrics, otherCover, 202)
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
	assertImported(track, lyrics, cover)
	assertImported(resolved["published_id"].(string), otherLyrics, otherCover)
	assertClean()
	call("owner", "PUT", club+"members/manager", read, 200)
	call("manager", "GET", "/manage/tracks/"+track+"/metadata", "", 403)
	call("owner", "PUT", directory+"members/manager", admin, 200)
	call("owner", "PUT", directory+"members/listener", member, 200)
	call("owner", "PUT", directory+"members/other", read, 200)
	call("owner", "PUT", directory+"members/reviewer", edit, 200)
	call("owner", "PUT", directory+"settings", confirm, 200)
	call("listener", "POST", "/podcasts?library_id=family", `{"feed_url":"https://radio.example.org/feed?token=private"}`, 422)
	pod := call("listener", "POST", "/podcasts?library_id=family", `{"feed_url":"https://radio.example.org/feed.xml"}`, 202)
	path = "/sharing/submissions/" + pod["submission_id"].(string)
	call("other", "GET", "/podcasts/public", "", 404)
	call("reviewer", "GET", path, "", 200)
	if string(do("reviewer", "GET", path+"/preview", "", nil, 200)) != "episode" {
		t.Fatal("sample unavailable")
	}
	call("reviewer", "GET", "/podcasts/public", "", 404)
	call("manager", "POST", path+"/approve", `{"version":1}`, 200)
	if got := call("other", "GET", "/podcasts/public", "", 200)["podcast"].(map[string]any); got["followed"] != false {
		t.Fatal(got)
	}
	call("other", "PUT", "/podcasts/public/follow", `{"followed":true}`, 200)
	call("listener", "DELETE", "/podcasts/public?library_id=family", "", 403)
	call("manager", "DELETE", "/podcasts/public?library_id=family", "", 200)
	call("reviewer", "GET", "/podcasts/public", "", 404)
	call("other", "GET", "/podcasts/public", "", 404)
	call("manager", "POST", "/podcasts?library_id=family", `{"feed_url":"https://radio.example.org/feed.xml"}`, 200)
	if got := call("other", "GET", "/podcasts/public", "", 200)["podcast"].(map[string]any); got["followed"] != true {
		t.Fatal("lost personal follow")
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
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('family','admin');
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
 (SELECT role='manager' FROM podcast_library_members WHERE library_id='family' AND user_id='admin') AND
 NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid IN ('libraries'::regclass,'book_libraries'::regclass) AND attname='default_access')`).Scan(&ok)
	if err != nil || !ok {
		t.Fatal("migration changed access", err)
	}
	if _, err = s.db.Exec(ctx, `UPDATE user_library_access SET role='editor' WHERE user_id='music';
 UPDATE podcast_library_members SET role='viewer' WHERE user_id='admin'`); err != nil {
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
			AND NOT EXISTS(SELECT FROM podcast_library_members WHERE user_id=u.id)
			FROM users u WHERE username=$1`, tc.username, tc.want).Scan(&ok)
		if err != nil || !ok {
			t.Fatal("unexpected grants for", tc.username, err)
		}
	}
}

func TestPodcastLibraryMountsAndStorage(t *testing.T) {
	s, _ := readerTestServer(t)
	ctx := t.Context()
	mux := s.handler(t.TempDir())
	call := func(actor, method, path, body string, status int) []byte {
		t.Helper()
		r := httptest.NewRequest(method, "/api/v1"+path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s %s: want %d got %d: %s", actor, method, path, status, w.Code, w.Body)
		}
		return w.Body.Bytes()
	}
	call("listener", "POST", "/podcast-libraries", `{"name":"Hidden"}`, 403)
	var library struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(call("owner", "POST", "/podcast-libraries", `{"name":"Radio","initial_member_id":"listener"}`, 201), &library); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO podcast_shows(id,title,feed_url,metadata,refresh_at) VALUES('p','Shared','https://radio.example.org/feed.xml','{}',now());
 INSERT INTO podcast_follows VALUES('listener','p');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES ('a','p','shared.mp3',now(),'{}'),('b','p','shared.mp3',now(),'{}');
 INSERT INTO podcast_episode_transcripts(episode_id,status,raw_segments_json) VALUES('a','ready','[{"text":"original"}]');
 INSERT INTO book_libraries(id,name) VALUES('b','Book');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES('t','b','Test','[]','old.txt','old','[]',0);
 INSERT INTO podcast_library_shows(library_id,show_id) SELECT id,'p' FROM podcast_libraries;`); err != nil {
		t.Fatal(err)
	}
	for path, data := range map[string]string{"shared.mp3": "sample", "old.txt": "book"} {
		if err := s.media.WriteFile(path, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	s.backfillMediaSizes(ctx)
	for _, path := range []string{"shared.mp3", "old.txt"} {
		if err := s.media.Remove(path); err != nil {
			t.Fatal(err)
		}
	}
	// Storage totals survive a temporarily unavailable mount. Count a shared path once per library.
	var listing struct {
		Spaces []storedSpace `json:"spaces"`
	}
	if err := json.Unmarshal(call("owner", "GET", "/sharing/storage", "", 200), &listing); err != nil {
		t.Fatal(err)
	}
	if len(listing.Spaces) != 3 {
		t.Fatal(listing)
	}
	for _, a := range listing.Spaces {
		if a.Kind == "podcast" && a.Size != 6 || a.Kind == "book" && a.Size != 4 {
			t.Fatal("cached size", a)
		}
	}
	call("owner", "GET", "/podcasts/p", "", 404)
	call("listener", "PUT", "/sharing/podcast/"+library.ID+"/display", `{"displayed":false}`, 200)
	if got := call("listener", "GET", "/podcasts", "", 200); strings.Contains(string(got), "Shared") {
		t.Fatal("hidden show")
	}
	for _, tc := range []struct{ actor, path string }{{"owner", "/manage/podcasts"}, {"listener", "/manage/podcasts"}, {"listener", "/manage/podcasts?library_id=" + library.ID}} {
		if got := call(tc.actor, "GET", tc.path, "", 200); bytes.Count(got, []byte(`"title":"Shared"`)) != 1 {
			t.Fatal(string(got))
		}
	}
	call("listener", "GET", "/manage/podcasts?library_id=family", "", 403)
	for _, action := range []string{"clear-completed", "retry-failed"} {
		call("owner", "POST", "/podcasts/downloads/"+action, "", 422)
		call("listener", "POST", "/podcasts/downloads/"+action+"?library_id=family", "", 403)
	}
	call("listener", "DELETE", "/podcasts/p", "", 422)
	call("listener", "DELETE", "/podcast-libraries/"+library.ID, "", 403)
	call("owner", "PUT", "/sharing/podcast/family/members/listener", `{"role":"editor"}`, 200)
	call("listener", "POST", "/podcasts/p/refresh?library_id=family", "", 403)
	call("owner", "DELETE", "/podcast-libraries/"+library.ID, "", 200)
	call("listener", "GET", "/podcasts/p", "", 200)
	const transcript = "/podcasts/episodes/a/transcript"
	const correction = `{"transcript_version":1,"index":0,"text":"fixed"}`
	if got := call("listener", "PATCH", transcript, correction, 200); !bytes.Contains(got, []byte(`"text":"fixed"`)) || !bytes.Contains(got, []byte(`"can_transcribe":true`)) {
		t.Fatal(string(got))
	}
	call("listener", "PATCH", transcript, correction, 409)
	const transcribe = "/podcasts/episodes/b/transcribe"
	call("listener", "POST", transcribe, "{}", 200)
	call("listener", "DELETE", transcribe, "", 200)
	call("listener", "POST", transcribe, `{"job_type":"voiceprint_only"}`, 403)
	call("listener", "POST", "/podcasts/p/transcription-batch", `{"episode_ids":["b"]}`, 403)
	if _, err := s.db.Exec(ctx, `INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','owner','Node','fixture','fixture')`); err != nil {
		t.Fatal(err)
	}
	call("owner", "PUT", "/sharing/podcast/family/members/owner", `{"role":"manager"}`, 200)
	call("owner", "POST", "/podcasts/p/transcription-batch", `{"episode_ids":["b"]}`, 200)
	if state := call("listener", "GET", "/podcasts/episodes/b/transcript", "", 200); !bytes.Contains(state, []byte(`"can_transcribe":false`)) {
		t.Fatal(string(state))
	}
	call("listener", "DELETE", transcribe, "", 403)
	call("owner", "DELETE", transcribe, "", 200)
	call("owner", "DELETE", "/sharing/podcast/family/members/owner", "", 200)
	call("owner", "PUT", "/sharing/podcast/family/members/listener", `{"role":"viewer"}`, 200)
	call("listener", "PATCH", transcript, correction, 403)
	call("listener", "POST", transcribe, "{}", 403)
	call("listener", "DELETE", transcribe, "", 403)
	call("listener", "GET", "/podcasts/search?q=sample", "", 403)
	if ids, err := s.readRefreshIDs(ctx, ""); err != nil || len(ids) != 1 {
		t.Fatal(ids, err)
	}
	call("owner", "DELETE", "/sharing/podcast/family/members/listener", "", 200)
	if ids, err := s.readRefreshIDs(ctx, ""); err != nil || len(ids) != 0 {
		t.Fatal(ids, err)
	}
	call("listener", "GET", transcript, "", 404)
}

func TestManagedLibrariesAcrossRoles(t *testing.T) {
	s, _ := readerTestServer(t)
	mux := s.handler(t.TempDir())
	_, err := s.db.Exec(t.Context(), `INSERT INTO libraries(id,name) VALUES ('red','Red'),('blue','Blue'),('private','Private');
 INSERT INTO user_library_access(user_id,library_id,role,displayed) VALUES
 ('listener','red','manager',false),('listener','blue','manager',true),('listener','private','viewer',true),('owner','red','manager',true);
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 SELECT id,id,id||'.flac',25,0,'song','song','{"title":"Song","status":"available","album_id":"same"}'::jsonb FROM libraries;
 INSERT INTO book_libraries(id,name) VALUES ('bk1','One'),('bk2','Two');
 INSERT INTO book_library_grants(user_id,library_id,role,displayed) VALUES ('listener','bk1','manager',false),('listener','bk2','editor',true);
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars)
 SELECT id,id,name,'["Alice"]'::jsonb,id||'.txt',id,'[]'::jsonb,1 FROM book_libraries;`)
	if err != nil {
		t.Fatal(err)
	}
	read := func(who, path string, want int) object {
		t.Helper()
		r := httptest.NewRequest("GET", "/api/v1/manage/"+path, nil)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var body object
		if w.Code != want || json.Unmarshal(w.Body.Bytes(), &body) != nil {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body.String())
		}
		return body
	}
	for _, test := range []struct {
		who, path string
		n         int
	}{
		{"listener", "library-scopes", 3}, {"listener", "library-summary/music", 2}, {"listener", "library-summary/book", 1}, {"owner", "library-summary/book", 2}, {"owner", "library-summary/music", 3},
		{"listener", "tracks?q=Song", 2}, {"listener", "tracks?library_id=red", 1}, {"owner", "tracks", 1}, {"listener", "books?q=alice", 1},
	} {
		got := read(test.who, test.path, 200)["items"].([]any)
		if len(got) != test.n {
			t.Fatalf("%s: %v", test.path, got)
		}
	}
	p := read("listener", "tracks?limit=1&offset=1", 200)
	if p["total"] != float64(2) || p["items"].([]any)[0].(map[string]any)["library_id"] != "red" {
		t.Fatal(p)
	}
	read("listener", "tracks?library_id=private", 403)
	read("listener", "library-summary/music?library_id=private", 403)
	read("listener", "books?library_id=bk2", 403)
	read("owner", "tracks?library_id=blue", 403)
}
