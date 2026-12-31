package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/api"
	"github.com/tetratelabs/wazero/imports/wasi_snapshot_preview1"
)

const (
	pluginWasmMaxMemoryPages  = 256 // 16 MiB
	pluginWasmMaxOutputBytes  = 2 << 20
	pluginWasmMaxRequestBytes = 1 << 20
	pluginWasmMaxFetchBytes   = 4 << 20 // 4 MiB
	pluginWasmMaxFetchCalls   = 16
	pluginWasmMaxRedirects    = 3
	pluginWasmFetchTimeout    = 15 * time.Second
	pluginWasmInvokeTimeout   = 50 * time.Second
	pluginWasmDefaultPace     = 350 * time.Millisecond

	pluginFetchOK             int32 = 0
	pluginFetchInvalidRequest int32 = -1
	pluginFetchHostBlocked    int32 = -2
	pluginFetchNetworkError   int32 = -3
	pluginFetchTooLarge       int32 = -4
	pluginFetchRateLimited    int32 = -5
)

var errPluginRedirectBlocked = errors.New("plugin redirect blocked")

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

type wasmHostOptions struct {
	pluginID   string
	allowHosts []string
	proxyMode  string
	proxyURL   string
	pacing     bool
	interval   time.Duration
	paceFn     func(ctx context.Context) error

	// Test-only overrides for redirecting allowed hostnames to a local TLS mock server.
	testHostOverrides map[string]string
	testTLSConfig     *tls.Config
	testFetchTimeout  time.Duration
}

type wasmTestHostKey struct{}

// withTestWasmHost attaches test-only host-resolution overrides to ctx so server.callPlugin
// routes allowed HTTPS hostnames to a local mock TLS server while keeping all ABI checks active.
func withTestWasmHost(ctx context.Context, overrides map[string]string, tlsConfig *tls.Config, fetchTimeout time.Duration) context.Context {
	return context.WithValue(ctx, wasmTestHostKey{}, wasmHostOptions{
		testHostOverrides: overrides,
		testTLSConfig:     tlsConfig,
		testFetchTimeout:  fetchTimeout,
	})
}

func normalizeAllowHost(raw string) (string, error) {
	host := strings.ToLower(strings.TrimSpace(raw))
	if host == "" || len(host) > 253 {
		return "", failure(422, "source_plugin_invalid_manifest")
	}
	if strings.ContainsAny(host, "*:/?#@ \t\r\n\\") || strings.Contains(host, "..") ||
		strings.HasPrefix(host, ".") || strings.HasSuffix(host, ".") ||
		strings.HasPrefix(host, "-") || strings.HasSuffix(host, "-") {
		return "", failure(422, "source_plugin_invalid_manifest")
	}
	// Accept IPv4, IPv6 (without brackets), or RFC-1123 hostnames.
	if net.ParseIP(host) != nil {
		return host, nil
	}
	for _, label := range strings.Split(host, ".") {
		if label == "" || len(label) > 63 || strings.HasPrefix(label, "-") || strings.HasSuffix(label, "-") {
			return "", failure(422, "source_plugin_invalid_manifest")
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-') {
				return "", failure(422, "source_plugin_invalid_manifest")
			}
		}
	}
	return host, nil
}

func normalizeAllowHosts(hosts []string) ([]string, error) {
	if len(hosts) == 0 {
		return nil, nil
	}
	out := make([]string, 0, len(hosts))
	for _, raw := range hosts {
		h, err := normalizeAllowHost(raw)
		if err != nil {
			return nil, err
		}
		if !slices.Contains(out, h) {
			out = append(out, h)
		}
	}
	return out, nil
}

func hostAllowed(u *url.URL, allowHosts []string) bool {
	if u == nil || !strings.EqualFold(u.Scheme, "https") || u.User != nil {
		return false
	}
	hostname := strings.ToLower(u.Hostname())
	if hostname == "" || len(allowHosts) == 0 {
		return false
	}
	return slices.Contains(allowHosts, hostname)
}

var wasmTransports sync.Map // [proxy mode, proxy URL] -> *http.Transport
var wasmBaseTransport = sync.OnceValue(func() *http.Transport {
	return podcastHTTP().Transport.(*http.Transport)
})

