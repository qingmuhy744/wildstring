pub mod avatars;
pub mod catalog_gaps;
pub mod common;
pub mod diagnostics;
pub mod lyric_scans;
pub mod plugin_host;
pub mod plugins;
pub mod provider_client;
pub mod providers;
pub mod remote_storage;
pub mod server_settings;
pub mod site_access;

use std::time::Duration;

use axum::Router;
use ws_core::AppState;

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(providers::router())
        .merge(lyric_scans::router())
        .merge(plugins::router())
        .merge(remote_storage::router())
        .merge(catalog_gaps::router())
        .merge(diagnostics::router())
        .merge(server_settings::router())
        .merge(site_access::router())
        .merge(avatars::router())
}

/// Start background workers owned by `ws-providers`:
/// - External metadata provider queue worker + Last.fm scrobble outbox worker
/// - Lyric scan batch queue worker
///
/// All tasks register with `state.tasks` and stop cleanly on `state.shutdown`.
pub fn spawn_background(state: AppState) {
    // Re-queue any items left in `running` state from an unclean shutdown.
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE lyric_scan_items SET status = 'queued' WHERE status = 'running'",
            [],
        )?;
        conn.execute(
            "UPDATE provider_jobs SET status = 'queued' WHERE status = 'running'",
            [],
        )?;
        conn.execute(
            "UPDATE lastfm_outbox SET status = 'queued' WHERE status = 'sending'",
            [],
        )?;
        Ok(())
    });

    let prov_state = state.clone();
    ws_core::spawn_periodic(
        &state,
        "providers.queue_worker",
        Duration::from_secs(1),
        move || {
            let st = prov_state.clone();
            async move {
                let enabled = providers::read_settings_value(&st)
                    .ok()
                    .and_then(|v| v["enabled"].as_bool())
                    .unwrap_or(false);
                if enabled {
                    for _ in 0..4 {
                        if !providers::process_next_provider_job(&st).await {
                            break;
                        }
                    }
                }
                for _ in 0..4 {
                    if !providers::process_next_lastfm_outbox(&st).await {
                        break;
                    }
                }
                Ok::<(), std::convert::Infallible>(())
            }
        },
    );

    let lyric_state = state.clone();
    ws_core::spawn_periodic(
        &state,
        "providers.lyric_scan_worker",
        Duration::from_secs(1),
        move || {
            let st = lyric_state.clone();
            async move {
                for _ in 0..2 {
                    if !lyric_scans::process_next_lyric_scan_item(&st).await {
                        break;
                    }
                }
                Ok::<(), std::convert::Infallible>(())
            }
        },
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    use rusqlite::params;
    use serde_json::{json, Value};
    use std::io::{Cursor, Write};
    use ws_core::{auth, Config, Db};
    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    fn test_state() -> (tempfile::TempDir, AppState, String) {
        let dir = tempfile::tempdir().unwrap();
        let music = dir.path().join("music");
        std::fs::create_dir_all(&music).unwrap();
        let cfg = Config::for_test(dir.path(), &music);
        cfg.ensure_dirs().unwrap();
        let db = Db::open(cfg.db_path()).unwrap();
        let state = AppState::new(cfg, db);

        let token = "test-owner-session-token-0123456789";
        let token_hash = common::sha256_hex(token.as_bytes());
        let now = common::now_unix();
        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO users(id, username, password_hash, enabled, version, profile, display_name, email, language)
                     VALUES('owner-1', 'testowner', NULL, 1, 1, 'owner', 'Admin', '', 'zh')",
                    [],
                )?;
                conn.execute(
                    "INSERT INTO sessions(token_hash, expires_at, user_id, transport)
                     VALUES(?, ?, 'owner-1', 'https')",
                    params![token_hash, (now as i64) + 3600],
                )?;
                Ok(())
            })
            .unwrap();

        (dir, state, token.to_string())
    }

    async fn spawn_test_server(state: AppState) -> String {
        let app = router().with_state(state);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        format!("http://{addr}")
    }

    fn auth_cookie(token: &str) -> String {
        format!("{}={}", auth::COOKIE, token)
    }

    fn make_zip(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut buf = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut buf);
            let opts = SimpleFileOptions::default();
            for (name, data) in files {
                zw.start_file(*name, opts).unwrap();
                zw.write_all(data).unwrap();
            }
            zw.finish().unwrap();
        }
        buf.into_inner()
    }

    // Minimal valid WASM module: `(module (func (export "ws_ping") (result i32) i32.const 0))`
    const MINIMAL_WASM_PING: &[u8] = &[
        0x00, 0x61, 0x73, 0x6d, // magic \0asm
        0x01, 0x00, 0x00, 0x00, // version 1
        0x01, 0x05, 0x01, 0x60, 0x00, 0x01, 0x7f, // type section: () -> i32
        0x03, 0x02, 0x01, 0x00, // function section: func 0 has type 0
        0x07, 0x0b, 0x01, 0x07, b'w', b's', b'_', b'p', b'i', b'n', b'g', 0x00,
        0x00, // export ws_ping
        0x0a, 0x06, 0x01, 0x04, 0x00, 0x41, 0x00, 0x0b, // code section: i32.const 0; end
    ];

    #[test]
    fn plugin_rejects_legacy_python_v2_zip() {
        let manifest = json!({
            "id": "legacy-py",
            "name": "Legacy Python Plugin",
            "version": "1.0.0",
            "api_version": 2,
            "entrypoint": "plugin.py"
        });
        let zip = make_zip(&[
            ("manifest.json", manifest.to_string().as_bytes()),
            ("plugin.py", b"def search(): return []\n"),
        ]);
        let err = plugins::inspect_plugin_package(&zip).unwrap_err();
        assert_eq!(err.status(), axum::http::StatusCode::UNPROCESSABLE_ENTITY);
        assert_eq!(err.detail(), "python_plugin_runtime_removed");
    }

    #[test]
    fn plugin_rejects_wildcard_allow_hosts() {
        let manifest = json!({
            "id": "bad-host",
            "name": "Bad Host",
            "version": "3.0.0",
            "api_version": 3,
            "runtime": "wasm",
            "entrypoint": "plugin.wasm",
            "network": { "allow_hosts": ["*.example.com"] }
        });
        let zip = make_zip(&[
            ("manifest.json", manifest.to_string().as_bytes()),
            ("plugin.wasm", MINIMAL_WASM_PING),
        ]);
        let err = plugins::inspect_plugin_package(&zip).unwrap_err();
        assert_eq!(err.status(), axum::http::StatusCode::UNPROCESSABLE_ENTITY);
        assert_eq!(err.detail(), "invalid_allow_host");
    }

    #[test]
    fn plugin_accepts_wasm_v3_manifest() {
        let manifest = json!({
            "id": "demo-wasm",
            "name": "Demo WASM",
            "version": "3.0.0",
            "api_version": 3,
            "runtime": "wasm",
            "entrypoint": "plugin.wasm",
            "capabilities": ["lyrics"],
            "network": { "allow_hosts": ["music.163.com"] },
            "request_pacing": true
        });
        let zip = make_zip(&[
            ("manifest.json", manifest.to_string().as_bytes()),
            ("plugin.wasm", MINIMAL_WASM_PING),
        ]);
        let (parsed, runtime, wasm_bytes) = plugins::inspect_plugin_package(&zip).unwrap();
        assert_eq!(parsed.id, "demo-wasm");
        assert_eq!(runtime, "wasm");
        assert_eq!(parsed.network.allow_hosts, vec!["music.163.com"]);
        assert!(parsed.request_pacing);
        let exports = plugins::validate_wasm_module(&wasm_bytes).unwrap();
        assert!(exports.contains(&"ws_ping".to_string()));
    }

    #[tokio::test]
    async fn providers_settings_and_sources_roundtrip() {
        let (_dir, state, token) = test_state();
        let base = spawn_test_server(state).await;
        let client = reqwest::Client::new();

        let res = client
            .get(format!("{base}/api/v1/manage/providers"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap();
        assert_eq!(res.status(), 200);
        let body: Value = res.json().await.unwrap();
        assert_eq!(body["enabled"], false);
        assert_eq!(body["version"], 1);

        let upd = client
            .put(format!("{base}/api/v1/manage/providers"))
            .header("cookie", auth_cookie(&token))
            .json(&json!({ "enabled": true, "acoustid": true, "version": 1 }))
            .send()
            .await
            .unwrap();
        assert_eq!(upd.status(), 200);
        let updated: Value = upd.json().await.unwrap();
        assert_eq!(updated["enabled"], true);
        assert_eq!(updated["acoustid"], true);
        assert_eq!(updated["version"], 2);

        let srcs: Value = client
            .get(format!("{base}/api/v1/manage/providers/sources"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert!(srcs["sources"].as_array().unwrap().len() >= 4);
    }

    #[tokio::test]
    async fn lyric_scan_settings_and_lock_roundtrip() {
        let (_dir, state, token) = test_state();
        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO libraries(id, root) VALUES('lib-1', '/tmp/lib1')",
                    [],
                )?;
                conn.execute(
                    "INSERT INTO scan_runs(id, library_id, status, started_at, counts) VALUES('run-1', 'lib-1', 'completed', '2026-01-01T00:00:00Z', '{}')",
                    [],
                )?;
                conn.execute(
                    "INSERT INTO tracks(id, library_id, path, title, title_source, artists, album, album_artists, duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run, search_text)
                     VALUES('trk-1', 'lib-1', 'a.flac', 'Song A', 'tag', '[\"Artist A\"]', 'Album A', '[]', 180000, 'flac', 0, 1000, 0, 'available', 'run-1', 'song a artist a')",
                    [],
                )?;
                Ok(())
            })
            .unwrap();

        let base = spawn_test_server(state).await;
        let client = reqwest::Client::new();

        let upd: Value = client
            .put(format!("{base}/api/v1/manage/lyric-scan-settings"))
            .header("cookie", auth_cookie(&token))
            .json(&json!({ "default_profile": "high", "high_seconds": 3, "version": 1 }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(upd["default_profile"], "high");
        assert_eq!(upd["high_seconds"], 3);
        assert_eq!(upd["version"], 2);

        let lock: Value = client
            .put(format!("{base}/api/v1/manage/tracks/trk-1/lyric-lock"))
            .header("cookie", auth_cookie(&token))
            .json(&json!({ "locked": true }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(lock["locked"], true);

        let read_lock: Value = client
            .get(format!("{base}/api/v1/manage/tracks/trk-1/lyric-lock"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(read_lock["locked"], true);
    }

    #[tokio::test]
    async fn plugin_import_rejects_python_v2_and_accepts_wasm_v3() {
        let (_dir, state, token) = test_state();
        let base = spawn_test_server(state).await;
        let client = reqwest::Client::new();

        let legacy_zip = make_zip(&[
            (
                "manifest.json",
                json!({
                    "id": "old-py",
                    "name": "Old Py",
                    "version": "1.0.0",
                    "api_version": 2,
                    "entrypoint": "main.py"
                })
                .to_string()
                .as_bytes(),
            ),
            ("main.py", b"print('hi')"),
        ]);
        let res = client
            .post(format!("{base}/api/v1/manage/source-plugins/import"))
            .header("cookie", auth_cookie(&token))
            .body(legacy_zip)
            .send()
            .await
            .unwrap();
        assert_eq!(res.status(), 422);
        let err_body: Value = res.json().await.unwrap();
        assert_eq!(err_body["detail"], "python_plugin_runtime_removed");

        let wasm_zip = make_zip(&[
            (
                "manifest.json",
                json!({
                    "id": "good-wasm",
                    "name": "Good WASM",
                    "version": "3.0.0",
                    "api_version": 3,
                    "runtime": "wasm",
                    "entrypoint": "plugin.wasm",
                    "capabilities": ["lyrics"],
                    "network": { "allow_hosts": ["music.163.com"] }
                })
                .to_string()
                .as_bytes(),
            ),
            ("plugin.wasm", MINIMAL_WASM_PING),
        ]);
        let ok_res = client
            .post(format!("{base}/api/v1/manage/source-plugins/import"))
            .header("cookie", auth_cookie(&token))
            .body(wasm_zip)
            .send()
            .await
            .unwrap();
        assert_eq!(ok_res.status(), 200);
        let body: Value = ok_res.json().await.unwrap();
        assert_eq!(body["plugin"]["id"], "good-wasm");
        assert_eq!(body["runtime"], "wasm");
    }

    #[tokio::test]
    async fn diagnostics_and_server_settings_endpoints() {
        let (_dir, state, token) = test_state();
        state.record_diagnostic(
            json!({ "id": "evt-1", "trace_id": "tr-1", "level": "info", "kind": "test" }),
        );
        let base = spawn_test_server(state).await;
        let client = reqwest::Client::new();

        let status: Value = client
            .get(format!("{base}/api/v1/manage/diagnostics/status"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(status["runtime"], "rust");
        assert_eq!(status["ok"], true);

        let trace: Value = client
            .get(format!("{base}/api/v1/manage/diagnostics/traces/tr-1"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(trace["events"].as_array().unwrap().len(), 1);

        let pub_srv: Value = client
            .get(format!("{base}/api/v1/server"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(pub_srv["name"], "撒野");

        let patch_srv: Value = client
            .patch(format!("{base}/api/v1/manage/server"))
            .header("cookie", auth_cookie(&token))
            .json(&json!({ "name": "WildString Rust" }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(patch_srv["name"], "WildString Rust");
        assert_eq!(patch_srv["sources"]["name"], "database");

        let access: Value = client
            .get(format!("{base}/api/v1/manage/access"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(access["enabled"], false);
    }
}
