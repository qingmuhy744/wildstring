package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"io"
	"maps"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestZhiWireFormat(t *testing.T) {
	ctx := t.Context()
	msg := notificationMessage{Title: "检查", Summary: "已完成", Severity: "warning"}
	z := zhiSecret{TargetKey: " device_1 ", AESKey: "  \n "}
	summary, err := z.prepare(ctx, true)
	if err != nil || z.ServerURL != "https://push.qingmuhy.com" || summary != "push.qingmuhy.com · 明文" {
		t.Fatalf("default push endpoint: %q %v", summary, err)
	}
	payload, err := z.payload(msg)
	if err != nil || !maps.Equal(payload, object{"title": "检查", "body": "已完成", "group": "撒野", "level": "active", "device_key": "device_1"}) {
		t.Fatalf("plaintext device payload: %v %v", payload, err)
	}
	msg.Severity = "error"
	z.ServerURL, z.AESKey, z.Group = "https://push.example/tenant/private/push/", "  密钥🔑\n", "警报"
	summary, err = z.prepare(ctx, true)
	if err != nil || z.ServerURL != "https://push.example/tenant/private" || z.AESKey != "密钥🔑" || summary != "push.example · E2EE" {
		t.Fatalf("normalized encrypted endpoint: %q %v", summary, err)
	}
	// Use standard GCM with an explicit IV, as the Python client does.
	key := sha256.Sum256([]byte("密钥🔑"))
	block, err := aes.NewCipher(key[:])
	if err != nil {
		t.Fatal(err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		t.Fatal(err)
	}
	var previousIV []byte
	for _, target := range []string{"topic_one", "group_two", "device_three"} {
		z.TargetKey = target
		payload, err := z.payload(msg)
		field := "topic"
		if target == "device_three" {
			field = "device_key"
		}
		encoded, ok := payload["ciphertext"].(string)
		if err != nil || len(payload) != 2 || payload[field] != target || !ok || strings.ContainsAny(encoded, "\r\n") {
			t.Fatalf("unexpected encrypted envelope for %s: %v", target, err)
		}
		wire, err := base64.StdEncoding.Strict().DecodeString(encoded)
		if err != nil || len(wire) < 12+16 || bytes.Equal(wire[:12], previousIV) {
			t.Fatalf("invalid Base64 or repeated IV: %v", err)
		}
		previousIV = wire[:12]
		raw, err := gcm.Open(nil, wire[:12], wire[12:], nil)
		var body object
		if err != nil || json.Unmarshal(raw, &body) != nil ||
			!maps.Equal(body, object{"title": "检查", "body": "已完成", "group": "警报", "level": "timeSensitive"}) {
			t.Fatalf("decrypted body: %v %v", body, err)
		}
	}
}

func TestNotificationNetworkBoundaries(t *testing.T) {
	ctx := t.Context()
	for _, endpoint := range []string{"file:///tmp/local", "https://user:pass@example.org", "https://example.org/path#fragment", "/relative"} {
		if _, err := notificationURL(ctx, endpoint, true); err == nil {
			t.Fatalf("accepted malformed target %s", endpoint)
		}
	}
	for _, endpoint := range []string{"http://1.1.1.1", "https://127.0.0.1", "https://[::ffff:192.168.0.4]", "https://[::1]", "https://169.254.169.254", "https://localhost", "https://100.64.0.1"} {
		if _, err := notificationURL(ctx, endpoint, false); err == nil {
			t.Fatalf("accepted non-public member target %s", endpoint)
		}
	}
	s := &server{}
	old := lookupNotificationIPs
	defer func() { lookupNotificationIPs = old }()
	public := netip.MustParseAddr("1.1.1.1")
	answers := []netip.Addr{public}
	lookupNotificationIPs = func(_ context.Context, network, host string) ([]netip.Addr, error) {
		if network != "ip" || host != "notify.example" {
			t.Fatalf("unexpected lookup for %s %s", network, host)
		}
		return answers, nil
	}
	const endpoint = "https://notify.example:8443/notify"
	if _, err := notificationURL(ctx, endpoint, false); err != nil {
		t.Fatal(err)
	}
	req, _ := http.NewRequestWithContext(ctx, "POST", endpoint, nil)
	answers = append(answers, netip.MustParseAddr("10.0.0.1"))
	if _, err := s.publicPushTransport(req, "direct"); err == nil {
		t.Fatal("member endpoint was not checked for DNS rebinding before sending")
	}
	answers = []netip.Addr{public}
	s.outbound.configure("custom", "http://127.0.0.1:9999")
	for _, mode := range []string{"direct", "inherit"} {
		req, _ := http.NewRequestWithContext(ctx, "POST", endpoint, nil)
		tr, err := s.publicPushTransport(req, mode)
		if err != nil || req.Host != "notify.example:8443" || req.URL.Host != "1.1.1.1:8443" || tr.TLSClientConfig.ServerName != "notify.example" || (tr.Proxy != nil) != (mode == "inherit") {
			t.Fatalf("unpinned %s request or wrong proxy, Host or SNI: %v", mode, err)
		}
	}
}

func TestNotificationTargetsAndDeliveries(t *testing.T) {
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", t.TempDir())
	ctx, s := isolatedContractServer(t)
	mux := http.NewServeMux()
	s.registerAgentNotifications(mux)
	s.registerAgentDeliveries(mux)
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('member','member','x','user')`)
	for _, user := range []string{"owner", "member"} {
		exec(`INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 day')`, tokenHash(user), user)
	}
	actor, client := "owner", "web"
	call := func(method, path string, body object, status int) object {
		t.Helper()
		data, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		r := httptest.NewRequest(method, "/api/v1/agent/"+path, bytes.NewReader(data))
		r.Header.Set("X-Wildstring-Client", client)
		r.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result object
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &result) != nil {
			t.Fatalf("%s %s: got %d want %d: %s", method, path, w.Code, status, w.Body)
		}
		for _, sensitive := range []string{"private-route", "private-query", "only-secret", "only-token", "topic_private", "private-group", "remote-error"} {
			if strings.Contains(w.Body.String(), sensitive) {
				t.Fatalf("%s %s: exposed a private field", method, path)
			}
		}
		return result
	}

	const prefs = "notification-preferences"
	settings := call("GET", prefs, nil, 200)
	if settings["outbound_enabled"] != false || settings["telegram_enabled"] != false {
		t.Fatalf("default outbound preferences: %v", settings)
	}
	if saved := call("PUT", prefs, object{"outbound_enabled": true}, 200); saved["telegram_enabled"] != true || saved["min_severity"] != "info" || saved["timezone"] != "Asia/Shanghai" {
		t.Fatal(saved)
	}
	for _, test := range []struct {
		client, key string
		value, echo bool
	}{
		{"web", "telegram_enabled", true, true}, {"android", "outbound_enabled", false, true},
		{"web", "outbound_enabled", true, false}, {"android", "telegram_enabled", false, false}, {"web", "outbound_enabled", true, false},
	} {
		client = test.client
		if !test.echo {
			delete(settings, "outbound_enabled")
			delete(settings, "telegram_enabled")
		}
		settings[test.key] = test.value
		saved := call("PUT", prefs, settings, 200)
		replayed := call("PUT", prefs, settings, 200)
		settings = call("GET", prefs, nil, 200)
		for _, response := range []object{saved, replayed, settings} {
			if response["outbound_enabled"] != test.value || response["telegram_enabled"] != test.value {
				t.Fatalf("outbound preferences diverged after %+v: %v", test, response)
			}
		}
	}

	const targets = "notification-targets"
	// Simulate the original schema with an existing target and repeated upgrades.
	exec(`ALTER TABLE go_agent_telegram_targets DROP COLUMN kind, DROP COLUMN summary;
		INSERT INTO go_agent_telegram_targets(id,user_id,name,secret_ref,proxy_mode,group_chat) VALUES('legacy','owner','old','only-secret','direct',false)`)
	exec(agentDeliverySchema)
	exec(agentDeliverySchema)
	legacy := call("GET", targets, nil, 200)["items"].([]any)[0].(map[string]any)
	if legacy["kind"] != "telegram" || legacy["summary"] != "" || legacy["verified"] != false {
		t.Fatalf("legacy target changed: %v", legacy)
	}
	call("DELETE", targets+"/legacy", nil, 200)

	var webhookStatus, zhiStatus atomic.Int32
	webhookStatus.Store(204)
	zhiStatus.Store(200)
	var webhookCalls, zhiCalls atomic.Int32
	hooks := make(chan object, 8)
	nextHook := func() object {
		t.Helper()
		select {
		case msg := <-hooks:
			return msg
		default:
			t.Fatal("missing webhook request")
			return nil
		}
	}
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, err := io.ReadAll(r.Body)
		var msg object
		if err != nil || r.Method != "POST" || r.Header.Get("Content-Type") != "application/json" || json.Unmarshal(raw, &msg) != nil {
			t.Error("invalid push request")
			w.WriteHeader(400)
			return
		}
		switch r.URL.Path {
		case "/private-route":
			webhookCalls.Add(1)
			mac := hmac.New(sha256.New, []byte("only-secret"))
			mac.Write(raw)
			if r.Header.Get("Authorization") != "Bearer only-token" || r.Header.Get("X-Wildstring-Signature") != "sha256="+hex.EncodeToString(mac.Sum(nil)) || r.URL.RawQuery != "key=private-query" {
				t.Error("webhook request missing auth, raw-body signature or query")
			}
			timestamp, _ := msg["timestamp"].(string)
			if _, err = time.Parse(time.RFC3339, timestamp); err != nil || len(msg) != 6 {
				t.Errorf("webhook timestamp or field count: %v", msg)
			}
			hooks <- msg
			w.Header().Set("Retry-After", "180")
			w.Header().Set("Location", "/unexpected")
			w.WriteHeader(int(webhookStatus.Load()))
		case "/private-route/push":
			zhiCalls.Add(1)
			if len(msg) != 2 || msg["topic"] != "topic_private" || msg["ciphertext"] == nil || r.Header.Get("Authorization") != "" {
				t.Error("invalid encrypted push envelope")
			}
			w.WriteHeader(int(zhiStatus.Load()))
		default:
			t.Error("unexpected endpoint or followed redirect")
			w.WriteHeader(400)
		}
		_, _ = w.Write([]byte("remote-error"))
	}))
	defer receiver.Close()

	zhi := object{"kind": "zhi", "name": "Phone", "server_url": receiver.URL + "/private-route/push/", "target_key": "topic_private", "aes_key": "  only-secret\n", "group": "private-group"}
	hook := object{"kind": "webhook", "name": "Receiver", "webhook_url": receiver.URL + "/private-route?key=private-query", "secret": "only-secret", "bearer_token": "only-token", "enabled": false, "proxy_mode": "direct"}
	actor = "member"
	for _, body := range []object{zhi, hook} {
		call("POST", targets, body, 422)
	}
	actor = "owner"
	for _, test := range []struct {
		body       object
		key, value string
	}{
		{zhi, "target_key", " "}, {zhi, "target_key", strings.Repeat("长", 161)}, {zhi, "aes_key", strings.Repeat("密", 201)},
		{hook, "secret", strings.Repeat("a", 257)}, {hook, "bearer_token", strings.Repeat("b", 513)}, {hook, "bearer_token", "invalid\nheader"},
		{hook, "webhook_url", ""}, {hook, "name", " "}, {hook, "name", strings.Repeat("长", 101)}, {hook, "proxy_mode", "proxy"}, {hook, "kind", "unknown"},
	} {
		bad := maps.Clone(test.body)
		bad[test.key] = test.value
		call("POST", targets, bad, 422)
	}
	phone := call("POST", targets, zhi, 200)
	receiverTarget := call("POST", targets, hook, 200)
	host := strings.TrimPrefix(receiver.URL, "http://")
	if phone["summary"] != host+" · E2EE" || receiverTarget["summary"] != host || phone["enabled"] != true || receiverTarget["enabled"] != false {
		t.Fatalf("unexpected target summaries or initial status: %v %v", phone, receiverTarget)
	}
	for _, target := range []object{phone, receiverTarget} {
		if target["has_token"] != true || target["has_secret"] != true || target["verified"] != true || len(target) != 11 {
			t.Fatalf("incomplete public target: %v", target)
		}
		path := targets + "/" + target["id"].(string)
		call("POST", path+"/verify-send", object{}, 409)
		call("POST", path+"/verify", object{}, 409)
	}
	phonePath := targets + "/" + phone["id"].(string)
	hookPath := targets + "/" + receiverTarget["id"].(string)
	call("POST", hookPath+"/test", object{}, 409)
	call("PATCH", hookPath, object{"version": 1, "enabled": true}, 200)
	call("PATCH", hookPath, object{"version": 1, "enabled": false}, 409)
	actor = "member"
	call("POST", hookPath+"/test", object{}, 404)
	if call("GET", targets, nil, 200)["total"] != float64(0) {
		t.Fatal("member saw another account's targets")
	}
	actor = "owner"
	if call("GET", "telegram-targets", nil, 200)["total"] != float64(2) {
		t.Fatal("legacy route did not share the unified list")
	}
	exec("UPDATE users SET profile='user' WHERE id='owner'")
	call("POST", hookPath+"/test", object{}, 502)
	if webhookCalls.Load() != 0 {
		t.Fatal("former owner was able to reach the internal endpoint")
	}
	exec("UPDATE users SET profile='owner' WHERE id='owner'")
	call("POST", phonePath+"/test", object{}, 200)
	call("POST", hookPath+"/test", object{}, 200)
	if webhookCalls.Load() != 1 || zhiCalls.Load() != 1 || nextHook()["event_type"] != "notification.test" {
		t.Fatal("target tests did not reach both receivers")
	}
	webhookStatus.Store(307)
	call("POST", hookPath+"/test", object{}, 502)
	nextHook()
	webhookStatus.Store(429)
	zhiStatus.Store(503)

	emit := func() {
		t.Helper()
		tx, err := s.beginEvents(ctx)
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback(ctx)
		if err = agentNotify(ctx, tx, "owner", "inspection.completed", "检查结束", "完成 <ok>", nil, false); err != nil {
			t.Fatal(err)
		}
		if err = tx.Commit(ctx); err != nil {
			t.Fatal(err)
		}
	}
	emit()
	if !s.agentSendNextDelivery(ctx) || !s.agentSendNextDelivery(ctx) || s.agentSendNextDelivery(ctx) {
		t.Fatal("expected two deliveries followed by backoff")
	}
	first := nextHook()
	if first["event_id"] == "" || first["event_type"] != "inspection.completed" || first["title"] != "检查结束" || first["summary"] != "完成 <ok>" || first["severity"] != "info" {
		t.Fatalf("webhook event: %v", first)
	}
	deliveries := func() []any { return call("GET", "deliveries", nil, 200)["items"].([]any) }
	for _, item := range deliveries() {
		d := item.(map[string]any)
		kind := d["target_kind"].(string)
		next, err := time.Parse(time.RFC3339, d["next_attempt_at"].(string))
		if err != nil || (kind == "webhook" && time.Until(next) < 160*time.Second) {
			t.Fatalf("Retry-After ignored: %v", d)
		}
		if d["status"] != "retry_wait" || d["event_id"] != first["event_id"] ||
			(kind == "webhook" && (d["target_name"] != "Receiver" || d["error_code"] != "webhook_rate_limited")) ||
			(kind == "zhi" && (d["target_name"] != "Phone" || d["error_code"] != "zhi_server_error")) {
			t.Fatalf("retry metadata: %v", d)
		}
		call("POST", "deliveries/"+d["id"].(string)+"/retry", object{}, 200)
	}
	webhookStatus.Store(204)
	zhiStatus.Store(200)
	if !s.agentSendNextDelivery(ctx) || !s.agentSendNextDelivery(ctx) || !maps.Equal(first, nextHook()) {
		t.Fatal("manual retry lost the original event identity")
	}
	for _, item := range deliveries() {
		d := item.(map[string]any)
		if d["status"] != "sent" || d["attempt"] != float64(2) {
			t.Fatalf("retry not sent: %v", d)
		}
	}
	emit()
	exec("UPDATE go_agent_deliveries SET status='sending' WHERE status='queued'")
	if err := s.recoverAgentDeliveries(ctx); err != nil {
		t.Fatal(err)
	}
	var unknown int
	for _, item := range deliveries() {
		d := item.(map[string]any)
		if d["status"] == "unknown" && d["error_code"] == d["target_kind"].(string)+"_outcome_unknown" {
			unknown++
		}
	}
	if unknown != 2 {
		t.Fatal("crash recovery lost the original channel")
	}
	emit()
	call("PATCH", hookPath, object{"version": 2, "enabled": false}, 200)
	call("DELETE", phonePath, nil, 200)
	if s.agentSendNextDelivery(ctx) {
		t.Fatal("pending items for disabled/deleted targets were not cancelled")
	}
}
