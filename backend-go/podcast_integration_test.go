package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"os"
	"os/exec"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestPodcastRSSPreviewAndDownload(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN must point to an isolated database")
	}
	ctx := context.Background()
	admin, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	schemaName := fmt.Sprintf("rss_integration_%d", time.Now().UnixNano())
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+schemaName); err != nil {
		t.Fatal(err)
	}
	defer admin.Exec(ctx, "DROP SCHEMA "+schemaName+" CASCADE")
	config, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	config.ConnConfig.RuntimeParams["search_path"] = schemaName
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, applicationSchema+`INSERT INTO podcast_libraries(id,name) VALUES('family','Family'),('friends','Friends');`); err != nil {
		t.Fatal(err)
	}
	const password = "fixture-podcast-password"
	if err := bootstrapOwner(ctx, db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "INSERT INTO users(id,username,password_hash,profile) VALUES ('reader','reader',$1,'user'),('browser','browser',$1,'user')", hash); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('friends','reader','contributor')`); err != nil {
		t.Fatal(err)
	}
	media, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer media.Close()
	var newer, offline atomic.Bool
	audio := rssFixtureWAV()
	artwork, err := os.ReadFile("../tests/fixtures/audio/cover.png")
	if err != nil {
		t.Fatal(err)
	}
	var hits atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/cover.png":
			hits.Add(1)
			w.Write(artwork)
		case "/feed.xml", "/serial.xml":
			if offline.Load() {
				http.Error(w, "offline", http.StatusServiceUnavailable)
				return
			}
			w.Header().Set("Content-Type", "application/rss+xml")
			fmt.Fprint(w, `<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:podcast="https://podcastindex.org/namespace/1.0" xmlns:content="http://purl.org/rss/1.0/modules/content/" version="2.0"><channel>
				<podcast:person role="host">小川</podcast:person>
				<title>合成 RSS 电台</title><itunes:image href="http://broadcast.example.com/cover.png"/><itunes:author>本地夹具</itunes:author><description>合成音频</description>`)
			if r.URL.Path == "/serial.xml" {
				fmt.Fprint(w, `<itunes:type>serial</itunes:type>`)
			}
			fmt.Fprint(w, `<item><guid>one</guid><title>第一期</title><pubDate>Thu, 10 Dec 2026 10:00:00 GMT</pubDate>
				<podcast:person role="guest">青禾</podcast:person><content:encoded><![CDATA[<p>本期嘉宾：青禾、李安</p>]]></content:encoded>
				<description><![CDATA[<p>读《风中的树》</p>]]></description>
				<itunes:duration>00:06</itunes:duration><enclosure url="/voice.wav" type="audio/wav"/></item>`)
			if newer.Load() {
				fmt.Fprint(w, `<item><guid>two</guid><title>第二期</title><pubDate>Fri, 11 Dec 2026 10:00:00 GMT</pubDate>
					<itunes:duration>6</itunes:duration><enclosure url="/voice.wav" type="audio/wav"/></item>`)
			}
			fmt.Fprint(w, `</channel></rss>`)
		case "/redirect":
			http.Redirect(w, r, "http://127.0.0.1/hidden", http.StatusFound)
		case "/voice.wav":
			w.Header().Set("Content-Type", "audio/wav")
			http.ServeContent(w, r, "voice.wav", time.Time{}, bytes.NewReader(audio))
		default:
			http.NotFound(w, r)
		}
	}))
	defer origin.Close()
	// Explicitly wire the synthetic transport to loopback, while still using
	// the same URL parsing and redirect checks as the running application.
	remote := podcastHTTP()
	remote.Transport.(*http.Transport).DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
		if address != "broadcast.example.com:80" {
			return nil, invalidPodcastURL
		}
		return (&net.Dialer{}).DialContext(ctx, network, strings.TrimPrefix(origin.URL, "http://"))
	}
	webDir := os.Getenv("WILDSTRING_TEST_WEB_DIR")
	if webDir == "" {
		webDir = t.TempDir()
	}
	s := &server{db: db, media: media, podcastHTTP: remote, dummyHash: hash}
	app := httptest.NewServer(s.handler(webDir))
	defer app.Close()
	ready, err := http.Get(app.URL + "/health/ready")
	if err != nil {
		t.Fatal(err)
	}
	defer ready.Body.Close()
	var readiness object
	if err := json.NewDecoder(ready.Body).Decode(&readiness); err != nil || ready.StatusCode != 200 || readiness["status"] != "ok" {
		t.Fatalf("unexpected readiness response: %v %v", readiness, err)
	}
	owner := newRSSFixtureClient(t, app.URL)
	reader := newRSSFixtureClient(t, app.URL)
	owner.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	reader.request("POST", "/auth/login", object{"username": "reader", "password": password}, 200)
	feed := object{"feed_url": "http://broadcast.example.com/feed.xml"}
	preview := reader.request("POST", "/podcasts/preview?library_id=friends", feed, 200)
	if preview["title"] != "合成 RSS 电台" || preview["in_catalog"] != false || preview["episode_count"] != float64(1) {
		t.Fatalf("unexpected preview: %v", preview)
	}
	reader.request("POST", "/podcasts/preview?library_id=friends", object{"feed_url": "http://127.0.0.1/hidden"}, 422)
	reader.request("POST", "/podcasts/preview?library_id=friends", object{"feed_url": "http://broadcast.example.com/redirect"}, 422)
	detail := owner.request("POST", "/podcasts?library_id=family", feed, 200)
	show := detail["podcast"].(map[string]any)["id"].(string)
	episode := detail["episodes"].([]any)[0].(map[string]any)["id"].(string)
	words, err := podcastGlossaries(ctx, db, []string{episode}, nil)
	if err != nil || !reflect.DeepEqual(words[episode], []string{"青禾", "李安", "小川", "风中的树"}) {
		t.Fatalf("RSS person and Show Notes did not survive subscription: %v %v", words, err)
	}
	coverURL := "/podcasts/" + show + "/cover"
	if doc := detail["podcast"].(map[string]any); doc["cover_url"] != "/api/v1"+coverURL || doc["upstream_cover"] != nil {
		t.Fatalf("cover must stay on server: %#v", doc)
	}
	offline.Store(true)
	local := owner.request("POST", "/podcasts/preview?library_id=family", feed, 200)
	if local["catalog_podcast_id"] != show || local["followed"] != true || local["cover_url"] != "/api/v1"+coverURL ||
		local["episode_count"] != float64(1) || local["latest_episodes"].([]any)[0].(map[string]any)["title"] != "第一期" {
		t.Fatal("stored preview not used", local)
	}
	reader.request("POST", "/podcasts/preview?library_id=friends", feed, 502)
	offline.Store(false)
	reader.request("GET", coverURL, nil, 404)
	previewOPML := object{"content": `<opml><body>
		<outline text="Fixture"><outline xmlUrl="https://broadcast.example.com/feed.xml"/>
		<outline xmlurl="http://broadcast.example.com/feed.xml"/><outline xmlUrl="file:///not-allowed"/>
		</outline></body></opml>`}
	hidden := reader.request("POST", "/podcasts/opml/parse?library_id=friends", previewOPML, 200)["feeds"].([]any)[0].(map[string]any)
	if hidden["in_catalog"] != false || hidden["catalog_podcast_id"] != nil || hidden["followed"] != false {
		t.Fatal("OPML preview showed another account's subscription")
	}
	for _, stmt := range []string{"", "DELETE FROM podcast_artwork_sources", `UPDATE podcast_shows SET metadata=metadata||'{"upstream_cover":"http://broadcast.example.com/gone.png"}'::jsonb`} {
		if stmt != "" {
			if _, err := db.Exec(ctx, stmt); err != nil {
				t.Fatal(err)
			}
		}
		resp, err := owner.http.Get(app.URL + "/api/v1" + coverURL)
		if err != nil {
			t.Fatal(err)
		}
		body, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || resp.StatusCode != 200 || !validMusicCover(body) || hits.Load() != 1 {
			t.Fatalf("programme cover: %d hits=%d err=%v", resp.StatusCode, hits.Load(), err)
		}
	}
	reader.request("GET", "/podcasts/"+show, nil, 404)
	reader.request("GET", "/podcasts/episodes/"+episode+"/stream?proxy=1", nil, 404)
	detail = reader.request("POST", "/podcasts?library_id=friends", feed, 200)
	if detail["podcast"].(map[string]any)["id"] != show {
		t.Fatal("duplicate programme created")
	}
	if queue := reader.request("GET", "/podcasts/queue", nil, 200); len(queue["items"].([]any)) != 0 {
		t.Fatalf("historical episodes were put in the queue: %v", queue)
	}
	mediaPath := "/podcasts/episodes/" + episode + "/stream?proxy=1"
	reader.assertRange("/podcasts/episodes/"+episode+"/stream", audio[10:30])
	reader.assertRange(mediaPath, audio[10:30])
	savePath := "/podcasts/episodes/" + episode + "/download"
	if status := reader.request("POST", savePath, nil, 200)["status"]; status != "queued" {
		t.Fatalf("save status %v", status)
	}
	if err := s.processPodcastDownload(ctx); err != nil {
		t.Fatal(err)
	}
	if value := reader.request("GET", "/podcasts/episodes/"+episode, nil, 200); value["download_status"] != "downloaded" || value["resource_saved"] != true {
		t.Fatalf("download not available: %v", value)
	}
	reader.assertRange(mediaPath, audio[10:30])
	reader.request("DELETE", savePath, nil, 200)
	reader.assertRange(mediaPath, audio[10:30])
	opml := reader.request("POST", "/podcasts/opml/parse?library_id=friends", previewOPML, 200)
	if opml["duplicates"] != float64(1) || opml["invalid"] != float64(1) || opml["feeds"].([]any)[0].(map[string]any)["followed"] != true {
		t.Fatalf("unexpected OPML preview: %v", opml)
	}
	batch := reader.request("POST", "/podcasts/opml/import?library_id=friends", object{"feeds": []object{feed}}, 200)
	if batch["results"].([]any)[0].(map[string]any)["status"] != "already_followed" {
		t.Fatalf("unexpected OPML import: %v", batch)
	}
	browser := newRSSFixtureClient(t, app.URL)
	browser.request("POST", "/auth/login", object{"username": "browser", "password": password}, 200)
	owner.request("PUT", "/sharing/podcast/friends/members/reader", object{"role": "viewer"}, 200)
	reader.request("POST", "/podcasts?library_id=friends", feed, 403)
	reader.request("POST", "/podcasts/opml/import?library_id=friends", object{"feeds": []object{feed}}, 403)
	reader.request("POST", "/podcasts/preview?library_id=friends", feed, 403)
	reader.request("PUT", "/podcasts/"+show+"/follow", object{"followed": false}, 200)
	reader.request("PUT", "/podcasts/"+show+"/follow", object{"followed": true}, 200)
	owner.request("PUT", "/sharing/podcast/friends/members/reader", object{"role": "contributor"}, 200)
	prefs := "/podcasts/" + show + "/download-settings"
	reader.request("PUT", prefs, object{"version": 1, "download_policy": "unplayed", "retention_policy": "delete_after_played"}, 200)
	if entry := reader.request("GET", "/podcasts/episodes/"+episode, nil, 200); entry["resource_automatic"] != true {
		t.Fatalf("automatic save missing: %v", entry)
	}
	ownerEntry := owner.request("GET", "/podcasts/episodes/"+episode, nil, 200)
	if ownerEntry["resource_automatic"] != false {
		t.Fatal("automatic save leaked across users")
	}
	owner.request("POST", "/podcasts/"+show+"/refresh?library_id=friends", nil, 404)
	owner.request("PUT", "/sharing/podcast/family/members/reader", object{"role": "manager"}, 200)
	reader.request("GET", "/podcasts/downloads/queue", nil, 200)
	reader.request("GET", "/podcasts/downloads/queue?podcast_id="+show, nil, 200)
	reader.request("POST", "/podcasts/resources/cleanup", object{"dry_run": true}, 403)
	reader.request("POST", "/podcasts/resources/cleanup", object{"dry_run": true, "podcast_id": show}, 403)
	owner.request("PUT", "/sharing/podcast/family/members/reader", object{"role": "viewer"}, 200)
	reader.request("GET", "/podcasts/downloads/queue?podcast_id="+show, nil, 403)
	reader.request("POST", "/podcasts/resources/cleanup", object{"dry_run": true, "podcast_id": show}, 403)
	if ids, err := s.readRefreshIDs(ctx, "family"); err != nil || !reflect.DeepEqual(ids, []string{show}) {
		t.Fatal(ids, err)
	}
	newer.Store(true)
	owner.request("POST", "/podcasts/"+show+"/refresh?library_id=family", nil, 200)
	owner.request("POST", "/podcasts/"+show+"/refresh?library_id=family", nil, 200)
	queue := reader.request("GET", "/podcasts/queue", nil, 200)
	if entries := queue["items"].([]any); len(entries) != 1 || entries[0].(map[string]any)["origin"] != "rule" {
		t.Fatalf("new episode was not queued exactly once: %v", queue)
	}
	if script := os.Getenv("WILDSTRING_TEST_RSS_BROWSER_SCRIPT"); script != "" {
		cmd := exec.Command("node", script, app.URL)
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("browser: %v\n%s", err, output)
		} else {
			t.Logf("%s", output)
		}
	}

	t.Run("serial defaults and explicit overrides", func(t *testing.T) {
		const path = "/podcasts/queue/preferences"
		newer.Store(false)
		serial := object{"feed_url": "http://broadcast.example.com/serial.xml"}
		detail := reader.request("POST", "/podcasts?library_id=friends", serial, 200)
		id := detail["podcast"].(map[string]any)["id"].(string)
		follow := "/podcasts/" + id + "/follow"
		owner.request("PUT", path, object{"default_action": "ignore", "auto_continue": false}, 200)
		if ids, err := s.readRefreshIDs(ctx, "family"); err != nil || !reflect.DeepEqual(ids, []string{show}) {
			t.Fatal("private RSS in directory refresh", ids, err)
		}
		owner.request("GET", "/podcasts/"+id, nil, 404)
		owner.request("PUT", follow, object{"followed": true}, 404)
		owner.request("PUT", "/sharing/podcast/family/members/reader", object{"role": "contributor"}, 200)
		reader.request("POST", "/podcasts?library_id=family", serial, 200)
		owner.request("PUT", follow, object{"followed": true}, 200)
		denied := browser.request("PUT", path, object{"shows": object{id: object{"action": "queue_next"}}}, 200)
		if !reflect.DeepEqual(denied["dropped_podcast_ids"], []any{id}) || len(denied["shows"].(map[string]any)) != 0 {
			t.Errorf("saved rule for inaccessible show: %v", denied)
		}
		owner.request("PUT", "/sharing/podcast/friends/members/browser", object{"role": "contributor"}, 200)
		browser.request("POST", "/podcasts/opml/import?library_id=friends", object{"feeds": []object{serial}}, 200)
		want := map[string]any{"action": "ignore", "order": "asc", "auto_limit": float64(3), "skip_completed": true, "auto_continue": true}
		for _, client := range []rssFixtureClient{reader, owner, browser} {
			result := client.request("GET", path, nil, 200)
			shows := result["shows"].(map[string]any)
			if len(shows) != 1 || !reflect.DeepEqual(shows[id], want) {
				t.Fatalf("expected only a serial override: %v", result)
			}
		}
		settings := owner.request("GET", path, nil, 200)
		if settings["default_action"] != "ignore" || settings["auto_continue"] != false {
			t.Fatalf("replaced account settings: %v", settings)
		}
		settings["shows"] = object{id: object{"action": "queue_next", "order": "desc", "auto_limit": 0, "skip_completed": false, "auto_continue": false}}
		saved := owner.request("PUT", path, settings, 200)
		owner.request("PUT", follow, object{"followed": false}, 200)
		owner.request("PUT", follow, object{"followed": true}, 200)
		if got := owner.request("GET", path, nil, 200); !reflect.DeepEqual(got, saved) {
			t.Fatalf("lost custom rule on refollow: %v", got)
		}
		reader.request("PUT", path, object{"default_action": "queue_last", "shows": object{}}, 200)
		newer.Store(true)
		refreshed := owner.request("POST", "/podcasts/"+id+"/refresh?library_id=family", nil, 200)
		fresh := refreshed["episodes"].([]any)[0].(map[string]any)["id"]
		if items := browser.request("GET", "/podcasts/queue", nil, 200)["items"].([]any); len(items) != 0 {
			t.Fatalf("serial default queued new episode: %v", items)
		}
		if items := owner.request("GET", "/podcasts/queue", nil, 200)["items"].([]any); len(items) == 0 || items[0].(map[string]any)["episode_id"] != fresh {
			t.Fatalf("serial override did not queue new episode first: %v", items)
		}
		if items := reader.request("GET", "/podcasts/queue", nil, 200)["items"].([]any); len(items) == 0 || items[len(items)-1].(map[string]any)["episode_id"] != fresh {
			t.Fatalf("account rule did not resume after clearing override: %v", items)
		}
		owner.request("DELETE", "/podcasts/"+id+"?library_id=family", nil, 200)
		result := owner.request("GET", path, nil, 200)
		if !reflect.DeepEqual(result["dropped_podcast_ids"], []any{id}) || len(result["shows"].(map[string]any)) != 0 {
			t.Fatalf("returned rule for deleted show: %v", result)
		}
		if updated := owner.request("PUT", path, result, 200); updated["dropped_podcast_ids"] != nil || updated["default_action"] != "ignore" {
			t.Fatalf("stale filtering result after saving: %v", updated)
		}
	})
}

type rssFixtureClient struct {
	base string
	http *http.Client
	t    *testing.T
}

func newRSSFixtureClient(t *testing.T, base string) rssFixtureClient {
	jar, err := cookiejar.New(nil)
	if err != nil {
		t.Fatal(err)
	}
	return rssFixtureClient{base, &http.Client{Jar: jar, Timeout: 5 * time.Second}, t}
}

func (c rssFixtureClient) request(method, path string, value any, status int) map[string]any {
	c.t.Helper()
	var body io.Reader
	if value != nil {
		data, err := json.Marshal(value)
		if err != nil {
			c.t.Fatal(err)
		}
		body = bytes.NewReader(data)
	}
	req, err := http.NewRequest(method, c.base+"/api/v1"+path, body)
	if err != nil {
		c.t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Wildstring-Client", "web")
	res, err := c.http.Do(req)
	if err != nil {
		c.t.Fatal(err)
	}
	defer res.Body.Close()
	data, err := io.ReadAll(res.Body)
	if err != nil || res.StatusCode != status {
		c.t.Fatalf("%s %s: status %d want %d, %s, %v", method, path, res.StatusCode, status, data, err)
	}
	var result map[string]any
	if len(data) > 0 && json.Unmarshal(data, &result) != nil {
		c.t.Fatalf("invalid JSON: %s", data)
	}
	return result
}

func (c rssFixtureClient) assertRange(path string, want []byte) {
	c.t.Helper()
	req, err := http.NewRequest(http.MethodGet, c.base+"/api/v1"+path, nil)
	if err != nil {
		c.t.Fatal(err)
	}
	req.Header.Set("Range", "bytes=10-29")
	res, err := c.http.Do(req)
	if err != nil {
		c.t.Fatal(err)
	}
	defer res.Body.Close()
	data, err := io.ReadAll(res.Body)
	if err != nil || res.StatusCode != 206 || !bytes.Equal(data, want) ||
		!strings.HasPrefix(res.Header.Get("Content-Range"), "bytes 10-29/") {
		c.t.Fatalf("unexpected range: %d %s %v", res.StatusCode, res.Header.Get("Content-Range"), err)
	}
}

func rssFixtureWAV() []byte {
	const rate = 8000
	const size = 6 * rate * 2
	out := make([]byte, 44+size)
	copy(out, "RIFF")
	binary.LittleEndian.PutUint32(out[4:], 36+size)
	copy(out[8:], "WAVEfmt ")
	binary.LittleEndian.PutUint32(out[16:], 16)
	binary.LittleEndian.PutUint16(out[20:], 1)
	binary.LittleEndian.PutUint16(out[22:], 1)
	binary.LittleEndian.PutUint32(out[24:], rate)
	binary.LittleEndian.PutUint32(out[28:], rate*2)
	binary.LittleEndian.PutUint16(out[32:], 2)
	binary.LittleEndian.PutUint16(out[34:], 16)
	copy(out[36:], "data")
	binary.LittleEndian.PutUint32(out[40:], size)
	return out
}

// A member can lose access to one show without losing the rest of their queue.
func TestPodcastQueueVisibility(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(query string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, query); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES ('member','member','x','owner'),('other','other','x','user');
	INSERT INTO podcast_shows(id,title,metadata) VALUES('one','One','{}'),('two','Two','{}');
	INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES
	('a','one','podcasts/a.mp3',now(),'{"title":"A","description":"Long text","audio_url":"upstream"}'),
	('b','two','',now(),'{"title":"B"}'),('c','one','',now(),'{"title":"C"}');
	INSERT INTO podcast_libraries(id,name) VALUES('single','Single');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('single','member'),('family','other');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('single','one'),('family','two');
	INSERT INTO podcast_playback_cache VALUES('member','b');
	INSERT INTO podcast_download_jobs(episode_id,status) VALUES('b','queued');
	INSERT INTO podcast_queues(user_id,version,device_id,updated_at,items) VALUES
	('other',3,'pad',now(),'[{"episode_id":"b","origin":"manual"}]')`)
	member := user{ID: "member", Profile: "owner", Enabled: true}
	call := func(handler actorHandler, body string, status int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest("POST", "/api/v1/podcasts/downloads/mine", strings.NewReader(body))
		r.SetPathValue("show", "one")
		r.SetPathValue("section", "playback")
		w := httptest.NewRecorder()
		if err := handler(w, r, member); err != nil || w.Code != status {
			t.Fatalf("status=%d want %d err=%v", w.Code, status, err)
		}
		return w
	}
	// Ownership alone grants neither programme nor episode access.
	if err := requireEpisode(httptest.NewRequest("GET", "/", nil), s.db, member, "b"); err != failure(404, "podcast_episode_not_found") {
		t.Fatal(err)
	}
	if got := call(s.podcasts, "", 200).Body.String(); strings.Contains(got, `"Two"`) || !strings.Contains(got, `"One"`) {
		t.Fatal(got)
	}
	exec(`INSERT INTO podcast_library_members(library_id,user_id,role) VALUES('family','member','editor')`)
	if got := call(s.podcasts, "", 200).Body.String(); !strings.Contains(got, `"Two"`) || !strings.Contains(got, `"One"`) {
		t.Fatal(got)
	}
	if err := requirePodcastEpisodeEditor(ctx, s.db, member, "b"); err != nil {
		t.Fatal(err)
	}
	if err := requirePodcastEpisodeEditor(ctx, s.db, member, "a"); err != failure(403, "transcription_forbidden") {
		t.Fatal(err)
	}
	exec(`INSERT INTO podcast_episode_transcripts(episode_id,status,speaker_map_json)
		VALUES('a','ready','{"p":"Private"}'),('b','ready','{"p":"Shared"}');
		INSERT INTO podcast_people(id,name) VALUES('one','Private'),('two','Shared');
		INSERT INTO podcast_episode_people(episode_id,speaker_id,name,person_id)
		VALUES('a','p','Private','one'),('b','p','Shared','two')`)
	// Two is also present in a separate library where this editor is only a viewer.
	exec(`INSERT INTO podcast_library_shows(library_id,show_id) VALUES('single','two')`)
	voices, err := podcastVoices(ctx, s.db, "two", member.ID, true)
	exec(`DELETE FROM podcast_library_shows WHERE library_id='single' AND show_id='two'`)
	if err != nil || len(voices.People) != 1 || voices.People[0]["name"] != "Shared" {
		t.Fatalf("cross-show voices: %v %v", voices.People, err)
	}
	call(s.savePodcastQueue, `{"version":0,"device_id":"phone","items":[{"episode_id":"a","origin":"manual"},{"episode_id":"b","origin":"rule"},{"episode_id":"c","origin":"manual"}]}`, 200)
	exec(`UPDATE podcast_library_members SET displayed=false WHERE user_id='member' AND library_id='family'`)
	if got := call(s.podcasts, "", 200).Body.String(); strings.Contains(got, `"Two"`) || !strings.Contains(got, `"One"`) {
		t.Fatal(got)
	}
	if got := call(s.podcastQueue, "", 200).Body.String(); !strings.Contains(got, `"episode_id":"b"`) {
		t.Fatal(got)
	}
	exec(`DELETE FROM podcast_library_members WHERE user_id='member' AND library_id='family'`)
	if err := requirePodcastEpisodeEditor(ctx, s.db, member, "b"); err != failure(404, "podcast_episode_not_found") {
		t.Fatal(err)
	}
	stale := call(s.savePodcastQueue, `{"version":1,"device_id":"pad","items":[]}`, 409)
	if strings.Contains(stale.Body.String(), `"episode_id":"b"`) {
		t.Fatal("queue conflict returned an inaccessible episode")
	}
	missing := call(s.savePodcastQueue, `{"version":2,"device_id":"pad","items":[{"episode_id":"gone","origin":"rule"},{"episode_id":"b","origin":"manual"},{"episode_id":"gone","origin":"manual"}]}`, 422)
	if !strings.Contains(missing.Body.String(), `"dropped_episode_ids":["gone","b"]`) {
		t.Fatal("unavailable episodes must follow submission order without duplicates")
	}
	for range 2 {
		w := call(s.podcastQueue, "", 200)
		var q episodeQueue
		if err := json.Unmarshal(w.Body.Bytes(), &q); err != nil || q.Version != 2 || len(q.Items) != 2 || q.Items[0].EpisodeID != "a" || q.Items[1].EpisodeID != "c" {
			t.Fatalf("queue: %v", q)
		}
	}
	if w := call(s.listPodcastDownloads, "", 200); strings.Contains(w.Body.String(), `"episode_id":"b"`) {
		t.Fatal("download list kept hidden show")
	}
	for _, w := range []*httptest.ResponseRecorder{call(s.podcastSection, "", 200), call(s.resolvePodcastQueue, `{"episode_ids":["a","b"]}`, 200)} {
		if strings.Contains(w.Body.String(), "audio_url") || strings.Contains(w.Body.String(), "Long text") || !strings.Contains(w.Body.String(), `"A"`) {
			t.Fatal("playback summary should include title without audio URL or description")
		}
	}
	exec(`INSERT INTO podcast_resource_state(episode_id,zero_since) VALUES ('a',now()-interval '5 days') ON CONFLICT(episode_id) DO UPDATE SET zero_since=excluded.zero_since`)
	for _, action := range []string{"favorite", "unfavorite"} {
		call(s.podcastEpisodeActions, fmt.Sprintf(`{"episode_ids":["a"],"action":%q}`, action), 200)
		var ok bool
		if err := s.db.QueryRow(ctx, `SELECT CASE WHEN $1 THEN zero_since IS NULL ELSE zero_since>now()-interval '1 minute' END FROM podcast_resource_state WHERE episode_id='a'`, action == "favorite").Scan(&ok); err != nil || !ok {
			t.Fatalf("%s resource clock: %v", action, err)
		}
	}
	member = user{ID: "other", Profile: "user", Enabled: true}
	var q episodeQueue
	if err := json.Unmarshal(call(s.podcastQueue, "", 200).Body.Bytes(), &q); err != nil || q.Version != 3 || len(q.Items) != 1 || q.Items[0].EpisodeID != "b" {
		t.Fatal("other account's queue changed")
	}
	if q.Items[0].AddedAt == nil || !q.Items[0].AddedAt.Equal(*q.UpdatedAt) {
		t.Fatal("legacy item lost its queue timestamp")
	}
	original := q.Items[0].AddedAt
	write := call(s.savePodcastQueue, `{"version":3,"device_id":"pad","items":[{"episode_id":"b","origin":"manual","added_at":"2021-02-01T12:00:00Z"}]}`, 200)
	if err := json.Unmarshal(write.Body.Bytes(), &q); err != nil || len(q.Items) != 1 || q.Items[0].AddedAt == nil || !q.Items[0].AddedAt.Equal(*original) {
		t.Fatal("reordering changed server timestamp")
	}
	exec(`DELETE FROM podcast_library_members WHERE user_id='other'`)
	if err := json.Unmarshal(call(s.podcastQueue, "", 200).Body.Bytes(), &q); err != nil || q.Version != 5 || len(q.Items) != 0 {
		t.Fatal("loading the queue did not remove a revoked episode")
	}
}

