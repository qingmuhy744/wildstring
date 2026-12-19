pub mod avatars;
pub mod catalog_gaps;
pub mod common;
pub mod diagnostics;
pub mod lyric_scans;
pub mod plugins;
pub mod providers;
pub mod remote_storage;
pub mod server_settings;
pub mod site_access;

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

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Write};
    use rusqlite::params;
    use serde_json::{json, Value};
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

        // Seed an owner user + active session token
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
        0x07, 0x0b, 0x01, 0x07, b'w', b's', b'_', b'p', b'i', b'n', b'g', 0x00, 0x00, // export ws_ping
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
    fn plugin_accepts_and_probes_wasm_v3() {
        let manifest = json!({
            "id": "demo-wasm",
            "name": "Demo WASM",
            "version": "1.0.0",
            "api_version": 3,
            "runtime": "wasm",
            "entrypoint": "plugin.wasm",
            "capabilities": ["lyrics"]
        });
        let zip = make_zip(&[
            ("manifest.json", manifest.to_string().as_bytes()),
            ("plugin.wasm", MINIMAL_WASM_PING),
        ]);
        let (parsed, runtime, wasm_bytes) = plugins::inspect_plugin_package(&zip).unwrap();
        assert_eq!(parsed.id, "demo-wasm");
        assert_eq!(runtime, "wasm");
        let probe = plugins::run_wasm_probe(&wasm_bytes).unwrap();
        assert_eq!(probe["probe"]["called"], "ws_ping");
        assert_eq!(probe["probe"]["ok"], true);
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
        // Seed library + track for lyric lock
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
                    "version": "1.0.0",
                    "api_version": 3,
                    "runtime": "wasm",
                    "entrypoint": "plugin.wasm",
                    "capabilities": ["lyrics"]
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

        let test_res: Value = client
            .post(format!("{base}/api/v1/manage/source-plugins/good-wasm/test"))
            .header("cookie", auth_cookie(&token))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(test_res["ok"], true);
        assert_eq!(test_res["result"]["probe"]["called"], "ws_ping");
    }

    #[tokio::test]
    async fn diagnostics_and_server_settings_endpoints() {
        let (_dir, state, token) = test_state();
        state.record_diagnostic(json!({ "id": "evt-1", "trace_id": "tr-1", "level": "info", "kind": "test" }));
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
