//! Integration parity tests for playlists, smart playlists, favorites, and listening routes.

mod common;

use reqwest::Method;
use serde_json::{json, Value};
use uuid::Uuid;

use common::{keys, sorted, Harness, SeedTrack, TRACK_KEYS};

const PLAYLIST_KEYS: &[&str] = &[
    "id",
    "name",
    "kind",
    "definition",
    "version",
    "created_at",
    "updated_at",
    "track_count",
    "duration_ms",
    "cover_track_id",
];

fn assert_playlist_shape(value: &Value) {
    assert_eq!(keys(value), sorted(PLAYLIST_KEYS), "playlist: {value}");
    assert!(value["id"].is_string());
    assert!(value["name"].is_string());
    assert!(value["kind"].is_string());
    assert!(value["version"].is_i64());
    assert!(value["created_at"].is_string());
    assert!(value["updated_at"].is_string());
    assert!(value["track_count"].is_i64());
    assert!(value["duration_ms"].is_i64());
}

fn assert_track_shape(value: &Value) {
    assert_eq!(keys(value), sorted(TRACK_KEYS), "track: {value}");
    assert!(value["has_cover"].is_boolean());
    assert!(value["loved"].is_boolean());
    assert!(value["artists"].is_array());
    assert!(value["album_artists"].is_array());
    assert!(value["external_ids"].is_object());
}