func TestPodcastNetworkPolicy(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	var calls atomic.Int32
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.URL.Host != "feeds.example" {
			t.Errorf("unexpected proxy target %s", r.URL.Host)
			w.WriteHeader(400)
			return
		}
		if r.URL.Path == "/redirect" {
			http.Redirect(w, r, "http://127.0.0.1/private", 302)
			return
		}
		fmt.Fprint(w, `<rss><channel><title>network</title><item><guid>a</guid><enclosure url="https://feeds.example/a.mp3"/></item></channel></rss>`)
	}))
	defer proxy.Close()
	for _, key := range []string{"http_proxy", "no_proxy", "all_proxy", "REQUEST_METHOD"} {
		t.Setenv(key, "")
	}
	t.Setenv("HTTP_PROXY", proxy.URL)
	t.Setenv("NO_PROXY", "local.example")
	s.initOutboundHTTP(ctx)
	feed, _ := feedURL("http://feeds.example/feed")
	check := func(want int32) {
		t.Helper()
		if got, err := s.loadRSS(ctx, feed); err != nil || got.title != "network" || calls.Load() != want {
			t.Fatalf("bad proxied fetch: calls=%d err=%v", calls.Load(), err)
		}
	}
	check(1)
	save := func(body string) {
		t.Helper()
		if err := s.saveProviderConfig(httptest.NewRecorder(), httptest.NewRequest("PUT", "/", strings.NewReader(body)), user{Profile: "owner"}); err != nil {
			t.Fatal(err)
		}
	}
	// Replace the guarded dialer with a deterministic offline network.
	s.podcastRoutes.direct = contractTransport(func(*http.Request) (*http.Response, error) { return nil, io.EOF })
	noProxy, _ := feedURL("http://local.example/feed")
	if _, err := s.loadRSS(ctx, noProxy); err != failure(502, "podcast_feed_fetch_failed") || calls.Load() != 1 {
		t.Fatal("NO_PROXY ignored", err)
	}
	save(`{"version":1,"proxy_mode":"direct"}`)
	if _, err := s.loadRSS(ctx, feed); err != failure(502, "podcast_feed_fetch_failed") || calls.Load() != 1 {
		t.Fatal("direct ignored", err)
	}
	save(fmt.Sprintf(`{"version":2,"proxy_mode":"custom","proxy_url":%q}`, proxy.URL))
	check(2)
	redirect, _ := feedURL("http://feeds.example/redirect")
	if _, err := s.loadRSS(ctx, redirect); err != failure(422, "podcast_feed_invalid") || calls.Load() != 3 {
		t.Fatal("unsafe redirect reached proxy", err)
	}
	t.Setenv("HTTP_PROXY", "")
	t.Setenv("ALL_PROXY", "")
	restarted := &server{db: s.db, media: s.media}
	restarted.initOutboundHTTP(ctx)
	s = restarted
	check(4)
}

