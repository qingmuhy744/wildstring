package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestOutboundProxyAndModelOverride(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	const password = "synthetic-proxy-test-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	s.initOutboundHTTP(ctx)
	// Construct the Drive client before the first settings change, like the
	// registered OAuth handler. All targets and both proxies are loopback.
	drive := s.drive().client
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	owner := newRSSFixtureClient(t, app.URL)
	owner.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	type visit struct{ route, addr string }
	visits := make(chan visit, 16)
	listen := func(route string) *httptest.Server {
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			visits <- visit{route, r.RemoteAddr}
			switch r.URL.Path {
			case "/chat/completions":
				fmt.Fprint(w, `{"choices":[{"message":{"content":"ok"}}]}`)
			case "/redirect/chat/completions", "/drive":
				http.Redirect(w, r, "/blocked", http.StatusTemporaryRedirect)
			default:
				t.Errorf("unexpected redirect to %q", r.URL.Path)
				w.WriteHeader(400)
			}
		}))
		t.Cleanup(server.Close)
		return server
	}
	upstream, first, second := listen("direct"), listen("first"), listen("second")
	seen := func(route string) string {
		t.Helper()
		select {
		case request := <-visits:
			if request.route != route {
				t.Fatalf("request used %s, want %s", request.route, route)
			}
			return request.addr
		default:
			t.Fatalf("request missing on %s", route)
			return ""
		}
	}
	model := owner.request("POST", "/agent/connections", object{"name": "test", "base_url": upstream.URL, "model": "mock"}, 200)
	if model["direct_connection"] != false || model["timezone"] != agentUsageZone.String() {
		t.Fatal("model defaults or usage timezone missing")
	}
	path := "/agent/connections/" + model["id"].(string)
	testModel := func(route string) string {
		t.Helper()
		owner.request("POST", path+"/test", object{}, 200)
		return seen(route)
	}
	testDrive := func(route string) {
		t.Helper()
		reply, err := drive.Get(upstream.URL + "/drive")
		if err != nil {
			t.Fatal(err)
		}
		reply.Body.Close()
		if reply.StatusCode != http.StatusTemporaryRedirect {
			t.Fatal("Drive followed a redirect")
		}
		seen(route)
	}
	owner.request("PUT", "/manage/providers", object{"version": 1, "proxy_mode": "custom", "proxy_url": first.URL}, 200)
	addr := testModel("first")
	owner.request("PUT", "/manage/providers", object{"version": 2, "proxy_mode": "custom", "auto_new": false}, 200)
	if testModel("first") != addr {
		t.Error("unchanged proxy settings discarded the pooled connection")
	}
	owner.request("PATCH", path, object{"version": 1, "direct_connection": true}, 200)
	testModel("direct")
	testDrive("first")
	owner.request("PUT", "/manage/providers", object{"version": 3, "proxy_mode": "custom", "proxy_url": second.URL}, 200)
	testDrive("second")
	owner.request("PATCH", path, object{"version": 2, "direct_connection": false}, 200)
	testModel("second")
	owner.request("PATCH", path, object{"version": 3, "base_url": upstream.URL + "/redirect"}, 200)
	owner.request("POST", path+"/test", object{}, 502)
	seen("second")
	owner.request("PUT", "/manage/providers", object{"version": 4, "proxy_mode": "direct"}, 200)
	testDrive("direct")

	// A missing provider credential file at startup must not silently enable
	// direct connections, even if the database row says direct.
	if _, err := s.db.Exec(ctx, `UPDATE music_provider_settings SET credentials='missing-fixture-secret'`); err != nil {
		t.Fatal(err)
	}
	restarted := &server{db: s.db, media: s.media}
	restarted.initOutboundHTTP(ctx)
	if reply, err := restarted.drive().client.Get(upstream.URL + "/drive"); err == nil {
		reply.Body.Close()
		t.Fatal("Drive bypassed the unavailable proxy configuration")
	}
	if len(visits) != 0 {
		t.Fatal("unavailable proxy sent a request")
	}
}
