package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestProviderDiff(t *testing.T) {
	current := object{
		"title": " Straße ", "artists": []any{"A", "B"}, "album": "Album", "label": "Label",
		"release_date": "2012-09-01", "original_date": "2010-08", "track_number": float64(1),
		"tags": []any{" "}, "external_ids": map[string]any{"release": "A", "recording": "B"},
	}
	unchanged := object{
		"title": "ＳＴＲＡＳＳＥ", "artists": []string{" a ", "A", "Ｂ", " "}, "album": nil, "label": "  ",
		"release_date": "2012", "original_date": "2009", "track_number": json.Number("1"),
		"disc_number": 0, "tags": []any{}, "external_ids": object{"recording": "B", "release": "A"},
	}
	if changed, fill, keys := providerDiff(current, unchanged); len(changed)+len(keys)+len(fill) != 0 {
		t.Fatalf("ineffective changes: %v %v %v", changed, fill, keys)
	}
	fields := object{
		"artists": []string{"B", "A", "Ｂ"}, "original_date": "2010-08-02", "release_date": "2013-02",
		"tags": []any{" Jazz ", "ＪＡＺＺ"}, "disc_number": 2, "description": " New ", "status": "missing",
	}
	want := map[string]any{"artists": []any{"B", "A"}, "original_date": "2010-08-02", "tags": []any{"Jazz"}, "disc_number": 2, "description": "New"}
	changed, fill, keys := providerDiff(current, fields)
	if !reflect.DeepEqual(changed, want) || !slices.Equal(fill, []string{"description", "disc_number", "tags"}) {
		t.Fatalf("changes %v, empty fields %v", changed, fill)
	}
	want["tags"], want["disc_number"], want["description"] = []string{"Jazz", "JAZZ"}, json.Number("2"), "ＮＥＷ"
	_, _, other := providerDiff(current, want)
	if len(keys) != len(changed) || !reflect.DeepEqual(keys, other) {
		t.Fatalf("equal source values have different keys: %v %v", keys, other)
	}
}

func TestProviderRejectionMemoryPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, args...); err != nil {
			t.Fatal(err)
		}
	}
	// Upgrade a rejected row which included unchanged fields, then run the
	// scheduled job cleanup before the next lookup has a chance to backfill it.
	exec(`ALTER TABLE music_provider_suggestions DROP COLUMN content_hash, DROP COLUMN cover_invalid, ALTER COLUMN job_id SET NOT NULL;
	 INSERT INTO libraries(id,name) VALUES('music','Music');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 VALUES('song','music','song.mp3',1,1,'song','song','{"title":"Song","artists":["Artist"],"status":"available"}');
	 INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options,acknowledged_at,updated_at)
	 VALUES('old','song',1,'completed','{}',now(),now()-interval '31 days')`)
	exec(`INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match,status)
	 VALUES('old','old','song',1,'lastfm','','{"title":"Song","artists":["Artist"],"album":"Album"}',$1,'rejected')`,
		object{"input_fingerprint": agentLookupFingerprint(object{"title": "Song", "artists": []string{"Artist"}})})
	exec(providerTaskSchema)
	exec(clearProviderHistory, nil, nil)
	album := "ＡＬＢＵＭ"
	s.providerTransport = contractTransport(func(*http.Request) (*http.Response, error) {
		reply := `{"track":{"name":"SONG","artist":{"name":"Artist"},"album":{"title":"` + album + `"}}}`
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(reply))}, nil
	})
	checkLookup := func(job string, force bool, want int) {
		t.Helper()
		exec(`INSERT INTO music_provider_jobs(id,track_id,metadata_version,options) VALUES($1,'song',1,$2)`, job, providerOptions{Force: force, Mode: "all"})
		cfg := providerSettings{Enabled: true, LastFM: true, Priority: []string{"lastfm"}}
		if err := s.processProviderJob(ctx, cfg, providerCredentials{APIKey: "fixture"}); err != nil {
			t.Fatal(err)
		}
		var status string
		var count int
		err := s.db.QueryRow(ctx, `SELECT status,(SELECT count(*) FROM music_provider_suggestions WHERE status='pending')
		 FROM music_provider_jobs WHERE id=$1`, job).Scan(&status, &count)
		if err != nil || status != "completed" || count != want {
			t.Fatalf("%s: status=%s, pending=%d want=%d: %v", job, status, count, want, err)
		}
	}
	checkLookup("automatic", false, 0)
	checkLookup("forced", true, 1)
	var same bool
	err := s.db.QueryRow(ctx, `SELECT count(*)=2 AND count(DISTINCT content_hash)=1 AND min(length(content_hash))=64
	 AND bool_and(job_id IS NULL OR fields='{"album":"ＡＬＢＵＭ"}'::jsonb) FROM music_provider_suggestions`).Scan(&same)
	if err != nil || !same {
		t.Fatalf("legacy rejection and forced suggestion should match: %v", err)
	}
	exec(`UPDATE music_provider_suggestions SET status='rejected' WHERE job_id='forced'`)
	exec(clearProviderHistory, "music", float64(time.Now().Unix()+1))
	var retained int
	if err = s.db.QueryRow(ctx, "SELECT count(*) FROM music_provider_suggestions WHERE job_id IS NULL AND status='rejected'").Scan(&retained); err != nil || retained != 2 {
		t.Fatalf("clearing jobs lost rejections: retained=%d, %v", retained, err)
	}
	checkLookup("repeat", false, 0)
	exec("DELETE FROM music_provider_cache")
	album = "Different"
	checkLookup("changed", false, 1)
	exec(`UPDATE music_provider_suggestions SET status='rejected' WHERE job_id='changed';
	 UPDATE tracks SET metadata=metadata||'{"duration_ms":180000}'::jsonb WHERE id='song'`)
	checkLookup("new-input", false, 1)
}

func TestProviderCoverAndFieldFilteringPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `
	 INSERT INTO users(id,username,password_hash,profile) VALUES('editor','editor','x','user');
	 INSERT INTO libraries(id,name) VALUES('music','Music');
	 INSERT INTO user_library_access(user_id,library_id,role) VALUES('editor','music','editor');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 VALUES('song','music','song.mp3',1,1,'song','song','{"title":"Song","format":"mp3","duration_ms":60000,"status":"available","release_date":"2012-09-01"}');
	 INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options) VALUES('job','song',1,'completed','{}')`); err != nil {
		t.Fatal(err)
	}
	current := object{"title": "Song", "release_date": "2012-09-01", "duration_ms": 60000}
	fp := agentLookupFingerprint(current)
	const cover = "https://example.test/cover"
	items := []providerCandidate{
		{"a", "", cover, object{"title": "song", "label": "Label"}, object{"input_fingerprint": fp}},
		{"b", "", cover, object{"label": "LABEL"}, object{"input_fingerprint": fp}},
		{"c", "", cover, object{}, object{"input_fingerprint": fp}},
		{"d", "", "", object{"release_date": "2012"}, object{"input_fingerprint": fp}},
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if err = saveProviderCandidates(ctx, tx, providerJob{ID: "job", Track: "song", Version: 1}, current, items); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	var labels, covers int
	var sources []string
	err = s.db.QueryRow(ctx, `SELECT count(*),count(cover_url),(SELECT match->'cover_providers' FROM music_provider_suggestions WHERE provider='a')
	 FROM music_provider_suggestions`).Scan(&labels, &covers, &sources)
	if err != nil || labels != 2 || covers != 1 || !slices.Equal(sources, []string{"a", "b", "c"}) {
		t.Fatalf("stored candidates=%d, covers=%d, sources=%v: %v", labels, covers, sources, err)
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match,cover_url,cover_invalid)
	 VALUES('legacy','job','song',1,'old','','{"release_date":"2012"}',$1,$2,true)`, object{"input_fingerprint": fp}, cover); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `UPDATE music_provider_suggestions SET cover_invalid=true WHERE provider='a'`); err != nil {
		t.Fatal(err)
	}
	counts, err := s.pendingProviderCounts(ctx, []any{"editor", "user", "music", "song"}, displayedLibrary+" AND t.id=$4")
	if err != nil || counts["song"] != 2 {
		t.Fatalf("pending counts: %v, %v", counts, err)
	}
	req := httptest.NewRequest("GET", "/tracks/song", nil)
	req.SetPathValue("track", "song")
	out := httptest.NewRecorder()
	if err = s.providerResults(out, req, user{ID: "editor", Profile: "user", editsMusic: true}); err != nil {
		t.Fatal(err)
	}
	var data struct{ Suggestions []object }
	if err = json.Unmarshal(out.Body.Bytes(), &data); err != nil || len(data.Suggestions) != 2 {
		t.Fatalf("suggestions: %s %v", out.Body.String(), err)
	}
	for _, row := range data.Suggestions {
		fields := remoteObject(row["fields"])
		if row["cover_url"] != nil || len(fields) != 1 || fields["label"] == nil || remoteObject(row["display"])["title"] != "Song" {
			t.Fatalf("invalid cover or fields: %v", row)
		}
	}

	// A cover-only source merged into a different row can be returned first
	// on a later lookup. Its rejected image must not reappear under that name.
	if _, err = s.db.Exec(ctx, `UPDATE music_provider_suggestions SET status='rejected' WHERE provider IN ('a','b')`); err != nil {
		t.Fatal(err)
	}
	tx, err = s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	reordered := []providerCandidate{items[2], items[0], items[1]}
	for i := range reordered {
		reordered[i].Match = object{"input_fingerprint": fp}
	}
	if err = saveProviderCandidates(ctx, tx, providerJob{ID: "job", Track: "song", Version: 1}, current, reordered); err != nil {
		t.Fatal(err)
	}
	var fresh int
	if err = tx.QueryRow(ctx, `SELECT count(*) FROM music_provider_suggestions WHERE provider='c' AND status='pending'`).Scan(&fresh); err != nil || fresh != 0 {
		t.Fatalf("merged cover reappeared after rejection: %d, %v", fresh, err)
	}
}