func TestPodcastArtworkOfflineAndRefresh(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if err := bootstrapOwner(ctx, s.db, "synthetic-cover-password"); err != nil {
		t.Fatal(err)
	}
	var owner user
	if err := s.db.QueryRow(ctx, "SELECT id FROM users WHERE profile='owner'").Scan(&owner.ID); err != nil {
		t.Fatal(err)
	}
	const feed = "https://shows.example/feed"
	const imageURL = "https://images.example/album.jpg"
	const listing = `{"results":[{"collectionId":123,"collectionName":"Sample","feedUrl":"https://shows.example/feed","artworkUrl600":"https://images.example/album.jpg"}]}`
	picture := makeTestJPEG(t, 60, 60)
	if _, err := s.db.Exec(ctx, "INSERT INTO podcast_directory_cache VALUES('search:sample',$1,now()+interval '10 minutes')", listing); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, "INSERT INTO podcast_artwork_sources VALUES($1,$2,$3,now()+interval '1 hour')", tokenHash(imageURL), imageURL, picture); err != nil {
		t.Fatal(err)
	}
	var requests atomic.Int32
	s.podcastHTTP = &http.Client{Transport: contractTransport(func(r *http.Request) (*http.Response, error) {
		requests.Add(1)
		return nil, io.EOF
	})}
	item := loadedFeed{url: feed, input: feed, title: "Sample", cover: "https://blocked.example/show.jpg"}
	item.verifiedID, item.directoryCover = s.verifiedDirectoryItem(ctx, "123", feed)
	if item.directoryCover != imageURL || requests.Load() != 0 {
		t.Fatal("cached Apple identity not reused")
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	id, err := storeRSSFeed(ctx, tx, item, "", feedInput{})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(ctx, "INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family',$1)", id); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, "DELETE FROM podcast_artwork_sources; UPDATE podcast_show_artwork SET fetched_at=now()-interval '8 days'"); err != nil {
		t.Fatal(err)
	}
	read := func() []byte {
		t.Helper()
		r := httptest.NewRequest("GET", "/", nil)
		r.SetPathValue("show", id)
		w := httptest.NewRecorder()
		if err := s.programmeCover(w, r, owner); err != nil {
			t.Fatal(err)
		}
		return w.Body.Bytes()
	}
	if !bytes.Equal(read(), picture) || requests.Load() != 0 {
		t.Fatal("stale art waited for network")
	}
	if err := s.refreshPodcastArtwork(ctx, id); err != nil {
		t.Fatal(err)
	}
	if n := requests.Load(); n != 2 || !bytes.Equal(read(), picture) || requests.Load() != n {
		t.Fatalf("offline refresh lost the saved cover, requests=%d", n)
	}
	replacement := makeTestJPEG(t, 100, 75)
	s.podcastHTTP.Transport = contractTransport(func(r *http.Request) (*http.Response, error) {
		if r.URL.String() != imageURL {
			return nil, io.EOF
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(bytes.NewReader(replacement))}, nil
	})
	if err := s.refreshPodcastArtwork(ctx, id); err != nil {
		t.Fatal(err)
	}
	if v := read(); bytes.Equal(v, picture) || !validMusicCover(v) {
		t.Fatal("verified fallback not refreshed")
	}
	if _, art := s.verifiedDirectoryItem(ctx, "123", "https://other.example/feed"); art != "" {
		t.Fatal("mismatched RSS borrowed cover")
	}
}

