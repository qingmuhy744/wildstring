//! WASM v3 (`wasmi` + minimal WASI preview1) and sandboxed native binary plugin host.
//!
//! Strictly implements `contracts/plugin-abi-v3.md`:
//! - WASI preview1 provides ONLY stdin, stdout, and stderr (no filesystem, no sockets).
//! - Network requests go solely through `wildstring.http_fetch(req_ptr, req_len, out_ptr_ptr, out_len_ptr) -> i32`.
//! - `allow_hosts` exact lowercase match, `https` only (unless test-only override is configured).
//! - 16 MiB linear memory cap, 50 s total invocation deadline, 15 s per-fetch timeout,
//!   up to 3 re-checked redirects, 4 MiB response cap, 16 fetches per invocation,
//!   800 ms per-plugin request pacing when `request_pacing` is true, 2 MiB stdout cap.

use std::collections::HashMap;
use std::path::Path;
use std::process::Stdio;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine as _;
use parking_lot::Mutex;
use rand::RngCore;
use regex::Regex;
use reqwest::header::{HeaderMap as ReqHeaderMap, HeaderName, HeaderValue, LOCATION};
use reqwest::{redirect::Policy, Method, Proxy};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::process::Command;
use url::Url;
use wasmi::core::TrapCode;
use wasmi::{
    Caller, Config as WasmiConfig, Engine, Extern, Linker, Memory, ResourceLimiter, Store,
    StoreLimits, StoreLimitsBuilder,
};
use ws_core::{ApiError, ApiResult, Db};

use crate::common::now_unix;

pub const MAX_WASM_MEMORY_BYTES: usize = 16 * 1024 * 1024; // 256 pages
pub const MAX_PLUGIN_STDOUT_BYTES: usize = 2 * 1024 * 1024;
pub const MAX_PLUGIN_STDERR_BYTES: usize = 64 * 1024;
pub const MAX_HTTP_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_HTTP_FETCH_CALLS: usize = 16;
pub const MAX_HTTP_REDIRECTS: usize = 3;
pub const HTTP_FETCH_TIMEOUT: Duration = Duration::from_secs(15);
pub const PLUGIN_INVOCATION_TIMEOUT: Duration = Duration::from_secs(50);
pub const DEFAULT_REQUEST_PACING_MS: u64 = 800;
pub const WASM_FUEL_LIMIT: u64 = 500_000_000;

pub const FETCH_OK: i32 = 0;
pub const FETCH_ERR_INVALID_REQUEST: i32 = -1;
pub const FETCH_ERR_FORBIDDEN_HOST: i32 = -2;
pub const FETCH_ERR_NETWORK: i32 = -3;
pub const FETCH_ERR_TOO_LARGE: i32 = -4;
pub const FETCH_ERR_RATE_LIMITED: i32 = -5;

// WASI preview1 errno constants
const WASI_ESUCCESS: i32 = 0;
const WASI_EACCES: i32 = 2;
const WASI_EBADF: i32 = 8;
const WASI_EINVAL: i32 = 28;
const WASI_ENOSYS: i32 = 52;
const WASI_ESPIPE: i32 = 70;

const WASI_FILETYPE_CHARACTER_DEVICE: u8 = 2;

static PLUGIN_ERROR_RE: OnceLock<Regex> = OnceLock::new();
static HOST_PACING_GATES: OnceLock<Mutex<HashMap<String, Instant>>> = OnceLock::new();

fn pacing_gates() -> &'static Mutex<HashMap<String, Instant>> {
    HOST_PACING_GATES.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Sanitize a plugin error code per `contracts/plugin-abi-v3.md`.
/// Only `^source_plugin_[a-z_]+$` and `lyric_scan_paused` pass through.
pub fn sanitize_plugin_error(code: &str) -> String {
    let re = PLUGIN_ERROR_RE
        .get_or_init(|| Regex::new(r"^source_plugin_[a-z_]+$").expect("valid error regex"));
    if code == "lyric_scan_paused" || re.is_match(code) {
        code.to_string()
    } else {
        "source_plugin_worker_failed".to_string()
    }
}

/// Validate `network.allow_hosts` entries: exact lowercase hostnames, no wildcards/schemes/paths.
pub fn validate_allow_hosts(hosts: &[String]) -> ApiResult<Vec<String>> {
    let mut out = Vec::with_capacity(hosts.len());
    for raw in hosts {
        let h = raw.trim().to_ascii_lowercase();
        if h.is_empty()
            || h.contains('*')
            || h.contains("://")
            || h.contains('/')
            || h.contains('?')
            || h.contains('#')
            || h.contains('@')
            || h.contains(':')
            || h.chars().any(|c| c.is_whitespace() || c.is_control())
        {
            return Err(ApiError::unprocessable("invalid_allow_host"));
        }
        if !out.contains(&h) {
            out.push(h);
        }
    }
    Ok(out)
}