#[tokio::test]
async fn favorites_and_listening_parity() {
    let h = Harness::start().await;
    let mut t1 = SeedTrack::new("t1", "Alpha", &["Artist A"], "Album 1");
    t1.duration_ms = 10_000;
    h.seed_track(&t1);
    let mut t2 = SeedTrack::new("t2", "Beta", &["Artist B"], "Album 1");
    t2.duration_ms = 20_000;
    h.seed_track(&t2);

    // Client header required on mutating routes (checked before body validation)
    let resp = h
        .call(
            &h.admin,
            Method::PUT,
            "/api/v1/tracks/t1/favorite",
            Some(json!({})),
            false,
        )
        .await;
    assert_eq!(resp.status, 403);
    assert_eq!(resp.body["detail"], "client_header_required");

    // Validation: strict bool, extra forbidden
    let resp = h
        .put("/api/v1/tracks/t1/favorite", json!({ "loved": 1 }))
        .await;
    assert_eq!(resp.status, 422);
    assert_eq!(resp.body["detail"][0]["type"], "bool_type");

    let resp = h
        .put(
            "/api/v1/tracks/t1/favorite",
            json!({ "loved": true, "extra": 1 }),
        )
        .await;
    assert_eq!(resp.status, 422);
    assert_eq!(resp.body["detail"][0]["type"], "extra_forbidden");

    // 404 unknown track
    let resp = h
        .put("/api/v1/tracks/nope/favorite", json!({ "loved": true }))
        .await;
    assert_eq!(resp.status, 404);
    assert_eq!(resp.body["detail"], "track_not_found");

    // Set favorite true -> exact keys, no loved_at
    let resp = h
        .put("/api/v1/tracks/t1/favorite", json!({ "loved": true }))
        .await;
    assert_eq!(resp.status, 200);
    assert_eq!(keys(&resp.body), sorted(&["track_id", "loved"]));
    assert_eq!(resp.body["track_id"], "t1");
    assert_eq!(resp.body["loved"], true);

    // GET /favorites/ids -> exact keys ["ids"]
    let resp = h.get("/api/v1/favorites/ids").await;
    assert_eq!(resp.status, 200);
    assert_eq!(keys(&resp.body), sorted(&["ids"]));
    assert_eq!(resp.body["ids"], json!(["t1"]));

    // Listening summary before any plays
    let resp = h.get("/api/v1/listening/summary").await;
    assert_eq!(resp.status, 200);
    assert_eq!(
        keys(&resp.body),
        sorted(&[
            "play_count",
            "listened_ms",
            "tracks_played",
            "favorites",
            "last_played_at"
        ])
    );
    assert_eq!(resp.body["play_count"], 0);
    assert_eq!(resp.body["listened_ms"], 0);
    assert_eq!(resp.body["tracks_played"], 0);
    assert_eq!(resp.body["favorites"], 1);
    assert!(resp.body["last_played_at"].is_null());

    // Listening client header check
    let resp = h
        .call(
            &h.admin,
            Method::POST,
            "/api/v1/listening",
            Some(json!({})),
            false,
        )
        .await;
    assert_eq!(resp.status, 403);
    assert_eq!(resp.body["detail"], "client_header_required");

    // Listening validation errors
    let resp = h
        .post(
            "/api/v1/listening",
            json!({
                "session_id": "not-a-uuid",
                "track_id": "t1",
                "listened_ms": -1,
                "state": "invalid"
            }),
        )
        .await;
    assert_eq!(resp.status, 422);
    assert!(resp.body["detail"].as_array().unwrap().len() >= 3);

    // Record listening session (duration 10s, threshold 5s -> 6s counts as 1 play)
    let sid = Uuid::new_v4().to_string();
    let resp = h
        .post(
            "/api/v1/listening",
            json!({
                "session_id": sid,
                "track_id": "t1",
                "listened_ms": 6000,
                "state": "playing"
            }),
        )
        .await;
    assert_eq!(resp.status, 200, "listening: {}", resp.body);
    assert_eq!(
        keys(&resp.body),
        sorted(&["play_count", "listened_ms", "accepted_ms"])
    );
    assert_eq!(resp.body["play_count"], 1);
    assert_eq!(resp.body["accepted_ms"], 6000);
    assert_eq!(resp.body["listened_ms"], 6000);

    // Reusing session_id for a different track -> 409 listening_session_conflict
    let resp = h
        .post(
            "/api/v1/listening",
            json!({
                "session_id": sid,
                "track_id": "t2",
                "listened_ms": 1000
            }),
        )
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "listening_session_conflict");

    // Same session_id by another user -> 409 listening_session_conflict
    let listener = h.listener("bob").await;
    h.state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT OR IGNORE INTO user_library_access(user_id, library_id) VALUES ('bob', ?1)",
                rusqlite::params![h.lib_id],
            )?;
            Ok(())
        })
        .unwrap();
    let resp = h
        .call(
            &listener,
            Method::POST,
            "/api/v1/listening",
            Some(json!({
                "session_id": sid,
                "track_id": "t1",
                "listened_ms": 1000
            })),
            true,
        )
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "listening_session_conflict");

    // Summary reflects the play
    let resp = h.get("/api/v1/listening/summary").await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body["play_count"], 1);
    assert_eq!(resp.body["listened_ms"], 6000);
    assert_eq!(resp.body["tracks_played"], 1);
    assert_eq!(resp.body["favorites"], 1);
    assert!(resp.body["last_played_at"].is_string());

    // Unfavorite clears from /favorites/ids
    let resp = h
        .put("/api/v1/tracks/t1/favorite", json!({ "loved": false }))
        .await;
    assert_eq!(resp.status, 200);
    let resp = h.get("/api/v1/favorites/ids").await;
    assert_eq!(resp.body["ids"], json!([]));
}

