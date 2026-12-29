package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestBookAudiobookFixture(t *testing.T) {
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
	temp := t.TempDir()
	source := filepath.Join(temp, "source")
	mediaPath := filepath.Join(temp, "media")
	if err = os.MkdirAll(filepath.Join(source, "Story"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(mediaPath, 0700); err != nil {
		t.Fatal(err)
	}
	audio, err := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-f", "mp3", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"part1.mp3", "part2.mp3"} {
		if err = os.WriteFile(filepath.Join(source, "Story", name), audio, 0600); err != nil {
			t.Fatal(err)
		}
	}
	var coverBytes bytes.Buffer
	if err = png.Encode(&coverBytes, image.NewRGBA(image.Rect(0, 0, 4, 3))); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(source, "Story", "cover.png"), coverBytes.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	before := sha256.Sum256(audio)
	root, err := os.OpenRoot(mediaPath)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerBooks(mux)
	s.registerSharing(mux)
	s.registerMainParity(mux)
	request := func(method, path, who, content string, body io.Reader) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, body)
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
		var o object
		if err = json.Unmarshal(w.Body.Bytes(), &o); err != nil {
			t.Fatal(err)
		}
		return o
	}
	jsonreq := func(method, path, who, body string) *httptest.ResponseRecorder {
		return request(method, path, who, "application/json", strings.NewReader(body))
	}
	library := decode(jsonreq("POST", "/api/v1/book-libraries", "owner", fmt.Sprintf(`{"name":"Audio","source_roots":[%q],"auto_pair":false}`, source)), 201)["id"].(string)
	scan := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/scan", "owner", `{}`), 200)
	if scan["added_books"] != float64(1) || scan["scanned_files"] != float64(2) || scan["errors"] != float64(0) {
		t.Fatal(scan)
	}
	listing := decode(request("GET", "/api/v1/books?library_id="+library, "owner", "", nil), 200)
	if len(listing["items"].([]any)) != 1 {
		t.Fatal(listing)
	}
	book := listing["items"].([]any)[0].(map[string]any)
	if book["has_cover"] != true {
		t.Fatal(book)
	}
	if book["has_audiobook"] != true || book["has_ebook"] != false {
		t.Fatal(book)
	}
	id := book["id"].(string)
	prefix := "/api/v1/books/" + id
	manifest := decode(request("GET", prefix+"/audiobook", "owner", "", nil), 200)
	if len(manifest["files"].([]any)) != 2 || len(manifest["chapters"].([]any)) != 2 {
		t.Fatal(manifest)
	}
	edit := decode(jsonreq("PATCH", prefix+"/audiobook/chapters/0", "owner", `{"title":"Corrected chapter","section_title":"Part I","hidden":true}`), 200)
	if edit["title"] != "Corrected chapter" || edit["hidden"] != true {
		t.Fatal(edit)
	}
	batch := decode(jsonreq("PATCH", prefix+"/audiobook/chapters/batch", "owner", `{"items":[{"chapter_index":0,"hidden":false},{"chapter_index":1,"title":"Second"}]}`), 200)
	if len(batch["chapters"].([]any)) != 2 {
		t.Fatal(batch)
	}
	exported := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/export-sidecars", "owner", `{}`), 200)
	if exported["sidecars_written"] != float64(1) {
		t.Fatal(exported)
	}
	data, err := os.ReadFile(filepath.Join(mediaPath, "books", library, id, ".wildstring", "manifest.json"))
	if err != nil {
		t.Fatal(err)
	}
	var sidecar object
	if err = json.Unmarshal(data, &sidecar); err != nil {
		t.Fatal(err)
	}
	if sidecar["schema"] != "wildstring.sidecar.book.v1" || sidecar["audiobook"] == nil || strings.Contains(string(data), "user_id") || strings.Contains(string(data), "session_id") {
		t.Fatal(sidecar)
	}
	portableSource := filepath.Join(temp, "portable", "Story")
	if err = os.MkdirAll(filepath.Join(portableSource, ".wildstring"), 0700); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"part1.mp3", "part2.mp3"} {
		if err = os.WriteFile(filepath.Join(portableSource, name), audio, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err = os.WriteFile(filepath.Join(portableSource, ".wildstring", "manifest.json"), data, 0600); err != nil {
		t.Fatal(err)
	}
	portableLibrary := decode(jsonreq("POST", "/api/v1/book-libraries", "owner", fmt.Sprintf(`{"name":"Imported","source_roots":[%q]}`, filepath.Dir(portableSource))), 201)["id"].(string)
	portableScan := decode(jsonreq("POST", "/api/v1/book-libraries/"+portableLibrary+"/scan", "owner", `{}`), 200)
	if portableScan["sidecars_applied"] != float64(1) || portableScan["errors"] != float64(0) {
		t.Fatal(portableScan)
	}
	portableBooks := decode(request("GET", "/api/v1/books?library_id="+portableLibrary, "owner", "", nil), 200)
	portableID := portableBooks["items"].([]any)[0].(map[string]any)["id"].(string)
	portableManifest := decode(request("GET", "/api/v1/books/"+portableID+"/audiobook", "owner", "", nil), 200)
	if portableManifest["chapters"].([]any)[0].(map[string]any)["title"] != "Corrected chapter" {
		t.Fatal(portableManifest)
	}
	owner := user{ID: "owner", Profile: "owner", editsBooks: true}
	draftRaw, _ := json.Marshal(object{"kind": "book_curation", "title": "Fixture draft", "payload": object{"book_id": id, "metadata": object{"publisher": "Fixture publisher"}, "chapters": []object{{"chapter_index": 0, "title": "Draft chapter"}}}})
	draftDoc, draftID, err := s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, draftRaw)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(draftDoc), `"status": "pending"`) && !strings.Contains(string(draftDoc), `"status":"pending"`) {
		t.Fatal(string(draftDoc))
	}
	action := func(method string, handler actorHandler, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", "/api/v1/agent/drafts/"+draftID+"/"+method, strings.NewReader(body))
		req.SetPathValue("draft", draftID)
		rec := httptest.NewRecorder()
		if err := handler(rec, req, owner); err != nil {
			t.Fatal(err)
		}
		return rec
	}
	// Keep the library visible while removing the right to edit it.
	grant := func(role string) {
		t.Helper()
		if _, err := db.Exec(ctx, `UPDATE book_library_grants SET role=$2 WHERE library_id=$1 AND user_id='owner'`, library, role); err != nil {
			t.Fatal(err)
		}
	}
	denied := func(role, method string, handler actorHandler, body string) {
		t.Helper()
		grant(role)
		defer grant("manager")
		req := httptest.NewRequest("POST", "/api/v1/agent/drafts/"+draftID+"/"+method, strings.NewReader(body))
		req.SetPathValue("draft", draftID)
		if err := handler(httptest.NewRecorder(), req, owner); err != failure(403, "permission_denied") {
			t.Fatalf("role %s could %s old draft: %v", role, method, err)
		}
	}
	denied("viewer", "approve", s.agentBookApproveDraft, `{"version":1}`)
	denied("viewer", "accept", s.agentBookAcceptDraft, `{"version":1,"idempotency_key":"old-access"}`)
	decode(action("accept", s.agentBookAcceptDraft, `{"version":1,"idempotency_key":"fixture-123"}`), 200)
	denied("viewer", "revert", s.agentBookRevertDraft, `{"version":1}`)
	updated := decode(request("GET", prefix+"/metadata", "owner", "", nil), 200)
	if updated["publisher"] != "Fixture publisher" {
		t.Fatal(updated)
	}
	decode(action("revert", s.agentBookRevertDraft, `{"version":1}`), 200)
	restoredMeta := decode(request("GET", prefix+"/metadata", "owner", "", nil), 200)
	if restoredMeta["publisher"] != nil {
		t.Fatal(restoredMeta)
	}
	checkChapter := decode(request("GET", prefix+"/audiobook", "owner", "", nil), 200)
	if checkChapter["chapters"].([]any)[0].(map[string]any)["title"] != "Corrected chapter" {
		t.Fatal(checkChapter)
	}
	if _, err = db.Exec(ctx, `UPDATE books SET extra_metadata=extra_metadata||'{"series_name":"Old saga"}'::jsonb WHERE id=$1`, id); err != nil {
		t.Fatal(err)
	}
	ruleRaw, _ := json.Marshal(object{"kind": "book_rule", "title": "Fixture rules", "payload": object{"library_id": library, "proposed_rules": object{"series_aliases": object{"Old saga": "New saga"}, "noise_words": []string{}}, "apply_to_existing": true}})
	ruleDoc, ruleID, err := s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, ruleRaw)
	if err != nil {
		t.Fatal(err)
	}
	draftID = ruleID
	var ruleDraft object
	if err := json.Unmarshal(ruleDoc, &ruleDraft); err != nil {
		t.Fatal(err)
	}
	decode(action("accept", s.agentBookAcceptDraft, fmt.Sprintf(`{"version":1,"idempotency_key":"fixture-456","preview_digest":%q}`, ruleDraft["preview_digest"])), 200)
	denied("editor", "revert", s.agentBookRevertDraft, `{"version":1}`)
	ruleMeta := decode(request("GET", prefix+"/metadata", "owner", "", nil), 200)
	if ruleMeta["series_name"] != "New saga" {
		t.Fatal(ruleMeta)
	}
	decode(action("revert", s.agentBookRevertDraft, `{"version":1}`), 200)
	ruleMeta = decode(request("GET", prefix+"/metadata", "owner", "", nil), 200)
	if ruleMeta["series_name"] != "Old saga" {
		t.Fatal(ruleMeta)
	}
	agentReq := httptest.NewRequest("POST", "/mcp", nil)
	toolLibraries, err := agentListBookLibraries(s, agentReq, owner, json.RawMessage(`{}`))
	if err != nil {
		t.Fatal(err)
	}
	toolsJSON, _ := json.Marshal(toolLibraries)
	if strings.Contains(string(toolsJSON), source) || strings.Contains(string(toolsJSON), mediaPath) {
		t.Fatal(string(toolsJSON))
	}
	toolBooks, err := agentListBooks(s, agentReq, owner, json.RawMessage(fmt.Sprintf(`{"book_library_id":%q,"format":"audiobook","limit":1}`, library)))
	if err != nil {
		t.Fatal(err)
	}
	if toolBooks.(object)["total"] != 1 {
		t.Fatal(toolBooks)
	}
	toolDetail, err := agentGetBookDetail(s, agentReq, owner, json.RawMessage(fmt.Sprintf(`{"book_id":%q,"chapter_limit":1}`, id)))
	if err != nil {
		t.Fatal(err)
	}
	if toolDetail.(object)["state_digest"] == "" || toolDetail.(object)["chapters_total"] != 2 {
		t.Fatal(toolDetail)
	}
	decode(request("GET", prefix+"/ebook/manifest", "owner", "", nil), 404)
	decode(request("GET", prefix+"/audiobook", "reader", "", nil), 404)
	decode(jsonreq("PUT", "/api/v1/sharing/book/"+library+"/members/reader", "owner", `{"role":"viewer"}`), 200)
	rangeReq := httptest.NewRequest("GET", prefix+"/audiobook/files/0/stream", nil)
	rangeReq.AddCookie(&http.Cookie{Name: cookieName, Value: "reader-token"})
	rangeReq.Header.Set("Range", "bytes=0-9")
	rangeResp := httptest.NewRecorder()
	mux.ServeHTTP(rangeResp, rangeReq)
	if rangeResp.Code != 206 || !bytes.Equal(rangeResp.Body.Bytes(), audio[:10]) {
		t.Fatalf("range: %d", rangeResp.Code)
	}
	state := `{"session_id":"audio-session-0001","device_id":"fixture","base_version":0,"sequence":1,"chapter_index":1,"chapter_position_ms":500}`
	saved := decode(jsonreq("PUT", prefix+"/listening-progress", "reader", state), 200)
	if saved["book_position_ms"].(float64) <= 500 {
		t.Fatal(saved)
	}
	first := decode(request("GET", prefix+"/listening-progress", "owner", "", nil), 200)
	if first["version"] != float64(0) {
		t.Fatal(first)
	}
	decode(jsonreq("POST", prefix+"/bookmarks", "reader", `{"kind":"audio","chapter_index":1,"position_ms":500}`), 201)
	if err = s.scanBookWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(source, "Story", "part3.mp3"), audio, 0600); err != nil {
		t.Fatal(err)
	}
	if err = s.scanBookWatches(ctx); err != nil {
		t.Fatal(err)
	}
	watched := decode(request("GET", prefix+"/audiobook", "owner", "", nil), 200)
	if len(watched["files"].([]any)) != 3 {
		t.Fatal(watched)
	}
	checkpoint := decode(request("GET", prefix+"/listening-progress", "reader", "", nil), 200)
	if checkpoint["version"] != float64(1) {
		t.Fatal(checkpoint)
	}
	if err = os.WriteFile(filepath.Join(source, "Story", "aaa.mp3"), audio, 0600); err != nil {
		t.Fatal(err)
	}
	prepend := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/scan", "owner", `{}`), 200)
	if prepend["updated_books"] != float64(1) || prepend["errors"] != float64(0) {
		t.Fatal(prepend)
	}
	migrated := decode(request("GET", prefix+"/listening-progress", "reader", "", nil), 200)
	if migrated["version"] != float64(2) || migrated["chapter_index"] != float64(2) {
		t.Fatal(migrated)
	}
	migratedMarks := decode(request("GET", prefix+"/bookmarks", "reader", "", nil), 200)
	if migratedMarks["items"].([]any)[0].(map[string]any)["chapter_index"] != float64(2) {
		t.Fatal(migratedMarks)
	}
	reordered := decode(jsonreq("POST", prefix+"/audiobook/files/reorder", "owner", `{"file_indices":[3,2,1,0]}`), 200)
	if reordered["files"].([]any)[0].(map[string]any)["relative_name"] != "part3.mp3" {
		t.Fatal(reordered)
	}
	remapped := decode(request("GET", prefix+"/listening-progress", "reader", "", nil), 200)
	if remapped["chapter_index"] != float64(1) || remapped["version"] != float64(3) {
		t.Fatal(remapped)
	}
	decode(jsonreq("POST", prefix+"/audiobook/files/reorder", "owner", `{"file_indices":[0,0,1,2]}`), 422)

	changedLibrary := decode(jsonreq("PUT", "/api/v1/book-libraries/"+library, "owner", fmt.Sprintf(`{"name":"Audio Revised","source_roots":[%q],"paused_source_roots":[],"version":3}`, source)), 200)
	if changedLibrary["version"] != float64(4) {
		t.Fatal(changedLibrary)
	}
	decode(jsonreq("PUT", "/api/v1/book-libraries/"+library, "owner", fmt.Sprintf(`{"name":"Stale","source_roots":[%q],"version":1}`, source)), 409)

	var upload bytes.Buffer
	form := multipart.NewWriter(&upload)
	part, err := form.CreateFormFile("file", "reader.pdf")
	if err != nil {
		t.Fatal(err)
	}
	pdf := makeMinimalPDF("Paired book")
	if _, err = part.Write(pdf); err != nil {
		t.Fatal(err)
	}
	if err = form.WriteField("library_id", library); err != nil {
		t.Fatal(err)
	}
	if err = form.Close(); err != nil {
		t.Fatal(err)
	}
	ebook := decode(request("POST", "/api/v1/books", "owner", form.FormDataContentType(), &upload), 201)["id"].(string)
	pdfPath := fmt.Sprintf("/ebook/pdf/%x", sha256.Sum256(pdf))
	const stickyPath = "/0/stickies/80a31fe1-f9fa-4dc9-a994-9bceeb166025"
	// Both readers use the same page and sticky ID, with different private content.
	readers := []string{"owner", "reader"}
	inputs := encodeInkInputBatch([][3]float64{{10, 20, 0.4}, {20, 30, 0.8}})
	for i, who := range readers {
		base := "/api/v1/books/" + ebook + pdfPath
		ink := fmt.Sprintf(`{"version":0,"format":"google_ink_v1","strokes":[{"tool":"pen","family":"pressure_pen","color":%d,"size":2.5,"inputs":%q}]}`, i+1, inputs)
		decode(jsonreq("PUT", base+"/0/ink", who, ink), 200)
		decode(jsonreq("PUT", base+"/0/ink-note", who, fmt.Sprintf(`{"ink_version":1,"mode":"manual","text":%q}`, who)), 200)
		decode(jsonreq("PUT", base+stickyPath, who, fmt.Sprintf(`{"version":0,"x":0.25,"y":0.75,"text":%q}`, who)), 200)
	}
	checkPDF := func(bookPrefix string) {
		t.Helper()
		base := bookPrefix + pdfPath
		for i, who := range readers {
			ink := decode(request("GET", base+"/0/ink", who, "", nil), 200)
			strokes := ink["strokes"].([]any)
			if ink["version"] != float64(1) || len(strokes) != 1 || strokes[0].(map[string]any)["color"] != float64(i+1) {
				t.Fatalf("%s ink on %s: %v", who, bookPrefix, ink)
			}
			notes := decode(request("GET", base+"/ink-notes", who, "", nil), 200)["items"].([]any)
			if len(notes) != 1 || notes[0].(map[string]any)["manual_text"] != who {
				t.Fatalf("%s ink notes on %s: %v", who, bookPrefix, notes)
			}
			sticky := decode(request("GET", base+stickyPath, who, "", nil), 200)
			if sticky["text"] != who || sticky["version"] != float64(1) {
				t.Fatalf("%s sticky on %s: %v", who, bookPrefix, sticky)
			}
		}
	}
	decode(jsonreq("POST", prefix+"/pair", "owner", fmt.Sprintf(`{"other_book_id":%q}`, ebook)), 200)
	checkPDF(prefix)
	paired := decode(request("GET", prefix, "reader", "", nil), 200)
	if paired["has_ebook"] != true || paired["has_audiobook"] != true || paired["listening_progress"] == nil {
		t.Fatal(paired)
	}
	if w := jsonreq("POST", prefix+"/progress/complete", "reader", `{}`); w.Code != 204 {
		t.Fatalf("complete: %d %s", w.Code, w.Body.String())
	}
	completed := decode(request("GET", prefix, "reader", "", nil), 200)
	if completed["progress_status"] != "finished" {
		t.Fatal(completed)
	}
	if w := request("DELETE", prefix+"/progress", "reader", "", nil); w.Code != 204 {
		t.Fatalf("clear: %d", w.Code)
	}
	cleared := decode(request("GET", prefix+"/listening-progress", "reader", "", nil), 200)
	if cleared["version"] != float64(0) {
		t.Fatal(cleared)
	}
	again := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/scan", "owner", `{}`), 200)
	preserved := decode(request("GET", prefix+"/audiobook", "owner", "", nil), 200)
	if preserved["files"].([]any)[0].(map[string]any)["relative_name"] != "part3.mp3" || preserved["chapters"].([]any)[2].(map[string]any)["title"] != "Corrected chapter" {
		t.Fatal(preserved)
	}
	if again["added_books"] != float64(0) || again["errors"] != float64(0) {
		t.Fatal(again)
	}
	// A completed transcript belongs to this audio edition, even when the ebook keeps its ID.
	audioFiles, err := s.bookAudioFiles(httptest.NewRequest("GET", prefix, nil), id)
	if err != nil {
		t.Fatal(err)
	}
	ch := bookAudioChapters(audioFiles)[0]
	if _, err = db.Exec(ctx, `INSERT INTO compute_jobs(id,book_id,chapter_index,status,extra_options_json,result_json)
        VALUES ('paired-transcript',$1,0,'completed',$2,'{"raw":[{"text":"Island chapter"}]}')`, id, snapshotChapter(ch, audioFiles[ch.FileIndex], "speech")); err != nil {
		t.Fatal(err)
	}
	checkTranscript := func(bookID string) {
		t.Helper()
		transcript := decode(request("GET", "/api/v1/books/"+bookID+"/audiobook/transcripts/0", "reader", "", nil), 200)
		segments, _ := transcript["segments"].([]any)
		if len(segments) != 1 || segments[0].(map[string]any)["text"] != "Island chapter" {
			t.Fatalf("missing audio transcript for %s: %v", bookID, transcript)
		}
	}
	checkTranscript(id)
	split := decode(jsonreq("POST", prefix+"/split", "owner", `{"carrier":"audiobook"}`), 201)
	audioID := split["id"].(string)
	checkTranscript(audioID)
	checkPDF(prefix)
	decode(request("GET", prefix+"/audiobook", "owner", "", nil), 404)
	decode(request("GET", "/api/v1/books/"+audioID+"/audiobook", "owner", "", nil), 200)
	audioMarks := decode(request("GET", "/api/v1/books/"+audioID+"/bookmarks", "reader", "", nil), 200)
	if len(audioMarks["items"].([]any)) != 1 {
		t.Fatal(audioMarks)
	}
	decode(jsonreq("POST", prefix+"/pair", "owner", fmt.Sprintf(`{"other_book_id":%q}`, audioID)), 200)
	checkTranscript(id)
	afterPair := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/scan", "owner", `{}`), 200)
	if afterPair["added_books"] != float64(0) || afterPair["errors"] != float64(0) {
		t.Fatal(afterPair)
	}
	splitEbook := decode(jsonreq("POST", prefix+"/split", "owner", `{"carrier":"ebook"}`), 201)
	checkTranscript(id)
	checkPDF("/api/v1/books/" + splitEbook["id"].(string))
	decode(jsonreq("POST", prefix+"/pair", "owner", fmt.Sprintf(`{"other_book_id":%q}`, splitEbook["id"])), 200)
	decode(request("DELETE", prefix+"/carriers/ebook", "owner", "", nil), 200)
	var annotations int
	if err = db.QueryRow(ctx, `SELECT (SELECT count(*) FROM book_pdf_ink WHERE book_id=$1)
	+ (SELECT count(*) FROM book_pdf_ink_notes WHERE book_id=$1)
	+ (SELECT count(*) FROM book_pdf_stickies WHERE book_id=$1)`, id).Scan(&annotations); err != nil || annotations != 0 {
		t.Fatalf("removed PDF retained %d annotations: %v", annotations, err)
	}
	checkTranscript(id)
	var attach bytes.Buffer
	attachForm := multipart.NewWriter(&attach)
	attachPart, err := attachForm.CreateFormFile("file", "new.epub")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = attachPart.Write(syntheticEPUB(t, nil)); err != nil {
		t.Fatal(err)
	}
	if err = attachForm.Close(); err != nil {
		t.Fatal(err)
	}
	attached := decode(request("POST", prefix+"/ebook", "owner", attachForm.FormDataContentType(), &attach), 201)
	if attached["id"] != id {
		t.Fatal(attached)
	}
	seriesDir := filepath.Join(source, "旧名 #2")
	if err = os.Mkdir(seriesDir, 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(seriesDir, "track.mp3"), audio, 0600); err != nil {
		t.Fatal(err)
	}
	seriesScan := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/scan", "owner", `{}`), 200)
	if seriesScan["added_books"] != float64(1) || seriesScan["errors"] != float64(0) {
		t.Fatal(seriesScan)
	}
	lock := decode(jsonreq("PATCH", prefix+"/metadata", "owner", `{"series_name":"旧名"}`), 200)
	if lock["series_name"] != "旧名" {
		t.Fatal(lock)
	}
	rulesBody := `{"rules":{"series_aliases":{"旧名":"新名"},"noise_words":[]},"apply_to_existing":true}`
	rulePreview := decode(jsonreq("POST", "/api/v1/book-libraries/"+library+"/rules/preview", "owner", rulesBody), 200)
	if len(rulePreview["changes"].([]any)) != 1 || rulePreview["skipped"].(map[string]any)["locked_protected"] != float64(1) {
		t.Fatal(rulePreview)
	}
	digest := rulePreview["preview_digest"].(string)
	ruleSave := fmt.Sprintf(`{"rules":{"series_aliases":{"旧名":"新名"},"noise_words":[]},"apply_to_existing":true,"version":4,"preview_digest":%q}`, digest)
	savedRules := decode(jsonreq("PUT", "/api/v1/book-libraries/"+library+"/rules", "owner", ruleSave), 200)
	if savedRules["applied_count"] != float64(1) {
		t.Fatal(savedRules)
	}
	renamed := decode(request("GET", "/api/v1/books?library_id="+library+"&series_name="+url.QueryEscape("新名"), "owner", "", nil), 200)
	if renamed["total"] != float64(1) {
		t.Fatal(renamed)
	}
	afterBytes, err := os.ReadFile(filepath.Join(source, "Story", "part1.mp3"))
	if err != nil {
		t.Fatal(err)
	}
	after := sha256.Sum256(afterBytes)
	if before != after {
		t.Fatal("source modified")
	}
	batchBody := fmt.Sprintf(`{"action":"mark_complete","book_ids":[%q,%q,"missing-book"]}`, id, id)
	batchResult := decode(jsonreq("POST", "/api/v1/books/batch", "reader", batchBody), 200)
	if batchResult["total"] != float64(2) || len(batchResult["succeeded"].([]any)) != 1 || len(batchResult["failed"].([]any)) != 1 {
		t.Fatal(batchResult)
	}
	decode(jsonreq("POST", prefix+"/rescan", "owner", `{}`), 200)
	removal := decode(request("DELETE", prefix+"/carriers/ebook", "owner", "", nil), 200)
	if removal["removed_carrier"] != "ebook" {
		t.Fatal(removal)
	}
	decode(request("GET", prefix+"/ebook/manifest", "owner", "", nil), 404)
	decode(request("GET", prefix+"/audiobook", "owner", "", nil), 200)

}
func TestBookScanAutoPairFixture(t *testing.T) {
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
	mediaPath := filepath.Join(temp, "media")
	if err = os.MkdirAll(filepath.Join(source, "Novel"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(mediaPath, 0700); err != nil {
		t.Fatal(err)
	}
	audio, err := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-metadata", "title=Repeated", "-f", "mp3", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	for _, disc := range []string{"CD 1", "CD 2"} {
		if err = os.MkdirAll(filepath.Join(source, "Novel", disc), 0700); err != nil {
			t.Fatal(err)
		}
		name := "part1.mp3"
		if disc == "CD 2" {
			name = "part2.mp3"
		}
		if err = os.WriteFile(filepath.Join(source, "Novel", disc, name), audio, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err = os.WriteFile(filepath.Join(source, "Novel", "Novel.txt"), []byte("第一章 开始\n正文内容\n"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"Novel/Notes.txt", "Novel/CD 1/Notes.txt"} {
		if err := os.WriteFile(filepath.Join(source, name), []byte("[b]Useful note[/b]\n[img]cover.jpg[/img]\n请在24小时内删除"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(source, "Novel", "metadata.json"), []byte(`{"title":"Library Edition","series":["Saga #1.5"],"publishedYear":"2024","description":"<p>Synopsis</p><script>ignored</script>"}`), 0600); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(mediaPath)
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
			t.Fatalf("status=%d want=%d body=%s", w.Code, status, w.Body.String())
		}
		var o object
		if err = json.Unmarshal(w.Body.Bytes(), &o); err != nil {
			t.Fatal(err)
		}
		return o
	}
	lib := decode(request("POST", "/api/v1/book-libraries", fmt.Sprintf(`{"name":"Pair","source_roots":[%q]}`, source)), 201)["id"].(string)
	scan := decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan", `{}`), 200)
	if scan["added_books"] != float64(1) || scan["paired_books"] != float64(1) || scan["errors"] != float64(0) {
		t.Fatal(scan)
	}
	books := decode(request("GET", "/api/v1/books?library_id="+lib, ""), 200)
	items := books["items"].([]any)
	if len(items) != 1 {
		t.Fatal(books)
	}
	item := items[0].(map[string]any)
	if item["has_ebook"] != true || item["has_audiobook"] != true {
		t.Fatal(item)
	}
	manifest := decode(request("GET", "/api/v1/books/"+item["id"].(string)+"/audiobook", ""), 200)
	files := manifest["files"].([]any)
	if len(files) != 2 || files[0].(map[string]any)["relative_name"] != "part1.mp3" || files[1].(map[string]any)["relative_name"] != "part2.mp3" {
		t.Fatal(manifest)
	}

	if item["title"] != "Library Edition" || item["series_name"] != "Saga" || item["series_index"] != 1.5 || item["published_year"] != float64(2024) || item["description"] != "Synopsis" {
		t.Fatal(item)
	}
	queue := decode(request("GET", "/api/v1/book-libraries/"+lib+"/skipped-files", ""), 200)
	if queue["total"] != float64(2) {
		t.Fatal(queue)
	}
	for _, value := range queue["items"].([]any) {
		note := value.(map[string]any)
		if note["cleaned_preview"] != "Useful note" || note["book_id"] != item["id"] {
			t.Fatal(note)
		}
	}
	chapters := manifest["chapters"].([]any)
	if chapters[0].(map[string]any)["title"] != "part1" || chapters[1].(map[string]any)["title"] != "part2" {
		t.Fatal(chapters)
	}
	again := decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan", `{}`), 200)
	if again["added_books"] != float64(0) || again["paired_books"] != float64(0) || again["errors"] != float64(0) {
		t.Fatal(again)
	}

	// Repair an old repeated label but leave explicit edits untouched.
	if _, err := db.Exec(ctx, `UPDATE book_audio_files SET chapter_title=CASE WHEN file_index=0 THEN 'Repeated' ELSE 'Edited' END WHERE book_id=$1`, item["id"]); err != nil {
		t.Fatal(err)
	}
	repaired := decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan?repair=true", `{}`), 200)
	if repaired["errors"] != float64(0) {
		t.Fatal(repaired)
	}
	reloaded := decode(request("GET", "/api/v1/books/"+item["id"].(string)+"/audiobook", ""), 200)["chapters"].([]any)
	if reloaded[0].(map[string]any)["title"] != "part1" || reloaded[1].(map[string]any)["title"] != "Edited" {
		t.Fatal(reloaded)
	}
	// A root-level source already registered by a prior Go server must
	// retain its book ID and listening state on the next scan.
	if err := os.WriteFile(filepath.Join(source, "old.mp3"), audio, 0600); err != nil {
		t.Fatal(err)
	}
	scanPath := "/api/v1/book-libraries/" + lib + "/scan"
	added := decode(request("POST", scanPath, `{}`), 200)
	if added["added_books"] != float64(1) {
		t.Fatal(added)
	}
	var oldID string
	if err := db.QueryRow(ctx, `UPDATE book_audio_groups SET source_group='./old' WHERE library_id=$1 AND source_group='.' RETURNING book_id`, lib).Scan(&oldID); err != nil {
		t.Fatal(err)
	}
	stable := decode(request("POST", scanPath, `{}`), 200)
	if stable["added_books"] != float64(0) || stable["errors"] != float64(0) {
		t.Fatal(stable)
	}
	decode(request("GET", "/api/v1/books/"+oldID+"/audiobook", ""), 200)

}
func TestBookHardlinkBoundaries(t *testing.T) {
	source, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer source.Close()
	target, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer target.Close()
	if err := source.WriteFile("track.mp3", []byte("source"), 0600); err != nil {
		t.Fatal(err)
	}
	file, err := source.Open("track.mp3")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	// A directory link in the managed tree must never write into the source.
	if err := target.Symlink(source.Name(), "alias"); err != nil {
		t.Fatal(err)
	}
	if err := linkBookFile(source, "track.mp3", target, "alias/new.mp3", file); err == nil {
		t.Fatal("accepted an external target")
	}
	if err := safeBookHardlink(source, "track.mp3", filepath.Join(target.Name(), "alias", "new.mp3"), file); err == nil {
		t.Fatal("accepted a redirected migration directory")
	}
	if _, err := source.Lstat("new.mp3"); !os.IsNotExist(err) {
		t.Fatal("wrote to the import source", err)
	}
	if err := target.WriteFile("occupied.mp3", []byte("existing"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := linkBookFile(source, "track.mp3", target, "occupied.mp3", file); err == nil {
		t.Fatal("accepted a different existing file")
	}
	if data, err := target.ReadFile("occupied.mp3"); err != nil || string(data) != "existing" {
		t.Fatal("changed an existing destination", err)
	}
}

func TestBookHardlinkAndIntakeFixture(t *testing.T) {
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
	mediaPath := filepath.Join(temp, "media")
	managedRoot := filepath.Join(temp, "managed")
	if err = os.MkdirAll(filepath.Join(source, "Novel"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(mediaPath, 0700); err != nil {
		t.Fatal(err)
	}
	audio, err := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-f", "mp3", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	audioPath := filepath.Join(source, "Novel", "audio.mp3")
	if err = os.WriteFile(audioPath, audio, 0400); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(source, "Novel", "note.txt"), []byte("A short useful description."), 0600); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(mediaPath)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerBooks(mux)
	request := func(method, url, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, url, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-token"})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	decode := func(w *httptest.ResponseRecorder, status int) object {
		t.Helper()
		if w.Code != status {
			t.Fatalf("status=%d want=%d body=%s", w.Code, status, w.Body.String())
		}
		var o object
		if err = json.Unmarshal(w.Body.Bytes(), &o); err != nil {
			t.Fatal(err)
		}
		return o
	}
	alias := filepath.Join(temp, "redirect")
	if err = os.Symlink(source, alias); err != nil {
		t.Fatal(err)
	}
	for _, invalid := range []string{alias, filepath.Join(alias, "new")} {
		decode(request("POST", "/api/v1/book-libraries", fmt.Sprintf(`{"name":"Redirect","managed_root":%q}`, invalid)), 422)
	}
	if _, err := os.Stat(filepath.Join(source, "new")); !os.IsNotExist(err) {
		t.Fatal("created a directory in the import source", err)
	}
	libDoc := decode(request("POST", "/api/v1/book-libraries", fmt.Sprintf(`{"name":"Links","source_roots":[%q],"storage_mode":"hardlink","managed_root":%q}`, source, managedRoot)), 201)
	if libDoc["managed_root"] != managedRoot {
		t.Fatal(libDoc)
	}
	if libDoc["storage_mode"] != "hardlink" {
		t.Fatal(libDoc)
	}
	lib := libDoc["id"].(string)
	scan := decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan", `{}`), 200)
	if scan["added_books"] != float64(1) || scan["errors"] != float64(0) {
		t.Fatal(scan)
	}
	books := decode(request("GET", "/api/v1/books?library_id="+lib, ""), 200)
	bookID := books["items"].([]any)[0].(map[string]any)["id"].(string)
	var managed, audioHash string
	if err = db.QueryRow(ctx, `SELECT managed_path,source_sha256 FROM book_audio_files WHERE book_id=$1`, bookID).Scan(&managed, &audioHash); err != nil {
		t.Fatal(err)
	}
	if audioHash != fmt.Sprintf("%x", sha256.Sum256(audio)) {
		t.Fatal("wrong digest for hardlinked audio")
	}
	a, err := os.Stat(audioPath)
	if err != nil {
		t.Fatal(err)
	}
	b, err := os.Stat(filepath.Join(managedRoot, managed))
	if err != nil || !os.SameFile(a, b) {
		t.Fatalf("audio is not hardlinked: %v", err)
	}
	queue := decode(request("GET", "/api/v1/book-libraries/"+lib+"/skipped-files", ""), 200)
	if queue["pending_count"] != float64(1) {
		t.Fatal(queue)
	}
	first := queue["items"].([]any)[0].(map[string]any)["id"].(string)
	owner := user{ID: "owner", Profile: "owner", editsBooks: true}
	checkSkippedDraft := func(item, action, pattern string) {
		change := object{"item_id": item, "action": action}
		if pattern != "" {
			change["add_pattern"] = pattern
		}
		raw, _ := json.Marshal(object{"kind": "book_curation", "title": "Intake draft", "payload": object{"book_id": bookID, "skipped_files": []object{change}}})
		_, draft, err := s.agentCreateBookDraft(httptest.NewRequest("POST", "/api/v1/agent/drafts", nil), owner, raw)
		if err != nil {
			t.Fatal(err)
		}
		for _, step := range []string{"accept", "revert"} {
			body := `{"version":1}`
			handler := s.agentBookRevertDraft
			if step == "accept" {
				body = `{"version":1,"idempotency_key":"fixture-skip"}`
				handler = s.agentBookAcceptDraft
			}
			req := httptest.NewRequest("POST", "/api/v1/agent/drafts/"+draft+"/"+step, strings.NewReader(body))
			req.SetPathValue("draft", draft)
			rec := httptest.NewRecorder()
			if err = handler(rec, req, owner); err != nil {
				t.Fatal(err)
			}
			if rec.Code != 200 {
				t.Fatal(rec.Body.String())
			}
		}
	}
	checkSkippedDraft(first, "absorb_description", "")
	result := decode(request("POST", "/api/v1/book-libraries/"+lib+"/skipped-files/"+first+"/resolve", `{"action":"absorb_description"}`), 200)
	if result["status"] != "absorbed_description" {
		t.Fatal(result)
	}
	metadata := decode(request("GET", "/api/v1/books/"+bookID+"/metadata", ""), 200)
	if metadata["description"] != "A short useful description." {
		t.Fatal(metadata)
	}
	if err = os.WriteFile(filepath.Join(source, "Novel", "extra.txt"), []byte("Another short file."), 0600); err != nil {
		t.Fatal(err)
	}
	decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan", `{}`), 200)
	queue = decode(request("GET", "/api/v1/book-libraries/"+lib+"/skipped-files", ""), 200)
	second := queue["items"].([]any)[0].(map[string]any)["id"].(string)
	checkSkippedDraft(second, "ignore", "extra.txt")
	decode(request("POST", "/api/v1/book-libraries/"+lib+"/skipped-files/"+second+"/resolve", `{"action":"ignore","add_pattern":"extra.txt"}`), 200)
	if err = os.WriteFile(filepath.Join(source, "Novel", "readme.txt"), []byte("A small ebook."), 0600); err != nil {
		t.Fatal(err)
	}
	decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan", `{}`), 200)
	queue = decode(request("GET", "/api/v1/book-libraries/"+lib+"/skipped-files", ""), 200)
	third := queue["items"].([]any)[0].(map[string]any)["id"].(string)
	decoded := decode(request("POST", "/api/v1/book-libraries/"+lib+"/skipped-files/"+third+"/resolve", fmt.Sprintf(`{"action":"import_ebook","book_id":%q}`, bookID)), 200)
	if decoded["status"] != "imported_ebook" {
		t.Fatal(decoded)
	}
	var ebookPath string
	if err = db.QueryRow(ctx, `SELECT path FROM books WHERE id=$1`, bookID).Scan(&ebookPath); err != nil {
		t.Fatal(err)
	}
	sourceInfo, err := os.Stat(filepath.Join(source, "Novel", "readme.txt"))
	if err != nil {
		t.Fatal(err)
	}
	managedInfo, err := os.Stat(filepath.Join(managedRoot, ebookPath))
	if err != nil || !os.SameFile(sourceInfo, managedInfo) {
		t.Fatalf("ebook is not hardlinked: %v", err)
	}
	ebookSource := filepath.Join(source, "Novel", "readme.txt")
	original, e := os.ReadFile(ebookSource)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(ebookSource, []byte("changed synthetic source"), 0600); e != nil {
		t.Fatal(e)
	}
	changedRepair := request("POST", "/api/v1/books/"+bookID+"/rescan", `{}`)
	if changedRepair.Code != 409 || !strings.Contains(changedRepair.Body.String(), "book_repair_source_changed") {
		t.Fatal(changedRepair.Code, changedRepair.Body.String())
	}
	if e = os.WriteFile(ebookSource, original, 0600); e != nil {
		t.Fatal(e)
	}
	after, err := os.ReadFile(audioPath)
	if err != nil || !bytes.Equal(after, audio) {
		t.Fatal("source changed")
	}
}
func TestBookStorageMigrationFixture(t *testing.T) {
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
	target := filepath.Join(temp, "target")
	if err = os.MkdirAll(filepath.Join(source, "Book"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(media, 0700); err != nil {
		t.Fatal(err)
	}
	audio, err := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-f", "mp3", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	audioSource := filepath.Join(source, "Book", "audio.mp3")
	ebookSource := filepath.Join(source, "Book", "book.txt")
	ebook := []byte("第一章 开始\n合成内容\n")
	if err = os.WriteFile(audioSource, audio, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(ebookSource, ebook, 0600); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(media)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerBooks(mux)
	request := func(method, url, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, url, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-token"})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	decode := func(w *httptest.ResponseRecorder, status int) object {
		t.Helper()
		if w.Code != status {
			t.Fatalf("status=%d want=%d body=%s", w.Code, status, w.Body.String())
		}
		var o object
		if err = json.Unmarshal(w.Body.Bytes(), &o); err != nil {
			t.Fatal(err)
		}
		return o
	}
	lib := decode(request("POST", "/api/v1/book-libraries", fmt.Sprintf(`{"name":"Move","source_roots":[%q]}`, source)), 201)["id"].(string)
	decode(request("POST", "/api/v1/book-libraries/"+lib+"/scan", `{}`), 200)
	list := decode(request("GET", "/api/v1/books?library_id="+lib, ""), 200)
	book := list["items"].([]any)[0].(map[string]any)
	id := book["id"].(string)
	var audioPath, ebookPath, audioHash, ebookHash string
	if err = db.QueryRow(ctx, `SELECT managed_path,source_sha256 FROM book_audio_files WHERE book_id=$1`, id).Scan(&audioPath, &audioHash); err != nil {
		t.Fatal(err)
	}
	if err = db.QueryRow(ctx, `SELECT path,sha256 FROM books WHERE id=$1`, id).Scan(&ebookPath, &ebookHash); err != nil {
		t.Fatal(err)
	}
	if audioHash != fmt.Sprintf("%x", sha256.Sum256(audio)) || ebookHash != fmt.Sprintf("%x", sha256.Sum256(ebook)) {
		t.Fatal("wrong digest for independent book files")
	}
	files := []struct {
		source, managed string
		data            []byte
	}{{audioSource, audioPath, audio}, {ebookSource, ebookPath, ebook}}
	checkFiles := func(base string, linked bool) {
		t.Helper()
		for _, file := range files {
			a, err := os.Stat(file.source)
			if err != nil {
				t.Fatal(err)
			}
			path := filepath.Join(base, file.managed)
			b, err := os.Stat(path)
			if err != nil || os.SameFile(a, b) != linked {
				t.Fatalf("%s: want hardlink=%t: %v", path, linked, err)
			}
			if data, err := os.ReadFile(path); err != nil || !bytes.Equal(data, file.data) {
				t.Fatalf("unexpected content in %s: %v", path, err)
			}
		}
	}
	checkFiles(media, false)
	decode(request("POST", "/api/v1/book-libraries/"+lib+"/export-sidecars", `{}`), 200)
	bad := filepath.Join(source, "do-not-create")
	decode(request("POST", "/api/v1/book-libraries/"+lib+"/migrations", fmt.Sprintf(`{"version":1,"target_storage_mode":"hardlink","managed_root":%q}`, bad)), 422)
	if _, err = os.Stat(bad); !os.IsNotExist(err) {
		t.Fatal("created path inside source")
	}
	job := decode(request("POST", "/api/v1/book-libraries/"+lib+"/migrations", fmt.Sprintf(`{"version":1,"target_storage_mode":"hardlink","managed_root":%q}`, target)), 202)
	if job["status"] != "completed" {
		t.Fatal(job)
	}
	checkFiles(target, true)
	if _, err = os.Stat(filepath.Join(target, "books", lib, id, ".wildstring", "manifest.json")); err != nil {
		t.Fatal(err)
	}
	decode(request("GET", "/api/v1/books/"+id+"/audiobook", ""), 200)
	job = decode(request("POST", "/api/v1/book-libraries/"+lib+"/migrations", `{"version":2,"target_storage_mode":"copy"}`), 202)
	if job["status"] != "completed" {
		t.Fatal(job)
	}
	checkFiles(target, false)
	jobs := decode(request("GET", "/api/v1/book-libraries/"+lib+"/migrations", ""), 200)
	if len(jobs["items"].([]any)) != 2 {
		t.Fatal(jobs)
	}
	recoveryJob := "synthetic-interrupted-" + lib
	stageDir := filepath.Join("books", lib, ".migration-"+recoveryJob)
	backup := filepath.Join(stageDir, "old-0")
	stage := filepath.Join(stageDir, "new-0")
	if err = os.MkdirAll(filepath.Join(target, stageDir), 0700); err != nil {
		t.Fatal(err)
	}
	originalManaged, err := os.ReadFile(filepath.Join(target, audioPath))
	if err != nil {
		t.Fatal(err)
	}
	if err = os.Rename(filepath.Join(target, audioPath), filepath.Join(target, backup)); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(target, audioPath), []byte("partial replacement"), 0600); err != nil {
		t.Fatal(err)
	}
	recovery := bookMigrationRecovery{OldRoot: target, NewRoot: target, TargetMode: "hardlink", Version: 3, Files: []bookMigrationRecoveryFile{{Path: audioPath, Stage: stage, Backup: backup}}}
	if _, err = db.Exec(ctx, `INSERT INTO book_migration_jobs(id,library_id,state,request,recovery) VALUES($1,$2,$3,$4,$5)`, recoveryJob, lib, object{"status": "running"}, object{}, recovery); err != nil {
		t.Fatal(err)
	}
	if err = s.recoverBookMigrations(ctx); err != nil {
		t.Fatal(err)
	}
	restored, err := os.ReadFile(filepath.Join(target, audioPath))
	if err != nil || !bytes.Equal(restored, originalManaged) {
		t.Fatalf("migration recovery: %v", err)
	}
	var recoveredStatus string
	if err = db.QueryRow(ctx, `SELECT state->>'status' FROM book_migration_jobs WHERE id=$1`, recoveryJob).Scan(&recoveredStatus); err != nil || recoveredStatus != "failed" {
		t.Fatalf("recovery status %q %v", recoveredStatus, err)
	}
	for _, file := range files {
		if err := os.WriteFile(filepath.Join(target, file.managed), []byte("edited"), 0600); err != nil {
			t.Fatal(err)
		}
		if after, err := os.ReadFile(file.source); err != nil || !bytes.Equal(after, file.data) {
			t.Fatalf("source changed: %s: %v", file.source, err)
		}
	}
}
