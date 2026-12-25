use std::collections::HashSet;
use std::path::Path;

use axum::body::Body;
use axum::http::{header, Request, StatusCode};
use rusqlite::Connection;
use serde_json::{json, Value};
use tower::ServiceExt;

use ws_core::auth::{
    hash_password, load_allowed_libraries, new_session_token, now_unix, token_hash, AuthUser, Role,
    COOKIE, SESSION_SECONDS,
};
use ws_core::db::{with_sql_scope, SCHEMA_VERSION};
use ws_core::{AppState, Config, Db, SqlScope};

fn fixture_path(name: &str) -> std::path::PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests")
        .join("fixtures")
        .join(name)
}

fn check_integrity_and_fks(conn: &Connection) {
    let integrity: String = conn
        .query_row("PRAGMA integrity_check", [], |r| r.get(0))
        .expect("integrity_check query");
    assert_eq!(
        integrity, "ok",
        "PRAGMA integrity_check failed: {integrity}"
    );

    let mut stmt = conn
        .prepare("PRAGMA foreign_key_check")
        .expect("foreign_key_check prepare");
    let violations: Vec<String> = stmt
        .query_map([], |r| {
            let table: String = r.get(0)?;
            let rowid: i64 = r.get(1)?;
            let parent: String = r.get(2)?;
            Ok(format!("{table}[{rowid}] -> {parent}"))
        })
        .unwrap()
        .collect::<Result<_, _>>()
        .unwrap();
    assert!(
        violations.is_empty(),
        "PRAGMA foreign_key_check violations: {violations:?}"
    );
}

#[test]
fn opens_and_migrates_python_v86_fixture() {
    let dir = tempfile::tempdir().unwrap();
    let db_path = dir.path().join("wildstring.sqlite3");
    std::fs::copy(fixture_path("py_v86.sqlite3"), &db_path).unwrap();

    // Verify source fixture really starts at v86 without book_pdf_ink.format
    {
        let c = Connection::open(&db_path).unwrap();
        let v: i64 = c
            .query_row("PRAGMA user_version", [], |r| r.get(0))
            .unwrap();
        assert_eq!(v, 86);
        let mut stmt = c.prepare("PRAGMA table_info(book_pdf_ink)").unwrap();
        let cols: Vec<String> = stmt
            .query_map([], |r| r.get::<_, String>(1))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(!cols.contains(&"format".to_string()));
    }

    let db = Db::open(&db_path).expect("migrate v86 -> v87");

    // Pre-migration backup exists and preserves v86
    let backup_dir = dir.path().join("backups");
    let backups: Vec<_> = std::fs::read_dir(&backup_dir)
        .expect("backups dir exists")
        .filter_map(Result::ok)
        .collect();
    assert_eq!(backups.len(), 1, "expected exactly 1 pre-v87 backup");
    let backup_name = backups[0].file_name().to_string_lossy().to_string();
    assert!(
        backup_name.starts_with("pre-v87-") && backup_name.ends_with(".sqlite3"),
        "unexpected backup name: {backup_name}"
    );
    let backup_conn = Connection::open(backups[0].path()).unwrap();
    let backup_ver: i64 = backup_conn
        .query_row("PRAGMA user_version", [], |r| r.get(0))
        .unwrap();
    assert_eq!(backup_ver, 86);
    drop(backup_conn);

    db.read(|conn| {
        let ver: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        assert_eq!(ver, SCHEMA_VERSION);

        // Existing rows preserved
        let uname: String =
            conn.query_row("SELECT username FROM users WHERE id='u_listener'", [], |r| {
                r.get(0)
            })?;
        assert_eq!(uname, "listener");
        let lib_name: String =
            conn.query_row("SELECT name FROM libraries WHERE id='lib_main'", [], |r| {
                r.get(0)
            })?;
        assert_eq!(lib_name, "Main");
        let track_title: String =
            conn.query_row("SELECT title FROM tracks WHERE id='trk_1'", [], |r| {
                r.get(0)
            })?;
        assert_eq!(track_title, "Hello");

        // book_pdf_ink row preserved AND format column added with default
        let (strokes, ink_ver, format): (String, i64, String) = conn.query_row(
            "SELECT strokes_json, version, format FROM book_pdf_ink WHERE book_id='book_1' AND user_id='admin' AND page=1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        assert_eq!(strokes, "{\"strokes\":[]}");
        assert_eq!(ink_ver, 3);
        assert_eq!(format, "google_ink_v1");

        // New v87 tables & index created
        for tbl in ["book_pdf_ink_notes", "user_note_settings"] {
            let exists: bool = conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1)",
                [tbl],
                |r| r.get(0),
            )?;
            assert!(exists, "missing table {tbl}");
        }
        let idx_exists: bool = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='index' AND name='book_pdf_ink_notes_by_user')",
            [],
            |r| r.get(0),
        )?;
        assert!(idx_exists, "missing index book_pdf_ink_notes_by_user");

        // View and triggers recreated
        let view_exists: bool = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='view' AND name='personal_tracks')",
            [],
            |r| r.get(0),
        )?;
        assert!(view_exists, "missing view personal_tracks");
        let trigger_count: i64 = conn.query_row(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='trigger'",
            [],
            |r| r.get(0),
        )?;
        assert_eq!(trigger_count, 7, "expected 7 triggers");

        // Querying personal_tracks view works with UDFs registered
        let pt_count: i64 = conn.query_row("SELECT COUNT(*) FROM personal_tracks", [], |r| r.get(0))?;
        assert_eq!(pt_count, 1);

        check_integrity_and_fks(conn);
        Ok(())
    })
    .unwrap();

    drop(db);

    // Re-opening at v87 must not create another backup
    let _db2 = Db::open(&db_path).expect("reopen migrated v87");
    let backups_after: Vec<_> = std::fs::read_dir(&backup_dir)
        .unwrap()
        .filter_map(Result::ok)
        .collect();
    assert_eq!(backups_after.len(), 1);
}

