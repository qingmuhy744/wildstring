package main

import (
	"fmt"
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestPodcastHotwordOrderAndLimit(t *testing.T) {
	notes := podcastNoteTerms(`<script>《不要提取》</script><strong>【嘉宾】</strong>小林（作者）、阿青<br>
	Keywords: AI, Karl Deisseroth<p>讨论了《海边》与《山间》。00:03 开始</p>`)
	got := mergePodcastHotwords([]string{" ai ", "  ", strings.Repeat("长", 81)}, notes, []string{"小林", "Karl  Deisseroth", "小方"})
	if !slices.Equal(got, []string{"ai", "小林", "阿青", "Karl Deisseroth", "海边", "山间", "小方"}) {
		t.Fatal(got)
	}
	var many []string
	for i := range 100 {
		many = append(many, fmt.Sprintf("词%d", i))
	}
	got = mergePodcastHotwords([]string{"手动词", "手动词"}, many)
	if len(got) != 80 || got[0] != "手动词" || got[79] != "词78" {
		t.Fatal(got)
	}
}

func TestPodcastGlossariesAndConfirmedSpeech(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "fixture-podcast-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	exec := func(sql string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO podcast_libraries(id,name) VALUES('other','Other');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('other','admin');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Show','{}'),('elsewhere','Elsewhere','{}');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','show'),('other','elsewhere'),('other','show');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES
 ('one','show','','2026-01-01','{"title":"一期"}'),('two','elsewhere','','2026-02-01','{"title":"二期"}'),
 ('new','show','',now(),'{"title":"读《诗集》","description":"主播：小川","rss_hotwords":["Ada"]}'),
 ('part1','show','',now(),'{"description":"关键词：热茶"}'),('part2','show','',now(),'{"description":"嘉宾：小晴"}');
 INSERT INTO podcast_episode_transcripts(episode_id,status,speaker_map_json,raw_segments_json,polished_segments_json) VALUES
 ('one','ready','{"2:A":"Lin","B":"Lin","C":"改过","D":"Lin","E":"另一人"}',
 '[{"speaker":"A","chunk":2,"text":"旧字","start":0,"end":2}]',
 '[{"speaker":"A","chunk":2,"text":"新字 Poem 100%","start":0,"end":2},
 {"speaker":"A","chunk":2,"speaker_override":"另一人","text":"被覆盖","start":2,"end":3},
 {"speaker":"B","text":"自动归名","start":3,"end":4},
 {"speaker":"C","text":"失效关联","start":4,"end":5},
 {"speaker":"D","text":"未关联的同名","start":5,"end":6}]'),
 ('two','ready','{"cluster":"Lin","Y":"他台人物"}',
 '[{"speaker":"A","cluster_id":"cluster","text":"跨节目 POEM","start":7.5,"end":9}]','[]');
 INSERT INTO podcast_people(id,name) VALUES('p','Lin'),('other','他台人物'),('auto','另一人');
 INSERT INTO podcast_episode_people(episode_id,speaker_id,name,person_id,auto_score) VALUES
 ('one','2:A','Lin','p',NULL),('one','B','Lin','p',0.91),('one','C','Lin','p',NULL),('one','E','另一人','auto',0.87),
 ('two','cluster','Lin','p',NULL),('two','Y','他台人物','other',NULL);
 INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','admin','Node','fixture','fixture')`)
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	const episode = "/podcasts/episodes/new/"
	preview := client.request("GET", episode+"transcript", nil, 200)
	if !reflect.DeepEqual(preview["hotwords"], []any{"Ada", "小川", "诗集", "Lin"}) {
		t.Fatal(preview)
	}
	queued := client.request("POST", episode+"transcribe", object{"hotwords": []string{"自选", "ada"}}, 200)
	if !reflect.DeepEqual(queued["hotwords"], []any{"自选", "ada", "小川", "诗集", "Lin"}) {
		t.Fatal(queued)
	}
	client.request("DELETE", episode+"transcribe", nil, 200)
	queued = client.request("POST", episode+"transcribe", object{"hotwords": []string{"自选"}, "replace_hotwords": true}, 200)
	if !reflect.DeepEqual(queued["hotwords"], []any{"自选"}) {
		t.Fatal(queued)
	}
	batch := client.request("POST", "/podcasts/show/transcription-batch", object{"episode_ids": []string{"one", "part1", "part2", "part1"}, "hotwords": []string{"共用"}}, 200)
	if batch["queued"] != float64(2) {
		t.Fatal(batch)
	}
	for id, term := range map[string]string{"part1": "热茶", "part2": "小晴"} {
		job := client.request("GET", "/podcasts/episodes/"+id+"/transcript", nil, 200)
		if !reflect.DeepEqual(job["hotwords"], []any{"共用", term, "Lin"}) {
			t.Fatal(job)
		}
	}
	voice := client.request("POST", "/podcasts/episodes/one/transcribe", object{"job_type": "voiceprint_only"}, 200)
	if !reflect.DeepEqual(voice["hotwords"], []any{}) {
		t.Fatal(voice)
	}
	const endpoint = "/podcasts/people/search?"
	search := func(query string) []any {
		t.Helper()
		return client.request("GET", endpoint+query, nil, 200)["items"].([]any)
	}
	client.request("GET", endpoint+"q=poem", nil, 422)
	client.request("GET", endpoint+"person_id=p&name=Lin", nil, 422)
	hits := search("person_id=p")
	if len(hits) != 2 || hits[0].(map[string]any)["start"] != 7.5 || hits[1].(map[string]any)["text"] != "新字 Poem 100%" ||
		!reflect.DeepEqual(hits, search("name=lin&q=poem")) || len(search("name=lin&q=%25")) != 1 {
		t.Fatal(hits)
	}
	page := client.request("GET", endpoint+"person_id=p&limit=1", nil, 200)
	if page["has_more"] != true || !reflect.DeepEqual(page["items"], hits[:1]) || !reflect.DeepEqual(search("person_id=p&offset=1"), hits[1:]) {
		t.Fatal(page)
	}
	exec("UPDATE podcast_library_members SET displayed=false WHERE library_id='other'")
	if !reflect.DeepEqual(search("name=Lin"), hits[1:]) {
		t.Fatal("hidden library returned")
	}
	exec("UPDATE podcast_library_members SET displayed=true WHERE library_id='other'; DELETE FROM podcast_library_members WHERE library_id='family'")
	transcript := client.request("GET", "/podcasts/episodes/one/transcript", nil, 200)
	for i, segment := range remoteObject(transcript["transcript"])["segments"].([]any) {
		person := remoteObject(segment)["person_id"]
		if (i == 0 && person != "p") || (i > 0 && person != nil) {
			t.Fatal("viewer must only receive a person for confirmed speech", segment)
		}
	}
	if job := client.request("GET", episode+"transcript", nil, 200); job["hotwords"] != nil {
		t.Fatal("viewer could read task hotwords", job)
	}
	exec("DELETE FROM podcast_library_shows WHERE show_id='show'")
	if !reflect.DeepEqual(search("person_id=p"), hits[:1]) {
		t.Fatal("removed show returned")
	}
	exec("DELETE FROM podcast_library_members WHERE user_id='admin'")
	if len(search("person_id=p")) != 0 || len(search("name=Lin")) != 0 {
		t.Fatal("revoked grant returned transcript")
	}
}
