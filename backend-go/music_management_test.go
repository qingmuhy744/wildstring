package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"mime/multipart"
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

func uploadFixtureAudio(t *testing.T, s *server, owner user, library, name string, audio []byte) object {
	t.Helper()
	var body bytes.Buffer
	form := multipart.NewWriter(&body)
	file, err := form.CreateFormFile("file", "song.mp3")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = file.Write(audio); err != nil {
		t.Fatal(err)
	}
	if err = form.WriteField("relative_path", name); err != nil {
		t.Fatal(err)
	}
	if err = form.Close(); err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest("POST", "/api/v1/manage/library/upload?library_id="+library, &body)
	req.Header.Set("Content-Type", form.FormDataContentType())
	w := httptest.NewRecorder()
	if err := s.uploadMusic(w, req, owner); err != nil || w.Code != 200 {
		t.Fatalf("upload %s: %d %v", name, w.Code, err)
	}
	var result object
	if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil {
		t.Fatal(err)
	}
	return result
}

func TestManagerUploadContentMatch(t *testing.T) {
	audio, err := os.ReadFile("../tests/fixtures/audio/playback.mp3")
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name    string
		trashed bool
		want    string
		count   int
	}{
		{"same_library_different_path", false, "duplicate", 1},
		{"trashed_copy_allows_upload", true, "imported", 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, s := isolatedContractServer(t)
			_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES ('owner','owner','x','owner');
				INSERT INTO libraries(id,name) VALUES ('lib','Music');
				INSERT INTO user_library_access(user_id,library_id,role) VALUES ('owner','lib','manager')`)
			if err != nil {
				t.Fatal(err)
			}
			owner := user{ID: "owner", Profile: "owner"}
			upload := func(name string) object { return uploadFixtureAudio(t, s, owner, "lib", name, audio) }
			first := upload("A/song.mp3")
			if first["status"] != "imported" {
				t.Fatal(first)
			}
			if tc.trashed {
				if _, err := s.db.Exec(ctx, "UPDATE tracks SET trashed=true WHERE id=$1", first["id"]); err != nil {
					t.Fatal(err)
				}
				check := fmt.Sprintf(`{"items":[{"relative_path":"A/song.mp3","size_bytes":%d}]}`, len(audio))
				req := httptest.NewRequest("POST", "/api/v1/manage/library/upload/check?library_id=lib", strings.NewReader(check))
				w := httptest.NewRecorder()
				if err := s.checkMusicUploads(w, req, owner); err != nil || !strings.Contains(w.Body.String(), `"existing":[]`) {
					t.Fatal(err, w.Body.String())
				}
			}
			got := upload("B/song.mp3")
			if got["status"] != tc.want || !tc.trashed && (got["id"] != first["id"] || got["target_path"] != first["target_path"]) {
				t.Fatalf("first %v, second %v", first, got)
			}
			var count int
			if err := s.db.QueryRow(ctx, "SELECT count(*) FROM tracks WHERE library_id='lib'").Scan(&count); err != nil || count != tc.count {
				t.Fatal(err, count)
			}
		})
	}
}

func TestMusicSourcesAndGainHTTP(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	schemaName := fmt.Sprintf("music_management_%d", time.Now().UnixNano())
	quoted := pgx.Identifier{schemaName}.Sanitize()
	if _, err := base.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, schema+booksSchema+musicSchema+driveSchema+pluginLyricsSchema+agentNotificationSchema+agentDeliverySchema+agentSchema+agentDraftSchema+agentCoverDraftSchema+sqliteMusicExtrasSchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','user'); INSERT INTO sessions VALUES($1,'owner',now()+interval '1 hour'),($2,'listener',now()+interval '1 hour')`, pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), tokenHash("listener"))
	if err != nil {
		t.Fatal(err)
	}
	source := t.TempDir()
	managed := t.TempDir()
	music := filepath.Join(source, "synthetic.mp3")
	cmd := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-metadata", "title=Fixture", "-metadata", "artist=Tester", "-metadata", "album=Album", "-metadata", "composer=Fixture Composer", "-metadata", "genre=Jazz", "-metadata", "date=2020-03-04", "-metadata", "label=Fixture Label", "-metadata", "musicbrainz_trackid=recording-fixture", "-metadata", "replaygain_track_gain=-6 dB", "-metadata", "replaygain_track_peak=0.8", "-c:a", "libmp3lame", music)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("audio fixture: %v %s", err, out)
	}
	cover, err := os.Create(filepath.Join(source, "COVER.PNG"))
	if err != nil {
		t.Fatal(err)
	}
	img := image.NewRGBA(image.Rect(0, 0, 64, 64))
	img.Set(1, 1, color.RGBA{R: 255, A: 255})
	if err := png.Encode(cover, img); err != nil {
		t.Fatal(err)
	}
	if err := cover.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "synthetic.lrc"), []byte("[00:01.00]Observed lyric"), 0600); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(music)
	if err != nil {
		t.Fatal(err)
	}
	media, err := os.OpenRoot(managed)
	if err != nil {
		t.Fatal(err)
	}
	defer media.Close()
	s := &server{db: db, media: media}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /api/v1/libraries", s.protected(s.createLibrary))
	mux.HandleFunc("GET /api/v1/libraries", s.protected(s.libraries))
	s.registerAgentNotifications(mux)
	s.registerMusicHistory(mux)
	s.registerMusicUpload(mux)
	s.registerSharing(mux)
	s.registerMusicManagement(mux)
	s.registerMusicGain(mux)
	s.registerMusicEdits(mux)
	s.registerMusicFiles(mux)
	s.registerMusicBatch(mux)
	s.registerMusicTrash(mux)
	s.registerMusicIntake(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}", s.protected(s.track))
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))
	mux.HandleFunc("GET /api/v1/tracks/{track}/cover", s.protected(s.cover))
	call := func(method, path, body, who, library string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		if library != "" {
			r.Header.Set("X-Wildstring-Library", library)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	body, _ := json.Marshal(object{"name": "Fixture", "source_roots": []string{source}, "storage_mode": "copy"})
	w := call("POST", "/api/v1/libraries", string(body), "owner", "")
	if w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	var lib struct {
		ManagedRoot string `json:"managed_root"`
		ID          string `json:"id"`
		Sources     []struct {
			Root string `json:"root"`
			ID   string `json:"id"`
		} `json:"sources"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &lib); err != nil || len(lib.Sources) != 1 || lib.Sources[0].Root != source {
		t.Fatal(w.Body.String(), err)
	}
	if !withinMusicPath(managed, lib.ManagedRoot) || lib.ManagedRoot == managed {
		t.Fatal("expected an isolated managed library directory", lib.ManagedRoot)
	}
	managed = lib.ManagedRoot
	w = call("GET", "/api/v1/libraries", "", "owner", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), source) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/overview", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"library_configured":true`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/library/sources", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), lib.Sources[0].ID) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/library/folders?source_id="+lib.Sources[0].ID+"&path=.", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "synthetic.mp3") {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := os.WriteFile(filepath.Join(source, ".hidden.mp3"), []byte("hidden"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "pending.tmp"), []byte("partial"), 0600); err != nil {
		t.Fatal(err)
	}
	preview, _ := json.Marshal(object{"source_id": lib.Sources[0].ID, "path": "."})
	w = call("POST", "/api/v1/manage/library/import/preview", string(preview), "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"count":1`) || !strings.Contains(w.Body.String(), "pending.tmp") || strings.Contains(w.Body.String(), ".hidden.mp3") {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := os.Remove(filepath.Join(source, "pending.tmp")); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/library/import", string(preview), "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	var job struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &job); err != nil {
		t.Fatal(err)
	}
	wake := s.providerWake.subscribe()
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	select {
	case <-wake:
	default:
		t.Fatal("import completed without waking automatic metadata lookup")
	}
	w = call("GET", "/api/v1/manage/jobs/"+job.ID, "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status": "completed"`) && !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	var report struct {
		ImportID string `json:"import_id"`
		ScanID   string `json:"scan_id"`
		Result   struct {
			ID   string
			Scan json.RawMessage
		}
		Import struct{ Counts map[string]int }
		Scan   json.RawMessage
	}
	if err := json.Unmarshal(w.Body.Bytes(), &report); err != nil {
		t.Fatal(err)
	}
	var scan struct {
		ID       string
		Started  time.Time `json:"started_at"`
		Finished time.Time `json:"finished_at"`
		Counts   map[string]int
		Errors   []object
	}
	if err := json.Unmarshal(report.Scan, &scan); err != nil {
		t.Fatal(err)
	}
	if report.ImportID == "" || report.ImportID != report.Result.ID || report.ScanID != scan.ID || scan.ID == "" ||
		!bytes.Equal(report.Result.Scan, report.Scan) || scan.Started.IsZero() || scan.Finished.Before(scan.Started) ||
		scan.Errors == nil || scan.Counts["added"] != 1 || scan.Counts["visited"] != 1 || len(scan.Counts) != 7 ||
		report.Import.Counts["copied"] != 1 || report.Import.Counts["assets_copied"] != 2 || len(report.Import.Counts) != 10 {
		t.Fatalf("incorrect import/scan reports: %s", w.Body.String())
	}
	linked := call("GET", "/api/v1/scans/"+report.ScanID, "", "owner", lib.ID)
	if linked.Code != 200 || !bytes.Equal(bytes.TrimSpace(linked.Body.Bytes()), report.Scan) {
		t.Fatalf("unresolvable scan: %s", linked.Body.String())
	}
	inbox := call("GET", "/api/v1/agent/notifications", "", "owner", "")
	var notifications struct {
		Unread int `json:"unread_count"`
		Items  []struct {
			Event    string `json:"event_type"`
			Trace    string `json:"trace_id"`
			Severity string
			Counts   map[string]int
		}
	}
	if err := json.Unmarshal(inbox.Body.Bytes(), &notifications); err != nil || notifications.Unread != 1 || len(notifications.Items) != 1 {
		t.Fatalf("owner inbox: %s", inbox.Body.String())
	}
	notice := notifications.Items[0]
	if notice.Trace != job.ID || notice.Event != "library.task.completed" || notice.Severity != "info" || notice.Counts["completed"] != 1 || notice.Counts["total"] != 1 {
		t.Fatal(notice)
	}
	inbox = call("GET", "/api/v1/agent/notifications", "", "listener", "")
	if err := json.Unmarshal(inbox.Body.Bytes(), &notifications); err != nil || notifications.Unread != 0 || len(notifications.Items) != 0 {
		t.Fatalf("listener inbox: %s", inbox.Body.String())
	}
	var uploadBody bytes.Buffer
	uploadForm := multipart.NewWriter(&uploadBody)
	uploadFile, err := uploadForm.CreateFormFile("file", "sample.wav")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = uploadFile.Write([]byte("synthetic")); err != nil {
		t.Fatal(err)
	}
	if err = uploadForm.Close(); err != nil {
		t.Fatal(err)
	}
	uploadReq := httptest.NewRequest("POST", "/api/v1/manage/library/upload", &uploadBody)
	uploadReq.Header.Set("Content-Type", uploadForm.FormDataContentType())
	uploadReq.Header.Set("X-Wildstring-Client", "web")
	uploadReq.Header.Set("X-Wildstring-Library", lib.ID)
	uploadReq.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	uploadResult := httptest.NewRecorder()
	mux.ServeHTTP(uploadResult, uploadReq)
	if uploadResult.Code != 400 || !strings.Contains(uploadResult.Body.String(), "unsupported_audio_format: .wav") {
		t.Fatal("WAV upload", uploadResult.Code, uploadResult.Body.String())
	}
	var track, path string
	if err := db.QueryRow(ctx, "SELECT id,relative_path FROM tracks WHERE library_id=$1", lib.ID).Scan(&track, &path); err != nil {
		t.Fatal(err)
	}
	duplicateDir := filepath.Join(source, "duplicate")
	if err := os.Mkdir(duplicateDir, 0700); err != nil {
		t.Fatal(err)
	}
	duplicatePath := filepath.Join(duplicateDir, "same.mp3")
	if err := os.WriteFile(duplicatePath, original, 0600); err != nil {
		t.Fatal(err)
	}
	duplicateRequest, _ := json.Marshal(object{"source_id": lib.Sources[0].ID, "path": "duplicate"})
	w = call("POST", "/api/v1/manage/library/import", string(duplicateRequest), "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal("duplicate job", w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var duplicateTrack string
	var duplicateCount int
	if err := db.QueryRow(ctx, `SELECT track_id FROM music_source_files WHERE source_id=$1 AND path='duplicate/same.mp3'`, lib.Sources[0].ID).Scan(&duplicateTrack); err != nil || duplicateTrack != track {
		t.Fatal("duplicate mapping", duplicateTrack, err)
	}
	if err := db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE library_id=$1`, lib.ID).Scan(&duplicateCount); err != nil || duplicateCount != 1 {
		t.Fatal("duplicate catalog rows", duplicateCount, err)
	}
	if err := os.Remove(duplicatePath); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/jobs", `{"kind":"scan","full":true}`, "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal("duplicate removal scan", w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/tracks/"+track, "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("duplicate removal affected track", w.Code, w.Body.String())
	}
	expectedPath := filepath.Join("imported", importID(lib.ID), "Tester", "Album", "CD01", "未编号 - Fixture.mp3")
	if path != expectedPath {
		t.Fatalf("new import not organized: got %q want %q", path, expectedPath)
	}
	// Streaming upload accepts the file part before trailing text fields and handles duplicates.
	var streamBody bytes.Buffer
	streamForm := multipart.NewWriter(&streamBody)
	streamPart, err := streamForm.CreateFormFile("file", "streamed.mp3")
	if err != nil {
		t.Fatal(err)
	}
	// Use different content from the file already imported by the scanner.
	streamAudio := append(bytes.Clone(original), 0)
	if _, err = streamPart.Write(streamAudio); err != nil {
		t.Fatal(err)
	}
	if err = streamForm.WriteField("relative_path", "Streamed/Track.mp3"); err != nil {
		t.Fatal(err)
	}
	if err = streamForm.WriteField("override_artist", "Stream Artist"); err != nil {
		t.Fatal(err)
	}
	if err = streamForm.Close(); err != nil {
		t.Fatal(err)
	}
	sendStream := func(raw []byte) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", "/api/v1/manage/library/upload?library_id="+lib.ID, bytes.NewReader(raw))
		req.Header.Set("Content-Type", streamForm.FormDataContentType())
		req.Header.Set("X-Wildstring-Client", "web")
		req.Header.Set("X-Wildstring-Library", lib.ID)
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)
		return rec
	}
	firstStream := sendStream(streamBody.Bytes())
	if firstStream.Code != 200 || !strings.Contains(firstStream.Body.String(), `"status":"imported"`) {
		t.Fatal("streaming upload first", firstStream.Code, firstStream.Body.String())
	}
	secondStream := sendStream(streamBody.Bytes())
	if secondStream.Code != 200 || !strings.Contains(secondStream.Body.String(), `"status":"duplicate"`) {
		t.Fatal("streaming upload duplicate", secondStream.Code, secondStream.Body.String())
	}
	// Pre-flight dedup check matches existing web-upload tracks by path, size, and managed file presence.
	checkBody, _ := json.Marshal(object{
		"items": []object{
			{"relative_path": "Streamed/Track.mp3", "size_bytes": len(streamAudio)},
			{"relative_path": "Streamed/Track.mp3", "size_bytes": len(streamAudio) + 1},
			{"relative_path": "Streamed/Missing.mp3", "size_bytes": len(streamAudio)},
		},
	})
	w = call("POST", "/api/v1/manage/library/upload/check?library_id="+lib.ID, string(checkBody), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("upload check status", w.Code, w.Body.String())
	}
	var checkResp struct {
		Existing []string `json:"existing"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &checkResp); err != nil {
		t.Fatal(err)
	}
	if len(checkResp.Existing) != 1 || checkResp.Existing[0] != "Streamed/Track.mp3" {
		t.Fatalf("upload check mismatch: got %v want [Streamed/Track.mp3]", checkResp.Existing)
	}
	// Non-manager account cannot run upload check.
	w = call("POST", "/api/v1/manage/library/upload/check?library_id="+lib.ID, string(checkBody), "listener", lib.ID)
	if w.Code != 403 {
		t.Fatal("upload check non-manager", w.Code, w.Body.String())
	}
	// Exceeding the batch cap returns 422.
	tooMany := make([]object, 2001)
	for i := range tooMany {
		tooMany[i] = object{"relative_path": fmt.Sprintf("Batch/%d.mp3", i), "size_bytes": 100}
	}
	tooManyBody, _ := json.Marshal(object{"items": tooMany})
	w = call("POST", "/api/v1/manage/library/upload/check?library_id="+lib.ID, string(tooManyBody), "owner", lib.ID)
	if w.Code != 422 {
		t.Fatal("upload check limit", w.Code, w.Body.String())
	}
	// Missing managed copy on disk must not be reported as existing.
	streamedID := importID(lib.ID, "web-upload", "Streamed/Track.mp3")
	var streamedRel string
	if err := db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE id=$1", streamedID).Scan(&streamedRel); err != nil {
		t.Fatal(err)
	}
	streamedAbs := filepath.Join(managed, streamedRel)
	streamedBackup := streamedAbs + ".bak"
	if err := os.Rename(streamedAbs, streamedBackup); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/library/upload/check?library_id="+lib.ID, string(checkBody), "owner", lib.ID)
	_ = os.Rename(streamedBackup, streamedAbs)
	if w.Code != 200 {
		t.Fatal("upload check missing file status", w.Code, w.Body.String())
	}
	if err := json.Unmarshal(w.Body.Bytes(), &checkResp); err != nil {
		t.Fatal(err)
	}
	if len(checkResp.Existing) != 0 {
		t.Fatalf("upload check should ignore missing managed copy: got %v", checkResp.Existing)
	}
	var oversizeBody bytes.Buffer
	oversizeForm := multipart.NewWriter(&oversizeBody)
	oversizeLyrics, err := oversizeForm.CreateFormFile("lyrics", "Track.lrc")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = oversizeLyrics.Write(bytes.Repeat([]byte("a"), (512<<10)+1)); err != nil {
		t.Fatal(err)
	}
	if err = oversizeForm.Close(); err != nil {
		t.Fatal(err)
	}
	oversizeReq := httptest.NewRequest("POST", "/api/v1/manage/library/upload?library_id="+lib.ID, &oversizeBody)
	oversizeReq.Header.Set("Content-Type", oversizeForm.FormDataContentType())
	oversizeReq.Header.Set("X-Wildstring-Client", "web")
	oversizeReq.Header.Set("X-Wildstring-Library", lib.ID)
	oversizeReq.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	oversizeRes := httptest.NewRecorder()
	mux.ServeHTTP(oversizeRes, oversizeReq)
	if oversizeRes.Code != 413 {
		t.Fatal("oversize sidecar upload", oversizeRes.Code, oversizeRes.Body.String())
	}
	if matches, _ := filepath.Glob(filepath.Join(s.media.Name(), "wildstring-upload-*")); len(matches) != 0 {
		t.Fatal("leftover streaming temp dir", matches)
	}
	var details map[string]any
	if err := db.QueryRow(ctx, `SELECT metadata FROM tracks WHERE id=$1`, track).Scan(&details); err != nil {
		t.Fatal(err)
	}
	if details["release_date"] != "2020-03-04" || !strings.Contains(fmt.Sprint(details["composers"]), "Fixture Composer") || !strings.Contains(fmt.Sprint(details["genres"]), "Jazz") || !strings.Contains(fmt.Sprint(details["external_ids"]), "recording-fixture") {
		t.Fatal("extended tags", details)
	}
	copyBefore, err := os.ReadFile(filepath.Join(managed, path))
	if err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/cover?size=96", "", "owner", lib.ID)
	if w.Code != 200 || w.Header().Get("Content-Type") != "image/jpeg" || w.Header().Get("ETag") == "" {
		t.Fatal(w.Code, w.Header(), w.Body.String())
	}
	sidecar := strings.TrimSuffix(filepath.Join(managed, path), filepath.Ext(path)) + ".lrc"
	if data, err := os.ReadFile(sidecar); err != nil || string(data) != "[00:01.00]Observed lyric" {
		t.Fatal("managed lyric sidecar", err)
	}
	folderBody, _ := json.Marshal(object{"parent_path": source, "name": "forbidden"})
	w = call("POST", "/api/v1/libraries/folders", string(folderBody), "owner", lib.ID)
	if w.Code != 403 {
		t.Fatal(w.Code, w.Body.String())
	}
	folderBody, _ = json.Marshal(object{"parent_path": managed, "name": "new-folder"})
	w = call("POST", "/api/v1/libraries/folders", string(folderBody), "owner", lib.ID)
	if w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := db.Exec(ctx, "INSERT INTO user_library_access VALUES('listener',$1)", lib.ID); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/file-info", "", "listener", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"absolute_path":null`) || strings.Contains(w.Body.String(), source) {
		t.Fatal(w.Code, w.Body.String())
	}
	metadataPath := "/api/v1/manage/tracks/" + track + "/metadata"
	w = call("GET", metadataPath, "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"Fixture"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", metadataPath, `{"version":1,"overrides":{"title":"Renamed","artists":["New Artist"],"label":null,"catalog_number":null}}`, "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"Renamed"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	// Explicit metadata clears must not send null to older Android players.
	w = call("GET", "/api/v1/tracks/"+track, "", "owner", lib.ID)
	var playback object
	if err := json.Unmarshal(w.Body.Bytes(), &playback); err != nil || playback["label"] != "" || playback["catalog_number"] != "" {
		t.Fatalf("cleared release fields in playback: %s", w.Body.String())
	}
	w = call("PUT", metadataPath, `{"version":1,"overrides":{}}`, "owner", lib.ID)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", metadataPath, `{"version":2,"overrides":{}}`, "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"Fixture"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	lyricPath := "/api/v1/manage/tracks/" + track + "/lyrics"
	w = call("GET", lyricPath, "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Observed lyric") {
		t.Fatal(w.Code, w.Body.String())
	}
	var lyrics struct {
		Version     int    `json:"version"`
		FileVersion string `json:"file_version"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &lyrics); err != nil {
		t.Fatal(err)
	}
	lyricBody, _ := json.Marshal(object{"version": lyrics.Version, "file_version": lyrics.FileVersion, "text": "[00:01.00]Changed lyric"})
	w = call("PUT", lyricPath, string(lyricBody), "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Changed lyric") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/tracks/"+track+"/lyrics", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Changed lyric") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", lyricPath, string(lyricBody), "owner", lib.ID)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	lyricBody, _ = json.Marshal(object{"version": 2, "file_version": lyrics.FileVersion, "text": nil})
	w = call("PUT", lyricPath, string(lyricBody), "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Observed lyric") {
		t.Fatal(w.Code, w.Body.String())
	}
	var albumID string
	if err := db.QueryRow(ctx, "SELECT metadata->>'album_id' FROM tracks WHERE id=$1", track).Scan(&albumID); err != nil {
		t.Fatal(err)
	}
	albumPath := "/api/v1/manage/metadata/albums?album_id=" + albumID
	w = call("GET", albumPath, "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var album struct {
		Membership string `json:"membership"`
		Tracks     []struct {
			ID      string `json:"track_id"`
			Version int    `json:"metadata_version"`
		} `json:"tracks"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &album); err != nil || len(album.Tracks) != 1 {
		t.Fatal(w.Body.String(), err)
	}
	batchBody, _ := json.Marshal(object{"album_id": albumID, "tracks": []object{{"track_id": track, "version": album.Tracks[0].Version - 1}}, "overrides": object{"album": "Revised Album"}})
	w = call("PUT", "/api/v1/manage/metadata/albums", string(batchBody), "owner", lib.ID)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	batchBody, _ = json.Marshal(object{"album_id": albumID, "tracks": []object{{"track_id": track, "version": album.Tracks[0].Version}}, "overrides": object{"album": "Revised Album"}})
	w = call("PUT", "/api/v1/manage/metadata/albums", string(batchBody), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var batchResult struct {
		AlbumID    string `json:"album_id"`
		Membership string `json:"destination_membership"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &batchResult); err != nil || batchResult.AlbumID == "" || batchResult.Membership == "" {
		t.Fatal(w.Body.String(), err)
	}
	coverBefore := new(string)
	if err := db.QueryRow(ctx, "SELECT cover_path FROM tracks WHERE id=$1", track).Scan(coverBefore); err != nil {
		t.Fatal(err)
	}
	buf := &bytes.Buffer{}
	form := multipart.NewWriter(buf)
	part, err := form.CreateFormFile("file", "cover.png")
	if err != nil {
		t.Fatal(err)
	}
	newImg := image.NewRGBA(image.Rect(0, 0, 48, 48))
	newImg.Set(1, 1, color.RGBA{B: 255, A: 255})
	if err := png.Encode(part, newImg); err != nil {
		t.Fatal(err)
	}
	_ = form.WriteField("save_sidecar", "false")
	_ = form.WriteField("expected_membership", batchResult.Membership)
	if err := form.Close(); err != nil {
		t.Fatal(err)
	}
	coverURL := "/api/v1/manage/albums/" + batchResult.AlbumID + "/cover"
	checkCoverUpdate := func(response *httptest.ResponseRecorder) string {
		t.Helper()
		var result struct {
			Covers map[string]string `json:"covers"`
		}
		if err := json.Unmarshal(response.Body.Bytes(), &result); err != nil || result.Covers[track] == "" {
			t.Fatal("missing changed cover", response.Body.String(), err)
		}
		current := call("GET", "/api/v1/tracks/"+track, "", "owner", lib.ID)
		var item object
		if err := json.Unmarshal(current.Body.Bytes(), &item); err != nil || item["cover_id"] != result.Covers[track] {
			t.Fatal("cover update does not match catalog", current.Body.String(), err)
		}
		return result.Covers[track]
	}
	req := httptest.NewRequest("POST", coverURL, buf)
	req.Header.Set("Content-Type", form.FormDataContentType())
	req.Header.Set("X-Wildstring-Client", "web")
	req.Header.Set("X-Wildstring-Library", lib.ID)
	req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
	w = httptest.NewRecorder()
	mux.ServeHTTP(w, req)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var coverAfter string
	uploaded := checkCoverUpdate(w)
	if err := db.QueryRow(ctx, "SELECT cover_path FROM tracks WHERE id=$1", track).Scan(&coverAfter); err != nil || coverAfter == *coverBefore {
		t.Fatal("cover not updated", err)
	}
	w = call("DELETE", coverURL+"?expected_membership=stale", "", "owner", lib.ID)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("DELETE", coverURL+"?expected_membership="+batchResult.Membership, "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := db.QueryRow(ctx, "SELECT cover_path FROM tracks WHERE id=$1", track).Scan(&coverAfter); err != nil || coverAfter != *coverBefore {
		t.Fatal("original cover not restored", err)
	}
	if checkCoverUpdate(w) == uploaded {
		t.Fatal("deleting the album override retained the uploaded cover ID")
	}
	w = call("POST", "/api/v1/manage/tracks/"+track+"/reorganize-file", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var move struct {
		Changed bool   `json:"changed"`
		NewPath string `json:"new_path"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &move); err != nil || !move.Changed {
		t.Fatal(w.Body.String(), err)
	}
	if _, err := os.Stat(filepath.Join(managed, path)); !os.IsNotExist(err) {
		t.Fatal("old managed file still exists", err)
	}
	path = move.NewPath
	sidecar = strings.TrimSuffix(filepath.Join(managed, path), filepath.Ext(path)) + ".lrc"
	if data, err := os.ReadFile(sidecar); err != nil || string(data) != "[00:01.00]Observed lyric" {
		t.Fatal("moved lyric sidecar", err)
	}
	w = call("POST", "/api/v1/manage/tracks/"+track+"/reorganize-file", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"changed":false`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", lyricPath, "", "owner", lib.ID)
	if err := json.Unmarshal(w.Body.Bytes(), &lyrics); err != nil {
		t.Fatal(err)
	}
	lyricBody, _ = json.Marshal(object{"version": lyrics.Version, "file_version": lyrics.FileVersion, "text": "[00:01.00]User lyric"})
	w = call("PUT", lyricPath, string(lyricBody), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	managedAudio := filepath.Join(managed, path)
	replacement := filepath.Join(filepath.Dir(managedAudio), ".replacement.mp3")
	cmd = exec.Command("ffmpeg", "-v", "error", "-i", managedAudio, "-c:a", "copy", "-metadata", "title=File changed", "-metadata", "composer=New Composer", replacement)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("replace managed fixture: %v %s", err, out)
	}
	if err := os.Rename(replacement, managedAudio); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(sidecar, []byte("[00:01.00]New observed lyric"), 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/jobs", `{"kind":"scan","full":true}`, "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	w = call("GET", metadataPath, "", "owner", lib.ID)
	if !strings.Contains(w.Body.String(), "New Composer") {
		t.Fatal("extended rescan", w.Body.String())
	}
	if w.Code != 200 || !strings.Contains(w.Body.String(), "File changed") || !strings.Contains(w.Body.String(), "Revised Album") {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", lyricPath, "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "User lyric") || !strings.Contains(w.Body.String(), "New observed lyric") {
		t.Fatal(w.Code, w.Body.String())
	}
	copyBefore, err = os.ReadFile(managedAudio)
	if err != nil {
		t.Fatal(err)
	}
	if sourceData, err := os.ReadFile(music); err != nil || !bytes.Equal(sourceData, original) {
		t.Fatal("scan touched source", err)
	}
	gainPath := "/api/v1/tracks/" + track + "/playback-gain"
	w = call("GET", gainPath, "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", "/api/v1/playback/gain-settings", `{"version":0,"mode":"track","preamp_db":0,"prevent_clipping":true}`, "owner", "")
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("PUT", gainPath, `{"version":0,"scope":"track","gain_db":12}`, "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var gain struct {
		Factor    float64 `json:"factor"`
		Limited   bool    `json:"limited"`
		PeakKnown bool    `json:"peak_known"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &gain); err != nil || !gain.Limited || !gain.PeakKnown || gain.Factor < 1.24 || gain.Factor > 1.26 {
		t.Fatal(w.Body.String(), err)
	}
	w = call("PUT", gainPath, `{"version":0,"scope":"track","gain_db":2}`, "owner", lib.ID)
	if w.Code != 409 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/manage/tracks/"+track+"/analyze-loudness", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := s.workMusicLoudness(ctx); err != nil {
		t.Fatal(err)
	}
	var state string
	if err := db.QueryRow(ctx, "SELECT status FROM music_loudness WHERE track_id=$1", track).Scan(&state); err != nil || state != "completed" {
		t.Fatal(state, err)
	}
	if err := os.WriteFile(music, []byte("changed source"), 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/jobs", `{"kind":"import","full":false}`, "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var status string
	if err := db.QueryRow(ctx, "SELECT status FROM music_jobs ORDER BY created_at DESC LIMIT 1").Scan(&status); err != nil || status != "completed_with_errors" {
		t.Fatal(status, err)
	}
	inbox = call("GET", "/api/v1/agent/notifications", "", "owner", "")
	if err := json.Unmarshal(inbox.Body.Bytes(), &notifications); err != nil || len(notifications.Items) < 1 ||
		notifications.Items[0].Severity != "warning" || notifications.Items[0].Counts["completed"] != 0 || notifications.Items[0].Counts["total"] != 1 {
		t.Fatalf("conflict notification: %s", inbox.Body.String())
	}
	copyAfter, err := os.ReadFile(filepath.Join(managed, path))
	if err != nil || string(copyAfter) != string(copyBefore) {
		t.Fatal("managed copy changed", err)
	}
	if len(original) == 0 {
		t.Fatal("source fixture missing")
	}
	// Discovery remains disabled until explicitly enabled and does not publish unstable files.
	if err := os.WriteFile(filepath.Join(source, "new.mp3"), append(bytes.Clone(original), 1), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	var queued int
	if err := db.QueryRow(ctx, "SELECT count(*) FROM music_jobs WHERE status='queued'").Scan(&queued); err != nil || queued != 0 {
		t.Fatal("disabled discovery queued import", queued, err)
	}
	w = call("PUT", "/api/v1/manage/intake/settings", `{"version":1,"enabled":true,"interval_seconds":15,"stable_seconds":5}`, "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := os.WriteFile(filepath.Join(source, ".new.mp3.part"), []byte("partial"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "UPDATE music_source_files SET observed_at=now()-interval '6 seconds' WHERE path='new.mp3'; UPDATE music_sources SET watch_checked=NULL"); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, "SELECT count(*) FROM music_jobs WHERE status='queued'").Scan(&queued); err != nil || queued != 0 {
		t.Fatal("incomplete download queued", queued, err)
	}
	if err := os.Remove(filepath.Join(source, ".new.mp3.part")); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "UPDATE music_sources SET watch_checked=NULL"); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "UPDATE music_source_files SET observed_at=now()-interval '6 seconds' WHERE path='new.mp3'; UPDATE music_sources SET watch_checked=NULL"); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, "SELECT count(*) FROM music_jobs WHERE status='queued'").Scan(&queued); err != nil || queued != 1 {
		t.Fatal("stable source not queued", queued, err)
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var count int
	// Scanner source, distinct streaming upload, and the watched file.
	var watched bool
	if err := db.QueryRow(ctx, "SELECT count(*),bool_or(id=$2) FROM tracks WHERE library_id=$1", lib.ID, importID(lib.ID, source, "new.mp3")).Scan(&count, &watched); err != nil || count != 3 || !watched {
		t.Fatal("watch did not import new file", count, err)
	}
	if _, err := db.Exec(ctx, "UPDATE music_sources SET watch_enabled=false WHERE id=$1", lib.Sources[0].ID); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "paused.mp3"), original, 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, "SELECT count(*) FROM music_jobs WHERE status='queued'").Scan(&queued); err != nil || queued != 0 {
		t.Fatal("paused source queued import", queued, err)
	}
	untagged := filepath.Join(source, "untagged.mp3")
	cmd = exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=600:duration=1", "-c:a", "libmp3lame", untagged)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("untagged fixture: %v %s", err, out)
	}
	beforeReview, err := os.ReadFile(untagged)
	if err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/jobs", `{"kind":"import","full":false}`, "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/manage/intake/items", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "missing_artists") {
		t.Fatal(w.Code, w.Body.String())
	}
	var intake struct {
		Items []struct {
			ID         string `json:"id"`
			Version    int    `json:"version"`
			State      string `json:"state"`
			CanApprove bool   `json:"can_approve"`
		} `json:"items"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &intake); err != nil {
		t.Fatal(err)
	}
	var reviewID string
	var reviewVersion int
	for _, item := range intake.Items {
		if item.State == "review" && item.CanApprove {
			reviewID = item.ID
			reviewVersion = item.Version
		}
	}
	if reviewID == "" {
		t.Fatal(w.Body.String())
	}
	approvePath := "/api/v1/manage/intake/items/" + reviewID + "/approve"
	bad, _ := json.Marshal(object{"version": reviewVersion, "overrides": object{"title": "Reviewed"}})
	w = call("POST", approvePath, string(bad), "owner", lib.ID)
	if w.Code != 422 {
		t.Fatal(w.Code, w.Body.String())
	}
	approved, _ := json.Marshal(object{"version": reviewVersion, "overrides": object{"title": "Reviewed", "artists": []string{"Reviewer"}, "album": "Reviewed Album", "album_artists": []string{"Reviewer"}}})
	w = call("POST", approvePath, string(approved), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	reviewTrack := importID(lib.ID, source, "untagged.mp3")
	var reviewedTitle string
	if err := db.QueryRow(ctx, "SELECT metadata->>'title' FROM tracks WHERE id=$1", reviewTrack).Scan(&reviewedTitle); err != nil || reviewedTitle != "Reviewed" {
		t.Fatal("approved track missing", reviewedTitle, err)
	}
	var overrideTitle string
	if err := db.QueryRow(ctx, "SELECT overrides->>'title' FROM music_metadata WHERE track_id=$1", reviewTrack).Scan(&overrideTitle); err != nil || overrideTitle != "Reviewed" {
		t.Fatal("approved overrides missing", err)
	}
	afterReview, err := os.ReadFile(untagged)
	if err != nil || !bytes.Equal(beforeReview, afterReview) {
		t.Fatal("review changed source", err)
	}
	trashURL := "/api/v1/manage/albums/" + batchResult.AlbumID + "/trash"
	w = call("POST", trashURL, "", "listener", lib.ID)
	if w.Code != 403 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", trashURL, "", "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	var trashed struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &trashed); err != nil || trashed.ID == "" {
		t.Fatal(w.Body.String(), err)
	}
	w = call("GET", "/api/v1/tracks/"+track, "", "owner", lib.ID)
	if w.Code != 404 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := os.Stat(filepath.Join(managed, path)); !os.IsNotExist(err) {
		t.Fatal("managed file not moved to trash", err)
	}
	w = call("POST", "/api/v1/manage/library/trash/"+trashed.ID+"/restore", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/tracks/"+track, "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if data, err := os.ReadFile(filepath.Join(managed, path)); err != nil || !bytes.Equal(data, copyBefore) {
		t.Fatal("restore failed", err)
	}
	w = call("POST", trashURL, "", "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	if err := json.Unmarshal(w.Body.Bytes(), &trashed); err != nil {
		t.Fatal(err)
	}
	w = call("DELETE", "/api/v1/manage/library/trash/"+trashed.ID, "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := os.Stat(music); err != nil {
		t.Fatal("source removed", err)
	}
	t.Run("member can add one track but cannot replace anything", func(t *testing.T) {
		memberPath := "/api/v1/sharing/music/" + lib.ID + "/members"
		change := func(who string, enabled bool, expected int) {
			t.Helper()
			res := call("PUT", memberPath+"/listener", fmt.Sprintf(`{"role":%q}`, map[bool]string{true: "contributor", false: "viewer"}[enabled]), who, "")
			if res.Code != expected {
				t.Fatal(res.Code, res.Body.String())
			}
		}
		upload := func(name string, data []byte, library string, want int, fields ...string) {
			t.Helper()
			var body bytes.Buffer
			form := multipart.NewWriter(&body)
			for _, field := range fields {
				if err := form.WriteField(field, "music.mp3"); err != nil {
					t.Fatal(err)
				}
			}
			item, err := form.CreateFormFile("file", name)
			if err != nil {
				t.Fatal(err)
			}
			if _, err = item.Write(data); err != nil {
				t.Fatal(err)
			}
			if err = form.Close(); err != nil {
				t.Fatal(err)
			}
			req := httptest.NewRequest("POST", "/api/v1/manage/library/upload", &body)
			req.Header.Set("Content-Type", form.FormDataContentType())
			req.Header.Set("X-Wildstring-Client", "web")
			req.Header.Set("X-Wildstring-Library", library)
			req.AddCookie(&http.Cookie{Name: cookieName, Value: "listener"})
			res := httptest.NewRecorder()
			mux.ServeHTTP(res, req)
			if res.Code != want {
				t.Fatalf("upload %s: got %d, want %d: %s", name, res.Code, want, res.Body.String())
			}
		}
		data, err := os.ReadFile("../tests/fixtures/audio/playback.mp3")
		if err != nil {
			t.Fatal(err)
		}
		change("listener", true, 403)
		upload("family.mp3", data, lib.ID, 403)
		change("owner", true, 200)
		if res := call("GET", memberPath, "", "owner", ""); res.Code != 200 || !strings.Contains(res.Body.String(), `"role":"contributor"`) {
			t.Fatal(res.Code, res.Body.String())
		}
		upload("family.mp3", data, "all", 422)
		upload("family.mp3", data, "missing", 403)
		upload("family.lrc", data, lib.ID, 403)
		for _, field := range []string{"relative_path", "override_artist", "override_album"} {
			upload("family.mp3", data, lib.ID, 403, field)
		}
		upload("family.mp3", data, lib.ID, 200)
		upload("Family.mp3", append(bytes.Clone(data), 0), lib.ID, 202)
		upload("renamed.mp3", data, lib.ID, 200)
		change("owner", false, 200)
		upload("another.mp3", data, lib.ID, 403)
	})
	w = call("DELETE", "/api/v1/libraries/"+lib.ID, "", "owner", lib.ID)
	if w.Code != 204 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := os.Stat(music); err != nil {
		t.Fatal("library deletion removed source", err)
	}
	if _, err := os.Stat(filepath.Join(managed, "new-folder")); err != nil {
		t.Fatal("library deletion removed unrelated data", err)
	}
}

func TestMusicCLIStorage(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	audio, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence.flac"))
	if err != nil {
		t.Fatal(err)
	}
	for _, mode := range []string{"copy", "hardlink"} {
		t.Run(mode, func(t *testing.T) {
			source, managed := t.TempDir(), t.TempDir()
			original := filepath.Join(source, "track.flac")
			if err := os.WriteFile(original, audio, 0400); err != nil {
				t.Fatal(err)
			}
			if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES($1,$1);
				INSERT INTO music_library_storage(library_id,managed_root,mode) VALUES($1,$2,$1);
				INSERT INTO music_sources(id,library_id,root) VALUES($1,$1,$3)`,
				pgx.QueryExecModeSimpleProtocol, mode, managed, source); err != nil {
				t.Fatal(err)
			}
			for range 2 {
				if err := importMusic(ctx, s.db, s.media.Name(), mode, source); err != nil {
					t.Fatal(err)
				}
			}
			var path string
			if err := s.db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE library_id=$1", mode).Scan(&path); err != nil {
				t.Fatal(err)
			}
			src, err := os.Stat(original)
			if err != nil {
				t.Fatal(err)
			}
			dst, err := os.Stat(filepath.Join(managed, path))
			if err != nil || os.SameFile(src, dst) != (mode == "hardlink") {
				t.Fatal("wrong managed file or storage mode", err)
			}
			if _, err := s.media.Stat(path); !os.IsNotExist(err) {
				t.Fatal("file in default storage", err)
			}
		})
	}
}

