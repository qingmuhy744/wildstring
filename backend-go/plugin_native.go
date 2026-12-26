package main

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// NativeGoPluginHandler handles built-in Go plugins registered directly in the binary.
type NativeGoPluginHandler func(ctx context.Context, method string, value any, cfg map[string]string, secrets map[string]string) (json.RawMessage, error)

var (
	nativePluginRegistryMu sync.RWMutex
	nativePluginRegistry   = map[string]NativeGoPluginHandler{}
)

func registerNativePlugin(id string, handler NativeGoPluginHandler) {
	nativePluginRegistryMu.Lock()
	defer nativePluginRegistryMu.Unlock()
	nativePluginRegistry[id] = handler
}

func lookupNativePlugin(id string) (NativeGoPluginHandler, bool) {
	nativePluginRegistryMu.RLock()
	defer nativePluginRegistryMu.RUnlock()
	h, ok := nativePluginRegistry[id]
	return h, ok
}

func readArchiveEntry(archive []byte, entryName string) ([]byte, error) {
	reader, err := zip.NewReader(bytes.NewReader(archive), int64(len(archive)))
	if err != nil {
		return nil, failure(422, "source_plugin_invalid_zip")
	}
	for _, f := range reader.File {
		if f.Name == entryName && !f.FileInfo().IsDir() {
			in, err := f.Open()
			if err != nil {
				return nil, failure(422, "source_plugin_invalid_zip")
			}
			defer in.Close()
			data, err := io.ReadAll(io.LimitReader(in, int64(f.UncompressedSize64)+1))
			if err != nil || uint64(len(data)) != f.UncompressedSize64 {
				return nil, failure(422, "source_plugin_invalid_zip")
			}
			return data, nil
		}
	}
	return nil, failure(422, "source_plugin_invalid_manifest")
}

// callNativeBinaryPlugin runs a sandboxed native binary plugin using JSON-over-stdin/stdout.
func callNativeBinaryPlugin(ctx context.Context, p pluginConfig, payload []byte, stateDir string, proxyMode string, timeout time.Duration) (json.RawMessage, error) {
	if timeout <= 0 {
		timeout = 30 * time.Second
	}
	dir, err := os.MkdirTemp("", "wildstring-native-plugin-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)

	reader, err := zip.NewReader(bytes.NewReader(p.Package), int64(len(p.Package)))
	if err != nil {
		return nil, failure(422, "source_plugin_invalid_zip")
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	for _, file := range reader.File {
		target, err := filepath.Localize(strings.TrimSuffix(file.Name, "/"))
		if err != nil {
			return nil, failure(422, "source_plugin_invalid_zip")
		}
		if file.FileInfo().IsDir() {
			if err := root.MkdirAll(target, 0700); err != nil {
				return nil, err
			}
			continue
		}
		if err := root.MkdirAll(filepath.Dir(target), 0700); err != nil {
			return nil, err
		}
		input, err := file.Open()
		if err != nil {
			return nil, err
		}
		content, err := io.ReadAll(io.LimitReader(input, int64(file.UncompressedSize64)+1))
		input.Close()
		if err != nil {
			return nil, err
		}
		mode := os.FileMode(0600)
		if file.Name == p.Manifest.Entrypoint {
			mode = 0700
		}
		if err := root.WriteFile(target, content, mode); err != nil {
			return nil, err
		}
	}

	runCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	entry, err := filepath.Localize(p.Manifest.Entrypoint)
	if err != nil {
		return nil, failure(422, "source_plugin_invalid_manifest")
	}
	entryPath := filepath.Join(dir, entry)
	stdout := &limitedBuffer{limit: pluginWasmMaxOutputBytes}
	stderr := &limitedBuffer{limit: 64 << 10}
	cmd := exec.CommandContext(runCtx, entryPath)
	cmd.Dir = stateDir
	cmd.Stdin = bytes.NewReader(payload)
	cmd.Stdout = stdout
	cmd.Stderr = stderr
	// Per ABI v3: clear environment variables for native binary plugins.
	cmd.Env = []string{}
	_ = proxyMode
	err = cmd.Run()
	if runCtx.Err() != nil {
		return nil, failure(502, "source_plugin_timeout")
	}
	if err != nil {
		return nil, failure(502, "source_plugin_worker_failed")
	}
	output := stdout.buf.Bytes()
	var result struct {
		Error string          `json:"error"`
		Value json.RawMessage `json:"value"`
	}
	if len(output) > pluginWasmMaxOutputBytes || json.Unmarshal(output, &result) != nil {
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
