package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"net/url"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
	"golang.org/x/mod/semver"
)

const pluginSchema = `
CREATE TABLE IF NOT EXISTS source_plugins (
 id text PRIMARY KEY, manifest jsonb NOT NULL, package bytea NOT NULL,
 version integer NOT NULL DEFAULT 1, enabled boolean NOT NULL DEFAULT false,
 metadata_enabled boolean NOT NULL DEFAULT true, lyrics_enabled boolean NOT NULL DEFAULT true,
 priority integer NOT NULL DEFAULT 50, config jsonb NOT NULL DEFAULT '{}', credential_file text
);
ALTER TABLE source_plugins ADD COLUMN IF NOT EXISTS credential_key bytea;
ALTER TABLE source_plugins ADD COLUMN IF NOT EXISTS auth_status text NOT NULL DEFAULT 'ok';
ALTER TABLE source_plugins ADD COLUMN IF NOT EXISTS auth_failed_at timestamptz;
ALTER TABLE source_plugins ADD COLUMN IF NOT EXISTS auth_alerted_version integer NOT NULL DEFAULT 0;
`

type pluginNetworkConfig struct {
	AllowHosts []string `json:"allow_hosts"`
}

type pluginManifest struct {
	ID               string              `json:"id"`
	Name             string              `json:"name"`
	Version          string              `json:"version"`
	APIVersion       int                 `json:"api_version"`
	Runtime          string              `json:"runtime,omitempty"`
	Entrypoint       string              `json:"entrypoint"`
	Upstream         string              `json:"upstream"`
	License          string              `json:"license"`
	Capabilities     []string            `json:"capabilities"`
	Network          pluginNetworkConfig `json:"network"`
	RequiresModules  []string            `json:"requires_modules"`
	RequiresPrograms []string            `json:"requires_programs"`
	RequestPacing    bool                `json:"request_pacing"`
	Settings         []struct {
		Key      string `json:"key"`
		Label    string `json:"label"`
		Type     string `json:"type"`
		Required bool   `json:"required"`
	} `json:"settings"`
}
type pluginConfig struct {
	Manifest                                pluginManifest
	Package                                 []byte
	Enabled, MetadataEnabled, LyricsEnabled bool
	Version, Priority                       int
	Config                                  map[string]string
	CredentialFile                          *string
	credentialKey                           []byte
	AuthStatus                              string
	AuthFailedAt                            *time.Time
}

var pluginIDPattern = regexp.MustCompile(`^[a-z][a-z0-9_-]{1,40}$`)
var pluginEntryPattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*:[A-Za-z_][A-Za-z0-9_]*$`)
var pluginVersionPattern = regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+`)
var pluginKeyPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)
var pluginErrorPattern = regexp.MustCompile(`^source_plugin_[a-z0-9_]{1,64}$`)

const pluginZipLimit = 16 << 20
const pluginSearchLimit = 8
const pluginAuthFailed = "source_plugin_auth_failed"

