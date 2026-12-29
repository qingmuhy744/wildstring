package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"github.com/jackc/pgx/v5"
)

func TestStorageReflinkProbe(t *testing.T) {
	target, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer target.Close()
	sample := storageSample{Root: t.TempDir(), Paths: []string{"missing", "sample"}}
	if err := os.WriteFile(filepath.Join(sample.Root, "sample"), []byte("original"), 0400); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		cloned bool
		err    error
		want   string
	}{
		{true, nil, "available"},
		{false, nil, "fallback"},
		{false, os.ErrPermission, "unknown"},
	} {
		got := sample.reflink(target, func(dst, src *os.File) (bool, error) {
			if _, err := dst.WriteString("temporary"); err != nil {
				t.Fatal(err)
			}
			return tc.cloned, tc.err
		})
		if got != tc.want {
			t.Fatalf("got %s, want %s", got, tc.want)
		}
		if entries, err := os.ReadDir(target.Name()); err != nil || len(entries) != 0 {
			t.Fatalf("probe left files: %v %v", entries, err)
		}
	}
}

func TestLibraryStorageCheck(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerSharing(mux)
	managed, music, ebook, audio, unindexed := t.TempDir(), t.TempDir(), t.TempDir(), t.TempDir(), t.TempDir()
	for dir, name := range map[string]string{music: "song.mp3", ebook: "novel.txt", audio: "part.m4b", unindexed: "untracked.mp3"} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte("original"), 0400); err != nil {
			t.Fatal(err)
		}
	}
	_, err := s.db.Exec(t.Context(), `
		INSERT INTO libraries(id,name) VALUES('lib','Local'),('remote','Drive'),('empty','Empty');
		INSERT INTO user_library_access(library_id,user_id,role) VALUES('lib','listener','manager');
		INSERT INTO music_library_storage(library_id,managed_root) VALUES('lib',$1);
		INSERT INTO music_sources(id,library_id,root) VALUES('song','lib',$2),('unindexed','lib',$5);
		INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status) VALUES('song','song.mp3',8,0,'imported');
		INSERT INTO drive_accounts(id,name,scope_mode,client_id) VALUES('cloud','Drive','drive.file','id');
		INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name) VALUES('remote','cloud','id','root');
		INSERT INTO book_libraries(id,name) VALUES('lib','Books');
		INSERT INTO book_sources(id,library_id,root) VALUES('text','lib',$3),('audio','lib',$4);
		INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES('novel','lib','Novel','[]','novel.txt','sha','[]',8);
		INSERT INTO book_ebook_sources VALUES('text','novel.txt',8,0,'novel');
		INSERT INTO book_audio_groups VALUES('lib','audio','.','novel');
		INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title)
		VALUES('novel',0,'part.m4b',8,0,'part.m4b','part.m4b',1,'aac',8,0,'Part')`,
		pgx.QueryExecModeSimpleProtocol, managed, music, ebook, audio, unindexed)
	if err != nil {
		t.Fatal(err)
	}
	check := func(who, library string, status int) map[string]string {
		t.Helper()
		req := httptest.NewRequest("POST", "/api/v1/sharing/"+library+"/storage/check", nil)
		req.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		req.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != status {
			t.Fatalf("%s: got %d, want %d (%s)", library, w.Code, status, w.Body)
		}
		if status != 200 {
			return nil
		}
		var response struct {
			Sources []struct {
				ID      string `json:"source_id"`
				Reflink string `json:"reflink"`
			} `json:"sources"`
		}
		decoder := json.NewDecoder(w.Body)
		decoder.DisallowUnknownFields()
		if err := decoder.Decode(&response); err != nil || response.Sources == nil {
			t.Fatalf("expected only source IDs and statuses: %v", err)
		}
		results := map[string]string{}
		for _, source := range response.Sources {
			results[source.ID] = source.Reflink
		}
		return results
	}
	check("listener", "music/lib", 403)
	check("owner", "music/missing", 404)
	check("owner", "podcast/family", 404)
	check("owner", "music/remote", 409)
	if got := check("owner", "music/empty", 200); len(got) != 0 {
		t.Fatal(got)
	}
	known := func(status string) bool { return status == "available" || status == "fallback" }
	if got := check("owner", "music/lib", 200); len(got) != 2 || !known(got["song"]) || got["unindexed"] != "unknown" {
		t.Fatal(got)
	}
	if got := check("owner", "book/lib", 200); len(got) != 2 || !known(got["audio"]) || !known(got["text"]) {
		t.Fatal(got)
	}
	if err := os.Remove(managed); err != nil {
		t.Fatal("expected an empty managed directory after probe", err)
	}
	if got := check("owner", "music/lib", 200); got["song"] != "unknown" {
		t.Fatal("unavailable configured storage", got)
	}
	if data, err := os.ReadFile(filepath.Join(music, "song.mp3")); err != nil || string(data) != "original" {
		t.Fatal("source changed", err)
	}
}
