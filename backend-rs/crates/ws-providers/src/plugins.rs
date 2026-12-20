//! Pure-Rust Music Source Plugin Host (WASM v3 via `wasmi` + Sandboxed Native Binary JSON-stdio).
//!
//! Zero Python or Node runtime. Legacy Python-only `api_version: 2` archives without a `.wasm`
//! or native binary entrypoint are rejected with HTTP 422 (`python_plugin_runtime_removed`).

use std::collections::HashMap;
use std::io::{Cursor, Read};
use std::path::PathBuf;
use std::time::Duration;

use axum::{
    body::Bytes,
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post, put},
    Json, Router,
};
use regex::Regex;
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};
use zip::ZipArchive;

use crate::common::{ensure_provider_settings_row, now_unix, parse_json_value, sha256_hex};
use crate::plugin_host::{
    run_native_invocation, run_wasm_invocation, validate_allow_hosts, HostFetchConfig,
};

pub const MAX_PLUGIN_ZIP_BYTES: usize = 32 * 1024 * 1024;
pub const PLUGIN_API_VERSION: i64 = 3;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PluginNetworkSpec {
    #[serde(default)]
    pub allow_hosts: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PluginSettingSpec {
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default = "default_setting_type", rename = "type")]
    pub kind: String, // "text" | "secret" | "boolean" | "select"
    #[serde(default)]
    pub required: bool,
}

fn default_setting_type() -> String {
    "text".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PluginManifest {
    pub id: String,
    pub name: String,
    pub version: String,
    pub api_version: i64,
    #[serde(default)]
    pub runtime: Option<String>, // "wasm" | "native"
    #[serde(default)]
    pub entrypoint: Option<String>,
    #[serde(default)]
    pub capabilities: Vec<String>,
    #[serde(default)]
    pub network: PluginNetworkSpec,
    #[serde(default)]
    pub request_pacing: bool,
    #[serde(default)]
    pub settings: Vec<PluginSettingSpec>,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub homepage: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct BuiltinPlugin {
    pub id: &'static str,
    pub name: &'static str,
    pub runtime: &'static str,
    pub capabilities: &'static [&'static str],
    pub description: &'static str,
}

pub fn builtin_plugins() -> &'static [BuiltinPlugin] {
    &[
        BuiltinPlugin {
            id: "lrclib",
            name: "LRCLIB",
            runtime: "native",
            capabilities: &["lyrics"],
            description: "Built-in Rust LRCLIB synced lyrics provider",
        },
        BuiltinPlugin {
            id: "musicbrainz",
            name: "MusicBrainz",
            runtime: "native",
            capabilities: &["metadata"],
            description: "Built-in Rust MusicBrainz metadata provider",
        },
        BuiltinPlugin {
            id: "lastfm",
            name: "Last.fm",
            runtime: "native",
            capabilities: &["metadata", "scrobble"],
            description: "Built-in Rust Last.fm metadata and scrobbling provider",
        },
        BuiltinPlugin {
            id: "caa",
            name: "Cover Art Archive",
            runtime: "native",
            capabilities: &["cover"],
            description: "Built-in Rust Cover Art Archive provider",
        },
    ]
}

