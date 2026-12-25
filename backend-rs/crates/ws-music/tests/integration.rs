use std::path::Path;
use std::process::Command;
use std::time::Duration;

use axum::{http::header, Router};
use reqwest::header::{HeaderMap, HeaderValue, IF_NONE_MATCH, RANGE};
use serde_json::{json, Value};
use tempfile::TempDir;
use tokio::net::TcpListener;

use ws_core::{auth, browse_keys::BROWSE_KEYS, config::Config, db::Db, state::AppState};

fn generate_cover_jpg(path: &Path) {
    let status = Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-y",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=0x336699:s=400x400:d=1",
            "-frames:v",
            "1",
        ])
        .arg(path)
        .status()
        .expect("ffmpeg must be installed");
    assert!(status.success(), "failed to generate cover jpg");
}

fn generate_audio(
    out: &Path,
    cover: &Path,
    title: &str,
    artist: &str,
    album: &str,
    track: &str,
    codec_args: &[&str],
) {
    let status = Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-y",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=4",
            "-i",
        ])
        .arg(cover)
        .args(["-map", "0:a", "-map", "1:v"])
        .args(codec_args)
        .args([
            "-c:v",
            "mjpeg",
            "-disposition:v:0",
            "attached_pic",
            "-metadata",
            &format!("title={title}"),
            "-metadata",
            &format!("artist={artist}"),
            "-metadata",
            &format!("album={album}"),
            "-metadata",
            &format!("album_artist={artist}"),
            "-metadata",
            &format!("track={track}"),
        ])
        .arg(out)
        .status()
        .expect("ffmpeg must succeed");
    assert!(status.success(), "failed to generate {:?}", out);
}

