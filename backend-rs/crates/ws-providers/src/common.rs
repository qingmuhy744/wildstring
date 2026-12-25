use std::time::{SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

pub fn now_unix() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

pub fn now_iso() -> String {
    chrono::Utc::now().to_rfc3339()
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

pub fn normalize_text(s: &str) -> String {
    s.trim()
        .to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric() || c.is_whitespace())
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

pub fn parse_json_value(raw: Option<String>, fallback: Value) -> Value {
    raw.and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .unwrap_or(fallback)
}

pub fn parse_string_list(raw: Option<String>) -> Vec<String> {
    raw.and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
        .unwrap_or_default()
}

pub fn ensure_provider_settings_row(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute("INSERT OR IGNORE INTO provider_settings(id) VALUES(1)", [])?;
    Ok(())
}

pub fn ensure_lyric_scan_settings_row(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute(
        "INSERT OR IGNORE INTO lyric_scan_settings(id) VALUES(1)",
        [],
    )?;
    Ok(())
}

pub fn ensure_server_settings_row(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute(
        "INSERT OR IGNORE INTO server_settings(id, instance_id) VALUES(1, ?)",
        params![uuid::Uuid::new_v4().to_string()],
    )?;
    Ok(())
}

pub fn ensure_site_access_row(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute(
        "INSERT OR IGNORE INTO site_access(id, enabled, hosts, version) VALUES(1, 0, '[]', 1)",
        [],
    )?;
    Ok(())
}

pub fn ensure_kv_table(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS ws_runtime_kv (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL,
            updated_at REAL NOT NULL
        );",
    )
}

pub fn read_kv_json(conn: &Connection, key: &str, default: Value) -> Value {
    let _ = ensure_kv_table(conn);
    conn.query_row(
        "SELECT value FROM ws_runtime_kv WHERE key = ?",
        params![key],
        |r| r.get::<_, String>(0),
    )
    .optional()
    .ok()
    .flatten()
    .and_then(|s| serde_json::from_str(&s).ok())
    .unwrap_or(default)
}

pub fn write_kv_json(conn: &Connection, key: &str, value: &Value) -> rusqlite::Result<()> {
    ensure_kv_table(conn)?;
    conn.execute(
        "INSERT INTO ws_runtime_kv(key, value, updated_at) VALUES(?, ?, ?)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
        params![
            key,
            serde_json::to_string(value).unwrap_or_else(|_| "{}".to_string()),
            now_unix()
        ],
    )?;
    Ok(())
}

pub fn mask_secret(s: &str) -> String {
    if s.is_empty() {
        String::new()
    } else if s.len() <= 4 {
        "****".to_string()
    } else {
        format!("****{}", &s[s.len() - 4..])
    }
}

pub fn json_ok() -> Value {
    json!({ "ok": true })
}
