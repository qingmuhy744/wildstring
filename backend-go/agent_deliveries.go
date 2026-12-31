package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const agentDeliverySchema = `
CREATE TABLE IF NOT EXISTS go_agent_telegram_targets (
 id text PRIMARY KEY,user_id text NOT NULL REFERENCES users ON DELETE CASCADE,name text NOT NULL,
 secret_ref text NOT NULL,proxy_mode text NOT NULL,group_chat boolean NOT NULL,enabled boolean NOT NULL DEFAULT false,
 verified boolean NOT NULL DEFAULT false,version integer NOT NULL DEFAULT 1,verification_hash text,
 verification_expires_at timestamptz,verification_attempts integer NOT NULL DEFAULT 0,deleted_at timestamptz,
 created_at timestamptz NOT NULL DEFAULT now());
ALTER TABLE go_agent_telegram_targets ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'telegram';
ALTER TABLE go_agent_telegram_targets ADD COLUMN IF NOT EXISTS summary text NOT NULL DEFAULT '';
CREATE TABLE IF NOT EXISTS go_agent_deliveries (
 id text PRIMARY KEY,event_id text NOT NULL REFERENCES go_agent_notifications ON DELETE CASCADE,
 target_id text NOT NULL REFERENCES go_agent_telegram_targets ON DELETE CASCADE,target_version integer NOT NULL,
 status text NOT NULL DEFAULT 'queued',attempt integer NOT NULL DEFAULT 0,next_attempt_at timestamptz NOT NULL DEFAULT now(),
 error_code text,message_id text,created_at timestamptz NOT NULL DEFAULT now(),updated_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(event_id,target_id));
CREATE INDEX IF NOT EXISTS go_agent_deliveries_due ON go_agent_deliveries(status,next_attempt_at);
`

var agentTelegramEndpoint = "https://api.telegram.org"
var agentTelegramToken = regexp.MustCompile(`^[0-9]{3,20}:[A-Za-z0-9_-]{20,100}$`)
var agentTelegramChat = regexp.MustCompile(`^-?[0-9]{1,30}$`)

type telegramSecret struct {
	Token   string `json:"token"`
	ChatID  string `json:"chat_id"`
	TopicID *int64 `json:"topic_id"`
}
type notificationTarget struct {
	ID, Kind, Name, Summary, SecretRef, ProxyMode string
	Group, Enabled, Verified                      bool
	Version                                       int
	Created                                       time.Time
}

func (s *server) registerAgentDeliveries(mux *http.ServeMux) {
	const targets = "/api/v1/agent/notification-targets"
	const legacy = "/api/v1/agent/telegram-targets"
	mux.HandleFunc("GET "+targets, s.agentOrSession("notifications:read", s.agentNotificationTargets))
	mux.HandleFunc("POST "+targets+"/{target}/test", s.agentOrSession("personal:write", s.agentNotificationTest))
	mux.HandleFunc("GET "+legacy, s.protected(s.agentNotificationTargets))
	mux.HandleFunc("POST "+legacy+"/{target}/test", s.protected(s.agentNotificationTest))
	for _, path := range []string{targets, legacy} {
		mux.HandleFunc("POST "+path, s.protected(s.agentNotificationCreate))
		mux.HandleFunc("POST "+path+"/{target}/verify-send", s.protected(s.agentTelegramVerifySend))
		mux.HandleFunc("POST "+path+"/{target}/verify", s.protected(s.agentTelegramVerify))
		mux.HandleFunc("PATCH "+path+"/{target}", s.protected(s.agentNotificationUpdate))
		mux.HandleFunc("DELETE "+path+"/{target}", s.protected(s.agentNotificationDelete))
	}
	mux.HandleFunc("GET /api/v1/agent/deliveries", s.protected(s.agentDeliveries))
	mux.HandleFunc("POST /api/v1/agent/deliveries/{delivery}/retry", s.protected(s.agentDeliveryRetry))
}

const notificationTargetColumns = `id,kind,name,summary,secret_ref,proxy_mode,group_chat,enabled,verified,version,created_at`

