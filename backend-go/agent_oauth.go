package main

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const agentOAuthSchema = `
CREATE TABLE IF NOT EXISTS go_oauth_clients (
 id text PRIMARY KEY, secret_hash text, name text NOT NULL, redirect_uris text[] NOT NULL,
 auth_method text NOT NULL, registration_source text NOT NULL, owner_id text REFERENCES users ON DELETE CASCADE,
 created_at timestamptz NOT NULL DEFAULT now(), last_used_at timestamptz);
CREATE TABLE IF NOT EXISTS go_oauth_grants (
 id text PRIMARY KEY, client_id text NOT NULL REFERENCES go_oauth_clients ON DELETE CASCADE,
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, scope text NOT NULL, resource text,
 created_at timestamptz NOT NULL DEFAULT now(), last_used_at timestamptz, revoked_at timestamptz);
CREATE TABLE IF NOT EXISTS go_oauth_codes (
 token_hash text PRIMARY KEY, client_id text NOT NULL REFERENCES go_oauth_clients ON DELETE CASCADE,
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, redirect_uri text NOT NULL,
 scope text NOT NULL, challenge text NOT NULL, resource text, expires_at timestamptz NOT NULL,
 used_at timestamptz, grant_id text REFERENCES go_oauth_grants ON DELETE SET NULL);
CREATE TABLE IF NOT EXISTS go_oauth_refresh (
 token_hash text PRIMARY KEY, grant_id text NOT NULL REFERENCES go_oauth_grants ON DELETE CASCADE,
 expires_at timestamptz NOT NULL, used_at timestamptz, revoked_at timestamptz);
CREATE TABLE IF NOT EXISTS go_oauth_registration_limits (identity text PRIMARY KEY, count integer NOT NULL, started_at timestamptz NOT NULL);
ALTER TABLE go_agent_credentials ADD COLUMN IF NOT EXISTS oauth_grant_id text REFERENCES go_oauth_grants ON DELETE CASCADE;
`

type oauthClient struct {
	ID           string
	SecretHash   *string
	Name         string
	RedirectURIs []string
	Method       string
	Source       string
	Owner        *string
	CreatedAt    time.Time
	LastUsed     *time.Time
}
type oauthAuthorize struct {
	ClientID     string  `json:"client_id"`
	RedirectURI  string  `json:"redirect_uri"`
	ResponseType string  `json:"response_type"`
	Challenge    string  `json:"code_challenge"`
	Method       string  `json:"code_challenge_method"`
	Scope        *string `json:"scope"`
	State        *string `json:"state"`
	Resource     *string `json:"resource"`
}

var oauthPKCE = regexp.MustCompile(`^[A-Za-z0-9_-]{43,128}$`)
var oauthVerifier = regexp.MustCompile(`^[A-Za-z0-9._~\-]{43,128}$`)

func (s *server) registerAgentOAuth(mux *http.ServeMux, webDir string) {
	mux.HandleFunc("GET /.well-known/oauth-protected-resource", s.oauthResourceMetadata)
	mux.HandleFunc("GET /.well-known/oauth-protected-resource/mcp", s.oauthResourceMetadata)
	mux.HandleFunc("GET /.well-known/oauth-authorization-server", s.oauthServerMetadata)
	mux.HandleFunc("GET /oauth/authorize", func(w http.ResponseWriter, r *http.Request) { http.ServeFile(w, r, webDir+"/index.html") })
	mux.HandleFunc("POST /oauth/register", s.oauthRegister)
	mux.HandleFunc("POST /oauth/token", s.oauthToken)
	mux.HandleFunc("POST /oauth/revoke", s.oauthRevoke)
	mux.HandleFunc("GET /api/v1/oauth/clients", s.protected(s.oauthClients))
	mux.HandleFunc("POST /api/v1/oauth/clients", s.protected(s.oauthCreateClient))
	mux.HandleFunc("DELETE /api/v1/oauth/clients/{client}", s.protected(s.oauthDeleteClient))
	mux.HandleFunc("GET /api/v1/oauth/grants", s.protected(s.oauthGrants))
	mux.HandleFunc("DELETE /api/v1/oauth/grants/{grant}", s.protected(s.oauthDeleteGrant))
	mux.HandleFunc("POST /api/v1/oauth/authorize/context", s.protected(s.oauthContext))
	mux.HandleFunc("POST /api/v1/oauth/authorize/decision", s.protected(s.oauthDecision))
}
func oauthOrigin(r *http.Request) string { return requestTransport(r) + "://" + r.Host }

