use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use chrono::{DateTime, Utc};
use futures_util::StreamExt;
use parking_lot::Mutex;
use reqwest::header::{ETAG, IF_MODIFIED_SINCE, IF_NONE_MATCH, LAST_MODIFIED};
use reqwest::StatusCode;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use tokio::io::AsyncWriteExt;
use tokio::sync::{Notify, Semaphore};
use ws_core::{ApiError, ApiResult, AppState};

use crate::common::{new_id, normalize_feed_url, now_epoch, now_iso, resolve_and_validate_url};
use crate::feed::{parse_feed, ParsedFeed};

pub const DEFAULT_SCHEDULER_INTERVAL_SECS: u64 = 60;
pub const INITIAL_SCHEDULER_DELAY_SECS: u64 = 5;
pub const INITIAL_BACKFILL_DELAY_SECS: u64 = 30;
pub const FAST_LANE_CONCURRENCY: usize = 2;
pub const SLOW_LANE_CONCURRENCY: usize = 1;
pub const FEED_BACKOFF_MAX_SECS: u64 = 3600;
pub const DOWNLOAD_BACKOFF_MAX_SECS: u64 = 60;
pub const NO_MATCH_RETRY_DAYS: i64 = 7;

#[derive(Debug, Default)]
pub struct DownloadTracker {
    pub active: HashMap<String, Value>,
    pub failed: HashMap<String, Value>,
    pub recent_completed: VecDeque<Value>,
}

static DOWNLOAD_TRACKER: OnceLock<Mutex<DownloadTracker>> = OnceLock::new();
static DOWNLOAD_NOTIFY: OnceLock<Arc<Notify>> = OnceLock::new();

pub fn download_tracker() -> &'static Mutex<DownloadTracker> {
    DOWNLOAD_TRACKER.get_or_init(|| Mutex::new(DownloadTracker::default()))
}

pub fn download_notify() -> Arc<Notify> {
    DOWNLOAD_NOTIFY
        .get_or_init(|| Arc::new(Notify::new()))
        .clone()
}

pub fn notify_downloads() {
    download_notify().notify_waiters();
}

pub fn clear_recent_completed() {
    download_tracker().lock().recent_completed.clear();
}

pub fn ensure_runtime_tables(conn: &Connection) -> ApiResult<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS podcast_feed_cache (
            podcast_id TEXT PRIMARY KEY REFERENCES podcasts(id) ON DELETE CASCADE,
            etag TEXT,
            last_modified TEXT,
            resolved_url TEXT,
            consecutive_failures INTEGER NOT NULL DEFAULT 0,
            next_retry_at REAL,
            last_error TEXT,
            last_checked_at REAL
        );",
    )?;
    Ok(())
}

/// Spawn all podcast background workers. Every task stops promptly when `state.shutdown` fires.
pub fn spawn_background(state: AppState) {
    let _ = state.db.write(|conn| ensure_runtime_tables(conn));

    // 1. Periodic scheduler: retention cleanup, feed refreshes (interval/backoff/ETag), auto-downloads.
    {
        let st = state.clone();
        let mut shutdown = st.shutdown.subscribe();
        tokio::spawn(async move {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(INITIAL_SCHEDULER_DELAY_SECS)) => {}
                _ = shutdown.changed() => return,
            }
            loop {
                if *shutdown.borrow() {
                    break;
                }
                if let Err(err) = run_resource_cleanup(&st, false, true, None).await {
                    tracing::warn!(error = %err, "automatic podcast resource cleanup failed");
                }
                if *shutdown.borrow() {
                    break;
                }
                if let Err(err) = run_scheduled_feed_refreshes(&st).await {
                    tracing::warn!(error = %err, "scheduled podcast feed refresh failed");
                }
                if *shutdown.borrow() {
                    break;
                }
                if let Err(err) = reconcile_all_auto_downloads(&st) {
                    tracing::warn!(error = %err, "podcast auto-download reconciliation failed");
                }
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(DEFAULT_SCHEDULER_INTERVAL_SECS)) => {}
                    _ = shutdown.changed() => break,
                }
            }
        });
    }

    // 2. Download queue worker honoring fast/slow lane concurrency.
    {
        let st = state.clone();
        let mut shutdown = st.shutdown.subscribe();
        let notify = download_notify();
        tokio::spawn(async move {
            let fast_sem = Arc::new(Semaphore::new(FAST_LANE_CONCURRENCY));
            let slow_sem = Arc::new(Semaphore::new(SLOW_LANE_CONCURRENCY));
            let in_flight: Arc<Mutex<HashSet<String>>> = Arc::new(Mutex::new(HashSet::new()));

            loop {
                if *shutdown.borrow() {
                    break;
                }
                let queued = load_queued_episodes(&st).unwrap_or_default();
                for (episode_id, slow_download) in queued {
                    if *shutdown.borrow() {
                        break;
                    }
                    {
                        let mut set = in_flight.lock();
                        if set.contains(&episode_id) {
                            continue;
                        }
                        let sem = if slow_download { &slow_sem } else { &fast_sem };
                        if sem.available_permits() == 0 {
                            continue;
                        }
                        set.insert(episode_id.clone());
                    }
                    let sem = if slow_download {
                        slow_sem.clone()
                    } else {
                        fast_sem.clone()
                    };
                    let Ok(permit) = sem.try_acquire_owned() else {
                        in_flight.lock().remove(&episode_id);
                        continue;
                    };
                    let st_ep = st.clone();
                    let in_flight_ep = in_flight.clone();
                    let slow_lane = slow_download;
                    tokio::spawn(async move {
                        let _permit = permit;
                        let _ = execute_episode_download(&st_ep, &episode_id).await;
                        if slow_lane {
                            let mut rx = st_ep.shutdown.subscribe();
                            tokio::select! {
                                _ = tokio::time::sleep(Duration::from_secs(4)) => {}
                                _ = rx.changed() => {}
                            }
                        }
                        in_flight_ep.lock().remove(&episode_id);
                        notify_downloads();
                    });
                }

                tokio::select! {
                    _ = notify.notified() => {}
                    _ = tokio::time::sleep(Duration::from_secs(10)) => {}
                    _ = shutdown.changed() => break,
                }
            }
        });
    }

    // 3. Automatic identity backfill when WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL is enabled.
    if state.config.podcast_identity_auto_backfill {
        let st = state;
        let mut shutdown = st.shutdown.subscribe();
        tokio::spawn(async move {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(INITIAL_BACKFILL_DELAY_SECS)) => {}
                _ = shutdown.changed() => return,
            }
            if *shutdown.borrow() {
                return;
            }
            if let Err(err) = run_identity_backfill_once(&st, 1000, false).await {
                tracing::warn!(error = %err, "automatic podcast identity backfill failed");
            }
        });
    }
}

