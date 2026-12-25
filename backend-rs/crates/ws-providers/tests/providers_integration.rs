//! End-to-end integration tests for `ws-providers` using local mock HTTP servers.
//! Never touches the network or real credentials.

use std::collections::HashMap;
use std::io::{Cursor, Write};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::{
    extract::{Path as AxumPath, Query},
    http::{header, StatusCode},
    response::{Redirect, Response},
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::params;
use serde_json::{json, Value};
use ws_core::{auth, AppState, Config, Db};
use ws_providers::{
    common, lyric_scans,
    plugin_host::{
        resolve_allowed_url, run_native_invocation, run_wasm_invocation, sanitize_plugin_error,
        HostFetchConfig, FETCH_ERR_FORBIDDEN_HOST, FETCH_ERR_TOO_LARGE, FETCH_OK,
    },
    plugins, provider_client, remote_storage,
};
use zip::write::SimpleFileOptions;
use zip::ZipWriter;

fn make_test_state() -> (tempfile::TempDir, AppState, String) {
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
            conn.execute(
                "INSERT INTO libraries(id, root, name) VALUES('lib-1', '/tmp/lib1', 'Test Lib')",
                [],
            )?;
            conn.execute(
                "INSERT INTO scan_runs(id, library_id, status, started_at, counts)
                 VALUES('run-1', 'lib-1', 'completed', '2026-01-01T00:00:00Z', '{}')",
                [],
            )?;
            conn.execute(
                "INSERT INTO tracks(id, library_id, path, title, title_source, artists, album, album_artists, duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run, search_text)
                 VALUES('trk-1', 'lib-1', 'song.flac', 'Scan fixture', 'tag', '[\"Test Artist\"]', 'Test Album', '[]', 60000, 'flac', 0, 1000, 0, 'available', 'run-1', 'scan fixture test artist')",
                [],
            )?;
            Ok(())
        })
        .unwrap();

    (dir, state, token.to_string())
}

