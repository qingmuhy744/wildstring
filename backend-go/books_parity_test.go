package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"encoding/xml"
	"fmt"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

// encodeInkInputBatch encodes (x, y, pressure) tuples into base64 Google Ink CodedStrokeInputBatch (for tests).
func encodeInkInputBatch(points [][3]float64) string {
	encodeRun := func(fieldNum uint64, vals []float64, scale float32) []byte {
		var packed []byte
		var prev int64
		for _, v := range vals {
			cur := int64(math.Round(v / float64(scale)))
			packed = binary.AppendVarint(packed, cur-prev)
			prev = cur
		}
		var run []byte
		run = binary.AppendUvarint(run, (1<<3)|2)
		run = binary.AppendUvarint(run, uint64(len(packed)))
		run = append(run, packed...)
		var sbuf [4]byte
		binary.LittleEndian.PutUint32(sbuf[:], math.Float32bits(scale))
		run = binary.AppendUvarint(run, (2<<3)|5)
		run = append(run, sbuf[:]...)
		var out []byte
		out = binary.AppendUvarint(out, (fieldNum<<3)|2)
		out = binary.AppendUvarint(out, uint64(len(run)))
		out = append(out, run...)
		return out
	}
	xs := make([]float64, len(points))
	ys := make([]float64, len(points))
	ps := make([]float64, len(points))
	for i, pt := range points {
		xs[i], ys[i], ps[i] = pt[0], pt[1], pt[2]
	}
	var payload []byte
	payload = append(payload, encodeRun(1, xs, 0.01)...)
	payload = append(payload, encodeRun(2, ys, 0.01)...)
	payload = append(payload, encodeRun(4, ps, 0.001)...)
	return base64.StdEncoding.EncodeToString(payload)
}

func openParityTestDB(t *testing.T) (*server, *http.ServeMux, user, string) {
	t.Helper()
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatalf("connect pg: %v", err)
	}
	t.Cleanup(db.Close)

	if _, err := db.Exec(ctx, applicationSchema+`INSERT INTO podcast_libraries(id,name) VALUES('family','Family') ON CONFLICT DO NOTHING;`); err != nil {
		t.Fatalf("apply schema: %v", err)
	}

	tmpDir := t.TempDir()
	root, err := os.OpenRoot(tmpDir)
	if err != nil {
		t.Fatalf("open root: %v", err)
	}
	t.Cleanup(func() { _ = root.Close() })

	s := &server{db: db, media: root}
	t.Cleanup(s.startBackground())
	mux := http.NewServeMux()
	s.registerBooks(mux)
	s.registerMainParity(mux)

	uid := newID("u_")
	if _, err := db.Exec(ctx, `INSERT INTO users(id, username, password_hash, profile, enabled)
		VALUES($1, $2, 'hash', 'owner', true)`, uid, "owner_"+uid); err != nil {
		t.Fatalf("insert user: %v", err)
	}
	t.Cleanup(func() {
		_, _ = db.Exec(context.Background(), `DELETE FROM users WHERE id=$1`, uid)
	})
	return s, mux, user{ID: uid, Profile: "owner"}, tmpDir
}

func makeMinimalPDF(text string) []byte {
	stream := fmt.Sprintf("BT /F1 12 Tf 72 720 Td (%s) Tj ET", text)
	var b bytes.Buffer
	b.WriteString("%PDF-1.4\n")
	offsets := []int{0}
	addObj := func(body string) {
		offsets = append(offsets, b.Len())
		fmt.Fprintf(&b, "%d 0 obj\n%s\nendobj\n", len(offsets)-1, body)
	}
	addObj("<< /Type /Catalog /Pages 2 0 R >>")
	addObj("<< /Type /Pages /Kids [3 0 R] /Count 1 >>")
	addObj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>")
	addObj(fmt.Sprintf("<< /Length %d >>\nstream\n%s\nendstream", len(stream), stream))
	addObj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
	xrefPos := b.Len()
	fmt.Fprintf(&b, "xref\n0 %d\n0000000000 65535 f \n", len(offsets))
	for _, off := range offsets[1:] {
		fmt.Fprintf(&b, "%010d 00000 n \n", off)
	}
	fmt.Fprintf(&b, "trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n", len(offsets), xrefPos)
	return b.Bytes()
}