func readPluginArchive(data []byte) (pluginManifest, []*zip.File, error) {
	invalid := failure(422, "source_plugin_invalid_zip")
	reader, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil || len(reader.File) == 0 || len(reader.File) > 300 {
		return pluginManifest{}, nil, invalid
	}
	var manifest pluginManifest
	var total uint64
	names := map[string]bool{}
	sizes := map[*zip.File]uint64{}
	for _, file := range reader.File {
		name := strings.TrimSuffix(file.Name, "/")
		dir := file.FileInfo().IsDir()
		if !fs.ValidPath(name) || name == "." || strings.ContainsAny(name, "\\:") || file.Flags&1 != 0 ||
			(!dir && !file.Mode().IsRegular()) {
			return manifest, nil, invalid
		}
		if _, seen := names[name]; seen {
			return manifest, nil, invalid
		}
		names[name] = dir
		if file.UncompressedSize64 > 32<<20 || total+file.UncompressedSize64 > 32<<20 {
			return manifest, nil, failure(413, "source_plugin_zip_too_large")
		}
		total += file.UncompressedSize64
		sizes[file] = file.UncompressedSize64
	}
	for _, file := range reader.File {
		for dir := filepath.ToSlash(filepath.Dir(strings.TrimSuffix(file.Name, "/"))); dir != "."; dir = filepath.ToSlash(filepath.Dir(dir)) {
			if isDir, exists := names[dir]; exists && !isDir {
				return manifest, nil, invalid
			}
		}
		if file.FileInfo().IsDir() {
			continue
		}
		input, err := file.Open()
		if err != nil {
			return manifest, nil, invalid
		}
		content, err := io.ReadAll(io.LimitReader(input, int64(sizes[file])+1))
		input.Close()
		if err != nil || uint64(len(content)) != sizes[file] {
			return manifest, nil, invalid
		}
		if file.Name == "manifest.json" {
			if len(content) > 64<<10 || json.Unmarshal(content, &manifest) != nil {
				return manifest, nil, invalid
			}
		}
	}
	// Reject legacy Python v2 plugins explicitly.
	if manifest.APIVersion == 2 || strings.HasSuffix(manifest.Entrypoint, ".py") || pluginEntryPattern.MatchString(manifest.Entrypoint) {
		if manifest.APIVersion == 2 || manifest.Runtime == "python" {
			return manifest, nil, failure(422, "python_plugin_runtime_removed")
		}
	}
	if manifest.APIVersion != 3 || !pluginIDPattern.MatchString(manifest.ID) ||
		!pluginVersionPattern.MatchString(manifest.Version) || !semver.IsValid("v"+manifest.Version) ||
		strings.TrimSpace(manifest.Name) == "" || len([]rune(manifest.Name)) > 100 {
		return manifest, nil, failure(422, "source_plugin_invalid_manifest")
	}
	rt := strings.ToLower(strings.TrimSpace(manifest.Runtime))
	if rt == "" {
		if strings.HasSuffix(strings.ToLower(manifest.Entrypoint), ".wasm") {
			rt = "wasm"
		} else {
			rt = "native"
		}
		manifest.Runtime = rt
	}
	if rt != "wasm" && rt != "native" {
		return manifest, nil, failure(422, "source_plugin_invalid_manifest")
	}
	entryIsDir, exists := names[manifest.Entrypoint]
	if manifest.Entrypoint == "" || !exists || entryIsDir {
		return manifest, nil, failure(422, "source_plugin_invalid_manifest")
	}
	normalizedHosts, err := normalizeAllowHosts(manifest.Network.AllowHosts)
	if err != nil {
		return manifest, nil, err
	}
	manifest.Network.AllowHosts = normalizedHosts
	seen := map[string]bool{}
	for _, field := range manifest.Settings {
		if seen[field.Key] || !pluginKeyPattern.MatchString(field.Key) || (field.Type != "text" && field.Type != "url" && field.Type != "secret") {
			return manifest, nil, failure(422, "source_plugin_invalid_manifest")
		}
		seen[field.Key] = true
	}
	return manifest, reader.File, nil
}

func (s *server) registerPlugins(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/source-plugins", s.protected(s.listPlugins))
	mux.HandleFunc("POST /api/v1/manage/source-plugins/import", s.protected(s.importPlugin))
	mux.HandleFunc("PUT /api/v1/manage/source-plugins/{plugin}", s.protected(s.savePlugin))
	mux.HandleFunc("GET /api/v1/manage/source-plugins/{plugin}/export", s.protected(s.exportPlugin))
	mux.HandleFunc("DELETE /api/v1/manage/source-plugins/{plugin}", s.protected(s.deletePlugin))
	mux.HandleFunc("POST /api/v1/manage/source-plugins/{plugin}/test", s.protected(s.testPlugin))
	mux.HandleFunc("POST /api/v1/manage/source-plugins/{plugin}/qr-login/start", s.protected(s.startPluginQR))
	mux.HandleFunc("POST /api/v1/manage/source-plugins/{plugin}/qr-login/poll", s.protected(s.pollPluginQR))
}

func (p *pluginConfig) fields() []any {
	return []any{&p.Manifest, &p.Version, &p.Enabled, &p.MetadataEnabled, &p.LyricsEnabled, &p.Priority, &p.Config, &p.CredentialFile, &p.credentialKey, &p.AuthStatus, &p.AuthFailedAt}
}

const pluginColumns = "manifest,version,enabled,metadata_enabled,lyrics_enabled,priority,config,credential_file,credential_key,auth_status,auth_failed_at"

func getPlugin(ctx context.Context, db queryable, id string, full, lock bool) (pluginConfig, error) {
	var p pluginConfig
	fields := p.fields()
	columns := pluginColumns
	if full {
		fields = append(fields, &p.Package)
		columns += ",package"
	}
	query := "SELECT " + columns + " FROM source_plugins WHERE id=$1"
	if lock {
		query += " FOR UPDATE"
	}
	err := db.QueryRow(ctx, query, id).Scan(fields...)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "source_plugin_not_found")
	}
	return p, err
}

