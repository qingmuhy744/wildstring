package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func TestMetadataReviewAtomicAcceptance(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("set WILDSTRING_TEST_POSTGRES_DSN to an isolated PostgreSQL database")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, serverSettingsSchema, musicSchema, pluginLyricsSchema, providerSchema, providerTaskSchema, providerReleaseSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema, agentResearchSchema, agentMemorySchema, agentReviewSchema, agentCoverDraftSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	prefix, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	owner, listener, library := prefix+"owner", prefix+"listener", prefix+"library"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1 OR id=$2`, owner, listener)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1`, library)
	for _, statement := range []struct {
		query string
		args  []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner'),($2,$2,'x','user')`, []any{owner, listener}},
		{`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 day'),($3,$4,now()+interval '1 day')`, []any{tokenHash(prefix + "owner-session"), owner, tokenHash(prefix + "listener-session"), listener}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Synthetic')`, []any{library}},
		{`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager')`, []any{owner, library}},
	} {
		if _, err = db.Exec(ctx, statement.query, statement.args...); err != nil {
			t.Fatal(err)
		}
	}
	for i := 1; i <= 2; i++ {
		track := fmt.Sprintf("%strack-%d", prefix, i)
		job := fmt.Sprintf("%sjob-%d", prefix, i)
		suggestion := fmt.Sprintf("%ssuggestion-%d", prefix, i)
		metadata := object{"title": fmt.Sprintf("Track %d", i), "artists": []string{"Artist"}, "album": "Album", "album_id": prefix + "album", "album_artists": []string{"Artist"}, "duration_ms": 123000, "status": "available", "format": "flac", "has_cover": false, "relative_path": "private.flac"}
		if _, err = db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES($1,$2,$3,1,1,$1,'track',$4)`, track, library, fmt.Sprintf("file%d.flac", i), metadata); err != nil {
			t.Fatal(err)
		}
		if _, err = db.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) VALUES($1,1,$2,'{"description":"Manual note"}')`, track, metadata); err != nil {
			t.Fatal(err)
		}
		if _, err = db.Exec(ctx, `INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options) VALUES($1,$2,1,'succeeded','{}')`, job, track); err != nil {
			t.Fatal(err)
		}
		fields := object{"title": fmt.Sprintf("Updated %d", i), "track_number": i}
		match := object{"input_fingerprint": agentLookupFingerprint(metadata)}
		if _, err = db.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match) VALUES($1,$2,$3,1,'synthetic','https://example.test/source',$4,$5)`, suggestion, job, track, fields, match); err != nil {
			t.Fatal(err)
		}
	}
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	stopBackground := s.startBackground()
	defer stopBackground()
	mux := http.NewServeMux()
	s.registerAgentReview(mux)
	s.registerAgentCoverDrafts(mux)
	s.registerAgentDrafts(mux)
	call := func(method, path, body, cookie string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: cookie})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	session := prefix + "owner-session"
	w := call("GET", "/api/v1/agent/metadata-review/albums", "", session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), prefix+"album") {
		t.Fatalf("albums: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/metadata-review?album_id="+prefix+"album", "", prefix+"listener-session")
	if w.Code != 403 {
		t.Fatalf("listener review: %d", w.Code)
	}
	w = call("GET", "/api/v1/agent/metadata-review?album_id="+prefix+"album", "", session)
	if w.Code != 200 || strings.Contains(w.Body.String(), "private.flac") {
		t.Fatalf("review: %d %s", w.Code, w.Body.String())
	}

	var doc struct {
		Items []struct {
			ID          string `json:"id"`
			Suggestions []struct {
				ID     string `json:"id"`
				Digest string `json:"candidate_digest"`
			} `json:"suggestions"`
		} `json:"items"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &doc); err != nil || len(doc.Items) != 2 {
		t.Fatalf("review decode: %v %s", err, w.Body.String())
	}
	items := []agentReviewItem{}
	for _, track := range doc.Items {
		if len(track.Suggestions) != 1 {
			t.Fatal("missing suggestion")
		}
		c := track.Suggestions[0]
		items = append(items, agentReviewItem{TrackID: track.ID, MetadataVersion: 1, Fields: []reviewField{{"title", c.ID, c.Digest}, {"track_number", c.ID, c.Digest}}})
	}
	request, _ := json.Marshal(object{"items": items, "idempotency_key": "synthetic-review-key"})
	if _, err = db.Exec(ctx, `UPDATE music_provider_suggestions SET fields=fields||'{"title":"changed"}'::jsonb WHERE id=$1`, items[1].Fields[0].SuggestionID); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/metadata-review/accept", string(request), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"conflict"`) {
		t.Fatalf("candidate conflict: %d %s", w.Code, w.Body.String())
	}
	var version int
	if err = db.QueryRow(ctx, `SELECT version FROM music_metadata WHERE track_id=$1`, items[0].TrackID).Scan(&version); err != nil || version != 1 {
		t.Fatalf("partial metadata change: %d %v", version, err)
	}
	if _, err = db.Exec(ctx, `UPDATE music_provider_suggestions SET fields=jsonb_set(fields,'{title}',to_jsonb($2::text)) WHERE id=$1`, items[1].Fields[0].SuggestionID, fmt.Sprintf("Updated %s", strings.TrimPrefix(items[1].TrackID, prefix+"track-"))); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/metadata-review/accept", string(request), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("accept: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/metadata-review/accept", string(request), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("idempotency: %d %s", w.Code, w.Body.String())
	}
	var overrides []byte
	if err = db.QueryRow(ctx, `SELECT version,overrides FROM music_metadata WHERE track_id=$1`, items[0].TrackID).Scan(&version, &overrides); err != nil || version != 2 || !strings.Contains(string(overrides), "Manual note") || !strings.Contains(string(overrides), "Updated") {
		t.Fatalf("manual override preservation: %d %s %v", version, overrides, err)
	}
	var source, ref string
	if err = db.QueryRow(ctx, `SELECT m.origins->>'title',h.note::jsonb->>'source_ref' FROM music_metadata m JOIN track_edit_history h USING (track_id) WHERE m.track_id=$1 AND h.note::jsonb->>'source'='provider'`, items[0].TrackID).Scan(&source, &ref); err != nil || source != "synthetic:https://example.test/source" || ref != items[0].Fields[0].SuggestionID {
		t.Fatalf("review history %q %q %v", source, ref, err)
	}
	// A synthetic saved image exercises snapshot preview and acceptance without network.
	if err = root.MkdirAll("provider-covers", 0700); err != nil {
		t.Fatal(err)
	}
	prepare := func(trackID, suffix string, version int) (object, string) {
		t.Helper()
		imagePath := "provider-covers/" + suffix + ".jpg"
		if err = root.WriteFile(imagePath, []byte("synthetic-"+suffix), 0600); err != nil {
			t.Fatal(err)
		}
		var metadata map[string]any
		var currentCover *string
		if err = db.QueryRow(ctx, `SELECT metadata,cover_path FROM tracks WHERE id=$1`, trackID).Scan(&metadata, &currentCover); err != nil {
			t.Fatal(err)
		}
		job := prefix + "cover-job-" + suffix
		suggestion := prefix + "cover-suggestion-" + suffix
		if _, err = db.Exec(ctx, `INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options) VALUES($1,$2,$3,'succeeded','{}')`, job, trackID, version); err != nil {
			t.Fatal(err)
		}
		fields := object{"title": "Combined title"}
		match := object{"input_fingerprint": agentLookupFingerprint(metadata)}
		if _, err = db.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,cover_url,fields,match) VALUES($1,$2,$3,$4,'synthetic','https://example.test/source','https://example.test/cover',$5,$6)`, suggestion, job, trackID, version, fields, match); err != nil {
			t.Fatal(err)
		}
		candidate, err := agentReviewCandidate(ctx, db, suggestion, trackID, false)
		if err != nil {
			t.Fatal(err)
		}
		source, _ := json.Marshal(metadata["cover_source"])
		hasCover, _ := metadata["has_cover"].(bool)
		draft, err := s.agentSaveCoverDraft(ctx, user{ID: owner, Profile: "owner", editsMusic: true, managesMusic: true}, "Synthetic cover", providerCoverSuggestion{ID: suggestion, Track: trackID, Provider: "synthetic", Version: version}, candidate.Digest, []agentCoverTarget{{TrackID: trackID, MetadataVersion: version, CoverPath: currentCover, CoverSource: source, HasCover: hasCover}}, imagePath, object{"track_id": trackID, "title": "Synthetic", "provider": "synthetic", "has_cover": false})
		if err != nil {
			t.Fatal(err)
		}
		return draft, candidate.Digest
	}
	cover, _ := prepare(items[0].TrackID, "first", 2)
	coverID := cover["id"].(string)
	digest := cover["preview_digest"].(string)
	w = call("GET", "/api/v1/agent/drafts/"+coverID+"/cover-preview", "", session)
	if w.Code != 200 || w.Body.String() != "synthetic-first" {
		t.Fatalf("cover preview: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+coverID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"cover-test-key","preview_digest":%q}`, digest), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("cover accept: %d %s", w.Code, w.Body.String())
	}
	var coverPath string
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version); err != nil || version != 3 || coverPath != "provider-covers/first.jpg" {
		t.Fatalf("cover result: %s %d %v", coverPath, version, err)
	}
	_, candidateDigest := prepare(items[0].TrackID, "second", 3)
	var img bytes.Buffer
	if err = jpeg.Encode(&img, image.NewRGBA(image.Rect(0, 0, 10, 10)), nil); err != nil {
		t.Fatal(err)
	}
	s.providerTransport = contractTransport(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(bytes.NewReader(img.Bytes()))}, nil
	})
	sid := prefix + "cover-suggestion-second"
	s.registerProviders(mux)
	w = call("GET", "/api/v1/manage/providers/suggestions/"+sid+"/cover-preview", "", session)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	combinedItem := agentReviewItem{TrackID: items[0].TrackID, MetadataVersion: 3, Fields: []reviewField{{"title", sid, candidateDigest}}, CoverID: sid, CoverDigest: candidateDigest, CoverSHA: w.Header().Get("X-Cover-SHA256")}
	combinedRequest, _ := json.Marshal(object{"items": []agentReviewItem{combinedItem}, "idempotency_key": "combined-test-key"})
	w = call("POST", "/api/v1/agent/metadata-review/accept", string(combinedRequest), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("combined accept: %d %s", w.Code, w.Body.String())
	}
	var title string
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version,t.metadata->>'title' FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version, &title); err != nil || version != 4 || (!strings.HasPrefix(coverPath, "provider-covers/") || coverPath == "provider-covers/first.jpg") || title != "Combined title" {
		t.Fatalf("combined result: %s %d %s %v", coverPath, version, title, err)
	}
	secondPath := coverPath
	third, _ := prepare(items[0].TrackID, "third", 4)
	thirdID := third["id"].(string)
	thirdDigest := third["preview_digest"].(string)
	w = call("POST", "/api/v1/agent/drafts/"+thirdID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"cover-third-key","preview_digest":%q}`, thirdDigest), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"revertible":true`) {
		t.Fatalf("revertible cover: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+thirdID+"/revert", `{"version":1}`, session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"reverted"`) {
		t.Fatalf("cover revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version); err != nil || version != 6 || coverPath != secondPath {
		t.Fatalf("cover restore: %s %d %v", coverPath, version, err)
	}
	linked, _ := prepare(items[0].TrackID, "linked", 6)
	linkedID := linked["id"].(string)
	batchRaw, _ := json.Marshal(object{"kind": "metadata_batch", "title": "Combined draft", "payload": object{"items": []object{{"track_id": items[0].TrackID, "metadata_version": 6, "overrides": object{"title": "Linked metadata"}}}, "cover_draft_id": linkedID}})
	w = call("POST", "/api/v1/agent/drafts", string(batchRaw), session)
	if w.Code != 200 {
		t.Fatalf("linked draft: %d %s", w.Code, w.Body.String())
	}
	var parent struct {
		ID     string `json:"id"`
		Digest string `json:"preview_digest"`
	}
	if json.Unmarshal(w.Body.Bytes(), &parent) != nil || parent.Digest == "" {
		t.Fatalf("linked preview: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+parent.ID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"linked-meta-key","preview_digest":%q}`, parent.Digest), session)
	if w.Code != 200 {
		t.Fatalf("linked apply: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version,t.metadata->>'title' FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version, &title); err != nil || version != 7 || coverPath != "provider-covers/linked.jpg" || title != "Linked metadata" {
		t.Fatalf("linked result: %s %d %s %v", coverPath, version, title, err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+parent.ID+"/revert", `{"version":1}`, session)
	if w.Code != 200 {
		t.Fatalf("linked revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version,t.metadata->>'title' FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version, &title); err != nil || version != 8 || coverPath != secondPath || title != "Combined title" {
		t.Fatalf("linked restoration: %s %d %s %v", coverPath, version, title, err)
	}
	w = call("GET", "/api/v1/agent/drafts/"+linkedID, "", session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"reverted"`) {
		t.Fatalf("linked child status: %d %s", w.Code, w.Body.String())
	}
	rejected, _ := prepare(items[0].TrackID, "reject", 8)
	rejectedID := rejected["id"].(string)
	w = call("POST", "/api/v1/agent/drafts/"+rejectedID+"/reject", `{"version":1}`, session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"rejected"`) {
		t.Fatalf("cover rejection: %d %s", w.Code, w.Body.String())
	}
	var unread int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM go_agent_notifications WHERE user_id=$1 AND draft_id=$2 AND event_type='draft.pending' AND read_at IS NULL`, owner, rejectedID).Scan(&unread); err != nil || unread != 0 {
		t.Fatalf("cover notification settlement: %d %v", unread, err)
	}
	reuseBody, _ := json.Marshal(object{"kind": "cover", "title": "Reuse", "payload": object{"source_track_id": items[0].TrackID, "source_metadata_version": 8, "targets": []object{{"track_id": items[1].TrackID, "metadata_version": 2}}}})
	w = call("POST", "/api/v1/agent/drafts", string(reuseBody), session)
	if w.Code != 200 {
		t.Fatalf("reuse create: %d %s", w.Code, w.Body.String())
	}
	var reuse struct {
		ID     string `json:"id"`
		Digest string `json:"preview_digest"`
	}
	if json.Unmarshal(w.Body.Bytes(), &reuse) != nil || reuse.Digest == "" {
		t.Fatalf("reuse preview: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+reuse.ID+"/approve", fmt.Sprintf(`{"version":1,"preview_digest":%q}`, reuse.Digest), session)
	if w.Code != 200 {
		t.Fatalf("reuse approve: %d %s", w.Code, w.Body.String())
	}
	patchReuse, _ := json.Marshal(object{"version": 1, "title": "Updated reuse", "payload": object{"source_track_id": items[0].TrackID, "source_metadata_version": 8, "targets": []object{{"track_id": items[1].TrackID, "metadata_version": 2}}}})
	w = call("PATCH", "/api/v1/agent/drafts/"+reuse.ID, string(patchReuse), session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"pending"`) || !strings.Contains(w.Body.String(), `"version":2`) {
		t.Fatalf("cover payload patch: %d %s", w.Code, w.Body.String())
	}
	if json.Unmarshal(w.Body.Bytes(), &reuse) != nil {
		t.Fatal(w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+reuse.ID+"/accept", fmt.Sprintf(`{"version":2,"idempotency_key":"reuse-cover-key","preview_digest":%q}`, reuse.Digest), session)
	if w.Code != 200 {
		t.Fatalf("reuse apply: %d %s", w.Code, w.Body.String())
	}
	var reusedPath *string
	if err = db.QueryRow(ctx, `SELECT cover_path FROM tracks WHERE id=$1`, items[1].TrackID).Scan(&reusedPath); err != nil || reusedPath == nil || !strings.Contains(*reusedPath, "provider-covers/reuse-") {
		t.Fatalf("reuse path: %v %v", reusedPath, err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+reuse.ID+"/revert", `{"version":2}`, session)
	if w.Code != 200 {
		t.Fatalf("reuse revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT cover_path FROM tracks WHERE id=$1`, items[1].TrackID).Scan(&reusedPath); err != nil || reusedPath != nil {
		t.Fatalf("reuse restoration: %v %v", reusedPath, err)
	}
	coverA, _ := prepare(items[0].TrackID, "batch-a", 8)
	coverAID := coverA["id"].(string)
	w = call("POST", "/api/v1/agent/drafts/"+coverAID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"cover-batch-a","preview_digest":%q}`, coverA["preview_digest"]), session)
	if w.Code != 200 {
		t.Fatalf("cover batch A: %d %s", w.Code, w.Body.String())
	}
	coverB, _ := prepare(items[0].TrackID, "batch-b", 9)
	coverBID := coverB["id"].(string)
	w = call("POST", "/api/v1/agent/drafts/"+coverBID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"cover-batch-b","preview_digest":%q}`, coverB["preview_digest"]), session)
	if w.Code != 200 {
		t.Fatalf("cover batch B: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts", `{"kind":"playlist","title":"Batch playlist","payload":{"name":"Batch playlist","track_ids":[]}}`, session)
	if w.Code != 200 {
		t.Fatalf("batch playlist create: %d %s", w.Code, w.Body.String())
	}
	var playlistDraft struct {
		ID string `json:"id"`
	}
	if json.Unmarshal(w.Body.Bytes(), &playlistDraft) != nil {
		t.Fatal(w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+playlistDraft.ID+"/accept", `{"version":1,"idempotency_key":"batch-playlist"}`, session)
	if w.Code != 200 {
		t.Fatalf("batch playlist apply: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/revert-batch", fmt.Sprintf(`{"draft_ids":[%q,%q,%q]}`, coverAID, coverBID, playlistDraft.ID), session)
	if w.Code != 200 {
		t.Fatalf("cover batch revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version); err != nil || version != 12 || coverPath != secondPath {
		t.Fatalf("cover batch restore: %s %d %v", coverPath, version, err)
	}
	coverC, _ := prepare(items[0].TrackID, "batch-c", 12)
	coverCID := coverC["id"].(string)
	w = call("POST", "/api/v1/agent/drafts/"+coverCID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"cover-batch-c","preview_digest":%q}`, coverC["preview_digest"]), session)
	if w.Code != 200 {
		t.Fatalf("mixed cover apply: %d %s", w.Code, w.Body.String())
	}
	metaRaw, _ := json.Marshal(object{"kind": "metadata", "title": "Mixed metadata", "payload": object{"track_id": items[0].TrackID, "metadata_version": 13, "overrides": object{"title": "Later metadata"}}})
	w = call("POST", "/api/v1/agent/drafts", string(metaRaw), session)
	if w.Code != 200 {
		t.Fatalf("mixed metadata create: %d %s", w.Code, w.Body.String())
	}
	var meta struct {
		ID string `json:"id"`
	}
	if json.Unmarshal(w.Body.Bytes(), &meta) != nil {
		t.Fatal(w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+meta.ID+"/accept", `{"version":1,"idempotency_key":"mixed-meta-apply"}`, session)
	if w.Code != 200 {
		t.Fatalf("mixed metadata apply: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/revert-batch", fmt.Sprintf(`{"draft_ids":[%q,%q]}`, coverCID, meta.ID), session)
	if w.Code != 200 {
		t.Fatalf("mixed metadata cover revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT t.cover_path,m.version,t.metadata->>'title' FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1`, items[0].TrackID).Scan(&coverPath, &version, &title); err != nil || version != 16 || coverPath != secondPath || title != "Combined title" {
		t.Fatalf("mixed restore: %s %d %s %v", coverPath, version, title, err)
	}
	changed := items[:1]
	different, _ := json.Marshal(object{"items": changed, "idempotency_key": "synthetic-review-key"})
	w = call("POST", "/api/v1/agent/metadata-review/accept", string(different), session)
	if w.Code != 409 {
		t.Fatalf("idempotency conflict: %d %s", w.Code, w.Body.String())
	}
}

func TestMetadataReviewPendingScope(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `
	 INSERT INTO users(id,username,password_hash,profile) VALUES('editor','editor','x','user');
	 INSERT INTO libraries(id,name) VALUES('music','Music'),('other','Other');
	 INSERT INTO user_library_access(user_id,library_id,role) VALUES('editor','music','editor'),('editor','other','viewer');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 SELECT id,lib,id,1,1,id,id,jsonb_build_object('title','Song','artists',jsonb_build_array('A','B'),'status','available','duration_ms',60000,'format','flac','album','Album','album_id',lib,'track_number',pos)
	 FROM (VALUES('old','music',1),('art','music',2),('order','music',3),('stale','music',4),('other','other',1)) AS row(id,lib,pos);
	 INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options) SELECT id,id,1,'completed','{}' FROM tracks;`); err != nil {
		t.Fatal(err)
	}
	fp := agentLookupFingerprint(object{"title": "Song", "album": "Album", "duration_ms": 60000, "artists": []string{"A", "B"}})
	if _, err := s.db.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match,cover_url)
	 SELECT id,id,id,1,'demo','',CASE WHEN id IN ('order','stale') THEN '{"artists":["B","A"]}'::jsonb ELSE '{"title":"Song"}'::jsonb END,
	 jsonb_build_object('input_fingerprint',CASE WHEN id='stale' THEN 'different' ELSE $1::text END),
	 CASE WHEN id='art' THEN 'https://example.test/art' END FROM tracks`, fp); err != nil {
		t.Fatal(err)
	}
	u := user{ID: "editor", Profile: "user", editsMusic: true}
	read := func(handler actorHandler, path string) object {
		t.Helper()
		out := httptest.NewRecorder()
		if err := handler(out, httptest.NewRequest("GET", path, nil), u); err != nil {
			t.Fatal(err)
		}
		var data object
		if err := json.Unmarshal(out.Body.Bytes(), &data); err != nil {
			t.Fatal(err)
		}
		return data
	}
	albums := read(s.agentReviewAlbums, "/albums")
	list := remoteItems(albums["items"])
	if len(list) != 1 || remoteObject(list[0])["count"] != float64(2) {
		t.Fatal(albums)
	}
	track := read(s.agentReview, "/review?track_id=art&limit=1")
	items := remoteItems(track["items"])
	if track["offset"] != float64(0) || len(items) != 1 || remoteObject(items[0])["id"] != "art" {
		t.Fatal(track)
	}
	if other := read(s.agentReview, "/review?album_id=other"); other["total"] != float64(0) {
		t.Fatal(other)
	}
	// Exercise a full page, including tracks without suggestions and another
	// library sharing the album ID. Each pool acquisition here is one query.
	if _, err := s.db.Exec(ctx, `
	 UPDATE tracks SET metadata=jsonb_set(metadata,'{album_id}','"music"') WHERE id='other';
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 SELECT n::text,'music',n::text,1,1,n::text,'',jsonb_build_object('title','Song','format','flac','duration_ms',60000,'status','available','album_id','music','track_number',n)
	 FROM generate_series(5,503) n;
	 INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids) VALUES('lyrics','art','editor','{}');`); err != nil {
		t.Fatal(err)
	}
	signature := pluginTrackVersion("art", trackRecord{RelativePath: "art", Size: 1, Mtime: 1})
	if _, err := s.db.Exec(ctx, `INSERT INTO plugin_lyric_candidates(id,track_id,job_id,data,normalized)
	 SELECT k,'art','lyrics',jsonb_build_object('file_version',CASE WHEN k='old-file' THEN '' ELSE $1::text END,
	  'lyrics_version',lyrics_version + CASE WHEN k='old-lyrics' THEN 1 ELSE 0 END),'{}'
	 FROM tracks CROSS JOIN unnest(ARRAY['valid','old-file','old-lyrics']) k WHERE id='art'`, signature); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options)
SELECT id,id,1,'completed','{}' FROM tracks WHERE id ~ '^[0-9]+$';
INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,match)
SELECT id,id,id,1,'demo','','{"label":"Test"}',jsonb_build_object('input_fingerprint',$1::text) FROM tracks WHERE id ~ '^[0-9]+$'`, pgx.QueryExecModeSimpleProtocol, agentLookupFingerprint(object{"title": "Song", "duration_ms": 60000})); err != nil {
		t.Fatal(err)
	}
	before := s.db.Stat().AcquireCount()
	full := read(s.agentReview, "/review?album_id=music&limit=500")
	if calls := s.db.Stat().AcquireCount() - before; calls > 4 {
		t.Fatalf("full album page took %d database calls", calls)
	}
	items = remoteItems(full["items"])
	if full["total"] != float64(501) || len(items) != 500 || remoteObject(items[499])["id"] != "502" {
		t.Fatalf("review page total=%v size=%d", full["total"], len(items))
	}
	art := remoteObject(items[0])
	candidates := remoteItems(art["suggestions"])
	if art["id"] != "art" || art["lyric_candidate_count"] != float64(1) || len(candidates) != 1 || remoteObject(candidates[0])["id"] != "art" {
		t.Fatal(art)
	}
	last := read(s.agentReview, "/review?track_id=503&limit=100")
	if last["offset"] != float64(500) || len(remoteItems(last["items"])) != 1 {
		t.Fatal(last)
	}
	out := httptest.NewRecorder()
	if err := s.agentReviewPurge(out, httptest.NewRequest("POST", "/purge", nil), u); err != nil {
		t.Fatal(err)
	}
	var ids []string
	if err := s.db.QueryRow(ctx, "SELECT array_agg(id ORDER BY id) FROM music_provider_suggestions WHERE status='pending' AND id !~ '^[0-9]+$'").Scan(&ids); err != nil || strings.Join(ids, ",") != "art,order,other" {
		t.Fatalf("remaining pending %v: %v", ids, err)
	}
}

func TestReviewFusionDecisions(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerAgentReview(mux)
	ctx := t.Context()
	run := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	run(`INSERT INTO libraries(id,name) VALUES('music','Synthetic');
 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','music','editor');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 SELECT id,'music',id||'.mp3',1,1,id,id,'{"status":"available","title":"Song","album":"Demo","album_id":"demo","duration_ms":1200,"format":"mp3","has_cover":false}'
 FROM unnest(ARRAY['first','second']) id;
 INSERT INTO music_provider_jobs(id,track_id,metadata_version,status,options) SELECT id,id,1,'completed','{}' FROM tracks;`)
	fp := agentLookupFingerprint(object{"title": "Song", "album": "Demo", "duration_ms": 1200})
	run(`INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,cover_url,fields,match)
 SELECT sid,tid,tid,1,sid,'https://example.test/'||sid,CASE WHEN sid='art' THEN 'https://covers.example.org/new.jpg' END,fields::jsonb,
 jsonb_build_object('input_fingerprint',CASE WHEN sid='stale' THEN 'expired' ELSE $1::text END)
 FROM (VALUES ('a','first','{"label":"Alpha","album":"Different"}'),('b','first','{"genres":["Jazz"]}'),('art','first','{}'),('stale','first','{"label":"Old"}'),('c','second','{"title":"Changed"}')) v(sid,tid,fields)`, fp)
	jpg := makeTestJPEG(t, 450, 450)
	s.providerTransport = contractTransport(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(bytes.NewReader(jpg))}, nil
	})
	call := func(action string, body object, code int) object {
		t.Helper()
		raw, _ := json.Marshal(body)
		req := httptest.NewRequest("POST", "/api/v1/agent/metadata-review/"+action, bytes.NewReader(raw))
		req.Header.Set("X-Wildstring-Client", "web")
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		out := httptest.NewRecorder()
		mux.ServeHTTP(out, req)
		if out.Code != code {
			t.Fatalf("%s: %d %s", action, out.Code, out.Body.String())
		}
		var result object
		if err := json.Unmarshal(out.Body.Bytes(), &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	check := func(query string) {
		t.Helper()
		var ok bool
		if err := s.db.QueryRow(ctx, query).Scan(&ok); err != nil || !ok {
			t.Fatal(query, err)
		}
	}
	ignore := call("reject", object{"track_ids": []string{"first"}}, 200)
	if ignore["ignored_count"] != float64(3) {
		t.Fatal(ignore)
	}
	check(`SELECT count(*)=3 AND bool_and(track_id='first') FROM music_provider_suggestions WHERE status='rejected'`)
	undoIgnore := object{"undo_id": ignore["undo_id"]}
	call("undo", undoIgnore, 200)
	call("undo", undoIgnore, 409)
	check(`SELECT bool_and(status='pending') FROM music_provider_suggestions`)
	digest := func(sid, tid string) string {
		t.Helper()
		c, err := agentReviewCandidate(ctx, s.db, sid, tid, false)
		if err != nil {
			t.Fatal(err)
		}
		return c.Digest
	}
	bad := agentReviewItem{TrackID: "second", MetadataVersion: 1, Fields: []reviewField{{"title", "c", digest("c", "second")}}}
	call("accept", object{"items": []agentReviewItem{bad}, "fill_only": true, "idempotency_key": "no-overwrite"}, 422)
	img, err := s.providerPreview(ctx, providerCoverSuggestion{ID: "art", Track: "first", Library: "music", URL: "https://covers.example.org/new.jpg"})
	if err != nil {
		t.Fatal(err)
	}
	item := agentReviewItem{TrackID: "first", MetadataVersion: 1, CoverID: "art", CoverDigest: digest("art", "first"), CoverSHA: img.sha, Fields: []reviewField{{"label", "a", digest("a", "first")}, {"album", "a", digest("a", "first")}, {"genres", "b", digest("b", "first")}}}
	apply := func(key string) object {
		return call("accept", object{"items": []agentReviewItem{item}, "idempotency_key": key}, 200)
	}
	run(`UPDATE music_provider_suggestions SET fields='{"genres":["Blues"]}' WHERE id='b'`)
	if apply("retry-mixed")["status"] != "conflict" {
		t.Fatal("changed source accepted")
	}
	check(`SELECT count(*)=0 FROM track_edit_history`)
	check(`SELECT bool_and(cover_path IS NULL) FROM tracks`)
	run(`UPDATE music_provider_suggestions SET fields='{"genres":["Jazz"]}' WHERE id='b'`)
	mixed := apply("retry-mixed")
	if mixed["status"] != "applied" {
		t.Fatal(mixed)
	}
	check(`SELECT count(*)=1 AND bool_and(after_state ? 'cover') FROM track_edit_history`)
	check(`SELECT version=2 AND origins->>'label'='a:https://example.test/a' AND origins->>'genres'='b:https://example.test/b' AND cover_path IS NOT NULL AND metadata->>'label'='Alpha' FROM tracks JOIN music_metadata m ON id=m.track_id WHERE id='first'`)
	check(`SELECT count(*)=0 FROM go_agent_cover_drafts`)
	run(`UPDATE tracks SET lyrics_version=42 WHERE id='first'`)
	call("undo", object{"undo_id": mixed["undo_id"]}, 200)
	check(`SELECT version=3 AND lyrics_version=42 AND cover_path IS NULL AND overrides='{}' AND metadata->>'album_id'='demo' AND NOT(metadata ? 'genres') AND NOT(metadata ? 'label') FROM tracks JOIN music_metadata m ON id=m.track_id WHERE id='first'`)
	check(`SELECT count(*)=3 FROM music_provider_suggestions WHERE track_id='first' AND status='pending' AND match->>'input_fingerprint'<>'expired' AND metadata_version=3`)
	item.Fields = nil
	item.MetadataVersion = 3
	item.CoverDigest = digest("art", "first")
	item.AlbumCover = true
	album := apply("album-art-only")
	if album["status"] != "applied" {
		t.Fatal(album)
	}
	check(`SELECT count(*)=2 AND count(distinct cover_path)=1 FROM tracks WHERE cover_path IS NOT NULL`)
	check(`SELECT status='pending' AND metadata_version=2 FROM music_provider_suggestions WHERE id='c'`)
	call("undo", object{"undo_id": album["undo_id"]}, 200)
	check(`SELECT bool_and(cover_path IS NULL) FROM tracks`)
	check(`SELECT count(*)=0 FROM music_cover_overrides`)
	rejected := call("reject", object{"album_id": "demo"}, 200)
	if rejected["ignored_count"] != float64(4) {
		t.Fatal(rejected)
	}
	run(`UPDATE music_metadata SET version=version+1 WHERE track_id='second'`)
	call("undo", object{"undo_id": rejected["undo_id"]}, 409)
	check(`SELECT count(*)=4 FROM music_provider_suggestions WHERE status='rejected'`)
}

func TestMetadataReviewAcceptAcrossLibraries(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerAgentReview(mux)
	ctx := t.Context()
	_, err := s.db.Exec(ctx, `
	 INSERT INTO libraries(id,name) VALUES ('one','First'),('two','Second');
	 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','one','editor'),('owner','two','editor');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 SELECT id,id,id||'.mp3',1,1,id,id,'{"status":"available","title":"Song","duration_ms":1200,"format":"mp3"}' FROM libraries;
	 INSERT INTO music_provider_suggestions(id,track_id,metadata_version,provider,source_url,fields,match)
	 SELECT id,id,1,'demo','','{"label":"New label"}',jsonb_build_object('input_fingerprint',$1::text) FROM tracks`,
		pgx.QueryExecModeSimpleProtocol, agentLookupFingerprint(object{"title": "Song", "duration_ms": 1200}))
	if err != nil {
		t.Fatal(err)
	}
	var items []agentReviewItem
	for _, id := range []string{"one", "two"} {
		candidate, err := agentReviewCandidate(ctx, s.db, id, id, false)
		if err != nil {
			t.Fatal(err)
		}
		items = append(items, agentReviewItem{TrackID: id, MetadataVersion: 1, Fields: []reviewField{{"label", id, candidate.Digest}}})
	}
	raw, _ := json.Marshal(reviewRequest{Items: items, IdempotencyKey: "across-libraries"})
	for _, library := range []string{"one", ""} {
		r := httptest.NewRequest("POST", "/api/v1/agent/metadata-review/accept?library_id="+library, bytes.NewReader(raw))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result struct{ Status string }
		want, count := "conflict", 0
		if library == "" {
			want, count = "applied", 2
		}
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &result) != nil || result.Status != want {
			t.Fatalf("library=%q: %d %s", library, w.Code, w.Body)
		}
		var changed int
		if err := s.db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE metadata->>'label'='New label'`).Scan(&changed); err != nil || changed != count {
			t.Fatalf("library=%q: changed %d tracks: %v", library, changed, err)
		}
	}
}