// ---------------------------------------------------------------------------
// Feed refresh with interval, exponential backoff, ETag, and Last-Modified
// ---------------------------------------------------------------------------

#[derive(Debug)]
pub enum FeedFetchOutcome {
    NotModified {
        resolved_url: String,
    },
    Updated {
        feed: ParsedFeed,
        resolved_url: String,
        etag: Option<String>,
        last_modified: Option<String>,
    },
}

#[derive(Debug, Clone)]
pub struct RefreshOutcome {
    pub podcast_id: String,
    pub not_modified: bool,
    pub new_episodes: usize,
    pub resolved_url: String,
}

#[derive(Debug, Default, Clone)]
pub struct ScheduledRefreshSummary {
    pub checked: usize,
    pub refreshed: usize,
    pub not_modified: usize,
    pub skipped_backoff: usize,
    pub failed: usize,
    pub new_episodes: usize,
}

type FeedCacheRow = (Option<String>, Option<String>, i64, Option<f64>);

fn read_feed_cache(conn: &Connection, podcast_id: &str) -> ApiResult<FeedCacheRow> {
    ensure_runtime_tables(conn)?;
    let row = conn
        .query_row(
            "SELECT etag, last_modified, consecutive_failures, next_retry_at
             FROM podcast_feed_cache WHERE podcast_id = ?1",
            params![podcast_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    Ok(row.unwrap_or((None, None, 0, None)))
}

fn record_feed_failure(state: &AppState, podcast_id: &str, error_msg: &str) {
    let now = now_epoch();
    let _ = state.db.write(|conn| {
        ensure_runtime_tables(conn)?;
        let (failures, backoff_base): (i64, i64) = conn
            .query_row(
                "SELECT COALESCE((SELECT consecutive_failures FROM podcast_feed_cache WHERE podcast_id = ?1), 0),
                        COALESCE((SELECT retry_backoff_base FROM podcasts WHERE id = ?1), 5)",
                params![podcast_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap_or((0, 5));
        let next_failures = failures + 1;
        let shift = (next_failures.saturating_sub(1)).min(16) as u32;
        let base = backoff_base.max(1) as u64;
        let delay = base
            .saturating_mul(1u64 << shift)
            .min(FEED_BACKOFF_MAX_SECS);
        let next_retry_at = now + delay as f64;
        conn.execute(
            "INSERT INTO podcast_feed_cache
                (podcast_id, consecutive_failures, next_retry_at, last_error, last_checked_at)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(podcast_id) DO UPDATE SET
                consecutive_failures = excluded.consecutive_failures,
                next_retry_at = excluded.next_retry_at,
                last_error = excluded.last_error,
                last_checked_at = excluded.last_checked_at",
            params![podcast_id, next_failures, next_retry_at, error_msg, now],
        )?;
        Ok(())
    });
}

pub async fn fetch_feed_conditional(
    state: &AppState,
    podcast_id: &str,
    feed_url: &str,
    use_cache_headers: bool,
) -> ApiResult<FeedFetchOutcome> {
    let (cached_etag, cached_last_mod) = if use_cache_headers {
        state
            .db
            .write(|conn| {
                let (e, lm, _, _) = read_feed_cache(conn, podcast_id)?;
                Ok((e, lm))
            })
            .unwrap_or((None, None))
    } else {
        (None, None)
    };

    let url = resolve_and_validate_url(feed_url, &state.config).await?;
    let mut req = state.http.get(url.clone());
    if let Some(etag) = cached_etag.as_deref().filter(|s| !s.is_empty()) {
        req = req.header(IF_NONE_MATCH, etag);
    }
    if let Some(lm) = cached_last_mod.as_deref().filter(|s| !s.is_empty()) {
        req = req.header(IF_MODIFIED_SINCE, lm);
    }

    let resp = req
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("feed_fetch_error: {e}")))?;
    let resolved_url = resp.url().to_string();

    if resp.status() == StatusCode::NOT_MODIFIED {
        return Ok(FeedFetchOutcome::NotModified { resolved_url });
    }
    if !resp.status().is_success() {
        return Err(ApiError::BadGateway(format!(
            "feed_http_status: {}",
            resp.status()
        )));
    }

    let etag = resp
        .headers()
        .get(ETAG)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    let last_modified = resp
        .headers()
        .get(LAST_MODIFIED)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());

    let bytes = resp
        .bytes()
        .await
        .map_err(|e| ApiError::BadGateway(format!("feed_read_error: {e}")))?;
    let feed = parse_feed(&bytes)?;
    Ok(FeedFetchOutcome::Updated {
        feed,
        resolved_url,
        etag,
        last_modified,
    })
}

pub fn upsert_feed_episodes(
    conn: &Connection,
    podcast_id: &str,
    feed: &ParsedFeed,
    updated_at: &str,
) -> ApiResult<Vec<String>> {
    let mut new_ids = Vec::new();
    for ep in &feed.episodes {
        let existing: Option<String> = conn
            .query_row(
                "SELECT id FROM podcast_episodes WHERE podcast_id = ?1 AND guid = ?2",
                params![podcast_id, ep.guid],
                |r| r.get(0),
            )
            .optional()?;
        if existing.is_some() {
            conn.execute(
                "UPDATE podcast_episodes
                 SET title = ?1, description = ?2, audio_url = ?3, duration_seconds = ?4,
                     pub_date = ?5, episode_number = ?6, season_number = ?7
                 WHERE podcast_id = ?8 AND guid = ?9",
                params![
                    ep.title,
                    ep.description,
                    ep.audio_url,
                    ep.duration_seconds,
                    ep.pub_date,
                    ep.episode_number,
                    ep.season_number,
                    podcast_id,
                    ep.guid,
                ],
            )?;
        } else {
            let ep_id = new_id();
            conn.execute(
                "INSERT INTO podcast_episodes
                 (id, podcast_id, guid, title, description, audio_url, duration_seconds,
                  pub_date, episode_number, season_number, created_at, download_status)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, 'none')",
                params![
                    ep_id,
                    podcast_id,
                    ep.guid,
                    ep.title,
                    ep.description,
                    ep.audio_url,
                    ep.duration_seconds,
                    ep.pub_date,
                    ep.episode_number,
                    ep.season_number,
                    updated_at,
                ],
            )?;
            new_ids.push(ep_id);
        }
    }
    Ok(new_ids)
}