func TestMusicCLIStorageBoundaries(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	managed := t.TempDir()
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('local','Local'),('drive','Drive');
		INSERT INTO music_library_storage(library_id,managed_root) VALUES('local',$1);
		INSERT INTO drive_accounts(id,name,scope_mode,client_id) VALUES('account','Account','drive.file','fixture');
		INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name) VALUES('drive','account','folder','Folder')`,
		pgx.QueryExecModeSimpleProtocol, managed); err != nil {
		t.Fatal(err)
	}
	if err := importMusic(ctx, s.db, s.media.Name(), "local", managed); err == nil {
		t.Error("accepted the managed directory as an import source")
	}
	if err := importMusic(ctx, s.db, s.media.Name(), "drive", t.TempDir()); err == nil {
		t.Error("accepted a local import into a Drive library")
	}
}

func TestMusicHardlinkStorage(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	schemaName := fmt.Sprintf("music_management_%d", time.Now().UnixNano())
	quoted := pgx.Identifier{schemaName}.Sanitize()
	if _, err := base.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, schema+booksSchema+musicSchema+driveSchema+pluginLyricsSchema+agentNotificationSchema+agentDeliverySchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','user'); INSERT INTO sessions VALUES($1,'owner',now()+interval '1 hour'),($2,'listener',now()+interval '1 hour')`, pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), tokenHash("listener"))
	if err != nil {
		t.Fatal(err)
	}
	source := t.TempDir()
	managed := t.TempDir()
	mediaDir := t.TempDir()
	music := filepath.Join(source, "synthetic.mp3")
	cmd := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-metadata", "title=Fixture", "-metadata", "artist=Tester", "-metadata", "album=Album", "-metadata", "replaygain_track_gain=-6 dB", "-metadata", "replaygain_track_peak=0.8", "-c:a", "libmp3lame", music)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("audio fixture: %v %s", err, out)
	}
	cover, err := os.Create(filepath.Join(source, "COVER.PNG"))
	if err != nil {
		t.Fatal(err)
	}
	img := image.NewRGBA(image.Rect(0, 0, 64, 64))
	img.Set(1, 1, color.RGBA{R: 255, A: 255})
	if err := png.Encode(cover, img); err != nil {
		t.Fatal(err)
	}
	if err := cover.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "synthetic.lrc"), []byte("[00:01.00]Observed lyric"), 0600); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(music)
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
	mux.HandleFunc("POST /api/v1/libraries", s.protected(s.createLibrary))
	mux.HandleFunc("GET /api/v1/libraries", s.protected(s.libraries))
	s.registerMusicUpload(mux)
	s.registerMusicManagement(mux)
	s.registerMusicMigrations(mux)
	s.registerMusicRebind(mux)
	s.registerMusicGain(mux)
	s.registerMusicEdits(mux)
	s.registerMusicFiles(mux)
	s.registerMusicBatch(mux)
	s.registerMusicTrash(mux)
	s.registerMusicIntake(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(s.stream))
	mux.HandleFunc("GET /api/v1/tracks/{track}", s.protected(s.track))
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))
	mux.HandleFunc("GET /api/v1/tracks/{track}/cover", s.protected(s.cover))
	call := func(method, path, body, who, library string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		if library != "" {
			r.Header.Set("X-Wildstring-Library", library)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	body, _ := json.Marshal(object{"name": "Fixture", "source_roots": []string{source}, "storage_mode": "hardlink", "managed_root": managed})
	w := call("POST", "/api/v1/libraries", string(body), "owner", "")
	if w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	var lib struct {
		ID      string `json:"id"`
		Sources []struct {
			Root string `json:"root"`
			ID   string `json:"id"`
		} `json:"sources"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &lib); err != nil || len(lib.Sources) != 1 || lib.Sources[0].Root != source {
		t.Fatal(w.Body.String(), err)
	}
	w = call("GET", "/api/v1/libraries", "", "owner", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), source) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/overview", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"library_configured":true`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/library/sources", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), lib.Sources[0].ID) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/library/folders?source_id="+lib.Sources[0].ID+"&path=.", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "synthetic.mp3") {
		t.Fatal(w.Code, w.Body.String())
	}
	preview, _ := json.Marshal(object{"source_id": lib.Sources[0].ID, "path": "."})
	w = call("POST", "/api/v1/manage/library/import/preview", string(preview), "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"count":1`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/manage/library/import", string(preview), "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	var job struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &job); err != nil {
		t.Fatal(err)
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/manage/jobs/"+job.ID, "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status": "completed"`) && !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	var track, path string
	if err := db.QueryRow(ctx, "SELECT id,relative_path FROM tracks WHERE library_id=$1", lib.ID).Scan(&track, &path); err != nil {
		t.Fatal(err)
	}

	sourceInfo, err := os.Stat(music)
	if err != nil {
		t.Fatal(err)
	}
	managedInfo, err := os.Stat(filepath.Join(managed, path))
	if err != nil || !os.SameFile(sourceInfo, managedInfo) {
		t.Fatal("hardlink missing", err)
	}
	if _, err := os.Stat(filepath.Join(mediaDir, path)); !os.IsNotExist(err) {
		t.Fatal("file in default storage", err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/stream", "", "owner", lib.ID)
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), original) {
		t.Fatal("stream", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/tracks/"+track+"/cover?size=96", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("cover", w.Code, w.Body.String())
	}
	w = call("PUT", "/api/v1/manage/tracks/"+track+"/metadata", `{"version":1,"overrides":{"title":"Updated"}}`, "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("metadata", w.Code, w.Body.String())
	}
	manifest := filepath.Join(managed, musicAlbumFolder(path), portableDir, "manifest.json")
	if data, err := os.ReadFile(manifest); err != nil || !bytes.Contains(data, []byte("Updated")) {
		t.Fatal("manifest", err)
	}
	w = call("POST", "/api/v1/manage/tracks/"+track+"/reorganize-file", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("reorganize", w.Code, w.Body.String())
	}
	var move struct {
		NewPath string `json:"new_path"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &move); err != nil || move.NewPath == "" {
		t.Fatal(err, w.Body.String())
	}
	path = move.NewPath
	managedInfo, err = os.Stat(filepath.Join(managed, path))
	if err != nil || !os.SameFile(sourceInfo, managedInfo) {
		t.Fatal("reorganized inode", err)
	}
	var album string
	if err := db.QueryRow(ctx, "SELECT metadata->>'album_id' FROM tracks WHERE id=$1", track).Scan(&album); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/albums/"+album+"/trash", "", "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal("trash", w.Code, w.Body.String())
	}
	var trash struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &trash); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(managed, path)); !os.IsNotExist(err) {
		t.Fatal("trash did not move file", err)
	}
	w = call("POST", "/api/v1/manage/library/trash/"+trash.ID+"/restore", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("restore", w.Code, w.Body.String())
	}
	managedInfo, err = os.Stat(filepath.Join(managed, path))
	if err != nil || !os.SameFile(sourceInfo, managedInfo) {
		t.Fatal("restored inode", err)
	}
	if data, err := os.ReadFile(music); err != nil || !bytes.Equal(data, original) {
		t.Fatal("source changed", err)
	}
	newRoot := t.TempDir()
	migration, _ := json.Marshal(object{"version": 1, "managed_root": newRoot, "target_storage_mode": "copy"})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/migrations", string(migration), "owner", lib.ID)
	if w.Code != 202 || !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal("copy migration", w.Code, w.Body.String())
	}
	managedInfo, err = os.Stat(filepath.Join(newRoot, path))
	if err != nil || os.SameFile(sourceInfo, managedInfo) {
		t.Fatal("migration did not copy", err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/stream", "", "owner", lib.ID)
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), original) {
		t.Fatal("migrated stream", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/tracks/"+track+"/cover?size=96", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("migrated cover", w.Code, w.Body.String())
	}
	migration, _ = json.Marshal(object{"version": 2, "target_storage_mode": "hardlink"})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/migrations", string(migration), "owner", lib.ID)
	if w.Code != 202 || !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal("hardlink migration", w.Code, w.Body.String())
	}
	managedInfo, err = os.Stat(filepath.Join(newRoot, path))
	if err != nil || !os.SameFile(sourceInfo, managedInfo) {
		t.Fatal("migration did not hardlink", err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/stream", "", "owner", lib.ID)
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), original) {
		t.Fatal("hardlink stream", w.Code, w.Body.String())
	}
	alternate := filepath.Join(source, "alternate.mp3")
	if err := os.WriteFile(alternate, original, 0600); err != nil {
		t.Fatal(err)
	}
	choice := object{"track_id": track, "source_id": lib.Sources[0].ID, "source_path": "alternate.mp3"}
	preview, _ = json.Marshal(object{"version": 3, "choice": choice})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/rebind/preview", string(preview), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("rebind preview", w.Code, w.Body.String())
	}
	var proposal struct {
		Items []struct{ Action, Token string } `json:"items"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &proposal); err != nil || len(proposal.Items) != 1 || proposal.Items[0].Action != "exact" {
		t.Fatal("rebind proposal", err, w.Body.String())
	}
	choice["token"] = proposal.Items[0].Token
	rebind, _ := json.Marshal(object{"version": 3, "selections": []object{choice}})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/rebind", string(rebind), "owner", lib.ID)
	if w.Code != 202 || !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal("rebind", w.Code, w.Body.String())
	}
	altInfo, err := os.Stat(alternate)
	if err != nil {
		t.Fatal(err)
	}
	managedInfo, err = os.Stat(filepath.Join(newRoot, path))
	if err != nil || !os.SameFile(altInfo, managedInfo) {
		t.Fatal("rebind inode", err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/stream", "", "owner", lib.ID)
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), original) {
		t.Fatal("rebind stream", w.Code, w.Body.String())
	}
	third := filepath.Join(source, "third.mp3")
	if err := os.WriteFile(third, original, 0600); err != nil {
		t.Fatal(err)
	}
	choice = object{"track_id": track, "source_id": lib.Sources[0].ID, "source_path": "third.mp3"}
	preview, _ = json.Marshal(object{"version": 4, "choice": choice, "target_storage_mode": "hardlink"})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/rebind/preview", string(preview), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("migration rebind preview", w.Code, w.Body.String())
	}
	proposal.Items = nil
	if err := json.Unmarshal(w.Body.Bytes(), &proposal); err != nil || len(proposal.Items) != 1 || proposal.Items[0].Action != "exact" {
		t.Fatal("migration rebind proposal", err, w.Body.String())
	}
	choice["token"] = proposal.Items[0].Token
	finalRoot := t.TempDir()
	rebind, _ = json.Marshal(object{"version": 4, "managed_root": finalRoot, "target_storage_mode": "hardlink", "selections": []object{choice}})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/rebind", string(rebind), "owner", lib.ID)
	if w.Code != 202 || !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal("migration rebind", w.Code, w.Body.String())
	}
	thirdInfo, err := os.Stat(third)
	if err != nil {
		t.Fatal(err)
	}
	managedInfo, err = os.Stat(filepath.Join(finalRoot, path))
	if err != nil || !os.SameFile(thirdInfo, managedInfo) {
		t.Fatal("migration rebind inode", err)
	}
	if _, err := os.Stat(filepath.Join(newRoot, path)); err != nil {
		t.Fatal("migration backup missing", err)
	}
	newRoot, altInfo = finalRoot, thirdInfo
	// Simulate interruption after replacement but before the database commit.
	stage := filepath.Join(newRoot, ".music-migration-crash-fixture")
	if err := os.MkdirAll(stage, 0700); err != nil {
		t.Fatal(err)
	}
	backup := filepath.Join(stage, "old-0")
	if err := os.Rename(filepath.Join(newRoot, path), backup); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(newRoot, path), []byte("interrupted"), 0600); err != nil {
		t.Fatal(err)
	}
	recovery := bookMigrationRecovery{OldRoot: newRoot, NewRoot: newRoot, TargetMode: "hardlink", Version: 5, Files: []bookMigrationRecoveryFile{{Path: path, Stage: ".music-migration-crash-fixture/new-0", Backup: ".music-migration-crash-fixture/old-0"}}}
	if _, err := db.Exec(ctx, `INSERT INTO music_migration_jobs(id,library_id,state,request,recovery) VALUES('crash-fixture',$1,'{"status":"running"}','{}',$2)`, lib.ID, recovery); err != nil {
		t.Fatal(err)
	}
	if err := s.recoverMusicMigrations(ctx); err != nil {
		t.Fatal("recovery", err)
	}
	managedInfo, err = os.Stat(filepath.Join(newRoot, path))
	if err != nil || !os.SameFile(altInfo, managedInfo) {
		t.Fatal("interrupted migration rollback", err)
	}
	if _, err := os.Stat(stage); !os.IsNotExist(err) {
		t.Fatal("recovery left staging", err)
	}
}