#[derive(Debug, Deserialize)]
pub struct PluginSettingsUpdate {
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub metadata_enabled: Option<bool>,
    #[serde(default)]
    pub lyrics_enabled: Option<bool>,
    #[serde(default)]
    pub priority: Option<i64>,
    #[serde(default)]
    pub config: Option<Value>,
    #[serde(default)]
    pub clear_secrets: Option<Vec<String>>,
    #[serde(default)]
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct PluginTestBody {
    #[serde(default)]
    pub method: Option<String>,
    #[serde(default)]
    pub action: Option<String>,
    #[serde(default)]
    pub value: Option<Value>,
    #[serde(default)]
    pub payload: Option<Value>,
}

#[derive(Debug, Default, Deserialize)]
pub struct UninstallQuery {
    pub version: Option<i64>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/manage/source-plugins", get(catalog))
        .route("/api/v1/manage/source-plugins/import", post(import_plugin))
        .route(
            "/api/v1/manage/source-plugins/{identity}",
            put(save_settings).delete(uninstall_plugin),
        )
        .route(
            "/api/v1/manage/source-plugins/{identity}/export",
            get(export_plugin),
        )
        .route(
            "/api/v1/manage/source-plugins/{identity}/test",
            post(test_plugin),
        )
}

fn plugins_dir(state: &AppState) -> PathBuf {
    state.config.data_dir.join("source_plugins")
}

fn plugin_state_dir(state: &AppState, plugin_id: &str) -> PathBuf {
    state
        .config
        .data_dir
        .join("source_plugins")
        .join(plugin_id)
        .join("state")
}

fn plugin_secrets_path(state: &AppState, plugin_id: &str) -> PathBuf {
    plugins_dir(state).join(plugin_id).join("secrets.json")
}

fn load_plugin_secrets(state: &AppState, plugin_id: &str) -> HashMap<String, String> {
    let path = plugin_secrets_path(state, plugin_id);
    std::fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_plugin_secrets(
    state: &AppState,
    plugin_id: &str,
    secrets: &HashMap<String, String>,
) -> ApiResult<()> {
    let dir = plugins_dir(state).join(plugin_id);
    std::fs::create_dir_all(&dir)?;
    let path = dir.join("secrets.json");
    let data = serde_json::to_vec(secrets)?;
    std::fs::write(&path, data)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

fn plugin_id_valid(id: &str) -> bool {
    let re = Regex::new(r"^[a-z0-9][a-z0-9_-]{1,47}$").expect("valid regex");
    re.is_match(id)
}

fn validate_safe_rel_path(path: &str) -> bool {
    if path.is_empty() || path.starts_with('/') || path.contains('\\') || path.contains('\0') {
        return false;
    }
    !path
        .split('/')
        .any(|seg| seg.is_empty() || seg == "." || seg == "..")
}

/// Validate a plugin archive or standalone `.wasm` module and extract metadata.
/// Returns `ApiError::Unprocessable("python_plugin_runtime_removed")` for legacy Python-only v2 ZIPs.
pub fn inspect_plugin_package(bytes: &[u8]) -> ApiResult<(PluginManifest, String, Vec<u8>)> {
    if bytes.is_empty() {
        return Err(ApiError::unprocessable("empty_plugin_package"));
    }
    if bytes.len() > MAX_PLUGIN_ZIP_BYTES {
        return Err(ApiError::Custom {
            status: StatusCode::PAYLOAD_TOO_LARGE,
            detail: "source_plugin_zip_too_large".to_string(),
        });
    }

    // Standalone WASM module detection (`\0asm` magic)
    if bytes.starts_with(&[0x00, b'a', b's', b'm']) {
        validate_wasm_module(bytes)?;
        let digest = sha256_hex(bytes);
        let id = format!("wasm-{}", &digest[..12]);
        let manifest = PluginManifest {
            id,
            name: format!("WASM Plugin {}", &digest[..8]),
            version: "1.0.0".to_string(),
            api_version: PLUGIN_API_VERSION,
            runtime: Some("wasm".to_string()),
            entrypoint: Some("plugin.wasm".to_string()),
            capabilities: vec!["metadata".to_string(), "lyrics".to_string()],
            network: PluginNetworkSpec::default(),
            request_pacing: false,
            settings: Vec::new(),
            description: "Standalone WASM v3 plugin".to_string(),
            homepage: String::new(),
        };
        return Ok((manifest, "wasm".to_string(), bytes.to_vec()));
    }

    let cursor = Cursor::new(bytes);
    let mut archive =
        ZipArchive::new(cursor).map_err(|_| ApiError::unprocessable("invalid_plugin_archive"))?;

    let mut has_py = false;
    let mut has_wasm = false;
    let mut wasm_entry_name: Option<String> = None;
    let mut manifest_raw: Option<String> = None;

    for i in 0..archive.len() {
        let mut file = archive
            .by_index(i)
            .map_err(|_| ApiError::unprocessable("invalid_plugin_archive"))?;
        let name = file
            .name()
            .map_err(|_| ApiError::unprocessable("invalid_plugin_archive"))?
            .to_string();
        if !validate_safe_rel_path(&name) && !name.ends_with('/') {
            return Err(ApiError::unprocessable("unsafe_plugin_archive_path"));
        }
        if name == "manifest.json" || name.ends_with("/manifest.json") {
            let mut s = String::new();
            file.read_to_string(&mut s)
                .map_err(|_| ApiError::unprocessable("invalid_manifest_encoding"))?;
            manifest_raw = Some(s);
        } else if name.ends_with(".py") {
            has_py = true;
        } else if name.ends_with(".wasm") && wasm_entry_name.is_none() {
            has_wasm = true;
            wasm_entry_name = Some(name);
        }
    }

    let manifest_str = match manifest_raw {
        Some(s) => s,
        None => {
            if has_py && !has_wasm {
                return Err(ApiError::unprocessable("python_plugin_runtime_removed"));
            }
            return Err(ApiError::unprocessable("manifest_missing"));
        }
    };

    let mut manifest: PluginManifest = serde_json::from_str(&manifest_str)
        .map_err(|e| ApiError::unprocessable(format!("invalid_manifest_json: {e}")))?;

    if !plugin_id_valid(&manifest.id) {
        return Err(ApiError::unprocessable("invalid_plugin_id"));
    }

    let explicit_runtime = manifest.runtime.as_deref().unwrap_or("");
    let explicit_entry = manifest.entrypoint.as_deref().unwrap_or("");
    let is_wasm_entry = explicit_entry.ends_with(".wasm") || explicit_runtime == "wasm";
    let is_native_entry = matches!(explicit_runtime, "native" | "binary")
        || (!explicit_entry.is_empty()
            && !explicit_entry.ends_with(".py")
            && !explicit_entry.ends_with(".js")
            && !explicit_entry.ends_with(".ts")
            && !explicit_entry.ends_with(".wasm"));

    if manifest.api_version == 2 && !has_wasm && !is_native_entry {
        return Err(ApiError::unprocessable("python_plugin_runtime_removed"));
    }
    if matches!(explicit_runtime, "python" | "node")
        || (explicit_entry.ends_with(".py") && !has_wasm)
    {
        return Err(ApiError::unprocessable("python_plugin_runtime_removed"));
    }
    if manifest.api_version != PLUGIN_API_VERSION {
        return Err(ApiError::unprocessable("unsupported_plugin_api_version"));
    }

    // Validate `network.allow_hosts`: exact hostnames, no wildcards/schemes/paths.
    manifest.network.allow_hosts = validate_allow_hosts(&manifest.network.allow_hosts)?;

    if is_wasm_entry || has_wasm {
        let entry = if !explicit_entry.is_empty() && explicit_entry.ends_with(".wasm") {
            explicit_entry.to_string()
        } else {
            wasm_entry_name.ok_or_else(|| ApiError::unprocessable("wasm_entrypoint_missing"))?
        };
        let mut wasm_bytes = Vec::new();
        let mut f = archive
            .by_name(&entry)
            .map_err(|_| ApiError::unprocessable("wasm_entrypoint_missing"))?;
        f.read_to_end(&mut wasm_bytes)
            .map_err(|_| ApiError::unprocessable("wasm_read_failed"))?;
        validate_wasm_module(&wasm_bytes)?;
        manifest.runtime = Some("wasm".to_string());
        manifest.entrypoint = Some(entry);
        return Ok((manifest, "wasm".to_string(), wasm_bytes));
    }

    if is_native_entry {
        if !validate_safe_rel_path(explicit_entry) {
            return Err(ApiError::unprocessable("unsafe_binary_entrypoint"));
        }
        let mut bin_bytes = Vec::new();
        let mut f = archive
            .by_name(explicit_entry)
            .map_err(|_| ApiError::unprocessable("binary_entrypoint_missing"))?;
        f.read_to_end(&mut bin_bytes)
            .map_err(|_| ApiError::unprocessable("binary_read_failed"))?;
        if bin_bytes.is_empty() {
            return Err(ApiError::unprocessable("empty_binary_entrypoint"));
        }
        manifest.runtime = Some("native".to_string());
        return Ok((manifest, "native".to_string(), bin_bytes));
    }

    if has_py {
        return Err(ApiError::unprocessable("python_plugin_runtime_removed"));
    }

    Err(ApiError::unprocessable("missing_supported_entrypoint"))
}

/// Compile and verify a WASM module with `wasmi` using bounded fuel metering.
pub fn validate_wasm_module(wasm_bytes: &[u8]) -> ApiResult<Vec<String>> {
    let mut config = wasmi::Config::default();
    config.consume_fuel(true);
    let engine = wasmi::Engine::new(&config);
    let module = wasmi::Module::new(&engine, wasm_bytes)
        .map_err(|e| ApiError::unprocessable(format!("invalid_wasm_module: {e}")))?;
    Ok(module.exports().map(|e| e.name().to_string()).collect())
}

fn load_proxy_settings(state: &AppState) -> (String, Option<String>) {
    let mode = state
        .db
        .write(|conn| {
            ensure_provider_settings_row(conn)?;
            let m: String = conn.query_row(
                "SELECT proxy_mode FROM provider_settings WHERE id = 1",
                [],
                |r| r.get(0),
            )?;
            Ok(m)
        })
        .unwrap_or_else(|_| "environment".to_string());
    let proxy_url = if mode == "custom" {
        std::env::var("WILDSTRING_OUTBOUND_PROXY_URL")
            .ok()
            .filter(|s| !s.trim().is_empty())
    } else {
        None
    };
    (mode, proxy_url)
}

/// Execute an installed plugin method (`search` | `metadata` | `lyrics` | `ping`) per ABI v3.
pub async fn invoke_plugin(
    state: &AppState,
    plugin_id: &str,
    method: &str,
    value: Value,
) -> ApiResult<Value> {
    invoke_plugin_inner(state, plugin_id, method, value, None, None).await
}

/// Same as `invoke_plugin`, with optional pacing override (used by lyric scan worker)
/// and test-only host override mapping `allow_hosts` entries to a local mock server.
pub async fn invoke_plugin_with_options(
    state: &AppState,
    plugin_id: &str,
    method: &str,
    value: Value,
    pacing_override_ms: Option<u64>,
    test_host_override: Option<HashMap<String, String>>,
) -> ApiResult<Value> {
    invoke_plugin_inner(
        state,
        plugin_id,
        method,
        value,
        pacing_override_ms,
        test_host_override,
    )
    .await
}

async fn invoke_plugin_inner(
    state: &AppState,
    plugin_id: &str,
    method: &str,
    value: Value,
    pacing_override_ms: Option<u64>,
    test_host_override: Option<HashMap<String, String>>,
) -> ApiResult<Value> {
    if !matches!(method, "search" | "metadata" | "lyrics" | "ping") {
        return Err(ApiError::unprocessable("source_plugin_invalid_method"));
    }

    let (manifest_raw, cfg_raw): (String, String) = state.db.read(|conn| {
        let m: String = conn
            .query_row(
                "SELECT manifest FROM source_plugin_packages WHERE plugin_id = ?",
                params![plugin_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("plugin_not_found"))?;
        let c: String = conn
            .query_row(
                "SELECT config FROM source_plugin_settings WHERE plugin_id = ?",
                params![plugin_id],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or_else(|| "{}".to_string());
        Ok((m, c))
    })?;

    let manifest: PluginManifest = serde_json::from_str(&manifest_raw)?;
    let config = parse_json_value(Some(cfg_raw), json!({}));
    let secrets = load_plugin_secrets(state, plugin_id);
    let request = json!({
        "method": method,
        "value": value,
        "config": config,
        "secrets": secrets,
    });

    let dir = plugins_dir(state).join(plugin_id);
    match manifest.runtime.as_deref() {
        Some("wasm") => {
            let wasm_bytes = std::fs::read(dir.join("plugin.wasm"))?;
            let (proxy_mode, proxy_url) = load_proxy_settings(state);
            let mut fetch_cfg = HostFetchConfig::new(
                plugin_id,
                manifest.network.allow_hosts.clone(),
                manifest.request_pacing,
            );
            if let Some(ms) = pacing_override_ms {
                fetch_cfg.pacing_ms = ms.max(fetch_cfg.pacing_ms);
            }
            fetch_cfg.proxy_mode = proxy_mode;
            fetch_cfg.proxy_url = proxy_url;
            fetch_cfg.test_host_override = test_host_override;
            fetch_cfg.invocation_timeout = Duration::from_secs(50);
            run_wasm_invocation(wasm_bytes, request, fetch_cfg, Some(state.db.clone())).await
        }
        Some("native") | Some("binary") => {
            let bin_path = dir.join("plugin.bin");
            let state_dir = plugin_state_dir(state, plugin_id);
            run_native_invocation(&bin_path, &state_dir, &request).await
        }
        _ => Err(ApiError::unprocessable("python_plugin_runtime_removed")),
    }
}

/// Return enabled external plugins that support lyrics, ordered by priority.
pub fn list_enabled_lyric_plugins(state: &AppState) -> Vec<(String, String, bool)> {
    state
        .db
        .read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT p.plugin_id, p.manifest
                 FROM source_plugin_packages p
                 JOIN source_plugin_settings s ON s.plugin_id = p.plugin_id
                 WHERE s.enabled = 1 AND s.lyrics_enabled = 1
                 ORDER BY s.priority ASC, p.plugin_id ASC",
            )?;
            let rows =
                stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
            let mut out = Vec::new();
            for row in rows {
                let (id, raw) = row?;
                if let Ok(m) = serde_json::from_str::<PluginManifest>(&raw) {
                    if m.capabilities.iter().any(|c| c == "lyrics") {
                        out.push((id, m.name, m.request_pacing));
                    }
                }
            }
            Ok(out)
        })
        .unwrap_or_default()
}

/// Return enabled external plugins that support metadata, ordered by priority.
pub fn list_enabled_metadata_plugins(state: &AppState) -> Vec<(String, String)> {
    state
        .db
        .read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT p.plugin_id, p.manifest
                 FROM source_plugin_packages p
                 JOIN source_plugin_settings s ON s.plugin_id = p.plugin_id
                 WHERE s.enabled = 1 AND s.metadata_enabled = 1
                 ORDER BY s.priority ASC, p.plugin_id ASC",
            )?;
            let rows =
                stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
            let mut out = Vec::new();
            for row in rows {
                let (id, raw) = row?;
                if let Ok(m) = serde_json::from_str::<PluginManifest>(&raw) {
                    if m.capabilities.iter().any(|c| c == "metadata") {
                        out.push((id, m.name));
                    }
                }
            }
            Ok(out)
        })
        .unwrap_or_default()
}