pub async fn refresh_podcast_by_id(
    state: &AppState,
    podcast_id: &str,
    use_cache_headers: bool,
) -> ApiResult<RefreshOutcome> {
    let feed_url: String = state.db.read(|conn| {
        conn.query_row(
            "SELECT feed_url FROM podcasts WHERE id = ?1",
            params![podcast_id],
            |r| r.get(0),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("podcast_not_found"))
    })?;

    let outcome =
        match fetch_feed_conditional(state, podcast_id, &feed_url, use_cache_headers).await {
            Ok(ok) => ok,
            Err(err) => {
                record_feed_failure(state, podcast_id, err.detail());
                return Err(err);
            }
        };

    let now_str = now_iso();
    let now_ts = now_epoch();

    match outcome {
        FeedFetchOutcome::NotModified { resolved_url } => {
            let resolved_norm = normalize_feed_url(&resolved_url);
            state.db.write(|conn| {
                ensure_runtime_tables(conn)?;
                conn.execute(
                    "UPDATE podcasts
                     SET last_updated_at = ?1,
                         resolved_feed_url_normalized = COALESCE(resolved_feed_url_normalized, ?2)
                     WHERE id = ?3",
                    params![now_str, resolved_norm, podcast_id],
                )?;
                conn.execute(
                    "INSERT INTO podcast_feed_cache
                        (podcast_id, resolved_url, consecutive_failures, next_retry_at, last_error, last_checked_at)
                     VALUES (?1, ?2, 0, NULL, NULL, ?3)
                     ON CONFLICT(podcast_id) DO UPDATE SET
                        resolved_url = excluded.resolved_url,
                        consecutive_failures = 0,
                        next_retry_at = NULL,
                        last_error = NULL,
                        last_checked_at = excluded.last_checked_at",
                    params![podcast_id, resolved_url, now_ts],
                )?;
                Ok(())
            })?;
            Ok(RefreshOutcome {
                podcast_id: podcast_id.to_string(),
                not_modified: true,
                new_episodes: 0,
                resolved_url,
            })
        }
        FeedFetchOutcome::Updated {
            feed,
            resolved_url,
            etag,
            last_modified,
        } => {
            let resolved_norm = normalize_feed_url(&resolved_url);
            let new_count = state.db.write(|conn| {
                ensure_runtime_tables(conn)?;
                conn.execute(
                    "UPDATE podcasts
                     SET title = CASE WHEN ?1 != '' THEN ?1 ELSE title END,
                         author = ?2,
                         description = ?3,
                         cover_url = CASE WHEN ?4 != '' THEN ?4 ELSE cover_url END,
                         show_type = CASE WHEN ?5 != '' THEN ?5 ELSE show_type END,
                         last_updated_at = ?6,
                         resolved_feed_url_normalized = ?7
                     WHERE id = ?8",
                    params![
                        feed.title,
                        feed.author,
                        feed.description,
                        feed.cover_url,
                        feed.show_type,
                        now_str,
                        resolved_norm,
                        podcast_id
                    ],
                )?;
                let new_ids = upsert_feed_episodes(conn, podcast_id, &feed, &now_str)?;
                conn.execute(
                    "INSERT INTO podcast_feed_cache
                        (podcast_id, etag, last_modified, resolved_url, consecutive_failures, next_retry_at, last_error, last_checked_at)
                     VALUES (?1, ?2, ?3, ?4, 0, NULL, NULL, ?5)
                     ON CONFLICT(podcast_id) DO UPDATE SET
                        etag = excluded.etag,
                        last_modified = excluded.last_modified,
                        resolved_url = excluded.resolved_url,
                        consecutive_failures = 0,
                        next_retry_at = NULL,
                        last_error = NULL,
                        last_checked_at = excluded.last_checked_at",
                    params![podcast_id, etag, last_modified, resolved_url, now_ts],
                )?;
                Ok(new_ids.len())
            })?;
            let _ = reconcile_programme(state, podcast_id);
            Ok(RefreshOutcome {
                podcast_id: podcast_id.to_string(),
                not_modified: false,
                new_episodes: new_count,
                resolved_url,
            })
        }
    }
}

pub async fn run_scheduled_feed_refreshes(state: &AppState) -> ApiResult<ScheduledRefreshSummary> {
    let now_ts = now_epoch();
    let now_dt = Utc::now();
    let rows: Vec<(String, i64, Option<String>, Option<f64>)> = state.db.write(|conn| {
        ensure_runtime_tables(conn)?;
        let mut stmt = conn.prepare(
            "SELECT p.id, p.update_interval_minutes, p.last_updated_at, c.next_retry_at
             FROM podcasts p
             LEFT JOIN podcast_feed_cache c ON c.podcast_id = p.id
             WHERE p.auto_update = 1
               AND EXISTS (SELECT 1 FROM podcast_follows f WHERE f.podcast_id = p.id)",
        )?;
        let out = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(out)
    })?;

    let mut summary = ScheduledRefreshSummary::default();
    let shutdown = state.shutdown.subscribe();

    for (podcast_id, interval_mins, last_updated_at, next_retry_at) in rows {
        if *shutdown.borrow() {
            break;
        }
        if let Some(retry_at) = next_retry_at {
            if retry_at > now_ts {
                summary.skipped_backoff += 1;
                continue;
            }
        }
        let interval_secs = (interval_mins.max(1) as f64) * 60.0;
        let is_due = match last_updated_at.as_deref() {
            None | Some("") => true,
            Some(ts) => parse_date_epoch(ts)
                .map(|last| (now_dt.timestamp_millis() as f64 / 1000.0 - last) >= interval_secs)
                .unwrap_or(true),
        };
        if !is_due {
            continue;
        }
        summary.checked += 1;
        match refresh_podcast_by_id(state, &podcast_id, true).await {
            Ok(outcome) => {
                if outcome.not_modified {
                    summary.not_modified += 1;
                } else {
                    summary.refreshed += 1;
                    summary.new_episodes += outcome.new_episodes;
                }
            }
            Err(err) => {
                summary.failed += 1;
                tracing::debug!(podcast_id = %podcast_id, error = %err, "scheduled feed refresh failed");
            }
        }
    }
    Ok(summary)
}

