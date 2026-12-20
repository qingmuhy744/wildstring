//! Response-field, status-code and validation parity tests for catalog routes
//! (`/tracks*`, `/albums*`, `/artists*`, `/browse-index`, `/tracks/{id}/lyrics`, `/tracks/{id}/file-info`).

mod common;

use std::collections::BTreeSet;

use common::{Harness, SeedTrack};
use rusqlite::params;
use serde_json::{json, Value};

use ws_core::browse_keys::BROWSE_KEYS;
use ws_music::helpers::sync_track_credits;

const TRACK_KEYS: &[&str] = &[
    "id",
    "library_id",
    "album_id",
    "path",
    "title",
    "title_source",
    "artists",
    "album",
    "album_artists",
    "track_number",
    "disc_number",
    "duration_ms",
    "format",
    "sample_rate",
    "channels",
    "has_cover",
    "size_bytes",
    "status",
    "loved",
    "play_count",
    "listened_ms",
    "last_played_at",
    "added_at",
    "artist_credit",
    "album_artist_credit",
    "composers",
    "lyricists",
    "arrangers",
    "vocalists",
    "genres",
    "track_total",
    "disc_total",
    "release_date",
    "original_date",
    "external_ids",
    "label",
    "catalog_number",
    "description",
    "tags",
];

const ALBUM_KEYS: &[&str] = &[
    "id",
    "library_id",
    "title",
    "artists",
    "track_count",
    "duration_ms",
    "cover_track_id",
    "added_at",
    "release_date",
    "label",
    "genres",
    "tags",
];

const ALBUM_DETAIL_KEYS: &[&str] = &[
    "id",
    "library_id",
    "title",
    "artists",
    "track_count",
    "duration_ms",
    "cover_track_id",
    "added_at",
    "release_date",
    "label",
    "genres",
    "tags",
    "description",
    "metadata_version",
];

const ARTIST_KEYS: &[&str] = &[
    "id",
    "name",
    "track_count",
    "album_count",
    "duration_ms",
    "cover_track_id",
];

const FILE_INFO_KEYS: &[&str] = &[
    "track_id",
    "title",
    "path",
    "source_path",
    "source_filename",
    "library_root",
    "full_path",
    "absolute_path",
    "file_exists",
    "size_bytes",
    "format",
    "sample_rate",
    "channels",
    "duration_ms",
    "mtime_ns",
    "suggested_path",
    "in_sync",
];

fn key_set(v: &Value) -> BTreeSet<String> {
    v.as_object()
        .expect("expected JSON object")
        .keys()
        .cloned()
        .collect()
}

fn expected(keys: &[&str]) -> BTreeSet<String> {
    keys.iter().map(|s| s.to_string()).collect()
}

async fn setup_catalog() -> (Harness, String, String) {
    let h = Harness::start().await;
    let mut t1 = SeedTrack::new("t1", "Alpha", &["Artist A"], "Album One");
    t1.extra = json!({
        "artist_credit": "Artist A",
        "album_artist_credit": "Artist A",
        "composers": ["Comp A"],
        "lyricists": [],
        "arrangers": [],
        "vocalists": ["Artist A"],
        "genres": ["Rock"],
        "track_total": 2,
        "disc_total": 1,
        "release_date": "2024-01-01",
        "original_date": "2024-01-01",
        "label": "Label X",
        "catalog_number": "CAT-01",
        "external_ids": {},
        "description": "first track",
        "tags": ["favorite"]
    });
    h.seed_track(&t1);

    let mut t2 = SeedTrack::new("t2", "Beta", &["Artist A"], "Album One");
    t2.extra = json!({
        "genres": ["Pop"],
        "label": "Label X",
        "release_date": "2024-01-02",
        "tags": ["chill"]
    });
    h.seed_track(&t2);

    let t3 = SeedTrack::new("t3", "Gamma", &["Artist B"], "Album Two");
    h.seed_track(&t3);

    h.state
        .db
        .write(|conn| {
            conn.execute(
                "UPDATE tracks SET track_number = 2, disc_number = 2, title_group = 'B', album_group = 'A' WHERE id = 't2'",
                [],
            )?;
            conn.execute(
                "UPDATE tracks SET title_group = 'A', album_group = 'A' WHERE id = 't1'",
                [],
            )?;
            conn.execute(
                "UPDATE tracks SET title_group = 'G', album_group = 'A' WHERE id = 't3'",
                [],
            )?;
            conn.execute(
                "INSERT INTO album_metadata(library_id, album_id, description, version, updated_at)
                 VALUES (?1, 'album-Album One', 'Album note', 3, '2025-01-01T00:00:00Z')",
                params![h.lib_id],
            )?;
            conn.execute(
                "INSERT INTO track_lyrics(track_id, text, version)
                 VALUES ('t1', '[00:01.00]Hello\n[00:02.50]World', 1)",
                [],
            )?;
            for id in ["t1", "t2", "t3"] {
                sync_track_credits(conn, id)?;
            }
            Ok(())
        })
        .unwrap();

    let artist_a_id = h
        .state
        .db
        .read(|conn| {
            Ok(conn.query_row(
                "SELECT id FROM people WHERE name = 'Artist A' LIMIT 1",
                [],
                |r| r.get::<_, String>(0),
            )?)
        })
        .unwrap();
    (h, "album-Album One".to_string(), artist_a_id)
}

