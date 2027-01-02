package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

func TestWorkerEbookAudio(t *testing.T) {
	ogg := make([]byte, 28)
	copy(ogg, "OggS")
	ogg[26], ogg[27] = 1, 19
	opus := append(ogg, []byte("OpusHead\x01\x01\x00\x00\x80\xbb\x00\x00\x00\x00\x00")...)
	vorbis := append(ogg, []byte("\x01vorbis")...)
	wav := rssFixtureWAV()
	for _, tc := range []struct {
		format string
		data   []byte
		valid  bool
	}{
		{"wav", wav, true}, {"wav", wav[:12], false}, {"wav", opus, false},
		{"opus", opus, true}, {"ogg", opus, true}, {"ogg", vorbis, true},
		{"opus", vorbis, false}, {"ogg", ogg, false}, {"ogg", wav, false}, {"mp3", wav, false},
	} {
		body := workerResult{DurationMS: 200, Format: tc.format, AudioBase64: base64.StdEncoding.EncodeToString(tc.data)}
		if _, err := body.ebookAudio(); (err == nil) != tc.valid {
			t.Errorf("%s %.10q: %v", tc.format, tc.data, err)
		}
	}
	large := make([]byte, (16<<20)+1)
	copy(large, wav)
	result := workerResult{DurationMS: 1, Format: "wav", AudioBase64: base64.StdEncoding.EncodeToString(large)}
	if _, err := result.ebookAudio(); !errors.Is(err, failure(413, "ebook_audio_too_large")) {
		t.Fatal("oversize audio accepted", err)
	}
}

