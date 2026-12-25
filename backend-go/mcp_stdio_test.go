package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestMCPStdio(t *testing.T) {
	const token = "ws_synthetic_test_token_not_live"
	requests := 0
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/sub/mcp" || r.Header.Get("Authorization") != "Bearer "+token || r.Method != "POST" {
			t.Error("missing MCP routing or credential")
		}
		requests++
		switch requests {
		case 1:
			w.WriteHeader(202)
		case 2:
			if r.Header.Get("Mcp-Method") != "ping" || r.Header.Get("Mcp-Protocol-Version") != agentModernMCPVersion {
				t.Error("missing protocol headers")
			}
			fmt.Fprint(w, "{\n\"jsonrpc\":\"2.0\",\"id\":9007199254740993,\"result\":{}}")
		case 3:
			http.Error(w, token, 401)
		default:
			t.Error("unexpected request")
		}
	}))
	defer remote.Close()
	t.Setenv("WILDSTRING_MCP_URL", remote.URL+"/sub")
	t.Setenv("WILDSTRING_MCP_TOKEN", token)
	var stdout strings.Builder
	input := `{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":9007199254740993,"method":"ping","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"` + agentModernMCPVersion + `"}}}
{"jsonrpc":"2.0","id":"req","method":"tools/list"}
`
	if err := mcpStdio(strings.NewReader(input), &stdout); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(stdout.String()), "\n")
	if len(lines) != 2 || !strings.Contains(lines[0], "9007199254740993") || !strings.Contains(lines[1], `"id":"req"`) || !strings.Contains(lines[1], "-32000") || strings.Contains(stdout.String(), token) {
		t.Fatal("stdio framing, ID or error redaction broke")
	}
	t.Setenv("WILDSTRING_MCP_ALLOW_HTTP", "false")
	t.Setenv("WILDSTRING_MCP_URL", "http://example.org")
	if mcpStdio(strings.NewReader(""), &stdout) == nil {
		t.Error("allowed plaintext remote MCP")
	}
}
