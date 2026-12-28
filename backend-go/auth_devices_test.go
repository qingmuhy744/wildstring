package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/skip2/go-qrcode"
)

func TestQRLoginPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "synthetic-login-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_CONNECTION_POLICY", "mixed")
	app := s.handler(t.TempDir())
	request := func(scheme, client, path string, body object, cookie *http.Cookie) *httptest.ResponseRecorder {
		data, _ := json.Marshal(body)
		r := httptest.NewRequest("POST", scheme+"://example.test/api/v1/auth/"+path, bytes.NewReader(data))
		r.Header.Set("X-Wildstring-Client", client)
		r.Header.Set("User-Agent", "Macintosh Chrome/123 Safari/456")
		if cookie != nil {
			r.AddCookie(cookie)
		}
		w := httptest.NewRecorder()
		app.ServeHTTP(w, r)
		return w
	}
	check := func(w *httptest.ResponseRecorder, status int) object {
		t.Helper()
		if w.Code != status || !strings.Contains(w.Header().Get("Cache-Control"), "no-store") {
			t.Fatalf("unexpected response %d, expected uncached %d", w.Code, status)
		}
		var result object
		if status != 204 && json.Unmarshal(w.Body.Bytes(), &result) != nil {
			t.Fatal("malformed response")
		}
		return result
	}
	phone := request("http", "android", "login", object{"username": "admin", "password": password}, nil)
	check(phone, 200)
	cookie := phone.Result().Cookies()[0]
	check(request("https", "", "qr/start", object{}, nil), 403)
	start := check(request("https", "web", "qr/start", object{}, nil), 200)
	id := start["request_id"].(string)
	expected, err := qrcode.Encode("wildstring:login:"+id, qrcode.Medium, -8)
	if err != nil || !regexp.MustCompile("^[0-9a-f]{32}$").MatchString(id) ||
		!regexp.MustCompile("^[0-9]{6}$").MatchString(start["code"].(string)) ||
		start["qr_png"] != base64.StdEncoding.EncodeToString(expected) || start["expires_in"] != float64(120) || start["interval"] != float64(2) {
		t.Fatal("invalid QR challenge or payload")
	}
	inspect := object{"request_id": id}
	approve := object{"request_id": id, "approve": true}
	check(request("http", "android", "qr/inspect", inspect, nil), 401)
	check(request("http", "android", "qr/confirm", approve, nil), 401)
	check(request("http", "android", "qr/confirm", inspect, cookie), 422)
	display := check(request("http", "android", "qr/inspect", inspect, cookie), 200)
	if display["code"] != start["code"] || display["device"] != "Chrome · macOS" || display["transport"] != "https" {
		t.Fatal("phone displayed the wrong target")
	}

	poll := object{"request_id": id, "poll_token": start["poll_token"]}
	if check(request("https", "web", "qr/poll", poll, nil), 200)["status"] != "pending" {
		t.Fatal("request not pending")
	}
	check(request("http", "android", "qr/confirm", approve, cookie), 204)
	check(request("http", "android", "qr/confirm", approve, cookie), 410)
	wrong := object{"request_id": id, "poll_token": start["code"]}
	check(request("https", "web", "qr/cancel", wrong, nil), 204)
	for _, attempt := range []*httptest.ResponseRecorder{
		request("https", "web", "qr/poll", wrong, nil), request("http", "web", "qr/poll", poll, nil),
	} {
		if check(attempt, 200)["status"] != "expired" || len(attempt.Result().Cookies()) != 0 {
			t.Fatal("wrong poll token or downgraded connection accepted")
		}
	}

	results := make(chan *httptest.ResponseRecorder, 2)
	for range 2 {
		go func() { results <- request("https", "web", "qr/poll", poll, nil) }()
	}
	approved := 0
	for range 2 {
		w := <-results
		status := check(w, 200)["status"]
		cookies := w.Result().Cookies()
		if status == "approved" {
			approved++
			if len(cookies) != 1 || !cookies[0].HttpOnly || !cookies[0].Secure || cookies[0].SameSite != http.SameSiteStrictMode ||
				cookies[0].Value == cookie.Value || cookies[0].MaxAge != int(sessionDuration.Seconds()) {
				t.Fatal("expected an independent HTTPS login cookie")
			}
		} else if status != "expired" || len(cookies) != 0 {
			t.Fatal("replay must expire without a cookie")
		}
	}
	if approved != 1 {
		t.Fatal("expected exactly one redemption")
	}

	// Completing a request must not let the source bypass the start limit.
	for range 29 {
		check(request("https", "web", "qr/start", object{}, nil), 200)
	}
	check(request("https", "web", "qr/start", object{}, nil), 429)
}

func TestQRLoginDecisionsPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "synthetic-qr-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	phone, web := newRSSFixtureClient(t, app.URL), newRSSFixtureClient(t, app.URL)
	phone.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	for _, action := range []string{"deny", "cancel", "expire", "cancelApproved", "password"} {
		t.Run(action, func(t *testing.T) {
			phone.t, web.t = t, t
			start := web.request("POST", "/auth/qr/start", object{}, 200)
			id := start["request_id"].(string)
			poll := object{"request_id": id, "poll_token": start["poll_token"]}
			confirm := object{"request_id": id, "approve": action != "deny"}
			want := "expired"
			switch action {
			case "expire":
				s.qr.mu.Lock()
				s.qr.requests[id].expires = time.Now().Add(-time.Second)
				s.qr.mu.Unlock()
			case "deny", "cancelApproved", "password":
				phone.request("POST", "/auth/qr/confirm", confirm, 204)
			}
			switch action {
			case "deny":
				want = "denied"
			case "cancel", "cancelApproved":
				web.request("POST", "/auth/qr/cancel", poll, 204)
			case "password":
				phone.request("POST", "/auth/password", object{"current_password": password, "new_password": "new-synthetic-password"}, 204)
			}
			if action != "password" {
				phone.request("POST", "/auth/qr/inspect", object{"request_id": id}, 410)
				phone.request("POST", "/auth/qr/confirm", confirm, 410)
			}
			result := web.request("POST", "/auth/qr/poll", poll, 200)
			if result["status"] != want || web.request("GET", "/auth/status", nil, 200)["authenticated"] != false {
				t.Fatalf("%s should leave the browser signed out with status %s", action, want)
			}
		})
	}
}

func TestLoginDevicesPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "synthetic-devices-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	// Upgrade the previous four-column sessions table without replacing a valid login.
	if _, err := s.db.Exec(ctx, `
		ALTER TABLE sessions DROP COLUMN device_id, DROP COLUMN device, DROP COLUMN created_at, DROP COLUMN last_seen_at;
		INSERT INTO sessions VALUES ($1,'admin',now()+interval '1 day','http'), ($2,'admin',now()-interval '1 hour','http');
		INSERT INTO users(id,username,password_hash,profile) SELECT 'reader','reader',password_hash,'user' FROM users WHERE id='admin'`,
		pgx.QueryExecModeSimpleProtocol, tokenHash("old-login"), tokenHash("expired-login")); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, schema); err != nil {
		t.Fatal(err)
	}
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	phone, web, reader := newRSSFixtureClient(t, app.URL), newRSSFixtureClient(t, app.URL), newRSSFixtureClient(t, app.URL)
	serverURL, _ := url.Parse(app.URL)
	phone.http.Jar.SetCookies(serverURL, []*http.Cookie{{Name: cookieName, Value: "old-login", Path: "/"}})
	web.request("GET", "/auth/devices", nil, 401)
	reader.request("POST", "/auth/login", object{"username": "reader", "password": password}, 200)
	web.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	list := func(c rssFixtureClient) []any { return c.request("GET", "/auth/devices", nil, 200)["items"].([]any) }
	items := list(phone)
	if len(items) != 2 || len(list(reader)) != 1 {
		t.Fatal("device list must contain only active sessions for the current account")
	}
	current, other := items[0].(map[string]any), items[1].(map[string]any)
	created, err := time.Parse(time.RFC3339, current["created_at"].(string))
	expires, expErr := time.Parse(time.RFC3339, current["expires_at"].(string))
	if err != nil || expErr != nil || expires.Sub(created) != sessionDuration || current["current"] != true || other["current"] != false ||
		current["id"] == tokenHash("old-login") || current["last_seen_at"] != list(phone)[0].(map[string]any)["last_seen_at"] {
		t.Fatal("legacy session timestamps, public ID or current-session marker incorrect")
	}
	phone.request("DELETE", "/auth/devices/"+current["id"].(string), nil, 404)
	reader.request("DELETE", "/auth/devices/"+other["id"].(string), nil, 404)
	web.request("GET", "/auth/devices", nil, 200)
	phone.request("DELETE", "/auth/devices/"+other["id"].(string), nil, 204)
	web.request("GET", "/auth/devices", nil, 401)
	web.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	phone.request("DELETE", "/auth/devices", nil, 204)
	web.request("GET", "/auth/devices", nil, 401)
	if len(list(phone)) != 1 || len(list(reader)) != 1 {
		t.Fatal("bulk revocation removed current session or another user")
	}

	// A new session must follow the approving user's current memberships, even
	// if the owner revokes a library between approval and redemption.
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('old','Old'),('kept','Kept');
		INSERT INTO user_library_access(user_id,library_id) VALUES ('reader','old'),('reader','kept')`); err != nil {
		t.Fatal(err)
	}
	approval := web.request("POST", "/auth/qr/start", object{}, 200)
	reader.request("POST", "/auth/qr/confirm", object{"request_id": approval["request_id"], "approve": true}, 204)
	phone.request("DELETE", "/sharing/music/old/members/reader", nil, 200)
	result := web.request("POST", "/auth/qr/poll", object{"request_id": approval["request_id"], "poll_token": approval["poll_token"]}, 200)
	if result["status"] != "approved" {
		t.Fatal("expected login with remaining membership")
	}
	spaces := web.request("GET", "/sharing", nil, 200)["spaces"].([]any)
	if len(spaces) != 1 || spaces[0].(map[string]any)["id"] != "kept" || spaces[0].(map[string]any)["role"] != "viewer" {
		t.Fatal("QR login restored wrong library grants", spaces)
	}
	web.request("POST", "/auth/logout", nil, 204)

	start := web.request("POST", "/auth/qr/start", object{}, 200)
	reader.request("POST", "/auth/qr/confirm", object{"request_id": start["request_id"], "approve": true}, 204)
	phone.request("PUT", "/manage/users/reader", object{"profile": "owner", "enabled": true, "version": 1}, 200)
	if web.request("POST", "/auth/qr/poll", object{"request_id": start["request_id"], "poll_token": start["poll_token"]}, 200)["status"] != "expired" {
		t.Fatal("role change must invalidate unredeemed approval")
	}
}
