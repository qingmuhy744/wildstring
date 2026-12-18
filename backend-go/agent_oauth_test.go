package main

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestOAuthPKCEAndRefreshReplay(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("set WILDSTRING_TEST_POSTGRES_DSN to an isolated PostgreSQL database")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, serverSettingsSchema, musicSchema, agentSchema, agentMCPSchema, agentOAuthSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	id, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, id)
	if _, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','listener')`, id); err != nil {
		t.Fatal(err)
	}
	remoteHost := "2001:db8::" + id[:4]
	defer db.Exec(ctx, `DELETE FROM go_oauth_registration_limits WHERE identity=$1`, tokenHash(remoteHost))
	session := id + "-session"
	if _, err = db.Exec(ctx, `INSERT INTO sessions VALUES($1,$2,now()+interval '1 day')`, tokenHash(session), id); err != nil {
		t.Fatal(err)
	}
	s := &server{db: db}
	mux := http.NewServeMux()
	s.registerAgentMCP(mux)
	s.registerAgentOAuth(mux, t.TempDir())
	call := func(method, path, body, contentType string, cookie bool, token string) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.RemoteAddr = net.JoinHostPort(remoteHost, "12345")
		if contentType != "" {
			r.Header.Set("Content-Type", contentType)
		}
		r.Header.Set("X-Wildstring-Client", "web")
		if cookie {
			r.AddCookie(&http.Cookie{Name: cookieName, Value: session})
		}
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	w := call("POST", "/mcp", `{}`, "application/json", false, "")
	if w.Code != 401 || !strings.Contains(w.Header().Get("WWW-Authenticate"), "oauth-protected-resource/mcp") {
		t.Fatalf("challenge: %d %s", w.Code, w.Header().Get("WWW-Authenticate"))
	}
	w = call("GET", "/.well-known/oauth-authorization-server", "", "", false, "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "S256") {
		t.Fatalf("discovery: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/oauth/register", `{"client_name":"bad","redirect_uris":["http://public.example/callback"]}`, "application/json", false, "")
	if w.Code != 400 {
		t.Fatalf("invalid redirect: %d", w.Code)
	}
	w = call("POST", "/oauth/register", `{"client_name":"Synthetic client","redirect_uris":["http://127.0.0.1:17890/callback"],"token_endpoint_auth_method":"none"}`, "application/json", false, "")
	if w.Code != 201 {
		t.Fatalf("register: %d %s", w.Code, w.Body.String())
	}
	var client struct {
		ID string `json:"client_id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &client); err != nil {
		t.Fatal(err)
	}
	verifier := strings.Repeat("a", 43)
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])
	resource := "http://example.com/mcp"
	redirect := "http://127.0.0.1:17890/callback"
	authorize := func() string {
		t.Helper()
		body := fmt.Sprintf(`{"client_id":%q,"redirect_uri":%q,"response_type":"code","code_challenge":%q,"code_challenge_method":"S256","scope":"library:read personal:read drafts:write","state":"state-123","resource":%q}`, client.ID, redirect, challenge, resource)
		response := call("POST", "/api/v1/oauth/authorize/context", body, "application/json", true, "")
		if response.Code != 200 || !strings.Contains(response.Body.String(), "library:read") {
			t.Fatalf("context: %d %s", response.Code, response.Body.String())
		}
		decision := fmt.Sprintf(`{"decision":"approve","client_id":%q,"redirect_uri":%q,"code_challenge":%q,"code_challenge_method":"S256","scopes":["library:read","personal:read","drafts:write"],"state":"state-123","resource":%q}`, client.ID, redirect, challenge, resource)
		response = call("POST", "/api/v1/oauth/authorize/decision", decision, "application/json", true, "")
		if response.Code != 200 {
			t.Fatalf("decision: %d %s", response.Code, response.Body.String())
		}
		var output struct {
			RedirectTo string `json:"redirect_to"`
		}
		if err = json.Unmarshal(response.Body.Bytes(), &output); err != nil {
			t.Fatal(err)
		}
		target, err := url.Parse(output.RedirectTo)
		if err != nil || target.Query().Get("state") != "state-123" {
			t.Fatalf("redirect: %v", err)
		}
		return target.Query().Get("code")
	}
	code := authorize()
	form := url.Values{"grant_type": {"authorization_code"}, "client_id": {client.ID}, "code": {code}, "redirect_uri": {redirect}, "code_verifier": {verifier}, "resource": {resource}}
	invalidVerifier := url.Values{}
	for key, values := range form {
		invalidVerifier[key] = append([]string(nil), values...)
	}
	invalidVerifier.Set("code_verifier", strings.Repeat("b", 43))
	w = call("POST", "/oauth/token", invalidVerifier.Encode(), "application/x-www-form-urlencoded", false, "")
	if w.Code != 400 {
		t.Fatalf("invalid verifier: %d", w.Code)
	}
	w = call("POST", "/oauth/token", form.Encode(), "application/x-www-form-urlencoded", false, "")
	if w.Code != 200 {
		t.Fatalf("exchange: %d %s", w.Code, w.Body.String())
	}
	var issued struct {
		Access  string `json:"access_token"`
		Refresh string `json:"refresh_token"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &issued); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", false, issued.Access)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "search_tracks") || !strings.Contains(w.Body.String(), "create_draft") || strings.Contains(w.Body.String(), "apply_draft") {
		t.Fatalf("access: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/credentials", "", "", true, "")
	if strings.Contains(w.Body.String(), issued.Access) || strings.Contains(w.Body.String(), "Synthetic client") {
		t.Fatalf("OAuth mixed into PAT list: %s", w.Body.String())
	}
	refreshForm := url.Values{"grant_type": {"refresh_token"}, "client_id": {client.ID}, "refresh_token": {issued.Refresh}, "resource": {resource}}
	refreshForm.Set("scope", "library:read")
	w = call("POST", "/oauth/token", refreshForm.Encode(), "application/x-www-form-urlencoded", false, "")
	if w.Code != 200 {
		t.Fatalf("refresh: %d %s", w.Code, w.Body.String())
	}
	var rotated struct {
		Access  string `json:"access_token"`
		Refresh string `json:"refresh_token"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &rotated); err != nil || rotated.Refresh == issued.Refresh {
		t.Fatal("refresh did not rotate")
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", false, issued.Access)
	if w.Code != 401 {
		t.Fatalf("old access token survived refresh: %d", w.Code)
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", false, rotated.Access)
	if w.Code != 200 || strings.Contains(w.Body.String(), "create_draft") || !strings.Contains(w.Body.String(), "search_tracks") {
		t.Fatalf("narrowed scope: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/oauth/token", refreshForm.Encode(), "application/x-www-form-urlencoded", false, "")
	if w.Code != 400 {
		t.Fatalf("refresh replay: %d", w.Code)
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", false, rotated.Access)
	if w.Code != 401 {
		t.Fatalf("grant not revoked on replay: %d", w.Code)
	}
	code = authorize()
	form.Set("code", code)
	w = call("POST", "/oauth/token", form.Encode(), "application/x-www-form-urlencoded", false, "")
	if w.Code != 200 {
		t.Fatalf("second exchange: %d %s", w.Code, w.Body.String())
	}
	if err = json.Unmarshal(w.Body.Bytes(), &issued); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/oauth/token", form.Encode(), "application/x-www-form-urlencoded", false, "")
	if w.Code != 400 {
		t.Fatalf("code replay: %d", w.Code)
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", false, issued.Access)
	if w.Code != 401 {
		t.Fatalf("code replay grant still valid: %d", w.Code)
	}
	w = call("POST", "/api/v1/oauth/clients", `{"name":"Confidential","redirect_uris":["http://127.0.0.1:17890/callback"],"token_endpoint_auth_method":"client_secret_basic"}`, "application/json", true, "")
	if w.Code != 201 {
		t.Fatalf("manual registration: %d %s", w.Code, w.Body.String())
	}
	var confidential struct {
		ID     string `json:"client_id"`
		Secret string `json:"client_secret"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &confidential); err != nil || confidential.Secret == "" {
		t.Fatal("manual client has no secret")
	}
	client.ID = confidential.ID
	code = authorize()
	form.Set("client_id", client.ID)
	form.Set("code", code)
	form.Del("client_id")
	basicCall := func(path string, values url.Values, secret string) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest("POST", path, strings.NewReader(values.Encode()))
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		r.SetBasicAuth(client.ID, secret)
		out := httptest.NewRecorder()
		mux.ServeHTTP(out, r)
		return out
	}
	w = basicCall("/oauth/token", form, "wrong")
	if w.Code != 401 {
		t.Fatalf("client authentication: %d", w.Code)
	}
	w = basicCall("/oauth/token", form, confidential.Secret)
	if w.Code != 200 {
		t.Fatalf("confidential exchange: %d %s", w.Code, w.Body.String())
	}
	if err = json.Unmarshal(w.Body.Bytes(), &issued); err != nil {
		t.Fatal(err)
	}
	w = basicCall("/oauth/revoke", url.Values{"token": {issued.Refresh}}, confidential.Secret)
	if w.Code != 200 {
		t.Fatalf("token revoke: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", false, issued.Access)
	if w.Code != 401 {
		t.Fatalf("revoked token still works: %d", w.Code)
	}
	w = call("GET", "/api/v1/oauth/clients", "", "", true, "")
	if strings.Contains(w.Body.String(), confidential.Secret) {
		t.Fatal("client secret exposed in list")
	}
	w = call("DELETE", "/api/v1/oauth/clients/"+client.ID, "", "", true, "")
	if w.Code != 200 {
		t.Fatalf("delete client: %d %s", w.Code, w.Body.String())
	}

}
