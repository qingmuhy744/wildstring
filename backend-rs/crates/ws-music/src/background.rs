//! Background workers for `ws-music`:
//! 1. Automatic import watcher (debounced polling of `library_sources` when
//!    `intake_settings.enabled = 1`; see `contracts/automatic-import.md`).
//! 2. History retention (`retention.py` rules: `edit_history`, finished run tables,
//!    `provider_jobs`, `lyric_scan_batches`, `agent_drafts`/`agent_audit`/notifications,
//!    and unreferenced artwork blobs).
//! 3. Loudness analysis queue (`loudness.py` table `loudness_analysis` using
//!    `ws_media::ffmpeg::measure_loudness_lufs`).
//! 4. Transcoding cache housekeeping (`crate::transcoding::housekeep`, every 60s).
//!
//! Every loop runs via `ws_core::spawn_periodic`, so it shuts down cleanly when
//! `state.shutdown` fires and reports status through `state.tasks`.

use std::collections::{HashMap, HashSet};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::task::spawn_blocking;
use uuid::Uuid;
use walkdir::WalkDir;

use ws_core::{
    error::{ApiError, ApiResult},
    spawn_periodic,
    state::AppState,
};
use ws_media::ffmpeg::measure_loudness_lufs;

const DAY_SECS: i64 = 86_400;
const EDIT_HISTORY_MAX_VERSIONS: i64 = 20;
const EDIT_HISTORY_RETENTION_DAYS: i64 = 180;
const PROVIDER_JOB_RETENTION_DAYS: i64 = 30;
const MCP_REVERT_WINDOW_SECS: i64 = 7 * DAY_SECS;
const ARTWORK_GRACE_SECONDS: i64 = 600;
const WATCHER_TICK_SECS: u64 = 15;
const LOUDNESS_TICK_SECS: u64 = 5;
const TRANSCODE_TICK_SECS: u64 = 60;
const RETENTION_TICK_SECS: u64 = 3600;

/// Spawn all music background workers bound to `state.shutdown`.
pub fn spawn_background(state: AppState) {
    // 1. Automatic import watcher (checks per-library interval_seconds internally).
    {
        let st = state.clone();
        let last_checked: Arc<Mutex<HashMap<String, f64>>> = Arc::new(Mutex::new(HashMap::new()));
        spawn_periodic(
            &state,
            "music.auto_import_watcher",
            Duration::from_secs(WATCHER_TICK_SECS),
            move || {
                let st = st.clone();
                let last_checked = Arc::clone(&last_checked);
                async move {
                    spawn_blocking(move || {
                        let mut guard = last_checked.lock();
                        watch_tick(&st, &mut guard, now_secs()).map(|_| ())
                    })
                    .await
                    .map_err(|e| format!("join_error: {e}"))?
                }
            },
        );
    }

    // 2. Loudness analysis queue consumer.
    {
        let st = state.clone();
        spawn_periodic(
            &state,
            "music.loudness_queue",
            Duration::from_secs(LOUDNESS_TICK_SECS),
            move || {
                let st = st.clone();
                async move {
                    let _ = process_loudness_step(&st).await?;
                    Ok::<(), String>(())
                }
            },
        );
    }

    // 3. Transcoding cache housekeeping every 60s.
    {
        let st = state.clone();
        spawn_periodic(
            &state,
            "music.transcoding_housekeep",
            Duration::from_secs(TRANSCODE_TICK_SECS),
            move || {
                let st = st.clone();
                async move {
                    spawn_blocking(move || crate::transcoding::housekeep(&st))
                        .await
                        .map_err(|e| format!("join_error: {e}"))?;
                    Ok::<(), String>(())
                }
            },
        );
    }

    // 4. Instance-wide history retention hourly.
    {
        let st = state.clone();
        spawn_periodic(
            &state,
            "music.history_retention",
            Duration::from_secs(RETENTION_TICK_SECS),
            move || {
                let st = st.clone();
                async move {
                    spawn_blocking(move || {
                        let _ = cleanup_history(&st, false)?;
                        Ok::<(), String>(())
                    })
                    .await
                    .map_err(|e| format!("join_error: {e}"))?
                }
            },
        );
    }
}

fn now_secs() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

fn sha256_hex(input: &str) -> String {
    hex::encode(Sha256::digest(input.as_bytes()))
}

// ---------------------------------------------------------------------------
// 1. Automatic import watcher (notify-free debounced polling)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct WatchSummary {
    pub libraries_checked: usize,
    pub files_observed: usize,
    pub files_waiting: usize,
    pub imports_run: usize,
    pub imports_failed: usize,
}

#[derive(Debug)]
struct EnabledLibrary {
    library_id: String,
    interval_seconds: f64,
    stable_seconds: f64,
}

fn is_audio_file(path: &Path) -> bool {
    matches!(
        path.extension()
            .and_then(|e| e.to_str())
            .map(|s| s.to_ascii_lowercase())
            .as_deref(),
        Some("mp3" | "flac" | "m4a" | "wav")
    )
}

fn is_hidden(path: &Path) -> bool {
    path.file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|n| n.starts_with('.'))
}

fn file_signature(meta: &std::fs::Metadata) -> String {
    let mtime_ns = meta.mtime() as i128 * 1_000_000_000i128 + meta.mtime_nsec() as i128;
    sha256_hex(&json!([meta.dev(), meta.ino(), meta.len(), mtime_ns.to_string()]).to_string())
}

