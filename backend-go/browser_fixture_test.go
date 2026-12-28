package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

// The browser and Android harness supplies media and a disposable PostgreSQL.
// This entry point and its upstream substitutes never ship in the API binary.
func TestBrowserFixture(t *testing.T) {
	root := os.Getenv("WILDSTRING_BROWSER_ROOT")
	if root == "" {
		t.Skip("started by scripts/serve_web_tests.py")
	}
	t.Setenv("WILDSTRING_MUSIC_DIR", filepath.Join(root, "source"))
	parent, s := isolatedContractServer(t)
	ctx, stop := signal.NotifyContext(parent, os.Interrupt, syscall.SIGTERM)
	defer stop()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	sql := func(stmt string, args ...any) { t.Helper(); _, err := s.db.Exec(ctx, stmt, args...); must(err) }
	must(runMigrations(ctx, s.db))
	s.dataDir = t.TempDir()
	s.catalogCache = newCatalogCache()
	s.transcoding = newTranscodeCache(ctx, s.db, filepath.Join(s.media.Name(), "cache", "transcoding"))
	must(s.startDiagnostics(ctx, ctx))
	must(bootstrapOwner(ctx, s.db, "disposable-browser-test-password"))
	sql("INSERT INTO podcast_directory_members(library_id,user_id,role) VALUES('family','admin','manager')")
	var err error
	s.dummyHash, err = hashPassword("unused-browser-password")
	must(err)
	on := func(name string) bool { return os.Getenv("WILDSTRING_TEST_"+name) == "1" }
	if !on("ZERO_MUSIC") {
		seedMusic := func(id, name, folder, source string) {
			sql("INSERT INTO libraries(id,name,default_access) VALUES($1,$2,true)", id, name)
			sql("INSERT INTO user_library_access(user_id,library_id,role) VALUES('admin',$1,'manager')", id)
			sql("INSERT INTO music_sources(id,library_id,root,watch_enabled) VALUES($1,$2,$3,false)", importID(id, filepath.Join(root, source)), id, filepath.Join(root, source))
			must(importMusic(ctx, s.db, s.media.Name(), id, filepath.Join(root, folder)))
		}
		seedMusic("main", "默认音乐库", "music", "source")
		if on("LIBRARIES") {
			seedMusic("classical", "古典测试库", "classical", "classical-source")
		}
	}
	if on("PODCAST") || on("API_ONLY") {
		show := func(id, name, author string) {
			feed := "https://example.invalid/" + id + ".xml"
			sql("INSERT INTO podcast_shows(id,title,feed_url,metadata) VALUES($1,$2,$3,$4)", id, name, feed, object{"author": author, "description": "", "download_policy": "none", "retention_policy": "keep", "auto_update": false, "update_interval_minutes": 60, "feed_url": feed, "created_at": "2026-01-01T00:00:00Z"})
			sql("INSERT INTO podcast_catalog_access(user_id,show_id) VALUES('admin',$1)", id)
			sql("INSERT INTO podcast_publications(library_id,show_id,title) VALUES('family',$1,$2)", id, name)
		}
		show("radio-test", "午后广播测试", "撒野测试")
		if on("PUBLISHERS") {
			show("publisher-second", "同出品方节目测试", "另一种作者署名")
			show("publisher-unconfirmed", "未确认归属节目测试", "撒野测试")
		}
		data, err := os.ReadFile("tests/fixtures/audio/playback.mp3")
		must(err)
		must(os.MkdirAll(filepath.Join(s.media.Name(), "podcasts", "radio-test"), 0700))
		for n := 0; n <= 6; n++ {
			id, title, desc, file := "radio-online", "在线单集：还没有下载", "可在全部单集中找到", ""
			pub := time.Date(2026, 1, n, 0, 0, 0, 0, time.UTC)
			if n > 0 {
				id = fmt.Sprintf("radio-%d", n)
				file = "podcasts/radio-test/" + id + ".mp3"
				title = fmt.Sprintf("第 %d 集：给午后的一封声音来信", n)
				desc = strings.Repeat("<p>在旧收音机的刻度之间，留一点时间听故事。</p><h3>本期话题</h3><p><strong>[00:05]</strong> 从声音到<em>记忆</em></p>", 12)
				must(os.WriteFile(filepath.Join(s.media.Name(), file), data, 0600))
			}
			sql("INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata,upstream_audio) VALUES($1,'radio-test',$2,$3,$4,$5)", id, file, pub, object{"guid": id, "title": title, "description": desc, "duration_seconds": 25, "pub_date": pub, "created_at": pub, "episode_number": n}, "https://example.invalid/audio.mp3")
		}
	}
	if on("BOOKSHELF") || on("API_ONLY") {
		sql("INSERT INTO book_libraries(id,name,auto_pair) VALUES('shelf','Synthetic Books',true); INSERT INTO book_library_grants(library_id,user_id,role) VALUES('shelf','admin','manager')")
		sql("INSERT INTO book_sources(id,library_id,root,watch_enabled) VALUES('src','shelf',$1,false)", filepath.Join(root, "books_source"))
		r := httptest.NewRequest("POST", "/scan", nil).WithContext(ctx)
		r.SetPathValue("library", "shelf")
		must(s.scanBookLibrary(httptest.NewRecorder(), r, user{ID: "admin", Profile: "owner"}))
		var book string
		must(s.db.QueryRow(ctx, "SELECT id FROM books WHERE title='雨夜电台故事集'").Scan(&book))
		sql("UPDATE book_audio_files SET section_title=CASE WHEN file_index<11 THEN '雨夜' ELSE '晨间' END,hidden=file_index IN (1,21) WHERE book_id=$1", book)
		files, err := s.bookAudioFiles(r, book)
		must(err)
		snap := snapshotChapter(bookAudioChapters(files)[0], files[0], "audiobook")
		sql(`INSERT INTO compute_jobs(id,book_id,chapter_index,job_type,status,stage,audio_fetch_mode,extract_voiceprints,extra_options_json,result_json,created_at,updated_at) VALUES('recap',$1,0,'transcribe','completed','completed','nas_only',false,$2,'{"raw":[{"start":0.5,"end":2,"text":"雨夜里收到了一封信。","speaker":"讲述人"},{"start":3,"end":7,"text":"信封里装着车票。","speaker":"讲述人"}]}',now(),now())`, book, snap)
	}
	if base := os.Getenv("WILDSTRING_DRIVE_FIXTURE"); base != "" {
		remote, err := url.Parse(base)
		must(err)
		driveHTTPClient.Transport = driveMockTransport(func(r *http.Request) (*http.Response, error) {
			u := *r.URL
			u.Host = remote.Host
			u.Scheme = remote.Scheme
			copy := r.Clone(r.Context())
			copy.URL = &u
			res, err := http.DefaultTransport.RoundTrip(copy)
			if err == nil && res.Header.Get("Location") != "" {
				res.Header.Set("Location", strings.Replace(res.Header.Get("Location"), base, "https://www.googleapis.com", 1))
			}
			return res, err
		})
	}
	setupBrowserBooks(t, s)
	for _, job := range []func(context.Context){s.runMusicJobs, s.runPodcastJobs, s.runPluginLyricJobs, s.runLyricScans, s.runAgentScheduler, s.runProviders} {
		go job(ctx)
	}
	httpServer := &http.Server{Addr: environment("WILDSTRING_WEB_TEST_BIND", "127.0.0.1") + ":" + environment("WILDSTRING_WEB_TEST_PORT", "18782"), Handler: s.handler(filepath.Join(root, "web"))}
	go func() { <-ctx.Done(); httpServer.Close() }()
	if err := httpServer.ListenAndServe(); err != http.ErrServerClosed {
		t.Fatal(err)
	}
}