async fn catalog(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let mut items = Vec::new();

    let settings_map: HashMap<String, (i64, i64, i64, i64, Value, i64)> =
        state.db.read(|conn| {
            let mut stmt = conn.prepare(
            "SELECT plugin_id, enabled, metadata_enabled, lyrics_enabled, priority, config, version
             FROM source_plugin_settings",
        )?;
            let rows = stmt.query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, i64>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, i64>(4)?,
                    parse_json_value(r.get(5)?, json!({})),
                    r.get::<_, i64>(6)?,
                ))
            })?;
            let mut map = HashMap::new();
            for row in rows {
                let (id, en, meta, lyr, prio, cfg, ver) = row?;
                map.insert(id, (en, meta, lyr, prio, cfg, ver));
            }
            Ok(map)
        })?;

    for b in builtin_plugins() {
        let (en, meta, lyr, prio, cfg, ver) =
            settings_map
                .get(b.id)
                .cloned()
                .unwrap_or((1, 1, 1, 50, json!({}), 1));
        items.push(json!({
            "id": b.id,
            "name": b.name,
            "runtime": b.runtime,
            "builtin": true,
            "available": true,
            "api_version": PLUGIN_API_VERSION,
            "capabilities": b.capabilities,
            "description": b.description,
            "enabled": en != 0,
            "metadata_enabled": meta != 0,
            "lyrics_enabled": lyr != 0,
            "priority": prio,
            "config": cfg,
            "version": ver,
        }));
    }

    let packages: Vec<(String, String, Value, f64)> = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT plugin_id, sha256, manifest, imported_at
             FROM source_plugin_packages
             ORDER BY plugin_id ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                parse_json_value(r.get(2)?, json!({})),
                r.get::<_, f64>(3)?,
            ))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;

    for (id, sha, manifest, imported_at) in packages {
        let (en, meta, lyr, prio, cfg, ver) =
            settings_map
                .get(&id)
                .cloned()
                .unwrap_or((0, 1, 1, 50, json!({}), 1));
        let secrets = load_plugin_secrets(&state, &id);
        let configured_secrets: Vec<String> = secrets.keys().cloned().collect();
        items.push(json!({
            "id": id,
            "name": manifest.get("name").cloned().unwrap_or_else(|| json!(id)),
            "runtime": manifest.get("runtime").cloned().unwrap_or_else(|| json!("wasm")),
            "builtin": false,
            "available": true,
            "api_version": manifest.get("api_version").cloned().unwrap_or_else(|| json!(PLUGIN_API_VERSION)),
            "capabilities": manifest.get("capabilities").cloned().unwrap_or_else(|| json!([])),
            "network": manifest.get("network").cloned().unwrap_or_else(|| json!({ "allow_hosts": [] })),
            "request_pacing": manifest.get("request_pacing").cloned().unwrap_or(Value::Bool(false)),
            "settings": manifest.get("settings").cloned().unwrap_or_else(|| json!([])),
            "configured_secrets": configured_secrets,
            "description": manifest.get("description").cloned().unwrap_or_else(|| json!("")),
            "sha256": sha,
            "imported_at": imported_at,
            "enabled": en != 0,
            "metadata_enabled": meta != 0,
            "lyrics_enabled": lyr != 0,
            "priority": prio,
            "config": cfg,
            "version": ver,
            "manifest": manifest,
        }));
    }

    Ok(Json(json!({
        "items": items,
        "plugins": items,
        "supported_runtimes": ["wasm", "native"],
        "api_version": PLUGIN_API_VERSION,
    })))
}