func pluginCipher(key []byte) (cipher.AEAD, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCMWithRandomNonce(block)
}

func (s *server) pluginSecrets(p pluginConfig) (map[string]string, error) {
	value := map[string]string{}
	if p.CredentialFile == nil {
		return value, nil
	}
	raw, err := s.media.ReadFile(*p.CredentialFile)
	if err != nil {
		return nil, err
	}
	// Legacy files (including SQLite imports) have no key and contain a JSON map.
	if p.credentialKey != nil {
		box, err := pluginCipher(p.credentialKey)
		if err != nil {
			return nil, err
		}
		var stored struct {
			Ciphertext []byte `json:"ciphertext"`
		}
		if err = json.Unmarshal(raw, &stored); err != nil {
			return nil, err
		}
		raw, err = box.Open(nil, nil, stored.Ciphertext, []byte(p.Manifest.ID))
		if err != nil {
			return nil, err
		}
	}
	return value, json.Unmarshal(raw, &value)
}

func pluginAvailable(p pluginManifest) bool {
	if p.APIVersion == 2 || p.Runtime == "python" {
		return false
	}
	if p.Runtime == "builtin" {
		_, ok := lookupNativePlugin(p.ID)
		return ok
	}
	for _, program := range p.RequiresPrograms {
		if _, err := exec.LookPath(program); err != nil {
			return false
		}
	}
	return true
}

func (s *server) pluginPublic(p pluginConfig) (object, error) {
	secrets, err := s.pluginSecrets(p)
	if err != nil {
		return nil, err
	}
	keys := []string{}
	for key := range secrets {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	if len(keys) == 0 {
		p.AuthStatus, p.AuthFailedAt = "ok", nil
	}
	settings := any(p.Manifest.Settings)
	if p.Manifest.Settings == nil {
		settings = []any{}
	}
	allowHosts := p.Manifest.Network.AllowHosts
	if allowHosts == nil {
		allowHosts = []string{}
	}
	return object{"id": p.Manifest.ID, "name": p.Manifest.Name, "plugin_version": p.Manifest.Version,
		"api_version": p.Manifest.APIVersion, "runtime": p.Manifest.Runtime, "network": object{"allow_hosts": allowHosts},
		"priority": p.Priority, "version": p.Version, "enabled": p.Enabled,
		"metadata_enabled": p.MetadataEnabled, "lyrics_enabled": p.LyricsEnabled, "config": p.Config,
		"configured_secrets": keys, "upstream": p.Manifest.Upstream, "license": p.Manifest.License,
		"auth_status": p.AuthStatus, "auth_failed_at": p.AuthFailedAt,
		"available": pluginAvailable(p.Manifest), "request_pacing": p.Manifest.RequestPacing,
		"capabilities": p.Manifest.Capabilities, "settings": settings}, nil
}

func (s *server) listPlugins(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), "SELECT "+pluginColumns+" FROM source_plugins ORDER BY priority,id")
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var p pluginConfig
		if err := rows.Scan(p.fields()...); err != nil {
			return err
		}
		public, err := s.pluginPublic(p)
		if err != nil {
			return err
		}
		items = append(items, public)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items, "api_version": 3})
	return nil
}

