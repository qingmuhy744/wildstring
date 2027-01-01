package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Exercise the index plan even on a small fixture. Newer pgvector versions
// can continue the scan after filtering, so reproduce the original 40-row
// window on a dedicated connection without requiring that option.
func embeddingRecallServer(t *testing.T) (*server, string) {
	t.Helper()
	ctx, fixture := isolatedContractServer(t)
	config := fixture.db.Config()
	config.MaxConns = 1
	config.ConnConfig.RuntimeParams["enable_sort"] = "off"
	config.ConnConfig.RuntimeParams["jit"] = "off"
	config.ConnConfig.RuntimeParams["plan_cache_mode"] = "force_generic_plan"
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(db.Close)
	caps, _ := json.Marshal(encoderCapability)
	_, err = db.Exec(ctx, `CREATE FUNCTION test_vector(angle float8) RETURNS public.vector LANGUAGE sql IMMUTABLE AS $$
 SELECT (ARRAY[cos(angle)::real,sin(angle)::real] || array_fill(0::real,ARRAY[1022]))::public.vector
 $$;
 SELECT test_vector(0);
 SET hnsw.ef_search=40;
 SELECT set_config('hnsw.iterative_scan','off',false) WHERE current_setting('hnsw.iterative_scan',true) IS NOT NULL;
 INSERT INTO users(id,username,password_hash,profile) VALUES('reader','reader','x','user'),('owner','owner','x','owner');
 INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash,capabilities_json,last_seen_at)
 VALUES('node','owner','Test','mock','mock',$1,now())`, pgx.QueryExecModeSimpleProtocol, string(caps))
	if err != nil {
		t.Fatal(err)
	}
	var vector string
	if err := db.QueryRow(ctx, "SELECT test_vector(0)::text").Scan(&vector); err != nil {
		t.Fatal(err)
	}
	return &server{db: db, media: fixture.media}, vector
}

// Closer passages from other shelves must not exhaust the search window.
func TestBookEmbeddingRecall(t *testing.T) {
	ctx := t.Context()
	s, vector := embeddingRecallServer(t)
	_, err := s.db.Exec(ctx, `INSERT INTO book_libraries(id,name) VALUES('shelf','Books'),('hidden','Hidden'),('private','Private');
 INSERT INTO book_library_grants(library_id,user_id,displayed) VALUES('shelf','reader',true),('hidden','reader',false),('private','owner',true);
 INSERT INTO worker_book_libraries VALUES('node','shelf'),('node','hidden'),('node','private');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars)
 SELECT id,lib,id,'[]',id||'.txt',id,'[{},{},{}]',30 FROM (VALUES
 ('target','shelf'),('other','shelf'),('a','hidden'),('b','hidden'),('c','private'),('d','private')) AS books(id,lib);
 INSERT INTO book_embeddings(book_id,kind,source_id,chunk,content,location,content_hash,embedding_model,embedding)
 SELECT id,'text',n::text,0,id||n,jsonb_build_object('spine_index',n,'block_index',0,'char_offset',0),'hash',$1,test_vector(angle)
 FROM (VALUES ('target',0,1.2),('target',1,0.8),('target',2,0.6),('other',0,0.7),('other',1,2.0)) AS parts(id,n,angle)
 UNION ALL
 SELECT id,'text',n::text,0,id||n,'{}','hash',$1,test_vector((n+40*b)/400.0)
 FROM (VALUES ('a',0),('b',1),('c',2),('d',3)) AS books(id,b) CROSS JOIN generate_series(1,40) n;
 INSERT INTO book_reading_progress VALUES('target','reader','{"spine_index":1,"completed":false}',1,'s','d',1);
 CREATE FUNCTION reply_to_query() RETURNS trigger LANGUAGE plpgsql AS $$
 BEGIN
   NEW.status := 'completed';
   NEW.result_json := jsonb_build_object('embedding',test_vector(0)::text::jsonb);
   RETURN NEW;
 END $$;
 CREATE TRIGGER reply_to_query BEFORE INSERT ON compute_jobs FOR EACH ROW WHEN (NEW.job_type='text_embed') EXECUTE FUNCTION reply_to_query()`,
		pgx.QueryExecModeSimpleProtocol, embeddingModel)
	if err != nil {
		t.Fatal(err)
	}
	u := user{ID: "reader", Profile: "user"}
	hits, err := s.semanticBookMatches(ctx, u, "", "target", []string{"text"}, "query", vector)
	if err != nil || len(hits) != 3 || hits[0]["excerpt"] != "target2" || hits[1]["excerpt"] != "target1" || hits[2]["excerpt"] != "target0" {
		t.Errorf("single book recall: %v %v", hits, err)
	}
	req := httptest.NewRequestWithContext(ctx, "GET", "/", nil)
	result, err := s.agentSearchArchive(req, u, json.RawMessage(`{"q":"query","kinds":["ebook"]}`), agentSupportedScopes)
	if err != nil || !result.SpoilerProtected || result.Boundaries["target"]["spine_index"] != 1 || len(result.Items) != 3 ||
		result.Items[0]["snippet"] != "other0" || result.Items[1]["snippet"] != "target1" || result.Items[2]["snippet"] != "target0" {
		t.Errorf("archive recall or spoiler boundary: %+v %v", result, err)
	}

	// Exercise a full window too: don't append a second set of candidates.
	if _, err := s.db.Exec(ctx, `UPDATE book_library_grants SET displayed=true WHERE library_id='hidden'; SET hnsw.ef_search=120`); err != nil {
		t.Fatal(err)
	}
	hits, err = s.semanticBookMatches(ctx, u, "", "", []string{"text"}, "query", vector)
	if err != nil || len(hits) != 50 {
		t.Errorf("full candidate window: %d %v", len(hits), err)
	}
}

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

