package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestLyricDraftApprovalApplyAndRevert(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("isolated PostgreSQL required")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, serverSettingsSchema, musicSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema, agentCoverDraftSchema, pluginLyricsSchema, lyricScanSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	id, _ := agentID()
	owner, library, track := id+"owner", id+"library", id+"track"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, owner)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1`, library)
	dir := t.TempDir()
	if err = os.WriteFile(filepath.Join(dir, "song.flac"), []byte("synthetic"), 0600); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	for _, statement := range []struct {
		query string
		args  []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner')`, []any{owner}},
		{`INSERT INTO sessions VALUES($1,$2,now()+interval '1 day')`, []any{tokenHash(id + "session"), owner}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Synthetic')`, []any{library}},
		{`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager')`, []any{owner, library}},
		{`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics) VALUES($1,$2,'song.flac',9,1,'s','song','{"status":"available","title":"Synthetic","format":"flac","duration_ms":1000}','{"kind":"plain","lines":[{"text":"before"}]}')`, []any{track, library}},
		{`INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids,status) VALUES($1,$2,$3,'{}','succeeded')`, []any{id + "job", track, owner}},
	} {
		if _, err = db.Exec(ctx, statement.query, statement.args...); err != nil {
			t.Fatal(err)
		}
	}
	record, err := findTrack(ctx, db, []any{owner, "owner", ""}, track)
	if err != nil {
		t.Fatal(err)
	}
	fileVersion := pluginTrackVersion(track, record)
	_, err = db.Exec(ctx, `INSERT INTO plugin_lyric_candidates(id,track_id,job_id,data,normalized) VALUES($1,$2,$3,jsonb_build_object('file_version',$4::text,'lyrics_version',1),'{"kind":"plain","format":"plain","lines":[{"text":"after"}]}')`, id+"candidate", track, id+"job", fileVersion)
	if err != nil {
		t.Fatal(err)
	}
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerAgentDrafts(mux)
	s.registerAgentMCP(mux)
	call := func(method, path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: id + "session"})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	body := fmt.Sprintf(`{"kind":"lyrics","title":"Synthetic","payload":{"candidate_id":%q,"version":1,"file_version":%q,"offset_ms":0}}`, id+"candidate", fileVersion)
	w := call("POST", "/api/v1/agent/drafts", body)
	if w.Code != 200 {
		t.Fatalf("create: %d %s", w.Code, w.Body.String())
	}
	var draft struct{ ID, Kind string }
	if err = json.Unmarshal(w.Body.Bytes(), &draft); err != nil || draft.Kind != "lyrics" {
		t.Fatalf("draft: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/apply", `{"version":1,"idempotency_key":"lyrics-123"}`)
	if w.Code != 409 {
		t.Fatalf("unapproved: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/approve", `{"version":1}`)
	if w.Code != 200 {
		t.Fatalf("approve: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/apply", `{"version":1,"idempotency_key":"lyrics-123"}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) || !strings.Contains(w.Body.String(), `"mcp_revertible":true`) {
		t.Fatalf("apply: %d %s", w.Code, w.Body.String())
	}
	var lyrics []byte
	if err = db.QueryRow(ctx, `SELECT lyrics FROM tracks WHERE id=$1`, track).Scan(&lyrics); err != nil || !strings.Contains(string(lyrics), "after") {
		t.Fatalf("applied lyrics: %s %v", lyrics, err)
	}
	info, err := os.Stat(filepath.Join(dir, "song.flac"))
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(dir, "song.flac"), []byte("changed synthetic audio"), 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/revert", `{"version":1}`)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "lyrics_file_changed") {
		t.Fatalf("changed file: %d %s", w.Code, w.Body.String())
	}
	if err = os.WriteFile(filepath.Join(dir, "song.flac"), []byte("synthetic"), 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.Chtimes(filepath.Join(dir, "song.flac"), info.ModTime(), info.ModTime()); err != nil {
		t.Fatal(err)
	}
	credential := "ws_" + id
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES($1,$2,'lyrics',$3,now()+interval '1 day',ARRAY['drafts:apply'])`, id, owner, tokenHash(credential)); err != nil {
		t.Fatal(err)
	}
	undo := func(draftID string) *httptest.ResponseRecorder {
		request := httptest.NewRequest("POST", "/mcp", strings.NewReader(fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"revert_draft","arguments":{"draft_id":%q,"version":1}}}`, draftID)))
		request.Header.Set("Authorization", "Bearer "+credential)
		response := httptest.NewRecorder()
		mux.ServeHTTP(response, request)
		return response
	}
	if _, err = db.Exec(ctx, `UPDATE go_agent_drafts SET updated_at=now()-interval '8 days' WHERE id=$1`, draft.ID); err != nil {
		t.Fatal(err)
	}
	if w = undo(draft.ID); !strings.Contains(w.Body.String(), "draft_revert_window_expired") {
		t.Fatal(w.Body.String())
	}
	if _, err = db.Exec(ctx, `UPDATE go_agent_drafts SET updated_at=now() WHERE id=$1`, draft.ID); err != nil {
		t.Fatal(err)
	}
	w = undo(draft.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"reverted"`) {
		t.Fatalf("revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT lyrics FROM tracks WHERE id=$1`, track).Scan(&lyrics); err != nil || !strings.Contains(string(lyrics), "before") {
		t.Fatalf("restored lyrics: %s %v", lyrics, err)
	}
	second := id + "second"
	if err = os.WriteFile(filepath.Join(dir, "second.flac"), []byte("synthetic two"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics) VALUES($1,$2,'second.flac',13,1,'z','second','{"status":"available","title":"Second","format":"flac","duration_ms":1000}','{"kind":"plain","lines":[{"text":"second before"}]}')`, second, library); err != nil {
		t.Fatal(err)
	}
	secondRecord, err := findTrack(ctx, db, []any{owner, "owner", ""}, second)
	if err != nil {
		t.Fatal(err)
	}
	secondFile := pluginTrackVersion(second, secondRecord)
	for _, item := range []struct {
		track, job, candidate, file string
		version                     int
	}{{track, id + "job-three", id + "cand-three", fileVersion, 3}, {second, id + "job-two", id + "cand-two", secondFile, 1}} {
		if _, err = db.Exec(ctx, `INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids,status) VALUES($1,$2,$3,'{}','succeeded')`, item.job, item.track, owner); err != nil {
			t.Fatal(err)
		}
		if _, err = db.Exec(ctx, `INSERT INTO plugin_lyric_candidates(id,track_id,job_id,data,normalized) VALUES($1,$2,$3,jsonb_build_object('file_version',$4::text,'lyrics_version',$5::int),'{"kind":"plain","format":"plain","lines":[{"text":"batch after"}]}')`, item.candidate, item.track, item.job, item.file, item.version); err != nil {
			t.Fatal(err)
		}
	}
	if _, err = db.Exec(ctx, `INSERT INTO go_lyric_batches(id,library_id,user_id,options,status,total) VALUES($1,$2,$3,'{}','succeeded',2)`, id+"scan", library, owner); err != nil {
		t.Fatal(err)
	}
	for position, item := range []struct {
		track, candidate, file string
		version                int
	}{{track, id + "cand-three", fileVersion, 3}, {second, id + "cand-two", secondFile, 1}} {
		if _, err = db.Exec(ctx, `INSERT INTO go_lyric_items(id,batch_id,track_id,title,position,status,candidate_id,baseline) VALUES($1,$2,$3,'Synthetic',$4,'ready',$5,jsonb_build_object('version',$6::int,'file_version',$7::text))`, fmt.Sprintf("%sitem%d", id, position), id+"scan", item.track, position, item.candidate, item.version, item.file); err != nil {
			t.Fatal(err)
		}
	}
	batchBody := fmt.Sprintf(`{"kind":"lyrics_batch","title":"Batch","payload":{"scan_id":%q,"items":[{"item_id":%q,"candidate_id":%q},{"item_id":%q,"candidate_id":%q}]}}`, id+"scan", id+"item0", id+"cand-three", id+"item1", id+"cand-two")
	w = call("POST", "/api/v1/agent/drafts", batchBody)
	if w.Code != 200 {
		t.Fatalf("batch create: %d %s", w.Code, w.Body.String())
	}
	var batch struct {
		ID      string `json:"id"`
		Preview string `json:"preview_digest"`
	}
	if json.Unmarshal(w.Body.Bytes(), &batch) != nil || batch.Preview == "" {
		t.Fatalf("batch preview: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+batch.ID+"/accept", `{"version":1,"idempotency_key":"batch-123"}`)
	if w.Code != 409 {
		t.Fatalf("batch preview required: %d %s", w.Code, w.Body.String())
	}
	accept := fmt.Sprintf(`{"version":1,"idempotency_key":"batch-123","preview_digest":%q}`, batch.Preview)
	if _, err = db.Exec(ctx, `UPDATE tracks SET lyrics_version=lyrics_version+1 WHERE id=$1`, second); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+batch.ID+"/accept", accept)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "lyrics_version_conflict") {
		t.Fatalf("stale batch: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT lyrics FROM tracks WHERE id=$1`, track).Scan(&lyrics); err != nil || !strings.Contains(string(lyrics), "before") {
		t.Fatalf("partial lyrics batch: %s %v", lyrics, err)
	}
	if _, err = db.Exec(ctx, `UPDATE tracks SET lyrics_version=lyrics_version-1 WHERE id=$1`, second); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+batch.ID+"/accept", accept)
	if w.Code != 200 {
		t.Fatalf("batch apply: %d %s", w.Code, w.Body.String())
	}
	var count int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE id=ANY($1::text[]) AND lyrics::text LIKE '%batch after%'`, []string{track, second}).Scan(&count); err != nil || count != 2 {
		t.Fatalf("batch applied: %d %v", count, err)
	}
	if w = undo(batch.ID); !strings.Contains(w.Body.String(), "draft_not_found") {
		t.Fatal(w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+batch.ID+"/revert", `{"version":1}`)
	if w.Code != 200 {
		t.Fatalf("batch revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT count(*) FROM go_lyric_items WHERE batch_id=$1 AND status='restored'`, id+"scan").Scan(&count); err != nil || count != 2 {
		t.Fatalf("batch restore: %d %v", count, err)
	}

}
