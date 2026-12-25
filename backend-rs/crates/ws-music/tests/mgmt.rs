use std::path::Path;
use std::process::Command;

use axum::{http::header, Router};
use reqwest::header::{HeaderMap, HeaderValue};
use serde_json::{json, Value};
use tempfile::TempDir;
use tokio::net::TcpListener;

use ws_core::{auth, config::Config, db::Db, state::AppState};

fn gen_flac(out: &Path, title: &str) {
    let status = Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-y",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=1",
            "-c:a",
            "flac",
            "-metadata",
            &format!("title={title}"),
            "-metadata",
            "artist=Tester",
            "-metadata",
            "album=TestAlbum",
        ])
        .arg(out)
        .status()
        .expect("ffmpeg must be installed");
    assert!(status.success(), "failed to generate {:?}", out);
}

async fn spawn_test_server(tmp: &TempDir) -> (String, AppState, reqwest::Client) {
    let data_dir = tmp.path().join("data");
    let src_dir = tmp.path().join("music");
    std::fs::create_dir_all(&data_dir).unwrap();
    std::fs::create_dir_all(&src_dir).unwrap();

    let cfg = Config::for_test(&data_dir, &src_dir);
    cfg.ensure_dirs().unwrap();
    let db = Db::open(cfg.db_path()).unwrap();
    auth::bootstrap_admin(&db, cfg.admin_password.as_deref().unwrap()).unwrap();

    let state = AppState::new(cfg, db);
    let app = Router::new()
        .merge(auth::router())
        .merge(ws_music::router())
        .with_state(state.clone());

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base = format!("http://{addr}");
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let client = reqwest::Client::builder().build().unwrap();
    (base, state, client)
}

async fn login(client: &reqwest::Client, base: &str, username: &str, password: &str) -> String {
    let resp = client
        .post(format!("{base}/api/v1/auth/login"))
        .header("x-wildstring-client", "web")
        .json(&json!({ "username": username, "password": password }))
        .send()
        .await
        .unwrap();
    assert_eq!(resp.status(), 200, "login failed for {username}");
    let cookie = resp
        .headers()
        .get_all(header::SET_COOKIE)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .find_map(|s| {
            let part = s.split(';').next()?.trim();
            if part.starts_with("wildstring_session") {
                Some(part.to_string())
            } else {
                None
            }
        })
        .expect("session cookie missing");
    cookie
}

fn authed_headers(cookie: &str, with_client: bool) -> HeaderMap {
    let mut h = HeaderMap::new();
    h.insert(header::COOKIE, HeaderValue::from_str(cookie).unwrap());
    if with_client {
        h.insert("x-wildstring-client", HeaderValue::from_static("web"));
    }
    h
}

fn seed_user(state: &AppState, id: &str, username: &str, profile: &str, password: &str) {
    let hash = auth::hash_password(password, None).unwrap();
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO users(id, username, profile, password_hash, enabled, display_name, email, version, language) \
                 VALUES (?1, ?2, ?3, ?4, 1, ?2, '', 1, 'zh')",
                rusqlite::params![id, username, profile, hash],
            )?;
            Ok(())
        })
        .unwrap();
}