#[tokio::test]
async fn full_music_pipeline_parity_test() {
    let tmp = TempDir::new().unwrap();
    let data_dir = tmp.path().join("data");
    let src_dir = tmp.path().join("music");
    std::fs::create_dir_all(&data_dir).unwrap();
    std::fs::create_dir_all(&src_dir).unwrap();

    // Create synthetic cover + MP3, FLAC, M4A
    let cover_jpg = tmp.path().join("cover.jpg");
    generate_cover_jpg(&cover_jpg);
    generate_audio(
        &src_dir.join("01_beijing_linsheng.mp3"),
        &cover_jpg,
        "北京 000000 123456 林声",
        "乐人 00",
        "北京 00",
        "1",
        &["-c:a", "libmp3lame", "-b:a", "192k", "-id3v2_version", "3"],
    );
    generate_audio(
        &src_dir.join("02_beijing_other.flac"),
        &cover_jpg,
        "北京 000002 夜曲",
        "乐人 00",
        "北京 00",
        "2",
        &["-c:a", "flac"],
    );
    generate_audio(
        &src_dir.join("03_amber.m4a"),
        &cover_jpg,
        "Amber 000001 654321",
        "Artist 01",
        "Amber LP",
        "1",
        &["-c:a", "aac", "-b:a", "128k"],
    );

    // Boot server with auth + music routers
    let config = Config {
        environment: "test".to_string(),
        host: "127.0.0.1".to_string(),
        port: 0,
        data_dir: data_dir.clone(),
        music_dir: src_dir.clone(),
        podcasts_dir: data_dir.join("podcasts"),
        web_dir: None,
        admin_password: Some("test-pass-123".to_string()),
        server_timing: true,
        cookie_secure: false,
        podcast_identity_auto_backfill: false,
        podcast_allow_fake_ip: false,
        podcast_search_regions: vec!["CN".to_string()],
        trusted_proxies: vec![],
        tmp_dir: tmp.path().join("tmp"),
    };
    let db = Db::open(config.db_path()).unwrap();
    auth::bootstrap_admin(&db, "test-pass-123").unwrap();
    let state = AppState::new(config, db);

    let app = Router::new()
        .merge(auth::router())
        .merge(ws_music::router())
        .with_state(state);

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    let base = format!("http://{addr}/api/v1");

    let client = reqwest::Client::builder()
        .cookie_store(true)
        .timeout(Duration::from_secs(15))
        .build()
        .unwrap();

    // 1. Login
    let res = client
        .post(format!("{base}/auth/login"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "username": "admin", "password": "test-pass-123" }))
        .send()
        .await
        .unwrap();
    assert_eq!(
        res.status(),
        200,
        "login failed: {}",
        res.text().await.unwrap()
    );

    // 2. Create library
    let lib_res = client
        .post(format!("{base}/libraries"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "name": "Benchmark",
            "source_roots": [src_dir.to_string_lossy()],
        }))
        .send()
        .await
        .unwrap();
    let lib_status = lib_res.status();
    let lib_text = lib_res.text().await.unwrap();
    assert_eq!(
        lib_status, 201,
        "create_library failed: {lib_status} {lib_text}"
    );
    let lib: Value = serde_json::from_str(&lib_text).unwrap();
    let lib_id = lib["id"].as_str().unwrap().to_string();

    // 3. List sources -> length 1
    let sources: Value = client
        .get(format!("{base}/manage/library/sources"))
        .header("X-Wildstring-Client", "web")
        .header("X-Wildstring-Library", &lib_id)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let src_items = sources["items"].as_array().unwrap();
    assert_eq!(src_items.len(), 1);
    let source_id = src_items[0]["id"].as_str().unwrap().to_string();

    // 4. Start import job & poll until completed
    let job: Value = client
        .post(format!("{base}/manage/jobs"))
        .header("X-Wildstring-Client", "web")
        .header("X-Wildstring-Library", &lib_id)
        .json(&json!({
            "kind": "import",
            "source_id": source_id,
            "path": ".",
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let job_id = job["id"].as_str().unwrap().to_string();

    let mut finished_job = Value::Null;
    for _ in 0..100 {
        let cur: Value = client
            .get(format!("{base}/manage/jobs/{job_id}"))
            .header("X-Wildstring-Client", "web")
            .header("X-Wildstring-Library", &lib_id)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        if !cur["finished_at"].is_null() {
            finished_job = cur;
            break;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert_eq!(finished_job["status"], "completed", "job: {finished_job}");

    // 5. Counts
    let tracks: Value = client
        .get(format!("{base}/tracks?limit=25"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(tracks["total"], 3);
    let albums: Value = client
        .get(format!("{base}/albums"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(albums["total"], 2);
    let artists: Value = client
        .get(format!("{base}/artists"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(artists["total"], 2);

    // 6. Pinyin browse-index parity
    let index: Value = client
        .get(format!("{base}/browse-index?kind=tracks"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(index["total"], 3);
    let groups = index["groups"].as_array().unwrap();
    assert_eq!(groups.len(), BROWSE_KEYS.len());
    let mut expected_offset = 0i64;
    for (i, key) in BROWSE_KEYS.iter().enumerate() {
        let g = &groups[i];
        assert_eq!(g["key"].as_str().unwrap(), *key);
        let c = g["count"].as_i64().unwrap();
        if c == 0 {
            assert!(g["offset"].is_null(), "expected null offset for {key}");
        } else {
            assert_eq!(g["offset"].as_i64().unwrap(), expected_offset);
            expected_offset += c;
        }
    }
    // Check A has 1 (Amber), B has 2 (北京...)
    let grp_a = groups.iter().find(|g| g["key"] == "A").unwrap();
    let grp_b = groups.iter().find(|g| g["key"] == "B").unwrap();
    assert_eq!(grp_a["count"], 1);
    assert_eq!(grp_b["count"], 2);

    // 7. Chinese album search preserves FULL album track count
    let search: Value = client
        .get(format!("{base}/albums?q=%E6%9E%97%E5%A3%B0")) // 林声
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(search["total"], 1);
    assert_eq!(search["items"][0]["track_count"], 2);
    let beijing_album_id = search["items"][0]["id"].as_str().unwrap();
    let members: Value = client
        .get(format!("{base}/albums/{beijing_album_id}/tracks"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(members["total"], 2);

    // 8. Cover 200 -> 304 with X-Wildstring-Cover-Source: embedded on BOTH
    let sample_id = tracks["items"][0]["id"].as_str().unwrap().to_string();
    let cov200 = client
        .get(format!("{base}/tracks/{sample_id}/cover?size=320"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap();
    assert_eq!(cov200.status(), 200);
    assert_eq!(
        cov200.headers().get("X-Wildstring-Cover-Source").unwrap(),
        "embedded"
    );
    let etag = cov200
        .headers()
        .get(header::ETAG)
        .unwrap()
        .to_str()
        .unwrap()
        .to_string();
    let cov_bytes = cov200.bytes().await.unwrap();
    assert!(!cov_bytes.is_empty());

    let mut h304 = HeaderMap::new();
    h304.insert(IF_NONE_MATCH, HeaderValue::from_str(&etag).unwrap());
    let cov304 = client
        .get(format!("{base}/tracks/{sample_id}/cover?size=320"))
        .header("X-Wildstring-Client", "web")
        .headers(h304)
        .send()
        .await
        .unwrap();
    assert_eq!(cov304.status(), 304);
    assert_eq!(
        cov304.headers().get("X-Wildstring-Cover-Source").unwrap(),
        "embedded"
    );
    let body304 = cov304.bytes().await.unwrap();
    assert!(body304.is_empty());

    // 9. Range stream 206
    let mp3_id = tracks["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|t| t["format"] == "mp3")
        .unwrap()["id"]
        .as_str()
        .unwrap()
        .to_string();
    let range_res = client
        .get(format!("{base}/tracks/{mp3_id}/stream"))
        .header("X-Wildstring-Client", "web")
        .header(RANGE, "bytes=0-65535")
        .send()
        .await
        .unwrap();
    assert_eq!(range_res.status(), 206);
    let cr = range_res
        .headers()
        .get(header::CONTENT_RANGE)
        .unwrap()
        .to_str()
        .unwrap()
        .to_string();
    assert!(
        cr.starts_with("bytes 0-65535/"),
        "unexpected Content-Range: {cr}"
    );
    let chunk = range_res.bytes().await.unwrap();
    assert_eq!(chunk.len(), 65536);

    // 10. Favorite
    let fav = client
        .put(format!("{base}/tracks/{sample_id}/favorite"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "loved": true }))
        .send()
        .await
        .unwrap();
    assert_eq!(fav.status(), 200);
    let fav_ids: Value = client
        .get(format!("{base}/favorites/ids"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(fav_ids["ids"].as_array().unwrap().len(), 1);

    // 11. Listening
    let lis = client
        .post(format!("{base}/listening"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({
            "session_id": "11111111-2222-3333-4444-555555555555",
            "track_id": sample_id,
            "listened_ms": 3000,
            "state": "playing",
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(lis.status(), 200);
    let summary: Value = client
        .get(format!("{base}/listening/summary"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(summary["play_count"], 1);
    assert_eq!(summary["listened_ms"], 3000);

    // 12. Playlist CRUD + add + get
    let pl_resp = client
        .post(format!("{base}/playlists"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "name": "Test Mix" }))
        .send()
        .await
        .unwrap();
    let pl_status = pl_resp.status();
    let pl_text = pl_resp.text().await.unwrap();
    assert_eq!(
        pl_status, 201,
        "create_playlist failed: {pl_status} {pl_text}"
    );
    let pl: Value = serde_json::from_str(&pl_text).unwrap();
    let pl_id = pl["id"].as_str().unwrap().to_string();
    let add_res = client
        .post(format!("{base}/playlists/{pl_id}/tracks"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "version": 1, "track_ids": [sample_id, mp3_id] }))
        .send()
        .await
        .unwrap();
    assert_eq!(add_res.status(), 200);
    let pl_tracks: Value = client
        .get(format!("{base}/playlists/{pl_id}/tracks"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(pl_tracks["total"], 2);

    // 13. Edit metadata -> history -> restore
    let edit_resp = client
        .put(format!("{base}/manage/tracks/{mp3_id}/metadata"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "title": "Renamed Track" }))
        .send()
        .await
        .unwrap();
    let edit_status = edit_resp.status();
    let edit_text = edit_resp.text().await.unwrap();
    assert_eq!(edit_status, 200, "edit failed: {edit_status} {edit_text}");
    let hist_list: Value = client
        .get(format!("{base}/manage/tracks/{mp3_id}/history"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let hist_id = hist_list["items"][0]["id"].as_str().unwrap().to_string();
    let after_edit: Value = client
        .get(format!("{base}/tracks/{mp3_id}"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(after_edit["title"], "Renamed Track");

    let restore = client
        .post(format!(
            "{base}/manage/tracks/{mp3_id}/history/{hist_id}/restore"
        ))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap();
    assert_eq!(restore.status(), 200);
    let restored: Value = client
        .get(format!("{base}/tracks/{mp3_id}"))
        .header("X-Wildstring-Client", "web")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(restored["title"], "北京 000000 123456 林声");
}
