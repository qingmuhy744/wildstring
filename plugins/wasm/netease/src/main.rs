mod api;
mod crypto;

use std::collections::HashMap;
use std::io::{self, Read, Write};

#[cfg(target_arch = "wasm32")]
use base64::engine::general_purpose::STANDARD as BASE64;
#[cfg(target_arch = "wasm32")]
use base64::Engine;
#[cfg(target_arch = "wasm32")]
use serde::Serialize;
use serde::Deserialize;
use serde_json::{json, Value};

use crate::api::HttpReply;

#[cfg(target_arch = "wasm32")]
#[link(wasm_import_module = "wildstring")]
extern "C" {
    fn http_fetch(req_ptr: i32, req_len: i32, out_ptr_ptr: i32, out_len_ptr: i32) -> i32;
}

#[no_mangle]
pub extern "C" fn ws_alloc(len: i32) -> i32 {
    if len <= 0 {
        return 0;
    }
    let mut buf = Vec::<u8>::with_capacity(len as usize);
    let ptr = buf.as_mut_ptr();
    std::mem::forget(buf);
    ptr as i32
}

#[cfg(target_arch = "wasm32")]
#[derive(Serialize)]
struct HostFetchRequest<'a> {
    method: &'a str,
    url: &'a str,
    headers: HashMap<String, String>,
    body_base64: String,
}

#[cfg(target_arch = "wasm32")]
#[derive(Deserialize)]
struct HostFetchResponse {
    status: u16,
    #[serde(default)]
    body_base64: String,
}

#[cfg(target_arch = "wasm32")]
fn host_fetch(
    method: &str,
    url: &str,
    headers: HashMap<String, String>,
    body: &[u8],
) -> Result<HttpReply, String> {
    let req = HostFetchRequest {
        method,
        url,
        headers,
        body_base64: BASE64.encode(body),
    };
    let req_bytes = serde_json::to_vec(&req).map_err(|_| "source_plugin_worker_failed".to_string())?;
    let mut out_ptr: u32 = 0;
    let mut out_len: u32 = 0;
    let rc = unsafe {
        http_fetch(
            req_bytes.as_ptr() as i32,
            req_bytes.len() as i32,
            (&mut out_ptr as *mut u32) as i32,
            (&mut out_len as *mut u32) as i32,
        )
    };
    match rc {
        0 => {}
        -1 => return Err("source_plugin_worker_failed".into()),
        -2 => return Err("source_plugin_endpoint_rejected".into()),
        -3 => return Err("source_plugin_timeout".into()),
        -4 => return Err("source_plugin_invalid_response".into()),
        -5 => return Err("source_plugin_rate_limited".into()),
        _ => return Err("source_plugin_worker_failed".into()),
    }
    if out_ptr == 0 || out_len == 0 {
        return Err("source_plugin_invalid_response".into());
    }
    let resp_bytes = unsafe { Vec::from_raw_parts(out_ptr as *mut u8, out_len as usize, out_len as usize) };
    let resp: HostFetchResponse =
        serde_json::from_slice(&resp_bytes).map_err(|_| "source_plugin_invalid_response".to_string())?;
    let decoded = if resp.body_base64.is_empty() {
        Vec::new()
    } else {
        BASE64
            .decode(resp.body_base64.as_bytes())
            .map_err(|_| "source_plugin_invalid_response".to_string())?
    };
    Ok(HttpReply {
        status: resp.status,
        body: decoded,
    })
}

#[cfg(not(target_arch = "wasm32"))]
fn host_fetch(
    _method: &str,
    _url: &str,
    _headers: HashMap<String, String>,
    _body: &[u8],
) -> Result<HttpReply, String> {
    Err("source_plugin_worker_failed".into())
}

#[derive(Deserialize)]
struct PluginRequest {
    method: String,
    #[serde(default)]
    value: Value,
    #[serde(default)]
    secrets: HashMap<String, String>,
}

fn dispatch(req: PluginRequest) -> Result<Value, String> {
    let cookie = req.secrets.get("cookie").map(String::as_str).unwrap_or("");
    match req.method.as_str() {
        "ping" => Ok(json!("pong")),
        "search" => api::handle_search(host_fetch, &req.value, cookie),
        "metadata" => api::handle_metadata(host_fetch, &req.value, cookie),
        "lyrics" => api::handle_lyrics(host_fetch, &req.value, cookie),
        _ => Err("source_plugin_worker_failed".into()),
    }
}

fn emit(payload: &Value) {
    if let Ok(bytes) = serde_json::to_vec(payload) {
        let mut out = io::stdout().lock();
        let _ = out.write_all(&bytes);
        let _ = out.flush();
    }
}

fn main() {
    let mut input = Vec::new();
    if io::stdin().take(256 * 1024).read_to_end(&mut input).is_err() {
        emit(&json!({ "error": "source_plugin_worker_failed" }));
        return;
    }
    let req: PluginRequest = match serde_json::from_slice(&input) {
        Ok(r) => r,
        Err(_) => {
            emit(&json!({ "error": "source_plugin_worker_failed" }));
            return;
        }
    };
    match dispatch(req) {
        Ok(value) => emit(&json!({ "value": value })),
        Err(code) => emit(&json!({ "error": code })),
    }
}
