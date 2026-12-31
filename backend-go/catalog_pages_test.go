package main

import (
	"encoding/json"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
)

type catalogTestPage struct {
	Resume object `json:"resume_book"`
	Items  []object
	Total  int
	More   bool `json:"has_more"`
}

func readCatalogPage(t *testing.T, s *server, handler actorHandler, path string, calls int64) catalogTestPage {
	t.Helper()
	before := s.db.Stat().AcquireCount()
	w := httptest.NewRecorder()
	if err := handler(w, httptest.NewRequest("GET", path, nil), user{ID: "u", Profile: "user"}); err != nil {
		t.Fatal(path, err)
	}
	if got := s.db.Stat().AcquireCount() - before; got > calls {
		t.Fatalf("%s took %d database calls, want at most %d", path, got, calls)
	}
	var result catalogTestPage
	if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil || result.Items == nil {
		t.Fatal(path, w.Body.String(), err)
	}
	return result
}

func TestPlaylistAndAlbumPages(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES ('u','u','x','user'),('other','other','x','user');
	INSERT INTO libraries(id,name) VALUES ('l','Library'),('h','Hidden'),('x','Private');
	INSERT INTO user_library_access(user_id,library_id,displayed) VALUES ('u','l',true),('u','h',false);
	INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
	('a','l','a',1,1,'a','hit','{"album":"First","album_id":"one","album_sort_key":"a","status":"available","duration_ms":10,"genres":[" Pop ","Jazz"],"tags":["A"," B "]}'),
	('b','l','b',1,1,'b','','{"album":"First","album_id":"one","album_sort_key":"a","status":"available","duration_ms":20,"genres":["Pop"," "],"tags":["C","A"]}'),
	('c','l','c',1,1,'c','','{"album":"First","album_id":"one","status":"missing","duration_ms":30,"genres":["Rock"]}'),
	('d','l','d',1,1,'d','','{"album":"Last","album_id":"two","album_sort_key":"b","status":"available","duration_ms":40,"tags":null}'),
	('h','h','h',1,1,'h','','{"album":"First","album_id":"one","status":"available","duration_ms":50,"tags":["Hidden"]}'),
	('x','x','x',1,1,'x','','{"album":"First","album_id":"one","status":"available","duration_ms":60,"tags":["Private"]}');
	UPDATE tracks SET cover_path='same.jpg' WHERE id IN ('a','b','h','x');
	INSERT INTO user_track_state(user_id,track_id,loved) VALUES ('u','h',true),('u','x',true),('u','c',true),('other','b',true);
	INSERT INTO playlists(id,user_id,name,kind,definition) VALUES ('p','u','Mix','manual',NULL),('q','u','Empty','manual',NULL),
	('s','u','Smart','smart','{"all":[{"is":{"loved":true}}]}'),('x','other','Private','manual',NULL);
	INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES ('p','a',1),('p','c',2),('p','x',3);`); err != nil {
		t.Fatal(err)
	}
	lists := readCatalogPage(t, s, s.playlists, "/playlists?limit=3", 1)
	if lists.Total != 4 || len(lists.Items) != 3 || lists.Items[0]["id"] != "favorites-u" || lists.Items[0]["name"] != "我喜欢" ||
		lists.Items[0]["duration_ms"] != float64(50) ||
		lists.Items[1]["id"] != "p" || lists.Items[1]["cover_track_id"] != "a" || lists.Items[1]["track_count"] != float64(1) ||
		lists.Items[2]["id"] != "q" || lists.Items[2]["cover_track_id"] != nil || lists.Items[2]["duration_ms"] != float64(0) {
		t.Fatal(lists)
	}
	lists = readCatalogPage(t, s, s.playlists, "/playlists?include_unavailable=true", 2)
	if len(lists.Items) != 4 || lists.Items[0]["duration_ms"] != float64(80) || lists.Items[1]["duration_ms"] != float64(40) ||
		lists.Items[3]["kind"] != "smart" || lists.Items[3]["definition"] == nil || lists.Items[3]["track_count"] != float64(0) {
		t.Fatal(lists)
	}
	var created, updated string
	if err := s.db.QueryRow(ctx, `SELECT to_jsonb(created_at)#>>'{}',to_jsonb(updated_at)#>>'{}' FROM playlists WHERE id='p'`).Scan(&created, &updated); err != nil {
		t.Fatal(err)
	}
	if lists.Items[1]["created_at"] != created || lists.Items[1]["updated_at"] != updated ||
		!strings.HasSuffix(lists.Items[3]["created_at"].(string), "Z") || !strings.HasSuffix(lists.Items[3]["updated_at"].(string), "Z") {
		t.Fatal(lists)
	}
	if empty := readCatalogPage(t, s, s.playlists, "/playlists?q=mix&offset=1", 1); empty.Total != 1 || len(empty.Items) != 0 {
		t.Fatal(empty)
	}
	albums := readCatalogPage(t, s, s.albums, "/albums", 1)
	tracks := readCatalogPage(t, s, s.tracks, "/tracks?q=hit", 1)
	cover := tracks.Items[0]["cover_id"]
	if cover == nil || albums.Items[0]["cover_id"] != cover || lists.Items[1]["cover_id"] != cover ||
		lists.Items[0]["cover_id"] == cover || albums.Items[1]["cover_id"] != nil {
		t.Fatal("cover identity must follow the selected track and remain library-scoped", albums, lists)
	}
	if albums.Total != 2 || len(albums.Items) != 2 || albums.Items[0]["id"] != "one" ||
		!slices.Equal(albums.Items[0]["genres"].([]any), []any{"Jazz", "Pop"}) ||
		!slices.Equal(albums.Items[0]["tags"].([]any), []any{"A", "B", "C"}) ||
		len(albums.Items[1]["genres"].([]any)) != 0 || len(albums.Items[1]["tags"].([]any)) != 0 {
		t.Fatal(albums)
	}
	r := httptest.NewRequest("GET", "/albums/one", nil)
	r.SetPathValue("album", "one")
	w := httptest.NewRecorder()
	if err := s.album(w, r, user{ID: "u", Profile: "user"}); err != nil {
		t.Fatal(err)
	}
	var detail object
	if err := json.Unmarshal(w.Body.Bytes(), &detail); err != nil ||
		!slices.Equal(detail["tags"].([]any), albums.Items[0]["tags"].([]any)) ||
		!slices.Equal(detail["genres"].([]any), albums.Items[0]["genres"].([]any)) {
		t.Fatal(w.Body.String(), err)
	}
	albums = readCatalogPage(t, s, s.albums, "/albums?q=hit&include_unavailable=true", 1)
	if albums.Total != 1 || albums.Items[0]["track_count"] != float64(3) || !slices.Equal(albums.Items[0]["genres"].([]any), []any{"Jazz", "Pop", "Rock"}) {
		t.Fatal(albums)
	}
}