#[test]
fn opens_python_v87_fixture_without_backup() {
    let dir = tempfile::tempdir().unwrap();
    let db_path = dir.path().join("wildstring.sqlite3");
    std::fs::copy(fixture_path("py_v87.sqlite3"), &db_path).unwrap();

    let db = Db::open(&db_path).expect("open v87 fixture");
    assert!(
        !dir.path().join("backups").exists(),
        "no backup should be created when already at v87"
    );

    db.read(|conn| {
        let ver: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        assert_eq!(ver, 87);
        let (ink_ver, format): (i64, String) = conn.query_row(
            "SELECT version, format FROM book_pdf_ink WHERE book_id='book_1'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        assert_eq!(ink_ver, 2);
        assert_eq!(format, "google_ink_v1");
        check_integrity_and_fks(conn);
        Ok(())
    })
    .unwrap();
}

#[test]
fn db_open_refuses_future_user_version() {
    let dir = tempfile::tempdir().unwrap();
    let db_path = dir.path().join("wildstring.sqlite3");
    let c = Connection::open(&db_path).unwrap();
    c.execute_batch("PRAGMA user_version = 88;").unwrap();
    drop(c);

    let err = match Db::open(&db_path) {
        Ok(_) => panic!("expected error for user_version 88"),
        Err(e) => e,
    };
    let msg = err.to_string();
    assert!(msg.contains("88") && msg.contains("87"), "got: {msg}");
}

fn make_auth_user(id: &str, role: Role, allowed: Option<HashSet<String>>) -> AuthUser {
    AuthUser {
        id: id.to_string(),
        username: id.to_string(),
        profile: role.as_str().to_string(),
        role,
        version: 1,
        display_name: id.to_string(),
        email: String::new(),
        enabled: true,
        language: "en".to_string(),
        token_scopes: None,
        session_token_hash: None,
        allowed_libraries: allowed,
        requested_library_id: None,
    }
}

#[test]
fn session_cache_invalidates_per_user() {
    let dir = tempfile::tempdir().unwrap();
    let cfg = Config::for_test(dir.path(), dir.path());
    let db = Db::open(cfg.db_path()).unwrap();
    let state = AppState::new(cfg, db);

    let alice = make_auth_user("alice", Role::Listener, Some(HashSet::new()));
    let bob = make_auth_user("bob", Role::Listener, Some(HashSet::new()));

    state.cache_session("a1".into(), alice.clone());
    state.cache_session("a2".into(), alice.clone());
    // Overwriting an existing hash must preserve its user_sessions index entry
    state.cache_session("a1".into(), alice);
    state.cache_session("b1".into(), bob);
    state.session_cache.run_pending_tasks();

    state.invalidate_user_sessions("alice");
    assert!(state.session_cache.get("a1").is_none());
    assert!(state.session_cache.get("a2").is_none());
    assert!(
        state.session_cache.get("b1").is_some(),
        "bob's session must remain cached"
    );

    state.invalidate_session("b1");
    assert!(state.session_cache.get("b1").is_none());
}

#[tokio::test]
async fn create_user_and_library_visible_match_python_default_access_semantics() {
    let dir = tempfile::tempdir().unwrap();
    let cfg = Config::for_test(dir.path(), dir.path());
    let db = Db::open(cfg.db_path()).unwrap();

    let pw_hash = hash_password("owner-password-1234", None).unwrap();
    let owner_token = new_session_token();
    let owner_hash = token_hash(&owner_token);
    let bob_token = new_session_token();
    let bob_hash = token_hash(&bob_token);
    let expires = now_unix() + SESSION_SECONDS;

    db.write(|conn| {
        conn.execute(
            "UPDATE users SET password_hash=?1 WHERE id='admin'",
            [&pw_hash],
        )?;
        conn.execute(
            "INSERT INTO users(id, username, password_hash, enabled, version, profile, display_name, email, language)
             VALUES ('bob', 'bob', ?1, 1, 1, 'listener', 'Bob', '', 'en')",
            [&pw_hash],
        )?;
        conn.execute(
            "INSERT INTO libraries(id, root, name, enabled, version, default_access, storage_mode, storage_backend)
             VALUES ('lib_default', '/m1', 'Default', 1, 1, 1, 'copy', 'local'),
                    ('lib_private', '/m2', 'Private', 1, 1, 0, 'copy', 'local'),
                    ('lib_disabled', '/m3', 'Disabled', 0, 1, 1, 'copy', 'local')",
            [],
        )?;
        conn.execute(
            "INSERT INTO user_library_access(user_id, library_id) VALUES ('bob', 'lib_default')",
            [],
        )?;
        conn.execute(
            "INSERT INTO sessions(token_hash, expires_at, user_id, transport) VALUES (?1, ?2, 'admin', '')",
            rusqlite::params![owner_hash, expires],
        )?;
        conn.execute(
            "INSERT INTO sessions(token_hash, expires_at, user_id, transport) VALUES (?1, ?2, 'bob', '')",
            rusqlite::params![bob_hash, expires],
        )?;
        Ok(())
    })
    .unwrap();

    let state = AppState::new(cfg, db);
    let app = ws_core::auth::router().with_state(state.clone());

    let create_user = |username: &str, library_ids: Option<Vec<&str>>| {
        let mut body = json!({
            "username": username,
            "password": "listener-password-123",
            "profile": "listener"
        });
        if let Some(ids) = library_ids {
            body["library_ids"] = json!(ids);
        }
        Request::builder()
            .method("POST")
            .uri("/api/v1/manage/users")
            .header(header::CONTENT_TYPE, "application/json")
            .header(header::COOKIE, format!("{COOKIE}={owner_token}"))
            .body(Body::from(body.to_string()))
            .unwrap()
    };

    // 1. Omitted library_ids -> materialized from default_access=1 AND enabled=1
    let resp = app
        .clone()
        .oneshot(create_user("defaults_user", None))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::CREATED);
    let v: Value =
        serde_json::from_slice(&axum::body::to_bytes(resp.into_body(), 65536).await.unwrap())
            .unwrap();
    let defaults_id = v["id"].as_str().unwrap().to_string();
    let defaults_allowed = load_allowed_libraries(&state.db, &defaults_id, Role::Listener);
    assert_eq!(
        defaults_allowed,
        HashSet::from(["lib_default".to_string()]),
        "omitted library_ids must grant only enabled default_access=1 libraries"
    );

    // 2. Explicit empty library_ids -> NO access even to default_access=1 libraries
    let resp = app
        .clone()
        .oneshot(create_user("empty_user", Some(vec![])))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::CREATED);
    let v: Value =
        serde_json::from_slice(&axum::body::to_bytes(resp.into_body(), 65536).await.unwrap())
            .unwrap();
    let empty_id = v["id"].as_str().unwrap().to_string();
    let empty_allowed = load_allowed_libraries(&state.db, &empty_id, Role::Listener);
    assert!(
        empty_allowed.is_empty(),
        "explicit [] must NOT gain default_access=1 libraries, got: {empty_allowed:?}"
    );

    // library_visible UDF returns 0 for empty_user even on lib_default
    let empty_scope = SqlScope {
        user_id: empty_id.clone(),
        library_id: None,
        allowed_libraries: Some(empty_allowed),
    };
    state
        .db
        .read_scoped(&empty_scope, |conn| {
            let vis: i64 =
                conn.query_row("SELECT library_visible('lib_default')", [], |r| r.get(0))?;
            assert_eq!(vis, 0);
            Ok(())
        })
        .unwrap();

    // 3. Explicit override [lib_private] -> ONLY lib_private
    let resp = app
        .clone()
        .oneshot(create_user("override_user", Some(vec!["lib_private"])))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::CREATED);
    let v: Value =
        serde_json::from_slice(&axum::body::to_bytes(resp.into_body(), 65536).await.unwrap())
            .unwrap();
    let override_id = v["id"].as_str().unwrap().to_string();
    let override_allowed = load_allowed_libraries(&state.db, &override_id, Role::Listener);
    assert_eq!(
        override_allowed,
        HashSet::from(["lib_private".to_string()]),
        "explicit override must match exactly"
    );

    // 4. library_selected UDF semantics
    let scope = SqlScope {
        user_id: override_id.clone(),
        library_id: Some("lib_private".to_string()),
        allowed_libraries: Some(HashSet::from(["lib_private".to_string()])),
    };
    state
        .db
        .read_scoped(&scope, |conn| {
            let s1: i64 = conn.query_row(
                "SELECT library_selected('lib_private', 'lib_default')",
                [],
                |r| r.get(0),
            )?;
            let s2: i64 = conn.query_row(
                "SELECT library_selected('lib_default', 'lib_default')",
                [],
                |r| r.get(0),
            )?;
            assert_eq!(s1, 1);
            assert_eq!(s2, 0);
            Ok(())
        })
        .unwrap();
    // When explicit scope is active with library_id=None, any visible library is selected (matching Python bool(context))
    let sel_in_scope = with_sql_scope(
        &SqlScope {
            user_id: "u".to_string(),
            library_id: None,
            allowed_libraries: Some(HashSet::from([
                "lib_default".to_string(),
                "lib_private".to_string(),
            ])),
        },
        || {
            state
                .db
                .read(|conn| {
                    let s: i64 = conn.query_row(
                        "SELECT library_selected('lib_private', 'lib_default')",
                        [],
                        |r| r.get(0),
                    )?;
                    Ok(s)
                })
                .unwrap()
        },
    );
    assert_eq!(sel_in_scope, 1);
    // Outside explicit scope, fallback decides selection
    let (sel_non_fallback, sel_fallback): (i64, i64) = state
        .db
        .read(|conn| {
            Ok((
                conn.query_row(
                    "SELECT library_selected('lib_private', 'lib_default')",
                    [],
                    |r| r.get(0),
                )?,
                conn.query_row(
                    "SELECT library_selected('lib_default', 'lib_default')",
                    [],
                    |r| r.get(0),
                )?,
            ))
        })
        .unwrap();
    assert_eq!(sel_non_fallback, 0);
    assert_eq!(sel_fallback, 1);

    // 5. Updating admin preferences does NOT evict bob's cached session
    // Prime both sessions via /api/v1/auth/status
    for tok in [&owner_token, &bob_token] {
        let req = Request::builder()
            .method("GET")
            .uri("/api/v1/auth/status")
            .header(header::COOKIE, format!("{COOKIE}={tok}"))
            .body(Body::empty())
            .unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }
    state.session_cache.run_pending_tasks();
    assert!(state.session_cache.get(&owner_hash).is_some());
    assert!(state.session_cache.get(&bob_hash).is_some());

    let pref_req = Request::builder()
        .method("PUT")
        .uri("/api/v1/auth/preferences")
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::COOKIE, format!("{COOKIE}={owner_token}"))
        .body(Body::from(json!({ "language": "zh" }).to_string()))
        .unwrap();
    let pref_resp = app.clone().oneshot(pref_req).await.unwrap();
    assert_eq!(pref_resp.status(), StatusCode::OK);
    assert!(
        state.session_cache.get(&owner_hash).is_none(),
        "owner session must be invalidated after preference update"
    );
    assert!(
        state.session_cache.get(&bob_hash).is_some(),
        "bob session must remain cached when owner updates preferences"
    );
    let pref_json: Value = serde_json::from_slice(
        &axum::body::to_bytes(pref_resp.into_body(), 65536)
            .await
            .unwrap(),
    )
    .unwrap();
    for key in [
        "id",
        "username",
        "profile",
        "version",
        "display_name",
        "email",
        "enabled",
        "language",
    ] {
        assert!(
            pref_json.get(key).is_some(),
            "PUT /auth/preferences missing key {key}: {pref_json}"
        );
    }
    assert_eq!(pref_json["language"], "zh");

    // /auth/status matches Python keys (build, server, capabilities, language, user)
    let status_req = Request::builder()
        .method("GET")
        .uri("/api/v1/auth/status")
        .header(header::COOKIE, format!("{COOKIE}={owner_token}"))
        .body(Body::empty())
        .unwrap();
    let status_resp = app.clone().oneshot(status_req).await.unwrap();
    assert_eq!(status_resp.status(), StatusCode::OK);
    assert_eq!(
        status_resp
            .headers()
            .get(header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok()),
        Some("no-store")
    );
    let status_json: Value = serde_json::from_slice(
        &axum::body::to_bytes(status_resp.into_body(), 65536)
            .await
            .unwrap(),
    )
    .unwrap();
    for key in [
        "authenticated",
        "configured",
        "version",
        "build",
        "server",
        "language",
        "user",
        "capabilities",
    ] {
        assert!(
            status_json.get(key).is_some(),
            "GET /auth/status missing key {key}: {status_json}"
        );
    }
    for key in ["build_number", "commit_sha", "commit_time", "dirty"] {
        assert!(status_json["build"].get(key).is_some());
    }
    for key in ["instance_id", "name", "connection_policy"] {
        assert!(status_json["server"].get(key).is_some());
    }

    // /auth/login returns flat user object matching Python
    let login_req = Request::builder()
        .method("POST")
        .uri("/api/v1/auth/login")
        .header(header::CONTENT_TYPE, "application/json")
        .body(Body::from(
            json!({ "username": "bob", "password": "owner-password-1234" }).to_string(),
        ))
        .unwrap();
    let login_resp = app.clone().oneshot(login_req).await.unwrap();
    assert_eq!(login_resp.status(), StatusCode::OK);
    let login_json: Value = serde_json::from_slice(
        &axum::body::to_bytes(login_resp.into_body(), 65536)
            .await
            .unwrap(),
    )
    .unwrap();
    assert!(login_json.get("user").is_none());
    assert!(login_json.get("authenticated").is_none());
    for key in [
        "id",
        "username",
        "profile",
        "version",
        "display_name",
        "email",
        "enabled",
        "language",
    ] {
        assert!(login_json.get(key).is_some());
    }
}