#[derive(Debug, Clone)]
pub struct HostFetchConfig {
    pub plugin_id: String,
    pub allow_hosts: Vec<String>,
    pub request_pacing: bool,
    pub pacing_ms: u64,
    pub proxy_mode: String,
    pub proxy_url: Option<String>,
    /// Test-only host override: maps an exact lowercase hostname in `allow_hosts`
    /// to a local mock base URL (e.g. `http://127.0.0.1:PORT`).
    pub test_host_override: Option<HashMap<String, String>>,
    /// Override total wall-clock invocation timeout (defaults to 50 s).
    pub invocation_timeout: Duration,
    /// Override per-fetch timeout (defaults to 15 s).
    pub fetch_timeout: Duration,
}

impl HostFetchConfig {
    pub fn new(
        plugin_id: impl Into<String>,
        allow_hosts: Vec<String>,
        request_pacing: bool,
    ) -> Self {
        Self {
            plugin_id: plugin_id.into(),
            allow_hosts: allow_hosts
                .into_iter()
                .map(|h| h.trim().to_ascii_lowercase())
                .collect(),
            request_pacing,
            pacing_ms: DEFAULT_REQUEST_PACING_MS,
            proxy_mode: "environment".to_string(),
            proxy_url: None,
            test_host_override: None,
            invocation_timeout: PLUGIN_INVOCATION_TIMEOUT,
            fetch_timeout: HTTP_FETCH_TIMEOUT,
        }
    }
}

#[derive(Debug, Deserialize)]
struct FetchRequestPayload {
    #[serde(default = "default_get")]
    method: String,
    url: String,
    #[serde(default)]
    headers: HashMap<String, String>,
    #[serde(default)]
    body_base64: String,
}

fn default_get() -> String {
    "GET".to_string()
}

#[derive(Debug, Serialize)]
struct FetchResponsePayload {
    status: u16,
    headers: HashMap<String, String>,
    body_base64: String,
}

/// Sentinel error used when WASI guest calls `proc_exit(code)`.
#[derive(Debug)]
struct WasiExit(i32);

impl std::fmt::Display for WasiExit {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "wasi exit {}", self.0)
    }
}

impl std::error::Error for WasiExit {}

impl wasmi::core::HostError for WasiExit {}

struct WasmHostState {
    limits: StoreLimits,
    stdin_buf: Vec<u8>,
    stdin_pos: usize,
    stdout_buf: Vec<u8>,
    stderr_buf: Vec<u8>,
    exit_code: Option<i32>,
    http_calls: usize,
    deadline: Instant,
    fetch_cfg: HostFetchConfig,
    http_client: reqwest::Client,
    rt_handle: tokio::runtime::Handle,
    db: Option<Arc<Db>>,
}

impl ResourceLimiter for WasmHostState {
    fn memory_growing(
        &mut self,
        current: usize,
        desired: usize,
        maximum: Option<usize>,
    ) -> Result<bool, wasmi::errors::MemoryError> {
        if desired > MAX_WASM_MEMORY_BYTES {
            return Ok(false);
        }
        self.limits.memory_growing(current, desired, maximum)
    }

    fn table_growing(
        &mut self,
        current: u32,
        desired: u32,
        maximum: Option<u32>,
    ) -> Result<bool, wasmi::errors::TableError> {
        self.limits.table_growing(current, desired, maximum)
    }
}

/// Build a `reqwest::Client` honoring `proxy_mode` and disabling automatic redirects
/// so every redirect hop is re-validated against `allow_hosts`.
fn build_fetch_client(cfg: &HostFetchConfig) -> Result<reqwest::Client, reqwest::Error> {
    let mut builder = reqwest::Client::builder()
        .redirect(Policy::none())
        .user_agent("WildString-PluginHost/3.0");
    match cfg.proxy_mode.as_str() {
        "direct" | "off" => {
            builder = builder.no_proxy();
        }
        "custom" => {
            if let Some(ref raw) = cfg.proxy_url {
                if !raw.trim().is_empty() {
                    let proxy = Proxy::all(raw.trim())?;
                    builder = builder.proxy(proxy);
                }
            }
        }
        _ => {
            // "environment" (default): reqwest uses HTTP_PROXY/HTTPS_PROXY/NO_PROXY
        }
    }
    builder.build()
}

