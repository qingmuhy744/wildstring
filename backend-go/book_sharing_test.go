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

func TestBookMembershipSharingAndWithdrawal(t *testing.T) {
	_, s := isolatedContractServer(t)
	mux := s.handler(t.TempDir())
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(t.Context(), query, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,profile,password_hash) VALUES('manager','manager','user','x'),('editor','editor','user','x'),
			('owner','owner','owner','x'),('reader','reader','user','x');
        INSERT INTO book_libraries(id,name,require_confirmation) VALUES('a','Family',false),('b','Club',true);
        INSERT INTO book_library_grants(library_id,user_id,role)
        VALUES('a','manager','manager'),('b','manager','manager'),
        ('a','editor','editor'),('b','editor','viewer'),
        ('a','reader','viewer'),('b','reader','contributor')`)
	for _, id := range []string{"manager", "editor", "reader", "owner"} {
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
	upload := func(who, target string, status int) object {
		t.Helper()
		data := request(who, "POST", "/books"+target, mp.FormDataContentType(), bytes.NewReader(buf.Bytes()), status)
		var res object
		if err := json.Unmarshal(data, &res); err != nil {
			t.Fatal(err)
		}
		return res
	}
	upload("reader", "", 422)
	upload("owner", "?library_id=a", 404)
	upload("reader", "?library_id=a", 403)
	call("manager", "PUT", "/sharing/book/a/members/reader", `{"role":"contributor"}`, 200)
	call("manager", "PUT", "/sharing/book/a/members/editor", `{"role":"viewer"}`, 403)
	call("manager", "PUT", "/sharing/book/a/members/owner", `{"role":"viewer"}`, 403)
	id := upload("reader", "?library_id=a", 201)["id"].(string)
	shared := "/books/" + id
	if info := call("reader", "GET", shared, "", 200); info["role"] != "contributor" || info["can_withdraw"] != true || info["can_edit"] != false {
		t.Fatal(info)
	}
	call("reader", "PATCH", shared+"/metadata", `{"title":"No"}`, 403)
	call("editor", "PATCH", shared+"/metadata", `{"title":"Edited"}`, 200)
	var changed bool
	if err := s.db.QueryRow(t.Context(), `SELECT EXISTS(SELECT FROM media_sharing_history WHERE kind='book' AND actor_id='editor' AND action='metadata'
        AND target_id=$1 AND detail->'before'->>'title'='虚构的书' AND detail->'after'->>'title'='Edited')`, id).Scan(&changed); err != nil || !changed {
		t.Fatalf("missing book edit history: %v", err)
	}
	for _, path := range []string{shared, shared + "/ebook/download", shared + "/annotations", "/books?library_id=a", "/agent/conversations?scope=book&book_id=" + id} {
		call("owner", "GET", path, "", 404)
	}
	if got := call("owner", "GET", "/book-libraries", "", 200); len(got["items"].([]any)) != 0 {
		t.Fatal(got)
	}
	if got := call("owner", "GET", "/book-libraries?include_disabled=true", "", 200); len(got["items"].([]any)) != 2 {
		t.Fatal(got)
	}
	lib := call("owner", "POST", "/book-libraries", `{"name":"For one","initial_member_id":"editor"}`, 201)
	if lib["role"] != "" {
		t.Fatal(lib)
	}
	solo := lib["id"].(string)
	upload("owner", "?library_id="+solo, 404)
	upload("editor", "?library_id="+solo, 201)
	call("owner", "DELETE", "/book-libraries/"+solo, "", 204)

	const state = `{"session_id":"1234567890123456","device_id":"synthetic","base_version":0,"sequence":1,"spine_index":0,"block_index":1,"char_offset":2}`
	call("reader", "PUT", shared+"/reading-progress", state, 200)
	call("reader", "POST", shared+"/annotations", `{"spine_index":0,"start_block_index":1,"start_char_offset":0,"end_block_index":1,"end_char_offset":2,"selected_text":"正文","color":"amber"}`, 201)
	if notes := call("manager", "GET", shared+"/annotations", "", 200); len(notes["items"].([]any)) != 0 {
		t.Fatal(notes)
	}
	call("editor", "POST", shared+"/trash", "{}", 403)
	call("manager", "DELETE", shared, "", 403)
	call("manager", "POST", shared+"/withdraw", "{}", 403)
	call("reader", "POST", shared+"/withdraw", "{}", 200)
	call("reader", "GET", shared+"/ebook/download", "", 404)
	call("editor", "POST", shared+"/restore", "{}", 403)
	if items := call("manager", "GET", "/books/trash", "", 200)["items"].([]any); len(items) != 1 {
		t.Fatal(items)
	}
	call("manager", "POST", shared+"/restore", "{}", 200)
	call("manager", "PUT", shared+"/reading-progress", state, 200)
	call("manager", "POST", shared+"/trash", "{}", 200)
	call("reader", "GET", shared+"/reading-progress", "", 404)
	call("manager", "POST", shared+"/restore", "{}", 200)
	if p := call("manager", "GET", shared+"/reading-progress", "", 200); p["version"] != float64(1) {
		t.Fatal(p)
	}
	call("manager", "DELETE", shared+"/progress", "", 204)
	if result := call("reader", "POST", shared+"/withdraw", "{}", 409); result["detail"] != "book_already_used" {
		t.Fatal(result)
	}

	pending := upload("reader", "?library_id=b", 202)
	path := "/sharing/submissions/" + pending["submission_id"].(string)
	call("editor", "GET", path+"/preview", "", 404)
	if got := request("manager", "GET", path+"/preview", "", nil, 200); !bytes.Equal(got, raw) {
		t.Fatal("preview differs from original")
	}
	call("owner", "DELETE", "/sharing/book/b/members/reader", "", 200)
	call("manager", "POST", path+"/approve", `{"version":1}`, 409)
	call("owner", "PUT", "/sharing/book/b/members/reader", `{"role":"contributor"}`, 200)
	call("manager", "POST", path+"/edit", `{"version":1,"title":"Club book"}`, 200)
	published := call("manager", "POST", path+"/approve", `{"version":2}`, 200)
	clubID := published["published_id"].(string)
	club := "/books/" + clubID
	call("editor", "PATCH", club+"/metadata", `{"title":"wrong library"}`, 403)
	if info := call("editor", "GET", club, "", 200); info["title"] != "Club book" || info["role"] != "viewer" {
		t.Fatal(info)
	}
	call("manager", "POST", "/books/batch", fmt.Sprintf(`{"action":"metadata","book_ids":[%q,%q],"metadata":{"publisher":"No"}}`, id, clubID), 422)
	if got := call("reader", "GET", "/books", "", 200); got["total"] != float64(2) {
		t.Fatal(got)
	}
	call("reader", "PUT", "/sharing/book/a/display", `{"displayed":false}`, 200)
	if got := call("reader", "GET", "/books", "", 200); got["total"] != float64(1) {
		t.Fatal(got)
	}
	if got := call("reader", "GET", "/books?library_id=a", "", 200); got["total"] != float64(0) {
		t.Fatal(got)
	}
	call("reader", "PUT", "/sharing/book/b/display", `{"displayed":false}`, 200)
	if got := call("reader", "GET", "/books", "", 200); got["total"] != float64(0) {
		t.Fatal(got)
	}
	if got := call("reader", "GET", "/book-libraries", "", 200); len(got["items"].([]any)) != 2 {
		t.Fatal(got)
	}
	if notes := call("reader", "GET", shared+"/annotations", "", 200); len(notes["items"].([]any)) != 1 {
		t.Fatal(notes)
	}
	call("reader", "PUT", "/sharing/book/a/display", `{"displayed":true}`, 200)
	if p := call("reader", "GET", shared+"/reading-progress", "", 200); p["version"] != float64(1) {
		t.Fatal(p)
	}
	upload("manager", "?library_id=b", 201)

	// A pending attachment must not become a second book or bypass a role change.
	exec(`INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars)
		VALUES('audio','b','Audio','[]','','','[]',0)`)
	upload("reader", "/audio/ebook", 403)
	call("owner", "PUT", "/sharing/book/b/members/editor", `{"role":"editor"}`, 200)
	upload("editor", "/audio/ebook?library_id=a", 422)
	attachment := upload("editor", "/audio/ebook", 202)
	approve := "/sharing/submissions/" + attachment["submission_id"].(string) + "/approve"
	call("owner", "PUT", "/sharing/book/b/members/editor", `{"role":"contributor"}`, 200)
	if got := call("manager", "POST", approve, `{"version":1}`, 409); got["detail"] != "submission_access_changed" {
		t.Fatal(got)
	}
	call("owner", "PUT", "/sharing/book/b/members/editor", `{"role":"editor"}`, 200)
	if got := call("manager", "POST", approve, `{"version":1}`, 200); got["published_id"] != "audio" {
		t.Fatal(got)
	}
	if got := request("editor", "GET", "/books/audio/ebook/download", "", nil, 200); !bytes.Equal(got, raw) {
		t.Fatal("attached book unreadable")
	}
}