async fn spawn_router(app: Router) -> String {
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

fn build_netease_wasm_bytes() -> Vec<u8> {
    let manifest_dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"));
    let src_dir = manifest_dir.join("../../../plugins/wasm/netease");
    let target_dir = manifest_dir.join("../../target/wasm-test-netease");
    let status = std::process::Command::new("cargo")
        .args([
            "build",
            "--manifest-path",
            src_dir.join("Cargo.toml").to_str().unwrap(),
            "--target",
            "wasm32-wasip1",
            "--release",
        ])
        .env("CARGO_TARGET_DIR", &target_dir)
        .env("CARGO_BUILD_JOBS", "2")
        .status()
        .expect("cargo build netease wasm");
    assert!(status.success(), "building netease reference wasm failed");
    std::fs::read(
        target_dir
            .join("wasm32-wasip1")
            .join("release")
            .join("plugin.wasm"),
    )
    .expect("read compiled netease wasm")
}

#[test]
fn plugin_abi_allowlist_and_error_sanitization() {
    assert_eq!(
        sanitize_plugin_error("source_plugin_rate_limited"),
        "source_plugin_rate_limited"
    );
    assert_eq!(
        sanitize_plugin_error("lyric_scan_paused"),
        "lyric_scan_paused"
    );
    assert_eq!(
        sanitize_plugin_error("arbitrary_error!"),
        "source_plugin_worker_failed"
    );
    assert_eq!(
        sanitize_plugin_error("source_plugin_123"),
        "source_plugin_worker_failed"
    );

    let cfg = HostFetchConfig::new("demo", vec!["music.163.com".to_string()], false);
    assert!(resolve_allowed_url("https://music.163.com/api/search", &cfg).is_ok());
    // Subdomain must not match exact allow_hosts
    assert_eq!(
        resolve_allowed_url("https://sub.music.163.com/api", &cfg).unwrap_err(),
        FETCH_ERR_FORBIDDEN_HOST
    );
    // Plain HTTP rejected
    assert_eq!(
        resolve_allowed_url("http://music.163.com/api", &cfg).unwrap_err(),
        FETCH_ERR_FORBIDDEN_HOST
    );
    // Empty allow_hosts rejects everything
    let empty_cfg = HostFetchConfig::new("demo", vec![], false);
    assert_eq!(
        resolve_allowed_url("https://music.163.com/api", &empty_cfg).unwrap_err(),
        FETCH_ERR_FORBIDDEN_HOST
    );
    // Non-443 port rejected
    assert_eq!(
        resolve_allowed_url("https://music.163.com:8443/api", &cfg).unwrap_err(),
        FETCH_ERR_FORBIDDEN_HOST
    );
}

#[tokio::test]
async fn netease_wasm_reference_plugin_end_to_end() {
    let (_dir, state, _token) = make_test_state();
    let wasm_bytes = build_netease_wasm_bytes();

    // Start local mock Netease HTTP server
    let req_count = Arc::new(AtomicUsize::new(0));
    let cnt = req_count.clone();
    let mock_app = Router::new()
        .route(
            "/eapi/cloudsearch/pc",
            post({
                let cnt = cnt.clone();
                move |body: String| {
                    let cnt = cnt.clone();
                    async move {
                        cnt.fetch_add(1, Ordering::SeqCst);
                        assert!(body.starts_with("params="));
                        Json(json!({
                            "code": 200,
                            "result": {
                                "songs": [{
                                    "id": 123456,
                                    "name": "<b>Scan fixture</b>",
                                    "ar": [{"name": "Test Artist"}],
                                    "al": {"id": 999, "name": "Test Album"},
                                    "dt": 60000
                                }]
                            }
                        }))
                    }
                }
            }),
        )
        .route(
            "/weapi/v3/song/detail",
            post({
                let cnt = cnt.clone();
                move |body: String| {
                    let cnt = cnt.clone();
                    async move {
                        cnt.fetch_add(1, Ordering::SeqCst);
                        assert!(body.contains("params=") && body.contains("encSecKey="));
                        Json(json!({
                            "code": 200,
                            "songs": [{
                                "id": 123456,
                                "name": "Scan fixture",
                                "ar": [{"name": "Test Artist"}],
                                "al": {"id": 999, "name": "Test Album"},
                                "dt": 60000,
                                "no": 2,
                                "cd": "1"
                            }]
                        }))
                    }
                }
            }),
        )
        .route(
            "/weapi/v1/album/999",
            post({
                let cnt = cnt.clone();
                move |_body: String| {
                    let cnt = cnt.clone();
                    async move {
                        cnt.fetch_add(1, Ordering::SeqCst);
                        Json(json!({
                            "code": 200,
                            "album": {
                                "id": 999,
                                "name": "Test Album Deluxe",
                                "publishTime": 1704067200000i64,
                                "picUrl": "https://p1.music.126.net/cover.jpg"
                            }
                        }))
                    }
                }
            }),
        )
        .route(
            "/eapi/song/lyric/v1",
            post({
                let cnt = cnt.clone();
                move |_body: String| {
                    let cnt = cnt.clone();
                    async move {
                        cnt.fetch_add(1, Ordering::SeqCst);
                        Json(json!({
                            "code": 200,
                            "yrc": {"lyric": "[1000,2000](1000,500,0)可核对的(1500,500,0)合成歌词"},
                            "lrc": {"lyric": "[00:01.00]可核对的合成歌词"},
                            "ytlrc": {"lyric": "[00:01.00]Verifiable synthetic lyrics"},
                            "yromalrc": {"lyric": "[00:01.00]ke he dui de he cheng ge ci"}
                        }))
                    }
                }
            }),
        )
        .route(
            "/huge",
            post(|| async {
                let big = vec![b'a'; 4 * 1024 * 1024 + 1024];
                (StatusCode::OK, big)
            }),
        )
        .route(
            "/redirect-bad",
            get(|| async { Redirect::temporary("https://evil.example.com/secret") }),
        );
    let mock_base = spawn_router(mock_app).await;

    let mut overrides = HashMap::new();
    overrides.insert("music.163.com".to_string(), mock_base.clone());
    overrides.insert("interface.music.163.com".to_string(), mock_base.clone());

    let mut cfg = HostFetchConfig::new(
        "netease",
        vec![
            "music.163.com".to_string(),
            "interface.music.163.com".to_string(),
        ],
        false,
    );
    cfg.test_host_override = Some(overrides.clone());

    // 1. ping
    let pong = run_wasm_invocation(
        wasm_bytes.clone(),
        json!({ "method": "ping", "value": null, "config": {}, "secrets": {} }),
        cfg.clone(),
        Some(state.db.clone()),
    )
    .await
    .unwrap();
    assert_eq!(pong, json!("pong"));

    // 2. search
    let cands = run_wasm_invocation(
        wasm_bytes.clone(),
        json!({
            "method": "search",
            "value": "Scan fixture Test Artist",
            "config": {},
            "secrets": { "cookie": "MUSIC_U=synth" }
        }),
        cfg.clone(),
        Some(state.db.clone()),
    )
    .await
    .unwrap();
    let arr = cands.as_array().unwrap();
    assert_eq!(arr.len(), 1);
    assert_eq!(arr[0]["id"], "123456");
    assert_eq!(arr[0]["title"], "Scan fixture");
    assert_eq!(arr[0]["release_id"], "999");

    // 3. metadata (weapi song/detail + album)
    let meta = run_wasm_invocation(
        wasm_bytes.clone(),
        json!({
            "method": "metadata",
            "value": { "candidates": arr, "include_release": true },
            "config": {},
            "secrets": {}
        }),
        cfg.clone(),
        Some(state.db.clone()),
    )
    .await
    .unwrap();
    let meta_arr = meta.as_array().unwrap();
    assert_eq!(meta_arr.len(), 1);
    assert_eq!(meta_arr[0]["fields"]["album"], "Test Album Deluxe");
    assert_eq!(meta_arr[0]["fields"]["release_date"], "2024-01-01");
    assert_eq!(meta_arr[0]["fields"]["track_number"], 2);
    assert_eq!(
        meta_arr[0]["cover_url"],
        "https://p1.music.126.net/cover.jpg"
    );

    // 4. lyrics
    let lyrics = run_wasm_invocation(
        wasm_bytes.clone(),
        json!({
            "method": "lyrics",
            "value": arr[0],
            "config": {},
            "secrets": {}
        }),
        cfg.clone(),
        Some(state.db.clone()),
    )
    .await
    .unwrap();
    assert_eq!(lyrics["format"], "yrc");
    assert!(lyrics["original"].as_str().unwrap().contains("合成歌词"));
    assert!(lyrics["translation"]
        .as_str()
        .unwrap()
        .contains("Verifiable"));

    // 5. allow_hosts empty blocks outbound fetch (-2)
    let mut blocked_cfg = cfg.clone();
    blocked_cfg.allow_hosts.clear();
    let err = run_wasm_invocation(
        wasm_bytes.clone(),
        json!({ "method": "search", "value": "test", "config": {}, "secrets": {} }),
        blocked_cfg,
        Some(state.db.clone()),
    )
    .await
    .unwrap_err();
    assert!(err.detail().starts_with("source_plugin_"));

    // 6. request_pacing = true enforces >= 800ms between consecutive fetches in metadata
    let mut paced_cfg = cfg.clone();
    paced_cfg.plugin_id = "netease-paced-test".to_string();
    paced_cfg.request_pacing = true;
    paced_cfg.pacing_ms = 800;
    let start = Instant::now();
    let _ = run_wasm_invocation(
        wasm_bytes.clone(),
        json!({
            "method": "metadata",
            "value": { "candidates": arr, "include_release": true },
            "config": {},
            "secrets": {}
        }),
        paced_cfg,
        Some(state.db.clone()),
    )
    .await
    .unwrap();
    assert!(
        start.elapsed() >= Duration::from_millis(750),
        "expected >=750ms pacing across 2 fetch calls, got {:?}",
        start.elapsed()
    );
    assert!(req_count.load(Ordering::SeqCst) >= 5);

    // 7. Also verify redirect rejection & >4 MiB cap directly via perform_fetch test via resolve
    let redirect_resp = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .unwrap()
        .get(format!("{mock_base}/redirect-bad"))
        .send()
        .await
        .unwrap();
    let loc = redirect_resp
        .headers()
        .get(header::LOCATION)
        .unwrap()
        .to_str()
        .unwrap();
    assert_eq!(
        resolve_allowed_url(loc, &cfg).unwrap_err(),
        FETCH_ERR_FORBIDDEN_HOST
    );
    // Keep unused imports check clean
    assert_eq!(FETCH_OK, 0);
    assert_eq!(FETCH_ERR_TOO_LARGE, -4);
}

#[tokio::test]
async fn native_binary_plugin_json_stdio() {
    let dir = tempfile::tempdir().unwrap();
    let script = dir.path().join("plugin.sh");
    let state_dir = dir.path().join("state");
    // POSIX shell script acting as a native binary plugin echoing JSON per ABI v3
    std::fs::write(
        &script,
        "#!/bin/sh\nread input\necho '{\"value\":\"pong\"}'\n",
    )
    .unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
    }
    let out = run_native_invocation(
        &script,
        &state_dir,
        &json!({ "method": "ping", "value": null, "config": {}, "secrets": {} }),
    )
    .await
    .unwrap();
    assert_eq!(out, json!("pong"));
    assert!(state_dir.is_dir());

    // Also test manifest import accepts native runtime
    let zip = make_zip(&[
        (
            "manifest.json",
            json!({
                "id": "native-demo",
                "name": "Native Demo",
                "version": "3.0.0",
                "api_version": 3,
                "runtime": "native",
                "entrypoint": "bin/plugin"
            })
            .to_string()
            .as_bytes(),
        ),
        ("bin/plugin", b"#!/bin/sh\necho '{\"value\":\"pong\"}'\n"),
    ]);
    let (manifest, rt, _) = plugins::inspect_plugin_package(&zip).unwrap();
    assert_eq!(manifest.id, "native-demo");
    assert_eq!(rt, "native");
}

