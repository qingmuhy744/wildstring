mod common;

use common::{keys, sorted, Harness, SeedTrack, TRACK_KEYS};
use reqwest::Method;
use rusqlite::params;
use serde_json::json;
use uuid::Uuid;

const PREFS_KEYS: &[&str] = &[
    "version",
    "use_ai",
    "use_lastfm",
    "count",
    "connection_id",
    "sources",
    "lastfm_tags",
    "external_enabled",
    "external_refresh_days",
    "external_sources",
    "external_use_ai",
    "external_call_limit",
    "daily_enabled",
    "daily_time",
];

const DAILY_KEYS: &[&str] = &[
    "id",
    "date",
    "items",
    "engine",
    "connection_id",
    "source_status",
    "warnings",
    "degraded",
    "generated_at",
];

const DAILY_ITEM_KEYS: &[&str] = &["track", "reason", "source_ids", "signals"];

const RANKINGS_KEYS: &[&str] = &[
    "items",
    "total",
    "limit",
    "offset",
    "scope",
    "period",
    "metric",
    "generated_at",
    "evidence",
];

const RANKING_ITEM_KEYS: &[&str] = &["rank", "track", "play_count", "listened_ms", "reason"];

fn assert_private_headers(headers: &reqwest::header::HeaderMap) {
    assert_eq!(
        headers.get("cache-control").and_then(|v| v.to_str().ok()),
        Some("private, no-store")
    );
    assert_eq!(
        headers.get("vary").and_then(|v| v.to_str().ok()),
        Some("Cookie")
    );
}

#[tokio::test]
async fn preferences_crud_validation_and_conflicts() {
    let h = Harness::start().await;

    let r = h.get("/api/v1/recommendations/preferences").await;
    assert_eq!(r.status, 200);
    assert_private_headers(&r.headers);
    assert_eq!(keys(&r.body), sorted(PREFS_KEYS));
    assert_eq!(r.body["version"], 1);
    assert_eq!(r.body["connection_id"], "local");
    assert_eq!(r.body["count"], 20);
    assert_eq!(r.body["use_ai"], false);
    assert_eq!(r.body["use_lastfm"], false);

    // Missing client header -> 403 BEFORE body validation
    let r = h
        .call(
            &h.admin,
            Method::PUT,
            "/api/v1/recommendations/preferences",
            Some(json!({"bad": true})),
            false,
        )
        .await;
    assert_eq!(r.status, 403);
    assert_private_headers(&r.headers);
    assert_eq!(r.body["detail"], "client_header_required");

    // Extra field & strict type errors -> 422 pydantic list
    let r = h
        .put(
            "/api/v1/recommendations/preferences",
            json!({"version": "1", "unknown_field": 1}),
        )
        .await;
    assert_eq!(r.status, 422);
    assert_private_headers(&r.headers);
    let errs = r.body["detail"].as_array().unwrap();
    assert!(errs
        .iter()
        .any(|e| e["type"] == "extra_forbidden" && e["loc"] == json!(["body", "unknown_field"])));
    assert!(errs
        .iter()
        .any(|e| e["type"] == "int_type" && e["loc"] == json!(["body", "version"])));

    // use_ai without connection_id -> 422 ai_connection_required
    let r = h
        .put(
            "/api/v1/recommendations/preferences",
            json!({"version": 1, "use_ai": true}),
        )
        .await;
    assert_eq!(r.status, 422);
    assert_eq!(r.body["detail"], "ai_connection_required");

    // Non-local connection_id -> 503 agent_platform_unavailable
    let r = h
        .put(
            "/api/v1/recommendations/preferences",
            json!({"version": 1, "connection_id": "openai-1"}),
        )
        .await;
    assert_eq!(r.status, 503);
    assert_eq!(r.body["detail"], "agent_platform_unavailable");

    // Valid update bumps version
    let r = h
        .put(
            "/api/v1/recommendations/preferences",
            json!({"version": 1, "count": 10, "use_lastfm": true, "daily_enabled": true, "daily_time": "08:30"}),
        )
        .await;
    assert_eq!(r.status, 200);
    assert_eq!(keys(&r.body), sorted(PREFS_KEYS));
    assert_eq!(r.body["version"], 2);
    assert_eq!(r.body["count"], 10);
    assert_eq!(r.body["use_lastfm"], true);
    assert_eq!(r.body["daily_enabled"], true);
    assert_eq!(r.body["daily_time"], "08:30");
    assert!(r.body["sources"]
        .as_array()
        .unwrap()
        .contains(&json!("lastfm_similar")));

    // Stale version -> 409 recommendation_version_conflict
    let r = h
        .put(
            "/api/v1/recommendations/preferences",
            json!({"version": 1, "count": 5}),
        )
        .await;
    assert_eq!(r.status, 409);
    assert_eq!(r.body["detail"], "recommendation_version_conflict");
}

