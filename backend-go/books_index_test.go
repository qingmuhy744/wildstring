package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func bookAPI(mux http.Handler, who, method, path string, body any) *httptest.ResponseRecorder {
	data, _ := json.Marshal(body)
	r := httptest.NewRequest(method, "/api/v1/"+path, bytes.NewReader(data))
	r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
	r.Header.Set("X-Wildstring-Client", "web")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	return w
}

func bookResponse(t *testing.T, w *httptest.ResponseRecorder, status int) object {
	t.Helper()
	var body object
	if w.Code != status || json.Unmarshal(w.Body.Bytes(), &body) != nil {
		t.Fatalf("want %d got %d: %.400s", status, w.Code, w.Body)
	}
	return body
}

func TestBookTitleIndex(t *testing.T) {
	s, mux := readerTestServer(t)
	_, err := s.db.Exec(t.Context(), `
    INSERT INTO book_libraries(id,name) VALUES ('a','A'),('b','B'),('hidden','Hidden');
    INSERT INTO book_library_grants(library_id,user_id,displayed) VALUES ('a','owner',true),('b','owner',true),('hidden','owner',false);
    INSERT INTO books(id,library_id,title,path,authors,sha256,chapters,total_chars)
    SELECT id,lib,title,'book.txt','[]','rev','[]',0 FROM (VALUES
    ('three','a','《三体》'),('tomb','a','「盗墓笔记」'),('dream','a','“紅樓夢”'),
    ('d','a','[Delta]'),('digit','a','(1984)'),('apple','a','"apple"'),('tie','a','"APPLE"'),
    ('z','b','Zeta'),('hidden','hidden','Arrow')) f(id,lib,title);
    INSERT INTO book_reading_progress VALUES ('apple','owner','{"completed":true,"updated_at":99}',1,'s','d',1);`)
	if err != nil {
		t.Fatal(err)
	}
	get := func(path string) object {
		t.Helper()
		return bookResponse(t, bookAPI(mux, "owner", "GET", "books"+path, nil), 200)
	}
	items := get("?sort=title")["items"].([]any)
	for i, want := range []string{"apple", "tie", "tomb", "d", "dream", "three", "z", "digit"} {
		item := items[i].(map[string]any)
		if item["id"] != want {
			t.Fatalf("position %d got %v want %s", i, item["id"], want)
		}
	}
	const filters = "library_id=a&format=ebook&progress_status=unread"
	idx := get("/index?" + filters + "&limit=1&offset=4")
	groups := idx["groups"].([]any)
	if idx["total"] != 6.0 || len(groups) != 27 {
		t.Fatal(idx)
	}
	offsets := map[string]int{"A": 0, "D": 1, "H": 3, "S": 4, "#": 5}
	for i, raw := range groups {
		g := raw.(map[string]any)
		letter := browseKeys[i+1]
		count := 0
		var offset any
		if pos, ok := offsets[letter]; ok {
			offset = float64(pos)
			count = 1
			if letter == "D" {
				count = 2
			}
		}
		if g["key"] != letter || g["count"] != float64(count) || g["offset"] != offset {
			t.Fatal(g)
		}
	}
	if get("?sort=title&" + filters + "&limit=1&offset=4")["items"].([]any)[0].(map[string]any)["id"] != "three" {
		t.Fatal("rail and pagination diverged")
	}
	if get("/index?format=audio")["total"] != 0.0 || get("/index?progress_status=finished")["total"] != 1.0 {
		t.Fatal("wrong filters")
	}
	bookResponse(t, bookAPI(mux, "listener", "GET", "books/index?library_id=a", nil), 404)

	// A grouped entry takes one slot under its displayed series title.
	if _, err = s.db.Exec(t.Context(), `UPDATE books SET extra_metadata='{"series_name":"风云"}' WHERE id IN ('apple','three')`); err != nil {
		t.Fatal(err)
	}
	grouped := get("/index?group_by_series=true")
	f := remoteObject(remoteItems(grouped["groups"])[5])
	if grouped["total"] != 7.0 || f["key"] != "F" || f["count"] != 1.0 || f["offset"] != 3.0 {
		t.Fatal(grouped)
	}
	page := get("?sort=title&group_by_series=true&offset=3&limit=1")
	if series := remoteObject(remoteItems(page["items"])[0]); series["series_name"] != "风云" || series["book_count"] != 2.0 {
		t.Fatal(page)
	}
}
