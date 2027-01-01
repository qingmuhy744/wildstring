package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

func TestPluginAuthExpiry(t *testing.T) {
	ctx := t.Context()
	s, mux := readerTestServer(t)
	s.registerPlugins(mux)
	s.registerAgentNotifications(mux)
	exec := func(sql string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	exec(pluginSchema)
	exec(`INSERT INTO users(id,username,password_hash,profile,enabled) VALUES
		('other','other','x','owner',true),('disabled','disabled','x','owner',false);
		INSERT INTO source_plugins(id,manifest,package,enabled) VALUES ('auth-fixture',
		'{"id":"auth-fixture","name":"合成来源","runtime":"builtin","api_version":3,"capabilities":["lyrics","qr_login"],
		"settings":[{"key":"cookie","type":"secret"}]}','',true);
		INSERT INTO go_agent_notification_preferences(user_id,settings) VALUES ('other','{"telegram_enabled":true,"event_types":["task.completed"]}');
		INSERT INTO go_agent_telegram_targets(id,user_id,name,secret_ref,proxy_mode,group_chat,enabled,verified)
		VALUES ('active','owner','Active','unused','direct',false,true,true),
		('inactive','owner','Inactive','unused','direct',false,false,true),
		('filtered','other','Filtered','unused','direct',false,true,true)`)

	const id = "auth-fixture"
	const root = "/api/v1/manage/source-plugins"
	const path = root + "/" + id
	const authFailed = "source_plugin_auth_failed"
	var searchError error = failure(502, authFailed)
	qrStatus := "waiting"
	var qrError string
	registerNativePlugin(id, func(_ context.Context, method string, _ any, _, _ map[string]string) (json.RawMessage, error) {
		switch method {
		case "auth_qr_start":
			return json.RawMessage(`{"qr_url":"https://login.example/scan","session":{}}`), nil
		case "auth_qr_poll":
			if qrError != "" {
				return nil, failure(502, qrError)
			}
			if qrStatus == "authorized" {
				return json.RawMessage(`{"status":"authorized","secrets":{"cookie":"private-qr"}}`), nil
			}
			return json.Marshal(object{"status": qrStatus})
		default:
			return json.RawMessage(`[]`), searchError
		}
	})
	t.Cleanup(func() {
		nativePluginRegistryMu.Lock()
		defer nativePluginRegistryMu.Unlock()
		delete(nativePluginRegistry, id)
	})

	call := func(method, url string, input object, status int) object {
		t.Helper()
		data, _ := json.Marshal(input)
		r := httptest.NewRequest(method, url, bytes.NewReader(data))
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		r.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result object
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &result) != nil || strings.Contains(w.Body.String(), "private-") {
			t.Fatalf("%s %s: invalid response or secret leaked, status %d", method, url, w.Code)
		}
		return result
	}
	checkStatus := func(want string) any {
		t.Helper()
		p := call("GET", root, nil, 200)["items"].([]any)[0].(map[string]any)
		failed, exists := p["auth_failed_at"]
		if p["auth_status"] != want || !exists || (failed != nil) != (want == "expired") {
			t.Fatalf("expected %s, got status %v and failure time %v", want, p["auth_status"], failed)
		}
		return failed
	}
	checkAlerts := func(rounds int) {
		t.Helper()
		var total, owner, other, deliveries, active int
		err := s.db.QueryRow(ctx, `SELECT count(*),
			count(*) FILTER(WHERE user_id='owner' AND event_type='plugin.auth.expired' AND severity='warning' AND read_at IS NULL
				AND title='合成来源 登录已过期' AND summary LIKE '%管理中心%扫码%凭据%' AND summary NOT LIKE '%private-%'),
			count(*) FILTER(WHERE user_id='other' AND event_type='plugin.auth.expired'),
			(SELECT count(*) FROM go_agent_deliveries),
			(SELECT count(*) FROM go_agent_deliveries WHERE target_id='active')
			FROM go_agent_notifications`).Scan(&total, &owner, &other, &deliveries, &active)
		if err != nil || total != rounds*2 || owner != rounds || other != rounds || deliveries != rounds || active != rounds {
			t.Fatalf("want %d alerts per enabled owner, got total %d, owner %d, other %d, queued %d, active %d: %v", rounds, total, owner, other, deliveries, active, err)
		}
	}
	call("PUT", "/api/v1/agent/notification-preferences", object{"outbound_enabled": true, "min_severity": "warning", "event_types": []string{"plugin.auth.expired"}}, 200)
	call("POST", path+"/test", object{}, 502)
	checkStatus("ok")
	checkAlerts(0)
	call("PUT", path, object{"version": 1, "enabled": true, "config": object{"cookie": "private-old"}}, 200)
	p, err := getPlugin(ctx, s.db, id, true, false)
	if err != nil {
		t.Fatal(err)
	}
	// A failed QR login must leave the saved cookie usable and release its session.
	for _, code := range []string{authFailed, "source_plugin_worker_failed", ""} {
		login := call("POST", path+"/qr-login/start", object{}, 200)["login_id"].(string)
		input := object{"login_id": login}
		qrStatus, qrError = "expired", code
		if code != "" {
			if call("POST", path+"/qr-login/poll", input, 502)["detail"] != code {
				t.Fatal("QR poll lost the plugin error")
			}
		} else if call("POST", path+"/qr-login/poll", input, 200)["status"] != "expired" {
			t.Fatal("QR poll lost the plugin-reported expiry")
		}
		qrStatus, qrError = "waiting", ""
		if _, exists := s.pluginQR.entries[login]; exists {
			t.Errorf("terminal QR poll retained the session (error %q)", code)
		}
		checkStatus("ok")
		checkAlerts(0)
		current, err := getPlugin(ctx, s.db, id, false, false)
		if err != nil {
			t.Fatal(err)
		}
		secrets, err := s.pluginSecrets(current)
		if err != nil || current.Version != p.Version || secrets["cookie"] != "private-old" {
			t.Fatal("unsuccessful QR login changed the saved credentials")
		}
		if call("POST", path+"/qr-login/poll", input, 200)["status"] != "expired" {
			t.Fatal("terminal QR session was reusable")
		}
	}
	// Parallel workers may hold the same pre-failure snapshot throughout a batch.
	var workers sync.WaitGroup
	for range 5 {
		workers.Go(func() {
			for range 100 {
				_, err := s.callPlugin(ctx, p, "lyrics", object{})
				var problem apiError
				if !errors.As(err, &problem) || problem.code != authFailed {
					t.Error("plugin authentication failure lost during scan")
					return
				}
			}
		})
	}
	workers.Wait()
	first := checkStatus("expired")
	checkAlerts(1)
	call("POST", path+"/test", object{}, 502)
	searchError = failure(502, "source_plugin_worker_failed")
	call("POST", path+"/test", object{}, 502)
	if checkStatus("expired") != first {
		t.Fatal("repeated errors overwrote the first failure time")
	}
	searchError = nil
	if _, err := s.callPlugin(ctx, p, "search", "fixture"); err != nil {
		t.Fatal(err)
	}
	checkStatus("ok")
	searchError = failure(502, authFailed)
	call("POST", path+"/test", object{}, 502)
	checkStatus("expired")
	checkAlerts(1)

	// Queued owner notifications must not be delivered after a role change.
	exec("UPDATE users SET profile='user' WHERE id='owner'")
	var cancelled bool
	if !s.agentSendNextDelivery(ctx) || s.db.QueryRow(ctx, "SELECT status='cancelled' FROM go_agent_deliveries").Scan(&cancelled) != nil || !cancelled {
		t.Fatal("queued credential alert survived owner demotion")
	}
	exec("UPDATE users SET profile='owner' WHERE id='owner'")

	login := call("POST", path+"/qr-login/start", object{}, 200)["login_id"]
	checkStatus("expired")
	for _, status := range []string{"waiting", "scanned", "authorized"} {
		qrStatus = status
		reply := call("POST", path+"/qr-login/poll", object{"login_id": login}, 200)
		if status != "authorized" {
			checkStatus("expired")
		} else if reply["plugin"].(map[string]any)["auth_status"] != "ok" {
			t.Fatal("successful QR login still reports an expired session")
		}
	}
	checkStatus("ok")
	if err := s.expirePluginAuth(ctx, p); err != nil {
		t.Fatal(err)
	}
	checkStatus("ok")
	checkAlerts(1)
	call("POST", path+"/test", object{}, 502)
	checkStatus("expired")
	checkAlerts(2)
	saved := call("PUT", path, object{"version": 3, "enabled": true, "config": object{"cookie": "private-new"}}, 200)
	if saved["auth_status"] != "ok" || saved["auth_failed_at"] != nil {
		t.Fatal("manual credential update returned stale login state")
	}
	checkStatus("ok")
	call("POST", path+"/test", object{}, 502)
	checkStatus("expired")
	checkAlerts(3)
	call("PUT", path, object{"version": 4, "enabled": true, "clear_secrets": []string{"cookie"}}, 200)
	call("POST", path+"/test", object{}, 502)
	checkStatus("ok")
	checkAlerts(3)
}
