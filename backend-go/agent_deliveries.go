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
type telegramTarget struct {
	ID, UserID, Name, SecretRef, ProxyMode string
	Group, Enabled, Verified               bool
	Version                                int
	Created                                time.Time
}

func (s *server) registerAgentDeliveries(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/telegram-targets", s.protected(s.agentTelegramTargets))
	mux.HandleFunc("POST /api/v1/agent/telegram-targets", s.protected(s.agentTelegramCreate))
	mux.HandleFunc("POST /api/v1/agent/telegram-targets/{target}/verify-send", s.protected(s.agentTelegramVerifySend))
	mux.HandleFunc("POST /api/v1/agent/telegram-targets/{target}/verify", s.protected(s.agentTelegramVerify))
	mux.HandleFunc("POST /api/v1/agent/telegram-targets/{target}/test", s.protected(s.agentTelegramTest))
	mux.HandleFunc("PATCH /api/v1/agent/telegram-targets/{target}", s.protected(s.agentTelegramUpdate))
	mux.HandleFunc("DELETE /api/v1/agent/telegram-targets/{target}", s.protected(s.agentTelegramDelete))
	mux.HandleFunc("GET /api/v1/agent/deliveries", s.protected(s.agentDeliveries))
	mux.HandleFunc("POST /api/v1/agent/deliveries/{delivery}/retry", s.protected(s.agentDeliveryRetry))
}
func (s *server) agentTelegramTarget(ctx context.Context, db queryable, u user, id string) (telegramTarget, error) {
	var t telegramTarget
	err := db.QueryRow(ctx, `SELECT id,user_id,name,secret_ref,proxy_mode,group_chat,enabled,verified,version,created_at FROM go_agent_telegram_targets WHERE id=$1 AND user_id=$2 AND deleted_at IS NULL`, id, u.ID).Scan(&t.ID, &t.UserID, &t.Name, &t.SecretRef, &t.ProxyMode, &t.Group, &t.Enabled, &t.Verified, &t.Version, &t.Created)
	if errors.Is(err, pgx.ErrNoRows) {
		return t, failure(404, "telegram_target_not_found")
	}
	return t, err
}
func telegramTargetDoc(t telegramTarget) object {
	return object{"id": t.ID, "name": t.Name, "has_token": true, "verified": t.Verified, "enabled": t.Enabled, "version": t.Version, "created_at": t.Created, "proxy_mode": t.ProxyMode}
}
func (s *server) agentTelegramTargets(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var ids []string
	var total int
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT * FROM go_agent_telegram_targets WHERE user_id=$1 AND deleted_at IS NULL),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3) SELECT (SELECT count(*) FROM matched),coalesce(array_agg(id ORDER BY created_at DESC,id DESC),'{}') FROM listed`, u.ID, limit, offset).Scan(&total, &ids)
	if err != nil {
		return err
	}
	items := []object{}
	for _, id := range ids {
		t, err := s.agentTelegramTarget(r.Context(), s.db, u, id)
		if err != nil {
			return err
		}
		items = append(items, telegramTargetDoc(t))
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentTelegramCreate(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Name      string `json:"name"`
		BotToken  string `json:"bot_token"`
		ChatID    string `json:"chat_id"`
		TopicID   *int64 `json:"topic_id"`
		ProxyMode string `json:"proxy_mode"`
		Enabled   bool   `json:"enabled"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Name = strings.TrimSpace(body.Name)
	body.ChatID = strings.TrimSpace(body.ChatID)
	if body.ProxyMode == "" {
		body.ProxyMode = "inherit"
	}
	if body.Name == "" || utf8.RuneCountInString(body.Name) > 100 || !agentTelegramToken.MatchString(body.BotToken) || !agentTelegramChat.MatchString(body.ChatID) || (body.TopicID != nil && *body.TopicID < 1) || (body.ProxyMode != "inherit" && body.ProxyMode != "direct") || body.Enabled {
		return failure(422, "agent_invalid_input")
	}
	group := strings.HasPrefix(body.ChatID, "-")
	if group && u.Profile != "owner" {
		return failure(403, "admin_required")
	}
	secret, _ := json.Marshal(telegramSecret{Token: body.BotToken, ChatID: body.ChatID, TopicID: body.TopicID})
	ref, err := agentStoreSecret(string(secret))
	if err != nil {
		return failure(503, "agent_secret_unavailable")
	}
	keep := false
	defer func() {
		if !keep {
			agentDeleteSecret(&ref)
		}
	}()
	id, err := agentID()
	if err != nil {
		return err
	}
	_, err = s.db.Exec(r.Context(), `INSERT INTO go_agent_telegram_targets(id,user_id,name,secret_ref,proxy_mode,group_chat) VALUES($1,$2,$3,$4,$5,$6)`, id, u.ID, body.Name, ref, body.ProxyMode, group)
	if err != nil {
		return err
	}
	keep = true
	t, err := s.agentTelegramTarget(r.Context(), s.db, u, id)
	if err != nil {
		return err
	}
	writeJSON(w, 200, telegramTargetDoc(t))
	return nil
}

