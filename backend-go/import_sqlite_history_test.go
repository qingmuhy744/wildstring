package main

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBookHistoryMigrationAndVisits(t *testing.T) {
	ctx := t.Context()
	s, mux := readerTestServer(t)
	s.registerMainParity(mux)
	if _, err := s.db.Exec(ctx, `INSERT INTO book_libraries(id,name) VALUES('lib','History');
 INSERT INTO book_library_grants(library_id,user_id) VALUES('lib','owner'),('lib','listener');
 INSERT INTO books(id,library_id,title,authors,path,sha256,reader_revision,chapters,total_chars)
 VALUES('dual','lib','History','[]','book.txt','text','edition',
 '[{"blocks":[{"text":"甲乙丙丁","char_len":4}]},{"blocks":[{"text":"春夏秋冬","char_len":4}]}]',8);
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,source_sha256,duration_ms,codec,file_size,start_book_ms,chapter_title,embedded_chapters)
 VALUES('dual',0,'source',1,1,'audio.m4b','audio.m4b','audio',6000,'aac',1,0,'a',
 '[{"start_file_ms":0,"end_file_ms":2000},{"start_file_ms":2000,"end_file_ms":4000},{"start_file_ms":4000,"end_file_ms":6000}]');
 INSERT INTO book_reading_progress VALUES('dual','owner','{}',1,'old','old',1);
 INSERT INTO book_listening_progress VALUES('dual','owner','{}',1,'old','old',1);`); err != nil {
		t.Fatal(err)
	}
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	if _, err = db.ExecContext(ctx, `CREATE TABLE book_ebooks(book_id text,cache_key text);
 INSERT INTO book_ebooks VALUES('dual','text-edition');
 CREATE TABLE book_reading_history(user_id text,book_id text,spine_index int,cache_key text,block_index int,char_offset int,fraction real,completed int,legacy int);
 INSERT INTO book_reading_history VALUES('owner','dual',0,'text-edition',0,4,1,1,0),('owner','dual',1,'text-obsolete',0,3,0.75,0,0);
 CREATE TABLE book_listening_history(user_id text,book_id text,sha256 text,relative_name text,start_file_ms int,end_file_ms int,position_ms int,completed int,legacy int);
 INSERT INTO book_listening_history VALUES('owner','dual','audio','audio.m4b',4000,6000,800,0,1),
 ('owner','dual','old','audio.m4b',0,2000,1300,0,0);`); err != nil {
		t.Fatal(err)
	}
	imp := sqliteImporter{sdb: db, bookIDs: map[string]bool{"dual": true}, userIDs: map[string]bool{"owner": true}}
	if err = imp.migrateBookHistory(ctx, nil); err != nil {
		t.Fatal(err)
	}
	if len(imp.reports) != 2 || imp.reports[0].Target != 2 || imp.reports[1].Target != 2 {
		t.Fatal(imp.reports)
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if err = imp.migrateBookHistory(ctx, tx); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	type visits struct {
		Reading map[int]struct {
			Completed bool
			Fraction  float64
		}
		Listening map[int]struct {
			Completed bool
			Position  int `json:"position_ms"`
		}
		Incomplete []string
	}
	call := func(method, path, user, body string, status int) visits {
		t.Helper()
		req := httptest.NewRequest(method, "/api/v1/books/dual/"+path, strings.NewReader(body))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: user})
		req.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != status {
			t.Fatalf("%s got %d: %s", path, w.Code, w.Body)
		}
		var got visits
		if path == "chapter-progress" {
			if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil {
				t.Fatal(err)
			}
		}
		return got
	}
	history := func() visits { return call("GET", "chapter-progress", "owner", "", 200) }
	got := history()
	if len(got.Reading) != 1 || !got.Reading[0].Completed || len(got.Listening) != 1 || got.Listening[2].Position != 800 || strings.Join(got.Incomplete, ",") != "listening" {
		t.Fatal(got)
	}
	other := call("GET", "chapter-progress", "listener", "", 200)
	if len(other.Reading)+len(other.Listening)+len(other.Incomplete) != 0 {
		t.Fatal(other)
	}
	call("PUT", "reading-progress", "owner", `{"session_id":"history-reading-test","device_id":"tablet","sequence":1,"base_version":1,"spine_index":0,"block_index":0,"char_offset":1}`, 200)
	call("PUT", "listening-progress", "owner", `{"session_id":"history-listening-test","device_id":"phone","sequence":1,"base_version":1,"chapter_index":0,"chapter_position_ms":2000}`, 200)
	call("PUT", "listening-progress", "owner", `{"session_id":"history-listening-test","device_id":"phone","sequence":1,"base_version":1,"chapter_index":1,"chapter_position_ms":100}`, 200)
	call("PUT", "listening-progress", "owner", `{"session_id":"other-listening-test","device_id":"tablet","sequence":1,"base_version":1,"chapter_index":1,"chapter_position_ms":50}`, 409)
	got = history()
	if !got.Reading[0].Completed || got.Reading[0].Fraction != 0.25 || len(got.Listening) != 2 || !got.Listening[0].Completed || got.Listening[2].Position != 800 {
		t.Fatal(got)
	}
	call("DELETE", "progress?kind=listening", "owner", "", 204)
	got = history()
	if len(got.Listening)+len(got.Incomplete) != 0 || len(got.Reading) != 1 {
		t.Fatal(got)
	}
	call("DELETE", "progress", "owner", "", 204)
	call("POST", "progress/complete", "owner", "", 204)
	got = history()
	if len(got.Listening)+len(got.Reading) != 0 || strings.Join(got.Incomplete, ",") != "reading,listening" {
		t.Fatal(got)
	}
}