#[test]
fn active_library_falls_back_to_home_library_matching_python() {
    let dir = tempfile::tempdir().unwrap();
    let cfg = Config::for_test(dir.path(), dir.path());
    let db = Db::open(cfg.db_path()).unwrap();

    db.write(|conn| {
        conn.execute(
            "INSERT INTO libraries(id, root, name, enabled, version, default_access, storage_mode, storage_backend)
             VALUES ('lib_disabled', '/m0', 'Disabled', 0, 1, 1, 'copy', 'local'),
                    ('lib_first', '/m1', 'First', 1, 1, 1, 'copy', 'local'),
                    ('lib_second', '/m2', 'Second', 1, 1, 0, 'copy', 'local')",
            [],
        )?;
        Ok(())
    })
    .unwrap();

    // Owner (allowed_libraries = None) with no selection -> first enabled library by rowid
    let owner_scope = SqlScope {
        user_id: "admin".to_string(),
        library_id: None,
        allowed_libraries: None,
    };
    let owner_active: Option<String> = db
        .read_scoped(&owner_scope, |conn| {
            Ok(conn.query_row("SELECT active_library()", [], |r| r.get(0))?)
        })
        .unwrap();
    assert_eq!(owner_active.as_deref(), Some("lib_first"));

    // Listener with only lib_second allowed and no selection -> lib_second
    let listener_scope = SqlScope {
        user_id: "u1".to_string(),
        library_id: None,
        allowed_libraries: Some(HashSet::from(["lib_second".to_string()])),
    };
    let listener_active: Option<String> = db
        .read_scoped(&listener_scope, |conn| {
            Ok(conn.query_row("SELECT active_library()", [], |r| r.get(0))?)
        })
        .unwrap();
    assert_eq!(listener_active.as_deref(), Some("lib_second"));

    // Listener with explicit selection -> selected library
    let selected_scope = SqlScope {
        user_id: "u1".to_string(),
        library_id: Some("lib_first".to_string()),
        allowed_libraries: Some(HashSet::from([
            "lib_first".to_string(),
            "lib_second".to_string(),
        ])),
    };
    let selected_active: Option<String> = db
        .read_scoped(&selected_scope, |conn| {
            Ok(conn.query_row("SELECT active_library()", [], |r| r.get(0))?)
        })
        .unwrap();
    assert_eq!(selected_active.as_deref(), Some("lib_first"));

    // Listener with no allowed libraries -> None
    let empty_scope = SqlScope {
        user_id: "u2".to_string(),
        library_id: None,
        allowed_libraries: Some(HashSet::new()),
    };
    let empty_active: Option<String> = db
        .read_scoped(&empty_scope, |conn| {
            Ok(conn.query_row("SELECT active_library()", [], |r| r.get(0))?)
        })
        .unwrap();
    assert_eq!(empty_active, None);
}