func TestWorkerEbookProtocol(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	mux := http.NewServeMux()
	s.registerMainParity(mux)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES ('admin','admin','x','owner'),('reader','reader','x','user');
 INSERT INTO book_libraries(id,name) VALUES('library','Test');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('library','reader','editor');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
 ('book','library','secret title','[]','book.txt','revision','[{"blocks":[{"text":"secret  text"},{"text":"next"},{"text":"third"}]}]',20);`)
	exec(`INSERT INTO transcription_workers (id,owner_user_id,name,token_prefix,token_hash) VALUES ('node','admin','Test','unit',$1),('other','admin','Other','oth',$2)`, tokenHash("unit"), tokenHash("other"))
	workerAs := func(token, path string, body object, status int) object {
		t.Helper()
		raw, _ := json.Marshal(body)
		method := http.MethodPost
		if body == nil {
			method = http.MethodGet
		}
		r := httptest.NewRequest(method, "/api/v1/podcasts/transcription-jobs/"+path, bytes.NewReader(raw))
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("X-WildString-Worker-Protocol", "1")
		r.Header.Set("Idempotency-Key", "test")
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, r)
		if rec.Code != status {
			t.Fatalf("%s: got %d, want %d: %.200s", path, rec.Code, status, rec.Body.String())
		}
		var result object
		if status == 200 {
			if err := json.Unmarshal(rec.Body.Bytes(), &result); err != nil {
				t.Fatal(err)
			}
		}
		return result
	}
	worker := func(path string, body object, status int) object {
		t.Helper()
		return workerAs("unit", path, body, status)
	}
	const model = "Zyphra/ZONOS3-Mini"
	caps := object{"job_types": []string{"ebook_tts", "ebook_translate"}, "ebook_tts": true, "tts_model": model, "ebook_translate": true, "translation_model": "test-translator"}
	claim := func(c object, status int) object {
		t.Helper()
		return worker("claim", object{"protocol_version": 1, "capabilities": c}, status)
	}
	checkModel := func(kind, want string) {
		t.Helper()
		if got, err := ebookWorkerModel(ctx, s.db, "library", kind); err != nil || got != want {
			t.Fatalf("available %s: got %q, want %q: %v", kind, got, want, err)
		}
	}
	claim(object{"job_types": []string{"ebook_tts"}, "tts_model": model}, 422)
	claim(object{"job_types": []string{"ebook_translate"}, "ebook_translate": true}, 422)
	claim(caps, 204)
	checkModel("ebook_tts", "")
	exec("INSERT INTO worker_book_libraries VALUES('node','library')")
	checkModel("ebook_tts", model)
	checkModel("ebook_translate", "test-translator")
	exec("UPDATE transcription_workers SET last_seen_at=now()-interval '121 seconds' WHERE id='node'")
	checkModel("ebook_tts", "")
	claim(caps, 204)
	enqueue := func(kind string, opts ebookWorkerRequest) string {
		t.Helper()
		changed := s.workerQueue.subscribe()
		id, err := s.queueEbookJob(ctx, "reader", "book", kind, opts)
		if err != nil {
			t.Fatal(err)
		}
		select {
		case <-changed:
		default:
			t.Fatal("long poll not woken")
		}
		return id
	}
	opts := ebookWorkerRequest{Library: "library", Revision: "revision", Text: "next", Block: 1, Voice: "warm_narrator", Model: model, Prefetch: true}
	prefetch := enqueue("ebook_tts", opts)
	opts.Block, opts.Text = 0, "secret text"
	tts := enqueue("ebook_tts", opts)
	opts.Prefetch = false
	if enqueue("ebook_tts", opts) != tts {
		t.Fatal("duplicate active paragraph")
	}
	opts.Model, opts.TargetLanguage, opts.Voice = "test-translator", "zh-CN", ""
	translation := enqueue("ebook_translate", opts)
	// Use a separate worker for wrong-type/wrong-model checks so 'node' remains authorized.
	workerAs("other", "claim", object{"protocol_version": 1, "capabilities": object{"job_types": []string{"audiobook"}}}, 204)
	workerAs("other", "claim", object{"protocol_version": 1, "capabilities": object{"job_types": []string{"ebook_tts"}, "ebook_tts": true, "tts_model": "other"}}, 204)
	item := claim(caps, 200)
	if item["job_id"] != tts || item["voice_id"] != "warm_narrator" || item["text"] != "secret text" || item["tts_model"] != model || item["nas_audio_url"] != nil || item["book_id"] != nil {
		t.Fatal(item)
	}
	worker(tts+"/audio", nil, 404)
	worker(tts+"/progress", object{"stage": "downloading"}, 200)
	rec := httptest.NewRecorder()
	if err := s.listTranscriptionWorkers(rec, httptest.NewRequest("GET", "/", nil), user{Profile: "owner"}); err != nil {
		t.Fatal(err)
	}
	if listed := rec.Body.String(); strings.Contains(listed, "secret") || !strings.Contains(listed, `"stage":"synthesizing"`) || !strings.Contains(listed, `"ebook_translate":1`) {
		t.Fatal(listed)
	}
	result := object{"job_type": "ebook_tts", "protocol_version": 1, "tts_model": model, "format": "wav", "duration_ms": 6000, "audio_base64": "not-valid"}
	worker(tts+"/complete", result, 422)
	result["audio_base64"] = base64.StdEncoding.EncodeToString(rssFixtureWAV())
	exec("DELETE FROM worker_book_libraries")
	worker(tts+"/progress", object{}, 409)
	worker(tts+"/complete", result, 409)
	exec("INSERT INTO worker_book_libraries VALUES('node','library')")
	if got := claim(caps, 200); got["job_id"] != tts {
		t.Fatal(got)
	}
	// Force the final job update to fail after the audio has been staged outside tx.
	exec("ALTER TABLE compute_jobs ADD CONSTRAINT reject_complete CHECK(status!='completed')")
	worker(tts+"/complete", result, 500)
	files, err := fs.ReadDir(s.media.FS(), ebookTTSCacheDir)
	if err != nil || len(files) != 0 {
		t.Fatal("uncommitted audio", files, err)
	}
	var cached bool
	if err = s.db.QueryRow(ctx, "SELECT EXISTS(SELECT FROM book_paragraph_tts)").Scan(&cached); err != nil || cached {
		t.Fatal("uncommitted cache", err)
	}
	exec("ALTER TABLE compute_jobs DROP CONSTRAINT reject_complete")
	worker(tts+"/complete", result, 200)
	if got := worker(tts+"/complete", result, 200); got["idempotent"] != true {
		t.Fatal(got)
	}
	var key string
	if err = s.db.QueryRow(ctx, "SELECT cache_key FROM book_paragraph_tts WHERE book_id='book' AND voice_id='warm_narrator' AND block_text_sha256=$1", ebookTextSHA("secret text")).Scan(&key); err != nil {
		t.Fatal(err)
	}
	if audio, err := s.media.ReadFile(ebookTTSPath(key, "wav")); err != nil || !bytes.Equal(audio, rssFixtureWAV()) {
		t.Fatal("missing audio", err)
	}
	// ON CONFLICT replacement removes the previous audio file cleanly.
	replaceOpts := ebookWorkerRequest{Library: "library", Revision: "revision", Text: "secret text", Block: 0, Voice: "warm_narrator", Model: model}
	replaceJob := enqueue("ebook_tts", replaceOpts)
	exec(`UPDATE compute_jobs SET created_at=now()-interval '1 minute' WHERE id=$1`, replaceJob)
	if got := claim(caps, 200); got["job_id"] != replaceJob {
		t.Fatal(got)
	}
	worker(replaceJob+"/complete", result, 200)
	var newKey string
	if err = s.db.QueryRow(ctx, "SELECT cache_key FROM book_paragraph_tts WHERE book_id='book' AND voice_id='warm_narrator' AND block_text_sha256=$1", ebookTextSHA("secret text")).Scan(&newKey); err != nil {
		t.Fatal(err)
	}
	if newKey == key {
		t.Fatal("expected cache_key rotation on replacement")
	}
	if _, err := s.media.Stat(ebookTTSPath(key, "wav")); !os.IsNotExist(err) {
		t.Fatalf("old audio file %s was not removed: %v", key, err)
	}
	if files, err := fs.ReadDir(s.media.FS(), ebookTTSCacheDir); err != nil || len(files) != 1 {
		t.Fatalf("expected exactly 1 audio file, got %v err=%v", files, err)
	}

	item = claim(caps, 200)
	if item["job_id"] != translation || item["target_lang"] != "zh-CN" || item["voice_id"] != nil || item["translation_model"] != "test-translator" {
		t.Fatal(item)
	}
	text := object{"job_type": "ebook_translate", "translation_model": "wrong", "translation": "译文"}
	worker(translation+"/complete", text, 422)
	text["translation_model"] = "test-translator"
	// Mid-flight demotion to viewer fails immediately and clears the lease.
	exec("UPDATE book_library_grants SET role='viewer' WHERE user_id='reader'")
	worker(translation+"/progress", object{}, 403)
	var status string
	var lease *time.Time
	if err = s.db.QueryRow(ctx, `SELECT status,lease_expires_at FROM compute_jobs WHERE id=$1`, translation).Scan(&status, &lease); err != nil || status != "failed" || lease != nil {
		t.Fatalf("demoted job not immediately failed: status=%s lease=%v err=%v", status, lease, err)
	}
	exec("UPDATE book_library_grants SET role='editor' WHERE user_id='reader'")
	translation2 := enqueue("ebook_translate", opts)
	if got := claim(caps, 200); got["job_id"] != translation2 {
		t.Fatal(got)
	}
	exec("UPDATE users SET enabled=false WHERE id='reader'")
	worker(translation2+"/complete", text, 403)
	if err = s.db.QueryRow(ctx, `SELECT status,lease_expires_at FROM compute_jobs WHERE id=$1`, translation2).Scan(&status, &lease); err != nil || status != "failed" || lease != nil {
		t.Fatalf("revoked job not immediately failed: status=%s lease=%v err=%v", status, lease, err)
	}
	exec("UPDATE users SET enabled=true WHERE id='reader'")
	translation3 := enqueue("ebook_translate", opts)
	if got := claim(caps, 200); got["job_id"] != translation3 {
		t.Fatal(got)
	}
	exec("UPDATE books SET sha256='new'")
	worker(translation3+"/complete", text, 409)
	if err = s.db.QueryRow(ctx, `SELECT status,lease_expires_at FROM compute_jobs WHERE id=$1`, translation3).Scan(&status, &lease); err != nil || status != "failed" || lease != nil {
		t.Fatalf("changed revision job not immediately failed: status=%s lease=%v err=%v", status, lease, err)
	}
	exec("UPDATE books SET sha256='revision'")
	translation4 := enqueue("ebook_translate", opts)
	if got := claim(caps, 200); got["job_id"] != translation4 {
		t.Fatal(got)
	}
	worker(translation4+"/complete", text, 200)
	text["translation"] = "changed"
	if got := worker(translation4+"/complete", text, 200); got["idempotent"] != true {
		t.Fatal(got)
	}
	var saved string
	if err = s.db.QueryRow(ctx, "SELECT translation FROM book_paragraph_translations WHERE book_id='book' AND user_id IS NULL AND target_lang='zh-CN'").Scan(&saved); err != nil || saved != "译文" {
		t.Fatal(saved, err)
	}
	// Prefetch job retry and negative-cache cooldown.
	if got := claim(caps, 200); got["job_id"] != prefetch {
		t.Fatal(got)
	}
	if got := worker(prefetch+"/fail", object{"error_code": "inference_oom", "error": "secret text"}, 200); got["status"] != "queued" {
		t.Fatal(got)
	}
	claim(caps, 204)
	exec("UPDATE compute_jobs SET retry_at=NULL WHERE status='queued'")
	claim(caps, 200)
	if got := worker(prefetch+"/fail", object{"error_code": "invalid_ebook_tts_job", "error": "secret text"}, 200); got["status"] != "failed" {
		t.Fatal(got)
	}
	inCooldown, err := s.hasRecentEbookFailure(ctx, "book", "ebook_tts", ebookTextSHA("next"), "warm_narrator")
	if err != nil || !inCooldown {
		t.Fatalf("expected negative cache cooldown, got %v err=%v", inCooldown, err)
	}
	var leaked bool
	if err = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM compute_jobs WHERE error_detail IS NOT NULL OR extra_options_json ? 'text')`).Scan(&leaked); err != nil || leaked {
		t.Fatal("retained worker input", err)
	}
}