// ---------------------------------------------------------------------------
// Auto-download reconciliation honoring per-user & per-podcast settings
// ---------------------------------------------------------------------------

pub fn parse_date_epoch(raw: &str) -> Option<f64> {
    let s = raw.trim();
    if s.is_empty() {
        return None;
    }
    if let Ok(dt) = DateTime::parse_from_rfc3339(s) {
        return Some(dt.timestamp_millis() as f64 / 1000.0);
    }
    if let Ok(dt) = DateTime::parse_from_rfc2822(s) {
        return Some(dt.timestamp_millis() as f64 / 1000.0);
    }
    if let Ok(dt) = DateTime::parse_from_str(s, "%Y-%m-%d %H:%M:%S") {
        return Some(dt.timestamp_millis() as f64 / 1000.0);
    }
    None
}

type OrderedEpisodeRow = (String, Option<String>, String, bool);

fn ordered_episodes_for_user(
    conn: &Connection,
    podcast_id: &str,
    user_id: &str,
) -> ApiResult<Vec<OrderedEpisodeRow>> {
    let mut stmt = conn.prepare(
        "SELECT e.rowid, e.id, e.pub_date, e.created_at, COALESCE(e.episode_number, 0),
                e.local_path, e.download_status, COALESCE(pr.completed, 0)
         FROM podcast_episodes e
         LEFT JOIN podcast_progress pr ON pr.episode_id = e.id AND pr.user_id = ?1
         WHERE e.podcast_id = ?2",
    )?;
    struct RowData {
        arrival: i64,
        id: String,
        pub_date: String,
        created_at: String,
        episode_number: i64,
        local_path: Option<String>,
        download_status: String,
        completed: bool,
    }
    let mut rows: Vec<RowData> = stmt
        .query_map(params![user_id, podcast_id], |r| {
            Ok(RowData {
                arrival: r.get(0)?,
                id: r.get(1)?,
                pub_date: r.get(2)?,
                created_at: r.get(3)?,
                episode_number: r.get(4)?,
                local_path: r.get(5)?,
                download_status: r.get(6)?,
                completed: r.get::<_, i64>(7)? != 0,
            })
        })?
        .collect::<Result<Vec<_>, _>>()?;

    rows.sort_by(|a, b| {
        let ca = parse_date_epoch(&a.created_at).unwrap_or(0.0);
        let cb = parse_date_epoch(&b.created_at).unwrap_or(0.0);
        let pa = parse_date_epoch(&a.pub_date).unwrap_or(ca);
        let pb = parse_date_epoch(&b.pub_date).unwrap_or(cb);
        pb.total_cmp(&pa)
            .then_with(|| b.episode_number.cmp(&a.episode_number))
            .then_with(|| cb.total_cmp(&ca))
            .then_with(|| a.arrival.cmp(&b.arrival))
    });

    Ok(rows
        .into_iter()
        .map(|r| (r.id, r.local_path, r.download_status, r.completed))
        .collect())
}

pub fn cached_audio_path(podcasts_dir: &Path, raw: Option<&str>) -> Option<PathBuf> {
    let raw = raw?.trim();
    if raw.is_empty() {
        return None;
    }
    let path = Path::new(raw);
    let canon_root = podcasts_dir.canonicalize().ok()?;
    let canon_path = path.canonicalize().ok()?;
    if !canon_path.starts_with(&canon_root) {
        return None;
    }
    let meta = std::fs::metadata(&canon_path).ok()?;
    if meta.is_file() && meta.len() > 0 {
        Some(canon_path)
    } else {
        None
    }
}

pub fn reconcile_user_podcast(
    state: &AppState,
    user_id: &str,
    podcast_id: &str,
) -> ApiResult<usize> {
    let now = now_epoch();
    let queued = state.db.write(|conn| {
        let policy: Option<(String, String)> = conn
            .query_row(
                "SELECT s.download_policy, s.retention_policy
                 FROM podcast_user_settings s
                 JOIN podcast_follows f ON f.user_id = s.user_id AND f.podcast_id = s.podcast_id
                 JOIN users u ON u.id = s.user_id AND u.enabled = 1
                 WHERE s.user_id = ?1 AND s.podcast_id = ?2",
                params![user_id, podcast_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;

        let mut stmt = conn.prepare(
            "SELECT r.episode_id FROM podcast_resource_refs r
             JOIN podcast_episodes e ON e.id = r.episode_id
             WHERE r.user_id = ?1 AND e.podcast_id = ?2 AND r.automatic = 1",
        )?;
        let previous: HashSet<String> = stmt
            .query_map(params![user_id, podcast_id], |r| r.get(0))?
            .collect::<Result<HashSet<_>, _>>()?;

        let mut desired = match policy {
            Some((ref dl, _)) if dl != "none" => ordered_episodes_for_user(conn, podcast_id, user_id)?,
            _ => Vec::new(),
        };

        if let Some((ref dl, ref ret)) = policy {
            if let Some(n_str) = dl.strip_prefix("latest_") {
                if let Ok(n) = n_str.parse::<usize>() {
                    desired.truncate(n);
                }
            }
            if dl == "unplayed" || ret == "delete_after_played" {
                desired.retain(|(_, _, _, completed)| !completed);
            }
        }

        conn.execute(
            "UPDATE podcast_resource_refs SET automatic = 0
             WHERE user_id = ?1 AND episode_id IN (SELECT id FROM podcast_episodes WHERE podcast_id = ?2)",
            params![user_id, podcast_id],
        )?;
        conn.execute(
            "DELETE FROM podcast_resource_refs WHERE user_id = ?1 AND manual = 0 AND automatic = 0",
            params![user_id],
        )?;

        let mut desired_ids = HashSet::new();
        let mut to_queue = Vec::new();
        for (ep_id, local_path, status, _) in desired {
            desired_ids.insert(ep_id.clone());
            conn.execute(
                "INSERT INTO podcast_resource_refs (user_id, episode_id, created_at, manual, automatic)
                 VALUES (?1, ?2, ?3, 0, 1)
                 ON CONFLICT(user_id, episode_id) DO UPDATE SET automatic = 1",
                params![user_id, ep_id, now],
            )?;
            conn.execute(
                "INSERT OR IGNORE INTO podcast_resource_state (episode_id, protected, zero_since, version)
                 VALUES (?1, 0, NULL, 1)",
                params![ep_id],
            )?;
            conn.execute(
                "UPDATE podcast_resource_state SET zero_since = NULL WHERE episode_id = ?1",
                params![ep_id],
            )?;
            if cached_audio_path(&state.config.podcasts_dir, local_path.as_deref()).is_none() {
                if status == "downloaded" || status == "completed" {
                    conn.execute(
                        "UPDATE podcast_episodes SET local_path = NULL, download_status = 'none' WHERE id = ?1",
                        params![ep_id],
                    )?;
                }
                if status != "queued" && status != "downloading" {
                    conn.execute(
                        "UPDATE podcast_episodes SET download_status = 'queued' WHERE id = ?1",
                        params![ep_id],
                    )?;
                    to_queue.push(ep_id);
                }
            }
        }

        for removed_id in previous.difference(&desired_ids) {
            conn.execute(
                "UPDATE podcast_resource_state
                 SET zero_since = COALESCE(zero_since, ?1)
                 WHERE episode_id = ?2
                   AND NOT EXISTS (SELECT 1 FROM podcast_resource_refs WHERE episode_id = ?2)
                   AND NOT EXISTS (SELECT 1 FROM podcast_episode_favorites WHERE episode_id = ?2)",
                params![now, removed_id],
            )?;
        }

        Ok(to_queue.len())
    })?;

    if queued > 0 {
        notify_downloads();
    }
    Ok(queued)
}

pub fn reconcile_programme(state: &AppState, podcast_id: &str) -> ApiResult<usize> {
    let users: Vec<String> = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT user_id FROM podcast_user_settings WHERE podcast_id = ?1
             UNION
             SELECT r.user_id FROM podcast_resource_refs r
             JOIN podcast_episodes e ON e.id = r.episode_id
             WHERE e.podcast_id = ?1 AND r.automatic = 1",
        )?;
        let out = stmt
            .query_map(params![podcast_id], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(out)
    })?;
    let mut total = 0usize;
    for uid in users {
        total += reconcile_user_podcast(state, &uid, podcast_id)?;
    }
    Ok(total)
}

