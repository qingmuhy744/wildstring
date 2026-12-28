package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestPlaylistPatchApprovalAndRevert(t *testing.T) {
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
	for _, ddl := range []string{schema, serverSettingsSchema, musicSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema, agentCoverDraftSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	prefix, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	userID, visible, hidden := prefix+"listener", prefix+"visible", prefix+"hidden"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, userID)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1 OR id=$2`, visible, hidden)
	for _, statement := range []struct {
		sql  string
		args []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','user')`, []any{userID}},
		{`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 day')`, []any{tokenHash(prefix + "session"), userID}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Visible'),($2,'Hidden')`, []any{visible, hidden}},
		{`INSERT INTO user_library_access VALUES($1,$2)`, []any{userID, visible}},
		{`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES($1,$2,'1',1,1,'1','1','{"status":"available"}'),($3,$2,'2',1,1,'2','2','{"status":"available"}'),($4,$2,'3',1,1,'3','3','{"status":"available"}'),($5,$6,'hidden',1,1,'h','h','{"status":"available"}')`, []any{prefix + "1", visible, prefix + "2", prefix + "3", prefix + "hidden-track", hidden}},
		{`INSERT INTO playlists(id,user_id,name,kind) VALUES($1,$2,'Before','manual')`, []any{prefix + "playlist", userID}},
		{`INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES($1,$2,1),($1,$3,2),($1,$4,3)`, []any{prefix + "playlist", prefix + "1", prefix + "hidden-track", prefix + "2"}},
		{`WITH missing AS (INSERT INTO user_track_state(user_id,snapshot) VALUES($1,'{"title":"Lost"}') RETURNING entry_id)
			INSERT INTO playlist_tracks(playlist_id,missing_id,position) SELECT $2,entry_id,4 FROM missing`, []any{userID, prefix + "playlist"}},
	} {
		if _, err = db.Exec(ctx, statement.sql, statement.args...); err != nil {
			t.Fatal(err)
		}
	}
	s := &server{db: db}
	mux := http.NewServeMux()
	s.registerAgentDrafts(mux)
	call := func(method, path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: prefix + "session"})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	create := func(payload object) string {
		t.Helper()
		raw, _ := json.Marshal(object{"kind": "playlist", "title": "Test", "payload": payload})
		w := call("POST", "/api/v1/agent/drafts", string(raw))
		if w.Code != 200 || strings.Contains(w.Body.String(), prefix+"hidden-track") {
			t.Fatalf("create: %d %s", w.Code, w.Body.String())
		}
		var doc struct {
			ID string `json:"id"`
		}
		if err = json.Unmarshal(w.Body.Bytes(), &doc); err != nil {
			t.Fatal(err)
		}
		return doc.ID
	}
	base := "/api/v1/agent/drafts/"
	draft := create(object{"operation": "patch", "playlist_id": prefix + "playlist", "playlist_version": 1, "name": "After", "add_track_ids": []string{prefix + "3"}, "remove_track_ids": []string{prefix + "1"}})
	w := call("POST", base+draft+"/apply", `{"version":1,"idempotency_key":"patch-key-1"}`)
	if w.Code != 409 {
		t.Fatalf("unapproved apply: %d", w.Code)
	}
	w = call("POST", base+draft+"/approve", `{"version":1}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"approved"`) {
		t.Fatalf("approve: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", base+draft+"/apply", `{"version":1,"idempotency_key":"patch-key-1"}`)
	if w.Code != 200 || strings.Contains(w.Body.String(), "revert_values") || strings.Contains(w.Body.String(), prefix+"hidden-track") {
		t.Fatalf("apply: %d %s", w.Code, w.Body.String())
	}
	var ids []string
	var version int
	if err = db.QueryRow(ctx, `SELECT version,(SELECT array_agg(coalesce(track_id,'lost') ORDER BY position) FROM playlist_tracks WHERE playlist_id=$1) FROM playlists WHERE id=$1`, prefix+"playlist").Scan(&version, &ids); err != nil || version != 2 || strings.Join(ids, ",") != strings.Join([]string{prefix + "hidden-track", prefix + "2", "lost", prefix + "3"}, ",") {
		t.Fatalf("patch: %d %v %v", version, ids, err)
	}
	w = call("POST", base+draft+"/revert", `{"version":1}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"reverted"`) {
		t.Fatalf("revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT version,(SELECT array_agg(coalesce(track_id,'lost') ORDER BY position) FROM playlist_tracks WHERE playlist_id=$1) FROM playlists WHERE id=$1`, prefix+"playlist").Scan(&version, &ids); err != nil || version != 3 || strings.Join(ids, ",") != strings.Join([]string{prefix + "1", prefix + "hidden-track", prefix + "2", "lost"}, ",") {
		t.Fatalf("restored: %d %v %v", version, ids, err)
	}
	w = call("POST", base+draft+"/revert", `{"version":1}`)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "draft_already_reverted") {
		t.Fatalf("repeat revert: %d %s", w.Code, w.Body.String())
	}
	conflict := create(object{"operation": "patch", "playlist_id": prefix + "playlist", "playlist_version": 3, "add_track_ids": []string{prefix + "3"}})
	w = call("POST", base+conflict+"/accept", `{"version":1,"idempotency_key":"patch-key-2"}`)
	if w.Code != 200 {
		t.Fatalf("conflict setup: %d %s", w.Code, w.Body.String())
	}
	if _, err = db.Exec(ctx, `UPDATE playlists SET version=version+1 WHERE id=$1`, prefix+"playlist"); err != nil {
		t.Fatal(err)
	}
	w = call("POST", base+conflict+"/revert", `{"version":1}`)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "draft_revert_conflict") {
		t.Fatalf("revert conflict: %d %s", w.Code, w.Body.String())
	}
	first := create(object{"name": "New", "track_ids": []string{prefix + "1"}})
	w = call("POST", base+first+"/accept", `{"version":1,"idempotency_key":"create-key-1"}`)
	if w.Code != 200 {
		t.Fatalf("create apply: %d %s", w.Code, w.Body.String())
	}
	var applied struct {
		Result struct {
			PlaylistID string `json:"playlist_id"`
		} `json:"result"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &applied); err != nil {
		t.Fatal(err)
	}
	second := create(object{"operation": "patch", "playlist_id": applied.Result.PlaylistID, "playlist_version": 1, "add_track_ids": []string{prefix + "2"}})
	w = call("POST", base+second+"/accept", `{"version":1,"idempotency_key":"create-key-2"}`)
	if w.Code != 200 {
		t.Fatalf("second apply: %d %s", w.Code, w.Body.String())
	}
	batch := fmt.Sprintf(`{"draft_ids":[%q,%q]}`, first, second)
	w = call("POST", base+"revert-batch", batch)
	if w.Code != 200 {
		t.Fatalf("batch revert: %d %s", w.Code, w.Body.String())
	}
	var exists bool
	if err = db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM playlists WHERE id=$1)`, applied.Result.PlaylistID).Scan(&exists); err != nil || exists {
		t.Fatalf("batch did not undo create: %v %v", exists, err)
	}
}