#[tokio::test]
async fn tracks_albums_artists_browse_shapes_and_validation() {
    let (h, album_id, artist_a_id) = setup_catalog().await;

    // GET /api/v1/tracks
    let res = h.get("/api/v1/tracks?limit=10&offset=0").await;
    assert_eq!(res.status, 200);
    assert_eq!(
        key_set(&res.body),
        expected(&["items", "discs", "total", "limit", "offset"])
    );
    assert_eq!(res.body["total"], 3);
    assert_eq!(res.body["limit"], 10);
    assert_eq!(res.body["offset"], 0);
    assert_eq!(res.body["discs"], json!([]));
    let item = &res.body["items"][0];
    assert_eq!(key_set(item), expected(TRACK_KEYS));
    assert!(item["has_cover"].is_boolean());
    assert!(item["loved"].is_boolean());
    assert!(item["artists"].is_array());
    assert!(item["external_ids"].is_object());

    // GET /api/v1/tracks validation (422 pydantic error list)
    let bad = h.get("/api/v1/tracks?limit=999&offset=-1").await;
    assert_eq!(bad.status, 422);
    let errs = bad.body["detail"].as_array().expect("detail list");
    assert_eq!(errs.len(), 2);
    assert_eq!(errs[0]["type"], "less_than_equal");
    assert_eq!(errs[0]["loc"], json!(["query", "limit"]));
    assert_eq!(errs[1]["type"], "greater_than_equal");
    assert_eq!(errs[1]["loc"], json!(["query", "offset"]));

    // GET /api/v1/tracks/{id}
    let single = h.get("/api/v1/tracks/t1").await;
    assert_eq!(single.status, 200);
    assert_eq!(key_set(&single.body), expected(TRACK_KEYS));
    let missing = h.get("/api/v1/tracks/nope").await;
    assert_eq!(missing.status, 404);
    assert_eq!(missing.body["detail"], "track_not_found");

    // GET /api/v1/albums & detail & tracks (with disc summary)
    let albums = h.get("/api/v1/albums").await;
    assert_eq!(albums.status, 200);
    assert_eq!(
        key_set(&albums.body),
        expected(&["items", "total", "limit", "offset"])
    );
    assert_eq!(key_set(&albums.body["items"][0]), expected(ALBUM_KEYS));

    let detail = h.get(&format!("/api/v1/albums/{album_id}")).await;
    assert_eq!(detail.status, 200);
    assert_eq!(key_set(&detail.body), expected(ALBUM_DETAIL_KEYS));
    assert_eq!(detail.body["description"], "Album note");
    assert_eq!(detail.body["metadata_version"], 3);
    assert_eq!(detail.body["label"], "Label X");

    let atracks = h.get(&format!("/api/v1/albums/{album_id}/tracks")).await;
    assert_eq!(atracks.status, 200);
    assert_eq!(atracks.body["discs"].as_array().unwrap().len(), 2);
    assert_eq!(
        key_set(&atracks.body["discs"][0]),
        expected(&["number", "track_count", "duration_ms", "offset"])
    );

    // GET /api/v1/artists, detail, albums, tracks
    let artists = h.get("/api/v1/artists").await;
    assert_eq!(artists.status, 200);
    assert_eq!(
        key_set(&artists.body),
        expected(&["items", "total", "limit", "offset"])
    );
    assert_eq!(key_set(&artists.body["items"][0]), expected(ARTIST_KEYS));

    let a_detail = h.get(&format!("/api/v1/artists/{artist_a_id}")).await;
    assert_eq!(a_detail.status, 200);
    assert_eq!(key_set(&a_detail.body), expected(ARTIST_KEYS));
    assert_eq!(a_detail.body["track_count"], 2);
    assert_eq!(a_detail.body["album_count"], 1);

    let a_albums = h
        .get(&format!("/api/v1/artists/{artist_a_id}/albums"))
        .await;
    assert_eq!(a_albums.status, 200);
    assert_eq!(a_albums.body["total"], 1);

    let a_tracks = h
        .get(&format!(
            "/api/v1/artists/{artist_a_id}/tracks?role=vocalist"
        ))
        .await;
    assert_eq!(a_tracks.status, 200);
    assert_eq!(a_tracks.body["total"], 1);
    assert_eq!(a_tracks.body["items"][0]["id"], "t1");

    // GET /api/v1/browse-index
    let bi_missing = h.get("/api/v1/browse-index").await;
    assert_eq!(bi_missing.status, 422);
    assert_eq!(bi_missing.body["detail"][0]["type"], "missing");

    let bi_bad = h.get("/api/v1/browse-index?kind=tracks&album_id=x").await;
    assert_eq!(bi_bad.status, 400);
    assert_eq!(bi_bad.body["detail"], "browse_index_not_supported");

    let bi = h.get("/api/v1/browse-index?kind=tracks").await;
    assert_eq!(bi.status, 200);
    assert_eq!(key_set(&bi.body), expected(&["kind", "total", "groups"]));
    assert_eq!(bi.body["total"], 3);
    assert_eq!(
        bi.body["groups"].as_array().unwrap().len(),
        BROWSE_KEYS.len()
    );
    assert_eq!(
        key_set(&bi.body["groups"][0]),
        expected(&["key", "offset", "count"])
    );
}

