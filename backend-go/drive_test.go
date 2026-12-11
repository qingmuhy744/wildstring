package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

type driveMockTransport func(*http.Request) (*http.Response, error)

func (m driveMockTransport) RoundTrip(r *http.Request) (*http.Response, error) { return m(r) }
func TestDriveOAuthFixture(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_DRIVE_TEST_DSN")
	if dsn == "" {
		t.Skip("requires isolated PostgreSQL fixture")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	driveSQL, err := os.ReadFile("drive.sql")
	if err != nil {
		t.Fatal(err)
	}
	musicSQL, err := os.ReadFile("music_schema.sql")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, schema+string(musicSQL)+string(driveSQL)); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','unused','owner'),('owner2','owner2','unused','owner'),('listener','listener','unused','listener') ON CONFLICT DO NOTHING`); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 day'),($2,'owner2',now()+interval '1 day'),($3,'listener',now()+interval '1 day') ON CONFLICT DO NOTHING`, tokenHash("owner-fixture"), tokenHash("owner2-fixture"), tokenHash("listener-fixture")); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := &server{db: db, media: root}
	subject := "fake-google-user"
	var refreshes, revocations, downloads int
	removed := false
	audio, err := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-metadata", "title=Synthetic Track", "-f", "mp3", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	transport := driveMockTransport(func(r *http.Request) (*http.Response, error) {
		var body string
		switch r.URL.String() {
		case driveOAuthURL:
			if err := r.ParseForm(); err != nil {
				t.Fatal(err)
			}
			if r.Form.Get("client_secret") != "fake-secret" {
				t.Fatal("missing synthetic client secret")
			}
			if r.Form.Get("grant_type") == "authorization_code" {
				body = `{"access_token":"fake-access","refresh_token":"fake-refresh","expires_in":1}`
			} else if r.Form.Get("grant_type") == "refresh_token" {
				refreshes++
				body = `{"access_token":"fake-refreshed","expires_in":3600}`
			} else {
				t.Fatal("unexpected grant")
			}
		case driveAboutURL:
			if !strings.HasPrefix(r.Header.Get("Authorization"), "Bearer fake-") {
				t.Fatal("missing test token")
			}
			body = fmt.Sprintf(`{"user":{"permissionId":%q,"emailAddress":"fixture@example.test"}}`, subject)
		case driveRevokeURL:
			revocations++
			body = `{}`
		case driveFilesURL + "/rootfolder?fields=id%2Cname%2CmimeType%2Ctrashed":
			body = `{"id":"rootfolder","name":"Fixture root","mimeType":"application/vnd.google-apps.folder","trashed":false}`
		case driveFilesURL + "/track1?alt=media":
			downloads++
			headers := make(http.Header)
			headers.Set("Accept-Ranges", "bytes")
			data := audio
			status := 200
			if r.Header.Get("Range") == "bytes=0-9" {
				data = audio[:10]
				status = 206
				headers.Set("Content-Range", fmt.Sprintf("bytes 0-9/%d", len(audio)))
			}
			return &http.Response{StatusCode: status, Header: headers, Body: io.NopCloser(bytes.NewReader(data)), Request: r}, nil
		default:
			if r.URL.Scheme == "https" && r.URL.Host == "www.googleapis.com" && r.URL.Path == "/drive/v3/files" {
				query := r.URL.Query().Get("q")
				switch query {
				case "'rootfolder' in parents and trashed=false":
					body = `{"files":[{"id":"nested","name":"Disc","mimeType":"application/vnd.google-apps.folder"}]}`
				case "'nested' in parents and trashed=false":
					if removed {
						body = `{"files":[]}`
					} else {
						body = `{"files":[{"id":"track1","name":"Synthetic.mp3","mimeType":"audio/mpeg","size":"1","version":"1"}]}`
					}
				default:
					t.Fatalf("unexpected folder query %s", query)
				}
			} else {
				t.Fatalf("unexpected upstream URL %s", r.URL)
			}

		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(body)), Request: r}, nil
	})
	d := &driveService{s: s, client: &http.Client{Transport: transport}}
	mux := http.NewServeMux()
	d.register(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(func(w http.ResponseWriter, r *http.Request, u user) error {
		_, err := d.streamTrack(w, r, u, r.PathValue("track"))
		return err
	}))
	request := func(method, endpoint, user, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, endpoint, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: user + "-fixture"})
		r.Header.Set("X-Wildstring-Client", "web")
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	decode := func(w *httptest.ResponseRecorder, status int) object {
		t.Helper()
		if w.Code != status {
			t.Fatalf("expected %d got %d %s", status, w.Code, w.Body.String())
		}
		var o object
		if err := json.Unmarshal(w.Body.Bytes(), &o); err != nil {
			t.Fatal(err)
		}
		return o
	}
	decode(request("GET", "/api/v1/remote-storage/accounts", "listener", ""), 403)
	created := decode(request("POST", "/api/v1/remote-storage/accounts", "owner", `{"name":"Synthetic","scope_mode":"drive_file","client_id":"fake-client","client_secret":"fake-secret"}`), 201)
	id := created["id"].(string)
	if strings.Contains(fmt.Sprint(created), "fake-secret") {
		t.Fatal("secret leaked")
	}
	file, err := root.Open("storage-secrets/" + id + ".client")
	if err != nil {
		t.Fatal(err)
	}
	info, err := file.Stat()
	file.Close()
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("secret permissions: %v %v", info, err)
	}
	action := `{"account_id":"` + id + `"}`
	begin := func() string {
		obj := decode(request("POST", "/api/v1/remote-storage/authorize", "owner", action), 200)
		u, err := url.Parse(obj["authorization_url"].(string))
		if err != nil || u.Host != "accounts.google.com" {
			t.Fatal("bad authorization URL")
		}
		return u.Query().Get("state")
	}
	state := begin()
	finish := func(user, state string) *httptest.ResponseRecorder {
		return request("POST", "/api/v1/remote-storage/finish", user, `{"state":"`+state+`","code":"fake-code"}`)
	}
	decode(finish("owner2", state), 400)
	connected := decode(finish("owner", state), 200)
	if connected["status"] != "connected" || connected["account_email"] != "fixture@example.test" {
		t.Fatal(connected)
	}
	decode(finish("owner", state), 400)
	decode(request("POST", "/api/v1/remote-storage/test", "owner", action), 200)
	if refreshes != 1 {
		t.Fatalf("refreshes %d", refreshes)
	}

	libbody := `{"collection":"music","name":"Fixture music","account_id":"` + id + `","folder_id":"rootfolder","cache_max_mb":0}`
	lib := decode(request("POST", "/api/v1/remote-storage/libraries", "owner", libbody), 201)["id"].(string)
	syncbody := `{"collection":"music","library_id":"` + lib + `"}`
	result := decode(request("POST", "/api/v1/remote-storage/sync", "owner", syncbody), 200)
	if result["added"] != float64(1) || result["errors"] != float64(0) {
		t.Fatal(result)
	}
	trackID := importID("gdrive", lib, "track1")
	var title string
	if err = db.QueryRow(ctx, `SELECT metadata->>'title' FROM tracks WHERE id=$1`, trackID).Scan(&title); err != nil || title != "Synthetic Track" {
		t.Fatalf("track title %q: %v", title, err)
	}
	before := downloads
	again := decode(request("POST", "/api/v1/remote-storage/sync", "owner", syncbody), 200)
	if again["skipped"] != float64(1) || downloads != before {
		t.Fatalf("duplicate sync %v", again)
	}
	endpoint := "/api/v1/tracks/" + trackID + "/stream"
	decode(request("GET", endpoint, "listener", ""), 404)
	if _, err = db.Exec(ctx, `INSERT INTO user_library_access(user_id,library_id) VALUES('listener',$1)`, lib); err != nil {
		t.Fatal(err)
	}
	rangeReq := httptest.NewRequest("GET", endpoint, nil)
	rangeReq.AddCookie(&http.Cookie{Name: cookieName, Value: "listener-fixture"})
	rangeReq.Header.Set("Range", "bytes=0-9")
	rangeResp := httptest.NewRecorder()
	mux.ServeHTTP(rangeResp, rangeReq)
	if rangeResp.Code != 206 || !bytes.Equal(rangeResp.Body.Bytes(), audio[:10]) || rangeResp.Header().Get("Content-Range") == "" {
		t.Fatalf("range response %d", rangeResp.Code)
	}
	removed = true
	decode(request("POST", "/api/v1/remote-storage/sync", "owner", syncbody), 200)
	decode(request("GET", endpoint, "listener", ""), 409)
	subject = "different-user"
	state = begin()
	decode(finish("owner", state), 409)
	subject = "fake-google-user"
	decode(request("POST", "/api/v1/remote-storage/revoke", "owner", action), 200)
	if revocations != 1 {
		t.Fatal("expected revocation")
	}
	if _, err = root.Open("storage-secrets/" + id + ".token"); !os.IsNotExist(err) {
		t.Fatal("token file remains")
	}
	decode(request("POST", "/api/v1/remote-storage/test", "owner", action), 503)
}
