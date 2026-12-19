use std::cell::RefCell;
use std::collections::HashSet;
use std::path::Path;
use std::sync::Arc;
use std::time::Instant;

use parking_lot::Mutex;
use r2d2::{Pool, PooledConnection};
use r2d2_sqlite::SqliteConnectionManager;
use rusqlite::functions::FunctionFlags;
use rusqlite::{Connection, OpenFlags};
use serde::Serialize;

use crate::error::{ApiError, ApiResult};
use crate::timing;

pub const SCHEMA_VERSION: i64 = 86;
const SCHEMA_SQL: &str = include_str!("schema_v86.sql");

#[derive(Debug, Clone)]
pub struct SqlScope {
    pub user_id: String,
    pub library_id: Option<String>,
    /// None = unrestricted (owner / unscoped internal query)
    pub allowed_libraries: Option<HashSet<String>>,
}

impl Default for SqlScope {
    fn default() -> Self {
        Self {
            user_id: "admin".to_string(),
            library_id: None,
            allowed_libraries: None,
        }
    }
}

thread_local! {
    static CURRENT_SCOPE: RefCell<SqlScope> = RefCell::new(SqlScope::default());
}

pub fn with_sql_scope<R>(scope: &SqlScope, f: impl FnOnce() -> R) -> R {
    CURRENT_SCOPE.with(|cell| {
        let prev = cell.replace(scope.clone());
        let out = f();
        cell.replace(prev);
        out
    })
}

fn register_udfs(conn: &Connection) -> rusqlite::Result<()> {
    conn.create_scalar_function(
        "active_user",
        0,
        FunctionFlags::SQLITE_UTF8,
        |_ctx| {
            Ok(CURRENT_SCOPE.with(|cell| cell.borrow().user_id.clone()))
        },
    )?;
    conn.create_scalar_function(
        "active_library",
        0,
        FunctionFlags::SQLITE_UTF8,
        |_ctx| {
            Ok(CURRENT_SCOPE.with(|cell| cell.borrow().library_id.clone()))
        },
    )?;
    conn.create_scalar_function(
        "library_visible",
        1,
        FunctionFlags::SQLITE_UTF8,
        |ctx| {
            let lib_id: Option<String> = ctx.get(0)?;
            let Some(lib_id) = lib_id else {
                return Ok(0i64);
            };
            Ok(CURRENT_SCOPE.with(|cell| {
                let scope = cell.borrow();
                match &scope.allowed_libraries {
                    None => 1i64,
                    Some(set) => {
                        if set.contains(&lib_id) {
                            1i64
                        } else {
                            0i64
                        }
                    }
                }
            }))
        },
    )?;
    Ok(())
}

fn apply_pragmas(conn: &Connection, read_only: bool) -> rusqlite::Result<()> {
    if !read_only {
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA synchronous = NORMAL;
             PRAGMA foreign_keys = ON;
             PRAGMA busy_timeout = 15000;
             PRAGMA temp_store = MEMORY;
             PRAGMA cache_size = -32768;
             PRAGMA mmap_size = 268435456;",
        )?;
    } else {
        conn.execute_batch(
            "PRAGMA query_only = ON;
             PRAGMA busy_timeout = 15000;
             PRAGMA temp_store = MEMORY;
             PRAGMA cache_size = -32768;
             PRAGMA mmap_size = 268435456;",
        )?;
    }
    Ok(())
}

#[derive(Debug)]
struct ReaderInit;

impl r2d2::CustomizeConnection<Connection, rusqlite::Error> for ReaderInit {
    fn on_acquire(&self, conn: &mut Connection) -> Result<(), rusqlite::Error> {
        apply_pragmas(conn, true)?;
        register_udfs(conn)?;
        Ok(())
    }
}

pub struct Db {
    path: std::path::PathBuf,
    writer: Arc<Mutex<Connection>>,
    readers: Pool<SqliteConnectionManager>,
}

pub struct DbReadGuard {
    conn: PooledConnection<SqliteConnectionManager>,
}

impl std::ops::Deref for DbReadGuard {
    type Target = Connection;
    fn deref(&self) -> &Self::Target {
        &self.conn
    }
}