#[tokio::test]
async fn lyrics_and_file_info_parity() {
    let (h, _, _) = setup_catalog().await;

    // Synced user lyrics
    let l1 = h.get("/api/v1/tracks/t1/lyrics").await;
    assert_eq!(l1.status, 200);
    assert_eq!(
        l1.headers
            .get("cache-control")
            .and_then(|v| v.to_str().ok()),
        Some("private, no-store")
    );
    assert_eq!(key_set(&l1.body), expected(&["kind", "source", "lines"]));
    assert_eq!(l1.body["kind"], "synced");
    assert_eq!(l1.body["source"], "user");
    assert_eq!(l1.body["lines"].as_array().unwrap().len(), 2);
    assert_eq!(l1.body["lines"][0]["time_ms"], 1000);
    assert_eq!(l1.body["lines"][0]["text"], "Hello");

    // No lyrics
    let l2 = h.get("/api/v1/tracks/t2/lyrics").await;
    assert_eq!(l2.status, 200);
    assert_eq!(
        l2.body,
        json!({"kind": "none", "source": null, "lines": []})
    );

    // File info: owner sees host paths
    let fi_owner = h.get("/api/v1/tracks/t1/file-info").await;
    assert_eq!(fi_owner.status, 200);
    assert_eq!(key_set(&fi_owner.body), expected(FILE_INFO_KEYS));
    assert!(fi_owner.body["library_root"].is_string());
    assert!(fi_owner.body["full_path"].is_string());
    assert!(fi_owner.body["suggested_path"]
        .as_str()
        .unwrap()
        .ends_with(".mp3"));
    assert_eq!(fi_owner.body["in_sync"], false);

    // File info: listener gets null host paths
    let listener = h.listener("l1").await;
    let fi_listener = h
        .call(
            &listener,
            reqwest::Method::GET,
            "/api/v1/tracks/t1/file-info",
            None,
            true,
        )
        .await;
    assert_eq!(fi_listener.status, 200);
    assert_eq!(key_set(&fi_listener.body), expected(FILE_INFO_KEYS));
    assert!(fi_listener.body["library_root"].is_null());
    assert!(fi_listener.body["full_path"].is_null());
    assert!(fi_listener.body["source_path"].is_null());
}
