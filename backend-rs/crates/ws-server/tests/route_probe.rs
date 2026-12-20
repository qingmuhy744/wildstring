use std::collections::BTreeMap;
use std::path::Path;

use axum::body::Body;
use axum::http::{header, Method, Request, StatusCode};
use http_body_util::BodyExt;
use serde::Deserialize;
use serde_json::json;
use tower::ServiceExt;
use ws_core::auth::{bootstrap_admin, COOKIE};
use ws_core::{AppState, Config, Db};

const TARGET_ROUTES_PATH: &str =
    "/home/yangzhao/.gemini/antigravity-cli/brain/055b5548-c6fc-4de0-942e-9e5917502b9b/scratch/target_routes.json";

#[derive(Debug, Deserialize)]
struct TargetRoute {
    method: String,
    path: String,
}

fn substitute_params(template: &str, ids: &BTreeMap<&str, &str>) -> String {
    let mut out = String::with_capacity(template.len());
    let mut rest = template;
    while let Some(open) = rest.find('{') {
        out.push_str(&rest[..open]);
        let after = &rest[open + 1..];
        let Some(close) = after.find('}') else {
            out.push_str(&rest[open..]);
            return out;
        };
        let key = &after[..close];
        let val = ids.get(key).copied().unwrap_or("probe-id-0001");
        out.push_str(val);
        rest = &after[close + 1..];
    }
    out.push_str(rest);
    out
}

fn owner_for_route(path: &str) -> &'static str {
    if path == "/health" || path == "/health/ready" || path == "/oauth/authorize" {
        return "ws-server";
    }
    if path.starts_with("/api/v1/auth") || path.starts_with("/api/v1/manage/users") {
        return "rs-core";
    }
    if path.starts_with("/api/v1/agent")
        || path == "/api/v1/ai/discover"
        || path.starts_with("/api/v1/cast")
        || path == "/api/v1/events"
        || path == "/mcp"
        || path.starts_with("/oauth/")
        || path.starts_with("/.well-known/")
    {
        return "rs-agent";
    }
    if path.starts_with("/api/v1/podcasts") || path.starts_with("/api/v1/compute") {
        return "rs-podcasts";
    }
    if path.starts_with("/api/v1/books")
        || path.starts_with("/api/v1/book-libraries")
        || path.starts_with("/books/")
    {
        return "rs-books";
    }
    if path.starts_with("/api/v1/manage/providers")
        || path.starts_with("/api/v1/manage/lyric-scan")
        || path.starts_with("/api/v1/manage/lyric-candidates")
        || path.starts_with("/api/v1/manage/source-plugins")
        || path.starts_with("/api/v1/manage/diagnostics")
        || path == "/api/v1/manage/access"
        || path == "/api/v1/manage/server"
        || path == "/api/v1/server"
        || path.starts_with("/api/v1/lastfm")
        || path.starts_with("/api/v1/remote-storage")
        || path == "/api/v1/ai/catalog-gaps"
        || path.contains("/online-lyrics")
    {
        return "rs-providers";
    }
    "rs-music"
}

fn extract_cookie(resp_headers: &axum::http::HeaderMap) -> String {
    for val in resp_headers.get_all(header::SET_COOKIE) {
        if let Ok(s) = val.to_str() {
            let pair = s.split(';').next().unwrap_or("");
            if pair.starts_with(&format!("{COOKIE}=")) {
                return pair.to_string();
            }
        }
    }
    panic!("login did not return {COOKIE} cookie");
}

