package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBookPersonalShelfSharingAndWithdrawal(t *testing.T) {
	s, _ := readerTestServer(t)
	mux := s.handler(t.TempDir())
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(t.Context(), query, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,profile,password_hash) VALUES('manager','manager','listener','x'),('editor','editor','librarian','x');
        INSERT INTO book_libraries(id,name,mode) VALUES('a','Family','family'),('b','Club','collaboration');
        INSERT INTO book_library_grants(library_id,user_id,can_add,can_edit,can_manage)
        VALUES('a','manager',false,false,true),('b','manager',false,false,false),
        ('a','editor',false,true,false),('b','editor',false,false,false),
        ('a','listener',false,false,false),('b','listener',true,false,false)`)
	for _, id := range []string{"manager", "editor"} {
		exec(`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 hour')`, tokenHash(id), id)
	}
	exec(`UPDATE sessions SET transport='https'`)
	request := func(who, method, path, kind string, body io.Reader, status int) []byte {
		t.Helper()
		r := httptest.NewRequest(method, "https://wildstring.test/api/v1"+path, body)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("Content-Type", kind)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s %s: got %d want %d %s", who, method, path, w.Code, status, w.Body)
		}
		return w.Body.Bytes()
	}
	call := func(who, method, path, body string, status int) object {
		t.Helper()
		data := request(who, method, path, "application/json", strings.NewReader(body), status)
		var result object
		if len(data) > 0 && json.Unmarshal(data, &result) != nil {
			t.Fatalf("bad JSON: %s", data)
		}
		return result
	}
	raw := syntheticEPUB(t, nil)
	var buf bytes.Buffer
	mp := multipart.NewWriter(&buf)
	part, err := mp.CreateFormFile("file", "secret-name.epub")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = part.Write(raw); err != nil {
		t.Fatal(err)
	}
	if err = mp.Close(); err != nil {
		t.Fatal(err)
	}
	upload := func(target string, status int) object {
		t.Helper()
		data := request("listener", "POST", "/books"+target, mp.FormDataContentType(), bytes.NewReader(buf.Bytes()), status)
		var res object
		if err := json.Unmarshal(data, &res); err != nil {
			t.Fatal(err)
		}
		return res
	}
	private := "/books/" + upload("", 201)["id"].(string)
	info := call("listener", "GET", private, "", 200)
	shelf := info["library_id"].(string)
	if info["personal"] != true || info["can_share"] != true || info["can_delete"] != true {
		t.Fatal(info)
	}
	call("listener", "PATCH", private+"/metadata", `{"title":"Original","tags":["public"],"description":"omit","authors":["omit"]}`, 200)
	const state = `{"session_id":"1234567890123456","device_id":"synthetic","base_version":0,"sequence":1,"spine_index":0,"block_index":1,"char_offset":2}`
	call("listener", "PUT", private+"/reading-progress", state, 200)
	call("listener", "POST", private+"/annotations", `{"spine_index":0,"start_block_index":1,"start_char_offset":0,"end_block_index":1,"end_char_offset":2,"selected_text":"正文","color":"amber"}`, 201)
	for _, who := range []string{"owner", "manager", "editor"} {
		for _, path := range []string{private, private + "/ebook/download", private + "/annotations", "/books?library_id=" + shelf, "/agent/conversations?scope=book&book_id=" + info["id"].(string)} {
			call(who, "GET", path, "", 404)
		}
		if got := call(who, "GET", "/books?q=Original", "", 200); got["total"] != float64(0) {
			t.Fatal(got)
		}
		if got := call(who, "GET", "/book-libraries", "", 200); len(got["items"].([]any)) != 2 {
			t.Fatal(got)
		}
	}
	for _, who := range []string{"owner", "listener"} {
		if home := request(who, "GET", "/sharing", "", nil, 200); bytes.Contains(home, []byte(shelf)) || bytes.Contains(home, []byte("Original")) {
			t.Fatal("personal shelf listed for sharing")
		}
	}
	call("owner", "PUT", "/book-libraries/"+shelf+"/access/manager", `{"granted":true}`, 404)
	for _, endpoint := range []string{"/access", "/migrations", "/rules", "/skipped-files", "/scans"} {
		call("owner", "GET", "/book-libraries/"+shelf+endpoint, "", 404)
	}
	for _, endpoint := range []string{"/scan", "/repair", "/export-sidecars", "/audiobooks"} {
		call("owner", "POST", "/book-libraries/"+shelf+endpoint, "{}", 404)
	}
	call("owner", "GET", "/books/notes/search?q=text&library_id="+shelf, "", 404)
	call("owner", "GET", "/sharing/book/"+shelf+"/members", "", 404)
	call("owner", "PUT", "/sharing/book/"+shelf+"/mode", `{"mode":"collaboration"}`, 404)
	call("owner", "POST", "/remote-storage/sync", fmt.Sprintf(`{"collection":"books","library_id":%q}`, shelf), 404)
	call("owner", "POST", "/remote-storage/cache", fmt.Sprintf(`{"collection":"books","library_id":%q,"cache_max_mb":12}`, shelf), 404)
	if workers := call("owner", "GET", "/podcasts/transcription-workers", "", 200); len(workers["book_libraries"].([]any)) != 2 {
		t.Fatal(workers)
	}
	exec(`INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('w','owner','test','x','fixture')`)
	call("owner", "PUT", "/podcasts/transcription-workers/w/book-libraries", fmt.Sprintf(`{"library_ids":[%q]}`, shelf), 404)
	call("owner", "DELETE", "/book-libraries/"+shelf, "", 404)
	call("owner", "DELETE", private, "", 404)
	call("owner", "POST", private+"/share", `{"library_id":"a"}`, 404)
	call("listener", "POST", private+"/share", `{"library_id":"a"}`, 403)
	call("manager", "PUT", "/book-libraries/a/access/listener", `{"can_add":true}`, 200)
	call("manager", "PUT", "/book-libraries/a/access/listener", `{"granted":false}`, 403)
	call("manager", "PUT", "/book-libraries/b/access/listener", `{"can_add":false}`, 403)
	call("listener", "POST", private+"/share", `{"library_id":"a","fields":["overrides"]}`, 422)
	share := call("listener", "POST", private+"/share", `{"library_id":"a","fields":["tags"]}`, 201)
	shared := "/books/" + share["id"].(string)
	info = call("listener", "GET", shared, "", 200)
	if info["personal"] != false || info["description"] != nil || info["reading_progress"] != nil || len(info["authors"].([]any)) != 0 || info["tags"].([]any)[0] != "public" || len(info["locked_fields"].([]any)) != 0 || info["can_withdraw"] != true {
		t.Fatal(info)
	}
	if notes := call("listener", "GET", shared+"/annotations", "", 200); len(notes["items"].([]any)) != 0 {
		t.Fatal(notes)
	}
	call("editor", "PATCH", shared+"/metadata", `{"title":"Edited"}`, 200)
	var changed bool
	if err := s.db.QueryRow(t.Context(), `SELECT EXISTS(SELECT FROM media_sharing_history WHERE kind='book' AND actor_id='editor' AND action='metadata'
        AND target_id=$1 AND detail->'before'->>'title'='Original' AND detail->'after'->>'title'='Edited')`, share["id"]).Scan(&changed); err != nil || !changed {
		t.Fatalf("missing book edit history: %v", err)
	}
	call("editor", "POST", shared+"/trash", "{}", 403)
	call("manager", "DELETE", shared, "", 403)
	call("manager", "POST", shared+"/withdraw", "{}", 403)
	call("listener", "PUT", shared+"/reading-progress", state, 200)
	call("listener", "POST", shared+"/withdraw", "{}", 200)
	call("owner", "GET", shared+"/ebook/download", "", 404)
	call("editor", "POST", shared+"/restore", "{}", 403)
	if items := call("manager", "GET", "/books/trash", "", 200)["items"].([]any); len(items) != 1 {
		t.Fatal(items)
	}
	call("manager", "POST", shared+"/restore", "{}", 200)
	call("manager", "PUT", shared+"/reading-progress", state, 200)
	call("listener", "POST", shared+"/withdraw", "{}", 409)
	call("manager", "POST", shared+"/trash", "{}", 200)
	call("listener", "GET", shared+"/reading-progress", "", 404)
	call("owner", "POST", shared+"/restore", "{}", 200)
	if p := call("manager", "GET", shared+"/reading-progress", "", 200); p["version"] != float64(1) {
		t.Fatal(p)
	}

	call("manager", "DELETE", shared+"/progress", "", 204)
	if result := call("listener", "POST", shared+"/withdraw", "{}", 409); result["detail"] != "book_already_used" {
		t.Fatal(result)
	}
	// Approval must use the submitted snapshot even after deleting the personal edition.
	pending := call("listener", "POST", private+"/share", `{"library_id":"b"}`, 202)
	path := "/sharing/submissions/" + pending["submission_id"].(string)
	call("listener", "DELETE", private, "", 204)
	if b := request("manager", "GET", shared+"/ebook/download", "", nil, 200); !bytes.Equal(b, raw) {
		t.Fatal("shared copy lost")
	}
	call("manager", "GET", path+"/preview", "", 404)
	call("owner", "POST", "/book-libraries/b/scan", "{}", 409)
	if got := call("owner", "GET", "/books?library_id=b", "", 200); got["total"] != float64(0) {
		t.Fatal(got)
	}
	review := call("owner", "GET", path, "", 200)
	if review["title"] != "Original" || review["filename"] == "secret-name.epub" || review["author"] != "" || review["description"] != "" {
		t.Fatal(review)
	}
	decision := fmt.Sprintf(`{"preview_token":%q,"version":1}`, review["preview_token"])
	call("owner", "POST", path+"/approve", decision, 409)
	if got := request("owner", "GET", path+"/preview", "", nil, 200); !bytes.Equal(got, raw) {
		t.Fatal("preview differs from original")
	}
	published := call("owner", "POST", path+"/approve", decision, 200)
	club := "/books/" + published["published_id"].(string)
	info = call("manager", "GET", club, "", 200)
	if info["title"] != "Original" || info["can_edit"] != false || info["can_manage"] != false || len(info["authors"].([]any)) > 0 {
		t.Fatal(info)
	}
	call("editor", "PATCH", club+"/metadata", `{"title":"wrong library"}`, 403)
	call("manager", "POST", club+"/trash", "{}", 403)
	call("listener", "POST", club+"/withdraw", "{}", 200)
	direct := upload("?library_id=b", 202)
	if direct["status"] != "pending" {
		t.Fatal(direct)
	}
	if got := call("owner", "GET", "/books?library_id=b", "", 200); got["total"] != float64(0) {
		t.Fatal(got)
	}
}
