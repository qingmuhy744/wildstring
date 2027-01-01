package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
)

func TestPodcastPassages(t *testing.T) {
	notes := "<p>" + strings.Repeat("树", 768) + "&amp;末尾</p><script>ignored</script>"
	segments := []object{
		{"start": 1.25, "text": "one", "cluster_id": "c"},
		{"start": 44.5, "text": "two", "cluster_id": "c"},
		{"start": 46.25, "text": "three", "cluster_id": "c"},
		{"start": 47.25, "text": "four", "cluster_id": "c", "speaker_override": "Bo"},
	}
	parts := podcastPassages(notes, segments, map[string]string{"c": "Kai"})
	if len(parts) != 5 || parts[1].text != "&末尾" || parts[1].start != nil || parts[2].text != "one two" ||
		parts[2].speaker != "Kai" || *parts[2].start != 1.25 || *parts[3].start != 46.25 || parts[4].speaker != "Bo" {
		t.Fatalf("window, speaker or Unicode boundary lost: %+v", parts)
	}
}

// Other shows can occupy every global neighbour even when none are visible
// to the reader or authorized for the encoder in the reader's library.
func TestPodcastEmbeddingRecall(t *testing.T) {
	ctx := t.Context()
	s, vector := embeddingRecallServer(t)
	_, err := s.db.Exec(ctx, `INSERT INTO podcast_libraries(id,name) VALUES('hidden','Hidden'),('private','Private'),('offline','Offline');
 INSERT INTO podcast_library_members(library_id,user_id,displayed) VALUES
 ('family','reader',true),('hidden','reader',false),('private','owner',true),('offline','reader',true);
 INSERT INTO worker_podcast_libraries VALUES('node','family'),('node','hidden'),('node','private');
 INSERT INTO podcast_shows(id,title,metadata) SELECT id,id,'{}' FROM unnest(ARRAY['target','hidden','private','shared']) id;
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES
 ('family','target'),('hidden','hidden'),('private','private'),('private','shared'),('offline','shared');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata)
 SELECT id||n,id,'',now(),'{}' FROM podcast_shows CROSS JOIN generate_series(1,4) n;
 INSERT INTO podcast_embeddings(episode_id,kind,chunk,content,embedding_model,embedding)
 SELECT id,'notes',0,id,$1,test_vector(angle)
 FROM (VALUES ('target1',1.2),('target2',0.8),('target3',0.6),('target4',2.0)) AS parts(id,angle)
 UNION ALL
 SELECT id,'transcript',n,id,$1,test_vector((n+20*right(id,1)::int)/400.0)
 FROM podcast_episodes CROSS JOIN generate_series(1,20) n WHERE show_id<>'target'`, pgx.QueryExecModeSimpleProtocol, embeddingModel)
	if err != nil {
		t.Fatal(err)
	}
	hits, err := s.podcastContentMatches(ctx, "reader", "query", vector, 50)
	if err != nil || len(hits) != 3 || hits[0]["episode_id"] != "target3" || hits[1]["episode_id"] != "target2" || hits[2]["episode_id"] != "target1" {
		t.Fatalf("podcast recall or authorization: %v %v", hits, err)
	}
}