func wasmTransport(mode, raw string) *http.Transport {
	key := [2]string{mode, raw}
	if existing, ok := wasmTransports.Load(key); ok {
		return existing.(*http.Transport)
	}
	tr := wasmBaseTransport().Clone()
	tr.ResponseHeaderTimeout = pluginWasmFetchTimeout
	switch mode {
	case "environment":
		tr.Proxy = http.ProxyFromEnvironment
	case "custom":
		if proxy, err := parseProviderProxy(raw); err == nil && proxy != nil {
			tr.Proxy = http.ProxyURL(proxy)
			tr.DialContext = (&net.Dialer{Timeout: 10 * time.Second}).DialContext
		}
	}
	actual, _ := wasmTransports.LoadOrStore(key, tr)
	return actual.(*http.Transport)
}

func newWasmHTTPClient(opts wasmHostOptions) *http.Client {
	timeout := pluginWasmFetchTimeout
	if opts.testFetchTimeout > 0 {
		timeout = opts.testFetchTimeout
	}
	var transport *http.Transport
	if len(opts.testHostOverrides) > 0 {
		dialer := &net.Dialer{Timeout: timeout}
		transport = http.DefaultTransport.(*http.Transport).Clone()
		transport.Proxy = nil
		transport.ResponseHeaderTimeout = timeout
		transport.TLSClientConfig = opts.testTLSConfig
		transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
			host, _, err := net.SplitHostPort(address)
			if err != nil {
				return nil, err
			}
			target, ok := opts.testHostOverrides[strings.ToLower(host)]
			if !ok {
				return nil, errPluginRedirectBlocked
			}
			return dialer.DialContext(ctx, network, target)
		}
	} else {
		transport = wasmTransport(opts.proxyMode, opts.proxyURL)
	}
	return &http.Client{
		Transport: transport,
		Timeout:   timeout,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) > pluginWasmMaxRedirects {
				return errors.New("too many redirects")
			}
			if !hostAllowed(req.URL, opts.allowHosts) {
				return errPluginRedirectBlocked
			}
			return nil
		},
	}
}

type wasmFetchHost struct {
	mu           sync.Mutex
	opts         wasmHostOptions
	allowHosts   []string
	client       *http.Client
	calls        int
	lastCallAt   time.Time
	fetchTimeout time.Duration
}

type wasmFetchRequest struct {
	NoRedirect bool              `json:"no_redirect"`
	Method     string            `json:"method"`
	URL        string            `json:"url"`
	Headers    map[string]string `json:"headers"`
	BodyBase64 string            `json:"body_base64"`
}

type wasmFetchResponse struct {
	Status     int               `json:"status"`
	Headers    map[string]string `json:"headers"`
	BodyBase64 string            `json:"body_base64"`
}

func (h *wasmFetchHost) writeResponse(ctx context.Context, mod api.Module, outPtrPtr, outLenPtr uint32, payload []byte) int32 {
	mem := mod.Memory()
	if mem == nil {
		return pluginFetchNetworkError
	}
	allocFn := mod.ExportedFunction("ws_alloc")
	if allocFn == nil {
		return pluginFetchNetworkError
	}
	res, err := allocFn.Call(ctx, uint64(len(payload)))
	if err != nil || len(res) != 1 {
		return pluginFetchNetworkError
	}
	guestPtr := uint32(res[0])
	if guestPtr == 0 || !mem.Write(guestPtr, payload) {
		return pluginFetchNetworkError
	}
	if !mem.WriteUint32Le(outPtrPtr, guestPtr) || !mem.WriteUint32Le(outLenPtr, uint32(len(payload))) {
		return pluginFetchInvalidRequest
	}
	return pluginFetchOK
}

func (h *wasmFetchHost) waitPace(ctx context.Context) int32 {
	if !h.opts.pacing {
		return pluginFetchOK
	}
	interval := h.opts.interval
	if interval <= 0 {
		interval = pluginWasmDefaultPace
	}
	if h.opts.paceFn != nil {
		if err := h.opts.paceFn(ctx); err != nil {
			if ctx.Err() != nil {
				return pluginFetchNetworkError
			}
			return pluginFetchRateLimited
		}
		return pluginFetchOK
	}
	h.mu.Lock()
	var wait time.Duration
	if !h.lastCallAt.IsZero() {
		if due := h.lastCallAt.Add(interval); due.After(time.Now()) {
			wait = time.Until(due)
		}
	}
	h.mu.Unlock()
	if wait > 0 {
		timer := time.NewTimer(wait)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return pluginFetchNetworkError
		case <-timer.C:
		}
	}
	h.mu.Lock()
	h.lastCallAt = time.Now()
	h.mu.Unlock()
	return pluginFetchOK
}

