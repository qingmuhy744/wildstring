package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestWorkerPeopleAndEvents(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	mux := http.NewServeMux()
	s.registerMainParity(mux)
	u := user{ID: "owner", Profile: "owner", editsPodcasts: true}
	sql := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, args...); err != nil {
			t.Fatal(err)
		}
	}
	sql(`INSERT INTO users(id,username,password_hash,profile) VALUES ('owner','owner','x','owner'),('listener','listener','x','user'),('outsider','outsider','x','user');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Show','{}'),('other','Other','{}');
 INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family','owner','manager');
 INSERT INTO podcast_library_shows(show_id,library_id) SELECT id,'family' FROM podcast_shows;
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata)
 VALUES('one','show','',now(),'{}'),('two','show','',now(),'{}'),('three','other','',now(),'{}');
 INSERT INTO podcast_libraries(id,name) VALUES('other','Other'); INSERT INTO podcast_library_shows(library_id,show_id) VALUES('other','show'); INSERT INTO podcast_library_members(library_id,user_id) VALUES('other','listener')`)
	sql(`INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','owner','Node','unit',$1)`, tokenHash("unit"))
	sub, closeListener := s.getCastHub().subscribe("listener")
	defer closeListener()
	outsider, closeOutsider := s.getCastHub().subscribe("outsider")
	defer closeOutsider()
	worker := func(path string, body object) object {
		t.Helper()
		raw, _ := json.Marshal(body)
		r := httptest.NewRequest("POST", "/api/v1/podcasts/transcription-jobs/"+path, bytes.NewReader(raw))
		r.Header.Set("Authorization", "Bearer unit")
		r.Header.Set("X-WildString-Worker-Protocol", "1")
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, r)
		if rec.Code == 204 {
			return nil
		}
		if rec.Code != 200 {
			t.Fatalf("%s: %d: %s", path, rec.Code, rec.Body.String())
		}
		var item object
		if err := json.Unmarshal(rec.Body.Bytes(), &item); err != nil {
			t.Fatal(err)
		}
		return item
	}
	var personID, batchID string
	client := func(fn func(http.ResponseWriter, *http.Request, user) error, ep string, body object) object {
		t.Helper()
		raw, _ := json.Marshal(body)
		r := httptest.NewRequest("POST", "/", bytes.NewReader(raw))
		r.SetPathValue("episode_id", ep)
		r.SetPathValue("podcast_id", "show")
		r.SetPathValue("person_id", personID)
		r.SetPathValue("batch_id", batchID)
		rec := httptest.NewRecorder()
		if err := fn(rec, r, u); err != nil {
			t.Fatal(err)
		}
		var item object
		if err := json.Unmarshal(rec.Body.Bytes(), &item); err != nil {
			t.Fatal(err)
		}
		return item
	}
	claim := func(name string, total int) object {
		sample := object{"version": "test"}
		if name != "" {
			sample["gpu"] = object{"name": name, "total_mib": total}
		}
		return worker("claim", object{"protocol_version": 1, "capabilities": object{"job_types": []string{"transcribe"}}, "telemetry": sample})
	}
	transcript := func(id string) {
		client(s.enqueueEpisodeTranscribe, id, object{})
		job := claim("first", 16380)["job_id"].(string)
		worker(job+"/progress", object{"chunk": 1, "total_chunks": 2})
		worker(job+"/complete", object{"job_type": "transcribe", "embedding_model": "unit",
			"segments":           []object{{"start": 1, "end": 6, "text": "私有内容", "speaker": "A", "chunk": 1}, {"start": 7, "end": 8, "text": "短句", "speaker": "B", "chunk": 1}},
			"cluster_embeddings": object{"1:A": object{"duration": 4, "embedding": []int{1, 0}}, "1:B": object{"duration": .9, "embedding": []int{1, 0}}},
			"metrics":            object{"audio_duration_sec": 8}})
	}
	transcript("one")
	for _, expected := range []string{"queued", "downloading", "transcribing", "completed"} {
		select {
		case e := <-sub.ch:
			raw, _ := json.Marshal(e.Data)
			if e.Name != "podcast.transcription" || e.Data.(object)["stage"] != expected || strings.Contains(string(raw), "私有内容") {
				t.Fatal("unsafe event", e)
			}
		default:
			t.Fatal("missing event", expected)
		}
	}
	select {
	case e := <-outsider.ch:
		t.Fatal("unrelated account received event", e)
	default:
	}
	edit := func(ep string, change object) object {
		return client(s.patchEpisodeSpeakers, ep, object{"transcript_version": 1, "changes": []object{change}})
	}
	created := edit("one", object{"action": "create", "name": "主持人", "speaker_id": "1:A", "remember": true})
	groups := created["speakers"].([]any)
	id := groups[0].(map[string]any)["person_id"]
	if groups[0].(map[string]any)["remembered"] != true || groups[1].(map[string]any)["can_remember"] != false {
		t.Fatal(created)
	}
	transcript("two")
	transcript("three")
	item := client(s.getEpisodeSpeakers, "two", nil)
	first := item["speakers"].([]any)[0].(map[string]any)
	if first["name"] != "主持人" || first["auto_score"] != float64(1) || first["remembered"] != false || item["transcript_version"] != float64(1) {
		t.Fatal(item)
	}
	if other := client(s.getEpisodeSpeakers, "three", nil); other["speakers"].([]any)[0].(map[string]any)["person_id"] != nil {
		t.Fatal(other)
	}
	list := client(s.listPodcastPeople, "", nil)
	if len(list["automatic"].([]any)) != 1 || list["people"].([]any)[0].(map[string]any)["samples"] != float64(1) {
		t.Fatal(list)
	}
	reverted := edit("two", object{"action": "reject", "speaker_id": "1:A", "person_id": id})
	if reverted["speakers"].([]any)[0].(map[string]any)["reason"] != "rejected" {
		t.Fatal(reverted)
	}
	personID = id.(string)
	profile := client(s.getPodcastPerson, "", nil)
	if len(profile["appearances"].([]any)) != 1 {
		t.Fatal(profile)
	}
	sql(`INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES('backfill','show','',now(),'{}');
 INSERT INTO podcast_episode_transcripts(episode_id,status,embedding_model,embedding_dim,raw_segments_json,cluster_embeddings_json,speaker_map_json)
 VALUES('backfill','ready','unit',2,'[{"start":0,"end":6,"speaker":"A","text":"示例"}]','{"A":{"duration":6,"embedding":[1,0]}}','{"A":"原名"}')`)
	discovery := client(s.podcastPeopleDiscovery, "", nil)
	if len(discovery["pending"].([]any)) != 1 {
		t.Fatal(discovery)
	}
	preview := client(s.previewPersonMatches, "", object{"episode_id": "one"})
	if len(preview["matches"].([]any)) != 1 {
		t.Fatal(preview)
	}
	applied := client(s.applyPersonMatches, "", object{"episode_id": "one", "preview_digest": preview["preview_digest"], "matches": []object{{"episode_id": "backfill", "speaker_id": "A", "transcript_version": 1}}})
	batchID = applied["batch_id"].(string)
	undone := client(s.undoPersonMatchBatch, "", nil)
	if undone["restored"] != float64(1) {
		t.Fatal(undone)
	}
	count := func() float64 {
		return client(s.listTranscriptionWorkers, "", nil)["workers"].([]any)[0].(map[string]any)["recent"].(map[string]any)["count"].(float64)
	}
	claim("", 0)
	claim("first", 16378)
	if count() != 3 {
		t.Fatal("transient sample reset history")
	}
	claim("second", 16378)
	if count() != 0 {
		t.Fatal("hardware replacement did not reset history")
	}
}