func (s *server) oauthResourceMetadata(w http.ResponseWriter, r *http.Request) {
	origin := oauthOrigin(r)
	w.Header().Set("Cache-Control", "public, max-age=300")
	writeJSON(w, 200, object{"resource": origin + "/mcp", "authorization_servers": []string{origin}, "bearer_methods_supported": []string{"header"}, "scopes_supported": agentSupportedScopes, "resource_name": "WildString MCP"})
}
func (s *server) oauthServerMetadata(w http.ResponseWriter, r *http.Request) {
	origin := oauthOrigin(r)
	w.Header().Set("Cache-Control", "public, max-age=300")
	writeJSON(w, 200, object{"issuer": origin, "authorization_endpoint": origin + "/oauth/authorize", "token_endpoint": origin + "/oauth/token", "registration_endpoint": origin + "/oauth/register", "revocation_endpoint": origin + "/oauth/revoke", "response_types_supported": []string{"code"}, "response_modes_supported": []string{"query"}, "grant_types_supported": []string{"authorization_code", "refresh_token"}, "token_endpoint_auth_methods_supported": []string{"none", "client_secret_post", "client_secret_basic"}, "revocation_endpoint_auth_methods_supported": []string{"none", "client_secret_post", "client_secret_basic"}, "code_challenge_methods_supported": []string{"S256"}, "scopes_supported": agentSupportedScopes, "client_id_metadata_document_supported": false})
}
func oauthFail(w http.ResponseWriter, status int, code string) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")
	writeJSON(w, status, object{"error": code})
}
func oauthRedirectValid(raw string) bool {
	if len(raw) > 2048 || strings.ContainsAny(raw, "\r\n\t ") {
		return false
	}
	u, err := url.Parse(raw)
	if err != nil || u.Hostname() == "" || u.User != nil || u.Fragment != "" {
		return false
	}
	if u.Scheme == "https" {
		return true
	}
	host := strings.ToLower(u.Hostname())
	return u.Scheme == "http" && (host == "localhost" || host == "127.0.0.1" || host == "::1")
}
func oauthRedirectMatches(registered []string, raw string) bool {
	if !oauthRedirectValid(raw) {
		return false
	}
	candidate, _ := url.Parse(raw)
	for _, entry := range registered {
		if raw == entry {
			return true
		}
		saved, _ := url.Parse(entry)
		host := strings.ToLower(saved.Hostname())
		if saved.Scheme == "http" && candidate.Scheme == "http" && (host == "localhost" || host == "127.0.0.1" || host == "::1") && strings.EqualFold(host, candidate.Hostname()) && saved.Path == candidate.Path && saved.RawQuery == candidate.RawQuery {
			return true
		}
	}
	return false
}
func oauthResource(r *http.Request, value *string) error {
	if value == nil || *value == "" {
		return nil
	}
	if *value != oauthOrigin(r) && *value != oauthOrigin(r)+"/mcp" {
		return failure(422, "oauth_invalid_resource")
	}
	return nil
}
func oauthScope(value string) bool { _, err := parseAgentScopes(value); return err == nil }
func (s *server) oauthClient(ctx context.Context, id string) (oauthClient, error) {
	var c oauthClient
	err := s.db.QueryRow(ctx, `SELECT id,secret_hash,name,redirect_uris,auth_method,registration_source,owner_id,created_at,last_used_at FROM go_oauth_clients WHERE id=$1`, id).Scan(&c.ID, &c.SecretHash, &c.Name, &c.RedirectURIs, &c.Method, &c.Source, &c.Owner, &c.CreatedAt, &c.LastUsed)
	if errors.Is(err, pgx.ErrNoRows) {
		return c, failure(404, "oauth_client_not_found")
	}
	return c, err
}
func oauthClientDoc(c oauthClient) object {
	return object{"client_id": c.ID, "name": c.Name, "redirect_uris": c.RedirectURIs, "token_endpoint_auth_method": c.Method, "created_at": c.CreatedAt, "last_used_at": c.LastUsed}
}
func (s *server) oauthInsertClient(ctx context.Context, name string, redirects []string, method, source string, owner *string) (object, error) {
	name = strings.TrimSpace(name)
	if name == "" || len([]rune(name)) > 100 || len(redirects) == 0 || len(redirects) > 16 || (method != "none" && method != "client_secret_post" && method != "client_secret_basic") {
		return nil, failure(422, "oauth_invalid_client")
	}
	seen := map[string]bool{}
	for _, uri := range redirects {
		if !oauthRedirectValid(uri) || seen[uri] {
			return nil, failure(422, "oauth_invalid_redirect_uri")
		}
		seen[uri] = true
	}
	id, err := agentID()
	if err != nil {
		return nil, err
	}
	id = "wsa_" + id
	var secret *string
	var hash *string
	if method != "none" {
		value, err := agentID()
		if err != nil {
			return nil, err
		}
		value = "wss_" + value
		secret = &value
		hashed := tokenHash(value)
		hash = &hashed
	}
	var created time.Time
	err = s.db.QueryRow(ctx, `INSERT INTO go_oauth_clients(id,secret_hash,name,redirect_uris,auth_method,registration_source,owner_id) VALUES($1,$2,$3,$4,$5,$6,$7) RETURNING created_at`, id, hash, name, redirects, method, source, owner).Scan(&created)
	if err != nil {
		return nil, err
	}
	result := oauthClientDoc(oauthClient{ID: id, Name: name, RedirectURIs: redirects, Method: method, CreatedAt: created})
	if secret != nil {
		result["client_secret"] = *secret
	}
	return result, nil
}
func (s *server) oauthRegister(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var body struct {
		ClientName    string   `json:"client_name"`
		RedirectURIs  []string `json:"redirect_uris"`
		Method        string   `json:"token_endpoint_auth_method"`
		GrantTypes    []string `json:"grant_types"`
		ResponseTypes []string `json:"response_types"`
		Scope         string   `json:"scope"`
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32768))
	if decoder.Decode(&body) != nil || decoder.Decode(new(any)) != io.EOF {
		oauthFail(w, 400, "invalid_client_metadata")
		return
	}
	if body.ClientName == "" {
		body.ClientName = "MCP Client"
	}
	if body.Method == "" {
		body.Method = "none"
	}
	if !oauthScope(strings.TrimSpace(body.Scope)) {
		oauthFail(w, 400, "invalid_scope")
		return
	}
	if len(body.GrantTypes) > 0 {
		auth := false
		for _, grant := range body.GrantTypes {
			if grant == "authorization_code" {
				auth = true
			} else if grant != "refresh_token" {
				oauthFail(w, 400, "invalid_client_metadata")
				return
			}
		}
		if !auth {
			oauthFail(w, 400, "invalid_client_metadata")
			return
		}
	}
	for _, response := range body.ResponseTypes {
		if response != "code" {
			oauthFail(w, 400, "invalid_client_metadata")
			return
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	var count int
	err = s.db.QueryRow(r.Context(), `INSERT INTO go_oauth_registration_limits(identity,count,started_at) VALUES($1,1,now()) ON CONFLICT(identity) DO UPDATE SET count=CASE WHEN go_oauth_registration_limits.started_at<now()-interval '1 hour' THEN 1 ELSE go_oauth_registration_limits.count+1 END,started_at=CASE WHEN go_oauth_registration_limits.started_at<now()-interval '1 hour' THEN now() ELSE go_oauth_registration_limits.started_at END RETURNING count`, tokenHash(host)).Scan(&count)
	if err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	if count > 30 {
		w.Header().Set("Retry-After", "300")
		oauthFail(w, 429, "invalid_client_metadata")
		return
	}
	_, err = s.db.Exec(r.Context(), `DELETE FROM go_oauth_codes WHERE (expires_at<now() AND used_at IS NULL) OR used_at<now()-interval '24 hours'`)
	if err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	_, err = s.db.Exec(r.Context(), `DELETE FROM go_oauth_clients c WHERE registration_source='dynamic' AND created_at<now()-interval '24 hours' AND NOT EXISTS (SELECT 1 FROM go_oauth_grants g WHERE g.client_id=c.id)`)
	if err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	err = s.db.QueryRow(r.Context(), `SELECT count(*) FROM go_oauth_clients c WHERE registration_source='dynamic' AND NOT EXISTS (SELECT 1 FROM go_oauth_grants g WHERE g.client_id=c.id)`).Scan(&count)
	if err != nil || count >= 500 {
		oauthFail(w, 503, "server_error")
		return
	}
	doc, err := s.oauthInsertClient(r.Context(), body.ClientName, body.RedirectURIs, body.Method, "dynamic", nil)
	if err != nil {
		oauthFail(w, 400, "invalid_client_metadata")
		return
	}
	doc["client_name"] = body.ClientName
	delete(doc, "name")
	doc["client_id_issued_at"] = time.Now().Unix()
	doc["grant_types"] = []string{"authorization_code", "refresh_token"}
	doc["response_types"] = []string{"code"}
	if body.Method != "none" {
		doc["client_secret_expires_at"] = 0
	}
	writeJSON(w, 201, doc)
}
func (s *server) oauthClients(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT * FROM go_oauth_clients WHERE registration_source='manual' AND (owner_id=$1 OR $2='owner')),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $3 OFFSET $4) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(jsonb_build_object('client_id',id,'name',name,'redirect_uris',redirect_uris,'token_endpoint_auth_method',auth_method,'created_at',created_at,'last_used_at',last_used_at) ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, u.Profile, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) oauthCreateClient(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Name         string   `json:"name"`
		RedirectURIs []string `json:"redirect_uris"`
		Method       string   `json:"token_endpoint_auth_method"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Method == "" {
		body.Method = "client_secret_post"
	}
	var count int
	if err := s.db.QueryRow(r.Context(), `SELECT count(*) FROM go_oauth_clients WHERE owner_id=$1 AND registration_source='manual'`, u.ID).Scan(&count); err != nil {
		return err
	}
	if count >= 50 {
		return failure(409, "oauth_client_limit_reached")
	}
	doc, err := s.oauthInsertClient(r.Context(), body.Name, body.RedirectURIs, body.Method, "manual", &u.ID)
	if err != nil {
		return err
	}
	writeJSON(w, 201, doc)
	return nil
}
func (s *server) oauthDeleteClient(w http.ResponseWriter, r *http.Request, u user) error {
	result, err := s.db.Exec(r.Context(), `DELETE FROM go_oauth_clients WHERE id=$1 AND registration_source='manual' AND (owner_id=$2 OR $3='owner')`, r.PathValue("client"), u.ID, u.Profile)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "oauth_client_not_found")
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) oauthValidate(ctx context.Context, r *http.Request, u user, body oauthAuthorize) (oauthClient, error) {
	c, err := s.oauthClient(ctx, body.ClientID)
	if err != nil {
		return c, failure(422, "oauth_invalid_client")
	}
	if body.ResponseType != "code" || !oauthRedirectMatches(c.RedirectURIs, body.RedirectURI) || body.Method != "S256" || !oauthPKCE.MatchString(body.Challenge) || !oauthScope(valueOrEmpty(body.Scope)) || (body.State != nil && len(*body.State) > 4096) {
		return c, failure(422, "oauth_invalid_request")
	}
	if err = oauthResource(r, body.Resource); err != nil {
		return c, err
	}
	return c, nil
}
func valueOrEmpty(value *string) string {
	if value == nil {
		return ""
	}
	return *value
}
func (s *server) oauthContext(w http.ResponseWriter, r *http.Request, u user) error {
	var body oauthAuthorize
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	c, err := s.oauthValidate(r.Context(), r, u, body)
	if err != nil {
		return err
	}
	redirect, _ := url.Parse(body.RedirectURI)
	requested, _ := parseAgentScopes(valueOrEmpty(body.Scope))
	if len(requested) == 0 {
		requested = []string{"library:read"}
	}
	allowed, defaults := []string{}, []string{}
	for _, scope := range requested {
		if agentRoleAllows(u, scope) {
			allowed = append(allowed, scope)
			if scope != "lyrics:review" && scope != "books:review" && scope != "books:text" && scope != "notes:read" && scope != "media:upload" {
				defaults = append(defaults, scope)
			}
		}
	}
	writeJSON(w, 200, object{"client": object{"client_id": c.ID, "name": c.Name, "registration_source": c.Source}, "redirect_uri": body.RedirectURI, "redirect_host": redirect.Host, "state": body.State, "resource": body.Resource, "requested_scopes": requested, "allowed_scopes": allowed, "default_scopes": defaults, "user": object{"id": u.ID, "username": u.Username, "profile": u.Profile}})
	return nil
}
func (s *server) oauthDecision(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Decision    string   `json:"decision"`
		ClientID    string   `json:"client_id"`
		RedirectURI string   `json:"redirect_uri"`
		Challenge   string   `json:"code_challenge"`
		Method      string   `json:"code_challenge_method"`
		Scopes      []string `json:"scopes"`
		State       *string  `json:"state"`
		Resource    *string  `json:"resource"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	request := oauthAuthorize{ClientID: body.ClientID, RedirectURI: body.RedirectURI, ResponseType: "code", Challenge: body.Challenge, Method: body.Method, State: body.State, Resource: body.Resource}
	if _, err := s.oauthValidate(r.Context(), r, u, request); err != nil {
		return err
	}
	redirect, _ := url.Parse(body.RedirectURI)
	q := redirect.Query()
	if body.State != nil {
		q.Set("state", *body.State)
	}
	if body.Decision == "deny" {
		q.Set("error", "access_denied")
	} else if body.Decision == "approve" {
		scopes, err := parseAgentScopes(strings.Join(body.Scopes, " "))
		if err != nil || len(scopes) == 0 || len(scopes) != len(body.Scopes) {
			return failure(422, "oauth_invalid_scope")
		}
		for _, scope := range scopes {
			if !agentRoleAllows(u, scope) {
				return failure(403, "permission_required")
			}
		}
		raw, err := agentID()
		if err != nil {
			return err
		}
		raw = "wsc_" + raw
		_, err = s.db.Exec(r.Context(), `INSERT INTO go_oauth_codes(token_hash,client_id,user_id,redirect_uri,scope,challenge,resource,expires_at) VALUES($1,$2,$3,$4,$5,$6,$7,now()+interval '60 seconds')`, tokenHash(raw), body.ClientID, u.ID, body.RedirectURI, strings.Join(scopes, " "), body.Challenge, body.Resource)
		if err != nil {
			return err
		}
		q.Set("code", raw)
	} else {
		return failure(422, "oauth_invalid_request")
	}
	redirect.RawQuery = q.Encode()
	writeJSON(w, 200, object{"redirect_to": redirect.String()})
	return nil
}