fn scan_source_files(source_root: &Path) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let walker = WalkDir::new(source_root)
        .follow_links(false)
        .into_iter()
        .filter_entry(|entry| {
            if entry.depth() == 0 {
                return true;
            }
            if entry.path_is_symlink() || is_hidden(entry.path()) {
                return false;
            }
            true
        });
    for entry in walker.flatten() {
        if !entry.file_type().is_file() || !is_audio_file(entry.path()) {
            continue;
        }
        let Ok(meta) = std::fs::symlink_metadata(entry.path()) else {
            continue;
        };
        if !meta.file_type().is_file() {
            continue;
        }
        let Ok(rel) = entry.path().strip_prefix(source_root) else {
            continue;
        };
        out.push((
            rel.to_string_lossy().replace('\\', "/"),
            file_signature(&meta),
        ));
    }
    out
}

/// Poll all enabled libraries whose `interval_seconds` have elapsed since `last_checked`.
pub fn watch_tick(
    state: &AppState,
    last_checked: &mut HashMap<String, f64>,
    now: f64,
) -> Result<WatchSummary, String> {
    let mut summary = WatchSummary {
        libraries_checked: 0,
        files_observed: 0,
        files_waiting: 0,
        imports_run: 0,
        imports_failed: 0,
    };
    let enabled: Vec<EnabledLibrary> = state
        .db
        .read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT s.library_id, s.interval_seconds, s.stable_seconds
                 FROM intake_settings s
                 JOIN libraries l ON l.id = s.library_id
                 WHERE s.enabled = 1 AND l.enabled = 1
                 ORDER BY s.library_id",
            )?;
            let rows = stmt
                .query_map([], |r| {
                    Ok(EnabledLibrary {
                        library_id: r.get(0)?,
                        interval_seconds: r.get::<_, i64>(1)?.clamp(15, 86_400) as f64,
                        stable_seconds: r.get::<_, i64>(2)?.clamp(5, 86_400) as f64,
                    })
                })?
                .collect::<Result<Vec<_>, _>>()?;
            Ok(rows)
        })
        .map_err(|e| e.to_string())?;

    for lib in enabled {
        let prev = last_checked.get(&lib.library_id).copied().unwrap_or(0.0);
        if prev > 0.0 && now - prev < lib.interval_seconds {
            continue;
        }
        last_checked.insert(lib.library_id.clone(), now);
        summary.libraries_checked += 1;

        let sources: Vec<String> = state
            .db
            .read(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT root FROM library_sources
                     WHERE library_id = ?1 AND watch_enabled = 1
                     ORDER BY id",
                )?;
                let rows = stmt
                    .query_map(params![lib.library_id], |r| r.get(0))?
                    .collect::<Result<Vec<_>, _>>()?;
                Ok(rows)
            })
            .map_err(|e| e.to_string())?;

        for source_root_str in sources {
            let source_root = PathBuf::from(&source_root_str);
            if !source_root.is_dir() {
                continue;
            }
            let files = scan_source_files(&source_root);
            summary.files_observed += files.len();
            if files.is_empty() {
                continue;
            }
            let ready_paths = observe_source_files(
                state,
                &lib.library_id,
                &source_root_str,
                &files,
                lib.stable_seconds,
                now,
            )
            .map_err(|e| e.to_string())?;
            summary.files_waiting += files.len().saturating_sub(ready_paths.len());
            if ready_paths.is_empty() {
                continue;
            }
            match crate::importer::import_directory(state, &lib.library_id, &source_root) {
                Ok(_) => {
                    summary.imports_run += 1;
                    let _ = mark_intake_state(
                        state,
                        &lib.library_id,
                        &source_root_str,
                        &ready_paths,
                        "imported",
                        now,
                    );
                }
                Err(err) => {
                    summary.imports_failed += 1;
                    tracing::warn!(
                        library_id = %lib.library_id,
                        source = %source_root_str,
                        error = %err,
                        "automatic import failed"
                    );
                    let _ = mark_intake_state(
                        state,
                        &lib.library_id,
                        &source_root_str,
                        &ready_paths,
                        "failed",
                        now,
                    );
                }
            }
        }
    }
    Ok(summary)
}

fn observe_source_files(
    state: &AppState,
    library_id: &str,
    source_root: &str,
    files: &[(String, String)],
    stable_seconds: f64,
    now: f64,
) -> ApiResult<Vec<(String, String)>> {
    state.db.write(|conn| {
        let tx = conn.transaction()?;
        let mut ready = Vec::new();
        for (rel_path, sig) in files {
            let existing: Option<(String, String, String, f64)> = tx
                .query_row(
                    "SELECT id, signature, state, changed_at
                     FROM intake_items
                     WHERE library_id = ?1 AND source_root = ?2 AND source_path = ?3",
                    params![library_id, source_root, rel_path],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )
                .optional()?;
            match existing {
                None => {
                    let id = Uuid::new_v4().simple().to_string();
                    tx.execute(
                        "INSERT INTO intake_items(id, library_id, source_root, source_path, signature, state, changed_at, updated_at)
                         VALUES (?1, ?2, ?3, ?4, ?5, 'waiting', ?6, ?6)",
                        params![id, library_id, source_root, rel_path, sig, now],
                    )?;
                }
                Some((id, prev_sig, prev_state, changed_at)) => {
                    if prev_sig != *sig {
                        tx.execute(
                            "UPDATE intake_items
                             SET signature = ?1, state = 'waiting', changed_at = ?2, updated_at = ?2, version = version + 1
                             WHERE id = ?3",
                            params![sig, now, id],
                        )?;
                    } else if matches!(prev_state.as_str(), "imported" | "ignored" | "conflict" | "review" | "failed") {
                        // Already settled for this exact file version.
                    } else if prev_state == "ready" || prev_state == "approved" || prev_state == "retry" {
                        ready.push((rel_path.clone(), sig.clone()));
                    } else if now - changed_at >= stable_seconds {
                        tx.execute(
                            "UPDATE intake_items
                             SET state = 'ready', updated_at = ?1, version = version + 1
                             WHERE id = ?2",
                            params![now, id],
                        )?;
                        ready.push((rel_path.clone(), sig.clone()));
                    }
                }
            }
        }
        tx.commit()?;
        Ok(ready)
    })
}

