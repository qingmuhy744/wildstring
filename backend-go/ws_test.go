package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWSRemoteAndOutputBoundaries(t *testing.T) {
	const key = "ws_synthetic_test_credential"
	for _, raw := range []string{"http://outside.test", "https://name:password@host/", "file:///tmp", "https://host/?query=1", "https://host/mcp#value"} {
		if _, err := wsURL(raw, false); err == nil {
			t.Errorf("accepted invalid target: %s", raw)
		}
	}
	for _, raw := range []string{"http://[::1]:9876", "http://localhost", "http://127.0.0.2", "https://outside.test"} {
		if got, err := wsURL(raw+"/service/mcp/", false); err != nil || got != raw+"/service/api/v1" {
			t.Error("valid server or prefix rejected", raw, got, err)
		}
	}
	if _, err := wsURL("http://outside.test", true); err != nil {
		t.Fatal(err)
	}
	calls := 0
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if r.Header.Get("Authorization") != "Bearer "+key {
			t.Error("credential missing")
		}
		switch calls {
		case 1:
			http.Redirect(w, r, "/unsafe", 307)
		case 2:
			fmt.Fprintf(w, `{"detail":%q}`, key)
		case 3:
			w.Write(bytes.Repeat([]byte{'a'}, (1<<20)+1))
		default:
			t.Error("unexpected request")
		}
	}))
	defer remote.Close()
	path := filepath.Join(t.TempDir(), "test.jpg")
	if err := os.WriteFile(path, []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	for i := range 3 {
		var output bytes.Buffer
		err := runWS([]string{"--token", key, "--server", remote.URL, "cover", "preview", "--book", "id", "--out", path}, &output, &output)
		if err == nil || strings.Contains(output.String()+err.Error(), key) || calls != i+1 {
			t.Fatalf("unbounded response, redirect or secret leak at %d", i)
		}
	}
	if data, err := os.ReadFile(path); err != nil || string(data) != "keep" {
		t.Error("invalid preview replaced output")
	}
}