#[tokio::test]
async fn playlists_crud_and_ordering_parity() {
    let h = Harness::start().await;
    h.seed_track(&SeedTrack::new("t1", "Song One", &["Artist A"], "Alb"));
    h.seed_track(&SeedTrack::new("t2", "Song Two", &["Artist B"], "Alb"));
    let mut missing = SeedTrack::new("t3", "Missing Song", &["Artist C"], "Alb");
    missing.status = "missing";
    h.seed_track(&missing);

    // Initial listing includes built-in favorites playlist
    let resp = h.get("/api/v1/playlists").await;
    assert_eq!(resp.status, 200);
    assert_eq!(
        keys(&resp.body),
        sorted(&["items", "total", "limit", "offset"])
    );
    assert_eq!(resp.body["total"], 1);
    let fav = &resp.body["items"][0];
    assert_playlist_shape(fav);
    assert_eq!(fav["kind"], "favorites");
    let fav_id = fav["id"].as_str().unwrap().to_string();

    // Pagination 422 bounds
    assert_eq!(h.get("/api/v1/playlists?limit=0").await.status, 422);
    assert_eq!(h.get("/api/v1/playlists?limit=101").await.status, 422);
    assert_eq!(h.get("/api/v1/playlists?offset=-1").await.status, 422);

    // Favorites playlist is readonly
    let resp = h
        .delete(&format!("/api/v1/playlists/{fav_id}?version=1"))
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "favorites_playlist_readonly");

    // Create requires client header
    let resp = h
        .call(
            &h.admin,
            Method::POST,
            "/api/v1/playlists",
            Some(json!({ "name": "No Header" })),
            false,
        )
        .await;
    assert_eq!(resp.status, 403);
    assert_eq!(resp.body["detail"], "client_header_required");

    // Create manual playlist -> 201
    let resp = h
        .post("/api/v1/playlists", json!({ "name": "  Roadtrip  " }))
        .await;
    assert_eq!(resp.status, 201, "create: {}", resp.body);
    assert_playlist_shape(&resp.body);
    assert_eq!(resp.body["name"], "Roadtrip");
    assert_eq!(resp.body["kind"], "manual");
    assert_eq!(resp.body["version"], 1);
    assert_eq!(resp.body["track_count"], 0);
    assert!(resp.body["definition"].is_null());
    let pl_id = resp.body["id"].as_str().unwrap().to_string();

    // Update with wrong version -> 409
    let resp = h
        .put(
            &format!("/api/v1/playlists/{pl_id}"),
            json!({ "name": "Renamed", "version": 9 }),
        )
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "playlist_version_conflict");

    // Update kind immutable -> 409
    let resp = h
        .put(
            &format!("/api/v1/playlists/{pl_id}"),
            json!({
                "name": "Renamed",
                "kind": "smart",
                "version": 1,
                "definition": { "all": [{ "is": { "loved": true } }] }
            }),
        )
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "playlist_kind_immutable");

    // Update succeeds -> version 2
    let resp = h
        .put(
            &format!("/api/v1/playlists/{pl_id}"),
            json!({ "name": "Renamed", "version": 1 }),
        )
        .await;
    assert_eq!(resp.status, 200);
    assert_playlist_shape(&resp.body);
    assert_eq!(resp.body["name"], "Renamed");
    assert_eq!(resp.body["version"], 2);

    // Append empty -> 422
    let resp = h
        .post(
            &format!("/api/v1/playlists/{pl_id}/tracks"),
            json!({ "version": 2, "track_ids": [] }),
        )
        .await;
    assert_eq!(resp.status, 422);

    // Append tracks -> version 3
    let resp = h
        .post(
            &format!("/api/v1/playlists/{pl_id}/tracks"),
            json!({ "version": 2, "track_ids": ["t1", "t2", "t1"] }),
        )
        .await;
    assert_eq!(resp.status, 200);
    assert_playlist_shape(&resp.body);
    assert_eq!(resp.body["version"], 3);
    assert_eq!(resp.body["track_count"], 2);

    // List tracks -> exact shape + TRACK_KEYS
    let resp = h.get(&format!("/api/v1/playlists/{pl_id}/tracks")).await;
    assert_eq!(resp.status, 200);
    assert_eq!(
        keys(&resp.body),
        sorted(&["items", "total", "limit", "offset"])
    );
    let items = resp.body["items"].as_array().unwrap();
    assert_eq!(items.len(), 2);
    assert_eq!(items[0]["id"], "t1");
    assert_eq!(items[1]["id"], "t2");
    assert_track_shape(&items[0]);
    assert_track_shape(&items[1]);

    // Move track -> version 4
    let resp = h
        .post(
            &format!("/api/v1/playlists/{pl_id}/move"),
            json!({ "version": 3, "track_id": "t2", "direction": -1 }),
        )
        .await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body["version"], 4);

    // Reorder conflict on duplicate
    let resp = h
        .put(
            &format!("/api/v1/playlists/{pl_id}/order"),
            json!({ "version": 4, "track_ids": ["t1", "t1"] }),
        )
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "playlist_order_conflict");

    // Reorder succeeds -> version 5
    let resp = h
        .put(
            &format!("/api/v1/playlists/{pl_id}/order"),
            json!({ "version": 4, "track_ids": ["t1", "t2"] }),
        )
        .await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body["version"], 5);

    // Remove track without version -> 422
    assert_eq!(
        h.delete(&format!("/api/v1/playlists/{pl_id}/tracks/t1"))
            .await
            .status,
        422
    );

    // Remove track -> version 6
    let resp = h
        .delete(&format!("/api/v1/playlists/{pl_id}/tracks/t1?version=5"))
        .await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body["version"], 6);
    assert_eq!(resp.body["track_count"], 1);

    // Delete playlist -> 204 empty
    let resp = h
        .delete(&format!("/api/v1/playlists/{pl_id}?version=6"))
        .await;
    assert_eq!(resp.status, 204);
    assert!(resp.body.is_null());

    // Get deleted -> 404
    let resp = h.get(&format!("/api/v1/playlists/{pl_id}")).await;
    assert_eq!(resp.status, 404);
    assert_eq!(resp.body["detail"], "playlist_not_found");
}