fn mark_intake_state(
    state: &AppState,
    library_id: &str,
    source_root: &str,
    items: &[(String, String)],
    new_state: &str,
    now: f64,
) -> ApiResult<()> {
    state.db.write(|conn| {
        let tx = conn.transaction()?;
        for (rel_path, sig) in items {
            tx.execute(
                "UPDATE intake_items
                 SET state = ?1, updated_at = ?2, version = version + 1
                 WHERE library_id = ?3 AND source_root = ?4 AND source_path = ?5 AND signature = ?6",
                params![new_state, now, library_id, source_root, rel_path, sig],
            )?;
        }
        tx.commit()?;
        Ok(())
    })
}

// ---------------------------------------------------------------------------
// 2. History retention (mirrors Python `retention.py`)
// ---------------------------------------------------------------------------

fn retention_lock() -> &'static Mutex<()> {
    static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(()))
}

fn query_ids(
    conn: &Connection,
    sql: &str,
    args: &[&dyn rusqlite::ToSql],
) -> ApiResult<Vec<String>> {
    let mut stmt = conn.prepare(sql)?;
    let rows = stmt
        .query_map(args, |r| r.get::<_, String>(0))?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(rows)
}

fn json_ids(ids: &[String]) -> String {
    serde_json::to_string(ids).unwrap_or_else(|_| "[]".to_string())
}

fn expired_runs(conn: &Connection, cutoff: i64) -> ApiResult<HashMap<&'static str, Vec<String>>> {
    let mut stmt = conn.prepare(
        "WITH finished(kind,id,library_id,stamp) AS (
             SELECT 'admin_jobs',id,library_id,julianday(coalesce(finished_at,started_at,created_at)) FROM admin_jobs
             WHERE status IN ('completed','completed_with_errors','failed','interrupted','cancelled')
             UNION ALL
             SELECT 'import_runs',id,NULL,julianday(coalesce(finished_at,started_at)) FROM import_runs
             WHERE status IN ('completed','completed_with_errors','failed','interrupted')
               AND id NOT IN (SELECT import_id FROM admin_jobs WHERE import_id IS NOT NULL)
             UNION ALL
             SELECT 'scan_runs',id,library_id,julianday(coalesce(finished_at,started_at)) FROM scan_runs
             WHERE status IN ('completed','completed_with_errors','failed','interrupted')
             UNION ALL
             SELECT 'book_scan_jobs',id,library_id,julianday(coalesce(finished_at,started_at),'unixepoch') FROM book_scan_jobs
             WHERE status IN ('completed','completed_with_errors','failed','cancelled')
             UNION ALL
             SELECT 'agent_tasks',id,library_id,julianday(updated_at) FROM agent_tasks
             WHERE status IN ('succeeded','partial','failed','cancelled')
           ), ranked AS (
             SELECT *,row_number() OVER (
               PARTITION BY kind,library_id ORDER BY stamp DESC,id DESC
             ) AS position FROM finished
           ), expired AS (
             SELECT kind,id FROM ranked WHERE position>20 OR stamp<julianday(?1,'unixepoch')
           )
           SELECT kind,id FROM expired
           WHERE (kind<>'scan_runs' OR (
             id NOT IN (SELECT seen_run FROM tracks)
             AND id NOT IN (SELECT scan_id FROM admin_jobs
                           WHERE scan_id IS NOT NULL AND status IN ('queued','running'))))
             AND (kind<>'book_scan_jobs' OR id NOT IN (
               SELECT first_value(id) OVER (PARTITION BY library_id ORDER BY finished_at DESC,id DESC)
               FROM book_scan_jobs WHERE status='completed' AND library_id IN (
                 SELECT library_id FROM agent_drafts
                 WHERE kind='book_rule' AND status IN ('pending','approved','preview')
               )
             ))
           UNION ALL
           SELECT 'import_runs',i.id FROM import_runs i JOIN admin_jobs j ON i.id=j.import_id
           WHERE i.status IN ('completed','completed_with_errors','failed','interrupted')
             AND j.id IN (SELECT id FROM expired WHERE kind='admin_jobs')",
    )?;
    let mut runs: HashMap<&'static str, Vec<String>> = HashMap::new();
    runs.insert("scan_errors", Vec::new());
    let rows = stmt.query_map(params![cutoff], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
    })?;
    for row in rows {
        let (kind, id) = row?;
        let key = match kind.as_str() {
            "admin_jobs" => "admin_jobs",
            "import_runs" => "import_runs",
            "scan_runs" => "scan_runs",
            "book_scan_jobs" => "book_scan_jobs",
            "agent_tasks" => "agent_tasks",
            _ => continue,
        };
        runs.entry(key).or_default().push(id);
    }
    let scan_runs_json = json_ids(runs.get("scan_runs").map(Vec::as_slice).unwrap_or(&[]));
    let scan_errors = query_ids(
        conn,
        "SELECT id FROM scan_errors WHERE run_id IN (SELECT value FROM json_each(?1))",
        &[&scan_runs_json],
    )?;
    runs.insert("scan_errors", scan_errors);
    Ok(runs)
}

