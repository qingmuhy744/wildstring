use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

use chrono::Utc;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use url::Url;
use uuid::Uuid;
use ws_core::{ApiError, ApiResult, AuthUser, Config};

pub fn now_iso() -> String {
    Utc::now().to_rfc3339()
}

pub fn now_epoch() -> f64 {
    Utc::now().timestamp_millis() as f64 / 1000.0
}

pub fn new_id() -> String {
    Uuid::new_v4().to_string()
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

pub fn is_catalog_manager(user: &AuthUser) -> bool {
    user.role.can_manage_library()
}

pub fn is_catalog_manager_db(conn: &Connection, user_id: &str) -> bool {
    conn.query_row(
        "SELECT profile FROM users WHERE id = ?1",
        params![user_id],
        |r| r.get::<_, String>(0),
    )
    .ok()
    .map(|p| p == "owner" || p == "librarian")
    .unwrap_or(false)
}

pub fn can_view_podcast(conn: &Connection, user: &AuthUser, podcast_id: &str) -> ApiResult<bool> {
    if is_catalog_manager(user) {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM podcasts WHERE id = ?1",
                params![podcast_id],
                |r| r.get(0),
            )
            .optional()?;
        return Ok(exists.is_some());
    }
    let found: Option<i64> = conn
        .query_row(
            "SELECT 1 FROM podcasts p
             WHERE p.id = ?1 AND EXISTS (
                 SELECT 1 FROM podcast_user_catalog c
                 WHERE c.user_id = ?2 AND c.podcast_id = p.id
             )",
            params![podcast_id, user.id],
            |r| r.get(0),
        )
        .optional()?;
    Ok(found.is_some())
}

pub fn require_podcast(conn: &Connection, user: &AuthUser, podcast_id: &str) -> ApiResult<()> {
    if can_view_podcast(conn, user, podcast_id)? {
        Ok(())
    } else {
        Err(ApiError::not_found("podcast_not_found"))
    }
}

pub fn require_episode(conn: &Connection, user: &AuthUser, episode_id: &str) -> ApiResult<String> {
    let podcast_id: Option<String> = conn
        .query_row(
            "SELECT podcast_id FROM podcast_episodes WHERE id = ?1",
            params![episode_id],
            |r| r.get(0),
        )
        .optional()?;
    let Some(podcast_id) = podcast_id else {
        return Err(ApiError::not_found("episode_not_found"));
    };
    if !can_view_podcast(conn, user, &podcast_id)? {
        return Err(ApiError::not_found("episode_not_found"));
    }
    Ok(podcast_id)
}

pub fn require_episode_by_user_id(
    conn: &Connection,
    user_id: &str,
    episode_id: &str,
) -> ApiResult<String> {
    let is_mgr = is_catalog_manager_db(conn, user_id);
    let podcast_id: Option<String> = conn
        .query_row(
            "SELECT e.podcast_id FROM podcast_episodes e
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE e.id = ?1 AND (?2 OR EXISTS (
                 SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?3 AND c.podcast_id = p.id
             ))",
            params![episode_id, is_mgr, user_id],
            |r| r.get(0),
        )
        .optional()?;
    podcast_id.ok_or_else(|| ApiError::not_found("episode_not_found"))
}

pub fn normalize_feed_url(raw: &str) -> String {
    let trimmed = raw.trim();
    let Ok(mut url) = Url::parse(trimmed) else {
        return trimmed.to_lowercase();
    };
    let _ = url.set_scheme("https");
    url.set_fragment(None);
    if let Some(host) = url.host_str().map(|h| h.to_lowercase()) {
        let _ = url.set_host(Some(&host));
    }
    let path = url.path().trim_end_matches('/').to_string();
    url.set_path(&path);
    // Drop common tracking query params and sort the rest
    let mut pairs: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(k, _)| {
            let kl = k.to_lowercase();
            !kl.starts_with("utm_") && kl != "ref" && kl != "source" && kl != "fbclid"
        })
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    pairs.sort();
    if pairs.is_empty() {
        url.set_query(None);
    } else {
        let mut ser = url.query_pairs_mut();
        ser.clear();
        for (k, v) in pairs {
            ser.append_pair(&k, &v);
        }
        drop(ser);
    }
    url.to_string()
}

pub fn is_disallowed_ip(ip: IpAddr, allow_fake_ip: bool) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            if v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_broadcast()
                || v4.is_documentation()
                || v4.is_unspecified()
                || v4.is_multicast()
            {
                return true;
            }
            // RFC 2544 benchmark / Clash fake-ip 198.18.0.0/15
            let octets = v4.octets();
            if octets[0] == 198 && (octets[1] == 18 || octets[1] == 19) {
                return !allow_fake_ip;
            }
            // CGNAT 100.64.0.0/10
            if octets[0] == 100 && (64..=127).contains(&octets[1]) {
                return true;
            }
            let _ = Ipv4Addr::UNSPECIFIED;
            false
        }
        IpAddr::V6(v6) => {
            if v6.is_loopback() || v6.is_unspecified() || v6.is_multicast() {
                return true;
            }
            if let Some(v4) = v6.to_ipv4_mapped() {
                return is_disallowed_ip(IpAddr::V4(v4), allow_fake_ip);
            }
            let segs = v6.segments();
            // Unique local fc00::/7
            if (segs[0] & 0xfe00) == 0xfc00 {
                return true;
            }
            // Link-local fe80::/10
            if (segs[0] & 0xffc0) == 0xfe80 {
                return true;
            }
            let _ = Ipv6Addr::UNSPECIFIED;
            false
        }
    }
}

