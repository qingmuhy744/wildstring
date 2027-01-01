package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func syntheticEPUB(t testing.TB, extra map[string]string) []byte {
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
	title, authors, chapters, _, err := parseBookEPUBFull(syntheticEPUB(t, nil))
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
		_, _, _, _, err := parseBookEPUBFull(fixture)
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
	if _, err = db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','unused','owner'),('reader','reader','unused','user') ON CONFLICT DO NOTHING`)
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
	stopBackground := s.startBackground()
	defer stopBackground()
	mux := http.NewServeMux()
	s.registerBooks(mux)
	s.registerSharing(mux)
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
	lib := decode(jsonreq("POST", "/api/v1/book-libraries", "owner", `{"name":"合成书库","source_roots":[],"paused_source_roots":[],"storage_mode":"copy","external_metadata_mode":"sanitized","ignore_patterns":[]}`), 201)["id"].(string)
	var imageData bytes.Buffer
	imageDoc := image.NewRGBA(image.Rect(0, 0, 2, 2))
	if err = png.Encode(&imageData, imageDoc); err != nil {
		t.Fatal(err)
	}
	rich := syntheticEPUB(t, map[string]string{"OEBPS/picture.png": imageData.String(), "OEBPS/chapter.xhtml": `<html><body><p>Text <b>bold</b>.</p><img src="picture.png"/></body></html>`})
	var richBody bytes.Buffer
	richForm := multipart.NewWriter(&richBody)
	richFile, err := richForm.CreateFormFile("file", "rich.epub")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = richFile.Write(rich); err != nil {
		t.Fatal(err)
	}
	if err = richForm.Close(); err != nil {
		t.Fatal(err)
	}
	decode(request("POST", "/api/v1/books?library_id=missing", "owner", richForm.FormDataContentType(), bytes.NewReader(richBody.Bytes())), 404)
	richID := decode(request("POST", "/api/v1/books?library_id="+lib, "owner", richForm.FormDataContentType(), &richBody), 201)["id"].(string)
	assetPath := "/api/v1/books/" + richID + "/ebook/assets/0.jpg"
	asset := request("GET", assetPath, "owner", "", nil)
	if asset.Code != 200 || asset.Header().Get("Content-Type") != "image/jpeg" {
		t.Fatalf("embedded asset: %d", asset.Code)
	}
	decode(request("GET", assetPath, "reader", "", nil), 404)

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
	id := decode(request("POST", "/api/v1/books", "owner", form.FormDataContentType(), &body), 201)["id"].(string)
	prefix := "/api/v1/books/" + id
	s.providerTransport = contractTransport(func(req *http.Request) (*http.Response, error) {
		payload := `{}`
		switch req.URL.Hostname() {
		case "itunes.apple.com":
			payload = `{"results":[{"trackId":1,"trackName":"Apple","artistName":"Fixture"}]}`
		case "openlibrary.org":
			payload = `{"docs":[{"key":"/works/1","title":"Open","author_name":["Fixture"]}]}`
		case "www.googleapis.com":
			payload = `{"items":[{"id":"2","volumeInfo":{"title":"Google"}}]}`
		default:
			t.Fatalf("unexpected provider %s", req.URL.Hostname())
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(payload)), Request: req}, nil
	})
	if _, err = db.Exec(ctx, `UPDATE book_metadata_settings SET itunes=true,openlibrary=true,google_books=false WHERE id=1`); err != nil {
		t.Fatal(err)
	}
	sources := decode(request("GET", "/api/v1/books/metadata/sources", "owner", "", nil), 200)
	if len(sources["items"].([]any)) != 2 {
		t.Fatal(sources)
	}
	search := decode(request("GET", prefix+"/metadata/search?q=Fixture", "owner", "", nil), 200)
	if len(search["items"].([]any)) != 2 {
		t.Fatal(search)
	}
	decode(request("GET", prefix+"/metadata/search?sources=google_books", "owner", "", nil), 422)
	decode(jsonreq("PUT", "/api/v1/books/metadata/sources", "owner", `{"google_books":true}`), 200)
	search = decode(request("GET", prefix+"/metadata/search?provider=google_books", "owner", "", nil), 200)
	if search["items"].([]any)[0].(map[string]any)["fields"].(map[string]any)["title"] != "Google" {
		t.Fatal(search)
	}
	if _, err = db.Exec(ctx, `UPDATE book_metadata_settings SET itunes=true,openlibrary=true,google_books=false WHERE id=1`); err != nil {
		t.Fatal(err)
	}

	owner := user{ID: "owner", Profile: "owner", editsBooks: true}
	makeBatch := func() string {
		raw, _ := json.Marshal(object{"kind": "book_curation_batch", "title": "Fixture batch", "payload": object{"items": []object{{"book_id": richID, "metadata": object{"publisher": "Batch A"}}, {"book_id": id, "metadata": object{"publisher": "Batch B"}}}}})
		_, draft, e := s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, raw)
		if e != nil {
			t.Fatal(e)
		}
		return draft
	}
	perform := func(draft, step string) error {
		body := `{"version":1}`
		handler := s.agentBookRevertDraft
		if step == "accept" {
			var digest string
			if e := db.QueryRow(ctx, `SELECT preview_digest FROM go_agent_book_drafts WHERE id=$1`, draft).Scan(&digest); e != nil {
				t.Fatal(e)
			}
			data, _ := json.Marshal(object{"version": 1, "idempotency_key": "batch-test", "preview_digest": digest})
			body = string(data)
			handler = s.agentBookAcceptDraft
		}
		req := httptest.NewRequest("POST", "/api/v1/agent/drafts/"+draft+"/"+step, strings.NewReader(body))
		req.SetPathValue("draft", draft)
		return handler(httptest.NewRecorder(), req, owner)
	}
	staleBatch := makeBatch()
	if _, err = db.Exec(ctx, `UPDATE books SET metadata_version=metadata_version+1 WHERE id=$1`, id); err != nil {
		t.Fatal(err)
	}
	if e := perform(staleBatch, "accept"); e == nil {
		t.Fatal("stale batch unexpectedly applied")
	}
	untouched := decode(request("GET", "/api/v1/books/"+richID+"/metadata", "owner", "", nil), 200)
	if untouched["publisher"] != nil {
		t.Fatal(untouched)
	}
	batchDraft := makeBatch()
	if e := perform(batchDraft, "accept"); e != nil {
		t.Fatal(e)
	}
	firstBatch := decode(request("GET", "/api/v1/books/"+richID+"/metadata", "owner", "", nil), 200)
	secondBatch := decode(request("GET", prefix+"/metadata", "owner", "", nil), 200)
	if firstBatch["publisher"] != "Batch A" || secondBatch["publisher"] != "Batch B" {
		t.Fatal(firstBatch, secondBatch)
	}
	if e := perform(batchDraft, "revert"); e != nil {
		t.Fatal(e)
	}
	firstBatch = decode(request("GET", "/api/v1/books/"+richID+"/metadata", "owner", "", nil), 200)
	secondBatch = decode(request("GET", prefix+"/metadata", "owner", "", nil), 200)
	if firstBatch["publisher"] != nil || secondBatch["publisher"] != nil {
		t.Fatal(firstBatch, secondBatch)
	}
	sourceID := "fixture-intake-" + lib
	if _, err = db.Exec(ctx, `INSERT INTO book_sources(id,library_id,root) VALUES($1,$2,$3)`, sourceID, lib, "/synthetic/"+lib); err != nil {
		t.Fatal(err)
	}
	for _, entry := range []struct{ id, book, path string }{{"skip-a-" + lib, richID, "a.txt"}, {"skip-b-" + lib, id, "b.txt"}} {
		if _, err = db.Exec(ctx, `INSERT INTO book_skipped_files(id,library_id,source_id,book_id,relative_path,source_size,source_mtime_ns,reason) VALUES($1,$2,$3,$4,$5,1,1,'short_text')`, entry.id, lib, sourceID, entry.book, entry.path); err != nil {
			t.Fatal(err)
		}
	}
	patternPayload := object{"kind": "book_curation_batch", "title": "Pattern batch", "payload": object{"items": []object{{"book_id": richID, "skipped_files": []object{{"item_id": "skip-a-" + lib, "action": "ignore", "add_pattern": "a.txt"}}}, {"book_id": id, "skipped_files": []object{{"item_id": "skip-b-" + lib, "action": "ignore", "add_pattern": "b.txt"}}}}}}
	patternRaw, _ := json.Marshal(patternPayload)
	_, patternDraft, err := s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, patternRaw)
	if err != nil {
		t.Fatal(err)
	}
	if e := perform(patternDraft, "accept"); e != nil {
		t.Fatal(e)
	}
	var patterns []string
	if err = db.QueryRow(ctx, `SELECT ignore_patterns FROM book_libraries WHERE id=$1`, lib).Scan(&patterns); err != nil || len(patterns) != 2 {
		t.Fatal(patterns, err)
	}
	var ignored int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM book_skipped_files WHERE library_id=$1 AND status='ignored'`, lib).Scan(&ignored); err != nil || ignored != 2 {
		t.Fatal(ignored, err)
	}
	if e := perform(patternDraft, "revert"); e != nil {
		t.Fatal(e)
	}
	if err = db.QueryRow(ctx, `SELECT ignore_patterns FROM book_libraries WHERE id=$1`, lib).Scan(&patterns); err != nil || len(patterns) != 0 {
		t.Fatal(patterns, err)
	}
	otherLib := decode(jsonreq("POST", "/api/v1/book-libraries", "owner", `{"name":"Second fixture"}`), 201)["id"].(string)
	otherBook := "cross-lib-" + lib
	if _, err = db.Exec(ctx, `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) SELECT $1,$2,title,authors,path,sha256,chapters,total_chars FROM books WHERE id=$3`, otherBook, otherLib, richID); err != nil {
		t.Fatal(err)
	}
	crossRaw, _ := json.Marshal(object{"kind": "book_curation_batch", "title": "Cross library", "payload": object{"items": []object{{"book_id": richID, "metadata": object{"publisher": "First"}}, {"book_id": otherBook, "metadata": object{"publisher": "Second"}}}}})
	if _, _, err = s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, crossRaw); err != failure(422, "library_required") {
		t.Fatalf("cross-library draft: %v", err)
	}
	// A pre-upgrade draft must stay hidden when the author loses one library.
	crossDraft := "legacy-" + lib
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_book_drafts(id,user_id,kind,title,payload,before_values,evidence)
		VALUES($1,'owner','book_curation_batch','Legacy','{}',jsonb_build_object('items',jsonb_build_array(
			jsonb_build_object('library_id',$2::text),jsonb_build_object('library_id',$3::text))),'[]')`, crossDraft, lib, otherLib); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `DELETE FROM book_library_grants WHERE library_id=$1 AND user_id='owner'`, otherLib); err != nil {
		t.Fatal(err)
	}
	if _, err = s.agentBookDraft(ctx, owner, crossDraft); err != failure(404, "draft_not_found") {
		t.Fatalf("partially visible batch returned %v", err)
	}
	if _, err = s.agentBookDraft(ctx, owner, patternDraft); err != nil {
		t.Fatal(err)
	}
	list := httptest.NewRecorder()
	if err = s.agentDrafts(list, httptest.NewRequest("GET", "/api/v1/agent/drafts", nil), owner); err != nil {
		t.Fatal(err)
	}
	drafts := decode(list, 200)
	if strings.Contains(list.Body.String(), crossDraft) || !strings.Contains(list.Body.String(), patternDraft) || int(drafts["total"].(float64)) != len(drafts["items"].([]any)) {
		t.Fatal("draft list or count includes a revoked library")
	}
	patchDraft := makeBatch()
	var oldPreview string
	if err = db.QueryRow(ctx, `SELECT preview_digest FROM go_agent_book_drafts WHERE id=$1`, patchDraft).Scan(&oldPreview); err != nil {
		t.Fatal(err)
	}
	approveBody, _ := json.Marshal(object{"version": 1, "preview_digest": oldPreview})
	approveReq := httptest.NewRequest("POST", "/api/v1/agent/drafts/"+patchDraft+"/approve", bytes.NewReader(approveBody))
	approveReq.SetPathValue("draft", patchDraft)
	if err = s.agentBookApproveDraft(httptest.NewRecorder(), approveReq, owner); err != nil {
		t.Fatal(err)
	}
	patchBody, _ := json.Marshal(object{"version": 1, "title": "Edited batch", "payload": object{"items": []object{{"book_id": richID, "metadata": object{"publisher": "Edited A"}}, {"book_id": id, "metadata": object{"publisher": "Edited B"}}}}})
	patchReq := httptest.NewRequest("PATCH", "/api/v1/agent/drafts/"+patchDraft, bytes.NewReader(patchBody))
	patchReq.SetPathValue("draft", patchDraft)
	patchRes := httptest.NewRecorder()
	if err = s.agentBookPatchDraft(patchRes, patchReq, owner); err != nil {
		t.Fatal(err)
	}
	patched := decode(patchRes, 200)
	if patched["version"] != float64(2) || patched["status"] != "pending" || patched["approved_version"] != nil || patched["preview_digest"] == oldPreview {
		t.Fatal(patched)
	}
	stalePatchReq := httptest.NewRequest("PATCH", "/api/v1/agent/drafts/"+patchDraft, bytes.NewReader(patchBody))
	stalePatchReq.SetPathValue("draft", patchDraft)
	if err = s.agentBookPatchDraft(httptest.NewRecorder(), stalePatchReq, owner); err == nil {
		t.Fatal("stale patch accepted")
	}
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		body, _ := io.ReadAll(req.Body)
		var content string
		if strings.Contains(string(body), "items array") {
			data, _ := json.Marshal(object{"items": []object{{"book_id": richID, "metadata": object{"publisher": "AI publisher"}}, {"book_id": id, "metadata": object{"language": "en"}}}})
			content = string(data)
		} else if strings.Contains(string(body), "proposed_rules") {
			content = `{"proposed_rules":{"series_aliases":{"a":"b"},"noise_words":[]},"book_ids":[]}`
		} else {
			content = `{"metadata":{"publisher":"AI publisher"}}`
		}
		_ = json.NewEncoder(w).Encode(object{"choices": []object{{"message": object{"role": "assistant", "content": content}}}})
	}))
	defer model.Close()
	connection := "fixture-model-" + lib
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_connections(id,background_allowed,name,base_url,model,timeout,daily_call_budget,enabled,options) VALUES($1,true,'Fixture',$2,'mock',5,10,true,$3)`, connection, model.URL, object{"protocol": "chat_completions", "provider": "generic", "max_output_tokens": 256}); err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, "DELETE FROM go_agent_connections WHERE id=$1", connection)
	batchBody, _ := json.Marshal(object{"mode": "selection", "book_ids": []string{richID, id}, "connection_id": connection})
	batchReq := httptest.NewRequest("POST", "/api/v1/agent/book-libraries/"+lib+"/curate-batch", bytes.NewReader(batchBody))
	batchReq.SetPathValue("library", lib)
	batchReq.Header.Set("X-Wildstring-Client", "web")
	batchRec := httptest.NewRecorder()
	if err = s.agentGenerateBookBatch(batchRec, batchReq, owner); err != nil {
		t.Fatal(err)
	}
	job := decode(batchRec, 202)["job_id"].(string)
	deadline := time.Now().Add(5 * time.Second)
	var jobState object
	for time.Now().Before(deadline) {
		if err = db.QueryRow(ctx, `SELECT state FROM go_agent_book_jobs WHERE id=$1`, job).Scan(&jobState); err != nil {
			t.Fatal(err)
		}
		if jobState["status"] != "running" {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if jobState["status"] != "completed" || len(jobState["draft_ids"].([]any)) != 1 {
		t.Fatal(jobState)
	}
	generatedID := jobState["draft_ids"].([]any)[0].(string)
	generated, err := s.agentBookDraft(ctx, owner, generatedID)
	if err != nil || !strings.Contains(string(generated), `"kind": "book_curation_batch"`) && !strings.Contains(string(generated), `"kind":"book_curation_batch"`) {
		t.Fatalf("batch draft %s: %v", generated, err)
	}
	for _, tc := range []struct {
		path, key, value string
		handler          actorHandler
	}{{"/api/v1/agent/books/" + id + "/curation-draft", "book", id, s.agentGenerateBookDraft}, {"/api/v1/agent/book-libraries/" + lib + "/rule-draft", "library", lib, s.agentGenerateBookRule}} {
		payload, _ := json.Marshal(object{"connection_id": connection})
		req := httptest.NewRequest("POST", tc.path, bytes.NewReader(payload))
		req.SetPathValue(tc.key, tc.value)
		req.Header.Set("X-Wildstring-Client", "web")
		rec := httptest.NewRecorder()
		if err = tc.handler(rec, req, owner); err != nil {
			t.Fatal(err)
		}
		if rec.Code != 200 {
			t.Fatal(rec.Body.String())
		}
	}
	interrupted := "interrupted-" + lib
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_book_jobs(id,user_id,state) VALUES($1,'owner',$2)`, interrupted, object{"status": "running"}); err != nil {
		t.Fatal(err)
	}
	if err = s.recoverAgentBookJobs(ctx); err != nil {
		t.Fatal(err)
	}
	if err = db.QueryRow(ctx, `SELECT state FROM go_agent_book_jobs WHERE id=$1`, interrupted).Scan(&jobState); err != nil || jobState["status"] != "failed" || jobState["error_code"] != "book_curation_interrupted" {
		t.Fatal(jobState, err)
	}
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
	memberFile := bytes.Clone(txtBody.Bytes())
	txtID := decode(request("POST", "/api/v1/books", "owner", txtForm.FormDataContentType(), &txtBody), 201)["id"].(string)
	txtPrefix := "/api/v1/books/" + txtID
	txtDetail := decode(request("GET", txtPrefix, "owner", "", nil), 200)
	if summary := txtDetail["ebook_summary"].(map[string]any); summary["format"] != "txt" || summary["spine_count"] != float64(2) || summary["chapter_count"] != float64(1) {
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
	var oldParse []bookChapter
	if err = db.QueryRow(ctx, `SELECT chapters FROM books WHERE id=$1`, txtID).Scan(&oldParse); err != nil {
		t.Fatal(err)
	}
	headingChars := oldParse[1].Blocks[0].CharLen
	combined := oldParse[1].Blocks[0]
	combined.Text += oldParse[1].Blocks[1].Text
	combined.CharLen += oldParse[1].Blocks[1].CharLen
	oldParse[1].Blocks = []bookBlock{combined}
	if _, err = db.Exec(ctx, `UPDATE books SET chapters=$2 WHERE id=$1`, txtID, oldParse); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `UPDATE book_reading_progress SET state=jsonb_set(jsonb_set(state,'{block_index}','0'),'{char_offset}',to_jsonb($2::int)) WHERE book_id=$1`, txtID, headingChars+2); err != nil {
		t.Fatal(err)
	}
	repairBookmarkBody := fmt.Sprintf(`{"kind":"ebook","spine_index":1,"block_index":0,"char_offset":%d}`, headingChars+1)
	decode(jsonreq("POST", txtPrefix+"/bookmarks", "owner", repairBookmarkBody), 201)
	annotationBody := fmt.Sprintf(`{"spine_index":1,"start_block_index":0,"start_char_offset":%d,"end_block_index":0,"end_char_offset":%d,"selected_text":"正文","color":"sage"}`, headingChars+1, headingChars+3)
	decode(jsonreq("POST", txtPrefix+"/annotations", "owner", annotationBody), 201)
	decode(jsonreq("POST", txtPrefix+"/rescan", "owner", `{}`), 200)
	repaired := decode(request("GET", txtPrefix+"/reading-progress", "owner", "", nil), 200)
	if repaired["block_index"] != float64(1) || repaired["char_offset"] != float64(2) || repaired["version"] != float64(2) || repaired["session_id"] != "" {
		t.Fatal(repaired)
	}
	repairedMarks := decode(request("GET", txtPrefix+"/bookmarks", "owner", "", nil), 200)["items"].([]any)
	if repairedMarks[0].(map[string]any)["block_index"] != float64(1) || repairedMarks[0].(map[string]any)["char_offset"] != float64(1) {
		t.Fatal(repairedMarks)
	}
	repairedNotes := decode(request("GET", txtPrefix+"/annotations", "owner", "", nil), 200)["items"].([]any)
	if repairedNotes[0].(map[string]any)["start_block_index"] != float64(1) || repairedNotes[0].(map[string]any)["end_char_offset"] != float64(3) {
		t.Fatal(repairedNotes)
	}
	var txtPath string
	if err = db.QueryRow(ctx, `SELECT path FROM books WHERE id=$1`, txtID).Scan(&txtPath); err != nil {
		t.Fatal(err)
	}
	if err = root.WriteFile(txtPath, []byte("synthetic changed"), 0600); err != nil {
		t.Fatal(err)
	}
	decode(jsonreq("POST", txtPrefix+"/rescan", "owner", `{}`), 409)
	if err = root.WriteFile(txtPath, txtData, 0600); err != nil {
		t.Fatal(err)
	}
	txtDownload := request("GET", txtPrefix+"/ebook/download", "owner", "", nil)
	if txtDownload.Code != 200 || !bytes.Equal(txtDownload.Body.Bytes(), txtData) || txtDownload.Header().Get("Content-Type") != "text/plain" {
		t.Fatal("TXT download mismatch")
	}

	updated := decode(jsonreq("PATCH", prefix+"/metadata", "owner", `{"metadata_version":6,"title":"Revised title","authors":["Fixture author"],"series_name":"Synthetic series"}`), 200)
	if updated["metadata_version"] != float64(7) || updated["title"] != "Revised title" {
		t.Fatal(updated)
	}
	decode(jsonreq("PATCH", prefix+"/metadata", "owner", `{"metadata_version":1,"title":"Stale edit"}`), 409)
	series := decode(request("GET", "/api/v1/books/series?library_id="+lib, "owner", "", nil), 200)
	if len(series["items"].([]any)) != 1 {
		t.Fatal(series)
	}
	filtered := decode(request("GET", "/api/v1/books?library_id="+lib+"&series_name=Synthetic%20series", "owner", "", nil), 200)
	if filtered["total"] != float64(1) {
		t.Fatal(filtered)
	}

	decode(request("GET", prefix, "reader", "", nil), 404)
	grant := "/api/v1/sharing/book/" + lib + "/members/reader"
	add := func(status int) object {
		t.Helper()
		return decode(request("POST", "/api/v1/books", "reader", txtForm.FormDataContentType(), bytes.NewReader(memberFile)), status)
	}
	decode(jsonreq("PUT", grant, "owner", `{"role":"viewer"}`), 200)
	add(403)
	decode(jsonreq("PUT", grant, "reader", `{"role":"contributor"}`), 403)
	decode(jsonreq("PUT", grant, "owner", `{"role":"contributor"}`), 200)
	if add(201)["id"] == txtID {
		t.Fatal("member replaced an existing book")
	}
	decode(request("POST", prefix+"/ebook", "reader", txtForm.FormDataContentType(), bytes.NewReader(memberFile)), 403)
	decode(jsonreq("PUT", grant, "owner", `{"role":"viewer"}`), 200)
	add(403)
	detail := decode(request("GET", prefix, "reader", "", nil), 200)
	if detail["title"] != "Revised title" {
		t.Fatal(detail)
	}
	chapter := decode(request("GET", prefix+"/ebook/chapters/0", "reader", "", nil), 200)
	if len(chapter["blocks"].([]any)) != 2 {
		t.Fatal(chapter)
	}
	matches := decode(request("GET", prefix+"/ebook/search?q="+url.QueryEscape("正文"), "reader", "", nil), 200)
	if len(matches["items"].([]any)) != 1 {
		t.Fatal(matches)
	}
	var coverBytes bytes.Buffer
	picture := image.NewRGBA(image.Rect(0, 0, 3, 2))
	picture.Set(0, 0, color.RGBA{R: 200, A: 255})
	if err = png.Encode(&coverBytes, picture); err != nil {
		t.Fatal(err)
	}
	var coverFormBody bytes.Buffer
	coverForm := multipart.NewWriter(&coverFormBody)
	coverPart, err := coverForm.CreateFormFile("file", "cover.png")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = coverPart.Write(coverBytes.Bytes()); err != nil {
		t.Fatal(err)
	}
	if err = coverForm.Close(); err != nil {
		t.Fatal(err)
	}
	decode(request("POST", prefix+"/cover", "owner", coverForm.FormDataContentType(), &coverFormBody), 200)
	coverResponse := request("GET", prefix+"/cover", "reader", "", nil)
	if coverResponse.Code != 200 || coverResponse.Header().Get("Content-Type") != "image/jpeg" {
		t.Fatalf("cover: %d", coverResponse.Code)
	}
	detailWithCover := decode(request("GET", prefix, "reader", "", nil), 200)
	if detailWithCover["has_cover"] != true {
		t.Fatal(detailWithCover)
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
	decode(jsonreq("DELETE", grant, "owner", ""), 200)
	decode(request("GET", prefix+"/ebook/manifest", "reader", "", nil), 404)
}
func TestBookEPUBRichBlocks(t *testing.T) {
	var picture bytes.Buffer
	img := image.NewRGBA(image.Rect(0, 0, 4, 3))
	img.Set(0, 0, color.RGBA{R: 200, G: 20, B: 30, A: 255})
	if err := png.Encode(&picture, img); err != nil {
		t.Fatal(err)
	}
	epub := syntheticEPUB(t, map[string]string{"OEBPS/cover.png": picture.String(), "OEBPS/chapter.xhtml": `<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Chapter</h1><p>Before <strong>bold</strong> tail <em>italic</em> <code>mono</code>.</p><img src="cover.png"/><img src="https://example.invalid/remote.png"/><script>ignored</script></body></html>`})
	_, _, chapters, assets, err := parseBookEPUBFull(epub)
	if err != nil {
		t.Fatal(err)
	}
	if len(chapters) != 1 || len(chapters[0].Blocks) != 3 || len(assets) != 1 || chapters[0].Blocks[2].ImageKey == nil || *chapters[0].Blocks[2].ImageKey != "0.jpg" {
		t.Fatalf("chapter=%+v assets=%d", chapters, len(assets))
	}
	runs := chapters[0].Blocks[1].Runs
	seen := map[string]bool{}
	for _, run := range runs {
		for _, key := range []string{"bold", "italic", "code"} {
			if run[key] == true {
				seen[key] = true
			}
		}
	}
	if !seen["bold"] || !seen["italic"] || !seen["code"] || chapters[0].Blocks[1].Text != "Before bold tail italic mono." {
		t.Fatalf("runs=%+v", runs)
	}
}

