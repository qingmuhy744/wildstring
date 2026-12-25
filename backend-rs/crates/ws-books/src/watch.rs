//! Background book library watch & automatic incremental scan loop.
//! Stops cleanly when `state.shutdown` fires.

use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, UNIX_EPOCH};

use parking_lot::Mutex;
use rusqlite::params;
use walkdir::WalkDir;
use ws_core::AppState;

use crate::access::{new_id, now_f64};
use crate::libraries::scan_library_sync;

const DEFAULT_POLL_INTERVAL_SECS: u64 = 15;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileSnap {
    rel_path: String,
    size: u64,
    mtime_secs: u64,
}

fn snapshot_sources(sources: &[String]) -> Vec<FileSnap> {
    let mut snaps = Vec::new();
    for root in sources {
        let root_path = Path::new(root);
        if !root_path.is_dir() {
            continue;
        }
        for entry in WalkDir::new(root_path)
            .follow_links(false)
            .into_iter()
            .filter_map(|e| e.ok())
        {
            if !entry.file_type().is_file() {
                continue;
            }
            let path = entry.path();
            let rel_path = path.strip_prefix(root_path).unwrap_or(path);
            if rel_path
                .components()
                .filter_map(|c| c.as_os_str().to_str())
                .any(|s| s.starts_with('.'))
            {
                continue;
            }
            let ext = path
                .extension()
                .and_then(|e| e.to_str())
                .map(|s| s.to_ascii_lowercase())
                .unwrap_or_default();
            if !matches!(ext.as_str(), "epub" | "txt" | "pdf") {
                continue;
            }
            let Ok(meta) = entry.metadata() else {
                continue;
            };
            let mtime_secs = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_secs())
                .unwrap_or(0);
            let rel = path
                .strip_prefix(root_path)
                .unwrap_or(path)
                .to_string_lossy()
                .into_owned();
            snaps.push(FileSnap {
                rel_path: format!("{root}::{rel}"),
                size: meta.len(),
                mtime_secs,
            });
        }
    }
    snaps.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    snaps
}

struct WatchLibrary {
    id: String,
    managed_root: String,
    hardlink: bool,
    sources: Vec<String>,
}

fn load_watched_libraries(state: &AppState) -> Vec<WatchLibrary> {
    let Ok(conn) = state.db.read_conn() else {
        return Vec::new();
    };
    let Ok(mut stmt) = conn.prepare(
        "SELECT id, managed_root, storage_mode \
         FROM book_libraries WHERE storage_backend = 'local'",
    ) else {
        return Vec::new();
    };
    let libs: Vec<(String, String, String)> = stmt
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
        .ok()
        .map(|it| it.filter_map(|r| r.ok()).collect())
        .unwrap_or_default();
    drop(stmt);

    let mut out = Vec::new();
    for (id, managed_root, storage_mode) in libs {
        let Ok(mut s_stmt) = conn.prepare(
            "SELECT root FROM book_library_sources \
             WHERE library_id = ? AND watch_enabled = 1 ORDER BY root ASC",
        ) else {
            continue;
        };
        let sources: Vec<String> = s_stmt
            .query_map(params![id], |r| r.get(0))
            .ok()
            .map(|it| it.filter_map(|r| r.ok()).collect())
            .unwrap_or_default();
        if !sources.is_empty() {
            out.push(WatchLibrary {
                id,
                managed_root,
                hardlink: storage_mode == "hardlink",
                sources,
            });
        }
    }
    out
}

/// Run a single watch tick. Returns the number of libraries scanned.
pub fn run_watch_tick(
    state: &AppState,
    snapshots: &mut HashMap<String, Vec<FileSnap>>,
    busy: &Arc<Mutex<HashSet<String>>>,
) -> usize {
    let libs = load_watched_libraries(state);
    let mut active_ids = HashSet::new();
    let mut triggered = 0usize;

    for lib in libs {
        active_ids.insert(lib.id.clone());
        let current = snapshot_sources(&lib.sources);
        let changed = match snapshots.get(&lib.id) {
            None => {
                // Record initial snapshot; only scan on first tick if files aren't empty
                !current.is_empty()
            }
            Some(prev) => prev != &current,
        };
        snapshots.insert(lib.id.clone(), current);
        if !changed {
            continue;
        }
        {
            let mut b = busy.lock();
            if !b.insert(lib.id.clone()) {
                continue;
            }
        }
        let job_id = new_id();
        let started = now_f64();
        let _ = state.db.write(|conn| {
            conn.execute(
                "INSERT INTO book_scan_jobs (id, library_id, status, started_at) \
                 VALUES (?, ?, 'running', ?)",
                params![job_id, lib.id, started],
            )?;
            Ok(())
        });

        let result = scan_library_sync(
            state,
            &lib.id,
            &lib.managed_root,
            &lib.sources,
            lib.hardlink,
        );
        let finished = now_f64();
        match result {
            Ok((scanned, added, updated)) => {
                let _ = state.db.write(|conn| {
                    conn.execute(
                        "UPDATE book_scan_jobs \
                         SET status = 'completed', scanned_files = ?, added_books = ?, \
                             updated_books = ?, finished_at = ? \
                         WHERE id = ?",
                        params![
                            scanned as i64,
                            added as i64,
                            updated as i64,
                            finished,
                            job_id
                        ],
                    )?;
                    Ok(())
                });
                triggered += 1;
            }
            Err(err) => {
                tracing::warn!(library_id = %lib.id, error = %err, "book watch scan failed");
                let msg = err.to_string();
                let _ = state.db.write(|conn| {
                    conn.execute(
                        "UPDATE book_scan_jobs \
                         SET status = 'failed', error_message = ?, finished_at = ? \
                         WHERE id = ?",
                        params![msg, finished, job_id],
                    )?;
                    Ok(())
                });
            }
        }
        busy.lock().remove(&lib.id);
    }

    snapshots.retain(|k, _| active_ids.contains(k));
    triggered
}

/// Spawn the background book library watcher loop using `ws_core::spawn_periodic`.
/// Stops cleanly on `state.shutdown` and reports status to `state.tasks`.
pub fn spawn_background(state: AppState) {
    let busy = Arc::new(Mutex::new(HashSet::new()));
    let snapshots = Arc::new(Mutex::new(HashMap::<String, Vec<FileSnap>>::new()));
    let interval_secs = std::env::var("WILDSTRING_BOOK_WATCH_INTERVAL_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .unwrap_or(DEFAULT_POLL_INTERVAL_SECS);
    let state_loop = state.clone();

    ws_core::spawn_periodic(
        &state,
        "books.watch",
        Duration::from_secs(interval_secs),
        move || {
            let state_bg = state_loop.clone();
            let busy_bg = busy.clone();
            let snapshots_bg = snapshots.clone();
            async move {
                let mut snap = std::mem::take(&mut *snapshots_bg.lock());
                let returned = tokio::task::spawn_blocking(move || {
                    let _ = run_watch_tick(&state_bg, &mut snap, &busy_bg);
                    snap
                })
                .await
                .map_err(|e| format!("book watch task panicked: {e}"))?;
                *snapshots_bg.lock() = returned;
                Ok::<(), String>(())
            }
        },
    );
}