func (s *server) oauthGrants(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT g.*,c.name,c.registration_source FROM go_oauth_grants g JOIN go_oauth_clients c ON c.id=g.client_id WHERE g.user_id=$1),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(jsonb_build_object('id',id,'client_id',client_id,'client_name',name,'registration_source',registration_source,'scopes',to_jsonb(string_to_array(scope,' ')),'created_at',created_at,'last_used_at',last_used_at,'revoked_at',revoked_at,'access_expires_at',(SELECT max(expires_at) FROM go_agent_credentials cred WHERE cred.oauth_grant_id=listed.id AND cred.revoked_at IS NULL)) ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func oauthRevokeGrant(ctx context.Context, tx pgx.Tx, id string) error {
	if _, err := tx.Exec(ctx, `UPDATE go_oauth_grants SET revoked_at=coalesce(revoked_at,now()) WHERE id=$1`, id); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE go_oauth_refresh SET revoked_at=coalesce(revoked_at,now()) WHERE grant_id=$1`, id); err != nil {
		return err
	}
	_, err := tx.Exec(ctx, `UPDATE go_agent_credentials SET revoked_at=coalesce(revoked_at,now()) WHERE oauth_grant_id=$1`, id)
	return err
}
func (s *server) oauthDeleteGrant(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var id string
	err = tx.QueryRow(ctx, `SELECT id FROM go_oauth_grants WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("grant"), u.ID).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "oauth_grant_not_found")
	}
	if err != nil {
		return err
	}
	if err = oauthRevokeGrant(ctx, tx, id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func oauthForm(w http.ResponseWriter, r *http.Request) (map[string]string, error) {
	r.Body = http.MaxBytesReader(w, r.Body, 32768)
	fields := map[string]string{}
	if strings.HasPrefix(r.Header.Get("Content-Type"), "application/json") {
		if json.NewDecoder(r.Body).Decode(&fields) != nil {
			return nil, errors.New("invalid form")
		}
		return fields, nil
	}
	if err := r.ParseForm(); err != nil {
		return nil, err
	}
	for key, values := range r.PostForm {
		if len(values) != 1 {
			return nil, errors.New("duplicate parameter")
		}
		fields[key] = values[0]
	}
	return fields, nil
}
func (s *server) oauthAuthenticate(r *http.Request, form map[string]string) (oauthClient, error) {
	id, secret := form["client_id"], form["client_secret"]
	basicID, basicSecret, basic := r.BasicAuth()
	if basic {
		if id != "" || secret != "" {
			return oauthClient{}, failure(401, "invalid_client")
		}
		id, secret = basicID, basicSecret
	}
	c, err := s.oauthClient(r.Context(), id)
	if err != nil {
		return c, failure(401, "invalid_client")
	}
	if c.Method == "none" {
		if basic || secret != "" {
			return c, failure(401, "invalid_client")
		}
		return c, nil
	}
	if (c.Method == "client_secret_basic") != basic || c.SecretHash == nil || subtle.ConstantTimeCompare([]byte(tokenHash(secret)), []byte(*c.SecretHash)) != 1 {
		return c, failure(401, "invalid_client")
	}
	return c, nil
}
func oauthIssue(ctx context.Context, tx pgx.Tx, c oauthClient, grantID, userID, scope string) (object, error) {
	access, err := agentID()
	if err != nil {
		return nil, err
	}
	second, err := agentID()
	if err != nil {
		return nil, err
	}
	access = "ws_" + access + second
	refresh, err := agentID()
	if err != nil {
		return nil, err
	}
	second, err = agentID()
	if err != nil {
		return nil, err
	}
	refresh = "wsr_" + refresh + second
	credential, err := agentID()
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at,oauth_grant_id,scopes) VALUES($1,$2,$3,$4,now()+interval '1 hour',$5,$6)`, credential, userID, "OAuth: "+c.Name, tokenHash(access), grantID, strings.Fields(scope))
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `INSERT INTO go_oauth_refresh(token_hash,grant_id,expires_at) VALUES($1,$2,now()+interval '30 days')`, tokenHash(refresh), grantID)
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `UPDATE go_oauth_grants SET last_used_at=now() WHERE id=$1`, grantID)
	if err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `UPDATE go_oauth_clients SET last_used_at=now() WHERE id=$1`, c.ID)
	if err != nil {
		return nil, err
	}
	return object{"access_token": access, "token_type": "Bearer", "expires_in": 3600, "refresh_token": refresh, "scope": scope}, nil
}
func (s *server) oauthToken(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")
	form, err := oauthForm(w, r)
	if err != nil {
		oauthFail(w, 400, "invalid_request")
		return
	}
	c, err := s.oauthAuthenticate(r, form)
	if err != nil {
		oauthFail(w, 401, "invalid_client")
		return
	}
	if form["grant_type"] != "authorization_code" && form["grant_type"] != "refresh_token" {
		oauthFail(w, 400, "unsupported_grant_type")
		return
	}
	if resource := form["resource"]; resource != "" {
		if err := oauthResource(r, &resource); err != nil {
			oauthFail(w, 400, "invalid_target")
			return
		}
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	defer tx.Rollback(ctx)
	var grantID, userID, scope string
	var actor user
	if form["grant_type"] == "authorization_code" {
		var savedClient, redirect, challenge string
		var resource *string
		var used *time.Time
		var previous *string
		var expires time.Time
		err = tx.QueryRow(ctx, `SELECT client_id,user_id,redirect_uri,challenge,resource,used_at,grant_id,expires_at,scope FROM go_oauth_codes WHERE token_hash=$1 FOR UPDATE`, tokenHash(form["code"])).Scan(&savedClient, &userID, &redirect, &challenge, &resource, &used, &previous, &expires, &scope)
		if err != nil || savedClient != c.ID {
			oauthFail(w, 400, "invalid_grant")
			return
		}
		if used != nil {
			if previous != nil {
				if err = oauthRevokeGrant(ctx, tx, *previous); err != nil {
					oauthFail(w, 500, "server_error")
					return
				}
				if err = tx.Commit(ctx); err != nil {
					oauthFail(w, 500, "server_error")
					return
				}
			}
			oauthFail(w, 400, "invalid_grant")
			return
		}
		verifier := form["code_verifier"]
		sum := sha256.Sum256([]byte(verifier))
		calculated := base64.RawURLEncoding.EncodeToString(sum[:])
		if time.Now().After(expires) || redirect != form["redirect_uri"] || !oauthVerifier.MatchString(verifier) || subtle.ConstantTimeCompare([]byte(challenge), []byte(calculated)) != 1 || (resource != nil && form["resource"] != "" && *resource != form["resource"]) {
			oauthFail(w, 400, "invalid_grant")
			return
		}
		err = tx.QueryRow(ctx, "SELECT "+userColumns+" FROM users u WHERE u.id=$1 FOR SHARE OF u", userID).Scan(actor.fields()...)
		if err != nil || !actor.Enabled {
			oauthFail(w, 400, "invalid_grant")
			return
		}
		if resource == nil && form["resource"] != "" {
			value := form["resource"]
			resource = &value
		}
		grantID, err = agentID()
		if err != nil {
			oauthFail(w, 500, "server_error")
			return
		}
		_, err = tx.Exec(ctx, `INSERT INTO go_oauth_grants(id,client_id,user_id,scope,resource) VALUES($1,$2,$3,$4,$5)`, grantID, c.ID, userID, scope, resource)
		if err != nil {
			oauthFail(w, 500, "server_error")
			return
		}
		_, err = tx.Exec(ctx, `UPDATE go_oauth_codes SET used_at=now(),grant_id=$1 WHERE token_hash=$2`, grantID, tokenHash(form["code"]))
		if err != nil {
			oauthFail(w, 500, "server_error")
			return
		}
	} else {
		var savedClient string
		var resource *string
		var used, revoked, grantRevoked *time.Time
		var expires time.Time
		err = tx.QueryRow(ctx, `SELECT g.id,g.user_id,g.client_id,t.used_at,t.revoked_at,g.revoked_at,t.expires_at,g.resource,g.scope,`+userColumns+` FROM go_oauth_refresh t JOIN go_oauth_grants g ON g.id=t.grant_id JOIN users u ON u.id=g.user_id WHERE t.token_hash=$1 FOR UPDATE OF t,g`, tokenHash(form["refresh_token"])).Scan(append([]any{&grantID, &userID, &savedClient, &used, &revoked, &grantRevoked, &expires, &resource, &scope}, actor.fields()...)...)
		if err != nil || savedClient != c.ID {
			oauthFail(w, 400, "invalid_grant")
			return
		}
		if used != nil {
			if err = oauthRevokeGrant(ctx, tx, grantID); err != nil {
				oauthFail(w, 500, "server_error")
				return
			}
			if err = tx.Commit(ctx); err != nil {
				oauthFail(w, 500, "server_error")
				return
			}
			oauthFail(w, 400, "invalid_grant")
			return
		}
		if revoked != nil || grantRevoked != nil || !actor.Enabled || time.Now().After(expires) || !oauthScope(form["scope"]) || (resource != nil && form["resource"] != "" && form["resource"] != *resource) {
			oauthFail(w, 400, "invalid_grant")
			return
		}
		if form["scope"] != "" {
			requested, _ := parseAgentScopes(form["scope"])
			for _, requestedScope := range requested {
				if !containsAgentScope(strings.Fields(scope), requestedScope) {
					oauthFail(w, 400, "invalid_scope")
					return
				}
			}
			scope = strings.Join(requested, " ")
			if _, err = tx.Exec(ctx, `UPDATE go_oauth_grants SET scope=$1 WHERE id=$2`, scope, grantID); err != nil {
				oauthFail(w, 500, "server_error")
				return
			}
		}
		_, err = tx.Exec(ctx, `UPDATE go_agent_credentials SET revoked_at=coalesce(revoked_at,now()) WHERE oauth_grant_id=$1`, grantID)
		if err != nil {
			oauthFail(w, 500, "server_error")
			return
		}
		_, err = tx.Exec(ctx, `UPDATE go_oauth_refresh SET used_at=now() WHERE token_hash=$1`, tokenHash(form["refresh_token"]))
		if err != nil {
			oauthFail(w, 500, "server_error")
			return
		}
	}
	permitted := []string{}
	for _, granted := range strings.Fields(scope) {
		if agentRoleAllows(actor, granted) {
			permitted = append(permitted, granted)
		}
	}
	if len(permitted) == 0 {
		oauthFail(w, 400, "invalid_scope")
		return
	}
	scope = strings.Join(permitted, " ")
	if _, err = tx.Exec(ctx, `UPDATE go_oauth_grants SET scope=$1 WHERE id=$2`, scope, grantID); err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	doc, err := oauthIssue(ctx, tx, c, grantID, userID, scope)
	if err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	if err = tx.Commit(ctx); err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	writeJSON(w, 200, doc)
}
func (s *server) oauthRevoke(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	form, err := oauthForm(w, r)
	if err != nil {
		oauthFail(w, 400, "invalid_request")
		return
	}
	c, err := s.oauthAuthenticate(r, form)
	if err != nil {
		oauthFail(w, 401, "invalid_client")
		return
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	defer tx.Rollback(ctx)
	var grantID string
	err = tx.QueryRow(ctx, `SELECT g.id FROM go_oauth_grants g LEFT JOIN go_oauth_refresh t ON t.grant_id=g.id LEFT JOIN go_agent_credentials a ON a.oauth_grant_id=g.id WHERE g.client_id=$1 AND (t.token_hash=$2 OR a.token_hash=$2) LIMIT 1 FOR UPDATE OF g`, c.ID, tokenHash(form["token"])).Scan(&grantID)
	if err == nil {
		if err = oauthRevokeGrant(ctx, tx, grantID); err != nil {
			oauthFail(w, 500, "server_error")
			return
		}
	} else if !errors.Is(err, pgx.ErrNoRows) {
		oauthFail(w, 500, "server_error")
		return
	}
	if err = tx.Commit(ctx); err != nil {
		oauthFail(w, 500, "server_error")
		return
	}
	writeJSON(w, 200, object{})
}