#[tokio::test]
async fn every_target_route_is_mounted() {
    let raw =
        std::fs::read_to_string(Path::new(TARGET_ROUTES_PATH)).expect("read target_routes.json");
    let routes: Vec<TargetRoute> = serde_json::from_str(&raw).expect("parse target_routes.json");
    assert_eq!(routes.len(), 480, "expected 480 canonical target routes");

    let tmp = tempfile::tempdir().unwrap();
    let music_dir = tmp.path().join("music");
    let book_dir = tmp.path().join("books");
    std::fs::create_dir_all(&music_dir).unwrap();
    std::fs::create_dir_all(&book_dir).unwrap();

    let cfg = Config::for_test(tmp.path(), &music_dir);
    let admin_pw = cfg.admin_password.clone().unwrap();
    let db = Db::open(cfg.db_path()).unwrap();
    bootstrap_admin(&db, &admin_pw).unwrap();

    // Seed minimal fixture rows so parameterized routes have real IDs
    let now = 1_700_000_000.0f64;
    db.write(|conn| {
        conn.execute(
            "INSERT OR IGNORE INTO libraries(id, root, name, enabled, version, default_access, storage_mode, storage_backend)
             VALUES ('lib_probe', ?1, 'Probe', 1, 1, 1, 'copy', 'local')",
            [music_dir.to_string_lossy().as_ref()],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO scan_runs(id, library_id, status, started_at, finished_at, counts)
             VALUES ('run_probe', 'lib_probe', 'completed', '2026-01-01T00:00:00Z', '2026-01-01T00:00:01Z', '{}')",
            [],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO tracks(id, library_id, path, title, title_sort, title_group, title_source, artists, album, album_artists,
             track_number, disc_number, duration_ms, format, sample_rate, channels, has_cover, size_bytes, mtime_ns, status, seen_run,
             search_text, album_id, extra, added_at)
             VALUES ('trk_probe', 'lib_probe', 'probe.flac', 'Probe', 'probe', 'P', 'tag', '[\"Artist\"]', 'Album', '[\"Artist\"]',
             1, 1, 10000, 'flac', 44100, 2, 0, 1024, 1, 'available', 'run_probe', 'probe artist album', 'alb_probe', '{}', '2026-01-01T00:00:00Z')",
            [],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO podcasts(id, title, feed_url, created_at)
             VALUES ('pod_probe', 'Probe Pod', 'http://127.0.0.1:9/feed.xml', '2026-01-01T00:00:00Z')",
            [],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO podcast_episodes(id, podcast_id, guid, title, audio_url, download_status, created_at)
             VALUES ('ep_probe', 'pod_probe', 'guid-1', 'Probe Ep', 'http://127.0.0.1:9/ep.mp3', 'none', '2026-01-01T00:00:00Z')",
            [],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO book_libraries(id, name, managed_root, storage_mode, default_access, auto_pair, created_at, updated_at)
             VALUES ('blib_probe', 'Probe Books', ?1, 'copy', 'all', 1, ?2, ?2)",
            (book_dir.to_string_lossy().as_ref(), now),
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO books(id, library_id, managed_dir, title, sort_title, created_at, updated_at)
             VALUES ('book_probe', 'blib_probe', 'probe-book', 'Probe Book', 'probe book', ?1, ?1)",
            [now],
        )?;
        Ok(())
    })
    .unwrap();

    let state = AppState::new(cfg, db);
    let app = ws_server::build_app(state);

    // Log in as owner
    let login_req = Request::builder()
        .method(Method::POST)
        .uri("/api/v1/auth/login")
        .header(header::CONTENT_TYPE, "application/json")
        .body(Body::from(
            json!({ "username": "admin", "password": admin_pw }).to_string(),
        ))
        .unwrap();
    let login_resp = app.clone().oneshot(login_req).await.unwrap();
    assert_eq!(login_resp.status(), StatusCode::OK, "admin login failed");
    let cookie = extract_cookie(login_resp.headers());

    // Create a playlist via API (cheap fixture)
    let pl_req = Request::builder()
        .method(Method::POST)
        .uri("/api/v1/playlists")
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::COOKIE, &cookie)
        .body(Body::from(json!({ "name": "Probe Playlist" }).to_string()))
        .unwrap();
    let pl_resp = app.clone().oneshot(pl_req).await.unwrap();
    let pl_body = pl_resp.into_body().collect().await.unwrap().to_bytes();
    let pl_id = serde_json::from_slice::<serde_json::Value>(&pl_body)
        .ok()
        .and_then(|v| {
            v.get("id")
                .and_then(|i| i.as_str())
                .map(ToString::to_string)
        })
        .unwrap_or_else(|| "pl_probe".to_string());

    let mut ids = BTreeMap::new();
    ids.insert("library_id", "lib_probe");
    ids.insert("track_id", "trk_probe");
    ids.insert("album_id", "alb_probe");
    ids.insert("artist_id", "art_probe");
    ids.insert("podcast_id", "pod_probe");
    ids.insert("episode_id", "ep_probe");
    ids.insert("book_id", "book_probe");
    ids.insert("playlist_id", pl_id.as_str());
    ids.insert("user_id", "admin");
    ids.insert("run_id", "run_probe");
    ids.insert("sha256", "abc123");
    ids.insert("page", "1");
    ids.insert("chapter_index", "1");
    ids.insert("file_index", "0");
    ids.insert("spine_index", "0");
    ids.insert("asset_path", "index.html");
    ids.insert("carrier", "web");
    ids.insert("key", "probe");
    ids.insert("name", "search_tracks");

    let mut by_owner: BTreeMap<&'static str, Vec<String>> = BTreeMap::new();
    let mut unmatched_count = 0usize;

    for r in &routes {
        let method = Method::from_bytes(r.method.as_bytes()).expect("valid HTTP method");
        let uri = substitute_params(&r.path, &ids);
        let mut builder = Request::builder()
            .method(method.clone())
            .uri(&uri)
            .header(header::COOKIE, &cookie);

        let body = if matches!(method, Method::POST | Method::PUT | Method::PATCH) {
            builder = builder.header(header::CONTENT_TYPE, "application/json");
            Body::from("{}")
        } else {
            Body::empty()
        };
        let req = builder.body(body).unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        let status = resp.status();
        let content_type = resp
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_string();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();

        let is_router_404 = status == StatusCode::NOT_FOUND
            && if method == Method::HEAD {
                !content_type.contains("application/json")
            } else {
                bytes.is_empty() || !content_type.contains("application/json")
            };
        let is_405 = status == StatusCode::METHOD_NOT_ALLOWED;

        if is_router_404 || is_405 {
            unmatched_count += 1;
            let owner = owner_for_route(&r.path);
            let reason = if is_405 { "405" } else { "404-unmatched" };
            by_owner
                .entry(owner)
                .or_default()
                .push(format!("{reason} {} {}", r.method, r.path));
        }
    }

    if unmatched_count > 0 {
        let mut report = format!("UNMATCHED ROUTES: {unmatched_count} / {}\n", routes.len());
        for (owner, items) in &by_owner {
            report.push_str(&format!("\n[{owner}] ({}):\n", items.len()));
            for item in items {
                report.push_str(&format!("  {item}\n"));
            }
        }
        panic!("{report}");
    }
}