#[cfg(test)]
static ALLOW_LOOPBACK_IN_TESTS: std::sync::atomic::AtomicBool =
    std::sync::atomic::AtomicBool::new(false);

#[cfg(test)]
pub fn set_allow_loopback_for_tests(allow: bool) {
    ALLOW_LOOPBACK_IN_TESTS.store(allow, std::sync::atomic::Ordering::SeqCst);
}

pub fn validate_external_url(raw: &str, config: &Config) -> ApiResult<Url> {
    let url = Url::parse(raw.trim()).map_err(|_| ApiError::bad_request("invalid_url"))?;
    match url.scheme() {
        "http" | "https" => {}
        _ => return Err(ApiError::bad_request("unsupported_url_scheme")),
    }
    let Some(host) = url.host_str() else {
        return Err(ApiError::bad_request("missing_url_host"));
    };
    #[cfg(test)]
    if ALLOW_LOOPBACK_IN_TESTS.load(std::sync::atomic::Ordering::SeqCst)
        && (host == "127.0.0.1" || host == "[::1]")
    {
        return Ok(url);
    }
    let lower = host.to_lowercase();
    if lower == "localhost" || lower.ends_with(".localhost") || lower.ends_with(".local") {
        return Err(ApiError::bad_request("disallowed_url_host"));
    }
    if let Ok(ip) = host
        .trim_matches(|c| c == '[' || c == ']')
        .parse::<IpAddr>()
    {
        if is_disallowed_ip(ip, config.podcast_allow_fake_ip) {
            return Err(ApiError::bad_request("disallowed_ip_address"));
        }
    }
    Ok(url)
}

pub async fn resolve_and_validate_url(raw: &str, config: &Config) -> ApiResult<Url> {
    let url = validate_external_url(raw, config)?;
    let host = url.host_str().unwrap_or_default();
    let port = url.port_or_known_default().unwrap_or(80);
    #[cfg(test)]
    if ALLOW_LOOPBACK_IN_TESTS.load(std::sync::atomic::Ordering::SeqCst)
        && (host == "127.0.0.1" || host == "[::1]")
    {
        return Ok(url);
    }
    if host
        .trim_matches(|c| c == '[' || c == ']')
        .parse::<IpAddr>()
        .is_err()
    {
        let addrs = tokio::net::lookup_host((host, port))
            .await
            .map_err(|_| ApiError::bad_request("dns_resolution_failed"))?;
        let mut saw_any = false;
        for addr in addrs {
            saw_any = true;
            if is_disallowed_ip(addr.ip(), config.podcast_allow_fake_ip) {
                return Err(ApiError::bad_request("disallowed_ip_address"));
            }
        }
        if !saw_any {
            return Err(ApiError::bad_request("dns_resolution_failed"));
        }
    }
    Ok(url)
}