#[tokio::test]
async fn overview_preferences_imports_scans_preview_and_rebind() {
    let tmp = TempDir::new().unwrap();
    let (base, state, client) = spawn_test_server(&tmp).await;

    let owner_cookie = login(&client, &base, "admin", "test-admin-password-123").await;
    seed_user(&state, "u-lib", "librarian1", "librarian", "lib-pass-12345");
    seed_user(&state, "u-lis", "listener1", "listener", "lis-pass-12345");
    let lib_cookie = login(&client, &base, "librarian1", "lib-pass-12345").await;
    let lis_cookie = login(&client, &base, "listener1", "lis-pass-12345").await;

    // 1. Unconfigured overview
    let ov = client
        .get(format!("{base}/api/v1/manage/overview"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap();
    assert_eq!(ov.status(), 200);
    let ov_json: Value = ov.json().await.unwrap();
    assert_eq!(ov_json["library_configured"], false);
    for key in [
        "library_configured",
        "active_job",
        "version",
        "build",
        "schema_version",
        "preferences",
        "counts",
        "albums",
        "artists",
        "storage_backend",
        "source",
        "library",
        "data",
        "last_scan",
        "deployment",
    ] {
        assert!(ov_json.get(key).is_some(), "missing overview key: {key}");
    }
    assert_eq!(ov_json["deployment"]["source_readonly"], true);
    assert_eq!(ov_json["deployment"]["metadata_writeback"], false);
    assert_eq!(ov_json["deployment"]["connection_policy"], "legacy");

    // Listener rejected with 403 permission_required
    let ov_lis = client
        .get(format!("{base}/api/v1/manage/overview"))
        .headers(authed_headers(&lis_cookie, false))
        .send()
        .await
        .unwrap();
    assert_eq!(ov_lis.status(), 403);
    let ov_lis_json: Value = ov_lis.json().await.unwrap();
    assert_eq!(ov_lis_json["detail"], "permission_required");

    // Preferences PUT before library exists -> 409 music_library_required
    let pref_no_lib = client
        .put(format!("{base}/api/v1/manage/preferences"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "name": "NewName", "version": 1 }))
        .send()
        .await
        .unwrap();
    assert_eq!(pref_no_lib.status(), 409);
    assert_eq!(
        pref_no_lib.json::<Value>().await.unwrap()["detail"],
        "music_library_required"
    );

    // 2. Create library + source file + pending marker, then import
    let src_dir = tmp.path().join("music");
    let lib_dir = tmp.path().join("data").join("library");
    std::fs::create_dir_all(&lib_dir).unwrap();
    let flac_path = src_dir.join("song.flac");
    gen_flac(&flac_path, "Song One");
    std::fs::write(src_dir.join("downloading.flac.part"), b"partial").unwrap();

    let lib_id = "lib-test-1";
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO libraries(id, name, root, enabled, version, default_access, storage_mode, storage_backend) \
                 VALUES (?1, 'Initial', ?2, 1, 1, 1, 'copy', 'local')",
                rusqlite::params![lib_id, lib_dir.to_string_lossy().to_string()],
            )?;
            conn.execute(
                "INSERT INTO library_sources(library_id, id, root, watch_enabled) \
                 VALUES (?1, 'import', ?2, 1)",
                rusqlite::params![lib_id, src_dir.to_string_lossy().to_string()],
            )?;
            conn.execute(
                "INSERT OR IGNORE INTO user_library_access(user_id, library_id) VALUES ('u-lib', ?1), ('u-lis', ?1)",
                rusqlite::params![lib_id],
            )?;
            Ok(())
        })
        .unwrap();

    // Preview import
    let prev = client
        .post(format!("{base}/api/v1/manage/library/import/preview"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "source_id": "import", "path": "." }))
        .send()
        .await
        .unwrap();
    assert_eq!(prev.status(), 200);
    let prev_json: Value = prev.json().await.unwrap();
    assert_eq!(prev_json["source_id"], "import");
    assert_eq!(prev_json["path"], ".");
    assert_eq!(prev_json["count"], 1);
    assert_eq!(prev_json["files"], json!(["song.flac"]));
    assert_eq!(
        prev_json["pending_markers"],
        json!(["downloading.flac.part"])
    );

    // Invalid folder traversal -> 422
    let bad_prev = client
        .post(format!("{base}/api/v1/manage/library/import/preview"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "source_id": "import", "path": "../etc" }))
        .send()
        .await
        .unwrap();
    assert_eq!(bad_prev.status(), 422);

    // Run real import and confirm managed copy size/mtime_ns stored
    let import_res = ws_music::import_directory(&state, lib_id, &src_dir).unwrap();
    let import_id = import_res["import_id"].as_str().unwrap().to_string();
    let scan_id = import_res["scan_id"].as_str().unwrap().to_string();

    let (track_id, rel_path, db_size, db_mtime_ns): (String, String, i64, i64) = state
        .db
        .read(|conn| {
            let r = conn.query_row(
                "SELECT id, path, size_bytes, mtime_ns FROM tracks WHERE library_id = ?1 LIMIT 1",
                rusqlite::params![lib_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;
            Ok(r)
        })
        .unwrap();
    let dst_meta = std::fs::metadata(lib_dir.join(&rel_path)).unwrap();
    assert_eq!(db_size, dst_meta.len() as i64);
    let dur = dst_meta
        .modified()
        .unwrap()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap();
    let expected_ns = (dur.as_secs() as i64) * 1_000_000_000 + dur.subsec_nanos() as i64;
    assert_eq!(db_mtime_ns, expected_ns);

    // Configured overview
    let ov2: Value = client
        .get(format!("{base}/api/v1/manage/overview"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ov2["library_configured"], true);
    assert_eq!(ov2["counts"]["tracks"], 1);
    assert_eq!(ov2["counts"]["unavailable"], 0);
    assert_eq!(ov2["albums"], 1);
    assert_eq!(ov2["artists"], 1);
    assert_eq!(ov2["preferences"]["name"], "Initial");
    assert_eq!(ov2["preferences"]["version"], 1);
    assert_eq!(ov2["last_scan"]["id"], scan_id);

    // 3. Preferences GET & PUT validation / conflict
    let pref_get: Value = client
        .get(format!("{base}/api/v1/manage/preferences"))
        .headers(authed_headers(&lib_cookie, false))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(pref_get, json!({ "name": "Initial", "version": 1 }));

    // Missing client header -> 403/400
    let no_client = client
        .put(format!("{base}/api/v1/manage/preferences"))
        .headers(authed_headers(&owner_cookie, false))
        .json(&json!({ "name": "Updated", "version": 1 }))
        .send()
        .await
        .unwrap();
    assert_eq!(no_client.status(), 403);

    // Unknown field -> 422
    let extra_field = client
        .put(format!("{base}/api/v1/manage/preferences"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "name": "Updated", "version": 1, "extra": true }))
        .send()
        .await
        .unwrap();
    assert_eq!(extra_field.status(), 422);

    // Success PUT
    let pref_put = client
        .put(format!("{base}/api/v1/manage/preferences"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "name": "  Renamed  ", "version": 1 }))
        .send()
        .await
        .unwrap();
    assert_eq!(pref_put.status(), 200);
    assert_eq!(
        pref_put.json::<Value>().await.unwrap(),
        json!({ "name": "Renamed", "version": 2 })
    );

    // Stale version -> 409 settings_version_conflict
    let stale = client
        .put(format!("{base}/api/v1/manage/preferences"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "name": "Again", "version": 1 }))
        .send()
        .await
        .unwrap();
    assert_eq!(stale.status(), 409);
    assert_eq!(
        stale.json::<Value>().await.unwrap()["detail"],
        "settings_version_conflict"
    );

    // 4. Imports & Scans endpoints
    let bad_imp = client
        .get(format!("{base}/api/v1/imports?limit=0"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap();
    assert_eq!(bad_imp.status(), 422);

    let imp_owner: Value = client
        .get(format!("{base}/api/v1/imports"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(imp_owner.is_array());
    assert_eq!(imp_owner.as_array().unwrap().len(), 1);
    assert_eq!(imp_owner[0]["id"], import_id);
    assert!(imp_owner[0]["counts"].is_object());
    assert!(imp_owner[0]["errors"].is_array());

    // Librarian only sees imports linked via admin_jobs
    let imp_lib_empty: Value = client
        .get(format!("{base}/api/v1/imports"))
        .headers(authed_headers(&lib_cookie, false))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(imp_lib_empty.as_array().unwrap().len(), 0);

    // Scans
    let bad_scan = client
        .get(format!("{base}/api/v1/scans?limit=101"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap();
    assert_eq!(bad_scan.status(), 422);

    let scans: Value = client
        .get(format!("{base}/api/v1/scans"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(scans.is_array());
    assert_eq!(scans[0]["id"], scan_id);
    assert!(scans[0]["counts"].is_object());
    assert!(scans[0]["errors"].is_array());

    let missing_scan = client
        .get(format!("{base}/api/v1/scans/does-not-exist"))
        .headers(authed_headers(&owner_cookie, false))
        .send()
        .await
        .unwrap();
    assert_eq!(missing_scan.status(), 404);
    assert_eq!(
        missing_scan.json::<Value>().await.unwrap()["detail"],
        "scan_not_found"
    );

    // 5. Rebind preview & apply
    let lib_version: i64 = state
        .db
        .read(|conn| {
            let v = conn.query_row(
                "SELECT version FROM libraries WHERE id = ?1",
                rusqlite::params![lib_id],
                |r| r.get(0),
            )?;
            Ok(v)
        })
        .unwrap();

    let rb_prev = client
        .post(format!("{base}/api/v1/libraries/{lib_id}/rebind/preview"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({ "version": lib_version }))
        .send()
        .await
        .unwrap();
    assert_eq!(rb_prev.status(), 200);
    let rb_prev_json: Value = rb_prev.json().await.unwrap();
    let items = rb_prev_json["items"].as_array().unwrap();
    assert_eq!(items.len(), 1);
    assert_eq!(items[0]["track_id"], track_id);
    assert_eq!(items[0]["source_id"], "import");
    assert_eq!(items[0]["source_path"], "song.flac");
    assert_eq!(items[0]["action"], "exact");
    let token = items[0]["token"].as_str().unwrap().to_string();
    assert_eq!(token.len(), 64);

    // Wrong token -> 409 rebind_preview_changed
    let rb_bad = client
        .post(format!("{base}/api/v1/libraries/{lib_id}/rebind"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({
            "version": lib_version,
            "selections": [{
                "track_id": track_id,
                "source_id": "import",
                "source_path": "song.flac",
                "token": "0".repeat(64)
            }]
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(rb_bad.status(), 409);
    assert_eq!(
        rb_bad.json::<Value>().await.unwrap()["detail"],
        "rebind_preview_changed"
    );

    // Apply valid rebind -> 202
    let rb_apply = client
        .post(format!("{base}/api/v1/libraries/{lib_id}/rebind"))
        .headers(authed_headers(&owner_cookie, true))
        .json(&json!({
            "version": lib_version,
            "selections": [{
                "track_id": track_id,
                "source_id": "import",
                "source_path": "song.flac",
                "token": token
            }]
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(rb_apply.status(), 202);
    let rb_apply_json: Value = rb_apply.json().await.unwrap();
    assert_eq!(rb_apply_json["rebind"], true);
    assert_eq!(rb_apply_json["rebound"], 1);
    assert_eq!(rb_apply_json["status"], "completed");
}