func TestInkCodecRoundtripAndValidation(t *testing.T) {
	pts := [][3]float64{
		{10.5, 20.25, 0.5},
		{11.0, 21.75, 0.75},
		{12.2, 25.0, 0.25},
	}
	enc := encodeInkInputBatch(pts)
	got, err := decodeInkInputBatch(enc)
	if err != nil {
		t.Fatalf("decodeInkInputBatch failed: %v", err)
	}
	if len(got) != len(pts) {
		t.Fatalf("point count mismatch: got %d want %d", len(got), len(pts))
	}
	for i := range pts {
		if abs := got[i][0] - pts[i][0]; abs < -0.02 || abs > 0.02 {
			t.Fatalf("x[%d] mismatch: got %v want %v", i, got[i][0], pts[i][0])
		}
		if abs := got[i][1] - pts[i][1]; abs < -0.02 || abs > 0.02 {
			t.Fatalf("y[%d] mismatch: got %v want %v", i, got[i][1], pts[i][1])
		}
		if abs := got[i][2] - pts[i][2]; abs < -0.01 || abs > 0.01 {
			t.Fatalf("p[%d] mismatch: got %v want %v", i, got[i][2], pts[i][2])
		}
	}
	for _, bad := range []string{"", "!!!notbase64!!!", encodeInkInputBatch([][3]float64{{999, 10, 0.5}})} {
		if _, err := decodeInkInputBatch(bad); err == nil {
			t.Fatalf("expected error for invalid ink batch %q", bad)
		}
	}
}

func TestReferencesAlignerExactAndFuzzy(t *testing.T) {
	chapters := []refChapter{
		{
			Spine: 0,
			Blocks: []refBlock{
				{BlockIndex: 0, Text: "序言：这是一段不相关的开场白文字用于测试定位。"},
			},
		},
		{
			Spine: 1,
			Blocks: []refBlock{
				{BlockIndex: 0, Text: "林间的微风吹过古老的松树，带来清凉的松脂香气。"},
				{BlockIndex: 1, Text: "远处的钟声敲响了七下，山谷里的雾气渐渐散去。"},
				{BlockIndex: 2, Text: "他推开木门走上石阶，看见窗台上摆着一盏煤油灯。"},
			},
		},
	}
	segments := []transcriptSegment{
		{Start: 0.0, End: 4.0, Text: "林间的微风吹过古老的松树，带来清凉的松脂香气。"},
		{Start: 4.1, End: 8.5, Text: "远处的钟声敲响了七下，山谷里的雾气渐渐散去。"},
		{Start: 8.6, End: 12.0, Text: "他推开木门走上石阶，看见窗台上摆着一盏煤油灯。"},
	}
	res := locateTranscriptReference(segments, chapters)
	if res.Status != "matched" || res.Range == nil || res.Range[0] != 1 {
		t.Fatalf("expected exact match on spine 1, got %+v", res)
	}
	pAnchors := alignChapterBlocks(segments, chapters[1].Blocks)
	if len(pAnchors) != 3 || pAnchors[0].StartMS != 0 || pAnchors[2].EndMS != 12000 {
		t.Fatalf("unexpected paragraph anchors: %+v", pAnchors)
	}
	// Fuzzy match with slight ASR typo.
	fuzzySegs := []transcriptSegment{
		{Start: 0.0, End: 4.0, Text: "林间的微风吹过古来的松树带来清凉的松脂香汽"},
		{Start: 4.1, End: 8.5, Text: "远处的钟声敲响了七下山谷里的雾气渐渐散去啦"},
		{Start: 8.6, End: 12.0, Text: "他推开木门走上石阶看见窗台上摆着一盏煤油登"},
	}
	fRes := locateTranscriptReference(fuzzySegs, chapters)
	if fRes.Status != "matched" || fRes.Range == nil || fRes.Range[0] != 1 {
		t.Fatalf("expected fuzzy match on spine 1, got %+v", fRes)
	}
}