pub fn reconcile_all_auto_downloads(state: &AppState) -> ApiResult<usize> {
    let pairs: Vec<(String, String)> = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT user_id, podcast_id FROM podcast_user_settings
             UNION
             SELECT r.user_id, e.podcast_id FROM podcast_resource_refs r
             JOIN podcast_episodes e ON e.id = r.episode_id
             WHERE r.automatic = 1",
        )?;
        let out = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(out)
    })?;
    let mut total = 0usize;
    for (uid, pid) in pairs {
        total += reconcile_user_podcast(state, &uid, &pid)?;
    }
    Ok(total)
}

// ---------------------------------------------------------------------------
// Download queue execution with temp files strictly under podcasts_dir
// ---------------------------------------------------------------------------

pub fn episode_dest_path(
    podcasts_dir: &Path,
    podcast_id: &str,
    episode_id: &str,
    audio_url: &str,
) -> PathBuf {
    let ext = url::Url::parse(audio_url)
        .ok()
        .and_then(|u| u.path().rsplit('.').next().map(|e| e.to_lowercase()))
        .filter(|e| {
            matches!(
                e.as_str(),
                "mp3" | "m4a" | "aac" | "ogg" | "opus" | "flac" | "wav" | "webm"
            )
        })
        .unwrap_or_else(|| "mp3".to_string());
    podcasts_dir
        .join(podcast_id)
        .join(format!("{episode_id}.{ext}"))
}

fn load_queued_episodes(state: &AppState) -> ApiResult<Vec<(String, bool)>> {
    state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT e.id, COALESCE(p.slow_download, 0)
             FROM podcast_episodes e
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE e.download_status = 'queued'
             ORDER BY (
                 EXISTS(SELECT 1 FROM podcast_resource_refs r WHERE r.episode_id = e.id AND r.manual = 1)
                 OR EXISTS(SELECT 1 FROM podcast_playback_cache c WHERE c.episode_id = e.id)
             ) DESC, e.created_at DESC
             LIMIT 100",
        )?;
        let out = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get::<_, i64>(1)? != 0)))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(out)
    })
}