func (s *server) importPlugin(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, pluginZipLimit))
	var limit *http.MaxBytesError
	if errors.As(err, &limit) {
		return failure(413, "source_plugin_zip_too_large")
	}
	if err != nil {
		return failure(422, "source_plugin_invalid_zip")
	}
	manifest, _, err := readPluginArchive(data)
	if err != nil {
		return err
	}
	ctx := r.Context()
	if r.URL.Query().Has("expected_version") || r.URL.Query().Has("expected_id") {
		version, err := strconv.Atoi(r.URL.Query().Get("expected_version"))
		if err != nil || version < 1 || r.URL.Query().Get("expected_id") != manifest.ID {
			return failure(409, "source_plugin_version_conflict")
		}
		tx, err := s.db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		previous, err := getPlugin(ctx, tx, manifest.ID, false, true)
		if err != nil {
			return err
		}
		// Early ABI 3 packages used the ABI version before switching to a
		// separate 0.x release series. Still require explicit CAS replacement.
		renumbered := previous.Manifest.Version == "3.0.0" && strings.HasPrefix(manifest.Version, "0.")
		if previous.Version != version || (!renumbered && previous.Manifest.APIVersion == manifest.APIVersion &&
			semver.Compare("v"+manifest.Version, "v"+previous.Manifest.Version) <= 0) {
			return failure(409, "source_plugin_version_conflict")
		}
		if _, err := tx.Exec(ctx, `UPDATE source_plugins SET manifest=$2,package=$3,version=version+1,enabled=false WHERE id=$1`,
			manifest.ID, manifest, data); err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
	} else {
		tag, err := s.db.Exec(ctx, `INSERT INTO source_plugins(id,manifest,package) VALUES($1,$2,$3) ON CONFLICT DO NOTHING`, manifest.ID, manifest, data)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(409, "source_plugin_upgrade_confirmation_required")
		}
	}
	value, err := getPlugin(ctx, s.db, manifest.ID, false, false)
	if err != nil {
		return err
	}
	public, err := s.pluginPublic(value)
	if err != nil {
		return err
	}
	writeJSON(w, 200, public)
	return nil
}

func (m pluginManifest) settingTypes() map[string]string {
	types := map[string]string{}
	for _, field := range m.Settings {
		types[field.Key] = field.Type
	}
	return types
}

func validPluginSetting(value string) bool {
	return len(value) <= 8000 && strings.IndexFunc(value, unicode.IsControl) < 0
}

