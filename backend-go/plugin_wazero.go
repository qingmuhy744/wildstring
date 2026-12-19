package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"time"

	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/imports/wasi_snapshot_preview1"
)

const (
	pluginWasmMaxMemoryPages = 256 // 16 MiB
	pluginWasmMaxOutputBytes = 2 << 20
)

type limitedBuffer struct {
	buf   bytes.Buffer
	limit int
}

func (b *limitedBuffer) Write(p []byte) (int, error) {
	if b.buf.Len()+len(p) > b.limit {
		return 0, fmt.Errorf("plugin output exceeds %d bytes", b.limit)
	}
	return b.buf.Write(p)
}

// callWasmPlugin executes a v3 WASM plugin module using wazero with JSON-over-stdin/stdout.
func callWasmPlugin(ctx context.Context, wasmBytes []byte, payload []byte, timeout time.Duration) (json.RawMessage, error) {
	if len(wasmBytes) == 0 {
		return nil, failure(422, "source_plugin_invalid_manifest")
	}
	if timeout <= 0 {
		timeout = 30 * time.Second
	}
	runCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	cfg := wazero.NewRuntimeConfig().
		WithMemoryLimitPages(pluginWasmMaxMemoryPages).
		WithCloseOnContextDone(true)
	rt := wazero.NewRuntimeWithConfig(runCtx, cfg)
	defer rt.Close(context.Background())

	if _, err := wasi_snapshot_preview1.Instantiate(runCtx, rt); err != nil {
		return nil, failure(502, "source_plugin_worker_failed")
	}

	compiled, err := rt.CompileModule(runCtx, wasmBytes)
	if err != nil {
		return nil, failure(422, "source_plugin_invalid_wasm")
	}

	stdout := &limitedBuffer{limit: pluginWasmMaxOutputBytes}
	stderr := &limitedBuffer{limit: 64 << 10}
	modCfg := wazero.NewModuleConfig().
		WithName("wildstring-plugin").
		WithStdin(bytes.NewReader(payload)).
		WithStdout(stdout).
		WithStderr(stderr).
		WithArgs("plugin")

	mod, err := rt.InstantiateModule(runCtx, compiled, modCfg)
	if err != nil {
		if runCtx.Err() != nil {
			return nil, failure(502, "source_plugin_timeout")
		}
		return nil, failure(502, "source_plugin_worker_failed")
	}
	_ = mod.Close(context.Background())

	output := stdout.buf.Bytes()
	var result struct {
		Error string          `json:"error"`
		Value json.RawMessage `json:"value"`
	}
	if len(output) == 0 || len(output) > pluginWasmMaxOutputBytes || json.Unmarshal(output, &result) != nil {
		return nil, failure(502, "source_plugin_invalid_response")
	}
	if result.Error != "" {
		if !pluginErrorPattern.MatchString(result.Error) && result.Error != "lyric_scan_paused" {
			result.Error = "source_plugin_worker_failed"
		}
		return nil, failure(502, result.Error)
	}
	return result.Value, nil
}