type telegramFailure struct {
	code       string
	unknown    bool
	retryAfter int
}

func (s *server) agentSendTelegram(ctx context.Context, target telegramTarget, text string) (string, *telegramFailure) {
	data, err := os.ReadFile(filepath.Join(agentSecretsDir(), target.SecretRef))
	if err != nil {
		return "", &telegramFailure{code: "agent_secret_unavailable"}
	}
	var secret telegramSecret
	if json.Unmarshal(data, &secret) != nil || !agentTelegramToken.MatchString(secret.Token) {
		return "", &telegramFailure{code: "agent_secret_unavailable"}
	}
	payload := object{"chat_id": secret.ChatID, "text": text, "disable_web_page_preview": true}
	if secret.TopicID != nil {
		payload["message_thread_id"] = *secret.TopicID
	}
	raw, _ := json.Marshal(payload)
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(agentTelegramEndpoint, "/")+"/bot"+secret.Token+"/sendMessage", bytes.NewReader(raw))
	if err != nil {
		return "", &telegramFailure{code: "telegram_request_failed"}
	}
	req.Header.Set("Content-Type", "application/json")
	transport := http.DefaultTransport.(*http.Transport).Clone()
	if target.ProxyMode == "direct" {
		transport.Proxy = nil
	} else {
		cfg, creds, _, loadErr := s.loadProviders(ctx, s.db, false)
		if loadErr != nil {
			return "", &telegramFailure{code: "network_settings_unavailable"}
		}
		switch cfg.ProxyMode {
		case "direct":
			transport.Proxy = nil
		case "custom":
			proxy, parseErr := parseProviderProxy(creds.ProxyURL)
			if parseErr != nil || proxy == nil {
				return "", &telegramFailure{code: "invalid_proxy_settings"}
			}
			transport.Proxy = http.ProxyURL(proxy)
		default:
			transport.Proxy = http.ProxyFromEnvironment
		}
	}
	client := http.Client{Timeout: 20 * time.Second, Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Do(req)
	if err != nil {
		return "", &telegramFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	defer response.Body.Close()
	data, err = io.ReadAll(io.LimitReader(response.Body, 65537))
	if err != nil || len(data) > 65536 {
		return "", &telegramFailure{code: "telegram_outcome_unknown", unknown: true}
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
		return "", &telegramFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	if response.StatusCode == 429 || result.Parameters.RetryAfter > 0 {
		return "", &telegramFailure{code: "telegram_rate_limited", retryAfter: max(result.Parameters.RetryAfter, 60)}
	}
	if response.StatusCode >= 500 {
		return "", &telegramFailure{code: "telegram_server_error", retryAfter: 60}
	}
	if response.StatusCode < 200 || response.StatusCode >= 300 || !result.OK {
		return "", &telegramFailure{code: "telegram_rejected"}
	}
	if result.Result.MessageID == "" {
		return "", &telegramFailure{code: "telegram_outcome_unknown", unknown: true}
	}
	return string(result.Result.MessageID), nil
}
func (s *server) agentTelegramVerifySend(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	target, err := s.agentTelegramTarget(r.Context(), s.db, u, r.PathValue("target"))
	if err != nil {
		return err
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
	if len(body.Code) != 6 {
		return failure(422, "agent_invalid_input")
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
	err = tx.QueryRow(ctx, `SELECT verification_hash,verification_expires_at,verification_attempts,group_chat FROM go_agent_telegram_targets WHERE id=$1 AND user_id=$2 AND deleted_at IS NULL FOR UPDATE`, r.PathValue("target"), u.ID).Scan(&hash, &expires, &attempts, &group)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "telegram_target_not_found")
	}
	if err != nil {
		return err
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
	target, err := s.agentTelegramTarget(ctx, s.db, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, telegramTargetDoc(target))
	return nil
}
func (s *server) agentTelegramTest(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	target, err := s.agentTelegramTarget(r.Context(), s.db, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	if !target.Verified || !target.Enabled {
		return failure(409, "telegram_target_unverified")
	}
	if target.Group && u.Profile != "owner" {
		return failure(403, "admin_required")
	}
	message, problem := s.agentSendTelegram(r.Context(), target, "WildString notification test: target verified.")
	if problem != nil {
		return failure(502, problem.code)
	}
	writeJSON(w, 200, object{"ok": true, "message_id": message, "scope": "target_delivery"})
	return nil
}
func (s *server) agentTelegramUpdate(w http.ResponseWriter, r *http.Request, u user) error {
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
	target, err := s.agentTelegramTarget(ctx, tx, u, r.PathValue("target"))
	if err != nil {
		return err
	}
	if target.Version != body.Version {
		return failure(409, "telegram_target_version_conflict")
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
		return failure(409, "telegram_target_version_conflict")
	}
	if !body.Enabled {
		if _, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='cancelled',error_code='target_disabled',updated_at=now() WHERE target_id=$1 AND status IN ('queued','retry_wait')`, target.ID); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	target, err = s.agentTelegramTarget(ctx, s.db, u, target.ID)
	if err != nil {
		return err
	}
	writeJSON(w, 200, telegramTargetDoc(target))
	return nil
}
func (s *server) agentTelegramDelete(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	target, err := s.agentTelegramTarget(ctx, tx, u, r.PathValue("target"))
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
	if !settings.TelegramEnabled || agentSeverity(severity) < agentSeverity(settings.MinSeverity) {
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
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT d.* FROM go_agent_deliveries d JOIN go_agent_telegram_targets t ON t.id=d.target_id WHERE t.user_id=$1),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(jsonb_build_object('id',id,'event_id',event_id,'target_id',target_id,'status',status,'attempt',attempt,'next_attempt_at',next_attempt_at,'error_code',error_code,'message_id',message_id,'trace_id',event_id) ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, limit, offset).Scan(&total, &items)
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
	_, err := s.db.Exec(ctx, `UPDATE go_agent_deliveries SET status='unknown',error_code='telegram_outcome_unknown',updated_at=now() WHERE status='sending'`)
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
	var id, event, title, summary, severity string
	var t telegramTarget
	var targetVersion int
	var enabled bool
	var profile string
	var raw []byte
	err = tx.QueryRow(ctx, `SELECT d.id,d.target_version,n.event_type,n.title,n.summary,n.severity,t.id,t.user_id,t.name,t.secret_ref,t.proxy_mode,t.group_chat,t.enabled,t.verified,t.version,t.created_at,u.enabled,u.profile,coalesce(p.settings,'{}'::jsonb) FROM go_agent_deliveries d JOIN go_agent_telegram_targets t ON t.id=d.target_id JOIN users u ON u.id=t.user_id JOIN go_agent_notifications n ON n.id=d.event_id LEFT JOIN go_agent_notification_preferences p ON p.user_id=u.id WHERE d.status IN ('queued','retry_wait') AND d.next_attempt_at<=now() AND t.deleted_at IS NULL ORDER BY d.next_attempt_at,d.id FOR UPDATE OF d SKIP LOCKED LIMIT 1`).Scan(&id, &targetVersion, &event, &title, &summary, &severity, &t.ID, &t.UserID, &t.Name, &t.SecretRef, &t.ProxyMode, &t.Group, &t.Enabled, &t.Verified, &t.Version, &t.Created, &enabled, &profile, &raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return false
	}
	if err != nil {
		return false
	}
	var settings agentNotificationSettings
	if json.Unmarshal(raw, &settings) != nil {
		return false
	}
	if !enabled || !t.Enabled || !t.Verified || t.Version != targetVersion || ((t.Group || event == "library.task.completed") && profile != "owner") || !agentDeliveryAllowed(settings, event, severity) {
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
	message, problem := s.agentSendTelegram(ctx, t, "WildString · "+title+"\n"+summary)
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
