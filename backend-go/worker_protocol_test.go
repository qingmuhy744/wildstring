package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestWorkerV1AudioTasks(t *testing.T) {
	s, mux, u, root := openParityTestDB(t)
	ctx := context.Background()
	sql := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, args...); err != nil {
			t.Fatal(err)
		}
	}
	id, node, token := newID("synth_"), newID("worker_"), newID("token_")
	sql(`INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES($1,$2,'Test','test',$3)`, node, u.ID, tokenHash(token))
	worker := func(route string, body any, status int) *httptest.ResponseRecorder {
		t.Helper()
		data, _ := json.Marshal(body)
		method := "POST"
		if body == nil {
			method = "GET"
		}
		req := httptest.NewRequest(method, route, bytes.NewReader(data))
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Idempotency-Key", "test-completion")
		if status != 426 || strings.Contains(route, "/complete") {
			req.Header.Set("X-WildString-Worker-Protocol", "1")
		}
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)
		if rec.Code != status {
			t.Fatalf("%s: got %d, expected %d: %.400s", route, rec.Code, status, rec.Body.String())
		}
		return rec
	}
	call := func(fn func(http.ResponseWriter, *http.Request, user) error, body any, job string, status int) object {
		t.Helper()
		data, _ := json.Marshal(body)
		req := httptest.NewRequest("POST", "/", bytes.NewReader(data))
		for _, key := range []string{"book", "track", "episode_id", "podcast_id"} {
			req.SetPathValue(key, id)
		}
		req.SetPathValue("job", job)
		req.SetPathValue("worker_id", node)
		req.SetPathValue("batch_id", job)
		req.SetPathValue("job_id", job)
		req.SetPathValue("chapter_index", "0")
		rec := httptest.NewRecorder()
		if err := fn(rec, req, u); err != nil {
			writeError(rec, err)
		}
		if rec.Code != status {
			t.Fatalf("client: got %d, expected %d: %s", rec.Code, status, rec.Body.String())
		}
		var result object
		if err := json.Unmarshal(rec.Body.Bytes(), &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	const jobs = "/api/v1/podcasts/transcription-jobs/"
	claim := func(types []string, status int) object {
		t.Helper()
		res := worker(jobs+"claim", object{"protocol_version": 1, "capabilities": object{"job_types": types, "after_chunk": true}, "telemetry": object{"gpu": object{"utilization_pct": 0}, "ignored": "secret"}}, status)
		var value object
		if status == 200 {
			if err := json.Unmarshal(res.Body.Bytes(), &value); err != nil {
				t.Fatal(err)
			}
		}
		return value
	}
	claim([]string{"lyrics_align"}, 426)
	claim([]string{"lyrics_align"}, 204)
	sql(`INSERT INTO libraries(id,name,enabled) VALUES($1,'Synthetic',true)`, id)
	sql(`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager')`, u.ID, id)
	u.editsMusic = true
	defer sql("DELETE FROM libraries WHERE id=$1", id)
	audio := []byte("synthetic-local-audio")
	path := filepath.Join(root, "test.mp3")
	if err := os.WriteFile(path, audio, 0600); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	sql(`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,metadata,sort_key,search_text,lyrics)
 VALUES($1,$1,'test.mp3',$2,$3,'{"title":"Title","artists":["Artist"],"format":"mp3","status":"available","duration_ms":3000}','song','song',
 '{"kind":"synced","source":"user","lines":[{"time_ms":0,"text":"作词：甲"},{"time_ms":1000,"text":"雨落\nRain falls"}],"layers":{"translation":[{"time_ms":1010,"text":"Rain falls"}]}}')`, id, info.Size(), info.ModTime().UnixNano())
	doc := call(s.musicLyricsEditor, nil, "", 200)
	req := object{"version": doc["version"], "file_version": doc["file_version"], "source_digest": doc["source_digest"], "mode": "calibrate", "schedule": object{"mode": "after_chunk"}}
	call(s.createLyricsAlignment, req, "", 409)
	sql("INSERT INTO worker_libraries VALUES($1,$2)", node, id)
	job := call(s.createLyricsAlignment, req, "", 202)["job_id"].(string)
	call(s.getLyricsAlignment, nil, job, 409)
	if state := call(s.computeJob, nil, job, 200); state["waiting_reason"] != "queued" {
		t.Fatal(state)
	}
	call(s.computeRescheduleJob, object{"mode": "dedicated", "worker_id": node, "version": 1}, job, 200)
	call(s.computeRescheduleJob, object{"mode": "after_episode", "version": 1}, job, 409)
	item := claim([]string{"lyrics_align"}, 200)
	if item["job_id"] != job || item["lyrics_text"] != "[00:01.000]雨落" || item["snapshot"] != nil || item["extra_options"] != nil {
		t.Fatal(item)
	}
	nodes := call(s.listTranscriptionWorkers, nil, "", 200)
	listed, _ := json.Marshal(nodes)
	if strings.Contains(string(listed), "secret") || strings.Contains(string(listed), "雨落") || !strings.Contains(string(listed), `"role":"active"`) {
		t.Fatal("worker state", string(listed))
	}
	url := item["nas_audio_url"].(string)
	if !bytes.Equal(worker(url, nil, 200).Body.Bytes(), audio) {
		t.Fatal("wrong track")
	}
	worker(jobs+job+"/progress", object{"stage": "aligning", "chunk": 1, "total_chunks": 2}, 200)
	line := object{"text": "雨落", "time_ms": 1200, "end_ms": 1800, "words": []object{{"text": "雨", "start_ms": 1220, "end_ms": 1400}}}
	diag := object{"line_id": "invalid", "confidence": 0.8, "low_confidence": false}
	result := object{"job_type": "lyrics_align", "protocol_version": 1, "lyrics_result": object{"bundle": object{"kind": "synced", "lines": []object{line}}, "line_diagnostics": []object{diag}}}
	complete := jobs + job + "/complete"
	result["protocol_version"] = 2
	worker(complete, result, 426)
	result["protocol_version"] = 1
	worker(complete, result, 422)
	diag["line_id"] = item["lyrics_line_ids"].([]any)[0]
	sql("DELETE FROM worker_libraries WHERE worker_id=$1", node)
	worker(url, nil, 403)
	worker(complete, result, 403)
	sql("INSERT INTO worker_libraries VALUES($1,$2)", node, id)
	worker(complete, result, 200)
	if !strings.Contains(worker(complete, result, 200).Body.String(), "idempotent") {
		t.Fatal("completion repeated")
	}
	preview := call(s.getLyricsAlignment, nil, job, 200)
	if preview["suggested_offset_ms"] != float64(200) {
		t.Fatal(preview)
	}
	apply := object{"idempotency_key": "retry", "strategy": "align", "version": doc["version"], "file_version": doc["file_version"], "source_digest": doc["source_digest"], "preview_digest": strings.Repeat("a", 64)}
	call(s.applyLyricsAlignment, apply, job, 409)
	apply["preview_digest"] = preview["preview_digest"]
	for range 2 {
		if call(s.applyLyricsAlignment, apply, job, 200)["applied_version"] != float64(2) {
			t.Fatal("apply version")
		}
	}
	updated := call(s.musicLyricsEditor, nil, "", 200)
	raw, _ := json.Marshal(updated["effective"])
	if !strings.Contains(string(raw), `"time_ms":1210`) || !strings.Contains(string(raw), `"start_ms":1220`) || !strings.Contains(string(raw), "Rain falls") {
		t.Fatal(string(raw))
	}
	if call(s.listLyricsAlignments, nil, "", 200)["job_id"] != nil {
		t.Fatal("already applied")
	}
	sql(`INSERT INTO podcast_shows(id,title,metadata) VALUES($1,'Podcast','{}')`, id)
	sql(`INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family',$1,'manager')`, u.ID)
	sql(`INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family',$1)`, id)
	defer sql("DELETE FROM podcast_shows WHERE id=$1", id)
	sql(`INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES($1,$1,'test.mp3',now(),'{"title":"Episode","duration_seconds":60}')`, id)
	state := call(s.enqueueEpisodeTranscribe, object{}, "", 200)
	if state["status"] != "queued" {
		t.Fatal(state)
	}
	item = claim([]string{"transcribe", "voiceprint_only"}, 200)
	job = item["job_id"].(string)
	if item["audio_sha256"] != tokenHash(string(audio)) {
		t.Fatal(item)
	}
	if !bytes.Equal(worker(jobs+job+"/audio?compact=0", nil, 200).Body.Bytes(), audio) {
		t.Fatal("wrong podcast")
	}
	worker(jobs+job+"/complete", object{"segments": []object{{"start": 0, "end": 2, "text": "初稿", "speaker": "A"}}}, 200)
	state = call(s.getEpisodeTranscript, nil, "", 200)
	if state["status"] != "ready" {
		t.Fatal(state)
	}
	sql(`UPDATE podcast_episode_transcripts SET polished_segments_json='[{"start":0,"end":2,"text":"校订","speaker":"A"}]',review_scope='manual' WHERE episode_id=$1`, id)
	call(s.enqueueEpisodeTranscribe, object{"job_type": "voiceprint_only"}, "", 200)
	item = claim([]string{"voiceprint_only"}, 200)
	job = item["job_id"].(string)
	if item["input_segments"].([]any)[0].(map[string]any)["text"] != "校订" {
		t.Fatal(item)
	}
	worker(jobs+job+"/complete", object{"job_type": "voiceprint_only", "embedding_model": "test", "cluster_embeddings": object{"A": object{"embedding": []float64{1, 0}}}}, 200)
	var reviewed bool
	if err := s.db.QueryRow(ctx, `SELECT review_scope='manual' AND polished_segments_json->0->>'text'='校订' FROM podcast_episode_transcripts WHERE episode_id=$1`, id).Scan(&reviewed); err != nil || !reviewed {
		t.Fatal("edited transcript overwritten", err)
	}
	claim([]string{"transcribe"}, 204)
	sql(`INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES($1||'-1',$1,'',now(),'{"title":"One","duration_seconds":20}'),($1||'-2',$1,'',now(),'{"title":"Two","duration_seconds":30}')`, id)
	selected := object{"episode_ids": []string{id, id + "-2", id + "-1", id + "-2"}}
	if preview := call(s.previewTranscriptionBatch, selected, "", 200); preview["duration_seconds"] != float64(50) || preview["ready"] != float64(1) {
		t.Fatal(preview)
	}
	batch := call(s.createTranscriptionBatch, selected, "", 200)["batch_id"].(string)
	action := func(a string) object { return call(s.computeBatchAction, object{"action": a}, batch, 200) }
	if result := action("pause"); result["paused"] != true || result["total"] != float64(3) {
		t.Fatal(result)
	}
	claim([]string{"transcribe"}, 204)
	action("resume")
	ep := claim([]string{"transcribe"}, 200)
	if ep["episode_id"] != id+"-2" {
		t.Fatal(ep)
	}
	jid := ep["job_id"].(string)
	worker(jobs+jid+"/fail", object{"error_code": "download_failed"}, 200)
	if state := call(s.computeJob, nil, jid, 200); state["waiting_reason"] != "retry_backoff" {
		t.Fatal(state)
	}
	ep = claim([]string{"transcribe"}, 200)
	jid = ep["job_id"].(string)
	if result := action("cancel_waiting"); result["running"] != float64(1) || result["cancelled"] != float64(1) {
		t.Fatal(result)
	}
	sql(`UPDATE compute_jobs SET lease_expires_at=now()-interval '1 second' WHERE id=$1`, jid)
	worker(jobs+jid+"/progress", object{}, 409)
	if state := call(s.computeJob, nil, jid, 200); state["status"] != "queued" {
		t.Fatal(state)
	}
	call(s.computeCancelJob, nil, jid, 200)
	t.Run("chapter", func(t *testing.T) {
		if _, err := exec.LookPath("ffmpeg"); err != nil {
			t.Skip("ffmpeg unavailable")
		}
		wav := filepath.Join(root, "audio.wav")
		if out, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono", "-t", "3", wav).CombinedOutput(); err != nil {
			t.Fatalf("audio: %v %s", err, out)
		}
		info, err := os.Stat(wav)
		if err != nil {
			t.Fatal(err)
		}
		sql("INSERT INTO book_libraries(id,name) VALUES($1,'Synthetic')", id)
		sql("INSERT INTO book_library_grants(library_id,user_id,role) VALUES($1,$2,'manager')", id, u.ID)
		u.editsBooks = true
		defer sql("DELETE FROM book_libraries WHERE id=$1", id)
		sql(`INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES($1,$1,'Title','[]','','','[]',0)`, id)
		sql(`INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,embedded_chapters)
 VALUES($1,0,'audio',$2,1,'audio.wav','audio.wav',3000,'wav',$2,0,'One','[{"start_file_ms":1000,"end_file_ms":2000}]')`, id, info.Size())
		claim([]string{"audiobook"}, 204)
		sql("INSERT INTO worker_book_libraries VALUES($1,$2)", node, id)
		call(s.transcribeBookAudiobook, object{"chapters": []int{0}, "content_mode": "pingshu"}, "", 200)
		claim([]string{"transcribe"}, 204)
		job := claim([]string{"audiobook"}, 200)
		if job["episode_id"] != nil || job["audio_duration_sec"] != float64(1) || job["book_id"] != id {
			t.Fatal(job)
		}
		url := job["nas_audio_url"].(string)
		if !bytes.HasPrefix(worker(url, nil, 200).Body.Bytes(), []byte("OggS")) {
			t.Fatal("missing Opus stream")
		}
		result := object{"segments": []object{{"start": 0, "end": 2, "text": "甲"}}}
		complete := jobs + job["job_id"].(string) + "/complete"
		worker(complete, result, 422)
		result["segments"] = []object{{"start": 0, "end": 1, "text": "甲"}}
		sql("DELETE FROM worker_book_libraries WHERE worker_id=$1", node)
		worker(url, nil, 403)
		worker(complete, result, 403)
		sql("INSERT INTO worker_book_libraries VALUES($1,$2)", node, id)
		sql("UPDATE book_audio_files SET embedded_chapters=jsonb_set(embedded_chapters,'{0,start_file_ms}','900') WHERE book_id=$1", id)
		worker(complete, result, 409)
		sql("UPDATE book_audio_files SET embedded_chapters=jsonb_set(embedded_chapters,'{0,start_file_ms}','1000') WHERE book_id=$1", id)
		worker(complete, result, 200)
		transcript := call(s.getBookChapterTranscript, nil, "", 200)
		if transcript["segments"].([]any)[0].(map[string]any)["speaker"] != "说书人" {
			t.Fatal(transcript)
		}
	})
	t.Run("Drive chapter", func(t *testing.T) {
		audio, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono", "-t", "3", "-f", "flac", "-").Output()
		if err != nil {
			t.Fatal(err)
		}
		sql("INSERT INTO drive_accounts(id,name,scope_mode,client_id,status) VALUES($1,'Drive','drive_readonly','test','connected')", id)
		defer sql("DELETE FROM drive_accounts WHERE id=$1", id)
		sql("INSERT INTO book_libraries(id,name) VALUES($1,'Cloud')", id)
		sql("INSERT INTO book_library_grants(library_id,user_id,role) VALUES($1,$2,'manager')", id, u.ID)
		u.editsBooks = true
		defer sql("DELETE FROM book_libraries WHERE id=$1", id)
		sql("INSERT INTO drive_book_libraries(library_id,account_id,root_folder_id,root_folder_name) VALUES($1,$1,'root','Root')", id)
		sql(`INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES($1,$1,'Book','[]','','','[]',0)`, id)
		// Two files have identical contents. Only the second is available to the worker.
		sql(`INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256,hidden)
 SELECT $1,n,'f'||n,$2,0,'gdrive/f'||n||'.flac','F'||n,3000,'flac',$2,n*3000,'Part'||n,$3,n=0 FROM generate_series(0,1) n`, id, len(audio), tokenHash(string(audio)))
		sql(`INSERT INTO drive_book_items(library_id,remote_file_id,remote_version,book_id,kind,file_index,file_size,available)
 SELECT $1,'f'||n,'1',$1,'audio',n,$2,n=1 FROM generate_series(0,1) n`, id, len(audio))
		d := &driveService{s: s}
		if err := d.saveSecret(id+".token", driveToken{AccessToken: "access", RefreshToken: "refresh", ExpiresAt: time.Now().Unix() + 3600}); err != nil {
			t.Fatal(err)
		}
		s.driveTransport = driveMockTransport(func(r *http.Request) (*http.Response, error) {
			if r.URL.String() != driveFilesURL+"/f1?alt=media" {
				t.Fatalf("wrong Drive source: %v", r.URL)
			}
			return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(audio)), Request: r}, nil
		})
		available, _ := json.Marshal(call(s.listTranscriptionWorkers, nil, "", 200)["book_libraries"])
		if !bytes.Contains(available, []byte(id)) {
			t.Fatal("missing Drive book library")
		}
		claim([]string{"audiobook"}, 204)
		body := object{"chapters": []int{1}}
		call(s.transcribeBookAudiobook, body, "", 409)
		grant := object{"library_ids": []string{id}}
		call(s.setWorkerBookLibraries, grant, "", 200)
		call(s.transcribeBookAudiobook, object{"chapters": []int{1, 0}}, "", 404)
		claim([]string{"audiobook"}, 204)
		call(s.transcribeBookAudiobook, body, "", 200)
		job := claim([]string{"audiobook"}, 200)
		url := job["nas_audio_url"].(string)
		if !strings.HasPrefix(url, jobs) || job["chapter_index"] != float64(1) || job["source_audio_url"] != nil || job["audio_fetch_mode"] != "nas_only" {
			t.Fatal(job)
		}
		if !bytes.HasPrefix(worker(url, nil, 200).Body.Bytes(), []byte("OggS")) {
			t.Fatal("missing cloud chapter Opus stream")
		}
		call(s.setWorkerBookLibraries, object{"library_ids": []string{}}, "", 200)
		worker(url, nil, 403)
		call(s.setWorkerBookLibraries, grant, "", 200)
		sql("UPDATE drive_accounts SET status='auth_required' WHERE id=$1", id)
		worker(url, nil, 409)
		complete := jobs + job["job_id"].(string) + "/complete"
		result := object{"segments": []object{{"start": 0, "end": 1, "text": "云端"}}}
		worker(complete, result, 409)
		sql("UPDATE drive_accounts SET status='connected' WHERE id=$1", id)
		worker(complete, result, 200)
		req := httptest.NewRequest("GET", "/stream?format=aac&start_ms=500", nil)
		req.SetPathValue("book", id)
		req.SetPathValue("file", "1")
		rec := httptest.NewRecorder()
		if err := s.audioStream(rec, req, u); err != nil || rec.Header().Get("X-Wildstring-Codec") != "aac" || !bytes.Contains(rec.Body.Bytes(), []byte("ftyp")) {
			t.Fatalf("Drive AAC: %v %v", err, rec.Header())
		}
		sql("DELETE FROM book_audio_files WHERE book_id=$1 AND file_index=0", id)
		call(s.getBookChapterTranscript, nil, "", 409)
	})
	t.Run("mixed node keeps text work separate from audio", func(t *testing.T) {
		sql("INSERT INTO book_libraries(id,name) VALUES($1,'Synthetic')", id)
		defer sql("DELETE FROM book_libraries WHERE id=$1", id)
		sql("INSERT INTO book_library_grants(library_id,user_id) VALUES($1,$2)", id, u.ID)
		sql(`INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars)
 VALUES($1,$1,'secret title','[]','book.txt','txt','[{"blocks":[{"text":"secret excerpt","block_index":0}]}]',14)`, id)
		grant := object{"library_ids": []string{id}}
		call(s.setWorkerBookLibraries, grant, "", 200)
		claim([]string{"text_embed"}, 422)
		caps := object{"job_types": []string{"audiobook", "text_embed"}, "text_embed": true, "embedding_model": embeddingModel, "embedding_dim": embeddingDim}
		claimText := func() string {
			w := worker(jobs+"claim", object{"protocol_version": 1, "capabilities": caps}, 200)
			var payload object
			if err := json.Unmarshal(w.Body.Bytes(), &payload); err != nil || payload["job_type"] != "text_embed" {
				t.Fatal("expected a text job", err)
			}
			return payload["job_id"].(string)
		}
		doc := claimText()
		call(s.computeJob, nil, doc, 404)
		call(s.setWorkerBookLibraries, grant, "", 200) // An unchanged grant must preserve the batch.
		if state := worker(jobs+doc+"/fail", object{"error_code": "inference_oom", "retryable": true}, 200); !strings.Contains(state.Body.String(), "queued") {
			t.Fatal(state.Body.String())
		}
		sql("UPDATE compute_jobs SET retry_at=NULL WHERE id=$1", doc)
		claim([]string{"audiobook"}, 204)
		query := newID("query_")
		defer sql("DELETE FROM compute_jobs WHERE id=$1", query)
		sql(`INSERT INTO compute_jobs(id,job_type,requested_by_user_id,extra_options_json)
 VALUES($1,'text_embed',$2,$3)`, query, u.ID, embeddingRequest{Library: id, Purpose: "query", Kind: "text", Query: "secret query"})
		if claimText() != query {
			t.Fatal("background document jumped ahead of a query")
		}
		nodes := call(s.listTranscriptionWorkers, nil, "", 200)
		if queue := remoteObject(nodes["queue"]); queue["text_embed"] != float64(1) || queue["audiobook"] != float64(0) {
			t.Fatal(queue)
		}
		if listed, _ := json.Marshal(nodes); bytes.Contains(listed, []byte("secret query")) {
			t.Fatal("worker monitor exposed the search query")
		}
		worker(jobs+query+"/fail", object{"error_code": "secret query", "error": "secret excerpt"}, 200)
		if claimText() != doc {
			t.Fatal("lost the document retry")
		}
		listed, _ := json.Marshal(call(s.listTranscriptionWorkers, nil, "", 200))
		if bytes.Contains(listed, []byte("secret")) || !bytes.Contains(listed, []byte(`"stage":"embedding"`)) {
			t.Fatal("unexpected embedding job details", string(listed))
		}
		if state := worker(jobs+doc+"/fail", object{"error_code": "invalid_text_embed_job"}, 200); !strings.Contains(state.Body.String(), "failed") {
			t.Fatal("permanent failure retried", state.Body.String())
		}
		worker(jobs+"claim", object{"protocol_version": 1, "capabilities": caps}, 204)
		call(s.revokeTranscriptionWorker, nil, "", 200)
		var stillGranted bool
		if err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT FROM worker_book_libraries WHERE worker_id=$1)", node).Scan(&stillGranted); err != nil || stillGranted {
			t.Fatal("grant survived revocation", err)
		}
	})
}
