package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
)

// Exercise the actual protocol, including the consent and scope checks on both
// sides of an outstanding lease. Synthetic one-hot vectors keep ranking repeatable.
func TestBookEmbeddingsProtocol(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	sql := func(q string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	count := func(q string, want int) {
		t.Helper()
		var got int
		if err := s.db.QueryRow(ctx, "SELECT count(*) FROM "+q).Scan(&got); err != nil || got != want {
			t.Fatalf("%s got %d want %d: %v", q, got, want, err)
		}
	}
	app := s.handler(t.TempDir())
	const base = "/podcasts/transcription-jobs/"
	request := func(who, method, path string, body any) *httptest.ResponseRecorder {
		data, _ := json.Marshal(body)
		req := httptest.NewRequest(method, "/api/v1"+path, bytes.NewReader(data))
		req.Header.Set("Content-Type", "application/json")
		if who == "node" {
			req.Header.Set("Authorization", "Bearer synthetic-node")
			req.Header.Set("X-WildString-Worker-Protocol", "1")
			req.Header.Set("Idempotency-Key", "fixture-"+path)
		} else {
			req.Header.Set("X-Wildstring-Client", "web")
			req.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		}
		w := httptest.NewRecorder()
		app.ServeHTTP(w, req)
		return w
	}
	check := func(w *httptest.ResponseRecorder, want int) object {
		t.Helper()
		var result object
		if w.Code != want || (want != 204 && json.Unmarshal(w.Body.Bytes(), &result) != nil) {
			t.Fatalf("got %d want %d: %.420s", w.Code, want, w.Body.String())
		}
		return result
	}
	pdf := makeMinimalPDF("garden manual")
	sha := fmt.Sprintf("%x", sha256.Sum256(pdf))
	if err := s.media.WriteFile("garden.pdf", pdf, 0600); err != nil {
		t.Fatal(err)
	}
	sql(`INSERT INTO users(id,username,password_hash,profile) VALUES('a','a','x','owner'),('b','b','x','user');
 INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'a',now()+interval '1 hour'),($2,'b',now()+interval '1 hour');
 INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','a','Unit','mock',$3);
 INSERT INTO book_libraries(id,name) VALUES('lib','Books'),('private','Private');
 INSERT INTO book_library_grants(library_id,user_id) VALUES('lib','a'),('lib','b'),('private','a');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
 ('txt','lib','Forest','[]','forest.txt','first','[{"title":"Spring","blocks":[{"block_index":0,"text":"tree canopy"},{"block_index":1,"text":"red car"}]}]',18),
 ('pdf','lib','Garden','[]','garden.pdf',$4,'[{}]',12),
 ('other','private','Hidden','[]','book.epub','second','[{"blocks":[{"block_index":0,"text":"hidden grove"}]}]',12);
 INSERT INTO book_personal_items VALUES('my-note','a','txt','annotations','{"note":"orchard","spine_index":0,"start_block_index":0,"start_char_offset":1}',now()),
 ('other-note','b','txt','bookmarks','{"note":"unapproved secret"}',now());
 INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,version,strokes_json) VALUES('pdf','a',$4,0,3,'[{}]');
 INSERT INTO book_pdf_ink_notes(book_id,user_id,sha256,page,language,ink_version,recognized_text,manual_text,updated_at) VALUES('pdf','a',$4,0,'en',3,'misread','flower',1);
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256) VALUES('txt',0,'source',1,1,'a','a',20000,'mp3',1,0,'Intro','sound');
 INSERT INTO compute_jobs(id,job_type,status,book_id,chapter_index,extra_options_json,result_json) VALUES ('transcript','transcribe','completed','txt',0,'{"sha256":"sound","start_file_ms":0,"end_file_ms":20000}','{"raw":[{"start":1,"end":3,"text":"tree"}],"polished":[{"start":1,"end":3,"text":"evergreen"}]}')`, tokenHash("a"), tokenHash("b"), tokenHash("synthetic-node"), sha)
	count("pg_indexes WHERE schemaname=current_schema() AND indexname='book_embeddings_cosine' AND indexdef LIKE '%USING hnsw%vector_cosine_ops%'", 1)
	caps := object{"job_types": []string{"text_embed"}, "text_embed": true, "embedding_model": "Qwen/Qwen3-Embedding-0.6B", "embedding_dim": 1024}
	claim := func() *httptest.ResponseRecorder {
		return request("node", "POST", base+"claim", object{"protocol_version": 1, "worker_name": "Unit", "capabilities": caps})
	}
	check(claim(), 204)
	sql("INSERT INTO worker_book_libraries VALUES ('node','lib'),('node','private')")
	seen := map[string]int{}
	complete := func(doc object, purpose string) {
		t.Helper()
		id := stringField(doc, "job_id")
		items := remoteItems(doc["items"])
		if id == "" || doc["job_type"] != "text_embed" || doc["lease_sec"] != float64(600) || len(items) == 0 || len(doc) != 4 {
			t.Fatalf("invalid text claim: %v", doc)
		}
		check(request("node", "GET", base+id+"/audio", nil), 404)
		check(request("node", "POST", base+id+"/progress", object{"chunk": 1, "total_chunks": 1, "stage": "embedding", "elapsed_sec": 0.4}), 200)
		vectors := []embedVector{}
		for _, raw := range items {
			it := remoteObject(raw)
			text := stringField(it, "text")
			if text == "" || stringField(it, "id") == "" || it["purpose"] != purpose || purpose == "query" && it["instruction"] == nil {
				t.Fatalf("invalid item %v", it)
			}
			if strings.Contains(text, "unapproved") || strings.Contains(text, "misread") {
				t.Fatalf("private note leaked %s", text)
			}
			seen[text]++
			v := make([]float32, 1024)
			if text == "red car" {
				v[1] = 1
			} else {
				v[0] = 1
			}
			vectors = append(vectors, embedVector{ID: stringField(it, "id"), Embedding: v})
		}
		body := object{"protocol_version": 1, "job_type": "text_embed", "worker_name": "Unit", "embedding_model": embeddingModel, "embedding_dim": 1024, "vectors": vectors, "metrics": object{"elapsed_sec": 0.4, "item_count": len(vectors), "peak_vram_mib": nil}}
		check(request("node", "POST", base+id+"/complete", body), 200)
	}
	drain := func() {
		t.Helper()
		for i := 0; i < 12; i++ {
			w := claim()
			if w.Code == 204 {
				return
			}
			complete(check(w, 200), "document")
		}
		t.Fatal("unchanged sources scheduled again")
	}
	drain()
	count("book_embeddings WHERE user_id IS NOT NULL", 0)
	for _, text := range []string{"hidden grove", "garden manual", "tree canopy", "red car", "evergreen"} {
		if seen[text] != 1 {
			t.Fatalf("missing or repeated document %q: %v", text, seen)
		}
	}
	const settings = "/books/note-settings"
	consent := func(on bool) {
		check(request("a", "PUT", settings, object{"sync_recognized_notes": true, "allow_worker_note_processing": on}), 200)
	}
	consent(true)
	drain()
	if seen["orchard"] != 1 || seen["flower"] != 1 || seen["tree canopy"] != 1 {
		t.Fatalf("incremental indexing: %v", seen)
	}
	count("book_embeddings WHERE embedding IS NOT NULL", 7)
	// A tiny fixture normally uses a sequential scan. Force an index plan and
	// run a nearest-neighbour lookup in the same transaction as the EXPLAIN.
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if _, err = tx.Exec(ctx, "SET LOCAL enable_seqscan=off"); err != nil {
		t.Fatal(err)
	}
	vec := make([]float32, embeddingDim)
	vec[1] = 1
	raw, _ := json.Marshal(vec)
	const nearest = "SELECT content FROM book_embeddings ORDER BY embedding OPERATOR(public.<=>) $1::public.vector LIMIT 1"
	var plan []byte
	if err = tx.QueryRow(ctx, "EXPLAIN (FORMAT JSON) "+nearest, string(raw)).Scan(&plan); err != nil || !bytes.Contains(plan, []byte("book_embeddings_cosine")) {
		t.Fatalf("no HNSW plan: %v %s", err, plan)
	}
	var nearestText string
	if err = tx.QueryRow(ctx, nearest, string(raw)).Scan(&nearestText); err != nil || nearestText != "red car" {
		t.Fatal(err, nearestText)
	}
	if err = tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}

	const notes = "/books/notes/search?q="
	if res := check(request("b", "GET", notes+"orchard", nil), 200); res["semantic_available"] != false || len(remoteItems(res["items"])) != 0 {
		t.Fatal("note visibility", res)
	}
	check(request("b", "GET", "/books/other/ebook/search?q=plants", nil), 404)
	// There is background work available when each interactive query is made.
	sql("INSERT INTO book_personal_items VALUES('later','a','txt','bookmarks','{\"note\":\"new tree\"}',now())")
	for path, want := range map[string]string{notes: "orchard", "/books/txt/ebook/search?q=": "tree canopy", "/books/other/ebook/search?q=": "hidden grove", "/books/pdf/ebook/pdf/" + sha + "/search?q=": "garden manual", "/books/txt/audiobook/transcripts/search?q=": "evergreen"} {
		result := make(chan *httptest.ResponseRecorder, 1)
		go func() { result <- request("a", "GET", path+"plants", nil) }()
		deadline := time.Now().Add(2 * time.Second)
		for {
			var pending bool
			err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT FROM compute_jobs WHERE job_type='text_embed' AND extra_options_json->>'purpose'='query')").Scan(&pending)
			if err != nil {
				t.Fatal(err)
			}
			if pending {
				break
			}
			select {
			case w := <-result:
				t.Fatalf("%s no query: %d %.300s", path, w.Code, w.Body.String())
			default:
			}
			if time.Now().After(deadline) {
				t.Fatal("query not queued", path)
			}
			time.Sleep(10 * time.Millisecond)
		}
		complete(check(claim(), 200), "query")
		w := <-result
		if res := check(w, 200); res["semantic_available"] != true || !strings.Contains(w.Body.String(), want) || strings.Contains(w.Body.String(), "red car") {
			t.Fatalf("%s: %.700s", path, w.Body.String())
		}
	}
	count("compute_jobs WHERE job_type='text_embed' AND extra_options_json->>'purpose'='query'", 0)
	start := time.Now()
	if res := check(request("a", "GET", notes+"orchard", nil), 200); res["semantic_available"] != false || len(remoteItems(res["items"])) != 1 {
		t.Fatal(res)
	}
	t.Log("unserved query, keyword fallback", time.Since(start))
	count("compute_jobs WHERE job_type='text_embed' AND extra_options_json->>'purpose'='query'", 0)
	sql("UPDATE transcription_workers SET last_seen_at=now()-interval '1 hour'")
	if res := check(request("a", "GET", notes+"orchard", nil), 200); res["semantic_available"] != false || len(remoteItems(res["items"])) != 1 {
		t.Fatal(res)
	}
	// Withdraw consent while the second note is leased. Its stale batch
	// cannot be renewed or completed, and keyword search remains personal.
	stale := check(claim(), 200)
	staleURL := base + stringField(stale, "job_id")
	consent(false)
	count("book_embeddings WHERE user_id IS NOT NULL", 0)
	check(request("node", "POST", staleURL+"/progress", object{"stage": "embedding"}), 404)
	check(request("node", "POST", staleURL+"/complete", object{"job_type": "text_embed"}), 404)
	if res := check(request("a", "GET", notes+"orchard", nil), 200); res["semantic_available"] != false || len(remoteItems(res["items"])) != 1 {
		t.Fatal(res)
	}
	consent(true)
	drain()
	sql("UPDATE book_pdf_ink_notes SET manual_text='revised' WHERE page=0")
	count("book_embeddings WHERE source_id LIKE 'ink:%'", 0)
	drain()
	if seen["revised"] != 1 {
		t.Fatal("edited handwriting was not reindexed", seen)
	}
	sql("DELETE FROM book_personal_items WHERE id='my-note'")
	count("book_embeddings WHERE source_id='ann:my-note'", 0)
	sql(`UPDATE compute_jobs SET result_json='{"raw":[{"text":"changed audio","start":2,"end":3}]}' WHERE id='transcript'`)
	count("book_embeddings WHERE kind='audio'", 0)
	drain()
	if seen["changed audio"] != 1 {
		t.Fatal("transcript not reindexed")
	}
	sql("DELETE FROM compute_jobs WHERE id='transcript'")
	count("book_embeddings WHERE kind='audio'", 0)
	sql("UPDATE books SET sha256='changed' WHERE id='txt'")
	count("book_embeddings WHERE book_id='txt'", 0)
	sql("DELETE FROM book_library_grants WHERE library_id='private'")
	count("book_embeddings WHERE book_id='other'", 0)
	consent(false)
	count("book_embeddings WHERE user_id='a'", 0)
	sql("UPDATE books SET trashed_at=now() WHERE id='pdf'")
	count("book_embeddings WHERE book_id='pdf'", 0)
	sql("UPDATE books SET trashed_at=NULL WHERE id='pdf'")
	drain()
	count("book_embeddings WHERE book_id='pdf'", 1)
	sql("DELETE FROM books WHERE id='pdf'")
	sql("DELETE FROM worker_book_libraries WHERE library_id='lib'")
	count("book_embeddings", 0)
}