impl Db {
    pub fn open(path: impl AsRef<Path>) -> anyhow::Result<Self> {
        let path = path.as_ref().to_path_buf();
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let writer_conn = Connection::open(&path)?;
        apply_pragmas(&writer_conn, false)?;
        register_udfs(&writer_conn)?;

        let current_ver: i64 =
            writer_conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        if current_ver == 0 {
            writer_conn.execute_batch(SCHEMA_SQL)?;
        } else if current_ver < SCHEMA_VERSION {
            // Re-apply idempotent IF NOT EXISTS schema definitions when upgrading older DBs
            writer_conn.execute_batch(SCHEMA_SQL)?;
        }

        let manager = SqliteConnectionManager::file(&path).with_flags(
            OpenFlags::SQLITE_OPEN_READ_ONLY
                | OpenFlags::SQLITE_OPEN_NO_MUTEX
                | OpenFlags::SQLITE_OPEN_URI,
        );
        let readers = Pool::builder()
            .max_size(16)
            .min_idle(Some(2))
            .connection_customizer(Box::new(ReaderInit))
            .build(manager)?;

        Ok(Self {
            path,
            writer: Arc::new(Mutex::new(writer_conn)),
            readers,
        })
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn read_conn(&self) -> ApiResult<DbReadGuard> {
        let conn = self
            .readers
            .get()
            .map_err(|e| ApiError::internal(format!("db_pool_error: {e}")))?;
        Ok(DbReadGuard { conn })
    }

    /// Execute a read-only closure on the WAL reader pool, tracking elapsed time for Server-Timing.
    pub fn read<R>(&self, f: impl FnOnce(&Connection) -> ApiResult<R>) -> ApiResult<R> {
        let start = Instant::now();
        let conn = self.read_conn()?;
        let out = f(&conn);
        timing::record_db_elapsed(start.elapsed());
        out
    }

    /// Execute a read-only closure with an explicit SqlScope (for personal_tracks view / UDFs).
    pub fn read_scoped<R>(
        &self,
        scope: &SqlScope,
        f: impl FnOnce(&Connection) -> ApiResult<R>,
    ) -> ApiResult<R> {
        let start = Instant::now();
        let conn = self.read_conn()?;
        let out = with_sql_scope(scope, || f(&conn));
        timing::record_db_elapsed(start.elapsed());
        out
    }

    /// Execute a write closure on the serialized writer connection, tracking elapsed time.
    pub fn write<R>(&self, f: impl FnOnce(&mut Connection) -> ApiResult<R>) -> ApiResult<R> {
        let start = Instant::now();
        let mut conn = self.writer.lock();
        let out = f(&mut conn);
        timing::record_db_elapsed(start.elapsed());
        out
    }

    /// Execute a write closure inside an explicit SQLite transaction with SqlScope.
    pub fn write_scoped<R>(
        &self,
        scope: &SqlScope,
        f: impl FnOnce(&mut Connection) -> ApiResult<R>,
    ) -> ApiResult<R> {
        let start = Instant::now();
        let mut conn = self.writer.lock();
        let out = with_sql_scope(scope, || f(&mut conn));
        timing::record_db_elapsed(start.elapsed());
        out
    }

    pub fn data_version(&self) -> i64 {
        self.read_conn()
            .and_then(|c| {
                c.query_row("PRAGMA data_version", [], |r| r.get(0))
                    .map_err(ApiError::from)
            })
            .unwrap_or(0)
    }

    pub fn total_changes_seq(&self) -> (i64, i64) {
        self.read_conn()
            .and_then(|c| {
                let dv: i64 = c.query_row("PRAGMA data_version", [], |r| r.get(0))?;
                let schema_ver: i64 = c.query_row("PRAGMA schema_version", [], |r| r.get(0))?;
                Ok((dv, schema_ver))
            })
            .unwrap_or((0, 0))
    }

    pub fn check_ready(&self) -> bool {
        self.read_conn()
            .map(|c| c.query_row("SELECT 1", [], |r| r.get::<_, i64>(0)).is_ok())
            .unwrap_or(false)
    }

    pub fn checkpoint_truncate(&self) {
        let conn = self.writer.lock();
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE);");
    }
}

#[derive(Debug, Serialize)]
pub struct BenchDbResult {
    pub journal_mode: String,
    pub samples_ms: Vec<f64>,
}

/// Exact benchmark microbenchmark matching benchmarks/run.py SQLITE_BENCH.
pub fn bench_db(db_path: impl AsRef<Path>) -> anyhow::Result<BenchDbResult> {
    let uri = format!("file:{}?mode=ro", db_path.as_ref().display());
    let conn = Connection::open_with_flags(
        uri,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_URI,
    )?;
    let query = "SELECT id FROM tracks ORDER BY id LIMIT 50";
    for _ in 0..10 {
        let mut stmt = conn.prepare_cached(query)?;
        let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
        let _: Vec<String> = rows.collect::<Result<_, _>>()?;
    }
    let mut samples_ms = Vec::with_capacity(250);
    for _ in 0..250 {
        let start = Instant::now();
        let mut stmt = conn.prepare_cached(query)?;
        let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
        let _: Vec<String> = rows.collect::<Result<_, _>>()?;
        samples_ms.push(start.elapsed().as_nanos() as f64 / 1_000_000.0);
    }
    let journal_mode: String = conn.query_row("PRAGMA journal_mode", [], |r| r.get(0))?;
    Ok(BenchDbResult {
        journal_mode: journal_mode.to_lowercase(),
        samples_ms,
    })
}