func TestMusicFLACRebind(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	ctx := context.Background()
	base, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer base.Close()
	schemaName := fmt.Sprintf("music_management_%d", time.Now().UnixNano())
	quoted := pgx.Identifier{schemaName}.Sanitize()
	if _, err := base.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	defer base.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE")
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, schema+booksSchema+musicSchema+driveSchema+pluginLyricsSchema+agentNotificationSchema+agentDeliverySchema); err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('listener','listener','x','user'); INSERT INTO sessions VALUES($1,'owner',now()+interval '1 hour'),($2,'listener',now()+interval '1 hour')`, pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), tokenHash("listener"))
	if err != nil {
		t.Fatal(err)
	}
	source := t.TempDir()
	managed := t.TempDir()
	mediaDir := t.TempDir()
	music := filepath.Join(source, "synthetic.flac")
	cmd := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-metadata", "title=Fixture", "-metadata", "artist=Tester", "-metadata", "album=Album", "-metadata", "lyrics=Original lyric", "-metadata", "replaygain_track_gain=-6 dB", "-metadata", "replaygain_track_peak=0.8", "-c:a", "flac", music)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("audio fixture: %v %s", err, out)
	}
	cover, err := os.Create(filepath.Join(source, "COVER.PNG"))
	if err != nil {
		t.Fatal(err)
	}
	img := image.NewRGBA(image.Rect(0, 0, 64, 64))
	img.Set(1, 1, color.RGBA{R: 255, A: 255})
	if err := png.Encode(cover, img); err != nil {
		t.Fatal(err)
	}
	if err := cover.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "synthetic.lrc"), []byte("[00:01.00]Observed lyric"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(source, "synthetic.lrc")); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(music)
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
	mux.HandleFunc("POST /api/v1/libraries", s.protected(s.createLibrary))
	mux.HandleFunc("GET /api/v1/libraries", s.protected(s.libraries))
	s.registerMusicUpload(mux)
	s.registerMusicManagement(mux)
	s.registerMusicMigrations(mux)
	s.registerMusicRebind(mux)
	s.registerMusicGain(mux)
	s.registerMusicEdits(mux)
	s.registerMusicFiles(mux)
	s.registerMusicBatch(mux)
	s.registerMusicTrash(mux)
	s.registerMusicIntake(mux)
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(s.stream))
	mux.HandleFunc("GET /api/v1/tracks/{track}", s.protected(s.track))
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))
	mux.HandleFunc("GET /api/v1/tracks/{track}/cover", s.protected(s.cover))
	call := func(method, path, body, who, library string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		r.Header.Set("X-Wildstring-Client", "web")
		if library != "" {
			r.Header.Set("X-Wildstring-Library", library)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	body, _ := json.Marshal(object{"name": "Fixture", "source_roots": []string{source}, "storage_mode": "hardlink", "managed_root": managed})
	w := call("POST", "/api/v1/libraries", string(body), "owner", "")
	if w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	var lib struct {
		ID      string `json:"id"`
		Sources []struct {
			Root string `json:"root"`
			ID   string `json:"id"`
		} `json:"sources"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &lib); err != nil || len(lib.Sources) != 1 || lib.Sources[0].Root != source {
		t.Fatal(w.Body.String(), err)
	}
	w = call("GET", "/api/v1/libraries", "", "owner", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), source) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/overview", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"library_configured":true`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/library/sources", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), lib.Sources[0].ID) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/manage/library/folders?source_id="+lib.Sources[0].ID+"&path=.", "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "synthetic.flac") {
		t.Fatal(w.Code, w.Body.String())
	}
	preview, _ := json.Marshal(object{"source_id": lib.Sources[0].ID, "path": "."})
	w = call("POST", "/api/v1/manage/library/import/preview", string(preview), "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"count":1`) {
		t.Fatal(w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/manage/library/import", string(preview), "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal(w.Code, w.Body.String())
	}
	var job struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &job); err != nil {
		t.Fatal(err)
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/manage/jobs/"+job.ID, "", "owner", lib.ID)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status": "completed"`) && !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal(w.Code, w.Body.String())
	}
	var track, path string
	if err := db.QueryRow(ctx, "SELECT id,relative_path FROM tracks WHERE library_id=$1", lib.ID).Scan(&track, &path); err != nil {
		t.Fatal(err)
	}

	updated := filepath.Join(source, "updated.flac")
	cmd = exec.Command("ffmpeg", "-v", "error", "-i", music, "-map", "0:a:0", "-c:a", "copy", "-metadata", "title=Source updated", "-metadata", "lyrics=New lyric", updated)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	choice := object{"track_id": track, "source_id": lib.Sources[0].ID, "source_path": "updated.flac"}
	preview, _ = json.Marshal(object{"version": 1, "choice": choice})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/rebind/preview", string(preview), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("preview", w.Code, w.Body.String())
	}
	var proposal struct {
		Items []struct{ Action, Token string } `json:"items"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &proposal); err != nil || len(proposal.Items) != 1 || proposal.Items[0].Action != "equivalent" {
		t.Fatal("proposal", err, w.Body.String())
	}
	choice["token"] = proposal.Items[0].Token
	body, _ = json.Marshal(object{"version": 1, "selections": []object{choice}})
	w = call("POST", "/api/v1/libraries/"+lib.ID+"/rebind", string(body), "owner", lib.ID)
	if w.Code != 202 || !strings.Contains(w.Body.String(), `"status":"completed"`) {
		t.Fatal("rebind", w.Code, w.Body.String())
	}
	var preservedLyric string
	if err := db.QueryRow(ctx, `SELECT text FROM music_lyric_overrides WHERE track_id=$1`, track).Scan(&preservedLyric); err != nil || preservedLyric != "Original lyric" {
		t.Fatal("lyric preservation", preservedLyric, err)
	}
	var saved string
	if err := db.QueryRow(ctx, `SELECT overrides->>'title' FROM music_metadata WHERE track_id=$1`, track).Scan(&saved); err != nil || saved != "Fixture" {
		t.Fatal("title preservation", saved, err)
	}
	st1, err := os.Stat(updated)
	if err != nil {
		t.Fatal(err)
	}
	st2, err := os.Stat(filepath.Join(managed, path))
	if err != nil || !os.SameFile(st1, st2) {
		t.Fatal("rebind inode", err)
	}
	w = call("GET", "/api/v1/tracks/"+track+"/stream", "", "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("stream", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/manage/jobs", `{"kind":"scan","full":true}`, "owner", lib.ID)
	if w.Code != 202 {
		t.Fatal("scan job", w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var title string
	if err := db.QueryRow(ctx, `SELECT metadata->>'title' FROM tracks WHERE id=$1`, track).Scan(&title); err != nil || title != "Fixture" {
		t.Fatal("scan did not preserve title", title, err)
	}
	partialDir := filepath.Join(source, "partial")
	if err := os.MkdirAll(filepath.Join(partialDir, portableDir), 0700); err != nil {
		t.Fatal(err)
	}
	partialFile := filepath.Join(partialDir, "untagged.mp3")
	if out, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=550:duration=1", "-c:a", "libmp3lame", partialFile).CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	partialBytes, err := os.ReadFile(partialFile)
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(partialBytes)
	manifest, _ := json.Marshal(object{"schema": musicPortableType, "tracks": []object{{"sha256": hex.EncodeToString(sum[:]), "title": "Portable title", "album": "Portable album", "locked_fields": []string{"title", "album"}}}})
	if err := os.WriteFile(filepath.Join(partialDir, portableDir, "manifest.json"), manifest, 0600); err != nil {
		t.Fatal(err)
	}
	sourceRoot, err := os.OpenRoot(source)
	if err != nil {
		t.Fatal(err)
	}
	info, err := sourceRoot.Stat("partial/untagged.mp3")
	if err != nil {
		t.Fatal(err)
	}
	review, err := s.stageMusicReview(ctx, sourceRoot, lib.ID, lib.Sources[0].ID, "partial/untagged.mp3", info, nil)
	sourceRoot.Close()
	if err != nil || review == nil || review.Metadata["title"] != "Portable title" || review.Metadata["album"] != "Portable album" || len(review.Issues) != 1 || review.Issues[0] != "missing_artists" {
		t.Fatal("partial manifest review", review, err)
	}
	approval, _ := json.Marshal(object{"version": review.Version, "overrides": object{"artists": []string{"Reviewed artist"}}})
	stageName := filepath.Join(review.Stage, "partial/untagged.mp3")
	if err := s.media.WriteFile(stageName, []byte("damaged"), 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/intake/items/"+review.ID+"/approve", string(approval), "owner", lib.ID)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "intake_snapshot_changed") {
		t.Fatal("damaged intake accepted", w.Code, w.Body.String())
	}
	if err := s.media.WriteFile(stageName, partialBytes, 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/manage/intake/items/"+review.ID+"/approve", string(approval), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("partial approval", w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	partialID := importID(lib.ID, source, "partial/untagged.mp3")
	var partialTitle, partialAlbum string
	if err := db.QueryRow(ctx, `SELECT metadata->>'title',metadata->>'album' FROM tracks WHERE id=$1`, partialID).Scan(&partialTitle, &partialAlbum); err != nil || partialTitle != "Portable title" || partialAlbum != "Portable album" {
		t.Fatal("partial manifest import", partialTitle, partialAlbum, err)
	}
	compilation := filepath.Join(source, "compilation")
	if err := os.Mkdir(compilation, 0700); err != nil {
		t.Fatal(err)
	}
	for i, artist := range []string{"Singer A", "Singer B"} {
		name := filepath.Join(compilation, fmt.Sprintf("%d.mp3", i))
		if out, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=600:duration=1", "-metadata", "title=Track", "-metadata", "album=Compilation", "-metadata", "artist="+artist, "-c:a", "libmp3lame", name).CombinedOutput(); err != nil {
			t.Fatal(err, string(out))
		}
	}
	sourceRoot, err = os.OpenRoot(source)
	if err != nil {
		t.Fatal(err)
	}
	info, err = sourceRoot.Stat("compilation/0.mp3")
	if err != nil {
		t.Fatal(err)
	}
	compReview, err := s.stageMusicReview(ctx, sourceRoot, lib.ID, lib.Sources[0].ID, "compilation/0.mp3", info, nil)
	sourceRoot.Close()
	if err != nil || compReview == nil || len(compReview.Issues) != 1 || compReview.Issues[0] != "album_artist_ambiguous" {
		t.Fatal("compilation review", compReview, err)
	}
	approval, _ = json.Marshal(object{"version": compReview.Version, "overrides": object{}})
	w = call("POST", "/api/v1/manage/intake/items/"+compReview.ID+"/approve", string(approval), "owner", lib.ID)
	if w.Code != 422 || !strings.Contains(w.Body.String(), "intake_album_artist_required") {
		t.Fatal("compilation without album artist", w.Code, w.Body.String())
	}
	approval, _ = json.Marshal(object{"version": compReview.Version, "overrides": object{"album_artists": []string{"Various Artists"}}})
	w = call("POST", "/api/v1/manage/intake/items/"+compReview.ID+"/approve", string(approval), "owner", lib.ID)
	if w.Code != 200 {
		t.Fatal("compilation approval", w.Code, w.Body.String())
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	if after, err := os.ReadFile(music); err != nil || !bytes.Equal(after, original) {
		t.Fatal("source changed", err)
	}
}
