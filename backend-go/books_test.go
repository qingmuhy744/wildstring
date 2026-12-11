package main

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"

	"errors"
	"github.com/jackc/pgx/v5/pgxpool"
	"strings"
	"testing"
)

func syntheticEPUB(t *testing.T, extra map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	z := zip.NewWriter(&buf)
	entries := map[string]string{
		"OEBPS/":                 "",
		"META-INF/container.xml": `<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>`,
		"OEBPS/book.opf":         `<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>虚构的书</dc:title><dc:creator>测试作者</dc:creator></metadata><manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="chapter"/></spine></package>`,
		"OEBPS/chapter.xhtml":    `<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Hidden title</title></head><body><h1>第一章</h1><p>正文 <strong>内容</strong>。</p><script>untrusted()</script><iframe>hidden</iframe></body></html>`,
	}
	for name, value := range extra {
		entries[name] = value
	}
	for name, value := range entries {
		f, err := z.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = f.Write([]byte(value)); err != nil {
			t.Fatal(err)
		}
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}
func TestBookEPUBTextAndSanitization(t *testing.T) {
	title, authors, chapters, err := parseBookEPUB(syntheticEPUB(t, nil))
	if err != nil {
		t.Fatal(err)
	}
	if title != "虚构的书" || len(authors) != 1 || authors[0] != "测试作者" || len(chapters) != 1 || chapters[0].Title != "第一章" {
		t.Fatalf("unexpected metadata: %q %v %+v", title, authors, chapters)
	}
	blocks := chapters[0].Blocks
	if len(blocks) != 2 || blocks[1].Text != "正文 内容。" || blocks[1].CharLen != 6 {
		t.Fatalf("unexpected blocks: %+v", blocks)
	}
	for _, b := range blocks {
		if strings.Contains(b.Text, "hidden") || strings.Contains(b.Text, "untrusted") {
			t.Fatalf("unsafe content: %+v", b)
		}
	}
}
func TestBookEPUBRejectsAudioAndMalformed(t *testing.T) {
	for _, fixture := range [][]byte{syntheticEPUB(t, map[string]string{"OEBPS/track.mp3": "fake"}), []byte("not a zip")} {
		_, _, _, err := parseBookEPUB(fixture)
		var problem apiError
		if !errors.As(err, &problem) || problem.status != 422 {
			t.Fatalf("expected 422, got %v", err)
		}
	}
}

func TestBookHTTPFixture(t *testing.T) {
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
	if _, err = db.Exec(ctx, schema+booksSchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','unused','owner'),('reader','reader','unused','listener') ON CONFLICT DO NOTHING`)
	if err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 day'),($2,'reader',now()+interval '1 day') ON CONFLICT DO NOTHING`, tokenHash("owner-token"), tokenHash("reader-token"))
	if err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerBooks(mux)
	request := func(method, url, who, content string, body io.Reader) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, url, body)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who + "-token"})
		r.Header.Set("X-Wildstring-Client", "web")
		if content != "" {
			r.Header.Set("Content-Type", content)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	decode := func(w *httptest.ResponseRecorder, status int) object {
		t.Helper()
		if w.Code != status {
			t.Fatalf("status=%d want=%d body=%s", w.Code, status, w.Body.String())
		}
		var value object
		if err := json.Unmarshal(w.Body.Bytes(), &value); err != nil {
			t.Fatal(err)
		}
		return value
	}
	jsonreq := func(method, url, who, body string) *httptest.ResponseRecorder {
		return request(method, url, who, "application/json", strings.NewReader(body))
	}
	lib := decode(jsonreq("POST", "/api/v1/book-libraries", "owner", `{"name":"合成书库","default_access":"restricted","source_roots":[],"paused_source_roots":[],"storage_mode":"copy","external_metadata_mode":"sanitized","ignore_patterns":[]}`), 201)["id"].(string)
	var body bytes.Buffer
	form := multipart.NewWriter(&body)
	part, err := form.CreateFormFile("file", "test.epub")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = part.Write(syntheticEPUB(t, nil)); err != nil {
		t.Fatal(err)
	}
	if err = form.WriteField("library_id", lib); err != nil {
		t.Fatal(err)
	}
	if err = form.Close(); err != nil {
		t.Fatal(err)
	}
	id := decode(request("POST", "/api/v1/books/upload", "owner", form.FormDataContentType(), &body), 201)["id"].(string)
	prefix := "/api/v1/books/" + id

	var txtBody bytes.Buffer
	txtForm := multipart.NewWriter(&txtBody)
	txtPart, err := txtForm.CreateFormFile("file", "Fixture.txt")
	if err != nil {
		t.Fatal(err)
	}
	txtData := []byte("前置说明\n第一章 新篇\n正文内容\n")
	if _, err = txtPart.Write(txtData); err != nil {
		t.Fatal(err)
	}
	if err = txtForm.WriteField("library_id", lib); err != nil {
		t.Fatal(err)
	}
	if err = txtForm.Close(); err != nil {
		t.Fatal(err)
	}
	txtID := decode(request("POST", "/api/v1/books/upload", "owner", txtForm.FormDataContentType(), &txtBody), 201)["id"].(string)
	txtPrefix := "/api/v1/books/" + txtID
	txtDetail := decode(request("GET", txtPrefix, "owner", "", nil), 200)
	if txtDetail["ebook_summary"].(map[string]any)["format"] != "txt" {
		t.Fatal(txtDetail)
	}
	txtManifest := decode(request("GET", txtPrefix+"/ebook/manifest", "owner", "", nil), 200)
	if txtManifest["format"] != "txt" || len(txtManifest["chapters"].([]any)) != 2 {
		t.Fatal(txtManifest)
	}
	txtChapter := decode(request("GET", txtPrefix+"/ebook/chapters/1", "owner", "", nil), 200)
	if len(txtChapter["blocks"].([]any)) != 2 {
		t.Fatal(txtChapter)
	}
	txtProgress := `{"session_id":"txt-session-123456","device_id":"synthetic","base_version":0,"sequence":1,"spine_index":1,"block_index":1,"char_offset":2}`
	decode(jsonreq("PUT", txtPrefix+"/reading-progress", "owner", txtProgress), 200)
	txtDownload := request("GET", txtPrefix+"/ebook/download", "owner", "", nil)
	if txtDownload.Code != 200 || !bytes.Equal(txtDownload.Body.Bytes(), txtData) || txtDownload.Header().Get("Content-Type") != "text/plain" {
		t.Fatal("TXT download mismatch")
	}
	decode(request("GET", prefix, "reader", "", nil), 404)
	decode(jsonreq("PUT", "/api/v1/book-libraries/"+lib+"/access/reader", "owner", `{"granted":true}`), 200)
	detail := decode(request("GET", prefix, "reader", "", nil), 200)
	if detail["title"] != "虚构的书" {
		t.Fatal(detail)
	}
	chapter := decode(request("GET", prefix+"/ebook/chapters/0", "reader", "", nil), 200)
	if len(chapter["blocks"].([]any)) != 2 {
		t.Fatal(chapter)
	}
	decode(request("GET", prefix+"/ebook/manifest", "reader", "", nil), 200)
	state := `{"session_id":"1234567890123456","device_id":"synthetic","base_version":0,"sequence":1,"spine_index":0,"block_index":1,"char_offset":2}`
	decode(jsonreq("PUT", prefix+"/reading-progress", "reader", state), 200)
	initial := decode(request("GET", prefix+"/reading-progress", "owner", "", nil), 200)
	if initial["version"] != float64(0) {
		t.Fatal(initial)
	}
	conflict := `{"session_id":"another-session-1","device_id":"other","base_version":0,"sequence":1,"spine_index":0,"block_index":1,"char_offset":2}`
	decode(jsonreq("PUT", prefix+"/reading-progress", "reader", conflict), 409)
	mark := decode(jsonreq("POST", prefix+"/bookmarks", "reader", `{"kind":"ebook","spine_index":0,"block_index":1,"char_offset":2,"excerpt":"正文"}`), 201)
	ownerMarks := decode(request("GET", prefix+"/bookmarks", "owner", "", nil), 200)
	if len(ownerMarks["items"].([]any)) != 0 {
		t.Fatal(ownerMarks)
	}
	if w := request("DELETE", prefix+"/bookmarks/"+mark["id"].(string), "reader", "", nil); w.Code != 204 {
		t.Fatalf("delete: %d", w.Code)
	}

	annotation := decode(jsonreq("POST", prefix+"/annotations", "reader", `{"spine_index":0,"start_block_index":1,"start_char_offset":0,"end_block_index":1,"end_char_offset":2,"selected_text":"正文","color":"amber"}`), 201)
	own := decode(request("GET", prefix+"/annotations", "reader", "", nil), 200)
	other := decode(request("GET", prefix+"/annotations", "owner", "", nil), 200)
	if len(own["items"].([]any)) != 1 || len(other["items"].([]any)) != 0 {
		t.Fatal(own, other)
	}
	if w := request("DELETE", prefix+"/annotations/"+annotation["id"].(string), "reader", "", nil); w.Code != 204 {
		t.Fatalf("annotation delete: %d", w.Code)
	}
	r := httptest.NewRequest("GET", prefix+"/ebook/download", nil)
	r.AddCookie(&http.Cookie{Name: cookieName, Value: "reader-token"})
	r.Header.Set("Range", "bytes=0-9")
	response := httptest.NewRecorder()
	mux.ServeHTTP(response, r)
	if response.Code != 206 || response.Body.Len() != 10 {
		t.Fatalf("download range: %d %d", response.Code, response.Body.Len())
	}
	decode(jsonreq("PUT", "/api/v1/book-libraries/"+lib+"/access/reader", "owner", `{"granted":false}`), 200)
	decode(request("GET", prefix+"/ebook/manifest", "reader", "", nil), 404)
}
