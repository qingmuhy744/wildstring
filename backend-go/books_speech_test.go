package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"io"
	"maps"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"testing"
	"time"
)

const (
	speechPath      = "books/b/ebook/tts"
	translationPath = "books/b/ebook/translate"
	preferencePath  = "books/b/tts-preferences"
)

var chineseEbookVoices = []string{"zh_male_1", "zh_male_2", "zh_female_1", "zh_female_2"}

func TestEbookVoices(t *testing.T) {
	original := []string{
		"warm_narrator", "calm_narrator", "bright_narrator", "deep_narrator",
		"gentle_storyteller", "lively_storyteller", "clear_reader", "soft_reader",
	}
	if want := slices.Concat(original, chineseEbookVoices); !slices.Equal(ebookVoices, want) {
		t.Fatalf("ebook voices = %v, want %v", ebookVoices, want)
	}
}

func speechFixture(t *testing.T) (*server, *http.ServeMux) {
	t.Helper()
	s, mux := readerTestServer(t)
	s.registerMainParity(mux)
	oversize := strings.Repeat("字", maxEbookParagraphRunes+1)
	chapters := `[{"blocks":[{"text":"  don’t\t stop——等…\u200b "},{"tag":"img","image_key":"im","text":""},{"text":"\u0001 "},{"text":"` + oversize + `"}]},` +
		`{"blocks":[{"text":"下一章"},{"text":"别泄露"}]}]`
	_, err := s.db.Exec(t.Context(), `
   INSERT INTO users(id,username,profile,password_hash) VALUES('editor','editor','user','x');
   INSERT INTO book_libraries(id,name) VALUES('lib','Reader');
   INSERT INTO book_library_grants(library_id,user_id,role) VALUES ('lib','owner','manager'),('lib','editor','editor'),('lib','listener','viewer');`)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(t.Context(), `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'editor',now()+interval '1 hour')`, tokenHash("editor")); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(t.Context(), `INSERT INTO books(id,library_id,title,path,authors,sha256,chapters,total_chars) VALUES
   ('b','lib','Test','b.epub','[]','rev1',$1::jsonb,20),
   ('c','lib','Other','c.txt','[]','rev2','[{"blocks":[{"text":"don’t stop——等…"}]}]',11)`, chapters); err != nil {
		t.Fatal(err)
	}
	return s, mux
}

