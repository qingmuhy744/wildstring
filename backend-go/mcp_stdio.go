package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

// Keep tool discovery and authorization on the same HTTP handler as remote clients.
func mcpStdio(input io.Reader, output io.Writer) error {
	endpoint, err := url.Parse(strings.TrimSpace(os.Getenv("WILDSTRING_MCP_URL")))
	token := strings.TrimSpace(os.Getenv("WILDSTRING_MCP_TOKEN"))
	if err != nil || endpoint.Hostname() == "" || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" || !strings.HasPrefix(token, "ws_") {
		return errors.New("configure WILDSTRING_MCP_URL and WILDSTRING_MCP_TOKEN")
	}
	host := endpoint.Hostname()
	if endpoint.Scheme != "https" && !(endpoint.Scheme == "http" && (host == "localhost" || net.ParseIP(host).IsLoopback() || os.Getenv("WILDSTRING_MCP_ALLOW_HTTP") == "true")) {
		return errors.New("MCP requires HTTPS outside loopback")
	}
	endpoint.Path = strings.TrimRight(endpoint.Path, "/")
	if !strings.HasSuffix(endpoint.Path, "/mcp") {
		endpoint.Path += "/mcp"
	}
	client := http.Client{Timeout: 60 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	scanner := bufio.NewScanner(input)
	scanner.Buffer(nil, (1<<20)+2)
	out := json.NewEncoder(output)
	for scanner.Scan() {
		raw := bytes.TrimSpace(scanner.Bytes())
		if len(raw) == 0 {
			continue
		}
		var req struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
			Params struct {
				Meta map[string]any `json:"_meta"`
			} `json:"params"`
		}
		if json.Unmarshal(raw, &req) != nil {
			if err := out.Encode(object{"jsonrpc": "2.0", "id": nil, "error": object{"code": -32700, "message": "Parse error"}}); err != nil {
				return err
			}
			continue
		}
		post, err := http.NewRequest(http.MethodPost, endpoint.String(), bytes.NewReader(raw))
		if err != nil {
			return errors.New("invalid MCP endpoint")
		}
		post.Header.Set("Authorization", "Bearer "+token)
		post.Header.Set("Content-Type", "application/json")
		post.Header.Set("Accept", "application/json, text/event-stream")
		if v, ok := req.Params.Meta["io.modelcontextprotocol/protocolVersion"].(string); ok {
			post.Header.Set("Mcp-Protocol-Version", v)
			post.Header.Set("Mcp-Method", req.Method)
		}
		res, err := client.Do(post)
		var response json.RawMessage
		if err == nil {
			if res.StatusCode == 200 || res.StatusCode == 400 {
				var wire struct {
					JSONRPC string `json:"jsonrpc"`
				}
				body, readErr := io.ReadAll(io.LimitReader(res.Body, 16<<20))
				if readErr == nil && json.Unmarshal(body, &wire) == nil && wire.JSONRPC == "2.0" {
					response = body
				}
			}
			res.Body.Close()
		}
		// Notifications never have a reply. Never forward transport errors, HTML or credentials.
		if len(req.ID) == 0 {
			continue
		}
		var reply any = response
		if len(response) == 0 {
			reply = object{"jsonrpc": "2.0", "id": req.ID, "error": object{"code": -32000, "message": "Check the MCP endpoint and credential"}}
		}
		if err := out.Encode(reply); err != nil {
			return err
		}
	}
	return scanner.Err()
}