func scanNotificationTarget(row pgx.Row) (notificationTarget, error) {
	var t notificationTarget
	err := row.Scan(&t.ID, &t.Kind, &t.Name, &t.Summary, &t.SecretRef, &t.ProxyMode, &t.Group, &t.Enabled, &t.Verified, &t.Version, &t.Created)
	if errors.Is(err, pgx.ErrNoRows) {
		return t, failure(404, "telegram_target_not_found")
	}
	return t, err
}

func loadNotificationTarget(ctx context.Context, db queryable, u user, id string) (notificationTarget, error) {
	return scanNotificationTarget(db.QueryRow(ctx, `SELECT `+notificationTargetColumns+` FROM go_agent_telegram_targets WHERE id=$1 AND user_id=$2 AND deleted_at IS NULL`, id, u.ID))
}

func targetDoc(t notificationTarget) object {
	return object{"id": t.ID, "kind": t.Kind, "name": t.Name, "summary": t.Summary, "has_secret": true, "has_token": true,
		"verified": t.Verified, "enabled": t.Enabled, "version": t.Version, "created_at": t.Created, "proxy_mode": t.ProxyMode}
}

func (s *server) agentNotificationTargets(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	ctx := r.Context()
	var total int
	const filter = ` FROM go_agent_telegram_targets WHERE user_id=$1 AND deleted_at IS NULL`
	if err = s.db.QueryRow(ctx, `SELECT count(*)`+filter, u.ID).Scan(&total); err != nil {
		return err
	}
	rows, err := s.db.Query(ctx, `SELECT `+notificationTargetColumns+filter+` ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3`, u.ID, limit, offset)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		t, err := scanNotificationTarget(rows)
		if err != nil {
			return err
		}
		items = append(items, targetDoc(t))
	}
	if err = rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}