func TestPodcastArtworkColdRequests(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	config := s.db.Config()
	config.MaxConns = 1
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	s.db = db
	key, err := s.registerPodcastArtwork(ctx, "https://images.example/cold.jpg")
	if err != nil {
		t.Fatal(err)
	}
	picture := makeTestJPEG(t, 64, 64)
	started, unblock := make(chan struct{}), make(chan struct{})
	var requests atomic.Int32
	s.podcastHTTP = &http.Client{Transport: contractTransport(func(r *http.Request) (*http.Response, error) {
		if requests.Add(1) == 1 {
			close(started)
		}
		select {
		case <-r.Context().Done():
			return nil, r.Context().Err()
		case <-unblock:
			return &http.Response{StatusCode: 200, Body: io.NopCloser(bytes.NewReader(picture))}, nil
		}
	})}
	const readers = 8
	done := make(chan error, readers)
	for range readers {
		go func() {
			data, err := s.loadPodcastArtwork(ctx, key)
			if err == nil && !validMusicCover(data) {
				err = fmt.Errorf("invalid cover: %d bytes", len(data))
			}
			done <- err
		}()
	}
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		close(unblock)
		t.Fatal("upstream never started")
	}
	// Extending the same entry must not wait for the HTTP response.
	writeCtx, cancel := context.WithTimeout(ctx, time.Second)
	tag, err := s.db.Exec(writeCtx, "UPDATE podcast_artwork_sources SET expires_at=now()+interval '2 hours' WHERE key=$1", key)
	cancel()
	close(unblock)
	if err != nil || tag.RowsAffected() != 1 {
		t.Errorf("database write blocked by artwork download: %v", err)
	}
	for range readers {
		if err := <-done; err != nil {
			t.Error(err)
		}
	}
	if _, err := s.loadPodcastArtwork(ctx, key); err != nil || requests.Load() != 1 {
		t.Fatalf("cold requests and cache hit: upstream=%d err=%v", requests.Load(), err)
	}
}