#[tokio::test]
async fn daily_cached_refresh_and_feedback() {
    let h = Harness::start().await;
    h.seed_track(&SeedTrack::new("t1", "Alpha", &["Artist A"], "Album 1"));
    h.seed_track(&SeedTrack::new("t2", "Beta", &["Artist B"], "Album 2"));
    h.seed_track(&SeedTrack::new("t3", "Gamma", &["Artist C"], "Album 3"));

    // Cached empty -> 204
    let r = h.get("/api/v1/recommendations/daily/cached").await;
    assert_eq!(r.status, 204);
    assert_private_headers(&r.headers);

    // First daily generates a batch
    let r1 = h.get("/api/v1/recommendations/daily").await;
    assert_eq!(r1.status, 200);
    assert_private_headers(&r1.headers);
    assert_eq!(keys(&r1.body), sorted(DAILY_KEYS));
    assert_eq!(r1.body["engine"], "local");
    assert_eq!(r1.body["connection_id"], "local");
    assert_eq!(r1.body["degraded"], false);
    let items1 = r1.body["items"].as_array().unwrap();
    assert_eq!(items1.len(), 3);
    assert_eq!(keys(&items1[0]), sorted(DAILY_ITEM_KEYS));
    assert_eq!(keys(&items1[0]["track"]), sorted(TRACK_KEYS));

    // Second daily on the same day returns the same batch id
    let r2 = h.get("/api/v1/recommendations/daily").await;
    assert_eq!(r2.status, 200);
    assert_eq!(r2.body["id"], r1.body["id"]);

    // Cached now returns the same batch
    let rc = h.get("/api/v1/recommendations/daily/cached").await;
    assert_eq!(rc.status, 200);
    assert_eq!(rc.body["id"], r1.body["id"]);

    // Refresh requires client header
    let rf = h
        .call(
            &h.admin,
            Method::POST,
            "/api/v1/recommendations/daily/refresh",
            None,
            false,
        )
        .await;
    assert_eq!(rf.status, 403);
    assert_eq!(rf.body["detail"], "client_header_required");

    // Refresh with empty body generates a new batch id and bumps generation
    let rr = h
        .call(
            &h.admin,
            Method::POST,
            "/api/v1/recommendations/daily/refresh",
            None,
            true,
        )
        .await;
    assert_eq!(rr.status, 200);
    assert_private_headers(&rr.headers);
    assert_ne!(rr.body["id"], r1.body["id"]);
    let generation: i64 = h
        .state
        .db
        .read(|conn| {
            Ok(conn.query_row(
                "SELECT generation FROM recommendation_daily WHERE user_id='admin' AND library_id=?1",
                params![h.lib_id],
                |r| r.get(0),
            )?)
        })
        .unwrap();
    assert_eq!(generation, 1);

    // Refresh with non-local source marks it unavailable/provider_disabled & degraded=true
    let rs = h
        .post(
            "/api/v1/recommendations/daily/refresh",
            json!({"sources": ["personal", "lastfm_charts"]}),
        )
        .await;
    assert_eq!(rs.status, 200);
    assert_eq!(rs.body["degraded"], true);
    assert!(rs.body["warnings"]
        .as_array()
        .unwrap()
        .iter()
        .any(|w| w["source"] == "lastfm_charts" && w["code"] == "provider_disabled"));
    assert!(rs.body["source_status"]
        .as_array()
        .unwrap()
        .iter()
        .any(|s| s["id"] == "lastfm_charts"
            && s["status"] == "unavailable"
            && s["error_code"] == "provider_disabled"));

    // Refresh with non-local connection_id -> 503 agent_platform_unavailable
    let rai = h
        .post(
            "/api/v1/recommendations/daily/refresh",
            json!({"connection_id": "conn-1"}),
        )
        .await;
    assert_eq!(rai.status, 503);
    assert_eq!(rai.body["detail"], "agent_platform_unavailable");

    // Feedback: missing client header -> 403
    let ev = Uuid::new_v4().to_string();
    let fb = h
        .call(
            &h.admin,
            Method::POST,
            "/api/v1/recommendations/feedback",
            Some(json!({"event_id": ev, "track_id": "t1", "action": "dismiss_track"})),
            false,
        )
        .await;
    assert_eq!(fb.status, 403);

    // Feedback: missing track -> 404
    let fb_nf = h
        .post(
            "/api/v1/recommendations/feedback",
            json!({"event_id": Uuid::new_v4().to_string(), "track_id": "missing", "action": "accept"}),
        )
        .await;
    assert_eq!(fb_nf.status, 404);
    assert_eq!(fb_nf.body["detail"], "track_not_found");

    // Feedback: first insert -> duplicate:false
    let fb1 = h
        .post(
            "/api/v1/recommendations/feedback",
            json!({"event_id": ev, "track_id": "t1", "action": "dismiss_track"}),
        )
        .await;
    assert_eq!(fb1.status, 200);
    assert_private_headers(&fb1.headers);
    assert_eq!(fb1.body, json!({"ok": true, "duplicate": false}));

    // Feedback: repeat same event -> duplicate:true
    let fb2 = h
        .post(
            "/api/v1/recommendations/feedback",
            json!({"event_id": ev, "track_id": "t1", "action": "dismiss_track"}),
        )
        .await;
    assert_eq!(fb2.status, 200);
    assert_eq!(fb2.body, json!({"ok": true, "duplicate": true}));

    // Feedback: same event_id with different action -> 409 recommendation_event_conflict
    let fb_c = h
        .post(
            "/api/v1/recommendations/feedback",
            json!({"event_id": ev, "track_id": "t1", "action": "skip"}),
        )
        .await;
    assert_eq!(fb_c.status, 409);
    assert_eq!(fb_c.body["detail"], "recommendation_event_conflict");

    // Dismissed track is removed from materialized cached daily
    let rc2 = h.get("/api/v1/recommendations/daily/cached").await;
    assert_eq!(rc2.status, 200);
    assert!(rc2.body["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|i| i["track"]["id"] != "t1"));
}

#[tokio::test]
async fn rankings_bounds_scopes_and_drops_path() {
    let h = Harness::start().await;
    h.seed_track(&SeedTrack::new("t1", "Alpha", &["Artist A"], "Album 1"));
    h.seed_track(&SeedTrack::new("t2", "Beta", &["Artist B"], "Album 2"));
    let _listener = h.listener("bob").await;

    let now = chrono::Utc::now().timestamp() as f64;
    h.state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO user_track_state(user_id, track_id, loved, play_count, listened_ms) VALUES ('admin', 't1', 0, 5, 50000)",
                [],
            )?;
            conn.execute(
                "INSERT INTO listening_sessions(id, track_id, started_at, reported_ms, counted, user_id) VALUES ('s1', 't1', ?1, 20000, 2, 'admin')",
                params![now - 100.0],
            )?;
            conn.execute(
                "INSERT INTO listening_sessions(id, track_id, started_at, reported_ms, counted, user_id) VALUES ('s2', 't2', ?1, 80000, 1, 'bob')",
                params![now - 100.0],
            )?;
            Ok(())
        })
        .unwrap();

    // Invalid bounds -> 422 pydantic list
    let r = h
        .get("/api/v1/recommendations/rankings?limit=0&offset=-1&scope=bad")
        .await;
    assert_eq!(r.status, 422);
    assert_private_headers(&r.headers);
    let errs = r.body["detail"].as_array().unwrap();
    assert_eq!(errs.len(), 3);

    // Personal 30d plays -> only admin's t1, no path
    let r = h
        .get("/api/v1/recommendations/rankings?scope=personal&period=30d&metric=plays")
        .await;
    assert_eq!(r.status, 200);
    assert_private_headers(&r.headers);
    assert_eq!(keys(&r.body), sorted(RANKINGS_KEYS));
    assert_eq!(r.body["total"], 1);
    assert_eq!(r.body["evidence"], "server_session_start_window");
    let item = &r.body["items"][0];
    assert_eq!(keys(item), sorted(RANKING_ITEM_KEYS));
    assert_eq!(item["rank"], 1);
    assert_eq!(item["track"]["id"], "t1");
    assert_eq!(item["play_count"], 2);
    assert!(item["track"].get("path").is_none());
    let mut track_keys_no_path: Vec<&str> = TRACK_KEYS
        .iter()
        .copied()
        .filter(|k| *k != "path")
        .collect();
    track_keys_no_path.sort();
    assert_eq!(keys(&item["track"]), sorted(&track_keys_no_path));

    // Community 30d listened_ms -> t2 (80000) before t1 (20000)
    let r = h
        .get("/api/v1/recommendations/rankings?scope=community&period=30d&metric=listened_ms")
        .await;
    assert_eq!(r.status, 200);
    assert_eq!(r.body["total"], 2);
    assert_eq!(r.body["items"][0]["track"]["id"], "t2");
    assert_eq!(r.body["items"][1]["track"]["id"], "t1");

    // All time evidence uses user_track_state
    let r = h
        .get("/api/v1/recommendations/rankings?scope=personal&period=all&metric=plays")
        .await;
    assert_eq!(r.status, 200);
    assert_eq!(r.body["evidence"], "all_time_aggregate");
    assert_eq!(r.body["items"][0]["play_count"], 5);
}
