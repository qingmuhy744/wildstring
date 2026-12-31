package main

import (
	"bytes"
	"encoding/json"
	"image/jpeg"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
)

func TestAgentUploadedCovers(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	seed := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	seed(`
 INSERT INTO users(id,username,password_hash,profile) VALUES ('actor','actor','x','user'),('other','other','x','user');
 INSERT INTO sessions(token_hash,user_id,expires_at) VALUES ($1,'actor',now()+interval '1 day'),($2,'other',now()+interval '1 day');
 INSERT INTO go_agent_credentials(id,user_id,name,token_hash,scopes,expires_at) VALUES
 ('token','actor','synthetic',$3,'{media:upload,drafts:write,drafts:apply}',now()+interval '1 day'),
 ('limited','actor','synthetic',$4,'{drafts:write}',now()+interval '1 day');
 INSERT INTO libraries(id,name) VALUES ('m','Music'),('other','Other'),('view','Read only');
 INSERT INTO user_library_access(user_id,library_id,role) VALUES ('actor','m','editor'),('other','m','editor'),('actor','view','viewer');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 SELECT t,l,t||'.mp3',1,1,t,t,'{"title":"Title","album":"Album","album_id":"a","status":"available","format":"mp3","has_cover":false,"duration_ms":120000}'::jsonb
 FROM (VALUES ('t1','m'),('t2','m'),('hidden','other'),('readonly','view')) ids(t,l);
 INSERT INTO book_libraries(id,name) VALUES ('b','Books');
 INSERT INTO book_library_grants(user_id,library_id,role) VALUES ('actor','b','editor'),('other','b','viewer');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES ('book','b','Book','[]','','','[]',0);
 INSERT INTO podcast_shows(id,title,metadata) VALUES ('show','Show','{}');
 INSERT INTO podcast_libraries(id,name) VALUES ('second','Second');
 INSERT INTO podcast_library_members(library_id,user_id,role) VALUES ('family','actor','editor'),('second','other','editor');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES ('family','show'),('second','show');
 `, tokenHash("actor"), tokenHash("other"), tokenHash("ws_actor"), tokenHash("ws_limited"))
	app := s.handler(t.TempDir())
	check := func(query string, args ...any) {
		t.Helper()
		var ok bool
		if err := s.db.QueryRow(ctx, query, args...).Scan(&ok); err != nil || !ok {
			t.Fatalf("failed assertion %s: %v", query, err)
		}
	}
	request := func(actor, path string, body any, status int) []byte {
		t.Helper()
		method, mime := "POST", "application/json"
		var buf bytes.Buffer
		switch input := body.(type) {
		case nil:
			method = "GET"
		case []byte:
			form := multipart.NewWriter(&buf)
			file, err := form.CreateFormFile("file", "cover.jpg")
			if err != nil {
				t.Fatal(err)
			}
			if _, err = file.Write(input); err != nil {
				t.Fatal(err)
			}
			if err = form.Close(); err != nil {
				t.Fatal(err)
			}
			mime = form.FormDataContentType()
		default:
			if err := json.NewEncoder(&buf).Encode(input); err != nil {
				t.Fatal(err)
			}
		}
		r := httptest.NewRequest(method, path, &buf)
		r.Header.Set("Content-Type", mime)
		if strings.HasPrefix(actor, "ws_") {
			r.Header.Set("Authorization", "Bearer "+actor)
		} else {
			r.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
			r.Header.Set("X-Wildstring-Client", "web")
		}
		w := httptest.NewRecorder()
		app.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s want %d, got %d: %.500s", path, status, w.Code, w.Body.String())
		}
		if strings.HasPrefix(w.Header().Get("Content-Type"), "application/json") {
			for _, forbidden := range []string{"storage_path", "image_path", "revert_values", "provider-covers/", "agent-uploads/"} {
				if bytes.Contains(w.Body.Bytes(), []byte(forbidden)) {
					t.Fatalf("%s leaked %s", path, forbidden)
				}
			}
		}
		return w.Body.Bytes()
	}
	doc := func(body []byte) object {
		t.Helper()
		var result object
		if err := json.Unmarshal(body, &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	const upload = "/api/v1/agent/uploads/cover"
	const tools = "/api/v1/agent/tools/"
	const drafts = "/api/v1/agent/drafts/"
	picture := makeTestJPEG(t, 52, 36)
	picture = append(append(append([]byte{}, picture[:2]...), []byte("\xff\xe1\x00\x0dExif\x00\x00test!")...), picture[2:]...)
	request("ws_limited", upload, picture, 403)
	request("actor", upload, []byte("not an image"), 422)
	request("actor", upload, make([]byte, (8<<20)+1), 413)
	huge := bytes.Clone(picture)
	offset := bytes.Index(huge, []byte{0xff, 0xc0})
	copy(huge[offset+5:], []byte{0x20, 0, 0x20, 0})
	request("actor", upload, huge, 422)
	asset := doc(request("ws_actor", upload, picture, 201))
	id, sha := remoteText(asset["asset_id"]), remoteText(asset["sha256"])
	if len(asset) != 7 || id == "" || len(sha) != 64 || asset["width"] != float64(52) || asset["height"] != float64(36) || asset["mime_type"] != "image/jpeg" || asset["expires_at"] == nil {
		t.Fatal(asset)
	}
	check(`SELECT expires_at-created_at=interval '24 hours' AND kind='cover' AND sha256=$2 FROM go_agent_upload_assets WHERE id=$1`, id, sha)
	create := func(p object) object {
		return object{"kind": "cover", "title": "Artwork", "payload": p}
	}
	track := create(object{"track_id": "t1", "upload_asset_id": id})
	request("other", tools+"create_draft", track, 404)
	request("ws_limited", tools+"create_draft", track, 403)
	for _, tc := range []struct {
		p      object
		status int
	}{
		{object{"track_id": "hidden"}, 404}, {object{"track_id": "readonly"}, 403}, {object{"track_id": "t1", "library_id": "other"}, 404},
		{object{"track_id": "t1", "album_id": "a"}, 422}, {object{"track_id": "t1", "source_track_id": "t2"}, 422},
		{object{"track_id": "t1", "suggestion_id": "suggestion"}, 422}, {object{"track_id": "t1", "metadata_version": 99}, 409},
		{object{"track_id": "t1", "metadata_version": 0}, 422},
		{object{"book_id": "book", "library_id": "m"}, 404}, {object{"podcast_id": "show", "library_id": "second"}, 404},
	} {
		tc.p["upload_asset_id"] = id
		request("ws_actor", tools+"create_draft", create(tc.p), tc.status)
	}
	draft := remoteObject(doc(request("ws_actor", tools+"create_draft", track, 200))["result"])
	if draft["status"] != "pending" || draft["track_count"] != float64(1) || draft["payload"] != nil {
		t.Fatal(draft)
	}
	draftID := remoteText(draft["id"])
	detail := doc(request("actor", drafts+draftID, nil, 200))
	payload := remoteObject(detail["payload"])
	if payload["upload_asset_id"] != id || payload["image_sha256"] != sha || payload["suggestion_id"] != nil || payload["source_track_id"] != nil || len(remoteItems(payload["targets"])) != 1 {
		t.Fatal(payload)
	}
	preview := request("actor", drafts+draftID+"/cover-preview", nil, 200)
	if _, err := jpeg.Decode(bytes.NewReader(preview)); err != nil || tokenHash(string(preview)) != sha || bytes.Contains(preview, []byte("Exif")) || asset["size_bytes"] != float64(len(preview)) {
		t.Fatalf("bad sanitized preview %v", err)
	}
	apply := object{"draft_id": draftID, "version": 1, "idempotency_key": "apply-01", "preview_digest": draft["preview_digest"]}
	request("ws_actor", tools+"apply_draft", apply, 409)
	check(`SELECT cover_path IS NULL FROM tracks WHERE id='t1'`)
	request("actor", drafts+draftID+"/approve", object{"version": 1, "preview_digest": "wrong"}, 409)
	request("actor", drafts+draftID+"/approve", object{"version": 1, "preview_digest": draft["preview_digest"]}, 200)
	seed(`UPDATE user_library_access SET role='viewer' WHERE user_id='actor' AND library_id='m'`)
	request("ws_actor", tools+"apply_draft", apply, 403)
	seed(`UPDATE user_library_access SET role='editor' WHERE user_id='actor' AND library_id='m'`)
	for i := 0; i < 2; i++ {
		result := remoteObject(doc(request("ws_actor", tools+"apply_draft", apply, 200))["result"])
		if result["status"] != "applied" || result["mcp_revertible"] != true {
			t.Fatal(result)
		}
	}
	check(`SELECT t.cover_path IS NOT NULL AND m.version=2 FROM tracks t JOIN music_metadata m ON t.id=m.track_id WHERE t.id='t1'`)
	coverID := func(track string) string {
		t.Helper()
		return remoteText(doc(request("actor", "/api/v1/tracks/"+track, nil, 200))["cover_id"])
	}
	single := coverID("t1")
	if single == "" || coverID("t2") != "" {
		t.Fatal("a single-track override must not change its album peers")
	}
	request("actor", "/api/v1/covers/"+single, nil, 200)
	revert := func(d object) {
		t.Helper()
		result := remoteObject(doc(request("ws_actor", tools+"revert_draft", object{"draft_id": d["id"], "version": 1}, 200))["result"])
		if result["status"] != "reverted" || result["mcp_revertible"] != false {
			t.Fatal(result)
		}
		check(`SELECT count(*) FILTER(WHERE action='apply')=count(*) FILTER(WHERE action='revert') AND count(*)>=2 FROM go_agent_draft_audit WHERE draft_id=$1`, d["id"])
	}
	revert(draft)
	check(`SELECT t.cover_path IS NULL AND m.version=3 FROM tracks t JOIN music_metadata m ON t.id=m.track_id WHERE t.id='t1'`)
	request("actor", "/api/v1/covers/"+single, nil, 404)
	request("actor", drafts+draftID+"/accept", object{"version": 2, "preview_digest": draft["preview_digest"], "idempotency_key": "apply-02"}, 409)
	album := create(object{"upload_asset_id": id, "album_id": "a", "library_id": "m"})
	album["summary"] = false
	frozen := remoteObject(doc(request("ws_actor", tools+"create_draft", album, 200))["result"])
	before := remoteObject(frozen["before"])
	if before["track_id"] != "t1" || before["title"] != "Album" || len(remoteItems(before["items"])) != 2 {
		t.Fatal(before)
	}
	seed(`UPDATE tracks SET metadata=metadata||'{"album_id":"another"}' WHERE id='t2'`)
	request("actor", drafts+remoteText(frozen["id"])+"/accept", object{"version": 1, "preview_digest": frozen["preview_digest"], "idempotency_key": "album-membership"}, 409)
	seed(`UPDATE tracks SET metadata=metadata||'{"album_id":"a"}' WHERE id='t2'`)
	const book = "/api/v1/books/book/cover"
	const show = "/api/v1/podcasts/show/cover"
	request("other", book, picture, 403)
	bookDraft := doc(request("ws_actor", book, object{"upload_asset_id": id}, 200))
	if bookDraft["status"] != "pending" {
		t.Fatal(bookDraft)
	}
	check(`SELECT cover_path IS NULL FROM books WHERE id='book'`)
	seed("UPDATE books SET metadata_version=metadata_version+1")
	request("actor", drafts+remoteText(bookDraft["id"])+"/accept", object{"version": 1, "preview_digest": bookDraft["preview_digest"], "idempotency_key": "book-change"}, 409)
	seed(`INSERT INTO go_agent_application_policies(user_id,mode,kinds,version) VALUES ('actor','automatic','{cover}',1)`)
	seed(`UPDATE go_agent_credentials SET scopes='{media:upload,drafts:write}' WHERE id='token'`)
	if pending := doc(request("ws_actor", book, picture, 200)); pending["status"] != "pending" {
		t.Fatal("auto-apply bypassed drafts:apply")
	}
	seed(`UPDATE go_agent_credentials SET scopes='{media:upload,drafts:write,drafts:apply}' WHERE id='token'`)
	for _, tc := range []struct {
		key, value, library string
		check, url          string
	}{
		{"album_id", "a", "m", `SELECT count(*)=2 FROM tracks WHERE library_id='m' AND cover_path IS NOT NULL`, ""},
		{"book_id", "book", "b", `SELECT cover_path IS NOT NULL FROM books WHERE id='book'`, book},
		{"podcast_id", "show", "family", `SELECT cover_path IS NOT NULL FROM podcast_library_shows WHERE library_id='family'`, show},
	} {
		args := create(object{tc.key: tc.value, "library_id": tc.library, "upload_asset_id": id})
		args["summary"] = false
		result := remoteObject(doc(request("ws_actor", tools+"create_draft", args, 200))["result"])
		if result["status"] != "applied" || remoteObject(result["result"])["application_mode"] != "automatic" {
			t.Fatal(result)
		}
		check(tc.check)
		if tc.key == "album_id" {
			if shared := coverID("t1"); shared == "" || shared == single || shared != coverID("t2") {
				t.Fatal("applying the album cover must publish a new, shared resource")
			}
		}
		if tc.url != "" && !bytes.Equal(request("actor", tc.url, nil, 200), preview) {
			t.Fatal("wrong cover bytes")
		}
		if tc.url == show {
			request("other", show, nil, 404)
		}
		revert(result)
		check(strings.Replace(tc.check, "IS NOT NULL", "IS NULL", 1))
	}
	// A previous custom cover must survive a second upload, GC and undo.
	original := makeTestJPEG(t, 22, 18)
	for _, url := range []string{book, show} {
		request("actor", url, original, 200)
		previous := request("actor", url, nil, 200)
		fromMultipart := doc(request("ws_actor", url, picture, 200))
		if fromMultipart["status"] != "applied" || bytes.Equal(previous, request("actor", url, nil, 200)) {
			t.Fatal(fromMultipart)
		}
		if err := s.pruneProviderCovers(ctx, time.Now().Add(48*time.Hour)); err != nil {
			t.Fatal(err)
		}
		if url == book {
			var priorPath string
			if err := s.db.QueryRow(ctx, `SELECT revert_values#>>'{targets,0,cover_path}' FROM go_agent_cover_drafts WHERE id=$1`, fromMultipart["id"]).Scan(&priorPath); err != nil {
				t.Fatal(err)
			}
			s.removeUnusedBookCover(httptest.NewRequest("GET", url, nil), "b", priorPath)
		}
		revert(fromMultipart)
		if !bytes.Equal(previous, request("actor", url, nil, 200)) {
			t.Fatal("did not restore previous cover")
		}
	}
	seed(`INSERT INTO podcast_library_members(library_id,user_id,role) VALUES ('second','actor','editor')`)
	request("ws_actor", show, object{"upload_asset_id": id}, 422)
	request("ws_actor", show, object{"upload_asset_id": id, "library_id": "unavailable"}, 404)
	seed(`UPDATE go_agent_application_policies SET mode='manual'`)
	showDraft := doc(request("ws_actor", show, object{"upload_asset_id": id, "library_id": "family"}, 200))
	seed(`DELETE FROM podcast_library_members WHERE library_id='family' AND user_id='actor'`)
	request("actor", drafts+remoteText(showDraft["id"]), nil, 404)
	if notifications := request("actor", "/api/v1/agent/notifications", nil, 200); bytes.Contains(notifications, []byte(remoteText(showDraft["id"]))) {
		t.Fatal("notification exposed inaccessible draft")
	}
	request("actor", drafts+remoteText(showDraft["id"])+"/accept", object{"version": 1, "preview_digest": showDraft["preview_digest"], "idempotency_key": "lost-access"}, 404)
	seed(`UPDATE book_library_grants SET role='viewer' WHERE user_id='actor'`)
	request("ws_actor", book, picture, 403)
	seed(`UPDATE book_library_grants SET role='editor' WHERE user_id='actor'`)
	// Being a music editor cannot authorize a book, and vice versa.
	seed(`DELETE FROM user_library_access WHERE user_id='actor'`)
	manualBook := doc(request("ws_actor", book, object{"upload_asset_id": id}, 200))
	acceptBook := object{"version": 1, "preview_digest": manualBook["preview_digest"], "idempotency_key": "book-approved"}
	request("actor", drafts+remoteText(manualBook["id"])+"/accept", acceptBook, 200)
	revert(manualBook)
	seed(`INSERT INTO user_library_access(user_id,library_id,role) VALUES ('actor','m','editor')`)
	// A pending draft must outlive its upload lease. GC skips recent staging files.
	pending := remoteObject(doc(request("ws_actor", tools+"create_draft", track, 200))["result"])
	seed(`UPDATE go_agent_upload_assets SET expires_at=now()-interval '1 hour' WHERE id=$1`, id)
	request("ws_actor", tools+"create_draft", track, 404)
	now := time.Now()
	for _, name := range []string{"abandoned", "active"} {
		path := coverUploadDir + "/.stage-" + name
		if err := s.media.WriteFile(path, []byte("temporary"), 0600); err != nil {
			t.Fatal(err)
		}
		if name == "abandoned" {
			if err := s.media.Chtimes(path, now.Add(-25*time.Hour), now.Add(-25*time.Hour)); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := s.pruneCoverUploads(ctx, now); err != nil {
		t.Fatal(err)
	}
	check("SELECT NOT EXISTS(SELECT FROM go_agent_upload_assets WHERE id=$1)", id)
	for _, path := range []string{coverUploadDir + "/.stage-abandoned", coverUploadDir + "/" + id + ".jpg"} {
		if _, err := s.media.Stat(path); !os.IsNotExist(err) {
			t.Fatalf("stale file %s %v", path, err)
		}
	}
	if _, err := s.media.Stat(coverUploadDir + "/.stage-active"); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(request("actor", drafts+remoteText(pending["id"])+"/cover-preview", nil, 200), preview) {
		t.Fatal("cleanup removed draft preview")
	}
	var snapshot string
	if err := s.db.QueryRow(ctx, "SELECT image_path FROM go_agent_cover_drafts WHERE id=$1", pending["id"]).Scan(&snapshot); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile(snapshot, original, 0600); err != nil {
		t.Fatal(err)
	}
	request("actor", drafts+remoteText(pending["id"])+"/accept", object{"version": 1, "preview_digest": pending["preview_digest"], "idempotency_key": "tampered-image"}, 409)
}