/// Check URL against `allow_hosts` and `https`-only rule, applying test-only host override if set.
pub fn resolve_allowed_url(raw_url: &str, cfg: &HostFetchConfig) -> Result<(Url, String), i32> {
    if raw_url.bytes().any(|b| b < 0x20 || b == 0x7f) {
        return Err(FETCH_ERR_FORBIDDEN_HOST);
    }
    let parsed = Url::parse(raw_url).map_err(|_| FETCH_ERR_INVALID_REQUEST)?;
    if !parsed.username().is_empty() || parsed.password().is_some() || parsed.fragment().is_some() {
        return Err(FETCH_ERR_FORBIDDEN_HOST);
    }
    let scheme = parsed.scheme().to_ascii_lowercase();
    let host = parsed
        .host_str()
        .map(|h| h.to_ascii_lowercase())
        .ok_or(FETCH_ERR_FORBIDDEN_HOST)?;

    // Exact match only; empty allow_hosts denies all network access.
    if !cfg.allow_hosts.iter().any(|allowed| allowed == &host) {
        return Err(FETCH_ERR_FORBIDDEN_HOST);
    }

    // Check test-only override mapping an allowed host to a local mock server.
    if let Some(ref overrides) = cfg.test_host_override {
        if let Some(mock_base) = overrides.get(&host) {
            if scheme != "https" && scheme != "http" {
                return Err(FETCH_ERR_FORBIDDEN_HOST);
            }
            let mut target = Url::parse(mock_base).map_err(|_| FETCH_ERR_NETWORK)?;
            target.set_path(parsed.path());
            target.set_query(parsed.query());
            return Ok((target, host));
        }
    }

    if scheme != "https" {
        return Err(FETCH_ERR_FORBIDDEN_HOST);
    }
    if let Some(port) = parsed.port() {
        if port != 443 {
            return Err(FETCH_ERR_FORBIDDEN_HOST);
        }
    }
    Ok((parsed, host))
}

async fn enforce_pacing(
    plugin_id: &str,
    pacing_ms: u64,
    deadline: Instant,
    db: Option<&Arc<Db>>,
) -> Result<(), i32> {
    if pacing_ms == 0 {
        return Ok(());
    }
    let interval = Duration::from_millis(pacing_ms);
    let wait_until = {
        let mut gates = pacing_gates().lock();
        let now = Instant::now();
        let next = gates.get(plugin_id).copied().unwrap_or(now);
        let scheduled = if next > now { next } else { now };
        gates.insert(plugin_id.to_string(), scheduled + interval);
        scheduled
    };

    if let Some(db) = db {
        let pid = plugin_id.to_string();
        let now_s = now_unix();
        let _ = db.write(|conn| {
            let cooldown: Option<f64> = conn
                .query_row(
                    "SELECT cooldown_until FROM plugin_request_gates WHERE plugin_id = ?",
                    params![pid],
                    |r| r.get(0),
                )
                .ok();
            if let Some(cd) = cooldown {
                if cd > now_s {
                    return Err(ApiError::too_many_requests("source_plugin_rate_limited"));
                }
            }
            conn.execute(
                "INSERT INTO plugin_request_gates(plugin_id, last_at, next_at, cooldown_until)
                 VALUES(?, ?, ?, 0)
                 ON CONFLICT(plugin_id) DO UPDATE SET
                   last_at = excluded.last_at,
                   next_at = excluded.next_at",
                params![pid, now_s, now_s + (pacing_ms as f64) / 1000.0],
            )?;
            Ok(())
        });
    }

    let now = Instant::now();
    if wait_until > now {
        if wait_until >= deadline {
            return Err(FETCH_ERR_NETWORK);
        }
        tokio::time::sleep_until(tokio::time::Instant::from_std(wait_until)).await;
    }
    Ok(())
}