type embeddingStageTracer struct {
	chapterReads atomic.Int64
	txBegins     atomic.Int64
	maxBatchLen  atomic.Int64
}

func (tr *embeddingStageTracer) TraceQueryStart(ctx context.Context, _ *pgx.Conn, data pgx.TraceQueryStartData) context.Context {
	if strings.Contains(data.SQL, "SELECT chapters FROM books") {
		tr.chapterReads.Add(1)
	}
	if strings.EqualFold(strings.TrimSpace(data.SQL), "begin") {
		tr.txBegins.Add(1)
	}
	return ctx
}
func (*embeddingStageTracer) TraceQueryEnd(context.Context, *pgx.Conn, pgx.TraceQueryEndData) {}
func (tr *embeddingStageTracer) TraceBatchStart(ctx context.Context, _ *pgx.Conn, data pgx.TraceBatchStartData) context.Context {
	if data.Batch == nil {
		return ctx
	}
	n := int64(data.Batch.Len())
	for {
		cur := tr.maxBatchLen.Load()
		if n <= cur || tr.maxBatchLen.CompareAndSwap(cur, n) {
			break
		}
	}
	return ctx
}
func (*embeddingStageTracer) TraceBatchQuery(context.Context, *pgx.Conn, pgx.TraceBatchQueryData) {}
func (*embeddingStageTracer) TraceBatchEnd(context.Context, *pgx.Conn, pgx.TraceBatchEndData)     {}