func TestEbookPreferencesAndTranslation(t *testing.T) {
	s, mux := speechFixture(t)
	call := func(who, method, path string, input object, status int) object {
		t.Helper()
		return bookResponse(t, bookAPI(mux, who, method, path, input), status)
	}
	// D7A: engine_mode is strictly device-local and rejected as an unknown field.
	for _, input := range []object{
		{"voice_id": "unknown"},
		{"voice_id": "zh_male_3"},
		{"voice_id": strings.Repeat("a", 65)},
		{"speed": 2.01},
		{"speed": 0.499},
		{"engine_mode": "local"},
		{"target_lang": "zh"},
	} {
		call("owner", "PUT", preferencePath, input, 422)
	}
	p := object{"voice_id": "deep_narrator", "speed": 1.75, "target_lang": "en"}
	call("owner", "PUT", preferencePath, p, 200)
	got := call("owner", "GET", preferencePath, nil, 200)
	if len(got) != 3 || got["speed"] != 1.75 || got["voice_id"] != "deep_narrator" || got["target_lang"] != "en" {
		t.Fatal(got)
	}
	if _, hasEngine := got["engine_mode"]; hasEngine {
		t.Fatalf("unexpected engine_mode field: %v", got)
	}
	for _, voice := range chineseEbookVoices {
		p["voice_id"] = voice
		if got := call("owner", "PUT", preferencePath, object{"voice_id": voice}, 200); !maps.Equal(got, p) {
			t.Fatalf("updated preferences = %v, want %v", got, p)
		}
		if got := call("owner", "GET", preferencePath, nil, 200); !maps.Equal(got, p) {
			t.Fatalf("saved preferences = %v, want %v", got, p)
		}
	}
	for _, def := range []object{call("listener", "GET", preferencePath, nil, 200), call("owner", "GET", "books/c/tts-preferences", nil, 200)} {
		if len(def) != 3 || def["speed"] != 1.0 || def["voice_id"] != "warm_narrator" || def["target_lang"] != nil {
			t.Fatal(def)
		}
	}
	pos := object{"spine_index": 0, "block_index": 0}
	if got := call("editor", "POST", speechPath, object{"spine_index": 0, "block_index": 0, "voice_id": "zh_male_3"}, 422); got["detail"] != "invalid_request" {
		t.Fatal(got)
	}
	for _, input := range []object{{}, {"spine_index": 0}, {"spine_index": -1, "block_index": 0}, {"spine_index": 0, "block_index": 0, "audio_base64": "fake"}, {"spine_index": 0, "block_index": 0, "wait_ms": 15001}, {"spine_index": 0, "block_index": 0, "prefetch": 4}, {"spine_index": 0, "block_index": 0, "speed": 0}} {
		call("editor", "POST", speechPath, input, 422)
	}
	call("editor", "POST", speechPath, object{"spine_index": 1, "block_index": 2}, 404)
	for _, block := range []int{1, 2} {
		if got := call("owner", "POST", speechPath, object{"spine_index": 0, "block_index": block}, 422); got["detail"] != "empty_tts_block" {
			t.Fatal(got)
		}
	}
	// Paragraph rune cap enforced on both TTS and translate.
	if got := call("owner", "POST", speechPath, object{"spine_index": 0, "block_index": 3}, 422); got["detail"] != "ebook_block_too_large" {
		t.Fatal(got)
	}
	if got := call("owner", "POST", translationPath, object{"spine_index": 0, "block_index": 3, "target_lang": "zh-CN"}, 422); got["detail"] != "ebook_block_too_large" {
		t.Fatal(got)
	}
	// D6A: viewer gets 403 on TTS and translation cache misses.
	if got := call("listener", "POST", speechPath, pos, 403); got["detail"] != "permission_denied" {
		t.Fatal(got)
	}
	if got := call("editor", "POST", speechPath, pos, 503); got["detail"] != "tts_worker_unavailable" {
		t.Fatal(got)
	}
	call("editor", "POST", translationPath, object{"spine_index": 0, "block_index": 0, "target_lang": "en", "translation": "fake"}, 422)
	input := object{"spine_index": 0, "block_index": 0, "target_lang": "zh-CN"}
	if got := call("listener", "POST", translationPath, input, 403); got["detail"] != "permission_denied" {
		t.Fatal(got)
	}
	if got := call("editor", "POST", translationPath, input, 503); got["detail"] != "translation_provider_unavailable" {
		t.Fatal(got)
	}
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		if !bytes.Contains(data, []byte("don’t stop——等…")) || bytes.Contains(data, []byte("别泄露")) || bytes.Contains(data, []byte("search_archive")) {
			t.Errorf("wrong model context: %s", data)
		}
		writeJSON(w, 200, object{"choices": []object{{"message": object{"role": "assistant", "content": "  不要停——等…  "}}}})
	}))
	defer model.Close()
	call("owner", "POST", "agent/connections", object{"name": "synthetic", "model": "translator", "base_url": model.URL}, 200)
	// D6A: personal chat-LLM fallback translation is strictly isolated to owner.
	if got := call("owner", "POST", translationPath, input, 200); got["source"] != "model" || got["model"] != "translator" || got["translation"] != "不要停——等…" {
		t.Fatal(got)
	}
	if got := call("owner", "POST", translationPath, input, 200); got["source"] != "cache" || got["translation"] != "不要停——等…" {
		t.Fatal(got)
	}
	call("editor", "POST", translationPath, input, 503)
	call("listener", "POST", translationPath, input, 403)
	call("editor", "POST", "books/c/ebook/translate", input, 503)
	input["target_lang"] = "en"
	call("editor", "POST", translationPath, input, 503)
	input["target_lang"] = "zh-CN"
	if _, err := s.db.Exec(t.Context(), `DELETE FROM book_library_grants WHERE user_id='listener'`); err != nil {
		t.Fatal(err)
	}
	call("listener", "POST", translationPath, input, 404)
	call("listener", "POST", speechPath, pos, 404)
	call("listener", "GET", preferencePath, nil, 404)
	call("listener", "PUT", preferencePath, p, 404)
}