async fn perform_http_fetch(
    client: &reqwest::Client,
    cfg: &HostFetchConfig,
    deadline: Instant,
    db: Option<&Arc<Db>>,
    req: FetchRequestPayload,
) -> Result<FetchResponsePayload, i32> {
    let mut method = Method::from_bytes(req.method.trim().to_ascii_uppercase().as_bytes())
        .map_err(|_| FETCH_ERR_INVALID_REQUEST)?;
    if !matches!(
        method,
        Method::GET | Method::POST | Method::PUT | Method::PATCH | Method::DELETE | Method::HEAD
    ) {
        return Err(FETCH_ERR_INVALID_REQUEST);
    }

    let mut logical_url = Url::parse(&req.url).map_err(|_| FETCH_ERR_INVALID_REQUEST)?;
    let (mut current_url, mut current_host) = resolve_allowed_url(&req.url, cfg)?;
    let mut body_bytes = if req.body_base64.is_empty() {
        Vec::new()
    } else {
        BASE64
            .decode(req.body_base64.trim())
            .map_err(|_| FETCH_ERR_INVALID_REQUEST)?
    };
    if body_bytes.len() > MAX_HTTP_RESPONSE_BYTES {
        return Err(FETCH_ERR_INVALID_REQUEST);
    }

    let mut headers = ReqHeaderMap::new();
    for (k, v) in &req.headers {
        let lower = k.to_ascii_lowercase();
        // Do not let plugins override host/proxy/connection headers.
        if matches!(
            lower.as_str(),
            "host" | "connection" | "proxy-authorization" | "content-length" | "transfer-encoding"
        ) {
            continue;
        }
        if let (Ok(name), Ok(val)) = (
            HeaderName::from_bytes(lower.as_bytes()),
            HeaderValue::from_str(v),
        ) {
            headers.insert(name, val);
        }
    }

    if cfg.request_pacing {
        enforce_pacing(&cfg.plugin_id, cfg.pacing_ms, deadline, db).await?;
    }

    for redirect_count in 0..=MAX_HTTP_REDIRECTS {
        let now = Instant::now();
        if now >= deadline {
            return Err(FETCH_ERR_NETWORK);
        }
        let remaining = deadline
            .saturating_duration_since(now)
            .min(cfg.fetch_timeout);

        let mut builder = client
            .request(method.clone(), current_url.clone())
            .headers(headers.clone())
            .timeout(remaining);
        if !body_bytes.is_empty() && method != Method::GET && method != Method::HEAD {
            builder = builder.body(body_bytes.clone());
        }

        let mut resp = builder.send().await.map_err(|_| FETCH_ERR_NETWORK)?;
        let status = resp.status();

        if status.is_redirection() {
            let Some(loc) = resp.headers().get(LOCATION).and_then(|v| v.to_str().ok()) else {
                return Err(FETCH_ERR_NETWORK);
            };
            if redirect_count >= MAX_HTTP_REDIRECTS {
                return Err(FETCH_ERR_NETWORK);
            }
            // Resolve relative redirects against the logical target URL.
            let next_raw = if loc.starts_with("http://") || loc.starts_with("https://") {
                loc.to_string()
            } else {
                logical_url
                    .join(loc)
                    .map_err(|_| FETCH_ERR_NETWORK)?
                    .to_string()
            };
            let next_logical = Url::parse(&next_raw).map_err(|_| FETCH_ERR_INVALID_REQUEST)?;
            let (next_url, next_host) = resolve_allowed_url(&next_raw, cfg)?;
            if next_host != current_host {
                headers.remove("authorization");
                headers.remove("cookie");
            }
            if matches!(status.as_u16(), 301..=303) && method != Method::HEAD {
                method = Method::GET;
                body_bytes.clear();
                headers.remove("content-type");
            }
            logical_url = next_logical;
            current_url = next_url;
            current_host = next_host;
            continue;
        }

        if let Some(cl) = resp.content_length() {
            if cl as usize > MAX_HTTP_RESPONSE_BYTES {
                return Err(FETCH_ERR_TOO_LARGE);
            }
        }

        let mut resp_headers = HashMap::new();
        for (k, v) in resp.headers() {
            if let Ok(s) = v.to_str() {
                resp_headers.insert(k.as_str().to_ascii_lowercase(), s.to_string());
            }
        }

        let mut out = Vec::new();
        while let Some(chunk) = resp.chunk().await.map_err(|_| FETCH_ERR_NETWORK)? {
            if out.len().saturating_add(chunk.len()) > MAX_HTTP_RESPONSE_BYTES {
                return Err(FETCH_ERR_TOO_LARGE);
            }
            out.extend_from_slice(&chunk);
        }

        return Ok(FetchResponsePayload {
            status: status.as_u16(),
            headers: resp_headers,
            body_base64: BASE64.encode(&out),
        });
    }

    Err(FETCH_ERR_NETWORK)
}

fn get_memory(caller: &mut Caller<'_, WasmHostState>) -> Option<Memory> {
    caller.get_export("memory").and_then(Extern::into_memory)
}

fn write_u32_le(
    mem: &Memory,
    caller: &mut Caller<'_, WasmHostState>,
    addr: usize,
    val: u32,
) -> bool {
    mem.write(caller, addr, &val.to_le_bytes()).is_ok()
}

fn read_u32_le(mem: &Memory, caller: &Caller<'_, WasmHostState>, addr: usize) -> Option<u32> {
    let mut b = [0u8; 4];
    mem.read(caller, addr, &mut b).ok()?;
    Some(u32::from_le_bytes(b))
}

