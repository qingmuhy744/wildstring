package main

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"image"
	"maps"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"
)

type pluginQRLogin struct {
	plugin, owner string
	version       int
	expires       time.Time
	session       object
}

type pluginQRLogins struct {
	mu      sync.Mutex
	entries map[string]pluginQRLogin
}

func (q *pluginQRLogins) add(login pluginQRLogin) (string, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.entries == nil {
		q.entries = make(map[string]pluginQRLogin)
	}
	now := time.Now()
	for id, entry := range q.entries {
		if !entry.expires.After(now) {
			delete(q.entries, id)
		}
	}
	if len(q.entries) >= 32 {
		return "", failure(429, "source_plugin_qr_limit")
	}
	id := rand.Text()
	q.entries[id] = login
	return id, nil
}

func (q *pluginQRLogins) remove(id string) {
	q.mu.Lock()
	delete(q.entries, id)
	q.mu.Unlock()
}

func validPluginQRImage(data string) bool {
	prefix, encoded, ok := strings.Cut(data, ",")
	if !ok || (prefix != "data:image/png;base64" && prefix != "data:image/jpeg;base64") {
		return false
	}
	raw, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil || len(raw) > 256<<10 {
		return false
	}
	_, kind, err := image.DecodeConfig(bytes.NewReader(raw))
	return err == nil && prefix == "data:image/"+kind+";base64"
}

func (s *server) startPluginQR(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	if r.ContentLength != 0 {
		if err := readJSON(w, r, &struct{}{}); err != nil {
			return err
		}
	}
	ctx := r.Context()
	p, err := getPlugin(ctx, s.db, r.PathValue("plugin"), true, false)
	if err != nil {
		return err
	}
	if !slices.Contains(p.Manifest.Capabilities, "qr_login") {
		return failure(409, "source_plugin_qr_unsupported")
	}
	raw, err := s.callPlugin(ctx, p, "auth_qr_start", object{})
	if err != nil {
		return err
	}
	var start struct {
		URL     string `json:"qr_url"`
		Image   string `json:"qr_image_data_url"`
		Session object `json:"session"`
		Expires int    `json:"expires_in"`
		Hint    string `json:"hint"`
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if decoder.Decode(&start) != nil || start.Session == nil ||
		(strings.TrimSpace(start.URL) == "" && start.Image == "") || (start.Image != "" && !validPluginQRImage(start.Image)) {
		return failure(502, "source_plugin_invalid_response")
	}
	if start.Expires <= 0 || start.Expires > 300 {
		start.Expires = 300
	}
	id, err := s.pluginQR.add(pluginQRLogin{p.Manifest.ID, u.ID, p.Version, time.Now().Add(time.Duration(start.Expires) * time.Second), start.Session})
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"login_id": id, "qr_url": start.URL, "qr_image_data_url": start.Image, "expires_in": start.Expires, "hint": start.Hint})
	return nil
}

func (s *server) pollPluginQR(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		ID string `json:"login_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("plugin")
	q := &s.pluginQR
	q.mu.Lock()
	login := q.entries[body.ID]
	if !login.expires.After(time.Now()) {
		delete(q.entries, body.ID)
		login = pluginQRLogin{}
	}
	q.mu.Unlock()
	if login.plugin != id || login.owner != u.ID {
		writeJSON(w, 200, object{"status": "expired"})
		return nil
	}
	ctx := r.Context()
	p, err := getPlugin(ctx, s.db, id, true, false)
	if err != nil {
		q.remove(body.ID)
		return err
	}
	// A session created by one version must never be handed to its replacement.
	if p.Version != login.version || !slices.Contains(p.Manifest.Capabilities, "qr_login") {
		q.remove(body.ID)
		writeJSON(w, 200, object{"status": "expired"})
		return nil
	}
	raw, err := s.callPlugin(ctx, p, "auth_qr_poll", object{"session": login.session})
	if err != nil {
		q.remove(body.ID)
		return err
	}
	var poll struct {
		Status  string            `json:"status"`
		Session object            `json:"session"`
		Secrets map[string]string `json:"secrets"`
		Account string            `json:"account"`
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if decoder.Decode(&poll) != nil {
		q.remove(body.ID)
		return failure(502, "source_plugin_invalid_response")
	}
	q.mu.Lock()
	if !q.entries[body.ID].expires.After(time.Now()) {
		poll.Status = "expired"
	}
	switch poll.Status {
	case "waiting", "scanned":
		if poll.Session != nil {
			login.session = poll.Session
			q.entries[body.ID] = login
		}
	case "authorized", "expired":
		delete(q.entries, body.ID)
	default:
		delete(q.entries, body.ID)
		q.mu.Unlock()
		return failure(502, "source_plugin_invalid_response")
	}
	q.mu.Unlock()
	if poll.Status != "authorized" {
		writeJSON(w, 200, object{"status": poll.Status})
		return nil
	}
	if len(poll.Secrets) == 0 {
		return failure(502, "source_plugin_invalid_response")
	}
	types := p.Manifest.settingTypes()
	for key, value := range poll.Secrets {
		if types[key] != "secret" || strings.TrimSpace(value) == "" || !validPluginSetting(value) {
			return failure(502, "source_plugin_invalid_response")
		}
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	p, err = getPlugin(ctx, tx, id, false, true)
	if err != nil {
		return err
	}
	if p.Version != login.version {
		return failure(409, "source_plugin_version_conflict")
	}
	secrets, err := s.pluginSecrets(p)
	if err != nil {
		return err
	}
	maps.Copy(secrets, poll.Secrets)
	public, err := s.commitPluginConfig(ctx, tx, p, secrets, true)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "authorized", "account": poll.Account, "plugin": public})
	return nil
}
