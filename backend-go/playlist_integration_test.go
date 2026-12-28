package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// The caller must supply a dedicated test database. Each run uses its own schema.
func TestPlaylistOrderingPostgres(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	name := fmt.Sprintf("music_test_%d", time.Now().UnixNano())
	identifier := pgx.Identifier{name}.Sanitize()
	if _, err := base.Exec(ctx, "CREATE SCHEMA "+identifier); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+identifier+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = name
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, applicationSchema); err != nil {
		t.Fatal(err)
	}
	musicSchema, err := os.ReadFile("music_schema.sql")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, string(musicSchema)); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('u','u','x','user');
 INSERT INTO sessions VALUES($1,'u',now()+interval '1 hour');
 INSERT INTO libraries(id,name) VALUES('l','l'),('hidden','hidden'); INSERT INTO user_library_access VALUES('u','l');
 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES
 ('a','l','a',1,1,'a','a','{"title":"a","artists":["百分%"],"album_artists":["Band"],"added_at":"2026-12-11T00:00:00Z","status":"available","duration_ms":1000}'),('x','hidden','x',1,1,'x','x','{"status":"available","duration_ms":1000}'),('b','l','b',1,1,'b','b','{"status":"available","duration_ms":1000}');
 INSERT INTO playlists(id,user_id,name) VALUES('p','u','p'); INSERT INTO playlist_tracks VALUES('p','a',1),('p','x',2),('p','b',3)`, pgx.QueryExecModeSimpleProtocol, tokenHash("fixture"))
	if err != nil {
		t.Fatal(err)
	}
	mediaDir := t.TempDir()
	path := filepath.Join(mediaDir, "tone.flac")
	if data, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:a", "flac", path).CombinedOutput(); err != nil {
		t.Fatalf("generate media: %v %s", err, data)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES('audio','l','tone.flac',$1,$2,'audio','audio','{"title":"audio","status":"available","format":"flac","duration_ms":3000,"channels":1}')`, info.Size(), info.ModTime().UnixNano())
	if err != nil {
		t.Fatal(err)
	}
	media, err := os.OpenRoot(mediaDir)
	if err != nil {
		t.Fatal(err)
	}
	defer media.Close()
	s := &server{db: db, media: media}
	mux := http.NewServeMux()
	s.registerPersonal(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}/playback", s.protected(s.playback))
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(s.stream))
	call := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "fixture"})
		req.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		return w
	}
	check := func(want string) {
		rows, err := db.Query(ctx, "SELECT track_id FROM playlist_tracks WHERE playlist_id='p' ORDER BY position")
		if err != nil {
			t.Fatal(err)
		}
		defer rows.Close()
		var got string
		for rows.Next() {
			var id string
			if err := rows.Scan(&id); err != nil {
				t.Fatal(err)
			}
			got += id
		}
		if got != want {
			t.Fatalf("order %s, want %s", got, want)
		}
	}
	w := call("PUT", "/api/v1/playlists/p/order", `{"version":1,"track_ids":["b","a"]}`)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	check("bxa")
	w = call("PUT", "/api/v1/playlists/p/order", `{"version":2,"track_ids":["a"]}`)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	check("bxa")
	w = call("POST", "/api/v1/playlists/p/move", `{"version":2,"track_id":"a","direction":-1}`)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	check("axb")
	for _, test := range []struct {
		method, path, body string
		status             int
	}{
		{"POST", "/move", `{"version":3,"track_id":"x","direction":1}`, 404},
		{"DELETE", "/tracks/x?version=3", "", 404},
		{"PUT", "/order", `{"version":3,"track_ids":["a","b","x"]}`, 409},
	} {
		if got := call(test.method, "/api/v1/playlists/p"+test.path, test.body); got.Code != test.status {
			t.Errorf("hidden reference %s: status %d", test.path, got.Code)
		}
	}
	check("axb")
	if _, err = db.Exec(ctx, "INSERT INTO user_library_access(user_id,library_id) VALUES('u','hidden')"); err != nil {
		t.Fatal(err)
	}
	if w = call("PUT", "/api/v1/playlists/p/order", `{"version":3,"track_ids":["x","a","b"]}`); w.Code != 200 {
		t.Fatal(w.Body.String())
	}
	check("xab")
	if _, err = db.Exec(ctx, "DELETE FROM user_library_access WHERE user_id='u' AND library_id='hidden'"); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/playlists/p/move", `{"version":1,"track_id":"a","direction":-1}`)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/playlists", `{"name":"smart","kind":"smart","definition":{"all":[{"contains":{"title":"a"}}],"limit":1}}`)
	if w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	var smart struct {
		ID         string `json:"id"`
		TrackCount int    `json:"track_count"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &smart); err != nil {
		t.Fatal(err)
	}
	if smart.TrackCount != 1 {
		t.Fatal(w.Body.String())
	}
	w = call("GET", "/api/v1/playlists/"+smart.ID+"/tracks", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"id":"a"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/playlists/"+smart.ID+"/tracks?q=audio", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"total":0`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/playlists/"+smart.ID+"/tracks", `{"version":1,"track_ids":["a"]}`)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/playlists", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"kind":"smart"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/playlists", `{"name":"invalid","kind":"smart","definition":{"all":[{"evil":{"title":"x"}}]}}`)
	if w.Code != 422 {
		t.Fatal(w.Code, w.Body.String())
	}

	w = call("PUT", "/api/v1/tracks/a/favorite", `{"loved":true}`)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/playlists", `{"name":"complex","kind":"smart","definition":{"all":[{"is":{"loved":true}},{"contains":{"artist":"%"}},{"is":{"albumartist":"band"}},{"inTheRange":{"duration":[1,2]}},{"notInTheLast":{"lastPlayed":1}},{"inTheLast":{"dateLoved":1}},{"any":[{"gt":{"playCount":5}},{"is":{"filetype":""}}]}],"sort":"dateLoved","order":"desc","limit":10}}`)
	if w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := json.Unmarshal(w.Body.Bytes(), &smart); err != nil {
		t.Fatal(err)
	}
	if smart.TrackCount != 1 {
		t.Fatal(w.Body.String())
	}
	w = call("PUT", "/api/v1/tracks/a/favorite", `{"loved":false}`)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/playlists/"+smart.ID, "")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := json.Unmarshal(w.Body.Bytes(), &smart); err != nil {
		t.Fatal(err)
	}
	if smart.TrackCount != 0 {
		t.Fatal(w.Body.String())
	}

	w = call("GET", "/api/v1/tracks/audio/playback?format=aac&bitrate_kbps=192&start_ms=1000", "")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var plan struct {
		Mode      string `json:"mode"`
		StreamURL string `json:"stream_url"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &plan); err != nil {
		t.Fatal(err)
	}
	if plan.Mode != "transcode" {
		t.Fatal(w.Body.String())
	}
	w = call("GET", plan.StreamURL, "")
	if w.Code != 200 || w.Header().Get("Content-Type") != "audio/mp4" || w.Header().Get("X-Wildstring-Start-Ms") != "1000" || w.Body.Len() == 0 {
		t.Fatal(w.Code, w.Header(), w.Body.Len())
	}
	req := httptest.NewRequest("GET", plan.StreamURL, nil)
	req.AddCookie(&http.Cookie{Name: cookieName, Value: "fixture"})
	req.Header.Set("Range", "bytes=0-100")
	w = httptest.NewRecorder()
	mux.ServeHTTP(w, req)
	if w.Code != 200 || w.Header().Get("Content-Range") != "" || w.Header().Get("Accept-Ranges") != "none" {
		t.Fatal(w.Code, w.Header())
	}

	w = call("GET", "/api/v1/tracks/audio/playback?format=aac&bitrate_kbps=192&start_ms=3000", "")
	if w.Code != 416 {
		t.Fatal(w.Code, w.Body.String())
	}

}
