package main

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestImportSQLiteMusicDrive(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	fx := buildSQLiteFixture(t)
	src, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	var lib, album string
	track := fx.TrackIDs[0]
	if err = src.QueryRow("SELECT library_id,album_id FROM tracks WHERE id=?", track).Scan(&lib, &album); err != nil {
		t.Fatal(err)
	}
	// Keep all three entries but remove the local media, as in a Drive-only library.
	if err = os.RemoveAll(filepath.Join(fx.DataDir, "library")); err != nil {
		t.Fatal(err)
	}
	_, err = src.Exec(`
		UPDATE libraries SET storage_backend='gdrive';
		INSERT INTO remote_storage_accounts(id,name,scope_mode,client_id,secret_ref,token_ref,status,account_subject,created_at,updated_at,version) VALUES
			('connected','Music','drive_readonly','one','legacy.client','legacy.token','connected','person',datetime('now'),datetime('now'),4),
			('reconnect','Second','drive_file','two','other.client','other.token','connected','person',datetime('now'),datetime('now'),2),
			('books','Books','drive_file','unrelated','absent.client','absent.token','connected',NULL,datetime('now'),datetime('now'),1);
		INSERT INTO library_remote_storage(collection,library_id,account_id,root_folder_id,root_folder_name,changes_page_token,cache_max_mb)
			SELECT 'music',id,'connected','folder','Music','old-cursor',37 FROM libraries;
		INSERT INTO remote_drive_tree SELECT 'music',id,'song','{"id":"song","name":"First.mp3","mimeType":"audio/mpeg","version":"1","parents":["folder"]}' FROM libraries;
		INSERT INTO remote_media_objects(entity_kind,entity_id,collection,library_id,account_id,remote_file_id,remote_version,size_bytes,media_info,available)
			SELECT 'track',id,'music',library_id,'connected',iif(id=?1,'song',id),'1',size_bytes,json_object('path',iif(id=?1,'First.mp3',path)),id=?1 FROM tracks;
		INSERT INTO recommendation_feedback SELECT 'admin','8ab9d546-3b6d-45d9-9e5d-9fbe51b72682',library_id,id,'accept',artists,datetime('now') FROM tracks WHERE id=?1;
		INSERT INTO libraries(id,root,name,storage_backend) VALUES('second','/unused','Second','gdrive');
		INSERT INTO library_remote_storage(collection,library_id,account_id,root_folder_id,root_folder_name) VALUES
			('music','second','reconnect','other','Second'),('books','bl-1','books','books','Books');`, track)
	if err != nil {
		t.Fatal(err)
	}
	secrets := filepath.Join(fx.DataDir, "storage-secrets")
	if err = os.MkdirAll(secrets, 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	opts := sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name(), dryRun: true}
	if _, err = importSQLite(ctx, nil, opts); err == nil || !strings.Contains(err.Error(), "Drive OAuth client secret") {
		t.Fatalf("missing client: %v", err)
	}
	for name, value := range map[string]string{
		"legacy.client": `{"client_secret":"synthetic"}`,
		"legacy.token":  `{"access_token":"active","refresh_token":"refresh","expires_at":4102444800.875}`,
		"other.client":  `{"client_secret":"reauthorize"}`,
	} {
		if err = os.WriteFile(filepath.Join(secrets, name), []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if _, err = importSQLite(ctx, nil, opts); err != nil {
		t.Fatal(err)
	}
	if _, err = s.media.Stat("storage-secrets"); !os.IsNotExist(err) {
		t.Fatal("dry run wrote secrets", err)
	}
	opts.dryRun = false
	if _, err = importSQLite(ctx, s.db, opts); err != nil {
		t.Fatal(err)
	}
	var ok bool
	err = s.db.QueryRow(ctx, `SELECT (SELECT count(*) FROM drive_accounts)=2
		AND (SELECT count(*) FROM drive_music_files)=3
		AND (SELECT count(*) FROM tracks WHERE metadata->>'status'='available')=1
		AND EXISTS(SELECT FROM drive_music_libraries WHERE library_id=$1 AND changes_cursor='old-cursor' AND cache_max_mb=37 AND file_tree ? 'song')
		AND EXISTS(SELECT FROM drive_accounts WHERE id='reconnect' AND status='auth_required' AND account_subject='person')
		AND EXISTS(SELECT FROM tracks WHERE id=$2 AND relative_path='gdrive/song' AND metadata->>'relative_path'='First.mp3')`, lib, track).Scan(&ok)
	if err != nil || !ok {
		t.Fatal("Drive library, account, or file binding missing", err)
	}
	audio, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=1", "-metadata", "title=Renamed", "-metadata", "album=Night Shift", "-metadata", "artist=Lin", "-c:a", "libmp3lame", "-f", "mp3", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	downloads := 0
	upstream := driveMockTransport(func(r *http.Request) (*http.Response, error) {
		response := &http.Response{StatusCode: 200, Header: http.Header{}, Request: r}
		var body string
		switch r.URL.Path {
		case "/token":
			if r.ParseForm() != nil || r.Form.Get("client_secret") != "reauthorize" || r.Form.Get("grant_type") != "authorization_code" {
				t.Fatal("wrong reauthorization request")
			}
			body = `{"access_token":"new","refresh_token":"updated","expires_in":3600}`
		case "/drive/v3/about":
			body = `{"user":{"permissionId":"person","emailAddress":"person@example.test"}}`
		case "/drive/v3/changes":
			switch r.URL.Query().Get("pageToken") {
			case "old-cursor":
				body = `{"changes":[{"fileId":"song","file":{"id":"song","name":"Renamed.mp3","version":"2","parents":["folder"]}}],"newStartPageToken":"next"}`
			case "next":
				body = `{"changes":[],"newStartPageToken":"next"}`
			default:
				t.Fatal("lost cursor")
			}
		case "/drive/v3/files/song":
			if r.Header.Get("Authorization") != "Bearer active" {
				t.Fatal("missing migrated authorization")
			}
			if r.Header.Get("Range") == "bytes=0-9" {
				response.StatusCode = 206
				body = string(audio[:10])
				response.Header.Set("Content-Range", "bytes 0-9/8642")
			} else {
				downloads++
				body = string(audio)
			}
		default:
			t.Fatal("unexpected upstream request")
		}
		response.Body = io.NopCloser(strings.NewReader(body))
		return response, nil
	})
	d := driveService{s: s, client: &http.Client{Transport: upstream}}
	owner := user{ID: "admin", Profile: "owner", Enabled: true}
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("Range", "bytes=0-9")
	w := httptest.NewRecorder()
	if handled, err := d.streamTrack(w, r, owner, track); err != nil || !handled || w.Code != 206 || !bytes.Equal(w.Body.Bytes(), audio[:10]) {
		t.Fatal("migrated stream unavailable", err)
	}
	post := func(handler actorHandler, payload object) object {
		t.Helper()
		data, _ := json.Marshal(payload)
		req := httptest.NewRequest("POST", "/", bytes.NewReader(data))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "synthetic-session"})
		w := httptest.NewRecorder()
		if err := handler(w, req, owner); err != nil {
			t.Fatal(err)
		}
		var response object
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		return response
	}
	auth := post(d.authorize, object{"account_id": "reconnect"})
	address, err := url.Parse(auth["authorization_url"].(string))
	if err != nil {
		t.Fatal("invalid authorization URL")
	}
	if post(d.finish, object{"state": address.Query().Get("state"), "code": "synthetic"})["status"] != "connected" {
		t.Fatal("account could not be reauthorized")
	}
	sync := object{"collection": "music", "library_id": lib}
	data, _ := json.Marshal(sync)
	req := httptest.NewRequest("POST", "/", bytes.NewReader(data))
	if err := d.syncMusicLibrary(httptest.NewRecorder(), req, user{ID: "listener1", Profile: "user", Enabled: true}); err != failure(403, "library_access_required") {
		t.Fatalf("a read-only member could rescan a restored Drive library: %v", err)
	}
	changed := post(d.syncMusicLibrary, sync)
	again := post(d.syncMusicLibrary, sync)
	if changed["updated"] != float64(1) || changed["added"] != float64(0) || again["visited"] != float64(0) || downloads != 1 {
		t.Fatalf("first sync: %v, second: %v", changed, again)
	}
	err = s.db.QueryRow(ctx, `SELECT t.metadata->>'title'='Renamed' AND t.metadata->>'album_id'=$2 AND f.remote_version='2'
		AND p.loved AND p.play_count=7 AND (SELECT count(*) FROM tracks)=3
		AND EXISTS(SELECT FROM music_recommendation_feedback WHERE track_id=t.id AND action='accept')
		FROM tracks t JOIN drive_music_files f ON f.track_id=t.id JOIN user_track_state p ON p.track_id=t.id AND p.user_id='admin'
		WHERE t.id=$1`, track, album).Scan(&ok)
	if err != nil || !ok {
		t.Fatal("old track identity or personal data lost", err)
	}
}