func TestWorkerEbookPriorityExpiryAndLRU(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	mux := http.NewServeMux()
	s.registerMainParity(mux)
	s.registerBooks(mux)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES ('owner','owner','x','owner');
 INSERT INTO book_libraries(id,name) VALUES('lib','Test');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('lib','owner','manager');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
 ('b','lib','Title','[]','b.txt','rev','[{"blocks":[{"text":"one"},{"text":"two"},{"text":"three"}]}]',12);
 INSERT INTO podcast_libraries(id,name) VALUES('plib','P');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('pshow','Show','{}');
 INSERT INTO podcast_library_shows(show_id,library_id) VALUES('pshow','plib');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES('ep1','pshow','',now(),'{}');`)
	exec(`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 hour')`, tokenHash("owner"))
	caps := object{"job_types": []string{"transcribe", "ebook_tts"}, "ebook_tts": true, "tts_model": "voice"}
	exec(`INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash,last_seen_at,protocol_version,capabilities_json) VALUES('node','owner','Test','u',$1,now(),1,$2::jsonb)`, tokenHash("tok"), caps)
	exec(`INSERT INTO worker_book_libraries VALUES('node','lib')`)
	claim := func() object {
		t.Helper()
		raw, _ := json.Marshal(object{"protocol_version": 1, "capabilities": caps})
		r := httptest.NewRequest("POST", "/api/v1/podcasts/transcription-jobs/claim", bytes.NewReader(raw))
		r.Header.Set("Authorization", "Bearer tok")
		r.Header.Set("X-WildString-Worker-Protocol", "1")
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, r)
		if rec.Code != 200 {
			t.Fatalf("claim=%d body=%s", rec.Code, rec.Body.String())
		}
		var out object
		if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		return out
	}

	// Queue prefetch BEFORE transcribe AND interactive; expect interactive > transcribe > prefetch.
	prefetchID, err := s.queueEbookJob(ctx, "owner", "b", "ebook_tts", ebookWorkerRequest{Library: "lib", Revision: "rev", Text: "two", Block: 1, Voice: "warm_narrator", Model: "voice", Prefetch: true})
	if err != nil {
		t.Fatal(err)
	}
	exec(`INSERT INTO compute_jobs(id,episode_id,requested_by_user_id,job_type,mode,extract_voiceprints) VALUES('tr1','ep1','owner','transcribe','after_episode',false)`)
	interactiveID, err := s.queueEbookJob(ctx, "owner", "b", "ebook_tts", ebookWorkerRequest{Library: "lib", Revision: "rev", Text: "one", Block: 0, Voice: "warm_narrator", Model: "voice"})
	if err != nil {
		t.Fatal(err)
	}
	// Make prefetch oldest to ensure ordering ignores arrival order across priority tiers.
	exec(`UPDATE compute_jobs SET created_at=now()-interval '10 seconds' WHERE id=$1`, prefetchID)
	exec(`UPDATE compute_jobs SET created_at=now()-interval '5 seconds' WHERE id='tr1'`)

	if got := claim()["job_id"]; got != interactiveID {
		t.Fatalf("expected interactive %s first, got %v", interactiveID, got)
	}
	if got := claim()["job_id"]; got != "tr1" {
		t.Fatalf("expected transcribe tr1 before prefetch, got %v", got)
	}
	if got := claim()["job_id"]; got != prefetchID {
		t.Fatalf("expected prefetch %s last, got %v", prefetchID, got)
	}

	// Offline matching worker expires queued ebook jobs immediately.
	staleID, err := s.queueEbookJob(ctx, "owner", "b", "ebook_tts", ebookWorkerRequest{Library: "lib", Revision: "rev", Text: "three", Block: 2, Voice: "warm_narrator", Model: "voice"})
	if err != nil {
		t.Fatal(err)
	}
	exec(`UPDATE transcription_workers SET last_seen_at=now()-interval '121 seconds' WHERE id='node'`)
	expired, err := s.expireStaleEbookJobs(ctx, s.db, time.Now())
	if err != nil || expired != 1 {
		t.Fatalf("expected 1 expired job, got %d err=%v", expired, err)
	}
	var st, errCode string
	if err = s.db.QueryRow(ctx, `SELECT status,error_code FROM compute_jobs WHERE id=$1`, staleID).Scan(&st, &errCode); err != nil || st != "failed" || errCode != "ebook_worker_offline" {
		t.Fatalf("unexpected stale status=%s code=%s err=%v", st, errCode, err)
	}

	// Negative cache cooldown causes ebookTTS to return 502 without queueing a duplicate job.
	exec(`UPDATE transcription_workers SET last_seen_at=now(), capabilities_json=$1::jsonb WHERE id='node'`, caps)
	exec(`UPDATE compute_jobs SET error_code='invalid_ebook_tts_job', completed_at=now() WHERE id=$1`, staleID)
	bookResponse(t, bookAPI(mux, "owner", "POST", "books/b/ebook/tts", object{"spine_index": 0, "block_index": 2}), 502)
	var totalForBlock int
	if err = s.db.QueryRow(ctx, `SELECT count(*) FROM compute_jobs WHERE book_id='b' AND extra_options_json->>'block_text_sha256'=$1`, ebookTextSHA("three")).Scan(&totalForBlock); err != nil || totalForBlock != 1 {
		t.Fatalf("expected no new job during cooldown, count=%d err=%v", totalForBlock, err)
	}

	// A failed default voice must not block another voice on the same paragraph.
	for _, voice := range chineseEbookVoices {
		input := object{"spine_index": 0, "block_index": 2, "voice_id": voice, "wait_ms": 0}
		queued := bookResponse(t, bookAPI(mux, "owner", "POST", speechPath, input), 202)
		got := claim()
		if got["job_id"] != queued["job_id"] || got["job_type"] != "ebook_tts" || got["voice_id"] != voice || got["text"] != "three" {
			t.Fatalf("claim for %s: %v", voice, got)
		}
	}

	// LRU eviction keeps clip1 (recently read) and clip3 (newest), evicting clip2.
	clip := rssFixtureWAV()
	s.ebookTTSCacheLimit = int64(len(clip) * 2)
	if err := s.media.MkdirAll(ebookTTSCacheDir, 0700); err != nil {
		t.Fatal(err)
	}
	seed := func(key, text string, age time.Duration) {
		t.Helper()
		if err := s.media.WriteFile(ebookTTSPath(key, "wav"), clip, 0600); err != nil {
			t.Fatal(err)
		}
		exec(`INSERT INTO book_paragraph_tts(book_id,block_text_sha256,voice_id,cache_key,duration_ms,format,model,size_bytes,last_accessed_at,created_at)
		 VALUES('b',$1,'warm_narrator',$2,1000,'wav','voice',$3,$4,$4)`, ebookTextSHA(text), key, len(clip), time.Now().Add(-age))
	}
	seed("clip1", "one", 30*time.Minute)
	seed("clip2", "two", 20*time.Minute)
	// Touch clip1 via cachedSpeech so clip2 becomes least recently accessed.
	if hit, err := s.cachedSpeech(ctx, "b", ebookWorkerRequest{Text: "one", Voice: "warm_narrator"}); err != nil || hit == nil {
		t.Fatalf("expected clip1 hit, got %v err=%v", hit, err)
	}
	seed("clip3", "three", 1*time.Second)
	if err := s.evictEbookTTSCache(ctx); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		key  string
		want bool
	}{{"clip1", true}, {"clip2", false}, {"clip3", true}} {
		_, statErr := s.media.Stat(ebookTTSPath(tc.key, "wav"))
		var inDB bool
		if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM book_paragraph_tts WHERE cache_key=$1)`, tc.key).Scan(&inDB); err != nil {
			t.Fatal(err)
		}
		if (statErr == nil) != tc.want || inDB != tc.want {
			t.Fatalf("%s: disk=%v db=%v want=%v", tc.key, statErr == nil, inDB, tc.want)
		}
	}

	// Startup/periodic cleanup removes old .stage-* and orphan audio files and old ebook jobs.
	now := time.Now()
	old := now.Add(-time.Hour)
	for _, name := range []string{".stage-stale.wav", "orphan.wav"} {
		rel := ebookTTSCacheDir + "/" + name
		if err := s.media.WriteFile(rel, clip, 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(s.media.Name()+"/"+rel, old, old); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO compute_jobs(id,book_id,requested_by_user_id,job_type,status,stage,completed_at,updated_at)
	 VALUES('old_ebook','b','owner','ebook_tts','completed','completed',$1,$1)`, now.Add(-48*time.Hour))
	if err := s.pruneEbookTTSCache(ctx, now, ebookTTSWriteGrace); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{".stage-stale.wav", "orphan.wav"} {
		if _, err := s.media.Stat(ebookTTSCacheDir + "/" + name); !os.IsNotExist(err) {
			t.Fatalf("expected %s to be pruned, got %v", name, err)
		}
	}
	if _, err := s.media.Stat(ebookTTSPath("clip1", "wav")); err != nil {
		t.Fatalf("expected referenced clip1 to stay, got %v", err)
	}
	var oldJobExists bool
	if err = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM compute_jobs WHERE id='old_ebook')`).Scan(&oldJobExists); err != nil || oldJobExists {
		t.Fatalf("expected old ebook job pruned: exists=%v err=%v", oldJobExists, err)
	}
}