func TestBookChapterProjections(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerMainParity(mux)
	// The first chapter's runs cannot decode into []object. Loading the whole
	// book would break unrelated reads, progress updates and every note hit.
	_, err := s.db.Exec(t.Context(), `INSERT INTO book_libraries(id,name) VALUES('lib','Books');
 INSERT INTO book_library_grants(library_id,user_id) VALUES('lib','owner');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
 ('dual','lib','Dual','[]','book.epub','ebook',
 '[{"title":"Intro","blocks":[{"tag":"p","char_len":4,"runs":"opaque"}]},
   {"title":"Story","blocks":[{"tag":"h2","char_len":2},{"tag":"p","char_len":4,"text":"Read"}]},
   {"title":"","blocks":null},
   {"title":"End","blocks":[{"tag":"h3","char_len":3}]}]',13),
 ('audio','lib','Audio','[]','','','[]',0),
 ('pdf','lib','PDF','[]','book.pdf','pdf','[{"blocks":null},{"blocks":[]}]',0);
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title)
 VALUES('dual',0,'track',4,1,'a.mp3','a.mp3',6000,'mp3',4,0,'Audio');
 INSERT INTO book_ebook_assets(book_id,asset_key,data) VALUES('dual','0.jpg','abcd');
 INSERT INTO book_personal_items VALUES
 ('a','owner','dual','annotations','{"note":"sample","spine_index":0}',now()),
 ('b','owner','dual','bookmarks','{"excerpt":"sample","kind":"ebook","spine_index":1}',now()),
 ('c','owner','dual','bookmarks','{"note":"sample","kind":"ebook","spine_index":2}',now()),
 ('d','owner','dual','bookmarks','{"note":"sample","kind":"audio","chapter_index":0}',now())`)
	if err != nil {
		t.Fatal(err)
	}
	if err = s.media.WriteFile("a.mp3", []byte("abcd"), 0600); err != nil {
		t.Fatal(err)
	}
	call := func(path, body string, status int) object {
		t.Helper()
		method := "GET"
		if body != "" {
			method = "PUT"
		}
		r := httptest.NewRequest(method, "/api/v1/books/"+path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		r.Header.Set("X-Wildstring-Client", "web")
		if status == 206 {
			r.Header.Set("Range", "bytes=1-2")
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s: got %d want %d: %s", path, w.Code, status, w.Body)
		}
		if status == 206 {
			if w.Body.String() != "bc" {
				t.Fatalf("%s: wrong range: %q", path, w.Body)
			}
			return nil
		}
		var result object
		if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil {
			t.Fatal(err)
		}
		return result
	}

	call("dual/ebook/assets/0.jpg", "", 206)
	call("dual/audiobook/files/0/stream", "", 206)
	ch := call("dual/ebook/chapters/1", "", 200)
	if ch["title"] != "Story" || ch["spine_index"] != 1.0 || len(remoteItems(ch["blocks"])) != 2 || remoteObject(remoteItems(ch["blocks"])[1])["text"] != "Read" {
		t.Fatal(ch)
	}
	for path, want := range map[string]string{
		"dual/ebook/chapters/-1":         "book_chapter_not_found",
		"dual/ebook/chapters/4":          "book_chapter_not_found",
		"dual/ebook/chapters/2147483648": "book_chapter_not_found",
		"audio/ebook/chapters/bad":       "ebook_not_found",
		"missing/ebook/chapters/bad":     "book_not_found",
	} {
		if got := call(path, "", 404); got["detail"] != want {
			t.Fatal(path, got)
		}
	}

	const progress = `{"session_id":"projection-fixture","device_id":"phone","sequence":1,`
	call("dual/listening-progress", progress+`"chapter_position_ms":1500}`, 200)
	if got := call("dual/listening-progress", "", 200); got["book_position_ms"] != 1500.0 {
		t.Fatal(got)
	}
	call("pdf/reading-progress", progress+`"spine_index":0,"char_offset":1}`, 422)
	if got := call("pdf/reading-progress", progress+`"spine_index":0,"completed":true}`, 200); got["overall_ratio"] != 0.5 || got["completed"] != false {
		t.Fatal(got)
	}
	call("dual/reading-progress", progress+`"spine_index":4}`, 422)
	call("dual/reading-progress", progress+`"spine_index":1,"block_index":1,"char_offset":5}`, 422)
	call("dual/reading-progress", progress+`"spine_index":1,"block_index":1,"char_offset":2,"completed":true}`, 200)
	if got := call("dual/reading-progress", "", 200); got["chapter_title"] != "Story" || got["overall_ratio"] != 8.0/13 || got["completed"] != true {
		t.Fatal(got)
	}
	visits := call("dual/chapter-progress", "", 200)
	if got := remoteObject(remoteObject(visits["reading"])["1"]); got["fraction"] != 4.0/6 || got["completed"] != true {
		t.Fatal(visits)
	}
	for offset, title := range []any{"Intro", "Story", nil, nil} {
		got := call(fmt.Sprintf("notes/search?q=sample&mode=keyword&limit=1&offset=%d", offset), "", 200)
		items := remoteItems(got["items"])
		if got["total"] != 4.0 || got["has_more"] != (offset < 3) || len(items) != 1 || remoteObject(items[0])["chapter_title"] != title {
			t.Fatal(offset, got)
		}
	}
}

func parseBookEPUBFull(data []byte) (string, []string, []bookChapter, map[string][]byte, error) {
	return parseBookEPUBReader(bytes.NewReader(data), int64(len(data)))
}

func parseUploadedBook(ctx context.Context, ext string, data []byte) (parsedEbook, error) {
	p, err := parseEbookContent(ctx, ext, bytes.NewReader(data), int64(len(data)))
	p.digest = fmt.Sprintf("%x", sha256.Sum256(data))
	return p, err
}