pub fn podcast_row_to_json(conn: &Connection, user_id: &str, podcast_id: &str) -> ApiResult<Value> {
    let row = conn.query_row(
        "SELECT p.id, p.title, p.author, p.description, p.feed_url, p.cover_url,
                p.auto_update, p.update_interval_minutes,
                COALESCE(us.download_policy, 'none') AS download_policy,
                COALESCE(us.retention_policy, 'keep') AS retention_policy,
                p.slow_download, p.max_retries, p.retry_backoff_base, p.last_updated_at,
                p.created_at, p.publisher_id, p.publisher_version, p.itunes_id,
                p.show_type, pub.name AS publisher_name,
                (SELECT COUNT(*) FROM podcast_episodes e WHERE e.podcast_id = p.id) AS total_episodes,
                (SELECT COUNT(*) FROM podcast_episodes e
                 LEFT JOIN podcast_progress pr ON pr.episode_id = e.id AND pr.user_id = ?2
                 WHERE e.podcast_id = p.id AND COALESCE(pr.completed, 0) = 0) AS unplayed_episodes,
                (SELECT COUNT(*) FROM podcast_episodes e WHERE e.podcast_id = p.id AND e.download_status = 'downloaded') AS downloaded_episodes,
                EXISTS(SELECT 1 FROM podcast_follows f WHERE f.user_id = ?2 AND f.podcast_id = p.id) AS followed
         FROM podcasts p
         LEFT JOIN podcast_publishers pub ON pub.id = p.publisher_id
         LEFT JOIN podcast_user_settings us ON us.user_id = ?2 AND us.podcast_id = p.id
         WHERE p.id = ?1",
        params![podcast_id, user_id],
        |r| {
            let pid: String = r.get(0)?;
            let pub_id: Option<String> = r.get(15)?;
            let pub_name: Option<String> = r.get(19)?;
            let total_episodes: i64 = r.get(20)?;
            let unplayed_episodes: i64 = r.get(21)?;
            let downloaded_episodes: i64 = r.get(22)?;
            Ok(json!({
                "id": pid,
                "title": r.get::<_, String>(1)?,
                "author": r.get::<_, String>(2)?,
                "description": r.get::<_, String>(3)?,
                "feed_url": r.get::<_, String>(4)?,
                "cover_url": r.get::<_, String>(5)?,
                "auto_update": r.get::<_, i64>(6)? != 0,
                "update_interval_minutes": r.get::<_, i64>(7)?,
                "download_policy": r.get::<_, String>(8)?,
                "retention_policy": r.get::<_, String>(9)?,
                "slow_download": r.get::<_, i64>(10)? != 0,
                "max_retries": r.get::<_, i64>(11)?,
                "retry_backoff_base": r.get::<_, i64>(12)?,
                "last_updated_at": r.get::<_, Option<String>>(13)?,
                "created_at": r.get::<_, String>(14)?,
                "total_episodes": total_episodes,
                "unplayed_episodes": unplayed_episodes,
                "downloaded_episodes": downloaded_episodes,
                "storage_path": pid,
                "publisher": pub_id.map(|id| json!({"id": id, "name": pub_name.unwrap_or_default()})),
                "publisher_version": r.get::<_, i64>(16)?,
                "followed": r.get::<_, i64>(23)? != 0,
            }))
        },
    )?;
    Ok(row)
}

pub fn episode_row_to_json(conn: &Connection, user_id: &str, episode_id: &str) -> ApiResult<Value> {
    let row = conn.query_row(
        "SELECT e.id, e.podcast_id, e.guid, e.title, e.description, e.audio_url,
                e.duration_seconds, e.pub_date, e.episode_number, e.season_number,
                e.created_at, e.download_status,
                p.title AS podcast_title, p.author AS podcast_author, p.cover_url,
                COALESCE(pr.position_seconds, 0),
                COALESCE(pr.completed, 0),
                pr.last_listened_at,
                EXISTS(SELECT 1 FROM podcast_episode_favorites fav WHERE fav.user_id = ?2 AND fav.episode_id = e.id) AS is_favorite,
                EXISTS(SELECT 1 FROM podcast_resource_refs rr WHERE rr.user_id = ?2 AND rr.episode_id = e.id AND rr.manual = 1) AS resource_saved,
                EXISTS(SELECT 1 FROM podcast_resource_refs rr WHERE rr.user_id = ?2 AND rr.episode_id = e.id AND rr.automatic = 1) AS resource_automatic,
                EXISTS(SELECT 1 FROM podcast_playback_cache pc WHERE pc.user_id = ?2 AND pc.episode_id = e.id) AS resource_playback_cached
         FROM podcast_episodes e
         JOIN podcasts p ON p.id = e.podcast_id
         LEFT JOIN podcast_progress pr ON pr.user_id = ?2 AND pr.episode_id = e.id
         WHERE e.id = ?1",
        params![episode_id, user_id],
        |r| {
            let fav = r.get::<_, i64>(18)? != 0;
            let author: String = r.get(13)?;
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "podcast_id": r.get::<_, String>(1)?,
                "podcast_title": r.get::<_, String>(12)?,
                "author": author,
                "cover_url": r.get::<_, String>(14)?,
                "guid": r.get::<_, String>(2)?,
                "title": r.get::<_, String>(3)?,
                "description": r.get::<_, String>(4)?,
                "audio_url": r.get::<_, String>(5)?,
                "duration_seconds": r.get::<_, i64>(6)?,
                "pub_date": r.get::<_, String>(7)?,
                "episode_number": r.get::<_, Option<i64>>(8)?,
                "season_number": r.get::<_, Option<i64>>(9)?,
                "created_at": r.get::<_, String>(10)?,
                "position_seconds": r.get::<_, i64>(15)?,
                "last_listened_at": r.get::<_, Option<String>>(17)?,
                "completed": r.get::<_, i64>(16)? != 0,
                "local_path": Value::Null,
                "download_status": r.get::<_, String>(11)?,
                "resource_saved": r.get::<_, i64>(19)? != 0,
                "resource_automatic": r.get::<_, i64>(20)? != 0,
                "resource_playback_cached": r.get::<_, i64>(21)? != 0,
                "favorite": fav,
                "loved": fav,
            }))
        },
    )?;
    Ok(row)
}

pub fn parse_json_or_default<T: serde::de::DeserializeOwned + Default>(raw: Option<&str>) -> T {
    raw.and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or_default()
}