func TestPDFParserHelpers(t *testing.T) {
	outlineXML := []byte(`<?xml version="1.0"?><pdf2xml><outline><item page="1">Chapter 1</item><outline><item page="3">Section 1.1</item></outline></outline></pdf2xml>`)
	entries := parsePDFOutlineXML(outlineXML, 5)
	if len(entries) != 2 || entries[0]["title"] != "Chapter 1" || entries[0]["spine_index"] != 0 || entries[1]["level"] != 1 || entries[1]["spine_index"] != 2 {
		t.Fatalf("unexpected outline entries: %+v", entries)
	}
	bboxXML := []byte(`<doc><page width="100" height="200"><line xMin="10" yMin="20" xMax="50" yMax="30"><word xMin="10" yMin="20" xMax="30" yMax="30">Hello</word><word xMin="32" yMin="20" xMax="50" yMax="30">World</word></line></page></doc>`)
	lines := parsePDFBBoxLines(bboxXML)
	if len(lines) != 1 || lines[0][0] != 0.1 || lines[0][1] != 0.1 || lines[0][2] != 0.5 || lines[0][3] != 0.15 {
		t.Fatalf("unexpected lines: %+v", lines)
	}
	page, err := readPDFBBoxPage(xml.NewDecoder(bytes.NewReader(bboxXML)))
	if err != nil || page.width != 100 || page.height != 200 || len(page.words) != 2 || page.text[page.words[0].start:page.words[0].end] != "Hello" {
		t.Fatalf("unexpected bbox page: %+v, %v", page, err)
	}
}