pub async fn execute_episode_download(state: &AppState, episode_id: &str) -> ApiResult<PathBuf> {
    struct EpisodeDownloadInfo {
        podcast_id: String,
        podcast_title: String,
        title: String,
        audio_url: String,
        local_path: Option<String>,
        max_retries: u32,
        backoff_base: u64,
        slow_download: bool,
    }

    let info: EpisodeDownloadInfo = state.db.read(|conn| {
        conn.query_row(
            "SELECT e.podcast_id, p.title, e.title, e.audio_url, e.local_path,
                    COALESCE(p.max_retries, 3), COALESCE(p.retry_backoff_base, 5),
                    COALESCE(p.slow_download, 0)
             FROM podcast_episodes e
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE e.id = ?1",
            params![episode_id],
            |r| {
                Ok(EpisodeDownloadInfo {
                    podcast_id: r.get(0)?,
                    podcast_title: r.get(1)?,
                    title: r.get(2)?,
                    audio_url: r.get(3)?,
                    local_path: r.get(4)?,
                    max_retries: r.get::<_, i64>(5)?.clamp(0, 20) as u32,
                    backoff_base: r.get::<_, i64>(6)?.clamp(1, 60) as u64,
                    slow_download: r.get::<_, i64>(7)? != 0,
                })
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("episode_not_found"))
    })?;

    if let Some(existing) =
        cached_audio_path(&state.config.podcasts_dir, info.local_path.as_deref())
    {
        let now = now_epoch();
        let _ = state.db.write(|conn| {
            conn.execute(
                "UPDATE podcast_episodes SET download_status = 'downloaded' WHERE id = ?1",
                params![episode_id],
            )?;
            update_zero_since_after_download(conn, episode_id, now)?;
            Ok(())
        });
        return Ok(existing);
    }

    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE podcast_episodes SET download_status = 'downloading' WHERE id = ?1",
            params![episode_id],
        )?;
        Ok(())
    });

    {
        let mut tracker = download_tracker().lock();
        tracker.failed.remove(episode_id);
        tracker.active.insert(
            episode_id.to_string(),
            json!({
                "episode_id": episode_id,
                "podcast_id": info.podcast_id,
                "podcast_title": info.podcast_title,
                "episode_title": info.title,
                "status": "downloading",
                "slow_mode": info.slow_download,
                "attempt": 0,
                "max_retries": info.max_retries,
                "started_at": now_iso(),
            }),
        );
    }

    let mut shutdown = state.shutdown.subscribe();
    let dest = episode_dest_path(
        &state.config.podcasts_dir,
        &info.podcast_id,
        episode_id,
        &info.audio_url,
    );
    let tmp_dir = state.config.podcasts_dir.join(".tmp");
    let mut last_error = String::from("download_failed");

    for attempt in 0..=info.max_retries {
        if *shutdown.borrow() {
            last_error = "shutdown".to_string();
            break;
        }
        if attempt > 0 {
            let shift = (attempt - 1).min(8);
            let delay = info
                .backoff_base
                .saturating_mul(1u64 << shift)
                .min(DOWNLOAD_BACKOFF_MAX_SECS);
            {
                let mut tracker = download_tracker().lock();
                if let Some(entry) = tracker.active.get_mut(episode_id) {
                    entry["status"] = json!("retrying");
                    entry["attempt"] = json!(attempt);
                    entry["backoff_seconds"] = json!(delay);
                    entry["error"] = json!(last_error);
                }
            }
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(delay)) => {}
                _ = shutdown.changed() => {
                    last_error = "shutdown".to_string();
                    break;
                }
            }
        }

        let url = match resolve_and_validate_url(&info.audio_url, &state.config).await {
            Ok(u) => u,
            Err(e) => {
                last_error = e.detail().to_string();
                break;
            }
        };

        let tmp_path = tmp_dir.join(format!("{episode_id}.{}.part", new_id()));
        let attempt_res = async {
            tokio::fs::create_dir_all(&tmp_dir)
                .await
                .map_err(|e| ApiError::internal(format!("mkdir_tmp: {e}")))?;
            if let Some(parent) = dest.parent() {
                tokio::fs::create_dir_all(parent)
                    .await
                    .map_err(|e| ApiError::internal(format!("mkdir_dest: {e}")))?;
            }
            let resp = state
                .http
                .get(url)
                .send()
                .await
                .map_err(|e| ApiError::BadGateway(format!("download_request: {e}")))?;
            if !resp.status().is_success() {
                return Err(ApiError::BadGateway(format!(
                    "download_http_status: {}",
                    resp.status().as_u16()
                )));
            }
            let mut file = tokio::fs::File::create(&tmp_path)
                .await
                .map_err(|e| ApiError::internal(format!("create_tmp: {e}")))?;
            let mut stream = resp.bytes_stream();
            let mut total_bytes = 0u64;
            while let Some(chunk) = stream.next().await {
                if *shutdown.borrow() {
                    return Err(ApiError::service_unavailable("shutdown"));
                }
                let data =
                    chunk.map_err(|e| ApiError::BadGateway(format!("download_stream: {e}")))?;
                file.write_all(&data)
                    .await
                    .map_err(|e| ApiError::internal(format!("write_tmp: {e}")))?;
                total_bytes += data.len() as u64;
            }
            file.flush()
                .await
                .map_err(|e| ApiError::internal(format!("flush_tmp: {e}")))?;
            file.sync_all()
                .await
                .map_err(|e| ApiError::internal(format!("sync_tmp: {e}")))?;
            drop(file);
            if total_bytes == 0 {
                return Err(ApiError::BadGateway("empty_audio_response".to_string()));
            }
            tokio::fs::rename(&tmp_path, &dest)
                .await
                .map_err(|e| ApiError::internal(format!("rename_dest: {e}")))?;
            Ok::<PathBuf, ApiError>(dest.clone())
        }
        .await;

        match attempt_res {
            Ok(final_path) => {
                let path_str = final_path.to_string_lossy().to_string();
                let now = now_epoch();
                let _ = state.db.write(|conn| {
                    conn.execute(
                        "UPDATE podcast_episodes SET local_path = ?1, download_status = 'downloaded' WHERE id = ?2",
                        params![path_str, episode_id],
                    )?;
                    update_zero_since_after_download(conn, episode_id, now)?;
                    Ok(())
                });
                let mut tracker = download_tracker().lock();
                let mut item = tracker.active.remove(episode_id).unwrap_or_else(|| {
                    json!({
                        "episode_id": episode_id,
                        "podcast_id": info.podcast_id,
                        "episode_title": info.title,
                    })
                });
                item["status"] = json!("downloaded");
                item["completed_at"] = json!(now_iso());
                tracker.recent_completed.push_front(item);
                while tracker.recent_completed.len() > 50 {
                    tracker.recent_completed.pop_back();
                }
                return Ok(final_path);
            }
            Err(err) => {
                let _ = tokio::fs::remove_file(&tmp_path).await;
                last_error = err.detail().to_string();
                if last_error == "shutdown" {
                    break;
                }
                if last_error.contains("429") {
                    let _ = state.db.write(|conn| {
                        conn.execute(
                            "UPDATE podcasts SET slow_download = 1 WHERE id = ?1",
                            params![info.podcast_id],
                        )?;
                        Ok(())
                    });
                }
            }
        }
    }

    let final_status = if last_error == "shutdown" {
        "queued"
    } else {
        "failed"
    };
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE podcast_episodes SET download_status = ?1 WHERE id = ?2 AND download_status = 'downloading'",
            params![final_status, episode_id],
        )?;
        Ok(())
    });
    let mut tracker = download_tracker().lock();
    let mut item = tracker.active.remove(episode_id).unwrap_or_else(|| {
        json!({
            "episode_id": episode_id,
            "podcast_id": info.podcast_id,
            "episode_title": info.title,
        })
    });
    if final_status == "failed" {
        item["status"] = json!("failed");
        item["error"] = json!(last_error);
        item["failed_at"] = json!(now_iso());
        tracker.failed.insert(episode_id.to_string(), item);
    }
    Err(ApiError::BadGateway(last_error))
}

