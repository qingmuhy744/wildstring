package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestBookRecallOnlyBeforeCursor(t *testing.T) {
	s, mux := readerTestServer(t)
	ctx := t.Context()
	_, err := s.db.Exec(ctx, `INSERT INTO book_libraries(id,name) VALUES('lib','Library');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('lib','listener','viewer');
 INSERT INTO books(id,library_id,title,path,authors,sha256,chapters,total_chars)
 VALUES('book','lib','Book','book.txt','[]','abc',
 '[{"title":"序","blocks":[{"block_index":0,"text":"🚞吴承瀚"}]},
   {"title":"正篇","blocks":[{"block_index":0,"text":"吴承瀚、吴承瀚"},
     {"block_index":1,"text":"吴承瀚找吴承瀚吴承瀚剧透"},{"block_index":2,"text":"剧透吴承瀚"}]},
   {"title":"剧透","blocks":[{"block_index":0,"text":"吴承瀚"}]}]',36)`)
	if err != nil {
		t.Fatal(err)
	}
	_, err = s.db.Exec(ctx, `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes)
 VALUES('text','listener','Text',$1,now()+interval '1 hour',ARRAY['books:text']),
 ('read','listener','Read',$2,now()+interval '1 hour',ARRAY['library:read'])`, tokenHash("ws_text"), tokenHash("ws_read"))
	if err != nil {
		t.Fatal(err)
	}
	call := func(token, query, cursor string, status int) object {
		t.Helper()
		r := httptest.NewRequest("GET", "/api/v1/books/book/ebook/recall?q="+url.QueryEscape(query)+cursor, nil)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "listener"})
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result object
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &result) != nil || strings.Contains(w.Body.String(), "剧透") || (status == 422 && result["detail"] != "invalid_request") {
			t.Fatalf("%s: %d %s", cursor, w.Code, w.Body)
		}
		return result
	}
	const cursor = "&spine_index=1&block_index=1&char_offset=7"
	const q = "吴承瀚"
	for _, token := range []string{"", "ws_text"} {
		doc := call(token, " "+q+" ", cursor, 200)
		first := remoteObject(doc["first_mention"])
		recent := remoteItems(doc["recent_mentions"])
		if doc["query"] != q || doc["total_before"] != float64(5) || first["char_offset"] != float64(1) || first["match_length"] != float64(3) || first["chapter_title"] != "序" || len(recent) != 3 {
			t.Fatal(doc)
		}
		for i, pos := range [][2]int{{1, 4}, {1, 0}, {0, 4}} {
			m := remoteObject(recent[i])
			if m["spine_index"] != float64(1) || m["block_index"] != float64(pos[0]) || m["char_offset"] != float64(pos[1]) {
				t.Fatal(m)
			}
		}
	}
	for _, offset := range []string{"0", "1", "3", "4"} {
		doc := call("", q, "&spine_index=0&block_index=0&char_offset="+offset, 200)
		if (doc["first_mention"] != nil) != (offset == "4") || len(doc["recent_mentions"].([]any)) != 0 {
			t.Fatal(doc)
		}
	}
	for _, invalid := range []string{"", cursor + "x", cursor + "0", "&spine_index=3&block_index=0&char_offset=0", "&spine_index=0&block_index=1&char_offset=0", "&spine_index=-1&block_index=0&char_offset=0"} {
		call("", q, invalid, 422)
	}
	call("", " ", cursor, 422)
	call("", strings.Repeat("字", 121), cursor, 422)
	call("ws_read", q, cursor, 403)
	call("ws_wrong", q, cursor, 401)
	if _, err = s.db.Exec(ctx, "DELETE FROM book_library_grants"); err != nil {
		t.Fatal(err)
	}
	call("ws_text", q, cursor, 404)
}