func TestWSMediaWithRealMCP(t *testing.T) {
	s, _ := readerTestServer(t)
	ctx := t.Context()
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO libraries(id,name) VALUES('w','Write'),('r','Read'),('h','Hidden');
 INSERT INTO user_library_access(library_id,user_id,role) VALUES('w','listener','manager'),('r','listener','viewer');
 INSERT INTO book_libraries(id,name) VALUES('b','Books'),('no','View only');
 INSERT INTO book_library_grants(library_id,user_id,role) VALUES('b','listener','editor'),('no','listener','viewer');
 INSERT INTO tracks(id,library_id,relative_path,cover_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 SELECT 'song-'||id,id,'test.mp3','art.png',1,1,'test','test','{"title":"Title","status":"available","album_id":"sample"}' FROM libraries;`)
	const token = "ws_credential_for_isolated_upload_test"
	exec(`INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes) VALUES('upload','listener','Test',$1,now()+interval '1 hour',ARRAY['media:upload','drafts:write']),('read','listener','Read',$2,now()+interval '1 hour',ARRAY['library:read'])`, tokenHash(token), tokenHash("ws_read"))
	server := httptest.NewServer(s.handler(t.TempDir()))
	defer server.Close()
	for _, k := range []string{"WILDSTRING_URL", "WILDSTRING_TOKEN"} {
		t.Setenv(k, "")
	}
	t.Setenv("WILDSTRING_MCP_TOKEN", token)
	t.Setenv("WILDSTRING_MCP_URL", server.URL+"/mcp")
	check := func(method, path, credential string, status int) {
		t.Helper()
		req := httptest.NewRequest(method, "/api/v1"+path, nil)
		req.Header.Set("Authorization", "Bearer "+credential)
		w := httptest.NewRecorder()
		server.Config.Handler.ServeHTTP(w, req)
		if w.Code != status {
			t.Errorf("%s %s: got %d want %d", method, path, w.Code, status)
		}
	}
	for _, path := range []string{"/agent/credentials", "/agent/application-policy", "/agent/model-roles", "/agent/connections"} {
		check("GET", path, token, 401)
	}
	for _, path := range []string{"/agent/uploads/cover", "/manage/library/upload?library_id=w", "/books", "/books/abc/ebook", "/books/abc/cover"} {
		check("POST", path, "ws_read", 403)
	}
	check("GET", "/tracks/song-h/cover", token, 404)
	check("GET", "/tracks/song-r/cover", token, 403)
	check("GET", "/tracks/song-w/cover?library_id=r", token, 404)
	check("POST", "/manage/library/upload?library_id=r", token, 403)
	check("POST", "/manage/library/upload?library_id=h", token, 404)
	run := func(args ...string) object {
		t.Helper()
		var out bytes.Buffer
		if err := runWS(append([]string{"--json"}, args...), &out, io.Discard); err != nil {
			t.Fatal(args, err, out.String())
		}
		var doc object
		if json.Unmarshal(out.Bytes(), &doc) != nil || strings.Contains(out.String(), token) || strings.Contains(out.String(), s.media.Name()) {
			t.Fatal("malformed or unsafe CLI output")
		}
		return doc
	}
	if doc := run("auth", "status"); doc["user"].(map[string]any)["username"] != "listener" || len(doc["scopes"].([]any)) != 2 {
		t.Fatal("invalid credential introspection")
	}
	cover := "../tests/fixtures/audio/cover.png"
	data, err := os.ReadFile(cover)
	if err != nil {
		t.Fatal(err)
	}
	if err = s.media.WriteFile("art.png", data, 0600); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	out := filepath.Join(dir, "thumb.jpg")
	run("cover", "preview", "--track", "song-w", "--out", out)
	if b, err := os.ReadFile(out); err != nil || !validCachedThumbnail(b, 320) {
		t.Fatal("missing bounded preview", err)
	}
	book := filepath.Join(dir, "sample.epub")
	if err = os.WriteFile(book, syntheticEPUB(t, nil), 0600); err != nil {
		t.Fatal(err)
	}
	if err = runWS([]string{"upload", "book", book, "--library", "no"}, io.Discard, io.Discard); err == nil || !strings.Contains(err.Error(), "403") {
		t.Fatal("book upload via viewer role", err)
	}
	result := run("upload", "book", book, "--library", "b")
	id := result["id"].(string)
	exec(`UPDATE books SET cover_path='art.png' WHERE id=$1`, id)
	run("cover", "preview", "--book", id, "--out", out)
	check("POST", "/books/"+id+"/ebook", "ws_read", 403)
	for _, target := range [][]string{{"--track", "song-w"}, {"--album", "sample", "--library", "w"}, {"--book", id}} {
		draft := run(append([]string{"cover", "set", "--file", cover}, target...)...)
		if draft["status"] != "pending" || draft["preview_digest"] == nil {
			t.Fatal("wrong manual proposal", draft)
		}
	}
	asset := run("upload", "cover", cover)
	if len(asset) != 7 || asset["asset_id"] == nil {
		t.Fatal("unexpected staging response", asset)
	}
	// Both transports must reject a mixed source, then accept its corrected form.
	for _, stdio := range []bool{false, true} {
		payload := object{"track_id": "song-w", "upload_asset_id": asset["asset_id"], "suggestion_id": "bad"}
		rpc := func() string {
			t.Helper()
			data, _ := json.Marshal(object{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": object{"name": "create_draft", "arguments": object{"kind": "cover", "title": "Cover", "payload": payload}}})
			if stdio {
				var stdout strings.Builder
				if err := mcpStdio(bytes.NewReader(data), &stdout); err != nil {
					t.Fatal(err)
				}
				return stdout.String()
			}
			req := httptest.NewRequest("POST", "/mcp", bytes.NewReader(data))
			req.Header.Set("Authorization", "Bearer "+token)
			w := httptest.NewRecorder()
			server.Config.Handler.ServeHTTP(w, req)
			return w.Body.String()
		}
		if got := rpc(); !strings.Contains(got, `"issues":`) {
			t.Fatalf("missing recovery details: %s", got)
		}
		delete(payload, "suggestion_id")
		if got := rpc(); !strings.Contains(got, `"status":"pending"`) || strings.Contains(got, "revert_values") || strings.Contains(got, "image_path") {
			t.Fatalf("draft after repair: %s", got)
		} else {
			t.Logf("stdio=%t, cover RPC reply %d bytes", stdio, len(got))
		}
	}
	audio, err := os.ReadFile("../tests/fixtures/audio/playback.mp3")
	if err != nil {
		t.Fatal(err)
	}
	disc := filepath.Join(dir, "Disc 1")
	if err = os.Mkdir(disc, 0700); err != nil {
		t.Fatal(err)
	}
	for name, b := range map[string][]byte{"a.mp3": audio, "A.LRYC": []byte("[00:01.00]Test line"), "private.txt": []byte("ignore unrelated text")} {
		if err = os.WriteFile(filepath.Join(disc, name), b, 0600); err != nil {
			t.Fatal(err)
		}
	}
	summary := run("upload", "music", dir, "--library", "w", "--album", "Example")
	if summary["imported"] != float64(1) || summary["total"] != float64(1) {
		t.Fatal(summary)
	}
	var line string
	if err := s.db.QueryRow(ctx, `SELECT lyrics->'lines'->0->>'text' FROM tracks WHERE library_id='w' AND id<>'song-w'`).Scan(&line); err != nil || line != "Test line" {
		t.Fatal("nested sidecar lost", line, err)
	}
	exec("UPDATE user_library_access SET role='viewer' WHERE user_id='listener';UPDATE book_library_grants SET role='viewer' WHERE user_id='listener'")
	check("POST", "/agent/uploads/cover", token, 403)
	exec("UPDATE go_agent_credentials SET revoked_at=now()")
	check("GET", "/tracks/song-w/cover", token, 401)
}

func TestWSSearchAndNotify(t *testing.T) {
	s, _ := readerTestServer(t)
	archiveFixture(t, s)
	const token = "ws_search_notify"
	if _, err := s.db.Exec(t.Context(), `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,scopes)
 VALUES('cli','owner','CLI',$1,now()+interval '1 hour',ARRAY['library:read','notifications:read','personal:write']),
 ('read','owner','Read',$2,now()+interval '1 hour',ARRAY['notifications:read'])`, tokenHash(token), tokenHash("ws_read")); err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(s.handler(t.TempDir()))
	defer srv.Close()
	t.Setenv("WILDSTRING_URL", srv.URL)
	t.Setenv("WILDSTRING_TOKEN", token)
	run := func(problem string, args ...string) object {
		t.Helper()
		var out, progress bytes.Buffer
		err := runWS(append([]string{"--json"}, args...), &out, &progress)
		if (err == nil) != (problem == "") || err != nil && !strings.Contains(err.Error(), problem) || progress.Len() != 0 {
			t.Fatalf("%v: %v %s", args, err, out.String())
		}
		var doc object
		if json.Unmarshal(out.Bytes(), &doc) != nil || strings.Contains(out.String(), token) {
			t.Fatal(out.String())
		}
		return doc
	}
	doc := run("", "search", "tide", "--limit=2", "--kinds", "podcast, lyrics")
	if items := remoteItems(doc["items"]); len(items) != 2 || remoteObject(items[0])["start_sec"] != 1.25 || remoteObject(items[1])["start_ms"] != float64(1234) {
		t.Fatal(doc)
	}
	run("--limit", "search", "test", "--limit=0")
	run("403", "search", "test", "--kinds=note")
	run("403", "notify", "test", "--token=ws_read", "--target", "missing")
	run("404", "notify", "test", "--target", "missing")
	if doc := run("", "notify", "test"); doc["total"] != float64(0) {
		t.Fatal(doc)
	}
	var paths []string
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+token {
			t.Error("credential missing")
		}
		const base = "/api/v1/agent/notification-targets"
		path := strings.TrimPrefix(r.URL.RequestURI(), base)
		paths = append(paths, r.Method+" "+path)
		switch path {
		case "?limit=100&offset=0":
			io.WriteString(w, `{"total":3,"items":[{"id":"disabled","enabled":false},{"id":"first","kind":"zhi","enabled":true}]}`)
		case "?limit=100&offset=2":
			io.WriteString(w, `{"total":3,"items":[{"id":"next","kind":"webhook","enabled":true}]}`)
		case "/first/test":
			w.WriteHeader(502)
		case "/next/test":
			io.WriteString(w, `{"ok":true}`)
		default:
			t.Errorf("unexpected %s", path)
		}
	}))
	defer remote.Close()
	t.Setenv("WILDSTRING_URL", remote.URL)
	doc = run("1 notification", "notify", "test")
	if doc["failed"] != float64(1) || doc["total"] != float64(2) || remoteObject(remoteItems(doc["items"])[1])["ok"] != true || strings.Join(paths, " ") != "GET ?limit=100&offset=0 POST /first/test GET ?limit=100&offset=2 POST /next/test" {
		t.Fatal(paths, doc)
	}
	if doc := run("", "notify", "test", "--target=next"); doc["ok"] != true || len(paths) != 5 {
		t.Fatal(paths, doc)
	}
}
