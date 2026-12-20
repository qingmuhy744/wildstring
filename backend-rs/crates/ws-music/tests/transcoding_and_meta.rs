mod common;

use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::process::Command;

use reqwest::Method;
use rusqlite::params;
use serde_json::json;

use common::Harness;

fn generate_flac(path: &Path) {
    let status = Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-y",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=2",
            "-c:a",
            "flac",
            "-ar",
            "44100",
            "-ac",
            "2",
        ])
        .arg(path)
        .status()
        .expect("ffmpeg must be installed");
    assert!(status.success(), "failed to generate flac");
}

fn seed_real_flac(h: &Harness, id: &str, rel_path: &str, album_id: &str) {
    let music_dir: String = h
        .state
        .db
        .read(|conn| {
            conn.query_row(
                "SELECT root FROM libraries WHERE id = ?1",
                params![h.lib_id],
                |r| r.get(0),
            )
            .map_err(Into::into)
        })
        .unwrap();
    let full = Path::new(&music_dir).join(rel_path);
    if let Some(parent) = full.parent() {
        std::fs::create_dir_all(parent).unwrap();
    }
    generate_flac(&full);
    let meta = std::fs::metadata(&full).unwrap();
    let size = meta.len() as i64;
    let mtime_ns = meta.mtime() * 1_000_000_000 + meta.mtime_nsec();
    let obs = json!({
        "title": id,
        "artists": ["Test Artist"],
        "album": "Test Album",
        "album_artists": ["Test Artist"],
        "track_number": 1,
        "disc_number": 1,
        "genres": ["Pop"],
        "tags": []
    });
    h.state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO tracks(
                    id, library_id, path, title, title_source, artists, album, album_artists,
                    track_number, disc_number, duration_ms, format, sample_rate, channels,
                    has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album_id,
                    added_at, extra, title_sort
                ) VALUES (?1, ?2, ?3, ?4, 'tags', '[\"Test Artist\"]', 'Test Album', '[\"Test Artist\"]',
                          1, 1, 2000, 'flac', 44100, 2, 0, ?5, ?6, 'available', 'run-1', ?7, ?8,
                          '2025-01-02T00:00:00+00:00', '{}', ?4)",
                params![
                    id,
                    h.lib_id,
                    rel_path,
                    id,
                    size,
                    mtime_ns,
                    id.to_lowercase(),
                    album_id
                ],
            )?;
            conn.execute(
                "INSERT INTO track_metadata(track_id, observed, overrides, version)
                 VALUES (?1, ?2, '{}', 1)",
                params![id, obs.to_string()],
            )?;
            Ok(())
        })
        .unwrap();
}