fn expired_inbox(conn: &Connection, now: i64) -> ApiResult<HashMap<&'static str, Vec<String>>> {
    let unread_cutoff = now - 90 * DAY_SECS;
    let read_cutoff = now - 30 * DAY_SECS;
    let notices = query_ids(
        conn,
        "SELECT n.id FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id
         LEFT JOIN agent_drafts d ON d.id=e.draft_id
         LEFT JOIN agent_tasks t ON t.id=e.task_id
         WHERE (d.id IS NULL OR d.status IN ('applied','rejected','reverted'))
           AND (t.id IS NULL OR t.status IN ('succeeded','partial','failed','cancelled'))
           AND CASE WHEN n.read_at IS NULL THEN unixepoch(n.created_at)<?1
                    ELSE unixepoch(n.read_at)<?2 END",
        &[&unread_cutoff, &read_cutoff],
    )?;
    let notices_json = json_ids(&notices);
    let deliveries = query_ids(
        conn,
        "SELECT d.id FROM agent_deliveries d JOIN agent_events e ON e.id=d.event_id
         LEFT JOIN agent_notifications n ON n.event_id=e.id
         WHERE d.status IN ('sent','failed','unknown','cancelled')
           AND (n.id IN (SELECT value FROM json_each(?1))
                OR (n.id IS NULL AND unixepoch(e.created_at)<?2))",
        &[&notices_json, &unread_cutoff],
    )?;
    let deliveries_json = json_ids(&deliveries);
    let events = query_ids(
        conn,
        "SELECT id FROM agent_events WHERE id NOT IN (
             SELECT event_id FROM agent_notifications WHERE id NOT IN (SELECT value FROM json_each(?1))
             UNION ALL
             SELECT event_id FROM agent_deliveries WHERE id NOT IN (SELECT value FROM json_each(?2))
         )",
        &[&notices_json, &deliveries_json],
    )?;
    let mut out = HashMap::new();
    out.insert("agent_notifications", notices);
    out.insert("agent_deliveries", deliveries);
    out.insert("agent_events", events);
    Ok(out)
}

fn expire_cursors(conn: &Connection, rows: &HashMap<&'static str, Vec<String>>) -> ApiResult<()> {
    let empty = Vec::new();
    let drafts = rows.get("agent_drafts").unwrap_or(&empty);
    let notices = rows.get("agent_notifications").unwrap_or(&empty);
    let mut tasks = rows.get("agent_tasks").cloned().unwrap_or_default();
    tasks.extend(rows.get("admin_jobs").cloned().unwrap_or_default());
    if notices.is_empty() && drafts.is_empty() && tasks.is_empty() {
        return Ok(());
    }
    let notices_json = json_ids(notices);
    let drafts_json = json_ids(drafts);
    let tasks_json = json_ids(&tasks);
    let users = query_ids(
        conn,
        "SELECT DISTINCT n.user_id FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id
         WHERE n.id IN (SELECT value FROM json_each(?1))
            OR e.draft_id IN (SELECT value FROM json_each(?2))
            OR e.task_id IN (SELECT value FROM json_each(?3))",
        &[&notices_json, &drafts_json, &tasks_json],
    )?;
    conn.execute(
        "DELETE FROM agent_notification_changes WHERE notification_id IN (SELECT value FROM json_each(?1))",
        params![notices_json],
    )?;
    for user_id in users {
        conn.execute(
            "DELETE FROM agent_notification_changes WHERE user_id=?1 AND notification_id GLOB 'retention*'",
            params![user_id],
        )?;
        conn.execute(
            "INSERT INTO agent_notification_changes(notification_id,user_id) VALUES ('retention',?1)",
            params![user_id],
        )?;
        let boundary = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO agent_inbox_state(user_id,expired_through) VALUES (?1,?2)
             ON CONFLICT(user_id) DO UPDATE SET expired_through=excluded.expired_through",
            params![user_id, boundary],
        )?;
    }
    Ok(())
}

fn is_sha256_hex(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn referenced_artwork(
    conn: &Connection,
    excluded_drafts: &[String],
    excluded_history: &[String],
) -> ApiResult<HashSet<String>> {
    let drafts_json = json_ids(excluded_drafts);
    let history_json = json_ids(excluded_history);
    let mut stmt = conn.prepare(
        "WITH drafts AS (
             SELECT payload, revert_values, status FROM agent_drafts
             WHERE kind IN ('cover','metadata_batch')
               AND id NOT IN (SELECT value FROM json_each(?1))
               AND status IN ('pending','approved','preview','applied')
           ), history AS (
             SELECT before_snapshot,after_snapshot FROM edit_history
             WHERE object_kind='cover'
               AND id NOT IN (SELECT value FROM json_each(?2))
           )
           SELECT a.filename FROM artwork_choices a JOIN tracks t ON t.id=a.track_id
           UNION
           SELECT coalesce(json_extract(payload,'$.image_sha256'),
                           json_extract(payload,'$.cover_snapshot.image_sha256'))
           FROM drafts WHERE status<>'applied'
           UNION
           SELECT json_extract(item.value,'$.filename')
           FROM drafts, json_each(coalesce(json_extract(revert_values,'$.targets'),
                                            json_extract(revert_values,'$.cover.targets'))) item
           WHERE status='applied'
           UNION
           SELECT json_extract(item.value,'$.filename') FROM history,
               json_each(before_snapshot,'$.tracks') item
           UNION
           SELECT json_extract(item.value,'$.filename') FROM history,
               json_each(after_snapshot,'$.tracks') item",
    )?;
    let rows = stmt.query_map(params![drafts_json, history_json], |r| {
        r.get::<_, Option<String>>(0)
    })?;
    let mut keys = HashSet::new();
    for row in rows {
        if let Some(key) = row? {
            if is_sha256_hex(&key) {
                keys.insert(key);
            }
        }
    }
    Ok(keys)
}

