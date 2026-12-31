package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestTelegramVerificationDeliveryAndUnknownRetry(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("set WILDSTRING_TEST_POSTGRES_DSN to an isolated PostgreSQL database")
	}
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", t.TempDir())
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, serverSettingsSchema, agentSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	prefix, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	owner := prefix + "owner"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, owner)
	if _, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner')`, owner); err != nil {
		t.Fatal(err)
	}
	session := prefix + "session"
	if _, err = db.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,$2,now()+interval '1 day')`, tokenHash(session), owner); err != nil {
		t.Fatal(err)
	}
	messages := make(chan string, 10)
	var drop atomic.Bool
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Text string `json:"text"`
			Chat string `json:"chat_id"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.Chat != "123456" {
			http.Error(w, "bad request", 400)
			return
		}
		messages <- body.Text
		if drop.Swap(false) {
			conn, _, e := w.(http.Hijacker).Hijack()
			if e == nil {
				conn.Close()
			}
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true,"result":{"message_id":123}}`))
	}))
	defer provider.Close()
	previous := agentTelegramEndpoint
	agentTelegramEndpoint = provider.URL
	defer func() { agentTelegramEndpoint = previous }()
	s := &server{db: db}
	mux := http.NewServeMux()
	s.registerAgentNotifications(mux)
	s.registerAgentDeliveries(mux)
	call := func(method, path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: session})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	w := call("POST", "/api/v1/agent/telegram-targets", `{"name":"Synthetic","bot_token":"123456:abcdefghijklmnopqrstuv","chat_id":"123456","proxy_mode":"direct","enabled":false}`)
	if w.Code != 200 || strings.Contains(w.Body.String(), "abcdefghijklmnopqrstuv") || strings.Contains(w.Body.String(), "123456") {
		t.Fatalf("target: %d %s", w.Code, w.Body.String())
	}
	var target struct {
		ID      string `json:"id"`
		Version int    `json:"version"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &target); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/agent/notification-targets", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), target.ID) || !strings.Contains(w.Body.String(), `"kind":"telegram"`) ||
		!strings.Contains(w.Body.String(), `"has_secret":true`) || !strings.Contains(w.Body.String(), `"has_token":true`) {
		t.Fatalf("legacy Telegram target missing from unified list: %s", w.Body)
	}
	var ref string
	if err = db.QueryRow(ctx, `SELECT secret_ref FROM go_agent_telegram_targets WHERE id=$1`, target.ID).Scan(&ref); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(filepath.Join(agentSecretsDir(), ref))
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("target secret permissions: %v %v", info, err)
	}
	w = call("POST", "/api/v1/agent/telegram-targets/"+target.ID+"/verify-send", `{}`)
	if w.Code != 200 {
		t.Fatalf("verify send: %d %s", w.Code, w.Body.String())
	}
	verification := <-messages
	code := strings.TrimPrefix(verification, "WildString verification code: ")
	if len(code) != 6 || strings.Contains(w.Body.String(), code) {
		t.Fatal("verification code not kept private")
	}
	wrong := "000000"
	if code == wrong {
		wrong = "111111"
	}
	w = call("POST", "/api/v1/agent/telegram-targets/"+target.ID+"/verify", `{"code":"`+wrong+`"}`)
	if w.Code != 422 {
		t.Fatalf("wrong code: %d", w.Code)
	}
	w = call("POST", "/api/v1/agent/telegram-targets/"+target.ID+"/verify", `{"code":"`+code+`"}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"verified":true`) {
		t.Fatalf("verify: %d %s", w.Code, w.Body.String())
	}
	prefs := `{"telegram_enabled":true,"event_types":[],"min_severity":"info","quiet_start":null,"quiet_end":null,"timezone":"UTC"}`
	w = call("PUT", "/api/v1/agent/notification-preferences", prefs)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"outbound_enabled":true`) {
		t.Fatalf("preferences: %d %s", w.Code, w.Body.String())
	}
	emit := func() {
		t.Helper()
		tx, err := s.beginEvents(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if err = agentNotify(ctx, tx, owner, "inspection.completed", "Synthetic task", "Finished", nil, false); err != nil {
			tx.Rollback(ctx)
			t.Fatal(err)
		}
		if err = tx.Commit(ctx); err != nil {
			t.Fatal(err)
		}
	}
	emit()
	if !s.agentSendNextDelivery(ctx) {
		t.Fatal("delivery not processed")
	}
	if message := <-messages; !strings.Contains(message, "Synthetic task") {
		t.Fatal("notification text missing")
	}
	w = call("GET", "/api/v1/agent/deliveries", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"sent"`) {
		t.Fatalf("sent delivery: %d %s", w.Code, w.Body.String())
	}
	drop.Store(true)
	emit()
	if !s.agentSendNextDelivery(ctx) {
		t.Fatal("unknown delivery not processed")
	}
	<-messages
	var delivery string
	if err = db.QueryRow(ctx, `SELECT id FROM go_agent_deliveries WHERE status='unknown' AND target_id=$1`, target.ID).Scan(&delivery); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/deliveries/"+delivery+"/retry", `{}`)
	if w.Code != 409 {
		t.Fatalf("unknown retry without acknowledgement: %d", w.Code)
	}
	w = call("POST", "/api/v1/agent/deliveries/"+delivery+"/retry", `{"acknowledge_unknown":true}`)
	if w.Code != 200 {
		t.Fatalf("acknowledged retry: %d %s", w.Code, w.Body.String())
	}
	if !s.agentSendNextDelivery(ctx) {
		t.Fatal("retry not processed")
	}
	<-messages
	var status string
	if err = db.QueryRow(ctx, `SELECT status FROM go_agent_deliveries WHERE id=$1`, delivery).Scan(&status); err != nil || status != "sent" {
		t.Fatalf("retried delivery: %s %v", status, err)
	}
	imported := []byte(`{"bot_token":"123456:abcdefghijklmnopqrstuv","chat_id":"123456"}`)
	if err = os.WriteFile(filepath.Join(agentSecretsDir(), ref), imported, 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/notification-targets/"+target.ID+"/test", `{}`)
	if w.Code != 200 || <-messages != "WildString notification test: target verified." {
		t.Fatalf("test with imported Telegram target: %d %s", w.Code, w.Body)
	}
	start, end := "23:00", "07:00"
	if !agentQuietHours(agentNotificationSettings{QuietStart: &start, QuietEnd: &end, Timezone: "UTC"}, time.Date(2026, 1, 1, 2, 0, 0, 0, time.UTC)) {
		t.Fatal("overnight quiet hours not enforced")
	}
	w = call("DELETE", "/api/v1/agent/telegram-targets/"+target.ID, "")
	if w.Code != 200 {
		t.Fatalf("delete target: %d", w.Code)
	}
	if _, err = os.Stat(filepath.Join(agentSecretsDir(), ref)); !os.IsNotExist(err) {
		t.Fatalf("target secret not deleted: %v", err)
	}
}
