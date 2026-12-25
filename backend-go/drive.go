package main

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const driveCallbackPath = "/api/v1/remote-storage/callback"
const driveOAuthURL = "https://oauth2.googleapis.com/token"
const driveAboutURL = "https://www.googleapis.com/drive/v3/about?fields=user%28emailAddress%2CpermissionId%29"
const driveRevokeURL = "https://oauth2.googleapis.com/revoke"

var driveMutex sync.Mutex
var driveHTTPClient = &http.Client{Timeout: 20 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

type driveService struct {
	s      *server
	client *http.Client
}
type driveAccount struct {
	ID        string
	Name      string
	ScopeMode string
	ClientID  string
	Email     *string
	Subject   *string
	Status    string
	LastError *string
	Created   time.Time
	Updated   time.Time
	Version   int
}
type driveToken struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	ExpiresAt    int64  `json:"expires_at"`
}

func (s *server) registerDrive(mux *http.ServeMux) {
	d := &driveService{s: s, client: driveHTTPClient}
	d.register(mux)
}
func (d *driveService) register(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/remote-storage/accounts", d.s.protected(d.owner(d.list)))
	mux.HandleFunc("POST /api/v1/remote-storage/accounts", d.s.protected(d.owner(d.create)))
	mux.HandleFunc("POST /api/v1/remote-storage/authorize", d.s.protected(d.owner(d.authorize)))
	mux.HandleFunc("POST /api/v1/remote-storage/finish", d.s.protected(d.owner(d.finish)))
	mux.HandleFunc("POST /api/v1/remote-storage/test", d.s.protected(d.owner(d.test)))
	mux.HandleFunc("POST /api/v1/remote-storage/revoke", d.s.protected(d.owner(d.revoke)))
	mux.HandleFunc("POST /api/v1/remote-storage/libraries", d.s.protected(d.owner(d.createMusicLibrary)))
	mux.HandleFunc("POST /api/v1/remote-storage/sync", d.s.protected(d.owner(d.syncMusicLibrary)))
	mux.HandleFunc("POST /api/v1/remote-storage/cache", d.s.protected(d.owner(d.setCacheLimit)))
	mux.HandleFunc("POST /api/v1/remote-storage/cache/clear", d.s.protected(d.owner(d.clearCache)))
	mux.HandleFunc("GET /api/v1/remote-storage/cache/server", d.s.protected(d.owner(d.serverCache)))
	mux.HandleFunc("PUT /api/v1/remote-storage/cache/server", d.s.protected(d.owner(d.serverCache)))
	mux.HandleFunc("GET /api/v1/remote-storage/podcasts", d.s.protected(d.owner(d.podcastStorage)))
	mux.HandleFunc("PUT /api/v1/remote-storage/podcasts", d.s.protected(d.owner(d.podcastStorage)))
	mux.HandleFunc("GET /api/v1/remote-storage/callback", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		io.WriteString(w, driveCallbackHTML)
	})
	mux.HandleFunc("GET /api/v1/remote-storage/callback.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		io.WriteString(w, driveCallbackJS)
	})
}
func (d *driveService) owner(next actorHandler) actorHandler {
	return func(w http.ResponseWriter, r *http.Request, u user) error {
		if u.Profile != "owner" {
			return failure(403, "owner_required")
		}
		return next(w, r, u)
	}
}
func (a driveAccount) public() object {
	return object{"id": a.ID, "provider": "gdrive", "name": a.Name, "scope_mode": a.ScopeMode, "client_id": a.ClientID, "account_email": a.Email, "status": a.Status, "last_error": a.LastError, "created_at": a.Created, "updated_at": a.Updated, "version": a.Version}
}

const driveFields = `id,name,scope_mode,client_id,account_email,account_subject,status,last_error,created_at,updated_at,version`