fn update_zero_since_after_download(
    conn: &Connection,
    episode_id: &str,
    now: f64,
) -> ApiResult<()> {
    conn.execute(
        "INSERT OR IGNORE INTO podcast_resource_state (episode_id, protected, zero_since, version)
         VALUES (?1, 0, NULL, 1)",
        params![episode_id],
    )?;
    conn.execute(
        "UPDATE podcast_resource_state
         SET zero_since = CASE
             WHEN EXISTS (SELECT 1 FROM podcast_resource_refs WHERE episode_id = ?1)
               OR EXISTS (SELECT 1 FROM podcast_episode_favorites WHERE episode_id = ?1)
             THEN NULL
             ELSE ?2
         END
         WHERE episode_id = ?1",
        params![episode_id, now],
    )?;
    Ok(())
}

// ---------------------------------------------------------------------------
// Resource synchronization and retention cleanup (protects favorites!)
// ---------------------------------------------------------------------------

pub fn synchronize_resources(conn: &Connection) -> ApiResult<()> {
    let stamp = now_epoch();
    conn.execute(
        "DELETE FROM podcast_resource_leases WHERE expires_at < ?1",
        params![stamp],
    )?;
    conn.execute(
        "INSERT OR IGNORE INTO podcast_resource_state (episode_id, protected, zero_since, version)
         SELECT id, 0, ?1, 1 FROM podcast_episodes
         WHERE local_path IS NOT NULL AND local_path <> ''",
        params![stamp],
    )?;
    conn.execute(
        "UPDATE podcast_resource_state
         SET zero_since = NULL
         WHERE zero_since IS NOT NULL AND (
             EXISTS (SELECT 1 FROM podcast_resource_refs r WHERE r.episode_id = podcast_resource_state.episode_id)
             OR EXISTS (SELECT 1 FROM podcast_episode_favorites f WHERE f.episode_id = podcast_resource_state.episode_id)
         )",
        [],
    )?;
    conn.execute(
        "UPDATE podcast_resource_state
         SET zero_since = COALESCE(zero_since, ?1)
         WHERE zero_since IS NULL
           AND NOT EXISTS (SELECT 1 FROM podcast_resource_refs r WHERE r.episode_id = podcast_resource_state.episode_id)
           AND NOT EXISTS (SELECT 1 FROM podcast_episode_favorites f WHERE f.episode_id = podcast_resource_state.episode_id)",
        params![stamp],
    )?;
    Ok(())
}

#[derive(Debug, Clone)]
pub struct ResourceRow {
    pub id: String,
    pub podcast_id: String,
    pub podcast_title: String,
    pub title: String,
    pub local_path: String,
    pub download_status: String,
    pub protected: bool,
    pub zero_since: Option<f64>,
    pub version: i64,
    pub reference_count: i64,
    pub favorite_count: i64,
    pub leased: bool,
}

pub fn query_resource_rows(conn: &Connection) -> ApiResult<Vec<ResourceRow>> {
    let stamp = now_epoch();
    let mut stmt = conn.prepare(
        "SELECT e.id, e.podcast_id, p.title, e.title, e.local_path, e.download_status,
                COALESCE(s.protected, 0), s.zero_since, COALESCE(s.version, 1),
                (SELECT COUNT(*) FROM podcast_resource_refs r WHERE r.episode_id = e.id),
                (SELECT COUNT(*) FROM podcast_episode_favorites f WHERE f.episode_id = e.id),
                EXISTS (SELECT 1 FROM podcast_resource_leases x WHERE x.episode_id = e.id AND x.expires_at > ?1)
         FROM podcast_episodes e
         JOIN podcasts p ON p.id = e.podcast_id
         LEFT JOIN podcast_resource_state s ON s.episode_id = e.id
         WHERE e.local_path IS NOT NULL AND e.local_path <> ''
         ORDER BY e.id",
    )?;
    let rows = stmt
        .query_map(params![stamp], |r| {
            Ok(ResourceRow {
                id: r.get(0)?,
                podcast_id: r.get(1)?,
                podcast_title: r.get(2)?,
                title: r.get(3)?,
                local_path: r.get(4)?,
                download_status: r.get(5)?,
                protected: r.get::<_, i64>(6)? != 0,
                zero_since: r.get(7)?,
                version: r.get(8)?,
                reference_count: r.get(9)?,
                favorite_count: r.get(10)?,
                leased: r.get::<_, i64>(11)? != 0,
            })
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(rows)
}

pub async fn run_resource_cleanup(
    state: &AppState,
    dry_run: bool,
    automatic: bool,
    podcast_id: Option<&str>,
) -> ApiResult<Value> {
    let (enabled, retention_days) = state.db.read(|conn| {
        let row: Option<(i64, i64)> = conn
            .query_row(
                "SELECT enabled, retention_days FROM podcast_resource_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        Ok(row.map(|(e, d)| (e != 0, d)).unwrap_or((false, 7)))
    })?;

    if automatic && !enabled {
        return Ok(json!({
            "dry_run": dry_run,
            "candidate_count": 0,
            "candidate_bytes": 0,
            "deleted_count": 0,
            "freed_bytes": 0,
            "failed_count": 0,
            "candidates": [],
        }));
    }

    let snapshot = state.db.write(|conn| {
        synchronize_resources(conn)?;
        query_resource_rows(conn)
    })?;

    let mut groups: HashMap<PathBuf, Vec<ResourceRow>> = HashMap::new();
    for row in snapshot {
        if let Some(p) = cached_audio_path(&state.config.podcasts_dir, Some(&row.local_path)) {
            groups.entry(p).or_default().push(row);
        }
    }

    let cutoff = now_epoch() - (retention_days as f64) * 86400.0;
    let active_ids: HashSet<String> = download_tracker().lock().active.keys().cloned().collect();
    let mut candidates = Vec::new();
    let mut candidate_count = 0usize;
    let mut candidate_bytes = 0u64;
    let mut deleted_count = 0usize;
    let mut freed_bytes = 0u64;
    let mut failed_count = 0usize;

    for (path, previous) in groups {
        if let Some(pid) = podcast_id {
            if !previous.iter().any(|r| r.podcast_id == pid) {
                continue;
            }
        }
        let path_str = path.to_string_lossy().to_string();
        let prev_paths: HashSet<String> = previous
            .iter()
            .map(|r| r.local_path.clone())
            .chain(std::iter::once(path_str))
            .collect();

        // Re-check under the SQLite write lock immediately before unlinking.
        let decision = state.db.write(|conn| {
            let aliases: Vec<ResourceRow> = query_resource_rows(conn)?
                .into_iter()
                .filter(|r| prev_paths.contains(&r.local_path))
                .collect();
            if aliases.is_empty() {
                return Ok(None);
            }
            if aliases.iter().any(|r| {
                r.reference_count > 0
                    || r.favorite_count > 0
                    || r.protected
                    || r.leased
                    || matches!(r.download_status.as_str(), "queued" | "downloading")
                    || active_ids.contains(&r.id)
            }) {
                return Ok(None);
            }
            if let Some(pid) = podcast_id {
                if aliases.iter().any(|r| r.podcast_id != pid) {
                    return Ok(None);
                }
            }
            if automatic
                && aliases
                    .iter()
                    .any(|r| r.zero_since.map(|z| z > cutoff).unwrap_or(true))
            {
                return Ok(None);
            }
            let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            if !dry_run {
                match std::fs::remove_file(&path) {
                    Ok(()) => {}
                    Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                    Err(e) => return Err(ApiError::internal(format!("unlink_failed: {e}"))),
                }
                for alias in &aliases {
                    conn.execute(
                        "UPDATE podcast_episodes SET local_path = NULL, download_status = 'none' WHERE id = ?1",
                        params![alias.id],
                    )?;
                    conn.execute(
                        "DELETE FROM podcast_playback_cache WHERE episode_id = ?1",
                        params![alias.id],
                    )?;
                }
            }
            Ok(Some((aliases[0].clone(), size)))
        });

        match decision {
            Ok(Some((primary, size))) => {
                candidate_count += 1;
                candidate_bytes += size;
                candidates.push(json!({
                    "id": primary.id,
                    "podcast_id": primary.podcast_id,
                    "podcast_title": primary.podcast_title,
                    "title": primary.title,
                    "size_bytes": size,
                    "local_path": primary.local_path,
                }));
                if !dry_run {
                    deleted_count += 1;
                    freed_bytes += size;
                }
            }
            Ok(None) => {}
            Err(_) => {
                failed_count += 1;
            }
        }
    }

    Ok(json!({
        "dry_run": dry_run,
        "candidate_count": candidate_count,
        "candidate_bytes": candidate_bytes,
        "deleted_count": deleted_count,
        "freed_bytes": freed_bytes,
        "failed_count": failed_count,
        "candidates": candidates,
    }))
}

// ---------------------------------------------------------------------------
// Identity backfill (normalizes feed URLs & resolves redirect targets)
// ---------------------------------------------------------------------------

pub fn identity_backfill_status(state: &AppState) -> ApiResult<Value> {
    state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT COALESCE(itunes_check_status, 'unchecked') AS status, COUNT(*)
             FROM podcasts GROUP BY 1",
        )?;
        let mut counts = serde_json::Map::new();
        let mut total = 0i64;
        let mut unchecked = 0i64;
        let rows = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?;
        for row in rows {
            let (status, n) = row?;
            total += n;
            if status == "unchecked" || status == "failed" {
                unchecked += n;
            }
            counts.insert(status, json!(n));
        }
        let with_itunes_id: i64 = conn.query_row(
            "SELECT COUNT(*) FROM podcasts WHERE itunes_id IS NOT NULL AND itunes_id <> ''",
            [],
            |r| r.get(0),
        )?;
        Ok(json!({
            "running": false,
            "last_run": Value::Null,
            "total": total,
            "with_itunes_id": with_itunes_id,
            "unchecked": unchecked,
            "counts": counts,
        }))
    })
}