func TestEbookWorkerReaderRoundTrip(t *testing.T) {
	s, mux := speechFixture(t)
	ctx := t.Context()
	if _, err := s.db.Exec(ctx, `INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash)
     VALUES('node','owner','Test','test',$1)`, tokenHash("fixture-tts")); err != nil {
		t.Fatal(err)
	}
	sql := func(q string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q); err != nil {
			t.Fatal(err)
		}
	}
	caps := object{"job_types": []string{"ebook_tts", "ebook_translate"}, "ebook_tts": true, "tts_model": "voice", "ebook_translate": true, "translation_model": "translate"}
	worker := func(path string, body object) *httptest.ResponseRecorder {
		data, _ := json.Marshal(body)
		r := httptest.NewRequestWithContext(ctx, "POST", "/api/v1/podcasts/transcription-jobs/"+path, bytes.NewReader(data))
		r.Header.Set("X-WildString-Worker-Protocol", "1")
		r.Header.Set("Authorization", "Bearer fixture-tts")
		r.Header.Set("Idempotency-Key", path)
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, r)
		return rec
	}
	pos := object{"spine_index": 0, "block_index": 0}
	if rec := worker("claim", object{"capabilities": caps}); rec.Code != 204 {
		t.Fatal(rec.Code, rec.Body)
	}
	bookResponse(t, bookAPI(mux, "editor", "POST", speechPath, pos), 503)
	sql("INSERT INTO worker_book_libraries VALUES ('node','lib'); UPDATE transcription_workers SET last_seen_at=NULL")
	claims := make(chan *httptest.ResponseRecorder, 1)
	go func() { claims <- worker("claim", object{"capabilities": caps, "wait_sec": 15}) }()
	// Wait for the committed heartbeat before enqueueing, to exercise wakeup.
	for deadline := time.Now().Add(3 * time.Second); ; {
		var online bool
		if err := s.db.QueryRow(ctx, `SELECT last_seen_at IS NOT NULL FROM transcription_workers`).Scan(&online); err != nil {
			t.Fatal(err)
		}
		if online {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("no worker heartbeat")
		}
		time.Sleep(10 * time.Millisecond)
	}
	replies := make(chan *httptest.ResponseRecorder, 1)
	go func() { replies <- bookAPI(mux, "editor", "POST", speechPath, pos) }()
	var claim object
	select {
	case got := <-claims:
		claim = bookResponse(t, got, 200)
	case got := <-replies:
		t.Fatalf("premature response %d %s", got.Code, got.Body)
	case <-time.After(3 * time.Second):
		t.Fatal("idle worker did not wake")
	}
	if claim["job_type"] != "ebook_tts" || claim["text"] != "don’t stop——等…" || claim["voice_id"] != "warm_narrator" {
		t.Fatal(claim)
	}
	audio := rssFixtureWAV()
	result := object{"protocol_version": 1, "job_type": "ebook_tts", "tts_model": "voice", "format": "wav", "audio_base64": base64.StdEncoding.EncodeToString(audio), "duration_ms": 1000}
	complete := claim["job_id"].(string) + "/complete"
	bookResponse(t, worker(complete, result), 200)
	if got := bookResponse(t, worker(complete, result), 200); got["idempotent"] != true {
		t.Fatal(got)
	}
	ready := bookResponse(t, <-replies, 200)
	if ready["source"] != "worker" || ready["status"] != "ready" || ready["duration_ms"] != 1000.0 || ready["format"] != "wav" {
		t.Fatal(ready)
	}
	// D6A: viewer can read cached TTS and stream audio via Range, without triggering prefetch.
	viewerHit := bookResponse(t, bookAPI(mux, "listener", "POST", speechPath, object{"spine_index": 0, "block_index": 0, "prefetch": 1}), 200)
	if viewerHit["source"] != "cache" || viewerHit["cache_key"] != ready["cache_key"] {
		t.Fatal(viewerHit)
	}
	var queuedByViewer int
	if err := s.db.QueryRow(ctx, `SELECT count(*) FROM compute_jobs WHERE status='queued' AND job_type='ebook_tts'`).Scan(&queuedByViewer); err != nil || queuedByViewer != 0 {
		t.Fatalf("viewer must not trigger prefetch: count=%d err=%v", queuedByViewer, err)
	}
	path := ready["audio_url"].(string)
	r := httptest.NewRequest("GET", path, nil)
	r.AddCookie(&http.Cookie{Name: cookieName, Value: "listener"})
	r.Header.Set("Range", "bytes=2-10")
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, r)
	if rec.Code != 206 || rec.Header().Get("Accept-Ranges") != "bytes" || !bytes.Equal(rec.Body.Bytes(), audio[2:11]) {
		t.Fatal(rec.Code, rec.Header())
	}
	// A cached request by editor skips empty/oversize blocks and prepares the next readable paragraph across a chapter.
	next := object{"spine_index": 0, "block_index": 0, "prefetch": 1, "speed": 1.5}
	hit := bookResponse(t, bookAPI(mux, "owner", "POST", speechPath, next), 200)
	if hit["source"] != "cache" || hit["cache_key"] != ready["cache_key"] {
		t.Fatal(hit)
	}
	prefetched := bookResponse(t, worker("claim", object{"capabilities": caps, "wait_sec": 3}), 200)
	if prefetched["text"] != "下一章" {
		t.Fatal(prefetched)
	}
	queued := bookResponse(t, bookAPI(mux, "owner", "POST", speechPath, object{"spine_index": 1, "block_index": 0, "wait_ms": 0}), 202)
	if queued["job_id"] != prefetched["job_id"] || queued["status"] != "queued" {
		t.Fatal(queued)
	}
	bookResponse(t, worker(prefetched["job_id"].(string)+"/complete", result), 200)
	input := object{"spine_index": 0, "block_index": 0, "target_lang": "en"}
	go func() { replies <- bookAPI(mux, "editor", "POST", translationPath, input) }()
	tr := bookResponse(t, worker("claim", object{"capabilities": caps, "wait_sec": 3}), 200)
	if tr["target_lang"] != "en" || tr["job_type"] != "ebook_translate" || tr["text"] != claim["text"] {
		t.Fatal(tr)
	}
	bookResponse(t, worker(tr["job_id"].(string)+"/complete", object{"protocol_version": 1, "job_type": "ebook_translate", "translation_model": "translate", "translation": "Don't stop."}), 200)
	if got := bookResponse(t, <-replies, 200); got["source"] != "worker" || got["model"] != "translate" {
		t.Fatal(got)
	}
	// Shared Worker translation is readable by viewer, editor, and owner.
	for _, who := range []string{"listener", "editor", "owner"} {
		if got := bookResponse(t, bookAPI(mux, who, "POST", translationPath, input), 200); got["source"] != "cache" || got["translation"] != "Don't stop." {
			t.Fatalf("%s: %v", who, got)
		}
	}
	sql("DELETE FROM worker_book_libraries; DELETE FROM book_library_grants WHERE user_id='listener'")
	bookResponse(t, bookAPI(mux, "listener", "GET", strings.TrimPrefix(path, "/api/v1/"), nil), 404)
	bookResponse(t, bookAPI(mux, "listener", "POST", speechPath, pos), 404)
	if got := bookResponse(t, bookAPI(mux, "owner", "POST", translationPath, input), 200); got["source"] != "cache" || got["translation"] != "Don't stop." {
		t.Fatal(got)
	}
	if got := bookResponse(t, bookAPI(mux, "owner", "POST", speechPath, pos), 200); got["source"] != "cache" {
		t.Fatal(got)
	}
}