func TestBookEmbeddingBatchStagingAndDirtySeparation(t *testing.T) {
	ctx, fixture := isolatedContractServer(t)
	tr := &embeddingStageTracer{}
	config := fixture.db.Config()
	config.MaxConns = 1
	config.ConnConfig.Tracer = tr
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	s := &server{db: db, media: fixture.media}

	blocks := make([]object, 600)
	for i := range blocks {
		blocks[i] = object{"block_index": i, "text": fmt.Sprintf("paragraph number %d", i)}
	}
	chaptersJSON, err := json.Marshal([]object{{"title": "Long Chapter", "blocks": blocks}})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('a','a','x','owner');
		INSERT INTO user_note_settings(user_id,allow_worker_note_processing,updated_at) VALUES('a',true,1);
		INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','a','Unit','mock','mock');
		INSERT INTO book_libraries(id,name) VALUES('lib','Books');
		INSERT INTO book_library_grants(library_id,user_id) VALUES('lib','a');
		INSERT INTO worker_book_libraries VALUES('node','lib');
		INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES('big','lib','Big','[]','big.epub','sha1',$1,12000)`,
		pgx.QueryExecModeSimpleProtocol, string(chaptersJSON)); err != nil {
		t.Fatal(err)
	}

	caps := workerCapabilities{Types: []string{"text_embed"}, TextEmbed: true, EmbeddingModel: embeddingModel, EmbeddingDim: embeddingDim}
	w := httptest.NewRecorder()
	ok, err := s.claimReadyJob(ctx, w, workerIdentity{ID: "node", Name: "Unit"}, caps, nil, nil)
	if err != nil || !ok || w.Code != 200 {
		t.Fatalf("claim failed: ok=%v code=%d err=%v body=%s", ok, w.Code, err, w.Body.String())
	}
	var claimed object
	if err := json.Unmarshal(w.Body.Bytes(), &claimed); err != nil {
		t.Fatal(err)
	}
	if got := len(remoteItems(claimed["items"])); got != 16 {
		t.Fatalf("expected 16 items leased in first claim, got %d", got)
	}
	var stagedCount int
	var dirty, contentIndexed bool
	if err := db.QueryRow(ctx, `SELECT (SELECT count(*) FROM book_embeddings WHERE book_id='big'), embedding_dirty, content_indexed FROM books WHERE id='big'`).
		Scan(&stagedCount, &dirty, &contentIndexed); err != nil {
		t.Fatal(err)
	}
	if stagedCount != 600 || dirty || !contentIndexed {
		t.Fatalf("unexpected state after stage: count=%d dirty=%v contentIndexed=%v", stagedCount, dirty, contentIndexed)
	}
	if tr.maxBatchLen.Load() > embeddingStageBatchSize || tr.txBegins.Load() < 3 || tr.chapterReads.Load() != 1 {
		t.Fatalf("unexpected staging profile: maxBatch=%d txBegins=%d chapterReads=%d", tr.maxBatchLen.Load(), tr.txBegins.Load(), tr.chapterReads.Load())
	}

	// Mark existing text rows embedded, then add a personal note. content_indexed must stay true
	// and the next claim must NOT run SELECT chapters FROM books.
	var zeros [embeddingDim]float32
	zeros[0] = 1
	vecJSON, _ := json.Marshal(zeros[:])
	if _, err := db.Exec(ctx, `UPDATE book_embeddings SET embedding=$1::public.vector, job_id=NULL WHERE book_id='big';
		INSERT INTO book_personal_items VALUES('note1','a','big','bookmarks','{"note":"fresh personal note","spine_index":0,"block_index":0,"char_offset":0}',now())`,
		pgx.QueryExecModeSimpleProtocol, string(vecJSON)); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, `SELECT embedding_dirty, content_indexed FROM books WHERE id='big'`).Scan(&dirty, &contentIndexed); err != nil || !dirty || !contentIndexed {
		t.Fatalf("note must dirty book while keeping content_indexed=true: dirty=%v indexed=%v err=%v", dirty, contentIndexed, err)
	}
	tr.chapterReads.Store(0)
	w = httptest.NewRecorder()
	ok, err = s.claimReadyJob(ctx, w, workerIdentity{ID: "node", Name: "Unit"}, caps, nil, nil)
	if err != nil || !ok || w.Code != 200 || !strings.Contains(w.Body.String(), "fresh personal note") {
		t.Fatalf("note claim failed: ok=%v code=%d err=%v body=%s", ok, w.Code, err, w.Body.String())
	}
	if tr.chapterReads.Load() != 0 {
		t.Fatalf("expected 0 full chapter reads when content_indexed=true, got %d", tr.chapterReads.Load())
	}

	// Simulate crash recovery: content_indexed=false with only the first batch written.
	if _, err := db.Exec(ctx, `DELETE FROM book_embeddings WHERE book_id='big' AND kind='text' AND split_part(source_id,':',2)::int >= 256;
		UPDATE books SET content_indexed=false, embedding_dirty=true WHERE id='big'`); err != nil {
		t.Fatal(err)
	}
	if staged, err := s.stageNextEmbeddingBook(ctx, "node"); err != nil || !staged {
		t.Fatalf("recovery stage failed: staged=%v err=%v", staged, err)
	}
	if err := db.QueryRow(ctx, `SELECT (SELECT count(*) FROM book_embeddings WHERE book_id='big' AND kind='text'), embedding_dirty, content_indexed FROM books WHERE id='big'`).
		Scan(&stagedCount, &dirty, &contentIndexed); err != nil || stagedCount != 600 || dirty || !contentIndexed {
		t.Fatalf("recovery state mismatch: count=%d dirty=%v indexed=%v err=%v", stagedCount, dirty, contentIndexed, err)
	}
}