func (s *server) savePlugin(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Version         int               `json:"version"`
		Enabled         bool              `json:"enabled"`
		MetadataEnabled bool              `json:"metadata_enabled"`
		LyricsEnabled   bool              `json:"lyrics_enabled"`
		Priority        int               `json:"priority"`
		Config          map[string]string `json:"config"`
		ClearSecrets    []string          `json:"clear_secrets"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.Priority < 0 || body.Priority > 100 {
		return failure(422, "source_plugin_invalid_config")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("plugin")
	p, err := getPlugin(ctx, tx, id, false, true)
	if err != nil {
		return err
	}
	if p.Version != body.Version {
		return failure(409, "source_plugin_version_conflict")
	}
	secrets, err := s.pluginSecrets(p)
	if err != nil {
		return err
	}
	types := p.Manifest.settingTypes()
	changed := false
	for key, value := range body.Config {
		kind := types[key]
		if kind == "" || !validPluginSetting(value) {
			return failure(422, "source_plugin_invalid_config")
		}
		if kind == "secret" {
			if value != "" {
				secrets[key] = value
				changed = true
			}
			continue
		}
		if kind == "url" && value != "" {
			u, err := url.Parse(value)
			if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" ||
				u.User != nil || u.Fragment != "" {
				return failure(422, "source_plugin_invalid_config")
			}
		}
		p.Config[key] = value
	}
	for _, key := range body.ClearSecrets {
		if types[key] != "secret" {
			return failure(422, "source_plugin_invalid_config")
		}
		if _, exists := secrets[key]; exists {
			delete(secrets, key)
			changed = true
		}
	}
	if body.Enabled {
		if !pluginAvailable(p.Manifest) {
			return failure(409, "source_plugin_dependency_missing")
		}
		for _, field := range p.Manifest.Settings {
			value := p.Config[field.Key]
			if field.Type == "secret" {
				value = secrets[field.Key]
			}
			if field.Required && value == "" {
				return failure(422, "source_plugin_invalid_config")
			}
		}
	}
	p.Enabled, p.MetadataEnabled, p.LyricsEnabled, p.Priority = body.Enabled, body.MetadataEnabled, body.LyricsEnabled, body.Priority
	public, err := s.commitPluginConfig(ctx, tx, p, secrets, changed)
	if err != nil {
		return err
	}
	writeJSON(w, 200, public)
	return nil
}

// Both configuration edits and QR authorization hold the plugin row lock.
// The database holds the key, the private file holds only authenticated ciphertext.
func (s *server) commitPluginConfig(ctx context.Context, tx pgx.Tx, p pluginConfig, secrets map[string]string, changed bool) (object, error) {
	id, old := p.Manifest.ID, p.CredentialFile
	p.Version++
	if changed {
		p.AuthStatus, p.AuthFailedAt = "ok", nil
		p.CredentialFile, p.credentialKey = nil, nil
		if len(secrets) > 0 {
			if err := s.media.MkdirAll("plugin-secrets", 0700); err != nil {
				return nil, err
			}
			p.credentialKey = make([]byte, 32)
			if _, err := rand.Read(p.credentialKey); err != nil {
				return nil, err
			}
			box, err := pluginCipher(p.credentialKey)
			if err != nil {
				return nil, err
			}
			raw, _ := json.Marshal(secrets)
			data, _ := json.Marshal(object{"ciphertext": box.Seal(nil, nil, raw, []byte(id))})
			path := "plugin-secrets/" + id + "-" + strconv.Itoa(p.Version) + ".json"
			if err := s.media.WriteFile(path, data, 0600); err != nil {
				return nil, err
			}
			p.CredentialFile = &path
		}
	}
	_, err := tx.Exec(ctx, `UPDATE source_plugins SET enabled=$2,metadata_enabled=$3,lyrics_enabled=$4,priority=$5,
		config=$6,credential_file=$7,credential_key=$8,auth_status=$9,auth_failed_at=$10,version=version+1 WHERE id=$1`,
		id, p.Enabled, p.MetadataEnabled, p.LyricsEnabled, p.Priority, p.Config, p.CredentialFile, p.credentialKey, p.AuthStatus, p.AuthFailedAt)
	if err == nil {
		err = tx.Commit(ctx)
	}
	if err != nil {
		if changed && p.CredentialFile != nil {
			_ = s.media.Remove(*p.CredentialFile)
		}
		return nil, err
	}
	if changed && old != nil {
		_ = s.media.Remove(*old)
	}
	return s.pluginPublic(p)
}

func (s *server) exportPlugin(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	p, err := getPlugin(r.Context(), s.db, r.PathValue("plugin"), true, false)
	if err != nil {
		return err
	}
	name := "wildstring-" + p.Manifest.ID + "-" + p.Manifest.Version + ".zip"
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=%q", name))
	http.ServeContent(w, r, name, time.Time{}, bytes.NewReader(p.Package))
	return nil
}

func (s *server) deletePlugin(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	version, err := strconv.Atoi(r.URL.Query().Get("version"))
	if err != nil || version < 1 {
		return failure(422, "source_plugin_invalid_config")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("plugin")
	p, err := getPlugin(ctx, tx, id, false, true)
	if err != nil {
		return err
	}
	if p.Version != version {
		return failure(409, "source_plugin_version_conflict")
	}
	if p.Enabled {
		return failure(409, "source_plugin_disable_first")
	}
	if _, err := tx.Exec(ctx, "DELETE FROM source_plugins WHERE id=$1", id); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if p.CredentialFile != nil {
		_ = s.media.Remove(*p.CredentialFile)
	}
	_ = s.media.RemoveAll("plugin-state/" + id)
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) callPlugin(ctx context.Context, p pluginConfig, method string, value any) (json.RawMessage, error) {
	// Several lookups can share the same config. Read live status alongside the cooldown.
	var cooling, expired, alerted bool
	if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM go_plugin_pacing WHERE plugin_id=$1 AND cooldown_until>now()),
		auth_status='expired',auth_alerted_version>=version FROM source_plugins WHERE id=$1`, p.Manifest.ID).Scan(&cooling, &expired, &alerted); err != nil {
		return nil, err
	}
	if cooling {
		return nil, failure(429, pluginRateLimited)
	}
	if p.Manifest.APIVersion == 2 || p.Manifest.Runtime == "python" {
		return nil, failure(422, "python_plugin_runtime_removed")
	}
	secrets, err := s.pluginSecrets(p)
	if err != nil {
		return nil, err
	}
	result, err := s.invokePlugin(ctx, p, method, value, secrets)
	// QR calls authenticate a new session, independent of the saved credentials.
	qrLogin := method == "auth_qr_start" || method == "auth_qr_poll"
	if err == nil {
		if expired && !qrLogin {
			_, err = s.db.Exec(ctx, `UPDATE source_plugins SET auth_status='ok',auth_failed_at=NULL
				WHERE id=$1 AND version=$2 AND auth_status='expired'`, p.Manifest.ID, p.Version)
		}
		return result, err
	}
	var problem apiError
	if !errors.As(err, &problem) {
		return result, err
	}
	switch problem.code {
	case pluginAuthFailed:
		if !qrLogin && len(secrets) > 0 && (!expired || !alerted) {
			err = errors.Join(err, s.expirePluginAuth(ctx, p))
		}
	case pluginRateLimited:
		// The plugin ABI returns only a code, without a Retry-After header.
		_, err = s.db.Exec(ctx, `INSERT INTO go_plugin_pacing(plugin_id,cooldown_until) VALUES($1,now()+interval '15 minutes')
		 ON CONFLICT(plugin_id) DO UPDATE SET cooldown_until=excluded.cooldown_until WHERE go_plugin_pacing.cooldown_until<=now()`, p.Manifest.ID)
		return nil, errors.Join(failure(429, pluginRateLimited), err)
	}
	return result, err
}