#[tokio::test]
async fn smart_playlist_parity() {
    let h = Harness::start().await;
    let mut t1 = SeedTrack::new("s1", "Jazz Night", &["Miles"], "Kind of Blue");
    t1.extra = json!({ "genres": ["Jazz"], "release_date": "1959-08-17" });
    h.seed_track(&t1);
    let mut t2 = SeedTrack::new("s2", "Rock Anthem", &["Queen"], "A Night");
    t2.extra = json!({ "genres": ["Rock"], "release_date": "1975-11-21" });
    h.seed_track(&t2);

    // Manual with definition -> 422
    let resp = h
        .post(
            "/api/v1/playlists",
            json!({
                "name": "Bad",
                "kind": "manual",
                "definition": { "all": [{ "is": { "loved": true } }] }
            }),
        )
        .await;
    assert_eq!(resp.status, 422);

    // Create smart playlist matching Jazz or 1975
    let resp = h
        .post(
            "/api/v1/playlists",
            json!({
                "name": "Smart Classics",
                "kind": "smart",
                "definition": {
                    "any": [
                        { "is": { "genre": "jazz" } },
                        { "is": { "releaseYear": 1975 } }
                    ],
                    "sort": "title",
                    "order": "asc",
                    "limit": 10
                }
            }),
        )
        .await;
    assert_eq!(resp.status, 201, "smart create: {}", resp.body);
    assert_playlist_shape(&resp.body);
    assert_eq!(resp.body["kind"], "smart");
    assert_eq!(resp.body["track_count"], 2);
    let smart_id = resp.body["id"].as_str().unwrap().to_string();

    // Appending tracks to smart playlist -> 409
    let resp = h
        .post(
            &format!("/api/v1/playlists/{smart_id}/tracks"),
            json!({ "version": 1, "track_ids": ["s1"] }),
        )
        .await;
    assert_eq!(resp.status, 409);
    assert_eq!(resp.body["detail"], "smart_playlist_tracks_readonly");

    // Tracks match and emit full TRACK_KEYS
    let resp = h.get(&format!("/api/v1/playlists/{smart_id}/tracks")).await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body["total"], 2);
    assert_eq!(resp.body["items"][0]["id"], "s1");
    assert_eq!(resp.body["items"][1]["id"], "s2");
    assert_track_shape(&resp.body["items"][0]);

    // Delete smart playlist -> 204
    let resp = h
        .delete(&format!("/api/v1/playlists/{smart_id}?version=1"))
        .await;
    assert_eq!(resp.status, 204);
}
