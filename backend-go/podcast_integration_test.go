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
	if _, err := db.Exec(ctx, applicationSchema); err != nil {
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
	if _, err := db.Exec(ctx, "INSERT INTO users(id,username,password_hash,profile) VALUES ('reader','reader',$1,'listener'),('browser','browser',$1,'listener')", hash); err != nil {
		t.Fatal(err)
	}
	media, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer media.Close()
	var newer atomic.Bool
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
			w.Header().Set("Content-Type", "application/rss+xml")
			fmt.Fprint(w, `<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" version="2.0"><channel>
				<title>合成 RSS 电台</title><itunes:image href="http://broadcast.example.com/cover.png"/><itunes:author>本地夹具</itunes:author><description>合成音频</description>`)
			if r.URL.Path == "/serial.xml" {
				fmt.Fprint(w, `<itunes:type>serial</itunes:type>`)
			}
			fmt.Fprint(w, `<item><guid>one</guid><title>第一期</title><pubDate>Thu, 10 Dec 2026 10:00:00 GMT</pubDate>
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
	preview := reader.request("POST", "/podcasts/preview", feed, 200)
	if preview["title"] != "合成 RSS 电台" || preview["in_catalog"] != false || preview["episode_count"] != float64(1) {
		t.Fatalf("unexpected preview: %v", preview)
	}
	reader.request("POST", "/podcasts/preview", object{"feed_url": "http://127.0.0.1/hidden"}, 422)
	reader.request("POST", "/podcasts/preview", object{"feed_url": "http://broadcast.example.com/redirect"}, 422)
	detail := owner.request("POST", "/podcasts", feed, 200)
	show := detail["podcast"].(map[string]any)["id"].(string)
	episode := detail["episodes"].([]any)[0].(map[string]any)["id"].(string)
	coverURL := "/podcasts/" + show + "/cover"
	if doc := detail["podcast"].(map[string]any); doc["cover_url"] != "/api/v1"+coverURL || doc["upstream_cover"] != nil {
		t.Fatalf("cover must stay on server: %#v", doc)
	}
	reader.request("GET", coverURL, nil, 404)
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
	detail = reader.request("POST", "/podcasts", feed, 200)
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
	opml := reader.request("POST", "/podcasts/opml/parse", object{"content": `<opml><body>
		<outline text="Fixture"><outline xmlUrl="http://broadcast.example.com/feed.xml"/>
		<outline xmlurl="https://broadcast.example.com/feed.xml"/><outline xmlUrl="file:///not-allowed"/>
		</outline></body></opml>`}, 200)
	if opml["duplicates"] != float64(1) || opml["invalid"] != float64(1) || opml["feeds"].([]any)[0].(map[string]any)["followed"] != true {
		t.Fatalf("unexpected OPML preview: %v", opml)
	}
	batch := reader.request("POST", "/podcasts/opml/import", object{"feeds": []object{feed}}, 200)
	if batch["results"].([]any)[0].(map[string]any)["status"] != "already_followed" {
		t.Fatalf("unexpected OPML import: %v", batch)
	}
	const policy = "/podcasts/catalog-settings"
	browser := newRSSFixtureClient(t, app.URL)
	browser.request("POST", "/auth/login", object{"username": "browser", "password": password}, 200)
	change := object{"version": 1, "allow_user_subscriptions": true, "blocked_user_ids": []string{"reader"}}
	reader.request("PUT", policy, change, 403)
	owner.request("PUT", policy, object{"version": 1, "allow_user_subscriptions": true, "blocked_user_ids": []string{"missing"}}, 422)
	owner.request("PUT", policy, change, 200)
	owner.request("PUT", policy, change, 409)
	if v := reader.request("GET", policy, nil, 200); v["can_add"] != false || v["blocked_user_ids"] != nil {
		t.Fatalf("policy leaked identities or did not block: %v", v)
	}
	if browser.request("GET", policy, nil, 200)["can_add"] != true {
		t.Fatal("unrelated member restricted")
	}
	reader.request("POST", "/podcasts", feed, 403)
	reader.request("POST", "/podcasts/opml/import", object{"feeds": []object{feed}}, 403)
	reader.request("PUT", "/podcasts/"+show+"/follow", object{"followed": false}, 200)
	reader.request("PUT", "/podcasts/"+show+"/follow", object{"followed": true}, 200)
	owner.request("PUT", policy, object{"version": 2, "allow_user_subscriptions": false}, 200)
	if browser.request("GET", policy, nil, 200)["can_add"] != false {
		t.Fatal("server policy not applied")
	}
	owner.request("PUT", policy, object{"version": 3, "allow_user_subscriptions": true}, 200)
	reader.request("POST", "/podcasts", feed, 403)
	owner.request("PUT", policy, object{"version": 4, "allow_user_subscriptions": true, "blocked_user_ids": []string{}}, 200)
	if reader.request("GET", policy, nil, 200)["can_add"] != true {
		t.Fatal("could not lift member restriction")
	}
	prefs := "/podcasts/" + show + "/download-settings"
	reader.request("PUT", prefs, object{"version": 1, "download_policy": "unplayed", "retention_policy": "delete_after_played"}, 200)
	if entry := reader.request("GET", "/podcasts/episodes/"+episode, nil, 200); entry["resource_automatic"] != true {
		t.Fatalf("automatic save missing: %v", entry)
	}
	ownerEntry := owner.request("GET", "/podcasts/episodes/"+episode, nil, 200)
	if ownerEntry["resource_automatic"] != false {
		t.Fatal("automatic save leaked across users")
	}
	newer.Store(true)
	owner.request("POST", "/podcasts/"+show+"/refresh", nil, 200)
	owner.request("POST", "/podcasts/"+show+"/refresh", nil, 200)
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
		detail := reader.request("POST", "/podcasts", serial, 200)
		id := detail["podcast"].(map[string]any)["id"].(string)
		follow := "/podcasts/" + id + "/follow"
		owner.request("PUT", path, object{"default_action": "ignore", "auto_continue": false}, 200)
		owner.request("PUT", follow, object{"followed": true}, 200)
		denied := browser.request("PUT", path, object{"shows": object{id: object{"action": "queue_next"}}}, 200)
		if !reflect.DeepEqual(denied["dropped_podcast_ids"], []any{id}) || len(denied["shows"].(map[string]any)) != 0 {
			t.Errorf("saved rule for inaccessible show: %v", denied)
		}
		browser.request("POST", "/podcasts/opml/import", object{"feeds": []object{serial}}, 200)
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
		refreshed := owner.request("POST", "/podcasts/"+id+"/refresh", nil, 200)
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
		owner.request("DELETE", "/podcasts/"+id, nil, 200)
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