async fn import_plugin(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    body: Bytes,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;

    let raw_bytes = extract_upload_bytes(&headers, &body)?;
    let (manifest, runtime, entry_bytes) = inspect_plugin_package(&raw_bytes)?;
    let digest = sha256_hex(&raw_bytes);

    let dir = plugins_dir(&state).join(&manifest.id);
    std::fs::create_dir_all(&dir)?;
    std::fs::write(dir.join("package.bin"), &raw_bytes)?;

    if runtime == "wasm" {
        std::fs::write(dir.join("plugin.wasm"), &entry_bytes)?;
    } else if runtime == "native" {
        let bin_path = dir.join("plugin.bin");
        std::fs::write(&bin_path, &entry_bytes)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut perms = std::fs::metadata(&bin_path)?.permissions();
            perms.set_mode(0o755);
            std::fs::set_permissions(&bin_path, perms)?;
        }
    }

    let manifest_json = serde_json::to_string(&manifest)?;
    let now = now_unix();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO source_plugin_packages(plugin_id, sha256, manifest, imported_at)
             VALUES(?, ?, ?, ?)
             ON CONFLICT(plugin_id) DO UPDATE SET
               sha256 = excluded.sha256,
               manifest = excluded.manifest,
               imported_at = excluded.imported_at",
            params![manifest.id, digest, manifest_json, now],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO source_plugin_settings(plugin_id, enabled, metadata_enabled, lyrics_enabled, priority, config, version)
             VALUES(?, 0, 1, 1, 50, '{}', 1)",
            params![manifest.id],
        )?;
        Ok(())
    })?;

    Ok(Json(json!({
        "ok": true,
        "plugin": manifest,
        "runtime": runtime,
        "sha256": digest,
    })))
}