fn register_wildstring_imports(linker: &mut Linker<WasmHostState>) -> ApiResult<()> {
    linker
        .func_wrap(
            "wildstring",
            "http_fetch",
            |mut caller: Caller<'_, WasmHostState>,
             req_ptr: i32,
             req_len: i32,
             out_ptr_ptr: i32,
             out_len_ptr: i32|
             -> i32 {
                if req_ptr < 0 || req_len < 0 || out_ptr_ptr < 0 || out_len_ptr < 0 {
                    return FETCH_ERR_INVALID_REQUEST;
                }
                if (req_len as usize) > MAX_HTTP_RESPONSE_BYTES {
                    return FETCH_ERR_INVALID_REQUEST;
                }
                let Some(mem) = get_memory(&mut caller) else {
                    return FETCH_ERR_NETWORK;
                };
                let mut req_buf = vec![0u8; req_len as usize];
                if mem.read(&caller, req_ptr as usize, &mut req_buf).is_err() {
                    return FETCH_ERR_INVALID_REQUEST;
                }
                let req_payload: FetchRequestPayload = match serde_json::from_slice(&req_buf) {
                    Ok(p) => p,
                    Err(_) => return FETCH_ERR_INVALID_REQUEST,
                };

                // Enforce per-invocation call budget.
                if caller.data().http_calls >= MAX_HTTP_FETCH_CALLS {
                    return FETCH_ERR_RATE_LIMITED;
                }
                caller.data_mut().http_calls += 1;

                let client = caller.data().http_client.clone();
                let cfg = caller.data().fetch_cfg.clone();
                let deadline = caller.data().deadline;
                let db = caller.data().db.clone();
                let handle = caller.data().rt_handle.clone();

                let resp_payload = match handle.block_on(perform_http_fetch(
                    &client,
                    &cfg,
                    deadline,
                    db.as_ref(),
                    req_payload,
                )) {
                    Ok(p) => p,
                    Err(code) => return code,
                };

                let resp_bytes = match serde_json::to_vec(&resp_payload) {
                    Ok(b) => b,
                    Err(_) => return FETCH_ERR_NETWORK,
                };
                let resp_len = match i32::try_from(resp_bytes.len()) {
                    Ok(n) => n,
                    Err(_) => return FETCH_ERR_TOO_LARGE,
                };

                let alloc_func = match caller
                    .get_export("ws_alloc")
                    .and_then(Extern::into_func)
                    .and_then(|f| f.typed::<i32, i32>(&caller).ok())
                {
                    Some(f) => f,
                    None => return FETCH_ERR_NETWORK,
                };
                let out_ptr = match alloc_func.call(&mut caller, resp_len) {
                    Ok(p) if p > 0 => p as usize,
                    _ => return FETCH_ERR_NETWORK,
                };

                let Some(mem) = get_memory(&mut caller) else {
                    return FETCH_ERR_NETWORK;
                };
                if mem.write(&mut caller, out_ptr, &resp_bytes).is_err() {
                    return FETCH_ERR_NETWORK;
                }
                if !write_u32_le(&mem, &mut caller, out_ptr_ptr as usize, out_ptr as u32)
                    || !write_u32_le(
                        &mem,
                        &mut caller,
                        out_len_ptr as usize,
                        resp_bytes.len() as u32,
                    )
                {
                    return FETCH_ERR_NETWORK;
                }
                FETCH_OK
            },
        )
        .map_err(|e| ApiError::internal(format!("wasm_link_http_fetch: {e}")))?;
    Ok(())
}