fn cleanup_artwork_dir(
    conn: &Connection,
    folder: &Path,
    rows: &HashMap<&'static str, Vec<String>>,
    preview: bool,
    now: i64,
) -> ApiResult<(usize, u64)> {
    let Ok(folder_meta) = std::fs::symlink_metadata(folder) else {
        return Ok((0, 0));
    };
    if folder_meta.file_type().is_symlink() || !folder_meta.is_dir() {
        return Ok((0, 0));
    }
    let empty = Vec::new();
    let excluded_drafts = if preview {
        rows.get("agent_drafts").unwrap_or(&empty).as_slice()
    } else {
        &[]
    };
    let excluded_history = if preview {
        rows.get("edit_history").unwrap_or(&empty).as_slice()
    } else {
        &[]
    };
    let protected = referenced_artwork(conn, excluded_drafts, excluded_history)?;
    let mut count = 0usize;
    let mut size = 0u64;
    let Ok(entries) = std::fs::read_dir(folder) else {
        return Ok((0, 0));
    };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if protected.contains(&name) || !is_sha256_hex(&name) {
            continue;
        }
        let path = entry.path();
        let Ok(info) = std::fs::symlink_metadata(&path) else {
            continue;
        };
        if !info.file_type().is_file() || info.mtime() >= now - ARTWORK_GRACE_SECONDS {
            continue;
        }
        if !preview {
            let _ = std::fs::remove_file(&path);
        }
        count += 1;
        size += info.len();
    }
    Ok((count, size))
}