fn extract_upload_bytes(headers: &HeaderMap, body: &Bytes) -> ApiResult<Vec<u8>> {
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if !ct.to_ascii_lowercase().starts_with("multipart/form-data") {
        return Ok(body.to_vec());
    }
    let boundary = ct
        .split(';')
        .find_map(|part| {
            let trimmed = part.trim();
            trimmed
                .strip_prefix("boundary=")
                .map(|b| b.trim_matches('"'))
        })
        .ok_or_else(|| ApiError::bad_request("missing_multipart_boundary"))?;
    let delim = format!("--{boundary}").into_bytes();
    let mut parts = split_bytes(body, &delim);
    if parts.len() < 2 {
        return Err(ApiError::unprocessable("invalid_multipart_body"));
    }
    parts.remove(0);
    for part in parts {
        if part.starts_with(b"--") {
            continue;
        }
        if let Some(pos) = find_double_crlf(part) {
            let data = &part[pos + 4..];
            let trimmed = data.strip_suffix(b"\r\n").unwrap_or(data);
            if !trimmed.is_empty() {
                return Ok(trimmed.to_vec());
            }
        }
    }
    Err(ApiError::unprocessable("empty_plugin_package"))
}

fn split_bytes<'a>(haystack: &'a [u8], needle: &[u8]) -> Vec<&'a [u8]> {
    let mut out = Vec::new();
    let mut start = 0;
    while let Some(pos) = haystack[start..]
        .windows(needle.len())
        .position(|w| w == needle)
    {
        out.push(&haystack[start..start + pos]);
        start += pos + needle.len();
    }
    out.push(&haystack[start..]);
    out
}