func (h *wasmFetchHost) httpFetch(ctx context.Context, mod api.Module, stack []uint64) {
	reqPtr := uint32(stack[0])
	reqLen := uint32(stack[1])
	outPtrPtr := uint32(stack[2])
	outLenPtr := uint32(stack[3])

	set := func(code int32) {
		stack[0] = uint64(uint32(code))
	}

	mem := mod.Memory()
	if mem == nil || reqLen > pluginWasmMaxRequestBytes {
		set(pluginFetchInvalidRequest)
		return
	}
	rawReq, ok := mem.Read(reqPtr, reqLen)
	if !ok {
		set(pluginFetchInvalidRequest)
		return
	}
	var req wasmFetchRequest
	if err := json.Unmarshal(rawReq, &req); err != nil {
		set(pluginFetchInvalidRequest)
		return
	}
	method := strings.ToUpper(strings.TrimSpace(req.Method))
	if method == "" {
		method = http.MethodGet
	}
	if method != http.MethodGet && method != http.MethodPost && method != http.MethodHead {
		set(pluginFetchInvalidRequest)
		return
	}
	parsedURL, err := url.Parse(req.URL)
	if err != nil || parsedURL.Hostname() == "" || parsedURL.Scheme == "" {
		set(pluginFetchInvalidRequest)
		return
	}
	if !hostAllowed(parsedURL, h.allowHosts) {
		set(pluginFetchHostBlocked)
		return
	}
	var bodyBytes []byte
	if req.BodyBase64 != "" {
		bodyBytes, err = base64.StdEncoding.DecodeString(req.BodyBase64)
		if err != nil {
			set(pluginFetchInvalidRequest)
			return
		}
	}

	h.mu.Lock()
	if h.calls >= pluginWasmMaxFetchCalls {
		h.mu.Unlock()
		set(pluginFetchRateLimited)
		return
	}
	h.calls++
	h.mu.Unlock()

	if rc := h.waitPace(ctx); rc != pluginFetchOK {
		set(rc)
		return
	}

	reqCtx, cancel := context.WithTimeout(ctx, h.fetchTimeout)
	defer cancel()

	var bodyReader io.Reader
	if len(bodyBytes) > 0 {
		bodyReader = bytes.NewReader(bodyBytes)
	}
	httpReq, err := http.NewRequestWithContext(reqCtx, method, parsedURL.String(), bodyReader)
	if err != nil {
		set(pluginFetchInvalidRequest)
		return
	}
	for k, v := range req.Headers {
		key := strings.TrimSpace(k)
		if key == "" || strings.EqualFold(key, "host") || strings.EqualFold(key, "content-length") {
			continue
		}
		httpReq.Header.Set(key, v)
	}

	client := *h.client
	if req.NoRedirect {
		client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	}
	resp, err := client.Do(httpReq)
	if err != nil {
		if errors.Is(err, errPluginRedirectBlocked) {
			set(pluginFetchHostBlocked)
			return
		}
		set(pluginFetchNetworkError)
		return
	}
	defer resp.Body.Close()

	respBody, err := io.ReadAll(io.LimitReader(resp.Body, pluginWasmMaxFetchBytes+1))
	if err != nil {
		set(pluginFetchNetworkError)
		return
	}
	if len(respBody) > pluginWasmMaxFetchBytes {
		set(pluginFetchTooLarge)
		return
	}

	headers := make(map[string]string, len(resp.Header))
	for k, vals := range resp.Header {
		lk := strings.ToLower(k)
		headers[lk] = strings.Join(vals, ", ")
	}
	if cookies := resp.Header.Values("Set-Cookie"); len(cookies) > 0 {
		headers["set-cookie"] = strings.Join(cookies, "; ")
		headers["set-cookie-lines"] = strings.Join(cookies, "\n")
	}
	encoded, err := json.Marshal(wasmFetchResponse{
		Status:     resp.StatusCode,
		Headers:    headers,
		BodyBase64: base64.StdEncoding.EncodeToString(respBody),
	})
	if err != nil {
		set(pluginFetchNetworkError)
		return
	}
	set(h.writeResponse(ctx, mod, outPtrPtr, outLenPtr, encoded))
}