func (s *server) agentNotificationCreate(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Name      string `json:"name"`
		Kind      string `json:"kind"`
		ProxyMode string `json:"proxy_mode"`
		Enabled   *bool  `json:"enabled"`
		BotToken  string `json:"bot_token"`
		ChatID    string `json:"chat_id"`
		TopicID   *int64 `json:"topic_id"`
		zhiSecret
		webhookSecret
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Name = strings.TrimSpace(body.Name)
	if body.Kind == "" {
		body.Kind = "telegram"
	}
	if body.ProxyMode == "" {
		body.ProxyMode = "inherit"
	}
	if body.Name == "" || utf8.RuneCountInString(body.Name) > 100 || (body.ProxyMode != "inherit" && body.ProxyMode != "direct") {
		return failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	var secret any
	var summary string
	var group bool
	verified := body.Kind != "telegram"
	enabled := verified && (body.Enabled == nil || *body.Enabled)
	switch body.Kind {
	case "telegram":
		body.ChatID = strings.TrimSpace(body.ChatID)
		if !agentTelegramToken.MatchString(body.BotToken) || !agentTelegramChat.MatchString(body.ChatID) || (body.TopicID != nil && *body.TopicID < 1) || (body.Enabled != nil && *body.Enabled) {
			return failure(422, "agent_invalid_input")
		}
		group = strings.HasPrefix(body.ChatID, "-")
		if group && u.Profile != "owner" {
			return failure(403, "admin_required")
		}
		secret = telegramSecret{Token: body.BotToken, ChatID: body.ChatID, TopicID: body.TopicID}
	case "zhi":
		host, err := body.zhiSecret.prepare(ctx, u.Profile == "owner")
		if err != nil {
			return err
		}
		secret, summary = body.zhiSecret, host
	case "webhook":
		host, err := body.webhookSecret.prepare(ctx, u.Profile == "owner")
		if err != nil {
			return err
		}
		secret, summary = body.webhookSecret, host
	default:
		return failure(422, "agent_invalid_input")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	data, err := json.Marshal(secret)
	if err != nil {
		return err
	}
	ref, err := agentStoreSecret(string(data))
	if err != nil {
		return failure(503, "agent_secret_unavailable")
	}
	t, err := scanNotificationTarget(s.db.QueryRow(ctx, `INSERT INTO go_agent_telegram_targets(id,user_id,kind,name,summary,secret_ref,proxy_mode,group_chat,enabled,verified)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) RETURNING `+notificationTargetColumns,
		id, u.ID, body.Kind, body.Name, summary, ref, body.ProxyMode, group, enabled, verified))
	if err != nil {
		agentDeleteSecret(&ref)
		return err
	}
	writeJSON(w, 200, targetDoc(t))
	return nil
}

type deliveryFailure struct {
	code       string
	unknown    bool
	retryAfter int
}

func (s *server) agentSendTelegram(ctx context.Context, target notificationTarget, text string) (string, *deliveryFailure) {
	data, err := os.ReadFile(filepath.Join(agentSecretsDir(), target.SecretRef))
	if err != nil {
		return "", &deliveryFailure{code: "agent_secret_unavailable"}
	}
	var secret struct {
		telegramSecret
		ImportedToken string `json:"bot_token"` // SQLite imports use the original field name.
	}
	if json.Unmarshal(data, &secret) != nil {
		return "", &deliveryFailure{code: "agent_secret_unavailable"}
	}
	if secret.Token == "" {
		secret.Token = secret.ImportedToken
	}
	if !agentTelegramToken.MatchString(secret.Token) {
		return "", &deliveryFailure{code: "agent_secret_unavailable"}
	}
	payload := object{"chat_id": secret.ChatID, "text": text, "disable_web_page_preview": true}
	if secret.TopicID != nil {
		payload["message_thread_id"] = *secret.TopicID
	}
	raw, _ := json.Marshal(payload)
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(agentTelegramEndpoint, "/")+"/bot"+secret.Token+"/sendMessage", bytes.NewReader(raw))
	if err != nil {
		return "", &deliveryFailure{code: "telegram_request_failed"}
	}
	req.Header.Set("Content-Type", "application/json")
	transport := http.DefaultTransport.(*http.Transport).Clone()
	if target.ProxyMode == "direct" {
		transport.Proxy = nil
	} else {
		cfg, creds, _, loadErr := s.loadProviders(ctx, s.db, false)
		if loadErr != nil {
			return "", &deliveryFailure{code: "network_settings_unavailable"}
		}
		switch cfg.ProxyMode {
		case "direct":
			transport.Proxy = nil
		case "custom":
			proxy, parseErr := parseProviderProxy(creds.ProxyURL)
			if parseErr != nil || proxy == nil {
				return "", &deliveryFailure{code: "invalid_proxy_settings"}
			}
			transport.Proxy = http.ProxyURL(proxy)
		default:
			transport.Proxy = http.ProxyFromEnvironment
		}
	}
	client := http.Client{Timeout: 20 * time.Second, Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Do(req)
	if err != nil {
		return "", &deliveryFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	defer response.Body.Close()
	data, err = io.ReadAll(io.LimitReader(response.Body, 65537))
	if err != nil || len(data) > 65536 {
		return "", &deliveryFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	var result struct {
		OK     bool `json:"ok"`
		Result struct {
			MessageID json.Number `json:"message_id"`
		} `json:"result"`
		Parameters struct {
			RetryAfter int `json:"retry_after"`
		} `json:"parameters"`
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	if decoder.Decode(&result) != nil {
		return "", &deliveryFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	if response.StatusCode == 429 || result.Parameters.RetryAfter > 0 {
		return "", &deliveryFailure{code: "telegram_rate_limited", retryAfter: max(result.Parameters.RetryAfter, 60)}
	}
	if response.StatusCode >= 500 {
		return "", &deliveryFailure{code: "telegram_server_error", retryAfter: 60}
	}
	if response.StatusCode < 200 || response.StatusCode >= 300 || !result.OK {
		return "", &deliveryFailure{code: "telegram_rejected"}
	}
	if result.Result.MessageID == "" {
		return "", &deliveryFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	return string(result.Result.MessageID), nil
}
func (s *server) agentTelegramVerifySend(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	target, err := loadNotificationTarget(r.Context(), s.db, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	if target.Kind != "telegram" {
		return failure(409, "notification_verification_not_required")
	}
	if target.Group && u.Profile != "owner" {
		return failure(403, "admin_required")
	}
	number, err := rand.Int(rand.Reader, big.NewInt(1000000))
	if err != nil {
		return err
	}
	code := fmt.Sprintf("%06d", number.Int64())
	if _, problem := s.agentSendTelegram(r.Context(), target, "WildString verification code: "+code); problem != nil {
		return failure(502, problem.code)
	}
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_telegram_targets SET verification_hash=$1,verification_expires_at=now()+interval '10 minutes',verification_attempts=0 WHERE id=$2 AND user_id=$3 AND version=$4 AND deleted_at IS NULL`, tokenHash(target.ID+":"+code), target.ID, u.ID, target.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "telegram_target_version_conflict")
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) agentTelegramVerify(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Code string `json:"code"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var hash *string
	var expires *time.Time
	var attempts int
	var group bool
	var kind string
	err = tx.QueryRow(ctx, `SELECT verification_hash,verification_expires_at,verification_attempts,group_chat,kind FROM go_agent_telegram_targets WHERE id=$1 AND user_id=$2 AND deleted_at IS NULL FOR UPDATE`, r.PathValue("target"), u.ID).Scan(&hash, &expires, &attempts, &group, &kind)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "telegram_target_not_found")
	}
	if err != nil {
		return err
	}
	if kind != "telegram" {
		return failure(409, "notification_verification_not_required")
	}
	if len(body.Code) != 6 {
		return failure(422, "agent_invalid_input")
	}
	if group && u.Profile != "owner" {
		return failure(403, "admin_required")
	}
	if hash == nil || expires == nil || time.Now().After(*expires) || attempts >= 5 || subtle.ConstantTimeCompare([]byte(*hash), []byte(tokenHash(r.PathValue("target")+":"+body.Code))) != 1 {
		_, err = tx.Exec(ctx, `UPDATE go_agent_telegram_targets SET verification_attempts=verification_attempts+1 WHERE id=$1`, r.PathValue("target"))
		if err != nil {
			return err
		}
		if err = tx.Commit(ctx); err != nil {
			return err
		}
		return failure(422, "telegram_verification_invalid")
	}
	_, err = tx.Exec(ctx, `UPDATE go_agent_telegram_targets SET verified=true,enabled=true,verification_hash=NULL,verification_expires_at=NULL,verification_attempts=0,version=version+1 WHERE id=$1`, r.PathValue("target"))
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	target, err := loadNotificationTarget(ctx, s.db, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, targetDoc(target))
	return nil
}
func (s *server) agentNotificationTest(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	target, err := loadNotificationTarget(r.Context(), s.db, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	if !target.Enabled && target.Kind != "telegram" {
		return failure(409, "notification_target_disabled")
	}
	if !target.Verified || !target.Enabled {
		return failure(409, "telegram_target_unverified")
	}
	if target.Group && u.Profile != "owner" {
		return failure(403, "admin_required")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	message, problem := s.agentSendNotification(r.Context(), target, u.Profile == "owner", notificationMessage{
		ID: id, Event: "notification.test", Severity: "info", Title: "撒野 · 通知测试", Summary: "通知目标已连接。", Created: time.Now(),
	})
	if problem != nil {
		return failure(502, problem.code)
	}
	writeJSON(w, 200, object{"ok": true, "message_id": message, "scope": "target_delivery"})
	return nil
}
func (s *server) agentNotificationUpdate(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Enabled bool `json:"enabled"`
		Version int  `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	target, err := loadNotificationTarget(ctx, tx, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	if target.Version != body.Version {
		return failure(409, target.Kind+"_target_version_conflict")
	}
	if body.Enabled && !target.Verified {
		return failure(409, "telegram_target_unverified")
	}
	if body.Enabled && target.Group && u.Profile != "owner" {
		return failure(403, "admin_required")
	}
	result, err := tx.Exec(ctx, `UPDATE go_agent_telegram_targets SET enabled=$1,version=version+1 WHERE id=$2 AND version=$3`, body.Enabled, target.ID, body.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, target.Kind+"_target_version_conflict")
	}
	if !body.Enabled {
		if _, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='cancelled',error_code='target_disabled',updated_at=now() WHERE target_id=$1 AND status IN ('queued','retry_wait')`, target.ID); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	target, err = loadNotificationTarget(ctx, s.db, u, target.ID)
	if err != nil {
		return err
	}
	writeJSON(w, 200, targetDoc(target))
	return nil
}
func (s *server) agentNotificationDelete(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	target, err := loadNotificationTarget(ctx, tx, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_telegram_targets SET deleted_at=now(),enabled=false,version=version+1 WHERE id=$1`, target.ID); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='cancelled',error_code='target_deleted',updated_at=now() WHERE target_id=$1 AND status IN ('queued','retry_wait')`, target.ID); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	agentDeleteSecret(&target.SecretRef)
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func agentSeverity(value string) int {
	switch value {
	case "warning":
		return 1
	case "error":
		return 2
	default:
		return 0
	}
}
func agentDeliveryAllowed(settings agentNotificationSettings, event, severity string) bool {
	if !settings.Enabled || agentSeverity(severity) < agentSeverity(settings.MinSeverity) {
		return false
	}
	if len(settings.EventTypes) == 0 {
		return true
	}
	for _, value := range settings.EventTypes {
		if value == event {
			return true
		}
	}
	return false
}
func agentQueueDeliveries(ctx context.Context, tx pgx.Tx, userID, eventID, event, severity string) error {
	var raw []byte
	err := tx.QueryRow(ctx, `SELECT settings FROM go_agent_notification_preferences WHERE user_id=$1`, userID).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	var settings agentNotificationSettings
	if err = json.Unmarshal(raw, &settings); err != nil {
		return err
	}
	if !agentDeliveryAllowed(settings, event, severity) {
		return nil
	}
	rows, err := tx.Query(ctx, `SELECT id,version FROM go_agent_telegram_targets WHERE user_id=$1 AND verified AND enabled AND deleted_at IS NULL`, userID)
	if err != nil {
		return err
	}
	type target struct {
		id      string
		version int
	}
	targets := []target{}
	for rows.Next() {
		var t target
		if err = rows.Scan(&t.id, &t.version); err != nil {
			rows.Close()
			return err
		}
		targets = append(targets, t)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, target := range targets {
		id, err := agentID()
		if err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO go_agent_deliveries(id,event_id,target_id,target_version) VALUES($1,$2,$3,$4) ON CONFLICT(event_id,target_id) DO NOTHING`, id, eventID, target.id, target.version); err != nil {
			return err
		}
	}
	return nil
}
func (s *server) agentDeliveries(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT d.*,t.kind AS target_kind,t.name AS target_name FROM go_agent_deliveries d JOIN go_agent_telegram_targets t ON t.id=d.target_id WHERE t.user_id=$1),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(jsonb_build_object('id',id,'event_id',event_id,'target_id',target_id,'target_name',target_name,'target_kind',target_kind,'status',status,'attempt',attempt,'next_attempt_at',next_attempt_at,'error_code',error_code,'message_id',message_id,'trace_id',event_id) ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentDeliveryRetry(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		AcknowledgeUnknown bool `json:"acknowledge_unknown"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var status string
	err = tx.QueryRow(ctx, `SELECT d.status FROM go_agent_deliveries d JOIN go_agent_telegram_targets t ON t.id=d.target_id WHERE d.id=$1 AND t.user_id=$2 FOR UPDATE OF d`, r.PathValue("delivery"), u.ID).Scan(&status)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "delivery_not_found")
	}
	if err != nil {
		return err
	}
	if status == "unknown" && !body.AcknowledgeUnknown {
		return failure(409, "delivery_outcome_unknown")
	}
	if status != "unknown" && status != "failed" && status != "retry_wait" {
		return failure(409, "delivery_not_retryable")
	}
	_, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='queued',next_attempt_at=now(),error_code=NULL,updated_at=now() WHERE id=$1`, r.PathValue("delivery"))
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) recoverAgentDeliveries(ctx context.Context) error {
	_, err := s.db.Exec(ctx, `UPDATE go_agent_deliveries d SET status='unknown',error_code=t.kind||'_outcome_unknown',updated_at=now() FROM go_agent_telegram_targets t WHERE t.id=d.target_id AND d.status='sending'`)
	return err
}
func (s *server) runAgentDeliveries(ctx context.Context) {
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		for i := 0; i < 20 && s.agentSendNextDelivery(ctx); i++ {
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}
func agentQuietHours(settings agentNotificationSettings, now time.Time) bool {
	if settings.QuietStart == nil || settings.QuietEnd == nil || *settings.QuietStart == *settings.QuietEnd {
		return false
	}
	zone, err := time.LoadLocation(settings.Timezone)
	if err != nil {
		return false
	}
	clock := now.In(zone).Format("15:04")
	start, end := *settings.QuietStart, *settings.QuietEnd
	if start < end {
		return clock >= start && clock < end
	}
	return clock >= start || clock < end
}
func (s *server) agentSendNextDelivery(ctx context.Context) bool {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return false
	}
	defer tx.Rollback(ctx)
	var id string
	var msg notificationMessage
	var t notificationTarget
	var targetVersion int
	var enabled bool
	var profile string
	var raw []byte
	err = tx.QueryRow(ctx, `SELECT d.id,d.target_version,n.id,n.event_type,n.title,n.summary,n.severity,n.created_at,
		t.kind,t.secret_ref,t.proxy_mode,t.group_chat,t.enabled,t.verified,t.version,u.enabled,u.profile,coalesce(p.settings,'{}'::jsonb)
		FROM go_agent_deliveries d JOIN go_agent_telegram_targets t ON t.id=d.target_id JOIN users u ON u.id=t.user_id
		JOIN go_agent_notifications n ON n.id=d.event_id LEFT JOIN go_agent_notification_preferences p ON p.user_id=u.id
		WHERE d.status IN ('queued','retry_wait') AND d.next_attempt_at<=now() AND t.deleted_at IS NULL
		ORDER BY d.next_attempt_at,d.id FOR UPDATE OF d SKIP LOCKED LIMIT 1`).Scan(
		&id, &targetVersion, &msg.ID, &msg.Event, &msg.Title, &msg.Summary, &msg.Severity, &msg.Created,
		&t.Kind, &t.SecretRef, &t.ProxyMode, &t.Group, &t.Enabled, &t.Verified, &t.Version, &enabled, &profile, &raw)
	if err != nil {
		return false
	}
	var settings agentNotificationSettings
	if json.Unmarshal(raw, &settings) != nil {
		return false
	}
	ownerOnly := t.Group || msg.Event == "library.task.completed" || msg.Event == pluginAuthExpiredEvent
	if !enabled || !t.Enabled || !t.Verified || t.Version != targetVersion || (ownerOnly && profile != "owner") || !agentDeliveryAllowed(settings, msg.Event, msg.Severity) {
		_, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='cancelled',error_code='delivery_authorization_changed',updated_at=now() WHERE id=$1`, id)
		if err != nil {
			return false
		}
		_ = tx.Commit(ctx)
		return true
	}
	if agentQuietHours(settings, time.Now()) {
		_, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET next_attempt_at=now()+interval '5 minutes',updated_at=now() WHERE id=$1`, id)
		if err != nil {
			return false
		}
		_ = tx.Commit(ctx)
		return true
	}
	_, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='sending',attempt=attempt+1,updated_at=now() WHERE id=$1`, id)
	if err != nil {
		return false
	}
	if err = tx.Commit(ctx); err != nil {
		return false
	}
	message, problem := s.agentSendNotification(ctx, t, profile == "owner", msg)
	status, code, retry := "sent", "", 0
	if problem != nil {
		status, code = "failed", problem.code
		if problem.unknown {
			status = "unknown"
		} else if problem.retryAfter > 0 {
			status = "retry_wait"
			retry = problem.retryAfter
		}
	}
	finish, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_, _ = s.db.Exec(finish, `UPDATE go_agent_deliveries SET status=$2,error_code=NULLIF($3,''),message_id=NULLIF($4,''),next_attempt_at=CASE WHEN $5::integer>0 THEN now()+$5::integer*interval '1 second' ELSE next_attempt_at END,updated_at=now() WHERE id=$1 AND status='sending'`, id, status, code, message, retry)
	return true
}