fn find_double_crlf(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

async fn save_settings(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    Json(body): Json<PluginSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if !plugin_id_valid(&identity) {
        return Err(ApiError::unprocessable("invalid_plugin_id"));
    }

    // Separate secret keys defined in manifest so secrets are never written into DB config JSON.
    let secret_keys: Vec<String> = state
        .db
        .read(|conn| {
            let raw: Option<String> = conn
                .query_row(
                    "SELECT manifest FROM source_plugin_packages WHERE plugin_id = ?",
                    params![identity],
                    |r| r.get(0),
                )
                .optional()?;
            Ok(raw
                .and_then(|s| serde_json::from_str::<PluginManifest>(&s).ok())
                .map(|m| {
                    m.settings
                        .into_iter()
                        .filter(|f| f.kind == "secret")
                        .map(|f| f.key)
                        .collect()
                })
                .unwrap_or_default())
        })
        .unwrap_or_default();

    let mut clean_config = body.config;
    if !secret_keys.is_empty() || body.clear_secrets.is_some() {
        let mut secrets = load_plugin_secrets(&state, &identity);
        if let Some(ref clears) = body.clear_secrets {
            for k in clears {
                secrets.remove(k);
            }
        }
        if let Some(Value::Object(ref mut map)) = clean_config {
            for k in &secret_keys {
                if let Some(v) = map.remove(k) {
                    if let Some(s) = v.as_str() {
                        if !s.is_empty() {
                            secrets.insert(k.clone(), s.to_string());
                        }
                    }
                }
            }
        }
        save_plugin_secrets(&state, &identity, &secrets)?;
    }

    state.db.write(|conn| {
        conn.execute(
            "INSERT OR IGNORE INTO source_plugin_settings(plugin_id, enabled, metadata_enabled, lyrics_enabled, priority, config, version)
             VALUES(?, 1, 1, 1, 50, '{}', 1)",
            params![identity],
        )?;
        let (cur_en, cur_meta, cur_lyr, cur_prio, cur_cfg, cur_ver): (i64, i64, i64, i64, String, i64) =
            conn.query_row(
                "SELECT enabled, metadata_enabled, lyrics_enabled, priority, config, version
                 FROM source_plugin_settings WHERE plugin_id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
            )?;
        if let Some(expected) = body.version {
            if expected != cur_ver {
                return Err(ApiError::conflict("source_plugin_version_conflict"));
            }
        }
        let next_en = body.enabled.map(i64::from).unwrap_or(cur_en);
        let next_meta = body.metadata_enabled.map(i64::from).unwrap_or(cur_meta);
        let next_lyr = body.lyrics_enabled.map(i64::from).unwrap_or(cur_lyr);
        let next_prio = body.priority.unwrap_or(cur_prio).clamp(0, 100);
        let next_cfg = clean_config
            .map(|v| serde_json::to_string(&v).unwrap_or_else(|_| "{}".to_string()))
            .unwrap_or(cur_cfg);
        conn.execute(
            "UPDATE source_plugin_settings
             SET enabled = ?, metadata_enabled = ?, lyrics_enabled = ?, priority = ?, config = ?, version = version + 1
             WHERE plugin_id = ?",
            params![next_en, next_meta, next_lyr, next_prio, next_cfg, identity],
        )?;
        Ok(Json(json!({
            "id": identity,
            "enabled": next_en != 0,
            "metadata_enabled": next_meta != 0,
            "lyrics_enabled": next_lyr != 0,
            "priority": next_prio,
            "config": serde_json::from_str::<Value>(&next_cfg).unwrap_or_else(|_| json!({})),
            "version": cur_ver + 1,
        })))
    })
}

async fn uninstall_plugin(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    Query(query): Query<UninstallQuery>,
) -> ApiResult<Response> {
    user.require_owner()?;
    if builtin_plugins().iter().any(|b| b.id == identity) {
        return Err(ApiError::unprocessable("cannot_uninstall_builtin_plugin"));
    }
    let deleted = state.db.write(|conn| {
        if let Some(expected) = query.version {
            let row: Option<(i64, i64)> = conn
                .query_row(
                    "SELECT enabled, version FROM source_plugin_settings WHERE plugin_id = ?",
                    params![identity],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            match row {
                Some((_, v)) if v != expected => {
                    return Err(ApiError::conflict("source_plugin_version_conflict"));
                }
                Some((en, _)) if en != 0 => {
                    return Err(ApiError::conflict("source_plugin_disable_first"));
                }
                _ => {}
            }
        }
        let c = conn.execute(
            "DELETE FROM source_plugin_packages WHERE plugin_id = ?",
            params![identity],
        )?;
        conn.execute(
            "DELETE FROM source_plugin_settings WHERE plugin_id = ?",
            params![identity],
        )?;
        Ok(c)
    })?;
    if deleted == 0 {
        return Err(ApiError::not_found("plugin_not_found"));
    }
    let dir = plugins_dir(&state).join(&identity);
    if dir.exists() {
        let _ = std::fs::remove_dir_all(&dir);
    }
    Ok(StatusCode::NO_CONTENT.into_response())
}

async fn export_plugin(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
) -> ApiResult<Response> {
    user.require_owner()?;
    let pkg = plugins_dir(&state).join(&identity).join("package.bin");
    if !pkg.is_file() {
        return Err(ApiError::not_found("plugin_package_not_found"));
    }
    let bytes = std::fs::read(&pkg)?;
    let cd = format!("attachment; filename=\"{identity}.zip\"");
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "application/zip".to_string()),
            (header::CONTENT_DISPOSITION, cd),
            (header::CACHE_CONTROL, "no-store".to_string()),
        ],
        bytes,
    )
        .into_response())
}

async fn test_plugin(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    body: Option<Json<PluginTestBody>>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;

    if let Some(b) = builtin_plugins().iter().find(|p| p.id == identity) {
        return Ok(Json(json!({
            "ok": true,
            "plugin_id": b.id,
            "runtime": "native",
            "capabilities": b.capabilities,
        })));
    }

    let (method, value) = match body {
        Some(Json(b)) => {
            let m = b.method.or(b.action).unwrap_or_else(|| "ping".to_string());
            let v = b.value.or(b.payload).unwrap_or(Value::Null);
            (m, v)
        }
        None => ("ping".to_string(), Value::Null),
    };

    let result = invoke_plugin(&state, &identity, &method, value).await?;
    let count = result.as_array().map(|a| a.len().min(3));
    Ok(Json(json!({
        "ok": if method == "ping" { result.as_str() == Some("pong") } else { true },
        "plugin_id": identity,
        "method": method,
        "result": result,
        "count": count,
    })))
}
