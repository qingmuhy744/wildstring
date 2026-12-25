package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"strconv"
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
	if _, err = db.Exec(ctx, schema+serverSettingsSchema+booksSchema+string(musicSQL)+string(driveSQL)); err != nil {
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
	cacheCtx, cancelCache := context.WithCancel(ctx)
	defer cancelCache()
	s.transcoding = newTranscodeCache(cacheCtx, db, t.TempDir())
	subject := "fake-google-user"
	var refreshes, revocations, downloads, bookDownloads, folderListings int
	removed := false
	expireCursor := false
	includeBook := false
	changeBook := false
	rolledBackFolder := false
	pdfData := makeMinimalPDF("CloudBook")
	ebookData := []byte("第一章 合成\n这是一段合成内容。\n")
	uploadData := []byte("Chapter 1 First\nSynthetic upload body\n")
	var uploaded []byte
	uploadInterrupted := false
	resumeQueried := false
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
		case driveFilesURL + "?fields=id%2Cname%2CmimeType":
			body = `{"id":"upload-book-folder","name":"New book","mimeType":"application/vnd.google-apps.folder"}`
		case driveFilesURL + "/upload-book-folder":
			rolledBackFolder = r.Method == "DELETE"
			body = `{}`
		case driveUploadURL:
			if r.Method != "POST" {
				t.Fatal("bad upload initiation")
			}
			headers := make(http.Header)
			name := "fixture1"
			if r.Header.Get("X-Upload-Content-Type") == "audio/mpeg" {
				name = "music-fixture"
			}
			headers.Set("Location", "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id="+name)
			return &http.Response{StatusCode: 200, Header: headers, Body: io.NopCloser(strings.NewReader("")), Request: r}, nil
		case "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=music-fixture":
			payload, err := io.ReadAll(r.Body)
			if err != nil || r.Method != "PUT" || !bytes.Equal(payload, audio) {
				t.Fatalf("unexpected music upload: %v", err)
			}
			body = fmt.Sprintf(`{"id":"uploadedMusic","name":"New song.mp3","mimeType":"audio/mpeg","size":%q,"version":"1"}`, strconv.Itoa(len(payload)))
		case "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=fixture1":
			if r.Method != "PUT" {
				t.Fatal("bad upload method")
			}
			contentRange := r.Header.Get("Content-Range")
			data, err := io.ReadAll(r.Body)
			if err != nil {
				t.Fatal(err)
			}
			if strings.HasPrefix(contentRange, "bytes */") {
				resumeQueried = true
				headers := make(http.Header)
				headers.Set("Range", fmt.Sprintf("bytes=0-%d", len(uploaded)-1))
				return &http.Response{StatusCode: 308, Header: headers, Body: io.NopCloser(strings.NewReader("")), Request: r}, nil
			}
			if !uploadInterrupted {
				uploadInterrupted = true
				uploaded = append(uploaded, data[:4]...)
				return &http.Response{StatusCode: 503, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("")), Request: r}, nil
			}
			uploaded = append(uploaded, data...)
			body = fmt.Sprintf(`{"id":"uploaded1","name":"upload.txt","mimeType":"text/plain","size":%q,"version":"1"}`, strconv.Itoa(len(uploaded)))
		case driveFilesURL + "/uploaded1?alt=media":
			return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(uploaded)), Request: r}, nil
		case driveChangesURL + "/startPageToken?spaces=drive":
			body = `{"startPageToken":"cursor1"}`
		case driveRevokeURL:
			revocations++
			body = `{}`
		case driveFilesURL + "/rootfolder?fields=id%2Cname%2CmimeType%2Ctrashed":
			body = `{"id":"rootfolder","name":"Fixture root","mimeType":"application/vnd.google-apps.folder","trashed":false}`
		case driveFilesURL + "/cloudpdf?alt=media":
			return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(pdfData)), Request: r}, nil
		case driveFilesURL + "/book1?alt=media":
			bookDownloads++
			headers := make(http.Header)
			headers.Set("Accept-Ranges", "bytes")
			return &http.Response{StatusCode: 200, Header: headers, Body: io.NopCloser(bytes.NewReader(ebookData)), Request: r}, nil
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
			if r.URL.Scheme == "https" && r.URL.Host == "www.googleapis.com" && r.URL.Path == "/drive/v3/changes" {
				if expireCursor {
					expireCursor = false
					return &http.Response{StatusCode: 410, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{}`)), Request: r}, nil
				}
				if changeBook {
					body = `{"changes":[{"fileId":"book1","file":{"id":"book1","name":"Synthetic.txt","mimeType":"text/plain","size":"43","version":"2","parents":["nested"]}},{"fileId":"track1","file":{"id":"track1","name":"Synthetic.mp3","mimeType":"audio/mpeg","size":"1","version":"2","parents":["nested"]}}],"newStartPageToken":"cursor3"}`
				} else if removed {
					body = `{"changes":[{"fileId":"track1","removed":true}],"newStartPageToken":"cursor2"}`
				} else {
					body = `{"changes":[],"newStartPageToken":"cursor1"}`
				}
			} else if r.URL.Scheme == "https" && r.URL.Host == "www.googleapis.com" && r.URL.Path == "/drive/v3/files" {
				query := r.URL.Query().Get("q")
				switch query {
				case "'rootfolder' in parents and trashed=false":
					folderListings++
					body = `{"files":[{"id":"nested","name":"Disc","mimeType":"application/vnd.google-apps.folder"}]}`
					if includeBook {
						body = fmt.Sprintf(`{"files":[{"id":"nested","name":"Disc","mimeType":"application/vnd.google-apps.folder"},{"id":"cloudpdf","name":"Read.PDF","mimeType":"application/pdf","size":"%d","version":"1"}]}`, len(pdfData))
					}
				case "'nested' in parents and trashed=false":
					folderListings++
					if removed {
						body = `{"files":[]}`
					} else if includeBook {
						body = `{"files":[{"id":"track1","name":"Synthetic.mp3","mimeType":"audio/mpeg","size":"1","version":"1"},{"id":"book1","name":"Synthetic.txt","mimeType":"text/plain","size":"32","version":"1"}]}`
					} else {
						body = `{"files":[{"id":"track1","name":"Synthetic.mp3","mimeType":"audio/mpeg","size":"1","version":"1"}]}`
					}
				case "'rootfolder' in parents and mimeType='application/vnd.google-apps.folder' and name='Disc' and trashed=false":
					body = `{"files":[{"id":"nested","name":"Disc","mimeType":"application/vnd.google-apps.folder"}]}`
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
	s.registerBooks(mux)
	s.registerMainParity(mux)
	mux.HandleFunc("POST /api/v1/manage/library/upload", s.protected(s.uploadMusic))
	previousClient := driveHTTPClient
	driveHTTPClient = d.client
	defer func() { driveHTTPClient = previousClient }()
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(func(w http.ResponseWriter, r *http.Request, u user) error {
		_, err := d.streamTrack(w, r, u, r.PathValue("track"))
		return err
	}))
	mux.HandleFunc("GET /api/v1/tracks/{track}/playback", s.protected(s.playback))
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
	if again["visited"] != float64(0) || downloads != before {
		t.Fatalf("duplicate sync %v", again)
	}
	expireCursor = true
	recovered := decode(request("POST", "/api/v1/remote-storage/sync", "owner", syncbody), 200)
	if recovered["visited"] != float64(1) || recovered["skipped"] != float64(1) {
		t.Fatal(recovered)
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
	cacheBody := `{"collection":"music","library_id":"` + lib + `","cache_max_mb":1}`
	decode(request("POST", "/api/v1/remote-storage/cache", "owner", cacheBody), 200)
	musicBefore := downloads
	full := request("GET", endpoint, "listener", "")
	if full.Code != 200 || !bytes.Equal(full.Body.Bytes(), audio) {
		t.Fatal("full music stream failed")
	}
	if downloads != musicBefore+1 {
		t.Fatal("expected remote stream")
	}
	cached := httptest.NewRecorder()
	mux.ServeHTTP(cached, rangeReq)
	if cached.Code != 206 || !bytes.Equal(cached.Body.Bytes(), audio[:10]) || downloads != musicBefore+1 {
		t.Fatal("cache range not served locally")
	}
	clear := `{"collection":"music","library_id":"` + lib + `"}`
	decode(request("POST", "/api/v1/remote-storage/cache/clear", "owner", clear), 200)
	cached = httptest.NewRecorder()
	mux.ServeHTTP(cached, rangeReq)
	if cached.Code != 206 || downloads != musicBefore+2 {
		t.Fatal("cleared cache still served locally")
	}
	acoustic, err := exec.Command("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
		"sine=frequency=440:duration=1", "-f", "flac", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	mp3 := audio
	audio = acoustic
	if _, err = db.Exec(ctx, `UPDATE tracks SET size_bytes=$2,mtime_ns=mtime_ns+1,
		metadata=metadata||'{"format":"flac","codec":"flac","channels":1}'::jsonb WHERE id=$1`, trackID, len(audio)); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `UPDATE drive_music_files SET remote_version='transcode-fixture' WHERE track_id=$1`, trackID); err != nil {
		t.Fatal(err)
	}
	const aac = "?format=aac&bitrate_kbps=128&start_ms=50"
	drivePlayback := "/api/v1/tracks/" + trackID + "/playback"
	plan := decode(request("GET", drivePlayback+aac, "listener", ""), 200)
	if plan["mode"] != "transcode" || plan["cache_state"] != "miss" {
		t.Fatalf("unexpected remote transcode plan %v", plan)
	}
	startDownloads := downloads
	resp := request("GET", endpoint+aac, "listener", "")
	if resp.Code != 200 || resp.Header().Get("X-Wildstring-Codec") != "aac" || !bytes.Contains(resp.Body.Bytes(), []byte("ftyp")) || downloads != startDownloads+1 {
		t.Fatalf("remote AAC stream status %d downloads %d", resp.Code, downloads-startDownloads)
	}
	resp = request("GET", endpoint+aac, "listener", "")
	if resp.Code != 200 || resp.Header().Get("X-Wildstring-Cache") != "hit" || downloads != startDownloads+1 {
		t.Fatalf("remote AAC cache status %d downloads %d", resp.Code, downloads-startDownloads)
	}
	audio = mp3
	removed = true
	listsBeforeRemoval := folderListings
	decode(request("POST", "/api/v1/remote-storage/sync", "owner", syncbody), 200)
	if folderListings != listsBeforeRemoval {
		t.Fatal("incremental Drive removal rescanned the directory tree")
	}
	decode(request("GET", endpoint, "listener", ""), 409)
	removed = false
	var musicUpload bytes.Buffer
	musicForm := multipart.NewWriter(&musicUpload)
	part, err := musicForm.CreateFormFile("file", "New song.mp3")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = part.Write(audio); err != nil {
		t.Fatal(err)
	}
	if err = musicForm.WriteField("relative_path", "Disc/New song.mp3"); err != nil {
		t.Fatal(err)
	}
	if err = musicForm.Close(); err != nil {
		t.Fatal(err)
	}
	uploadMusic := httptest.NewRequest("POST", "/api/v1/manage/library/upload", &musicUpload)
	uploadMusic.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-fixture"})
	uploadMusic.Header.Set("X-Wildstring-Client", "web")
	uploadMusic.Header.Set("X-Wildstring-Library", lib)
	uploadMusic.Header.Set("Content-Type", musicForm.FormDataContentType())
	uploadMusicResult := httptest.NewRecorder()
	mux.ServeHTTP(uploadMusicResult, uploadMusic)
	musicUploaded := decode(uploadMusicResult, 200)
	if musicUploaded["target_path"] != "Disc/New song.mp3" || musicUploaded["title"] != "Synthetic Track" || musicUploaded["id"] != importID("gdrive", lib, "uploadedMusic") {
		t.Fatalf("remote music upload did not index the selected destination: %v", musicUploaded)
	}
	includeBook = true
	booklibbody := `{"collection":"books","name":"Fixture books","account_id":"` + id + `","folder_id":"rootfolder","cache_max_mb":0,"auto_pair":true}`
	booklib := decode(request("POST", "/api/v1/remote-storage/libraries", "owner", booklibbody), 201)["id"].(string)
	libs := decode(request("GET", "/api/v1/book-libraries", "owner", ""), 200)
	foundUpload := false
	for _, raw := range libs["items"].([]any) {
		item := raw.(map[string]any)
		if item["id"] == booklib {
			foundUpload = item["ebook_upload_enabled"] == true
		}
	}
	if !foundUpload {
		t.Fatal("Drive upload not enabled")
	}
	audioEndpoint := "/api/v1/book-libraries/" + booklib + "/audiobooks"
	decode(request("POST", audioEndpoint, "listener", ""), 403)
	var invalidAudio bytes.Buffer
	tracks := multipart.NewWriter(&invalidAudio)
	for _, payload := range [][]byte{audio, []byte("corrupt")} {
		track, err := tracks.CreateFormFile("file", "part.mp3")
		if err != nil {
			t.Fatal(err)
		}
		if _, err = track.Write(payload); err != nil {
			t.Fatal(err)
		}
	}
	if err = tracks.Close(); err != nil {
		t.Fatal(err)
	}
	badUpload := httptest.NewRequest("POST", audioEndpoint, &invalidAudio)
	badUpload.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-fixture"})
	badUpload.Header.Set("X-Wildstring-Client", "web")
	badUpload.Header.Set("Content-Type", tracks.FormDataContentType())
	badResult := httptest.NewRecorder()
	mux.ServeHTTP(badResult, badUpload)
	if decode(badResult, 422)["detail"] != "audiobook_invalid" || !rolledBackFolder {
		t.Fatal("failed second track left a partially uploaded book")
	}
	var uploadBody bytes.Buffer
	uploadForm := multipart.NewWriter(&uploadBody)
	uploadPart, err := uploadForm.CreateFormFile("file", "upload.txt")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = uploadPart.Write(uploadData); err != nil {
		t.Fatal(err)
	}
	if err = uploadForm.WriteField("library_id", booklib); err != nil {
		t.Fatal(err)
	}
	if err = uploadForm.Close(); err != nil {
		t.Fatal(err)
	}
	uploadReq := httptest.NewRequest("POST", "/api/v1/books/upload", &uploadBody)
	uploadReq.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-fixture"})
	uploadReq.Header.Set("X-Wildstring-Client", "web")
	uploadReq.Header.Set("Content-Type", uploadForm.FormDataContentType())
	uploadResp := httptest.NewRecorder()
	mux.ServeHTTP(uploadResp, uploadReq)
	newBook := decode(uploadResp, 201)
	if !resumeQueried || !bytes.Equal(uploaded, uploadData) {
		t.Fatal("resumable upload did not recover")
	}
	downloadedUpload := request("GET", "/api/v1/books/"+newBook["id"].(string)+"/ebook/download", "owner", "")
	if downloadedUpload.Code != 200 || !bytes.Equal(downloadedUpload.Body.Bytes(), uploadData) {
		t.Fatal("uploaded ebook download failed")
	}
	bookSyncBody := `{"collection":"books","library_id":"` + booklib + `"}`
	bookSync := decode(request("POST", "/api/v1/remote-storage/sync", "owner", bookSyncBody), 200)
	counts := bookSync["counts"].(map[string]any)
	if counts["errors"] != float64(0) || counts["added"] != float64(2) || counts["paired"] != float64(1) {
		t.Fatal(bookSync)
	}
	bookList := decode(request("GET", "/api/v1/books?library_id="+booklib, "owner", ""), 200)
	items := bookList["items"].([]any)
	if len(items) != 3 {
		t.Fatal(bookList)
	}
	var book map[string]any
	var pdfID string
	for _, raw := range items {
		candidate := raw.(map[string]any)
		if candidate["has_audiobook"] == true {
			book = candidate
		} else if candidate["title"] == "Read" {
			pdfID = candidate["id"].(string)
		}
	}
	if book == nil {
		t.Fatal(bookList)
	}
	if book["has_ebook"] != true || book["has_audiobook"] != true {
		t.Fatal(book)
	}
	pdfPrefix := "/api/v1/books/" + pdfID + "/ebook/"
	manifest := decode(request("GET", pdfPrefix+"manifest", "owner", ""), 200)
	if manifest["format"] != "pdf" || len(manifest["chapters"].([]any)) != 1 {
		t.Fatal(manifest)
	}
	pdfRoute := pdfPrefix + "pdf/" + manifest["sha256"].(string)
	page := request("GET", pdfRoute+"/0/page.jpg", "owner", "")
	if page.Code != 200 || !bytes.HasPrefix(page.Body.Bytes(), []byte{0xff, 0xd8}) {
		t.Fatalf("PDF page: %d %.100s", page.Code, page.Body.String())
	}
	decode(request("GET", pdfRoute+"/0/page.jpg", "listener", ""), 404)
	decode(request("GET", pdfRoute+"/1/ink", "owner", ""), 404)
	decode(request("GET", pdfRoute+"/1/page.jpg", "owner", ""), 404)
	decode(request("GET", pdfPrefix+"pdf/"+strings.Repeat("0", 64)+"/0/page.jpg", "owner", ""), 404)
	bookCacheBody := `{"collection":"books","library_id":"` + booklib + `","cache_max_mb":1}`
	decode(request("POST", "/api/v1/remote-storage/cache", "owner", bookCacheBody), 200)
	search := decode(request("GET", pdfRoute+"/search?q=CloudBook", "owner", ""), 200)
	if len(search["items"].([]any)) != 1 {
		t.Fatal(search)
	}
	if original := request("GET", pdfPrefix+"download", "owner", ""); original.Header().Get("Content-Type") != "application/pdf" || !bytes.Equal(original.Body.Bytes(), pdfData) {
		t.Fatal("wrong Drive PDF download")
	}
	bookPrefix := "/api/v1/books/" + book["id"].(string)
	decode(request("GET", bookPrefix+"/ebook/chapters/0", "owner", ""), 200)
	var ebookPath, audioPath string
	if err = db.QueryRow(ctx, `SELECT b.path,a.managed_path FROM books b JOIN book_audio_files a ON a.book_id=b.id WHERE b.id=$1`, book["id"]).Scan(&ebookPath, &audioPath); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{ebookPath, audioPath} {
		if !strings.HasPrefix(name, "gdrive/") {
			t.Fatalf("remote carrier referenced a persistent local copy: %q", name)
		}
		if _, err := root.Stat(name); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("zero-cache carrier unexpectedly occupies disk: %q: %v", name, err)
		}
	}
	bookRange := httptest.NewRequest("GET", bookPrefix+"/audiobook/files/0/stream", nil)
	bookRange.AddCookie(&http.Cookie{Name: cookieName, Value: "owner-fixture"})
	bookRange.Header.Set("Range", "bytes=0-9")
	bookRangeResp := httptest.NewRecorder()
	mux.ServeHTTP(bookRangeResp, bookRange)
	if bookRangeResp.Code != 206 || !bytes.Equal(bookRangeResp.Body.Bytes(), audio[:10]) {
		t.Fatalf("book range %d", bookRangeResp.Code)
	}
	bookBefore := bookDownloads
	download := request("GET", bookPrefix+"/ebook/download", "owner", "")
	if download.Code != 200 || !bytes.Equal(download.Body.Bytes(), ebookData) {
		t.Fatalf("ebook download %d", download.Code)
	}
	download = request("GET", bookPrefix+"/ebook/download", "owner", "")
	if download.Code != 200 || bookDownloads != bookBefore+1 {
		t.Fatal("book cache miss")
	}
	repeat := decode(request("POST", "/api/v1/remote-storage/sync", "owner", bookSyncBody), 200)
	if repeat["counts"].(map[string]any)["errors"] != float64(0) {
		t.Fatal(repeat)
	}
	changeBook = true
	ebookData = []byte("第一章 更新\n远程书本保留原 ID。\n")
	listsBeforeEdit := folderListings
	changed := decode(request("POST", "/api/v1/remote-storage/sync", "owner", bookSyncBody), 200)
	if stats := remoteObject(changed["counts"]); stats["errors"] != float64(0) || stats["updated"] != float64(2) || folderListings != listsBeforeEdit {
		t.Fatalf("incremental book update did not rebuild changed carriers in place: %v", changed)
	}
	changeBook = false
	chapter := decode(request("GET", bookPrefix+"/ebook/chapters/0", "owner", ""), 200)
	if !strings.Contains(fmt.Sprint(chapter["blocks"]), "远程书本保留原 ID") {
		t.Fatalf("updated remote chapter was not applied: %v", chapter)
	}
	var cachedRange string
	if err = db.QueryRow(ctx, `SELECT path FROM drive_media_cache WHERE collection='books' AND library_id=$1 AND remote_file_id='track1:0-9'`, booklib).Scan(&cachedRange); err != nil {
		t.Fatal(err)
	}
	decode(request("DELETE", bookPrefix+"/carriers/audiobook", "owner", ""), 200)
	if _, err = root.Stat(cachedRange); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("removed audiobook retained partial cache", err)
	}
	var retained int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM drive_media_cache WHERE collection='books' AND library_id=$1`, booklib).Scan(&retained); err != nil || retained != 2 {
		t.Fatalf("unrelated book cache affected: %d %v", retained, err)
	}
	if res := request("DELETE", "/api/v1/books/"+pdfID, "owner", ""); res.Code != 204 {
		t.Fatalf("delete: %d %s", res.Code, res.Body)
	}
	if err = db.QueryRow(ctx, `SELECT count(*) FROM drive_media_cache WHERE collection='books' AND library_id=$1`, booklib).Scan(&retained); err != nil || retained != 1 {
		t.Fatalf("removed PDF retained original cache: %d %v", retained, err)
	}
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