#[tokio::test]
async fn transcoding_overview_settings_stream_cache_and_clear() {
    let h = Harness::start().await;
    let listener = h.listener("bob").await;
    seed_real_flac(&h, "tr-flac-1", "Artist/Album/01.flac", "alb-tx-1");

    // Overview permissions
    let r_unauth = h
        .call(
            &listener,
            Method::GET,
            "/api/v1/manage/transcoding",
            None,
            true,
        )
        .await;
    assert_eq!(r_unauth.status, 403);

    let ov = h.get("/api/v1/manage/transcoding").await;
    assert_eq!(ov.status, 200);
    for key in [
        "retention_days",
        "max_size_mb",
        "max_concurrent",
        "version",
        "cache_bytes",
        "cache_entries",
        "active_jobs",
        "ffmpeg_available",
    ] {
        assert!(ov.body.get(key).is_some(), "missing key {key}: {}", ov.body);
    }
    let version = ov.body["version"].as_i64().unwrap();

    // Missing client header -> 403
    let r_nc = h
        .call(
            &h.admin,
            Method::PUT,
            "/api/v1/manage/transcoding",
            Some(json!({
                "version": version,
                "retention_days": 5,
                "max_size_mb": 256,
                "max_concurrent": 2
            })),
            false,
        )
        .await;
    assert_eq!(r_nc.status, 403);
    assert_eq!(r_nc.body["detail"], "client_header_required");

    // Extra field -> 422
    let r_extra = h
        .put(
            "/api/v1/manage/transcoding",
            json!({
                "version": version,
                "retention_days": 5,
                "max_size_mb": 256,
                "max_concurrent": 2,
                "extra": 1
            }),
        )
        .await;
    assert_eq!(r_extra.status, 422);

    // Valid update
    let r_put = h
        .put(
            "/api/v1/manage/transcoding",
            json!({
                "version": version,
                "retention_days": 5,
                "max_size_mb": 256,
                "max_concurrent": 2
            }),
        )
        .await;
    assert_eq!(r_put.status, 200);
    assert_eq!(r_put.body["retention_days"], 5);
    assert_eq!(r_put.body["version"], version + 1);

    // Stale version -> 409
    let r_conflict = h
        .put(
            "/api/v1/manage/transcoding",
            json!({
                "version": version,
                "retention_days": 6,
                "max_size_mb": 256,
                "max_concurrent": 2
            }),
        )
        .await;
    assert_eq!(r_conflict.status, 409);
    assert_eq!(r_conflict.body["detail"], "settings_version_conflict");

    // Invalid params -> 422
    let r_bad = h
        .get("/api/v1/tracks/tr-flac-1/playback?format=aac&bitrate_kbps=99")
        .await;
    assert_eq!(r_bad.status, 422);
    assert_eq!(r_bad.body["detail"], "invalid_transcoding_parameters");

    // Playback plan before transcoding -> cache miss
    let plan1 = h
        .get("/api/v1/tracks/tr-flac-1/playback?format=aac&bitrate_kbps=128")
        .await;
    assert_eq!(plan1.status, 200);
    assert_eq!(plan1.body["mode"], "transcode");
    assert_eq!(plan1.body["reason"], "lossless_to_aac");
    assert_eq!(plan1.body["cache_state"], "miss");
    assert_eq!(plan1.body["output"]["codec"], "aac");
    assert_eq!(plan1.body["output"]["bitrate_kbps"], 128);

    // Stream transcoded AAC (first request encodes and caches)
    let client = reqwest::Client::new();
    let res1 = h
        .admin
        .get(format!(
            "{}/api/v1/tracks/tr-flac-1/stream?format=aac&bitrate_kbps=128",
            h.base
        ))
        .send()
        .await
        .unwrap();
    assert_eq!(res1.status().as_u16(), 200);
    assert_eq!(
        res1.headers().get("x-wildstring-playback").unwrap(),
        "transcode"
    );
    assert_eq!(res1.headers().get("x-wildstring-codec").unwrap(), "aac");
    assert_eq!(res1.headers().get("content-type").unwrap(), "audio/mp4");
    let bytes1 = res1.bytes().await.unwrap();
    assert!(bytes1.len() > 1024);

    // Wait briefly for the encoder task to finalize and commit to DB cache
    let mut cached = false;
    for _ in 0..50 {
        let plan2 = h
            .get("/api/v1/tracks/tr-flac-1/playback?format=aac&bitrate_kbps=128")
            .await;
        if plan2.body["cache_state"] == "hit" {
            cached = true;
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    assert!(cached, "expected transcoding cache hit after streaming");

    // Second stream request should hit cache
    let res2 = h
        .admin
        .get(format!(
            "{}/api/v1/tracks/tr-flac-1/stream?format=aac&bitrate_kbps=128",
            h.base
        ))
        .send()
        .await
        .unwrap();
    assert_eq!(res2.status().as_u16(), 200);
    assert_eq!(res2.headers().get("x-wildstring-cache").unwrap(), "hit");
    let _ = client;

    // Clear cache bumps generation and removes entries
    let clear = h.delete("/api/v1/manage/transcoding/cache").await;
    assert_eq!(clear.status, 200);
    assert_eq!(clear.body["removed"], 1);
    assert!(clear.body["freed_bytes"].as_i64().unwrap() > 1024);
    assert_eq!(clear.body["cache"]["cache_entries"], 0);
}

#[tokio::test]
async fn metadata_folders_and_albums_and_release_lock_and_no_online_lyrics() {
    let h = Harness::start().await;
    let listener = h.listener("alice").await;
    let alb_id =
        ws_music::helpers::make_album_id(&h.lib_id, "Test Album", &["Test Artist".to_string()]);
    seed_real_flac(&h, "tr-meta-1", "FolderA/01.flac", &alb_id);

    // GET /manage/metadata/folders (list)
    let r_forbid = h
        .call(
            &listener,
            Method::GET,
            "/api/v1/manage/metadata/folders",
            None,
            true,
        )
        .await;
    assert_eq!(r_forbid.status, 403);
    assert_eq!(r_forbid.body["detail"], "permission_required");

    let list = h.get("/api/v1/manage/metadata/folders").await;
    assert_eq!(list.status, 200);
    assert_eq!(list.body["total"], 1);
    assert_eq!(list.body["items"][0]["folder"], "FolderA");
    assert_eq!(list.body["items"][0]["track_count"], 1);
    assert!(list.body["items"][0].get("tracks").is_none());

    // GET /manage/metadata/folders?folder=FolderA (detail)
    let detail = h
        .get("/api/v1/manage/metadata/folders?folder=FolderA")
        .await;
    assert_eq!(detail.status, 200);
    assert_eq!(detail.body["tracks"][0]["track_id"], "tr-meta-1");
    assert_eq!(detail.body["tracks"][0]["metadata_version"], 1);

    // PUT /manage/metadata/folders
    let put_f = h
        .put(
            "/api/v1/manage/metadata/folders",
            json!({
                "folder": "FolderA",
                "tracks": [{"track_id": "tr-meta-1", "version": 1}],
                "overrides": {"label": "Indies"}
            }),
        )
        .await;
    assert_eq!(put_f.status, 200);
    assert_eq!(put_f.body["folder"], "FolderA");
    assert_eq!(put_f.body["updated"], 1);

    // PUT with stale version -> 409
    let put_f_stale = h
        .put(
            "/api/v1/manage/metadata/folders",
            json!({
                "folder": "FolderA",
                "tracks": [{"track_id": "tr-meta-1", "version": 1}],
                "overrides": {"label": "Other"}
            }),
        )
        .await;
    assert_eq!(put_f_stale.status, 409);
    assert_eq!(put_f_stale.body["detail"], "metadata_version_conflict");

    // GET /manage/metadata/albums?album_id=<alb_id>
    let alb = h
        .get(&format!("/api/v1/manage/metadata/albums?album_id={alb_id}"))
        .await;
    assert_eq!(alb.status, 200);
    for key in [
        "album_id",
        "membership",
        "cover_version",
        "primary_title",
        "primary_artists",
        "cover_track_id",
        "has_custom_cover",
        "release_date",
        "original_date",
        "label",
        "catalog_number",
        "disc_total",
        "discs",
        "genres",
        "description",
        "album_metadata_version",
        "tracks",
        "album_variants",
        "album_artist_variants",
        "warning",
    ] {
        assert!(alb.body.get(key).is_some(), "missing album key {key}");
    }
    assert_eq!(alb.body["label"], "Indies");
    assert_eq!(alb.body["album_metadata_version"], 0);

    // PUT /manage/metadata/albums (update description)
    let put_a = h
        .put(
            "/api/v1/manage/metadata/albums",
            json!({
                "album_id": alb_id,
                "album_description": "Great record",
                "album_metadata_version": 0
            }),
        )
        .await;
    assert_eq!(put_a.status, 200);
    assert_eq!(put_a.body["album_id"], alb_id);

    let alb2 = h
        .get(&format!("/api/v1/manage/metadata/albums?album_id={alb_id}"))
        .await;
    assert_eq!(alb2.body["description"], "Great record");
    assert_eq!(alb2.body["album_metadata_version"], 1);

    // DELETE release-lock includes cleared: true
    let del_lock = h
        .delete(&format!("/api/v1/manage/albums/{alb_id}/release-lock"))
        .await;
    assert_eq!(del_lock.status, 200);
    assert_eq!(del_lock.body["cleared"], true);

    // online-lyrics must NOT be served by ws-music (owned by ws-providers)
    let ol = h.get("/api/v1/manage/tracks/tr-meta-1/online-lyrics").await;
    assert_eq!(ol.status, 404);
}
