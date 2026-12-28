package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestBookEmbeddedChaptersFixture(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_BOOK_TEST_DSN")
	if dsn == "" {
		t.Skip("requires isolated PostgreSQL fixture")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err = db.Exec(ctx, schema+serverSettingsSchema+musicSchema+booksSchema+driveSchema+agentSchema+readerSchema+agentModelSchema+agentDraftSchema+agentNotificationSchema+agentDeliverySchema); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','unused','owner') ON CONFLICT DO NOTHING`); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 day') ON CONFLICT DO NOTHING`, tokenHash("owner-token")); err != nil {
		t.Fatal(err)
	}
	temp := t.TempDir()
	source := filepath.Join(temp, "source")
	media := filepath.Join(temp, "media")
	if err = os.MkdirAll(filepath.Join(source, "Story"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(media, 0700); err != nil {
		t.Fatal(err)
	}
	metadata := filepath.Join(temp, "chapters.txt")
	if err = os.WriteFile(metadata, []byte(";FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=1000\ntitle=Opening\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=1000\nEND=3000\ntitle=Ending\n"), 0600); err != nil {
		t.Fatal(err)
	}
	audio := filepath.Join(source, "Story", "track1.m4b")
	cmd := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-i", metadata, "-map_metadata", "1", "-c:a", "aac", "-f", "ipod", audio)
	if output, e := cmd.CombinedOutput(); e != nil {
		t.Fatalf("ffmpeg: %v %s", e, output)
	}
	root, err := os.OpenRoot(media)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerBooks(mux)
	request := func(method, path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-token"})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	decode := func(w *httptest.ResponseRecorder, status int) object {
		t.Helper()
		if w.Code != status {
			t.Fatalf("status=%d want=%d: %s", w.Code, status, w.Body.String())
		}
		var v object
		if err = json.Unmarshal(w.Body.Bytes(), &v); err != nil {
			t.Fatal(err)
		}
		return v
	}
	library := decode(request("POST", "/api/v1/book-libraries", fmt.Sprintf(`{"name":"Chapters","source_roots":[%q]}`, source)), 201)["id"].(string)
	scan := decode(request("POST", "/api/v1/book-libraries/"+library+"/scan", `{}`), 200)
	if scan["added_books"] != float64(1) || scan["errors"] != float64(0) {
		t.Fatal(scan)
	}
	list := decode(request("GET", "/api/v1/books?library_id="+library, ""), 200)
	id := list["items"].([]any)[0].(map[string]any)["id"].(string)
	prefix := "/api/v1/books/" + id
	manifest := decode(request("GET", prefix+"/audiobook", ""), 200)
	chapters := manifest["chapters"].([]any)
	if len(manifest["files"].([]any)) != 1 || len(chapters) != 2 || chapters[1].(map[string]any)["file_index"] != float64(0) || chapters[1].(map[string]any)["start_file_ms"] != float64(1000) {
		t.Fatal(manifest)
	}
	progress := decode(request("PUT", prefix+"/listening-progress", `{"session_id":"synthetic-session-1","device_id":"test","base_version":0,"sequence":1,"chapter_index":1,"chapter_position_ms":500}`), 200)
	if progress["book_position_ms"] != float64(1500) {
		t.Fatal(progress)
	}
	decode(request("POST", prefix+"/bookmarks", `{"kind":"audio","chapter_index":1,"position_ms":400}`), 201)
	edit := decode(request("PATCH", prefix+"/audiobook/chapters/1", `{"title":"Corrected ending"}`), 200)
	if edit["title"] != "Corrected ending" {
		t.Fatal(edit)
	}
	sidecar, err := os.ReadFile(filepath.Join(media, "books", library, id, ".wildstring", "manifest.json"))
	if err != nil || !strings.Contains(string(sidecar), "Corrected ending") {
		t.Fatal(string(sidecar), err)
	}
	owner := user{ID: "owner", Profile: "owner", editsBooks: true}
	draftRaw, _ := json.Marshal(object{"kind": "book_curation", "title": "Chapter draft", "payload": object{"book_id": id, "chapters": []object{{"chapter_index": 1, "title": "AI ending"}}}})
	_, draft, err := s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, draftRaw)
	if err != nil {
		t.Fatal(err)
	}
	for _, step := range []string{"accept", "revert"} {
		body := `{"version":1}`
		handler := s.agentBookRevertDraft
		if step == "accept" {
			body = `{"version":1,"idempotency_key":"embedded-test"}`
			handler = s.agentBookAcceptDraft
		}
		req := httptest.NewRequest("POST", "/api/v1/agent/drafts/"+draft+"/"+step, strings.NewReader(body))
		req.SetPathValue("draft", draft)
		if err = handler(httptest.NewRecorder(), req, owner); err != nil {
			t.Fatal(err)
		}
		sidecar, err = os.ReadFile(filepath.Join(media, "books", library, id, ".wildstring", "manifest.json"))
		expected := "AI ending"
		if step == "revert" {
			expected = "Corrected ending"
		}
		if err != nil || !strings.Contains(string(sidecar), expected) {
			t.Fatal(string(sidecar), err)
		}
	}
	portable := filepath.Join(temp, "portable", "Story")
	if err = os.MkdirAll(filepath.Join(portable, ".wildstring"), 0700); err != nil {
		t.Fatal(err)
	}
	sourceAudio, err := os.ReadFile(audio)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(portable, "book.m4b"), sourceAudio, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(portable, ".wildstring", "manifest.json"), sidecar, 0600); err != nil {
		t.Fatal(err)
	}
	portableLibrary := decode(request("POST", "/api/v1/book-libraries", fmt.Sprintf(`{"name":"Portable","source_roots":[%q]}`, filepath.Dir(portable))), 201)["id"].(string)
	portableScan := decode(request("POST", "/api/v1/book-libraries/"+portableLibrary+"/scan", `{}`), 200)
	if portableScan["sidecars_applied"] != float64(1) {
		t.Fatal(portableScan)
	}
	portableBooks := decode(request("GET", "/api/v1/books?library_id="+portableLibrary, ""), 200)
	portableID := portableBooks["items"].([]any)[0].(map[string]any)["id"].(string)
	portableManifest := decode(request("GET", "/api/v1/books/"+portableID+"/audiobook", ""), 200)
	if portableManifest["chapters"].([]any)[1].(map[string]any)["title"] != "Corrected ending" {
		t.Fatal(portableManifest)
	}
	rangeReq := httptest.NewRequest("GET", prefix+"/audiobook/files/0/stream", nil)
	rangeReq.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-token"})
	rangeReq.Header.Set("Range", "bytes=0-15")
	rangeRes := httptest.NewRecorder()
	mux.ServeHTTP(rangeRes, rangeReq)
	if rangeRes.Code != http.StatusPartialContent || rangeRes.Body.Len() != 16 {
		t.Fatal(rangeRes.Code, rangeRes.Body.Len())
	}
	second := filepath.Join(source, "Story", "track2.mp3")
	cmd = exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=600:duration=1", "-f", "mp3", second)
	if out, e := cmd.CombinedOutput(); e != nil {
		t.Fatalf("ffmpeg: %v %s", e, out)
	}
	scan = decode(request("POST", "/api/v1/book-libraries/"+library+"/scan", `{}`), 200)
	if scan["errors"] != float64(0) {
		t.Fatal(scan)
	}
	reordered := decode(request("POST", prefix+"/audiobook/files/reorder", `{"file_indices":[1,0]}`), 200)
	if len(reordered["chapters"].([]any)) != 3 {
		t.Fatal(reordered)
	}
	progress = decode(request("GET", prefix+"/listening-progress", ""), 200)
	if progress["chapter_index"] != float64(2) || progress["chapter_position_ms"] != float64(500) {
		t.Fatal(progress)
	}
	marks := decode(request("GET", prefix+"/bookmarks", ""), 200)["items"].([]any)
	if marks[0].(map[string]any)["chapter_index"] != float64(2) {
		t.Fatal(marks)
	}
	reset := decode(request("POST", prefix+"/audiobook/chapters/reset-from-tracks", `{}`), 200)
	if len(reset["chapters"].([]any)) != 2 {
		t.Fatal(reset)
	}
	progress = decode(request("GET", prefix+"/listening-progress", ""), 200)
	if progress["chapter_index"] != float64(1) || progress["chapter_position_ms"] != float64(1500) {
		t.Fatal(progress)
	}
	marks = decode(request("GET", prefix+"/bookmarks", ""), 200)["items"].([]any)
	if marks[0].(map[string]any)["chapter_index"] != float64(1) || marks[0].(map[string]any)["position_ms"] != float64(1400) {
		t.Fatal(marks)
	}
}