fn register_wasi_preview1_imports(linker: &mut Linker<WasmHostState>) -> ApiResult<()> {
    let m = "wasi_snapshot_preview1";

    // args_sizes_get(argc_ptr, argv_buf_size_ptr) -> errno
    linker
        .func_wrap(
            m,
            "args_sizes_get",
            |mut caller: Caller<'_, WasmHostState>, argc_ptr: i32, buf_ptr: i32| -> i32 {
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let _ = write_u32_le(&mem, &mut caller, argc_ptr as usize, 0);
                let _ = write_u32_le(&mem, &mut caller, buf_ptr as usize, 0);
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "args_get",
            |_c: Caller<'_, WasmHostState>, _a: i32, _b: i32| -> i32 { WASI_ESUCCESS },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "environ_sizes_get",
            |mut caller: Caller<'_, WasmHostState>, count_ptr: i32, buf_ptr: i32| -> i32 {
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let _ = write_u32_le(&mem, &mut caller, count_ptr as usize, 0);
                let _ = write_u32_le(&mem, &mut caller, buf_ptr as usize, 0);
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "environ_get",
            |_c: Caller<'_, WasmHostState>, _a: i32, _b: i32| -> i32 { WASI_ESUCCESS },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    // fd_read(fd, iovs_ptr, iovs_len, nread_ptr) -> errno
    linker
        .func_wrap(
            m,
            "fd_read",
            |mut caller: Caller<'_, WasmHostState>,
             fd: i32,
             iovs_ptr: i32,
             iovs_len: i32,
             nread_ptr: i32|
             -> i32 {
                if fd != 0 {
                    return WASI_EBADF;
                }
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let mut total = 0usize;
                for i in 0..iovs_len.max(0) as usize {
                    let base = iovs_ptr as usize + i * 8;
                    let Some(ptr) = read_u32_le(&mem, &caller, base) else {
                        return WASI_EINVAL;
                    };
                    let Some(len) = read_u32_le(&mem, &caller, base + 4) else {
                        return WASI_EINVAL;
                    };
                    let avail = caller
                        .data()
                        .stdin_buf
                        .len()
                        .saturating_sub(caller.data().stdin_pos);
                    if avail == 0 {
                        break;
                    }
                    let take = avail.min(len as usize);
                    let start = caller.data().stdin_pos;
                    let chunk = caller.data().stdin_buf[start..start + take].to_vec();
                    if mem.write(&mut caller, ptr as usize, &chunk).is_err() {
                        return WASI_EINVAL;
                    }
                    caller.data_mut().stdin_pos += take;
                    total += take;
                    if take < len as usize {
                        break;
                    }
                }
                let _ = write_u32_le(&mem, &mut caller, nread_ptr as usize, total as u32);
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    // fd_write(fd, iovs_ptr, iovs_len, nwritten_ptr) -> errno
    linker
        .func_wrap(
            m,
            "fd_write",
            |mut caller: Caller<'_, WasmHostState>,
             fd: i32,
             iovs_ptr: i32,
             iovs_len: i32,
             nwritten_ptr: i32|
             -> i32 {
                if fd != 1 && fd != 2 {
                    return WASI_EBADF;
                }
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let mut total = 0usize;
                for i in 0..iovs_len.max(0) as usize {
                    let base = iovs_ptr as usize + i * 8;
                    let Some(ptr) = read_u32_le(&mem, &caller, base) else {
                        return WASI_EINVAL;
                    };
                    let Some(len) = read_u32_le(&mem, &caller, base + 4) else {
                        return WASI_EINVAL;
                    };
                    let mut buf = vec![0u8; len as usize];
                    if mem.read(&caller, ptr as usize, &mut buf).is_err() {
                        return WASI_EINVAL;
                    }
                    if fd == 1 {
                        if caller.data().stdout_buf.len().saturating_add(buf.len())
                            > MAX_PLUGIN_STDOUT_BYTES
                        {
                            return WASI_EINVAL;
                        }
                        caller.data_mut().stdout_buf.extend_from_slice(&buf);
                    } else {
                        let space =
                            MAX_PLUGIN_STDERR_BYTES.saturating_sub(caller.data().stderr_buf.len());
                        let take = space.min(buf.len());
                        caller.data_mut().stderr_buf.extend_from_slice(&buf[..take]);
                    }
                    total += buf.len();
                }
                let _ = write_u32_le(&mem, &mut caller, nwritten_ptr as usize, total as u32);
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "fd_close",
            |_c: Caller<'_, WasmHostState>, fd: i32| -> i32 {
                if (0..=2).contains(&fd) {
                    WASI_ESUCCESS
                } else {
                    WASI_EBADF
                }
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "fd_seek",
            |_c: Caller<'_, WasmHostState>, _fd: i32, _off: i64, _whence: i32, _out: i32| -> i32 {
                WASI_ESPIPE
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "fd_fdstat_get",
            |mut caller: Caller<'_, WasmHostState>, fd: i32, stat_ptr: i32| -> i32 {
                if !(0..=2).contains(&fd) {
                    return WASI_EBADF;
                }
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let mut buf = [0u8; 24];
                buf[0] = WASI_FILETYPE_CHARACTER_DEVICE;
                // Rights: stdin read (2), stdout/stderr write (64)
                let rights: u64 = if fd == 0 { 1 << 1 } else { 1 << 6 };
                buf[8..16].copy_from_slice(&rights.to_le_bytes());
                let _ = mem.write(&mut caller, stat_ptr as usize, &buf);
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "fd_fdstat_set_flags",
            |_c: Caller<'_, WasmHostState>, fd: i32, _flags: i32| -> i32 {
                if (0..=2).contains(&fd) {
                    WASI_ESUCCESS
                } else {
                    WASI_EBADF
                }
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "fd_prestat_get",
            |_c: Caller<'_, WasmHostState>, _fd: i32, _out: i32| -> i32 {
                // No preopened directories (zero filesystem access).
                WASI_EBADF
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "fd_prestat_dir_name",
            |_c: Caller<'_, WasmHostState>, _fd: i32, _p: i32, _l: i32| -> i32 { WASI_EBADF },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "path_open",
            |_c: Caller<'_, WasmHostState>,
             _a: i32,
             _b: i32,
             _c2: i32,
             _d: i32,
             _e: i32,
             _f: i64,
             _g: i64,
             _h: i32,
             _i: i32|
             -> i32 { WASI_EACCES },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "path_filestat_get",
            |_c: Caller<'_, WasmHostState>, _a: i32, _b: i32, _c2: i32, _d: i32, _e: i32| -> i32 {
                WASI_EACCES
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "clock_time_get",
            |mut caller: Caller<'_, WasmHostState>, id: i32, _prec: i64, out_ptr: i32| -> i32 {
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let nanos: u64 = match id {
                    0 => SystemTime::now()
                        .duration_since(UNIX_EPOCH)
                        .map(|d| d.as_nanos() as u64)
                        .unwrap_or(0),
                    _ => caller.data().deadline.elapsed().as_nanos() as u64,
                };
                if mem
                    .write(&mut caller, out_ptr as usize, &nanos.to_le_bytes())
                    .is_err()
                {
                    return WASI_EINVAL;
                }
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "random_get",
            |mut caller: Caller<'_, WasmHostState>, buf_ptr: i32, buf_len: i32| -> i32 {
                if buf_len < 0 {
                    return WASI_EINVAL;
                }
                let Some(mem) = get_memory(&mut caller) else {
                    return WASI_EINVAL;
                };
                let mut tmp = vec![0u8; buf_len as usize];
                rand::thread_rng().fill_bytes(&mut tmp);
                if mem.write(&mut caller, buf_ptr as usize, &tmp).is_err() {
                    return WASI_EINVAL;
                }
                WASI_ESUCCESS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(m, "sched_yield", |_c: Caller<'_, WasmHostState>| -> i32 {
            WASI_ESUCCESS
        })
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "proc_exit",
            |mut caller: Caller<'_, WasmHostState>, code: i32| -> Result<(), wasmi::Error> {
                caller.data_mut().exit_code = Some(code);
                Err(wasmi::Error::host(WasiExit(code)))
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    // Explicitly block sockets if a guest links them lazily.
    linker
        .func_wrap(
            m,
            "sock_recv",
            |_c: Caller<'_, WasmHostState>,
             _a: i32,
             _b: i32,
             _c2: i32,
             _d: i32,
             _e: i32,
             _f: i32|
             -> i32 { WASI_ENOSYS },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;
    linker
        .func_wrap(
            m,
            "sock_send",
            |_c: Caller<'_, WasmHostState>, _a: i32, _b: i32, _c2: i32, _d: i32, _e: i32| -> i32 {
                WASI_ENOSYS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;
    linker
        .func_wrap(
            m,
            "sock_shutdown",
            |_c: Caller<'_, WasmHostState>, _a: i32, _b: i32| -> i32 { WASI_ENOSYS },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    linker
        .func_wrap(
            m,
            "poll_oneoff",
            |_c: Caller<'_, WasmHostState>, _in: i32, _out: i32, _nsub: i32, _nev: i32| -> i32 {
                WASI_ENOSYS
            },
        )
        .map_err(|e| ApiError::internal(format!("wasi_link: {e}")))?;

    Ok(())
}

fn decode_plugin_response(stdout: &[u8]) -> ApiResult<Value> {
    if stdout.len() > MAX_PLUGIN_STDOUT_BYTES {
        return Err(ApiError::Custom {
            status: axum::http::StatusCode::BAD_GATEWAY,
            detail: "source_plugin_output_too_large".to_string(),
        });
    }
    let parsed: Value = serde_json::from_slice(stdout).map_err(|_| ApiError::Custom {
        status: axum::http::StatusCode::BAD_GATEWAY,
        detail: "source_plugin_invalid_response".to_string(),
    })?;
    let Some(obj) = parsed.as_object() else {
        return Err(ApiError::Custom {
            status: axum::http::StatusCode::BAD_GATEWAY,
            detail: "source_plugin_invalid_response".to_string(),
        });
    };
    if let Some(err_val) = obj.get("error") {
        let raw_code = err_val.as_str().unwrap_or("");
        let code = sanitize_plugin_error(raw_code);
        let status = match code.as_str() {
            "source_plugin_rate_limited" => axum::http::StatusCode::TOO_MANY_REQUESTS,
            "lyric_scan_paused" => axum::http::StatusCode::CONFLICT,
            _ => axum::http::StatusCode::BAD_GATEWAY,
        };
        return Err(ApiError::Custom {
            status,
            detail: code,
        });
    }
    obj.get("value").cloned().ok_or_else(|| ApiError::Custom {
        status: axum::http::StatusCode::BAD_GATEWAY,
        detail: "source_plugin_invalid_response".to_string(),
    })
}

/// Execute a WASM v3 plugin instance using the stdin/stdout JSON convention and `wildstring.http_fetch`.
pub async fn run_wasm_invocation(
    wasm_bytes: Vec<u8>,
    request: Value,
    fetch_cfg: HostFetchConfig,
    db: Option<Arc<Db>>,
) -> ApiResult<Value> {
    let stdin_buf = serde_json::to_vec(&request)?;
    let http_client = build_fetch_client(&fetch_cfg)
        .map_err(|_| ApiError::internal("plugin_http_client_failed"))?;
    let invocation_timeout = fetch_cfg.invocation_timeout;
    let deadline = Instant::now() + invocation_timeout;
    let rt_handle = tokio::runtime::Handle::current();

    let join = tokio::task::spawn_blocking(move || {
        let mut config = WasmiConfig::default();
        config.consume_fuel(true);
        let engine = Engine::new(&config);
        let module = wasmi::Module::new(&engine, &wasm_bytes)
            .map_err(|e| ApiError::unprocessable(format!("invalid_wasm_module: {e}")))?;

        let limits = StoreLimitsBuilder::new()
            .memory_size(MAX_WASM_MEMORY_BYTES)
            .instances(1)
            .tables(4)
            .build();
        let host_state = WasmHostState {
            limits,
            stdin_buf,
            stdin_pos: 0,
            stdout_buf: Vec::new(),
            stderr_buf: Vec::new(),
            exit_code: None,
            http_calls: 0,
            deadline,
            fetch_cfg,
            http_client,
            rt_handle,
            db,
        };
        let mut store = Store::new(&engine, host_state);
        store.limiter(|s| &mut s.limits);
        store
            .set_fuel(WASM_FUEL_LIMIT)
            .map_err(|e| ApiError::internal(format!("wasm_fuel_error: {e}")))?;

        let mut linker = Linker::<WasmHostState>::new(&engine);
        register_wildstring_imports(&mut linker)?;
        register_wasi_preview1_imports(&mut linker)?;

        let pre = linker
            .instantiate(&mut store, &module)
            .map_err(|e| ApiError::unprocessable(format!("wasm_instantiate_failed: {e}")))?;
        let instance = pre
            .start(&mut store)
            .map_err(|e| ApiError::unprocessable(format!("wasm_start_failed: {e}")))?;

        if let Ok(start_fn) = instance.get_typed_func::<(), ()>(&store, "_start") {
            match start_fn.call(&mut store, ()) {
                Ok(()) => {}
                Err(err) => {
                    if let Some(exit) = err.downcast_ref::<WasiExit>() {
                        if exit.0 != 0 {
                            return Err(ApiError::Custom {
                                status: axum::http::StatusCode::BAD_GATEWAY,
                                detail: "source_plugin_worker_failed".to_string(),
                            });
                        }
                    } else if matches!(err.as_trap_code(), Some(TrapCode::OutOfFuel)) {
                        return Err(ApiError::Custom {
                            status: axum::http::StatusCode::GATEWAY_TIMEOUT,
                            detail: "source_plugin_timeout".to_string(),
                        });
                    } else {
                        return Err(ApiError::Custom {
                            status: axum::http::StatusCode::BAD_GATEWAY,
                            detail: "source_plugin_worker_failed".to_string(),
                        });
                    }
                }
            }
        } else {
            return Err(ApiError::unprocessable("wasm_start_export_missing"));
        }

        if let Some(code) = store.data().exit_code {
            if code != 0 {
                return Err(ApiError::Custom {
                    status: axum::http::StatusCode::BAD_GATEWAY,
                    detail: "source_plugin_worker_failed".to_string(),
                });
            }
        }

        decode_plugin_response(&store.data().stdout_buf)
    });

    tokio::time::timeout(invocation_timeout, join)
        .await
        .map_err(|_| ApiError::Custom {
            status: axum::http::StatusCode::GATEWAY_TIMEOUT,
            detail: "source_plugin_timeout".to_string(),
        })?
        .map_err(|_| ApiError::internal("wasm_task_failed"))?
}

/// Run a sandboxed native binary plugin per `contracts/plugin-abi-v3.md`:
/// cleared env, private state cwd, 2 MiB stdout cap, 50 s timeout, JSON stdin/stdout.
pub async fn run_native_invocation(
    exe_path: &Path,
    state_dir: &Path,
    request: &Value,
) -> ApiResult<Value> {
    std::fs::create_dir_all(state_dir)?;
    let mut child = Command::new(exe_path)
        .env_clear()
        .current_dir(state_dir)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .map_err(|e| ApiError::internal(format!("binary_spawn_failed: {e}")))?;

    let payload = serde_json::to_vec(request)?;
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(&payload).await;
        let _ = stdin.shutdown().await;
    }

    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| ApiError::internal("binary_stdout_missing"))?;
    let stderr = child
        .stderr
        .take()
        .ok_or_else(|| ApiError::internal("binary_stderr_missing"))?;

    let run_fut = async {
        let mut out_buf = Vec::new();
        let mut err_buf = Vec::new();
        stdout
            .take((MAX_PLUGIN_STDOUT_BYTES + 1) as u64)
            .read_to_end(&mut out_buf)
            .await?;
        stderr
            .take(MAX_PLUGIN_STDERR_BYTES as u64)
            .read_to_end(&mut err_buf)
            .await?;
        let status = child.wait().await?;
        Ok::<_, std::io::Error>((out_buf, err_buf, status))
    };

    let (out_buf, _err_buf, status) = tokio::time::timeout(PLUGIN_INVOCATION_TIMEOUT, run_fut)
        .await
        .map_err(|_| ApiError::Custom {
            status: axum::http::StatusCode::GATEWAY_TIMEOUT,
            detail: "source_plugin_timeout".to_string(),
        })?
        .map_err(|e| ApiError::internal(format!("binary_io_failed: {e}")))?;

    if out_buf.len() > MAX_PLUGIN_STDOUT_BYTES {
        return Err(ApiError::Custom {
            status: axum::http::StatusCode::BAD_GATEWAY,
            detail: "source_plugin_output_too_large".to_string(),
        });
    }
    if !status.success() {
        return Err(ApiError::Custom {
            status: axum::http::StatusCode::BAD_GATEWAY,
            detail: "source_plugin_worker_failed".to_string(),
        });
    }
    decode_plugin_response(&out_buf)
}