func (s *server) invokePlugin(ctx context.Context, p pluginConfig, method string, value any, secrets map[string]string) (json.RawMessage, error) {
	if p.Manifest.Runtime == "builtin" {
		handler, ok := lookupNativePlugin(p.Manifest.ID)
		if !ok {
			return nil, failure(404, "source_plugin_not_found")
		}
		return handler(ctx, method, value, p.Config, secrets)
	}
	state := "plugin-state/" + p.Manifest.ID
	if err := s.media.MkdirAll(state, 0700); err != nil {
		return nil, err
	}
	stateDir := filepath.Join(s.media.Name(), state)
	options, ok := ctx.Value(pluginRateKey{}).(pluginRateOptions)
	if !ok {
		options = pluginRateOptions{interactive: true, interval: pluginWasmDefaultPace}
	}
	timeout := max(50*time.Second, 30*time.Second+options.interval*6)
	settings, credentials, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return nil, err
	}
	payload := object{
		"entrypoint": p.Manifest.Entrypoint,
		"method":     method,
		"value":      value,
		"config":     p.Config,
		"secrets":    secrets,
		"proxy_mode": settings.ProxyMode,
		"proxy_url":  credentials.ProxyURL,
		"directory":  stateDir,
	}
	request, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	if p.Manifest.Runtime == "wasm" || strings.HasSuffix(strings.ToLower(p.Manifest.Entrypoint), ".wasm") {
		wasmBytes, err := readArchiveEntry(p.Package, p.Manifest.Entrypoint)
		if err != nil {
			return nil, err
		}
		interval := options.interval
		if interval <= 0 {
			interval = pluginWasmDefaultPace
		}
		hostOpts := wasmHostOptions{
			pluginID:   p.Manifest.ID,
			allowHosts: p.Manifest.Network.AllowHosts,
			proxyMode:  settings.ProxyMode,
			proxyURL:   credentials.ProxyURL,
			pacing:     p.Manifest.RequestPacing,
			interval:   interval,
		}
		if s.db != nil && p.Manifest.RequestPacing {
			hostOpts.paceFn = func(pctx context.Context) error {
				return s.waitPluginPermit(pctx, p.Manifest.ID, options)
			}
		}
		if testOpts, ok := ctx.Value(wasmTestHostKey{}).(wasmHostOptions); ok {
			hostOpts.testHostOverrides = testOpts.testHostOverrides
			hostOpts.testTLSConfig = testOpts.testTLSConfig
			hostOpts.testFetchTimeout = testOpts.testFetchTimeout
		}
		return callWasmPlugin(ctx, wasmBytes, request, hostOpts, timeout)
	}
	return callNativeBinaryPlugin(ctx, p, request, stateDir, settings.ProxyMode, timeout)
}

func (s *server) waitPluginPermit(ctx context.Context, id string, options pluginRateOptions) error {
	for {
		res, err := s.reservePluginRequest(ctx, id, options)
		if err != nil {
			return err
		}
		if errCode, _ := res["error"].(string); errCode != "" {
			return failure(502, errCode)
		}
		waitSec, _ := res["wait"].(float64)
		if waitSec <= 0 {
			return nil
		}
		timer := time.NewTimer(time.Duration(waitSec * float64(time.Second)))
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-timer.C:
		}
	}
}

func (s *server) testPlugin(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	p, err := getPlugin(r.Context(), s.db, r.PathValue("plugin"), true, false)
	if err != nil {
		return err
	}
	if !p.Enabled {
		return failure(409, "source_plugin_disabled")
	}
	value, err := s.callPlugin(r.Context(), p, "search", "摇滚")
	if err != nil {
		return err
	}
	var candidates []json.RawMessage
	if err := json.Unmarshal(value, &candidates); err != nil || candidates == nil {
		return failure(502, "source_plugin_invalid_response")
	}
	writeJSON(w, 200, object{"ok": true, "count": min(3, len(candidates))})
	return nil
}