func (a *driveAccount) fields() []any {
	return []any{&a.ID, &a.Name, &a.ScopeMode, &a.ClientID, &a.Email, &a.Subject, &a.Status, &a.LastError, &a.Created, &a.Updated, &a.Version}
}
func (d *driveService) account(r *http.Request, id string) (driveAccount, error) {
	var a driveAccount
	err := d.s.db.QueryRow(r.Context(), `SELECT `+driveFields+` FROM drive_accounts WHERE id=$1`, id).Scan(a.fields()...)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "remote_storage_account_not_found")
	}
	return a, err
}
func (d *driveService) list(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := d.s.db.Query(r.Context(), `SELECT `+driveFields+` FROM drive_accounts ORDER BY name,id`)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var a driveAccount
		if err = rows.Scan(a.fields()...); err != nil {
			return err
		}
		items = append(items, a.public())
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func driveRandom(n int) (string, error) {
	data := make([]byte, n)
	if _, err := rand.Read(data); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(data), nil
}
func (d *driveService) saveSecret(name string, value any) error {
	if err := d.s.media.MkdirAll("storage-secrets", 0700); err != nil {
		return err
	}
	b, err := json.Marshal(value)
	if err != nil {
		return err
	}
	suffix, err := driveRandom(12)
	if err != nil {
		return err
	}
	temp := "storage-secrets/." + suffix
	f, err := d.s.media.OpenFile(temp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer d.s.media.Remove(temp)
	_, werr := f.Write(b)
	serr := f.Sync()
	cerr := f.Close()
	if err = errors.Join(werr, serr, cerr); err != nil {
		return err
	}
	return d.s.media.Rename(temp, "storage-secrets/"+name)
}
func (d *driveService) readSecret(name string, value any) error {
	f, err := d.s.media.Open("storage-secrets/" + name)
	if err != nil {
		return failure(503, "remote_storage_auth_required")
	}
	defer f.Close()
	if err = json.NewDecoder(io.LimitReader(f, 1<<20)).Decode(value); err != nil {
		return failure(503, "remote_storage_auth_required")
	}
	return nil
}
func (d *driveService) create(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		Name         string `json:"name"`
		ClientID     string `json:"client_id"`
		ClientSecret string `json:"client_secret"`
		ScopeMode    string `json:"scope_mode"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	b.Name = strings.TrimSpace(b.Name)
	b.ClientID = strings.TrimSpace(b.ClientID)
	if b.Name == "" || utf8.RuneCountInString(b.Name) > 100 || b.ClientID == "" || len(b.ClientID) > 512 || b.ClientSecret == "" || len(b.ClientSecret) > 512 || (b.ScopeMode != "drive_file" && b.ScopeMode != "drive_readonly") {
		return failure(422, "remote_storage_credentials_invalid")
	}
	random := make([]byte, 16)
	if _, err := rand.Read(random); err != nil {
		return err
	}
	id := hex.EncodeToString(random)
	if err := d.saveSecret(id+".client", object{"client_secret": b.ClientSecret}); err != nil {
		return err
	}
	_, err := d.s.db.Exec(r.Context(), `INSERT INTO drive_accounts(id,name,scope_mode,client_id) VALUES($1,$2,$3,$4)`, id, b.Name, b.ScopeMode, b.ClientID)
	if err != nil {
		_ = d.s.media.Remove("storage-secrets/" + id + ".client")
		return err
	}
	a, err := d.account(r, id)
	if err != nil {
		return err
	}
	writeJSON(w, 201, a.public())
	return nil
}
func driveRedirect(r *http.Request) string {
	return requestTransport(r) + "://" + r.Host + driveCallbackPath
}
func (d *driveService) authorize(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		AccountID string `json:"account_id"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	a, err := d.account(r, b.AccountID)
	if err != nil {
		return err
	}
	session := requestSessionToken(r)
	if session == "" {
		return failure(401, "authentication_required")
	}
	state, err := driveRandom(32)
	if err != nil {
		return err
	}
	redirect := driveRedirect(r)
	if _, err := d.s.db.Exec(r.Context(), `DELETE FROM drive_oauth_states WHERE expires_at<=now()`); err != nil {
		return err
	}
	_, err = d.s.db.Exec(r.Context(), `INSERT INTO drive_oauth_states(state_hash,session_hash,account_id,redirect_uri,expires_at) VALUES($1,$2,$3,$4,now()+interval '10 minutes')`, tokenHash(state), tokenHash(session), a.ID, redirect)
	if err != nil {
		return err
	}
	scope := "https://www.googleapis.com/auth/drive.file"
	if a.ScopeMode == "drive_readonly" {
		scope = "https://www.googleapis.com/auth/drive.readonly"
	}
	q := url.Values{"client_id": {a.ClientID}, "redirect_uri": {redirect}, "response_type": {"code"}, "scope": {scope}, "access_type": {"offline"}, "prompt": {"consent"}, "state": {state}}
	writeJSON(w, 200, object{"authorization_url": "https://accounts.google.com/o/oauth2/v2/auth?" + q.Encode()})
	return nil
}
func driveHTTPError(status int) error {
	switch status {
	case 400, 401:
		return failure(503, "remote_storage_auth_required")
	case 403:
		return failure(503, "remote_storage_forbidden")
	case 429:
		return failure(503, "remote_storage_rate_limited")
	default:
		return failure(503, "remote_storage_unavailable")
	}
}
func (d *driveService) exchange(r *http.Request, a driveAccount, fields url.Values) (driveToken, error) {
	var token driveToken
	var client struct {
		ClientSecret string `json:"client_secret"`
	}
	if err := d.readSecret(a.ID+".client", &client); err != nil {
		return token, err
	}
	fields.Set("client_id", a.ClientID)
	fields.Set("client_secret", client.ClientSecret)
	req, err := http.NewRequestWithContext(r.Context(), "POST", driveOAuthURL, strings.NewReader(fields.Encode()))
	if err != nil {
		return token, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	response, err := d.client.Do(req)
	if err != nil {
		return token, failure(503, "remote_storage_unavailable")
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		return token, driveHTTPError(response.StatusCode)
	}
	var result struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
		ExpiresIn    int64  `json:"expires_in"`
	}
	if json.NewDecoder(io.LimitReader(response.Body, 1<<20)).Decode(&result) != nil || result.AccessToken == "" || result.ExpiresIn < 0 {
		return token, failure(503, "remote_storage_invalid_response")
	}
	if result.ExpiresIn == 0 {
		result.ExpiresIn = 3600
	}
	token = driveToken{AccessToken: result.AccessToken, RefreshToken: result.RefreshToken, ExpiresAt: time.Now().Unix() + result.ExpiresIn}
	if token.RefreshToken == "" {
		token.RefreshToken = fields.Get("refresh_token")
	}
	return token, nil
}
func (d *driveService) about(r *http.Request, token string) (string, string, error) {
	req, err := http.NewRequestWithContext(r.Context(), "GET", driveAboutURL, nil)
	if err != nil {
		return "", "", err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	response, err := d.client.Do(req)
	if err != nil {
		return "", "", failure(503, "remote_storage_unavailable")
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		return "", "", driveHTTPError(response.StatusCode)
	}
	var result struct {
		User struct {
			Email string `json:"emailAddress"`
			ID    string `json:"permissionId"`
		} `json:"user"`
	}
	if json.NewDecoder(io.LimitReader(response.Body, 1<<20)).Decode(&result) != nil || result.User.ID == "" {
		return "", "", failure(503, "remote_storage_invalid_response")
	}
	return result.User.ID, result.User.Email, nil
}
func (d *driveService) finish(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		State string  `json:"state"`
		Code  *string `json:"code"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return failure(400, "remote_storage_oauth_state_invalid")
	}
	if b.State == "" || len(b.State) > 100 || (b.Code != nil && (len(*b.Code) < 1 || len(*b.Code) > 2048)) {
		return failure(400, "remote_storage_oauth_state_invalid")
	}
	session := requestSessionToken(r)
	if session == "" {
		return failure(401, "authentication_required")
	}
	var id string
	err := d.s.db.QueryRow(r.Context(), `DELETE FROM drive_oauth_states WHERE state_hash=$1 AND session_hash=$2 AND redirect_uri=$3 AND expires_at>now() RETURNING account_id`, tokenHash(b.State), tokenHash(session), driveRedirect(r)).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(400, "remote_storage_oauth_state_invalid")
	}
	if err != nil {
		return err
	}
	if b.Code == nil {
		return failure(400, "remote_storage_oauth_cancelled")
	}
	driveMutex.Lock()
	defer driveMutex.Unlock()
	a, err := d.account(r, id)
	if err != nil {
		return err
	}
	token, err := d.exchange(r, a, url.Values{"grant_type": {"authorization_code"}, "code": {*b.Code}, "redirect_uri": {driveRedirect(r)}})
	if err != nil {
		return err
	}
	if token.RefreshToken == "" {
		return failure(503, "remote_storage_auth_required")
	}
	subject, email, err := d.about(r, token.AccessToken)
	if err != nil {
		return err
	}
	if a.Subject != nil && *a.Subject != subject {
		return failure(409, "remote_storage_account_mismatch")
	}
	if err = d.saveSecret(a.ID+".token", token); err != nil {
		return err
	}
	_, err = d.s.db.Exec(r.Context(), `UPDATE drive_accounts SET account_email=$2,account_subject=$3,status='connected',last_error=NULL,updated_at=now(),version=version+1 WHERE id=$1`, id, email, subject)
	if err != nil {
		return err
	}
	a, err = d.account(r, id)
	if err != nil {
		return err
	}
	writeJSON(w, 200, a.public())
	return nil
}
func (d *driveService) token(r *http.Request, a driveAccount, refresh bool) (driveToken, error) {
	var token driveToken
	if a.Status != "connected" {
		return token, failure(503, "remote_storage_auth_required")
	}
	if err := d.readSecret(a.ID+".token", &token); err != nil {
		return token, err
	}
	if token.RefreshToken == "" {
		return token, failure(503, "remote_storage_auth_required")
	}
	if !refresh && token.AccessToken != "" && token.ExpiresAt > time.Now().Unix()+30 {
		return token, nil
	}
	next, err := d.exchange(r, a, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {token.RefreshToken}})
	if err != nil {
		var problem apiError
		if errors.As(err, &problem) && problem.code == "remote_storage_auth_required" {
			_, _ = d.s.db.Exec(r.Context(), `UPDATE drive_accounts SET status='auth_required',last_error=$2,updated_at=now(),version=version+1 WHERE id=$1`, a.ID, problem.code)
		}
		return token, err
	}
	if err = d.saveSecret(a.ID+".token", next); err != nil {
		return token, err
	}
	return next, nil
}
func (d *driveService) test(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		AccountID string `json:"account_id"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	driveMutex.Lock()
	defer driveMutex.Unlock()
	a, err := d.account(r, b.AccountID)
	if err != nil {
		return err
	}
	token, err := d.token(r, a, false)
	if err != nil {
		return err
	}
	subject, _, err := d.about(r, token.AccessToken)
	var problem apiError
	if errors.As(err, &problem) && problem.code == "remote_storage_auth_required" {
		token, err = d.token(r, a, true)
		if err != nil {
			return err
		}
		subject, _, err = d.about(r, token.AccessToken)
	}
	if err != nil {
		return err
	}
	if a.Subject == nil || subject != *a.Subject {
		return failure(409, "remote_storage_account_mismatch")
	}
	writeJSON(w, 200, a.public())
	return nil
}
func (d *driveService) revoke(w http.ResponseWriter, r *http.Request, u user) error {
	var b struct {
		AccountID string `json:"account_id"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	driveMutex.Lock()
	defer driveMutex.Unlock()
	a, err := d.account(r, b.AccountID)
	if err != nil {
		return err
	}
	var token driveToken
	if d.readSecret(a.ID+".token", &token) == nil && token.RefreshToken != "" {
		form := url.Values{"token": {token.RefreshToken}}
		req, err := http.NewRequestWithContext(r.Context(), "POST", driveRevokeURL, strings.NewReader(form.Encode()))
		if err != nil {
			return err
		}
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		response, err := d.client.Do(req)
		if err != nil {
			return failure(503, "remote_storage_unavailable")
		}
		response.Body.Close()
		if response.StatusCode != 200 && response.StatusCode != 400 {
			return driveHTTPError(response.StatusCode)
		}
	}
	if err = d.s.media.Remove("storage-secrets/" + a.ID + ".token"); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	_, err = d.s.db.Exec(r.Context(), `UPDATE drive_accounts SET status='auth_required',last_error='remote_storage_auth_required',updated_at=now(),version=version+1 WHERE id=$1`, a.ID)
	if err != nil {
		return err
	}
	if _, err = d.s.db.Exec(r.Context(), `DELETE FROM drive_oauth_states WHERE account_id=$1`, a.ID); err != nil {
		return err
	}
	a, err = d.account(r, a.ID)
	if err != nil {
		return err
	}
	writeJSON(w, 200, a.public())
	return nil
}

const driveCallbackHTML = `<!doctype html><html lang="en"><meta charset="utf-8"><title>WildString · Google Drive</title><p role="status">Google Drive</p><noscript>Enable JavaScript, then reconnect from WildString.</noscript><script src="./callback.js" defer></script></html>`
const driveCallbackJS = `const query = new URLSearchParams(location.search); history.replaceState(null, '', './callback'); async function finish() { let result = 'failed'; try { const response = await fetch('./finish', {method:'POST', headers:{'Content-Type':'application/json','X-Wildstring-Client':'web'}, body:JSON.stringify({state:query.get('state'),code:query.get('code')})}); if(response.ok) result='connected'; else { const payload=await response.json().catch(()=>null); if(payload && typeof payload.detail==='string' && /^remote_storage_[a-z0-9_]{1,64}$/.test(payload.detail)) result=payload.detail; } } finally { sessionStorage.setItem('wildstring-drive-callback',result); location.replace('../../../'); } } void finish();`