/// Run instance-wide history retention (matching Python `retention.cleanup_history`).
/// Returns `Ok(None)` if another cleanup is already running.
pub fn cleanup_history(state: &AppState, preview: bool) -> Result<Option<Value>, String> {
    let Some(_guard) = retention_lock().try_lock() else {
        return Ok(None);
    };
    let now = now_secs() as i64;
    let artwork_dir = state.config.data_dir.join("artwork");

    let collect_expired =
        |conn: &Connection| -> ApiResult<(Value, HashMap<&'static str, Vec<String>>)> {
            let drafts = query_ids(
            conn,
            "WITH expired AS (
                 SELECT id FROM agent_drafts
                 WHERE (status IN ('rejected','reverted') AND unixepoch(coalesce(reverted_at,updated_at))<?1)
                    OR (status='applied' AND unixepoch(updated_at)<?2
                        AND unixepoch(coalesce(json_extract(revert_values,'$.applied_at'),updated_at))<?3)
             )
             SELECT id FROM expired WHERE id NOT IN (
                 SELECT json_extract(payload,'$.cover_draft_id') FROM agent_drafts
                 WHERE kind='metadata_batch' AND status='applied' AND id NOT IN (SELECT id FROM expired)
                   AND json_extract(payload,'$.cover_draft_id') IS NOT NULL
             )",
            &[
                &(now - 30 * DAY_SECS),
                &(now - 90 * DAY_SECS),
                &(now - MCP_REVERT_WINDOW_SECS),
            ],
        )?;
            let drafts_json = json_ids(&drafts);
            let audits = query_ids(
                conn,
                "SELECT id FROM agent_audit WHERE unixepoch(created_at)<?1
             OR draft_id IN (SELECT value FROM json_each(?2))",
                &[&(now - 180 * DAY_SECS), &drafts_json],
            )?;
            let batches = query_ids(
            conn,
            "WITH ranked AS (
                 SELECT id,updated_at,row_number() OVER (
                     PARTITION BY library_id ORDER BY updated_at DESC,id DESC
                 ) AS position FROM lyric_scan_batches WHERE status IN ('completed','cancelled','failed')
             )
             SELECT id FROM ranked WHERE (position>10 OR updated_at<?1)
               AND id NOT IN (SELECT batch_id FROM lyric_scan_items WHERE status IN ('queued','running'))
               AND id NOT IN (
                   SELECT json_extract(payload,'$.scan_id') FROM agent_drafts
                   WHERE kind='lyrics_batch' AND status IN ('pending','approved','preview')
                     AND json_extract(payload,'$.scan_id') IS NOT NULL
               )",
            &[&(now - 30 * DAY_SECS)],
        )?;
            let jobs = query_ids(
            conn,
            "WITH draft_refs AS (
                 SELECT j.value FROM agent_drafts d,json_tree(d.payload) j
                 WHERE d.status IN ('pending','approved','preview')
                   AND d.kind IN ('metadata','metadata_batch','cover')
                   AND j.key IN ('suggestion_id','source_suggestion_id')
             )
             SELECT id FROM provider_jobs
             WHERE status IN ('completed','failed','no_match','stale','cancelled') AND updated_at<?1
               AND id NOT IN (
                   SELECT s.job_id FROM metadata_suggestions s LEFT JOIN track_metadata m ON m.track_id=s.track_id
                   WHERE (s.status='pending' AND s.metadata_version=m.version
                          AND (s.fields<>'{}' OR s.cover_url IS NOT NULL))
                      OR s.id IN (SELECT value FROM draft_refs)
               )
               AND id NOT IN (
                   SELECT job_id FROM provider_refresh_members WHERE batch_id IN (
                       SELECT m.batch_id FROM provider_refresh_members m JOIN provider_jobs j ON j.id=m.job_id
                       WHERE j.status IN ('queued','running')
                   )
               )",
            &[&(now - PROVIDER_JOB_RETENTION_DAYS * DAY_SECS)],
        )?;
            let history = query_ids(
                conn,
                "WITH ranked AS (
                 SELECT id,created_at,row_number() OVER (
                     PARTITION BY library_id,object_kind,object_id ORDER BY created_at DESC,id DESC
                 ) AS position FROM edit_history
             )
             SELECT id FROM ranked WHERE position>?1 OR unixepoch(created_at)<?2",
                &[
                    &EDIT_HISTORY_MAX_VERSIONS,
                    &(now - EDIT_HISTORY_RETENTION_DAYS * DAY_SECS),
                ],
            )?;
            let runs = expired_runs(conn, now - 90 * DAY_SECS)?;
            let inbox = expired_inbox(conn, now)?;
            let counts = json!({
                "drafts": drafts.len(),
                "audits": audits.len(),
                "lyric_scans": batches.len(),
                "provider_jobs": jobs.len(),
                "runs": runs.values().map(Vec::len).sum::<usize>(),
                "notifications": inbox.values().map(Vec::len).sum::<usize>(),
                "edit_history": history.len(),
            });
            let mut rows: HashMap<&'static str, Vec<String>> = HashMap::new();
            rows.insert("agent_drafts", drafts);
            rows.insert("agent_audit", audits);
            rows.insert("lyric_scan_batches", batches);
            rows.insert("provider_jobs", jobs);
            rows.insert("edit_history", history);
            for (k, v) in inbox {
                rows.insert(k, v);
            }
            for (k, v) in runs {
                rows.insert(k, v);
            }
            Ok((counts, rows))
        };

    // Delete order respects foreign keys (children before parents).
    const DELETE_ORDER: &[&str] = &[
        "scan_errors",
        "agent_notifications",
        "agent_deliveries",
        "agent_events",
        "agent_audit",
        "agent_drafts",
        "lyric_scan_batches",
        "provider_jobs",
        "edit_history",
        "admin_jobs",
        "import_runs",
        "scan_runs",
        "book_scan_jobs",
        "agent_tasks",
    ];

    let (mut counts, artwork_count, artwork_bytes) = if preview {
        state
            .db
            .read(|conn| {
                let (counts, rows) = collect_expired(conn)?;
                let (art_n, art_b) = cleanup_artwork_dir(conn, &artwork_dir, &rows, true, now)?;
                Ok((counts, art_n, art_b))
            })
            .map_err(|e| e.to_string())?
    } else {
        state
            .db
            .write(|conn| {
                let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
                let (counts, rows) = collect_expired(&tx)?;
                expire_cursors(&tx, &rows)?;
                for table in DELETE_ORDER {
                    let Some(ids) = rows.get(table) else {
                        continue;
                    };
                    if ids.is_empty() {
                        continue;
                    }
                    let encoded = json_ids(ids);
                    if *table == "lyric_scan_batches" || *table == "provider_jobs" {
                        tx.execute(
                            "DELETE FROM library_job_owners WHERE kind=?1 AND id IN (SELECT value FROM json_each(?2))",
                            params![*table, encoded],
                        )?;
                    }
                    // Table names come strictly from the fixed DELETE_ORDER constant.
                    let sql = format!(
                        "DELETE FROM {table} WHERE id IN (SELECT value FROM json_each(?1))"
                    );
                    tx.execute(&sql, params![encoded])?;
                }
                tx.commit()?;
                // Only unlink blobs after DB deletions have committed.
                let (art_n, art_b) = cleanup_artwork_dir(conn, &artwork_dir, &rows, false, now)?;
                Ok((counts, art_n, art_b))
            })
            .map_err(|e| e.to_string())?
    };

    if let Some(obj) = counts.as_object_mut() {
        obj.insert("artwork".to_string(), json!(artwork_count));
    }
    Ok(Some(json!({
        "preview": preview,
        "counts": counts,
        "artwork_bytes": artwork_bytes,
    })))
}

// ---------------------------------------------------------------------------
// 3. Loudness analysis queue consumer (mirrors Python `loudness.py`)
// ---------------------------------------------------------------------------

pub fn loudness_source_version(path: &str, size_bytes: i64, mtime_ns: i64) -> String {
    sha256_hex(&json!([path, size_bytes, mtime_ns]).to_string())
}

