package main

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

func TestDrivePodcastSaveAndRelay(t *testing.T) {
	ctx := context.Background()
	db := openMigrationTestPG(t, fmt.Sprintf("drive_episodes_%d", time.Now().UnixNano()))
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	sql := func(query string) {
		t.Helper()
		if _, err := db.Exec(ctx, query); err != nil {
			t.Fatal(err)
		}
	}
	sql(`INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','fake','owner'),('other','other','fake','user');
 INSERT INTO drive_accounts(id,name,scope_mode,client_id,status) VALUES('acct','Drive','drive_file','client','connected'),('ro','Existing','drive_readonly','client','connected');
 INSERT INTO podcast_shows VALUES('show','Show','{}');
 INSERT INTO podcast_libraries(id,name) VALUES('family','Family') ON CONFLICT DO NOTHING;
 INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family','owner','manager');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','show');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata,upstream_audio) VALUES ('episode','show','',now(),'{"title":"Synthetic"}','https://audio.example.org/episode.wav');`)
	audio := rssFixtureWAV()
	var reads int
	var uploaded []byte
	transport := driveMockTransport(func(r *http.Request) (*http.Response, error) {
		w := httptest.NewRecorder()
		switch r.URL.Host + r.URL.Path {
		case "audio.example.org/episode.wav":
			if r.Header.Get("Authorization") != "" {
				t.Fatal("credential leaked to RSS")
			}
			w.Header().Set("Content-Type", "audio/wav")
			w.Write(audio)
		case "www.googleapis.com/drive/v3/files/folder":
			fmt.Fprint(w, `{"id":"folder","name":"Podcasts","mimeType":"application/vnd.google-apps.folder"}`)
		case "www.googleapis.com/upload/drive/v3/files":
			if r.Method == "POST" {
				w.Header().Set("Location", "https://www.googleapis.com/upload/drive/v3/files?upload_id=synthetic")
				w.WriteHeader(200)
			} else {
				uploaded, err = io.ReadAll(r.Body)
				if err != nil {
					t.Fatal(err)
				}
				fmt.Fprintf(w, `{"id":"file","version":"2","size":"%d"}`, len(uploaded))
			}
		case "www.googleapis.com/drive/v3/files/file":
			reads++
			http.ServeContent(w, r, "episode.wav", time.Time{}, bytes.NewReader(uploaded))
		default:
			t.Fatalf("unexpected route %s", r.URL.Path)
		}
		return w.Result(), nil
	})
	client := &http.Client{Transport: transport}
	previous := driveHTTPClient
	driveHTTPClient = client
	defer func() { driveHTTPClient = previous }()
	s := &server{media: root, db: db, podcastHTTP: client}
	d := &driveService{s: s, client: client}
	if err = d.saveSecret("acct.token", driveToken{AccessToken: "synthetic", RefreshToken: "refresh", ExpiresAt: time.Now().Unix() + 3600}); err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	d.register(mux)
	mux.HandleFunc("GET /episode/{episode}", s.protected(s.episodeStream))
	mux.HandleFunc("POST /episode/{episode}", s.protected(s.savePodcastEpisode))
	for _, u := range []string{"owner", "other"} {
		if _, err = db.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 hour')`, tokenHash(u), u); err != nil {
			t.Fatal(err)
		}
	}
	call := func(method, path, actor, body, rg string, status int) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
		req.Header.Set("X-Wildstring-Client", "web")
		if rg != "" {
			req.Header.Set("Range", rg)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != status {
			t.Fatalf("%s %s: %d want %d %.130s", method, path, w.Code, status, w.Body.String())
		}
		return w
	}
	const setting = "/api/v1/remote-storage/podcasts"
	const cache = "/api/v1/remote-storage/cache/server"
	const endpoint = "/episode/episode"
	call("PUT", setting, "other", `{"account_id":"acct"}`, "", 403)
	call("PUT", setting, "owner", `{"account_id":"ro"}`, "", 409)
	call("PUT", setting, "owner", `{"account_id":"acct","folder_id":"folder"}`, "", 200)
	if err = s.downloadEpisode(ctx, "episode"); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(uploaded, audio) {
		t.Fatal("upload changed the source")
	}
	if _, err := root.Stat("podcasts/episode.wav"); !os.IsNotExist(err) {
		t.Fatal("unexpected local master")
	}
	call("PUT", setting, "owner", `{"account_id":null}`, "", 200)
	if !strings.Contains(call("POST", endpoint, "owner", "", "", 200).Body.String(), `"reused":true`) {
		t.Fatal("cloud save was queued again")
	}
	call("GET", endpoint, "other", "", "bytes=0-9", 404)
	for i := 0; i < 2; i++ {
		response := call("GET", endpoint, "owner", "", "bytes=4-13", 206)
		if !bytes.Equal(response.Body.Bytes(), audio[4:14]) || response.Header().Get("Content-Range") != fmt.Sprintf("bytes 4-13/%d", len(audio)) {
			t.Fatal("wrong segment")
		}
	}
	if reads != 1 {
		t.Fatalf("expected one range upstream, got %d", reads)
	}
	call("PUT", cache, "owner", `{}`, "", 422)
	call("PUT", cache, "other", `{"cache_max_mb":0}`, "", 403)
	call("PUT", cache, "owner", `{"cache_max_mb":0}`, "", 200)
	call("GET", endpoint, "owner", "", "bytes=4-13", 206)
	call("GET", endpoint, "owner", "", "bytes=4-13", 206)
	if reads != 3 {
		t.Fatal("global cache remained active at zero")
	}
	call("PUT", cache, "owner", `{"cache_max_mb":1}`, "", 200)
	call("GET", endpoint+"?download=1", "owner", "", "", 200)
	call("GET", endpoint, "owner", "", "bytes=4-13", 206)
	if reads != 4 {
		t.Fatal("full media cache not reused")
	}
	sql(`UPDATE drive_accounts SET status='auth_required' WHERE id='acct'`)
	call("GET", endpoint, "owner", "", "", 503)
	call("POST", "/api/v1/remote-storage/cache/clear", "owner", `{"collection":"server","library_id":""}`, "", 200)
	if !strings.Contains(call("GET", cache, "owner", "", "", 200).Body.String(), `"cache_used_bytes":0`) {
		t.Fatal("did not clear cache")
	}
}