pub async fn run_identity_backfill_once(
    state: &AppState,
    limit: usize,
    retry_unmatched: bool,
) -> ApiResult<Value> {
    let cutoff = (Utc::now() - chrono::Duration::days(NO_MATCH_RETRY_DAYS)).to_rfc3339();
    let limit = limit.clamp(1, 1000) as i64;
    let candidates: Vec<(String, String, Option<String>)> = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, feed_url, resolved_feed_url_normalized
             FROM podcasts
             WHERE (itunes_id IS NULL OR itunes_id = '')
               AND (
                   itunes_check_status IS NULL
                   OR itunes_check_status = 'failed'
                   OR (
                       itunes_check_status = 'no_match'
                       AND (?1 = 1 OR itunes_checked_at IS NULL OR itunes_checked_at < ?2)
                   )
               )
             ORDER BY itunes_check_status IS NOT NULL, created_at, id
             LIMIT ?3",
        )?;
        let out = stmt
            .query_map(params![retry_unmatched as i64, cutoff, limit], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(out)
    })?;

    let shutdown = state.shutdown.subscribe();
    let mut processed = 0usize;
    let mut no_match = 0usize;
    let mut failed = 0usize;

    for (podcast_id, feed_url, existing_resolved) in candidates {
        if *shutdown.borrow() {
            break;
        }
        let normalized = normalize_feed_url(&feed_url);
        let (resolved_norm, fetched) =
            if let Some(existing) = existing_resolved.filter(|s| !s.is_empty()) {
                (Some(existing), true)
            } else {
                match fetch_feed_conditional(state, &podcast_id, &feed_url, false).await {
                    Ok(FeedFetchOutcome::Updated { resolved_url, .. })
                    | Ok(FeedFetchOutcome::NotModified { resolved_url }) => {
                        (Some(normalize_feed_url(&resolved_url)), true)
                    }
                    Err(_) => (None, false),
                }
            };
        let status = if fetched {
            no_match += 1;
            "no_match"
        } else {
            failed += 1;
            "failed"
        };
        let now_str = now_iso();
        state.db.write(|conn| {
            conn.execute(
                "UPDATE podcasts
                 SET feed_url_normalized = ?1,
                     resolved_feed_url_normalized = COALESCE(resolved_feed_url_normalized, ?2),
                     itunes_check_status = ?3,
                     itunes_checked_at = ?4
                 WHERE id = ?5",
                params![normalized, resolved_norm, status, now_str, podcast_id],
            )?;
            Ok(())
        })?;
        processed += 1;
    }

    let mut status = identity_backfill_status(state)?;
    status["processed"] = json!(processed);
    status["matched"] = json!(0);
    status["no_match"] = json!(no_match);
    status["failed"] = json!(failed);
    status["ambiguous"] = json!(0);
    status["stopped_reason"] = json!(if *shutdown.borrow() {
        "stopped"
    } else {
        "done"
    });
    Ok(status)
}