/// Claim and execute one queued `loudness_analysis` job, if present.
/// Returns `Ok(true)` if a job was processed, `Ok(false)` if the queue was empty.
pub async fn process_loudness_step(state: &AppState) -> Result<bool, String> {
    let claimed: Option<(String, String)> = state
        .db
        .write(|conn| {
            let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
            let row: Option<(String, String)> = tx
                .query_row(
                    "SELECT track_id, file_version FROM loudness_analysis
                     WHERE status = 'queued' ORDER BY updated_at LIMIT 1",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            if let Some((ref track_id, _)) = row {
                tx.execute(
                    "UPDATE loudness_analysis SET status = 'running', updated_at = ?1 WHERE track_id = ?2",
                    params![now_secs(), track_id],
                )?;
            }
            tx.commit()?;
            Ok(row)
        })
        .map_err(|e| e.to_string())?;

    let Some((track_id, expected_version)) = claimed else {
        return Ok(false);
    };

    let track_info: Option<(String, String, i64, i64)> = state
        .db
        .read(|conn| {
            Ok(conn
                .query_row(
                    "SELECT l.root, t.path, t.size_bytes, t.mtime_ns
                     FROM tracks t JOIN libraries l ON l.id = t.library_id
                     WHERE t.id = ?1 AND t.status = 'available'",
                    params![track_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )
                .optional()?)
        })
        .map_err(|e| e.to_string())?;

    let Some((lib_root, rel_path, size_bytes, mtime_ns)) = track_info else {
        mark_loudness_failed(state, &track_id, "loudness_source_changed")?;
        return Ok(true);
    };
    if loudness_source_version(&rel_path, size_bytes, mtime_ns) != expected_version {
        mark_loudness_failed(state, &track_id, "loudness_source_changed")?;
        return Ok(true);
    }

    let abs_path = Path::new(&lib_root).join(&rel_path);
    match measure_loudness_lufs(&abs_path).await {
        Ok(Some(integrated_lufs)) if integrated_lufs.is_finite() => {
            let track_gain = (-18.0 - integrated_lufs).clamp(-60.0, 60.0);
            // Honest gap: ws_media::ffmpeg::measure_loudness_lufs does not return true peak.
            state
                .db
                .write(|conn| {
                    conn.execute(
                        "UPDATE loudness_analysis
                         SET status = 'completed', track_gain = ?1, track_peak = NULL, error = NULL, updated_at = ?2
                         WHERE track_id = ?3 AND file_version = ?4",
                        params![track_gain, now_secs(), track_id, expected_version],
                    )?;
                    Ok(())
                })
                .map_err(|e: ApiError| e.to_string())?;
        }
        Ok(_) => {
            mark_loudness_failed(state, &track_id, "loudness_silence_or_invalid")?;
        }
        Err(_) => {
            mark_loudness_failed(state, &track_id, "loudness_analysis_failed")?;
        }
    }
    Ok(true)
}

fn mark_loudness_failed(state: &AppState, track_id: &str, code: &str) -> Result<(), String> {
    state
        .db
        .write(|conn| {
            conn.execute(
                "UPDATE loudness_analysis SET status = 'failed', error = ?1, updated_at = ?2 WHERE track_id = ?3",
                params![code, now_secs(), track_id],
            )?;
            Ok(())
        })
        .map_err(|e: ApiError| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::Command;
    use tempfile::TempDir;
    use ws_core::{config::Config, db::Db};

    fn test_state() -> (TempDir, AppState) {
        let tmp = TempDir::new().unwrap();
        let data_dir = tmp.path().join("data");
        let music_dir = tmp.path().join("music");
        std::fs::create_dir_all(&data_dir).unwrap();
        std::fs::create_dir_all(&music_dir).unwrap();
        let config = Config::for_test(&data_dir, &music_dir);
        let db = Db::open(config.db_path()).unwrap();
        let state = AppState::new(config, db);
        (tmp, state)
    }

    fn seed_library(state: &AppState, id: &str, root: &Path) {
        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO libraries(id, root, name, enabled) VALUES (?1, ?2, 'Test', 1)",
                    params![id, root.to_string_lossy().to_string()],
                )?;
                Ok(())
            })
            .unwrap();
    }

    #[test]
    fn watcher_debounces_and_imports_after_stable_period() {
        let (tmp, state) = test_state();
        let lib_root = tmp.path().join("lib");
        let src_root = tmp.path().join("src");
        std::fs::create_dir_all(&lib_root).unwrap();
        std::fs::create_dir_all(&src_root).unwrap();
        seed_library(&state, "lib1", &lib_root);

        // Generate a tiny valid audio file via ffmpeg.
        let audio = src_root.join("sample.flac");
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
                "title=Watcher Song",
                "-metadata",
                "artist=Watcher Artist",
                "-metadata",
                "album=Watcher Album",
            ])
            .arg(&audio)
            .status()
            .expect("ffmpeg must be installed");
        assert!(status.success());

        // Hidden file and symlink must be ignored.
        std::fs::write(src_root.join(".hidden.flac"), b"nope").unwrap();

        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO library_sources(library_id, id, root, watch_enabled) VALUES ('lib1', 'src1', ?1, 1)",
                    params![src_root.to_string_lossy().to_string()],
                )?;
                conn.execute(
                    "INSERT INTO intake_settings(library_id, enabled, interval_seconds, stable_seconds, version)
                     VALUES ('lib1', 1, 15, 10, 1)",
                    [],
                )?;
                Ok(())
            })
            .unwrap();

        let mut last = HashMap::new();
        let t0 = 1_000.0;
        let r1 = watch_tick(&state, &mut last, t0).unwrap();
        assert_eq!(r1.libraries_checked, 1);
        assert_eq!(r1.files_observed, 1);
        assert_eq!(r1.imports_run, 0);

        // Within interval -> skipped.
        let r2 = watch_tick(&state, &mut last, t0 + 5.0).unwrap();
        assert_eq!(r2.libraries_checked, 0);

        // Past interval AND stable_seconds -> imported!
        let r3 = watch_tick(&state, &mut last, t0 + 20.0).unwrap();
        assert_eq!(r3.libraries_checked, 1);
        assert_eq!(r3.imports_run, 1);
        assert_eq!(r3.imports_failed, 0);

        let track_count: i64 = state
            .db
            .read(|conn| Ok(conn.query_row("SELECT COUNT(*) FROM tracks", [], |r| r.get(0))?))
            .unwrap();
        assert_eq!(track_count, 1);

        let intake_state: String = state
            .db
            .read(|conn| {
                Ok(conn.query_row(
                    "SELECT state FROM intake_items WHERE source_path = 'sample.flac'",
                    [],
                    |r| r.get(0),
                )?)
            })
            .unwrap();
        assert_eq!(intake_state, "imported");
    }

    #[test]
    fn retention_purges_old_edit_history_and_finished_runs() {
        let (tmp, state) = test_state();
        let lib_root = tmp.path().join("lib");
        std::fs::create_dir_all(&lib_root).unwrap();
        seed_library(&state, "lib1", &lib_root);

        let now = now_secs() as i64;
        state
            .db
            .write(|conn| {
                // Insert 25 edit_history versions for the same object (cap is 20).
                for i in 0..25 {
                    let ts = chrono::DateTime::from_timestamp(now - (25 - i) * 60, 0)
                        .unwrap()
                        .to_rfc3339();
                    conn.execute(
                        "INSERT INTO edit_history(id, library_id, object_kind, object_id, user_id, source, before_snapshot, after_snapshot, created_at)
                         VALUES (?1, 'lib1', 'track_metadata', 't1', 'admin', 'web', '{}', '{}', ?2)",
                        params![format!("eh-{i:02}"), ts],
                    )?;
                }
                // Insert one very old edit_history row (> 180 days).
                let old_ts = chrono::DateTime::from_timestamp(now - 200 * DAY_SECS, 0)
                    .unwrap()
                    .to_rfc3339();
                conn.execute(
                    "INSERT INTO edit_history(id, library_id, object_kind, object_id, user_id, source, before_snapshot, after_snapshot, created_at)
                     VALUES ('eh-old', 'lib1', 'track_metadata', 't2', 'admin', 'web', '{}', '{}', ?1)",
                    params![old_ts],
                )?;
                // Insert an old unreferenced scan_run (> 90 days) and a recent one.
                let old_run_ts = chrono::DateTime::from_timestamp(now - 100 * DAY_SECS, 0)
                    .unwrap()
                    .to_rfc3339();
                let new_run_ts = chrono::DateTime::from_timestamp(now - 60, 0)
                    .unwrap()
                    .to_rfc3339();
                conn.execute(
                    "INSERT INTO scan_runs(id, library_id, status, started_at, finished_at, counts)
                     VALUES ('run-old', 'lib1', 'completed', ?1, ?1, '{}')",
                    params![old_run_ts],
                )?;
                conn.execute(
                    "INSERT INTO scan_runs(id, library_id, status, started_at, finished_at, counts)
                     VALUES ('run-new', 'lib1', 'completed', ?1, ?1, '{}')",
                    params![new_run_ts],
                )?;
                Ok(())
            })
            .unwrap();

        let preview = cleanup_history(&state, true).unwrap().unwrap();
        assert_eq!(preview["preview"], true);
        assert_eq!(preview["counts"]["edit_history"], 6); // 5 excess + 1 expired
        assert_eq!(preview["counts"]["runs"], 1);

        let report = cleanup_history(&state, false).unwrap().unwrap();
        assert_eq!(report["preview"], false);
        assert_eq!(report["counts"]["edit_history"], 6);
        assert_eq!(report["counts"]["runs"], 1);

        let remaining_eh: i64 = state
            .db
            .read(|conn| Ok(conn.query_row("SELECT COUNT(*) FROM edit_history", [], |r| r.get(0))?))
            .unwrap();
        assert_eq!(remaining_eh, 20);
        let remaining_runs: Vec<String> = state
            .db
            .read(|conn| {
                let mut stmt = conn.prepare("SELECT id FROM scan_runs ORDER BY id")?;
                let rows = stmt
                    .query_map([], |r| r.get(0))?
                    .collect::<Result<Vec<_>, _>>()?;
                Ok(rows)
            })
            .unwrap();
        assert_eq!(remaining_runs, vec!["run-new".to_string()]);
    }

    #[tokio::test]
    async fn loudness_worker_processes_queued_track() {
        let (tmp, state) = test_state();
        let lib_root = tmp.path().join("lib");
        std::fs::create_dir_all(&lib_root).unwrap();
        seed_library(&state, "lib1", &lib_root);

        let audio = lib_root.join("tone.flac");
        let status = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-y",
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=1000:duration=2",
                "-c:a",
                "flac",
            ])
            .arg(&audio)
            .status()
            .expect("ffmpeg must be installed");
        assert!(status.success());

        let meta = std::fs::metadata(&audio).unwrap();
        let size = meta.len() as i64;
        let mtime_ns = meta.mtime() * 1_000_000_000 + meta.mtime_nsec();
        let file_version = loudness_source_version("tone.flac", size, mtime_ns);

        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO scan_runs(id, library_id, status, started_at, counts) VALUES ('r1', 'lib1', 'completed', '2026-01-01T00:00:00Z', '{}')",
                    [],
                )?;
                conn.execute(
                    "INSERT INTO tracks(id, library_id, path, title, title_source, artists, album_artists, duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run, search_text)
                     VALUES ('t1', 'lib1', 'tone.flac', 'Tone', 'tag', '[]', '[]', 2000, 'flac', 0, ?1, ?2, 'available', 'r1', 'tone')",
                    params![size, mtime_ns],
                )?;
                conn.execute(
                    "INSERT INTO loudness_analysis(track_id, file_version, track_gain, track_peak, status, error, updated_at)
                     VALUES ('t1', ?1, NULL, NULL, 'queued', NULL, ?2)",
                    params![file_version, now_secs()],
                )?;
                Ok(())
            })
            .unwrap();

        assert!(process_loudness_step(&state).await.unwrap());
        assert!(!process_loudness_step(&state).await.unwrap());

        let (status, gain): (String, Option<f64>) = state
            .db
            .read(|conn| {
                Ok(conn.query_row(
                    "SELECT status, track_gain FROM loudness_analysis WHERE track_id = 't1'",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )?)
            })
            .unwrap();
        assert_eq!(status, "completed");
        assert!(gain.is_some());
    }
}