func TestBookPagesWithMixedProgress(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES ('u','u','x','user'),('other','other','x','user');
	INSERT INTO book_libraries(id,name) VALUES ('b','Books'),('h','Hidden');
	INSERT INTO book_library_grants(library_id,user_id,displayed) VALUES ('b','u',true),('b','other',true),('h','u',false);
	INSERT INTO books(id,library_id,title,path,sha256,authors,chapters,total_chars,extra_metadata) VALUES
	('a','b','Alpha','a.txt','a','[]','[]',0,'{"series_name":"Straße","series_index":1}'),
	('b','b','Beta','','b','[]','[]',0,'{"series_name":"STRASSE"}'),
	('c','b','Gamma','c.txt','c','[]','[]',0,'{"series_name":"ABC"}'),
	('d','b','Delta','','d','[]','[]',0,'{}'),
	('h','h','Hidden','h.txt','h','[]','[]',0,'{}');
	INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,embedded_chapters) VALUES
	('a',0,'a',1,1,'a','a',5000,'mp3',1,0,'One','[]'),('a',1,'a2',1,1,'a2','a2',3000,'aac',1,5000,'Two','[{"title":"Part 1"},{"title":"Part 2"}]'),
	('b',0,'b',1,1,'b','b',4000,'aac',1,0,'Book B','[]'),('d',0,'d',1,1,'d','d',5000,'mp3',1,0,'Book D','[]');
	INSERT INTO book_reading_progress VALUES ('a','u','{"updated_at":2,"completed":true}',1,'s','d',1),
	('c','u','{"updated_at":4,"completed":false}',1,'s','d',1);
	INSERT INTO book_listening_progress VALUES ('a','u','{"chapter_index":2,"updated_at":4,"completed":false}',1,'s','d',1),
	('a','other','{"chapter_index":0,"updated_at":8,"completed":true}',1,'s','d',1),
	('b','u','{"chapter_index":0,"updated_at":1,"completed":true}',1,'s','d',1),
	('d','u','{"chapter_index":3,"updated_at":9,"completed":false}',1,'s','d',1);`); err != nil {
		t.Fatal(err)
	}
	books := readCatalogPage(t, s, s.books, "/books", 3)
	if books.Total != 4 || len(books.Items) != 4 || books.Items[0]["id"] != "a" || books.Items[0]["resume_kind"] != "listening" ||
		remoteObject(books.Items[0]["listening_progress"])["chapter_title"] != "Part 2" ||
		remoteObject(books.Items[0]["audiobook_summary"])["codec_summary"] != "mixed" ||
		books.Items[1]["id"] != "c" || books.Items[2]["id"] != "b" || books.Items[3]["id"] != "d" || books.Items[3]["listening_progress"] != nil {
		t.Fatal(books)
	}
	for _, tc := range []struct {
		query, id string
		total     int
		more      bool
	}{
		{"?progress_status=in_progress&limit=1&offset=1", "c", 2, false},
		{"?progress_status=finished&format=audio", "b", 1, false},
		{"?progress_status=unread&format=audiobook", "d", 1, false},
		{"?series_name=strasse&limit=1", "b", 2, true},
		{"?format=ebook&offset=3", "", 2, false},
	} {
		got := readCatalogPage(t, s, s.books, "/books"+tc.query, 3)
		if got.Total != tc.total || got.More != tc.more || (tc.id == "" && len(got.Items) != 0) || (tc.id != "" && (len(got.Items) != 1 || got.Items[0]["id"] != tc.id)) {
			t.Fatal(tc.query, got)
		}
	}
	series := readCatalogPage(t, s, s.bookSeries, "/books/series?limit=1", 3)
	if series.Total != 2 || !series.More || len(series.Items) != 1 || series.Items[0]["series_name"] != "ABC" {
		t.Fatal(series)
	}
	grouped := readCatalogPage(t, s, s.books, "/books?group_by_series=true&limit=1", 3)
	if grouped.Resume["id"] != "a" || grouped.Resume["resume_kind"] != "listening" ||
		grouped.Total != 3 || !grouped.More || len(grouped.Items) != 1 || grouped.Items[0]["book_count"] != float64(2) ||
		!slices.Equal(grouped.Items[0]["sample_titles"].([]any), []any{"Beta", "Alpha"}) {
		t.Fatal(grouped)
	}
}