func TestPodcastEmbeddingsProtocol(t *testing.T) {
	ctx := t.Context()
	s, _ := readerTestServer(t)
	app := s.handler(t.TempDir())
	sql := func(q string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	count := func(table string, want int) {
		t.Helper()
		var got int
		if err := s.db.QueryRow(ctx, "SELECT count(*) FROM "+table).Scan(&got); err != nil || got != want {
			t.Fatalf("%s got %d want %d: %v", table, got, want, err)
		}
	}
	sql(`INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','owner','Test','mock',$1);
 INSERT INTO podcast_libraries(id,name) VALUES('a','A'),('b','B'),('x','Other');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('a','owner'),('b','owner'),('x','listener');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('visible','Farm','{}'),('hidden','Hidden','{}');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES ('a','visible'),('b','visible'),('x','hidden');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES
 ('one','visible','',now()-interval '1 day','{"title":"Interview","description":"<p>Ocean &amp; <em>waves</em></p>"}'),
 ('two','visible','',now(),'{"title":"Fruit news"}'),
 ('three','visible','',now()-interval '2 days','{"title":"Market","description":"Fresh fruit"}'),
 ('hidden','hidden','',now(),'{"title":"Private","description":"Secret fruit"}');
 INSERT INTO podcast_episode_transcripts(episode_id,status,raw_segments_json,polished_segments_json,speaker_map_json) VALUES
 ('one','ready','[{"text":"old spelling","start":1}]','[{"text":"Apple","start":1.25,"cluster_id":"c"},{"text":"orchard","start":3.5,"cluster_id":"c"}]','{"c":"Kai"}'),
 ('two','pending','[{"text":"unpublished","start":4}]',NULL,'{}')`, tokenHash("fixture-worker"))
	const claim = "/transcription/worker/claim"
	const jobs = "/podcasts/transcription-jobs/"
	const grant = "/podcasts/transcription-workers/node/podcast-libraries"
	const search = "/podcasts/content-search?q=fruit"
	caps := object{"job_types": []string{"text_embed"}, "text_embed": true, "embedding_model": embeddingModel, "embedding_dim": embeddingDim}
	request := func(ctx context.Context, method, path string, body object) *httptest.ResponseRecorder {
		data, _ := json.Marshal(body)
		r := httptest.NewRequestWithContext(ctx, method, "/api/v1"+path, bytes.NewReader(data))
		r.Header.Set("Content-Type", "application/json")
		if method == "POST" {
			r.Header.Set("Authorization", "Bearer fixture-worker")
			r.Header.Set("X-WildString-Worker-Protocol", "1")
		} else {
			r.Header.Set("X-Wildstring-Client", "web")
			r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		}
		rec := httptest.NewRecorder()
		app.ServeHTTP(rec, r)
		return rec
	}
	check := func(rec *httptest.ResponseRecorder, want int) object {
		t.Helper()
		var result object
		if rec.Code != want || want != 204 && json.Unmarshal(rec.Body.Bytes(), &result) != nil {
			t.Fatalf("got %d want %d: %.400s", rec.Code, want, rec.Body)
		}
		return result
	}
	call := func(method, path string, body object, want int) object {
		t.Helper()
		return check(request(ctx, method, path, body), want)
	}
	complete := func(job object, purpose string) {
		t.Helper()
		var vectors []embedVector
		for _, raw := range remoteItems(job["items"]) {
			item := remoteObject(raw)
			if item["purpose"] != purpose {
				t.Fatal(item)
			}
			vector := make([]float32, embeddingDim)
			if item["text"] == "Ocean & waves" {
				vector[1] = 1
			} else {
				vector[0] = 1
			}
			vectors = append(vectors, embedVector{ID: stringField(item, "id"), Embedding: vector})
		}
		call("POST", jobs+stringField(job, "job_id")+"/complete", object{"job_type": "text_embed", "embedding_model": embeddingModel, "embedding_dim": embeddingDim, "vectors": vectors}, 200)
	}
	claimBody := object{"capabilities": caps}
	call("POST", jobs+"claim", claimBody, 204)
	for _, invalid := range []any{nil, -1, 26, 0.5, "2"} {
		call("POST", claim, object{"capabilities": caps, "wait_sec": invalid}, 422)
	}
	call("PUT", grant, object{"library_ids": []string{"missing"}}, 404)
	call("PUT", grant, object{"library_ids": []string{"a"}}, 200)
	for range 2 {
		complete(call("POST", claim, claimBody, 200), "document")
	}
	call("POST", claim, object{"capabilities": caps, "wait_sec": 0}, 204)
	start := time.Now()
	call("POST", jobs+"claim", object{"capabilities": caps, "wait_sec": 1}, 204)
	if time.Since(start) < time.Second {
		t.Fatal("claim returned before idle timeout")
	}
	count("podcast_embeddings", 3)
	count("podcast_embeddings WHERE content IN ('Ocean & waves','Apple orchard','Fresh fruit') AND embedding IS NOT NULL", 3)

	// Observe the committed heartbeat so the claim is already idle, not racing
	// the initial queue check. A sleeping worker holds no database transaction.
	wait := func(parent context.Context) <-chan *httptest.ResponseRecorder {
		t.Helper()
		sql("UPDATE transcription_workers SET last_seen_at=NULL")
		out := make(chan *httptest.ResponseRecorder, 1)
		go func() { out <- request(parent, "POST", claim, object{"capabilities": caps, "wait_sec": 25}) }()
		deadline := time.Now().Add(2 * time.Second)
		for {
			var seen bool
			if err := s.db.QueryRow(ctx, "SELECT last_seen_at IS NOT NULL FROM transcription_workers").Scan(&seen); err != nil {
				t.Fatal(err)
			}
			if seen {
				break
			}
			if time.Now().After(deadline) {
				t.Fatal("no heartbeat while waiting")
			}
			time.Sleep(5 * time.Millisecond)
		}
		return out
	}
	idle, cancel := context.WithCancel(ctx)
	defer cancel()
	out := wait(idle)
	cancel()
	select {
	case <-out:
	case <-time.After(time.Second):
		t.Fatal("cancelled worker still waiting")
	}
	out = wait(ctx)
	result := make(chan *httptest.ResponseRecorder, 1)
	go func() { result <- request(ctx, "GET", search, nil) }()
	select {
	case response := <-out:
		job := check(response, 200)
		if remoteObject(remoteItems(job["items"])[0])["text"] != "fruit" {
			t.Fatal(job)
		}
		complete(job, "query")
	case <-time.After(2 * time.Second):
		t.Fatal("new query did not wake idle worker")
	}
	res := check(<-result, 200)
	items := remoteItems(res["items"])
	if res["semantic_available"] != true || len(items) != 3 || remoteObject(items[0])["episode_id"] != "three" {
		t.Fatalf("missing RRF promotion: %v", res)
	}
	var semantic object
	for _, raw := range items {
		if item := remoteObject(raw); item["match_kind"] == "semantic" {
			semantic = item
		}
	}
	if semantic["episode_id"] != "one" || semantic["speaker"] != "Kai" || semantic["start_sec"] != 1.25 || semantic["snippet"] != "Apple orchard" {
		t.Fatal(res)
	}
	count("compute_jobs WHERE extra_options_json->>'purpose'='query'", 0)
	fallback := func(path string) {
		t.Helper()
		res := call("GET", path, nil, 200)
		items := remoteItems(res["items"])
		if res["semantic_available"] != false || len(items) != 2 || remoteObject(items[0])["episode_id"] != "two" {
			t.Fatal(res)
		}
	}
	fallback(search + "&mode=keyword")
	fallback(search)
	count("compute_jobs WHERE extra_options_json->>'purpose'='query'", 0)
	sql("UPDATE transcription_workers SET last_seen_at=now()-interval '1 hour'")
	fallback(search)

	// Editing a transcript must neither re-encode notes nor accept a stale lease.
	sql(`UPDATE podcast_episode_transcripts SET polished_segments_json='[{"text":"Corrected","start":5}]' WHERE episode_id='one'`)
	count("podcast_embeddings", 2)
	stale := call("POST", claim, claimBody, 200)
	sql(`UPDATE podcast_episode_transcripts SET polished_segments_json=NULL,raw_segments_json='[{"text":"Retranscribed","start":7}]' WHERE episode_id='one'`)
	call("POST", jobs+stringField(stale, "job_id")+"/complete", object{"job_type": "text_embed"}, 404)
	complete(call("POST", claim, claimBody, 200), "document")
	count("podcast_embeddings WHERE content='Retranscribed' AND start_sec=7", 1)
	sql(`UPDATE podcast_episodes SET metadata='{"description":"updated"}' WHERE id='one'`)
	count("podcast_embeddings WHERE episode_id='one' AND embedding IS NOT NULL", 1)
	complete(call("POST", claim, claimBody, 200), "document")
	call("PUT", grant, object{"global": true}, 200)
	complete(call("POST", claim, claimBody, 200), "document")
	count("podcast_embeddings WHERE episode_id='hidden'", 1)
	call("PUT", grant, object{"library_ids": []string{"a", "b"}}, 200)
	count("podcast_embeddings", 3)
	sql("DELETE FROM podcast_library_shows WHERE library_id='a'")
	count("podcast_embeddings", 3)
	sql("DELETE FROM podcast_episodes WHERE id='three'")
	count("podcast_embeddings", 2)
	sql(`UPDATE podcast_episode_transcripts SET status='pending' WHERE episode_id='one'`)
	count("podcast_embeddings", 1)
	sql(`UPDATE podcast_episode_transcripts SET status='ready' WHERE episode_id='one'`)
	stale = call("POST", claim, claimBody, 200)
	call("PUT", grant, object{"library_ids": []string{}}, 200)
	call("POST", jobs+stringField(stale, "job_id")+"/progress", object{}, 404)
	count("podcast_embeddings", 0)
	call("POST", claim, claimBody, 204)
	call("PUT", grant, object{"global": true}, 200)
	complete(call("POST", claim, claimBody, 200), "document")
	call("DELETE", "/podcasts/transcription-workers/node", nil, 200)
	count("podcast_embeddings", 0)
}
