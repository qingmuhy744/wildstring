// Synthetic WASI guest for the v3 host tests. All network calls go through
// the host import, which the tests route to their own local TLS server.
package main

import (
	"encoding/json"
	"os"
)

//go:wasmimport wildstring http_fetch
func fetch(request *byte, length uint32, response *uint32, size *uint32) int32

var response [4096]byte

//go:wasmexport ws_alloc
func allocate(size uint32) *byte {
	if size > uint32(len(response)) {
		return nil
	}
	return &response[0]
}

func main() {
	var req struct {
		Method  string            `json:"method"`
		Secrets map[string]string `json:"secrets"`
	}
	if err := json.NewDecoder(os.Stdin).Decode(&req); err != nil {
		panic(err)
	}
	if req.Method == "ping" {
		os.Stdout.WriteString(`{"value":"pong"}`)
		return
	}
	if req.Method != "search" && req.Method != "lyrics" {
		os.Stdout.WriteString(`{"error":"source_plugin_worker_failed"}`)
		return
	}
	data, _ := json.Marshal(map[string]any{
		"method":  "GET",
		"url":     "https://catalog.example/" + req.Method,
		"headers": map[string]string{"X-Fixture": req.Secrets["cookie"]},
	})
	var ptr, n uint32
	rc := fetch(&data[0], uint32(len(data)), &ptr, &n)
	if rc == -2 {
		os.Stdout.WriteString(`{"error":"source_plugin_endpoint_rejected"}`)
		return
	}
	var reply struct {
		Status int    `json:"status"`
		Body   []byte `json:"body_base64"`
	}
	if rc != 0 || ptr == 0 || n > uint32(len(response)) || json.Unmarshal(response[:n], &reply) != nil || reply.Status != 200 {
		os.Stdout.WriteString(`{"error":"source_plugin_invalid_response"}`)
		return
	}
	os.Stdout.Write(reply.Body)
}