func TestEbookCacheDeleteCleanup(t *testing.T) {
	writeClip := func(s *server, book, key string, data []byte) string {
		t.Helper()
		if err := s.media.MkdirAll(ebookTTSCacheDir, 0700); err != nil {
			t.Fatal(err)
		}
		path := ebookTTSPath(key, "wav")
		if err := s.media.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := s.db.Exec(t.Context(), `INSERT INTO book_paragraph_tts(book_id,block_text_sha256,voice_id,cache_key,duration_ms,format,model,size_bytes)
		 VALUES($1,$2,'warm_narrator',$3,1000,'wav','voice',$4)`, book, ebookTextSHA(key), key, len(data)); err != nil {
			t.Fatal(err)
		}
		return path
	}
	exists := func(s *server, rel string) bool {
		_, err := s.media.Stat(rel)
		return err == nil
	}

	t.Run("deleteBook removes TTS files", func(t *testing.T) {
		s, mux := speechFixture(t)
		clip := writeClip(s, "b", "delbook1", rssFixtureWAV())
		resp := bookAPI(mux, "owner", "DELETE", "books/b", nil)
		if resp.Code != 204 {
			t.Fatalf("status=%d body=%s", resp.Code, resp.Body.String())
		}
		if exists(s, clip) {
			t.Fatalf("expected %s to be deleted", clip)
		}
	})

	t.Run("deleteBookLibrary removes TTS files", func(t *testing.T) {
		s, mux := speechFixture(t)
		clip1 := writeClip(s, "b", "dellib1", rssFixtureWAV())
		clip2 := writeClip(s, "c", "dellib2", rssFixtureWAV())
		resp := bookAPI(mux, "owner", "DELETE", "book-libraries/lib", nil)
		if resp.Code != 204 {
			t.Fatalf("status=%d body=%s", resp.Code, resp.Body.String())
		}
		if exists(s, clip1) || exists(s, clip2) {
			t.Fatalf("expected library clips to be deleted: %s %s", clip1, clip2)
		}
	})

	t.Run("removeBookCarrier ebook removes TTS files and prefs", func(t *testing.T) {
		s, mux := speechFixture(t)
		if err := s.media.MkdirAll("books/lib", 0700); err != nil {
			t.Fatal(err)
		}
		if err := s.media.WriteFile("books/lib/b.mp3", []byte("mp3"), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := s.db.Exec(t.Context(), `
			INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title)
			VALUES('b',0,'k1',100,1,'books/lib/b.mp3','b.mp3',1000,'mp3',100,0,'Ch1');
			INSERT INTO book_tts_preferences(user_id,book_id,voice_id,speed) VALUES('owner','b','warm_narrator',1);
			INSERT INTO book_paragraph_translations(book_id,user_id,block_text_sha256,target_lang,translation,model) VALUES('b',NULL,'h1','en','hi','m');
		`); err != nil {
			t.Fatal(err)
		}
		clip := writeClip(s, "b", "delcarrier1", rssFixtureWAV())
		bookResponse(t, bookAPI(mux, "owner", "DELETE", "books/b/carriers/ebook", nil), 200)
		if exists(s, clip) {
			t.Fatalf("expected %s to be deleted", clip)
		}
		for _, table := range []string{"book_tts_preferences", "book_paragraph_translations", "book_paragraph_tts"} {
			var n int
			if err := s.db.QueryRow(t.Context(), `SELECT count(*) FROM `+table+` WHERE book_id='b'`).Scan(&n); err != nil || n != 0 {
				t.Fatalf("%s retained %d rows (err=%v)", table, n, err)
			}
		}
		// Ensure unused import guard when os is referenced.
		if _, err := s.media.Stat(clip); !os.IsNotExist(err) {
			t.Fatalf("expected not exist, got %v", err)
		}
	})
}