func validateWsAllocExport(compiled wazero.CompiledModule) bool {
	fn, ok := compiled.ExportedFunctions()["ws_alloc"]
	if !ok {
		return false
	}
	params := fn.ParamTypes()
	results := fn.ResultTypes()
	return len(params) == 1 && params[0] == api.ValueTypeI32 &&
		len(results) == 1 && results[0] == api.ValueTypeI32
}

var wasmCompilation = wazero.NewCompilationCache()
var wasmRuntimeConfig = wazero.NewRuntimeConfig().
	WithCompilationCache(wasmCompilation).
	WithMemoryLimitPages(pluginWasmMaxMemoryPages).
	WithCloseOnContextDone(true)

// CompileModule decodes and validates the binary even on a compilation cache
// hit. Reuse only immutable guest code, never the runtime or its host bindings.
var wasmModules sync.Map // plugin ID -> *wasmGuest

type wasmGuest struct {
	sync.Mutex
	binary []byte
	module wazero.CompiledModule
}

func compileWasmGuest(ctx context.Context, rt wazero.Runtime, id string, binary []byte) (wazero.CompiledModule, error) {
	value, _ := wasmModules.LoadOrStore(id, &wasmGuest{})
	guest := value.(*wasmGuest)
	guest.Lock()
	defer guest.Unlock()
	if guest.module != nil && bytes.Equal(guest.binary, binary) {
		return guest.module, nil
	}
	compiled, err := rt.CompileModule(ctx, binary)
	if err != nil || !validateWsAllocExport(compiled) {
		return nil, failure(422, "source_plugin_invalid_wasm")
	}
	guest.binary, guest.module = binary, compiled
	return compiled, nil
}

func closeWasmResources() {
	wasmTransports.Range(func(_, value any) bool { value.(*http.Transport).CloseIdleConnections(); return true })
	wasmTransports.Clear()
	wasmModules.Clear()
	_ = wasmCompilation.Close(context.Background())
}

// callWasmPlugin executes a v3 WASM plugin module using wazero with JSON-over-stdin/stdout
// and the wildstring.http_fetch host import defined by contracts/plugin-abi-v3.md.
func callWasmPlugin(ctx context.Context, wasmBytes []byte, payload []byte, opts wasmHostOptions, timeout time.Duration) (json.RawMessage, error) {
	if len(wasmBytes) == 0 {
		return nil, failure(422, "source_plugin_invalid_manifest")
	}
	allowHosts, err := normalizeAllowHosts(opts.allowHosts)
	if err != nil {
		return nil, err
	}
	opts.allowHosts = allowHosts
	if timeout <= 0 {
		timeout = pluginWasmInvokeTimeout
	}
	fetchTimeout := pluginWasmFetchTimeout
	if opts.testFetchTimeout > 0 {
		fetchTimeout = opts.testFetchTimeout
	}
	runCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	rt := wazero.NewRuntimeWithConfig(runCtx, wasmRuntimeConfig)
	defer rt.Close(context.Background())

	if _, err := wasi_snapshot_preview1.Instantiate(runCtx, rt); err != nil {
		return nil, failure(502, "source_plugin_worker_failed")
	}

	host := &wasmFetchHost{
		opts:         opts,
		allowHosts:   allowHosts,
		client:       newWasmHTTPClient(opts),
		fetchTimeout: fetchTimeout,
	}
	if _, err := rt.NewHostModuleBuilder("wildstring").
		NewFunctionBuilder().
		WithGoModuleFunction(api.GoModuleFunc(host.httpFetch),
			[]api.ValueType{api.ValueTypeI32, api.ValueTypeI32, api.ValueTypeI32, api.ValueTypeI32},
			[]api.ValueType{api.ValueTypeI32}).
		Export("http_fetch").
		Instantiate(runCtx); err != nil {
		return nil, failure(502, "source_plugin_worker_failed")
	}

	compiled, err := compileWasmGuest(runCtx, rt, opts.pluginID, wasmBytes)
	if err != nil {
		return nil, err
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