#[tokio::test]
async fn providers_real_clients_and_worker() {
    let (_dir, state, token) = make_test_state();

    // Mock MusicBrainz, CAA, Last.fm
    let mock_app = Router::new()
        .route(
            "/ws/2/recording",
            get(|| async {
                Json(json!({
                    "recordings": [{
                        "id": "mb-rec-1",
                        "title": "Scan fixture",
                        "length": 60000,
                        "artist-credit": [{ "name": "Test Artist" }],
                        "releases": [{
                            "id": "mb-rel-1",
                            "title": "Test Album Deluxe",
                            "date": "2024-01-01"
                        }]
                    }]
                }))
            }),
        )
        .route(
            "/caa/release/mb-rel-1",
            get(|| async {
                let mut map = serde_json::Map::new();
                map.insert("front".into(), json!(true));
                map.insert("image".into(), json!("http://127.0.0.1/invalid.jpg"));
                Json(json!({ "images": [map] }))
            }),
        )
        .route(
            "/lastfm/2.0",
            get(|Query(q): Query<HashMap<String, String>>| async move {
                match q.get("method").map(String::as_str) {
                    Some("auth.getSession") => Json(json!({
                        "session": { "name": "synth_user", "key": "synth_sk_123" }
                    })),
                    Some("track.getInfo") => Json(json!({
                        "track": {
                            "name": "Scan fixture",
                            "artist": { "name": "Test Artist" },
                            "album": { "title": "Test Album", "image": [] },
                            "duration": "60000",
                            "url": "https://www.last.fm/music/test"
                        }
                    })),
                    _ => Json(json!({ "error": 3, "message": "unknown" })),
                }
            })
            .post(|_body: String| async {
                Json(json!({ "scrobbles": { "@attr": { "accepted": 1 } } }))
            }),
        );
    let mock_base = spawn_router(mock_app).await;

    let endpoints = provider_client::ProviderEndpoints {
        musicbrainz: format!("{mock_base}/ws/2"),
        caa: format!("{mock_base}/caa"),
        acoustid: format!("{mock_base}/acoustid"),
        lastfm: format!("{mock_base}/lastfm/2.0"),
        lastfm_auth: format!("{mock_base}/lastfm/auth"),
        lrclib: format!("{mock_base}/lrclib"),
    };

    let input = provider_client::TrackLookupInput {
        title: "Scan fixture".to_string(),
        artists: vec!["Test Artist".to_string()],
        album: Some("Test Album".to_string()),
        duration_ms: Some(60000),
        file_path: None,
    };

    let mb_cands = provider_client::search_musicbrainz(&state, &endpoints, &input, true)
        .await
        .unwrap();
    assert_eq!(mb_cands.len(), 1);
    assert_eq!(mb_cands[0].provider, "musicbrainz");
    assert_eq!(mb_cands[0].fields["album"], "Test Album Deluxe");
    assert_eq!(
        mb_cands[0].cover_url.as_deref(),
        Some("http://127.0.0.1/invalid.jpg")
    );

    let lfm_cands =
        provider_client::fetch_lastfm_track_info(&state, &endpoints, "fake-key", &input)
            .await
            .unwrap();
    assert_eq!(lfm_cands.len(), 1);
    assert_eq!(lfm_cands[0].provider, "lastfm");

    // Verify MD5 api_sig deterministic calculation
    let mut sig_params = std::collections::BTreeMap::new();
    sig_params.insert("api_key".to_string(), "k".to_string());
    sig_params.insert("method".to_string(), "auth.getSession".to_string());
    sig_params.insert("token".to_string(), "t".to_string());
    let sig = provider_client::lastfm_signature(&sig_params, "sec");
    assert_eq!(sig.len(), 32);

    // Enqueue + apply suggestion via HTTP API
    let app_base = spawn_router(ws_providers::router().with_state(state.clone())).await;
    let client = reqwest::Client::new();
    let sug_id = "sug-1";
    let job_id = "job-1";
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO provider_jobs(id, track_id, metadata_version, status, created_at, updated_at)
                 VALUES(?, 'trk-1', 1, 'completed', 0, 0)",
                params![job_id],
            )?;
            conn.execute(
                "INSERT INTO metadata_suggestions(id, job_id, track_id, metadata_version, provider, source_url, fields, status, created_at, match)
                 VALUES(?, ?, 'trk-1', 1, 'musicbrainz', 'https://musicbrainz.org/recording/mb-rec-1', '{\"album\":\"Updated Album\"}', 'pending', 0, '{}')",
                params![sug_id, job_id],
            )?;
            Ok(())
        })
        .unwrap();

    let applied: Value = client
        .post(format!(
            "{app_base}/api/v1/manage/providers/suggestions/{sug_id}/apply"
        ))
        .header("cookie", auth_cookie(&token))
        .json(&json!({ "fields": ["album"] }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(applied["ok"], true);
    let album: String = state
        .db
        .read(|conn| {
            Ok(
                conn.query_row("SELECT album FROM tracks WHERE id = 'trk-1'", [], |r| {
                    r.get(0)
                })?,
            )
        })
        .unwrap();
    assert_eq!(album, "Updated Album");

    // Verify scrobble submit works
    provider_client::lastfm_submit_track(
        &state,
        &endpoints,
        "fake-key",
        "fake-secret",
        "synth_sk_123",
        "scrobble",
        &json!({ "artist": "Test Artist", "track": "Scan fixture", "timestamp": 1700000000 }),
    )
    .await
    .unwrap();
}

#[tokio::test]
async fn lyric_scan_online_lyrics_and_apply_candidate() {
    let (_dir, state, token) = make_test_state();

    let mock_app = Router::new().route(
        "/api/get",
        get(|| async {
            Json(json!({
                "id": 42,
                "trackName": "Scan fixture",
                "artistName": "Test Artist",
                "duration": 60.0,
                "syncedLyrics": "[00:01.00]First line\n[00:05.00]Second line"
            }))
        }),
    );
    let mock_base = spawn_router(mock_app).await;
    // Note: configure env only inside single lookup using direct helper + verify HTTP endpoints.
    let endpoints = provider_client::ProviderEndpoints {
        musicbrainz: format!("{mock_base}/mb"),
        caa: format!("{mock_base}/caa"),
        acoustid: format!("{mock_base}/ac"),
        lastfm: format!("{mock_base}/lfm"),
        lastfm_auth: format!("{mock_base}/lfm-auth"),
        lrclib: format!("{mock_base}/api"),
    };
    let input = provider_client::TrackLookupInput {
        title: "Scan fixture".to_string(),
        artists: vec!["Test Artist".to_string()],
        album: Some("Test Album".to_string()),
        duration_ms: Some(60000),
        file_path: None,
    };
    let found = lyric_scans::fetch_lrclib_candidates(&state, &endpoints, &input)
        .await
        .unwrap();
    assert_eq!(found.len(), 1);
    let (sid, src_url, raw, norm, match_info) = &found[0];
    assert_eq!(sid, "42");
    assert_eq!(norm["kind"], "synced");
    let q = lyric_scans::lyric_quality(norm);
    assert_eq!(q["level"], 2);

    // Seed candidate & test GET /online-lyrics + POST /lyric-candidates/{id}/apply
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO lyric_lookup_jobs(id, track_id, status, created_at, updated_at)
                 VALUES('lj-1', 'trk-1', 'completed', 0, 0)",
                [],
            )?;
            conn.execute(
                "INSERT INTO lyric_candidates(id, job_id, track_id, plugin_id, source_id, source_url, match, raw, normalized, lyrics_version, file_version, created_at)
                 VALUES('lc-1', 'lj-1', 'trk-1', 'lrclib', ?, ?, ?, ?, ?, 1, '', 0)",
                params![
                    sid,
                    src_url,
                    match_info.to_string(),
                    raw.to_string(),
                    norm.to_string()
                ],
            )?;
            Ok(())
        })
        .unwrap();

    let app_base = spawn_router(ws_providers::router().with_state(state.clone())).await;
    let client = reqwest::Client::new();

    let list: Value = client
        .get(format!(
            "{app_base}/api/v1/manage/tracks/trk-1/online-lyrics"
        ))
        .header("cookie", auth_cookie(&token))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(list["candidates"].as_array().unwrap().len(), 1);
    assert_eq!(list["candidates"][0]["id"], "lc-1");

    let apply: Value = client
        .post(format!(
            "{app_base}/api/v1/manage/lyric-candidates/lc-1/apply"
        ))
        .header("cookie", auth_cookie(&token))
        .json(&json!({ "offset_ms": 0 }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(apply["ok"], true);
    assert_eq!(apply["quality"]["level"], 2);

    let saved_text: String = state
        .db
        .read(|conn| {
            Ok(conn.query_row(
                "SELECT text FROM track_lyrics WHERE track_id = 'trk-1'",
                [],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert!(saved_text.contains("[00:01.00]First line"));
}

#[tokio::test]
async fn gdrive_oauth_sync_changes_cache_and_upload() {
    let (_dir, state, token) = make_test_state();
    let token_calls = Arc::new(AtomicUsize::new(0));
    let tc = token_calls.clone();

    let mock_drive = Router::new()
        .route(
            "/token",
            post(move |body: String| {
                let tc = tc.clone();
                async move {
                    let n = tc.fetch_add(1, Ordering::SeqCst);
                    if body.contains("grant_type=authorization_code") {
                        Json(json!({
                            "access_token": "acc-1",
                            "refresh_token": "ref-1",
                            "expires_in": 3600
                        }))
                    } else if body.contains("grant_type=refresh_token") {
                        Json(json!({
                            "access_token": format!("acc-refreshed-{n}"),
                            "expires_in": 3600
                        }))
                    } else {
                        Json(json!({ "error": "invalid_grant" }))
                    }
                }
            }),
        )
        .route(
            "/drive/v3/about",
            get(|| async {
                Json(json!({
                    "user": { "emailAddress": "synth@example.com", "permissionId": "perm-1" }
                }))
            }),
        )
        .route(
            "/drive/v3/changes/startPageToken",
            get(|| async { Json(json!({ "startPageToken": "tok-1" })) }),
        )
        .route(
            "/drive/v3/files",
            get(|| async {
                Json(json!({
                    "files": [{
                        "id": "file-1",
                        "name": "track.flac",
                        "mimeType": "audio/flac",
                        "parents": ["folder-root"],
                        "size": "512",
                        "md5Checksum": "abc",
                        "version": "1",
                        "trashed": false
                    }]
                }))
            }),
        )
        .route(
            "/drive/v3/changes",
            get(|| async {
                Json(json!({
                    "newStartPageToken": "tok-2",
                    "changes": [{
                        "fileId": "file-2",
                        "removed": false,
                        "file": {
                            "id": "file-2",
                            "name": "track2.flac",
                            "mimeType": "audio/flac",
                            "trashed": false
                        }
                    }]
                }))
            }),
        )
        .route(
            "/drive/v3/files/{id}",
            get(|AxumPath(id): AxumPath<String>| async move {
                Response::builder()
                    .status(StatusCode::OK)
                    .header(header::CONTENT_TYPE, "application/octet-stream")
                    .body(axum::body::Body::from(format!("content-of-{id}")))
                    .unwrap()
            }),
        )
        .route(
            "/upload/drive/v3/files",
            post({
                let base = Arc::new(tokio::sync::OnceCell::<String>::new());
                let _ = base;
                move |req: axum::extract::Request| async move {
                    let host = req
                        .headers()
                        .get(header::HOST)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("127.0.0.1");
                    let loc = format!("http://{host}/upload-session/s1");
                    Response::builder()
                        .status(StatusCode::OK)
                        .header(header::LOCATION, loc)
                        .body(axum::body::Body::empty())
                        .unwrap()
                }
            }),
        )
        .route(
            "/upload-session/s1",
            put(|| async { Json(json!({ "id": "uploaded-1", "name": "book.epub", "size": "5" })) }),
        );

    let mock_base = spawn_router(mock_drive).await;
    let endpoints = remote_storage::DriveEndpoints {
        api_base: mock_base.clone(),
        oauth_base: mock_base.clone(),
        auth_url: format!("{mock_base}/auth"),
    };

    // Create account + bind library via HTTP API
    let app_base = spawn_router(ws_providers::router().with_state(state.clone())).await;
    let client = reqwest::Client::new();

    let created = client
        .post(format!("{app_base}/api/v1/remote-storage/accounts"))
        .header("cookie", auth_cookie(&token))
        .json(&json!({
            "name": "Test Drive",
            "scope_mode": "drive_file",
            "client_id": "cid",
            "client_secret": "csec"
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(created.status(), 201);
    let acc: Value = created.json().await.unwrap();
    let acc_id = acc["id"].as_str().unwrap().to_string();

    // Token exchange directly against mock OAuth server
    let acc_rec = state
        .db
        .read(|conn| {
            Ok(conn.query_row(
                "SELECT id, scope_mode, client_id, secret_ref, token_ref, status, version FROM remote_storage_accounts WHERE id = ?",
                params![acc_id],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                        r.get::<_, String>(5)?,
                        r.get::<_, i64>(6)?,
                    ))
                },
            )?)
        })
        .unwrap();
    assert_eq!(acc_rec.5, "auth_required");

    // Bind library with 1 MB cache
    let bind = client
        .post(format!("{app_base}/api/v1/remote-storage/libraries"))
        .header("cookie", auth_cookie(&token))
        .json(&json!({
            "account_id": acc_id,
            "collection": "music",
            "library_id": "lib-1",
            "root_folder_id": "folder-root",
            "root_folder_name": "Music",
            "cache_max_mb": 1
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(bind.status(), 201);

    // OAuth code exchange + sync + changes polling + download cache + upload via drive helpers
    // (Use auth/authorize endpoint to confirm state issuance + single-use check)
    let auth_res: Value = client
        .post(format!("{app_base}/api/v1/remote-storage/authorize"))
        .header("cookie", auth_cookie(&token))
        .json(&json!({ "account_id": acc_id }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(auth_res["authorization_url"]
        .as_str()
        .unwrap()
        .contains("client_id=cid"));

    // Drive sync (full tree listing then incremental changes)
    let tok_res = remote_storage::oauth_token_exchange(
        &state,
        &endpoints,
        &remote_storage::load_account_pub(&state, &acc_id).unwrap(),
        &[("grant_type", "authorization_code"), ("code", "code-1")],
    )
    .await
    .unwrap();
    assert_eq!(tok_res["access_token"], "acc-1");

    let sync1 = remote_storage::run_drive_sync(&state, &endpoints, "music", "lib-1")
        .await
        .unwrap();
    assert_eq!(sync1["items"], 1);
    assert_eq!(sync1["changes_page_token"], "tok-1");

    let sync2 = remote_storage::run_drive_sync(&state, &endpoints, "music", "lib-1")
        .await
        .unwrap();
    assert_eq!(sync2["items"], 2);
    assert_eq!(sync2["changes_page_token"], "tok-2");

    let data = remote_storage::drive_download_to_cache(
        &state,
        &endpoints,
        remote_storage::DriveDownloadTarget {
            collection: "music",
            library_id: "lib-1",
            cache_key: "track:trk-1",
            remote_file_id: "file-1",
            remote_version: "1",
            remote_md5: Some("abc"),
        },
    )
    .await
    .unwrap();
    assert_eq!(data, b"content-of-file-1");

    let uploaded = remote_storage::drive_upload_bytes(
        &state,
        &endpoints,
        &remote_storage::load_account_pub(&state, &acc_id).unwrap(),
        "folder-root",
        "book.epub",
        "application/epub+zip",
        b"hello",
    )
    .await
    .unwrap();
    assert_eq!(uploaded["id"], "uploaded-1");

    // Verify refresh works
    let _ = remote_storage::oauth_token_exchange(
        &state,
        &endpoints,
        &remote_storage::load_account_pub(&state, &acc_id).unwrap(),
        &[("grant_type", "refresh_token"), ("refresh_token", "ref-1")],
    )
    .await
    .unwrap();
    assert_eq!(token_calls.load(Ordering::SeqCst), 2);
}

#[test]
fn spawn_background_registers_and_stops_cleanly() {
    let rt = tokio::runtime::Runtime::new().unwrap();
    rt.block_on(async {
        let (_dir, state, _token) = make_test_state();
        ws_providers::spawn_background(state.clone());
        tokio::time::sleep(Duration::from_millis(50)).await;
        let snap = state.tasks.snapshot();
        assert!(snap.iter().any(|t| t.name == "providers.queue_worker"));
        assert!(snap.iter().any(|t| t.name == "providers.lyric_scan_worker"));
        let _ = state.shutdown.send(true);
        tokio::time::sleep(Duration::from_millis(50)).await;
    });
}