func TestNoteSettingsInkNotesAndSearchParity(t *testing.T) {
	s, _, u, tmpDir := openParityTestDB(t)
	ctx := context.Background()

	libID := newID("bl_")
	bookID := newID("bk_")
	pdfBytes := makeMinimalPDF("WildString Parity PDF Page")
	sum := sha256.Sum256(pdfBytes)
	sha := hex.EncodeToString(sum[:])
	relPath := filepath.Join("books", bookID+".pdf")
	absPath := filepath.Join(tmpDir, relPath)
	if err := os.MkdirAll(filepath.Dir(absPath), 0o700); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	if err := os.WriteFile(absPath, pdfBytes, 0o600); err != nil {
		t.Fatalf("write pdf: %v", err)
	}

	if _, err := s.db.Exec(ctx, `WITH created AS (INSERT INTO book_libraries(id, name) VALUES($1, 'Test Lib') RETURNING id)
		INSERT INTO book_library_grants(library_id,user_id) SELECT id,$2 FROM created`, libID, u.ID); err != nil {
		t.Fatalf("insert book_library: %v", err)
	}
	t.Cleanup(func() { _, _ = s.db.Exec(context.Background(), `DELETE FROM book_libraries WHERE id=$1`, libID) })

	if _, err := s.db.Exec(ctx, `INSERT INTO books(id, library_id, title, authors, path, sha256, chapters, total_chars)
		VALUES($1,$2,'Test PDF','[]'::jsonb,$3,$4,'[{"title":"1","level":0,"blocks":[{"block_index":0,"tag":"p","runs":[],"text":"alpha beta","char_len":10}]}]'::jsonb,10)`,
		bookID, libID, relPath, sha); err != nil {
		t.Fatalf("insert book: %v", err)
	}

	call := func(h actorHandler, method, target, body string, pathVals map[string]string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, target, strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		for k, v := range pathVals {
			req.SetPathValue(k, v)
		}
		rec := httptest.NewRecorder()
		if err := h(rec, req, u); err != nil {
			if apiErr, ok := err.(apiError); ok {
				writeJSON(rec, apiErr.status, object{"detail": apiErr.code})
				return rec
			}
			t.Fatalf("%s %s error: %v", method, target, err)
		}
		return rec
	}

	// 1. Note settings defaults and strict validation.
	rec := call(s.getNoteSettings, "GET", "/api/v1/books/note-settings", "", nil)
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"sync_recognized_notes":false`) {
		t.Fatalf("unexpected default note-settings: %d %s", rec.Code, rec.Body.String())
	}
	badRec := call(s.putNoteSettings, "PUT", "/api/v1/books/note-settings", `{"sync_recognized_notes":1,"allow_worker_note_processing":false}`, nil)
	if badRec.Code != 422 {
		t.Fatalf("expected 422 for non-bool note settings, got %d %s", badRec.Code, badRec.Body.String())
	}

	// 2. Save Google Ink v1 stroke.
	inkB64 := encodeInkInputBatch([][3]float64{{10, 20, 0.4}, {20, 30, 0.8}})
	putInkBody := fmt.Sprintf(`{"version":0,"format":"google_ink_v1","strokes":[{"tool":"pen","family":"pressure_pen","color":123456,"size":2.5,"inputs":%q}]}`, inkB64)
	pv := map[string]string{"book": bookID, "sha256": sha, "page": "0"}
	// The text extract and the image sent to the model must use the same page region.
	area := `{"left":0,"top":0,"right":1,"bottom":0.2,"image":false}`
	if r := call(s.bookPDFExcerpt, "POST", "/excerpt", area, pv); r.Code != 200 || r.Body.String() != "WildString Parity PDF Page" {
		t.Fatalf("excerpt %d %q", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFExcerpt, "POST", "/excerpt", strings.Replace(area, "false", "true", 1), pv); r.Code != 200 || !validMusicCover(r.Body.Bytes()) || r.Header().Get("Content-Type") != "image/jpeg" {
		t.Fatalf("image excerpt %d", r.Code)
	}
	if r := call(s.bookPDFExcerpt, "POST", "/excerpt", strings.Replace(area, "0.2", "0.01", 1), pv); r.Code != 200 || r.Body.Len() != 0 {
		t.Fatalf("text outside selection: %s", r.Body.String())
	}
	if r := call(s.bookPDFExcerpt, "POST", "/excerpt", strings.Replace(area, "0.2", "1.01", 1), pv); r.Code != 422 {
		t.Fatalf("out of bounds selection: %d", r.Code)
	}
	pv["sticky"] = "80a31fe1-f9fa-4dc9-a994-9bceeb166025"
	pin := `{"version":0,"text":"便签","x":0.25,"y":0.75}`
	for _, step := range []struct {
		method, uri, body string
		status            int
		want              string
	}{
		{"PUT", "/sticky", pin, 200, `"version":1`},
		{"PUT", "/sticky", pin, 409, "conflict"},
		{"PUT", "/sticky", `{"version":1,"text":"out","x":1.1,"y":0}`, 422, ""},
		{"PUT", "/sticky", fmt.Sprintf(`{"version":1,"x":0,"y":0,"strokes":[{"tool":"pen","family":"pressure_pen","color":123456,"size":2.5,"inputs":%q}]}`, inkB64), 200, `"version":2`},
		{"GET", "/sticky", "", 200, inkB64},
		{"DELETE", "/sticky?version=1", "", 409, "conflict"},
		{"DELETE", "/sticky?version=2", "", 204, ""},
		{"GET", "/sticky", "", 404, "not_found"},
	} {
		r := call(s.bookPDFSticky, step.method, step.uri, step.body, pv)
		if r.Code != step.status || !strings.Contains(r.Body.String(), step.want) {
			t.Fatalf("%s %s: %d %s", step.method, step.uri, r.Code, r.Body.String())
		}
		if step.method == "GET" && r.Code == 200 {
			list := call(s.bookPDFStickies, "GET", "/stickies", "", pv)
			if list.Code != 200 || !strings.Contains(list.Body.String(), `"x":0.25`) || strings.Contains(list.Body.String(), inkB64) {
				t.Fatalf("sticky summary: %s", list.Body)
			}
			owner := u.ID
			u.ID = "another-account"
			other := call(s.bookPDFSticky, "GET", "/sticky", "", pv)
			u.ID = owner
			if other.Code != 404 {
				t.Fatalf("private sticky visible: %d", other.Code)
			}
		}
	}
	delete(pv, "sticky")
	if r := call(s.bookPDFPutInk, "PUT", "/ink", putInkBody, pv); r.Code != 200 || !strings.Contains(r.Body.String(), `"version":1`) {
		t.Fatalf("put ink failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFGetInk, "GET", "/ink?include_geometry=true", "", pv); r.Code != 200 || !strings.Contains(r.Body.String(), `"pressures"`) || !strings.Contains(r.Body.String(), `"format":"google_ink_v1"`) {
		t.Fatalf("get ink with geometry failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFInkPages, "GET", "/ink-pages", "", pv); r.Code != 200 || !strings.Contains(r.Body.String(), `"count":1`) {
		t.Fatalf("ink-pages failed: %d %s", r.Code, r.Body.String())
	}

	// 3. Auto ink-note denied when sync_recognized_notes=false.
	autoNote := `{"ink_version":1,"language":"zh-Hans","mode":"auto","text":"手写笔记关键词","bboxes":[[0.1,0.2,0.5,0.3]]}`
	if r := call(s.bookPDFPutInkNote, "PUT", "/ink-note", autoNote, pv); r.Code != 403 {
		t.Fatalf("expected 403 when sync disabled, got %d %s", r.Code, r.Body.String())
	}
	if r := call(s.putNoteSettings, "PUT", "/api/v1/books/note-settings", `{"sync_recognized_notes":true,"allow_worker_note_processing":false}`, nil); r.Code != 200 {
		t.Fatalf("enable note sync failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFPutInkNote, "PUT", "/ink-note", autoNote, pv); r.Code != 200 || !strings.Contains(r.Body.String(), `"edited":false`) {
		t.Fatalf("put auto ink-note failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFInkNotes, "GET", "/ink-notes", "", pv); r.Code != 200 || !strings.Contains(r.Body.String(), "手写笔记关键词") {
		t.Fatalf("ink-notes failed: %d %s", r.Code, r.Body.String())
	}

	// 4. Cross-book notes search finds ink note.
	if r := call(s.searchBookNotes, "GET", "/api/v1/books/notes/search?q="+urlEncode("关键词"), "", nil); r.Code != 200 || !strings.Contains(r.Body.String(), `"kind":"pdf_ink"`) {
		t.Fatalf("notes search failed: %d %s", r.Code, r.Body.String())
	}

	// 5. PDF outline / lines / search / detail.png against real poppler tools.
	if r := call(s.bookPDFOutline, "GET", "/outline", "", pv); r.Code != 200 || !strings.HasPrefix(strings.TrimSpace(r.Body.String()), "[") {
		t.Fatalf("pdf outline failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFLines, "GET", "/lines", "", pv); r.Code != 200 || strings.Contains(r.Body.String(), "WildString") {
		t.Fatalf("pdf lines failed or leaked text: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFSearch, "GET", "/search?q=Parity", "", pv); r.Code != 200 || !strings.Contains(r.Body.String(), `"items"`) || !strings.Contains(r.Body.String(), "Parity") {
		t.Fatalf("pdf search failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFDetailImage, "GET", "/detail.png?edge=600&left=0&top=0&right=0.5&bottom=0.5", "", pv); r.Code != 200 || r.Header().Get("Content-Type") != "image/png" {
		t.Fatalf("pdf detail.png failed: %d %s", r.Code, r.Header().Get("Content-Type"))
	}

	// 6. Manual override & delete ink-note.
	manualNote := `{"ink_version":1,"language":"zh-Hans","mode":"manual","text":"修改后文本"}`
	if r := call(s.bookPDFPutInkNote, "PUT", "/ink-note", manualNote, pv); r.Code != 200 || !strings.Contains(r.Body.String(), `"edited":true`) {
		t.Fatalf("put manual ink-note failed: %d %s", r.Code, r.Body.String())
	}
	if r := call(s.bookPDFDeleteInkNote, "DELETE", "/ink-note", "", pv); r.Code != 204 {
		t.Fatalf("delete ink-note failed: %d %s", r.Code, r.Body.String())
	}
}

func urlEncode(s string) string {
	req := httptest.NewRequest("GET", "/", nil)
	q := req.URL.Query()
	q.Set("q", s)
	return q.Get("q")
}

func TestComputeWorkersRequiresTrackIDAndReviewToolsWired(t *testing.T) {
	s, _, u, _ := openParityTestDB(t)
	ctx := context.Background()

	// A missing podcast_id must identify the query field to API clients.
	batches := httptest.NewRecorder()
	if err := s.computeBatches(batches, httptest.NewRequest("GET", "/api/v1/compute/batches", nil), u); err != nil {
		t.Fatal(err)
	}
	var problem struct{ Detail []struct{ Loc []string } }
	if batches.Code != 422 || json.Unmarshal(batches.Body.Bytes(), &problem) != nil || len(problem.Detail) != 1 || len(problem.Detail[0].Loc) != 2 || problem.Detail[0].Loc[0] != "query" || problem.Detail[0].Loc[1] != "podcast_id" {
		t.Fatalf("expected podcast_id validation detail: %d %s", batches.Code, batches.Body)
	}

	// Missing track_id must return 422.
	req := httptest.NewRequest("GET", "/api/v1/compute/workers", nil)
	rec := httptest.NewRecorder()
	if err := s.computeWorkers(rec, req, u); err != nil {
		t.Fatalf("computeWorkers unexpected err: %v", err)
	}
	if rec.Code != 422 {
		t.Fatalf("expected 422 without track_id, got %d %s", rec.Code, rec.Body.String())
	}

	// Insert library, track, and bound worker.
	libID := newID("ml_")
	trackID := newID("tr_")
	workerID := newID("wk_")
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id, name, enabled) VALUES($1,'Music',true)`, libID); err != nil {
		t.Fatalf("insert library: %v", err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'editor')`, u.ID, libID); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _, _ = s.db.Exec(context.Background(), `DELETE FROM libraries WHERE id=$1`, libID) })
	if _, err := s.db.Exec(ctx, `INSERT INTO tracks(id, library_id, relative_path, size_bytes, mtime_ns, metadata, sort_key, search_text, trashed)
		VALUES($1,$2,'a.mp3',1,1,'{"title":"Song","artists":["Artist"],"status":"available"}'::jsonb,'song','song artist',false)`, trackID, libID); err != nil {
		t.Fatalf("insert track: %v", err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO transcription_workers(id, owner_user_id, name, token_prefix, token_hash, capabilities_json, protocol_version, last_seen_at)
		VALUES($1,$2,'GPU-1','ws_',$3,'{"job_types":["lyrics_align"],"after_chunk":true}'::jsonb,1,$4)`, workerID, u.ID, "hash_"+workerID, time.Now().UTC()); err != nil {
		t.Fatalf("insert worker: %v", err)
	}
	t.Cleanup(func() {
		_, _ = s.db.Exec(context.Background(), `DELETE FROM transcription_workers WHERE id=$1`, workerID)
	})
	if _, err := s.db.Exec(ctx, `INSERT INTO worker_libraries(worker_id, library_id) VALUES($1,$2)`, workerID, libID); err != nil {
		t.Fatalf("bind worker: %v", err)
	}

	req = httptest.NewRequest("GET", "/api/v1/compute/workers?track_id="+trackID, nil)
	rec = httptest.NewRecorder()
	if err := s.computeWorkers(rec, req, u); err != nil {
		t.Fatalf("computeWorkers with track_id err: %v", err)
	}
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"after_chunk":true`) || !strings.Contains(rec.Body.String(), `"online":true`) {
		t.Fatalf("unexpected computeWorkers response: %d %s", rec.Code, rec.Body.String())
	}

	// Verify review tools are registered and callable.
	for _, toolName := range []string{"get_lyrics_for_review", "list_podcast_transcripts", "get_podcast_transcript", "get_book_transcript_for_review"} {
		if extendedAgentTools[toolName] == nil {
			t.Fatalf("expected review tool %q registered in extendedAgentTools", toolName)
		}
		found := false
		for _, def := range agentTools {
			if def["name"] == toolName {
				found = true
				break
			}
		}
		if !found {
			t.Fatalf("expected review tool %q registered in agentTools", toolName)
		}
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family',$1,'editor') ON CONFLICT DO NOTHING`, u.ID); err != nil {
		t.Fatal(err)
	}
	u.editsPodcasts = true
	listRes, err := extendedAgentTools["list_podcast_transcripts"](s, httptest.NewRequest("POST", "/mcp", nil), u, json.RawMessage(`{}`))
	if err != nil {
		t.Fatalf("list_podcast_transcripts failed: %v", err)
	}
	m, _ := listRes.(object)
	if _, ok := m["items"]; !ok {
		t.Fatalf("list_podcast_transcripts missing items: %+v", listRes)
	}
}
