//! Bounded AAC streaming, versioned reusable caches and administrative cleanup.
//!
//! Port of Python `library/transcoding.py` + `library/streaming.py`.

use std::collections::HashMap;
use std::os::unix::fs::MetadataExt;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::{
    body::{Body, Bytes},
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, HeaderName, HeaderValue, Method, StatusCode},
    response::{IntoResponse, Response},
    routing::{delete, get},
    Json, Router,
};
use parking_lot::Mutex;
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::process::Command;

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};

pub const RATES: [i64; 4] = [128, 192, 256, 320];
const MIB: i64 = 1024 * 1024;
const SLOT_WAIT: Duration = Duration::from_secs(5);
const MAX_RANGE_BUFFER: u64 = 256 * 1024;

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/tracks/{track_id}/stream",
            get(stream_track).head(stream_track),
        )
        .route("/api/v1/tracks/{track_id}/playback", get(playback_track))
        .route(
            "/api/v1/manage/transcoding",
            get(get_overview).put(put_settings),
        )
        .route("/api/v1/manage/transcoding/cache", delete(clear_cache))
}

/// Called periodically by the background loop (blocking).
pub fn housekeep(state: &AppState) {
    let tx = transcoder(state);
    if let Err(error) = tx.cleanup(state, false, 0) {
        tracing::warn!(detail = error.detail(), "transcoding housekeeping failed");
    }
}

// ---------------------------------------------------------------------------
// Audio file responses (Python `AudioResponse`)
// ---------------------------------------------------------------------------

pub fn media_type(format: &str) -> &'static str {
    match format {
        "mp3" => "audio/mpeg",
        "flac" => "audio/flac",
        "m4a" | "m4b" | "aac" => "audio/mp4",
        "wav" => "audio/wav",
        "ogg" | "opus" => "audio/ogg",
        "epub" => "application/epub+zip",
        "pdf" => "application/pdf",
        "txt" => "text/plain",
        _ => "application/octet-stream",
    }
}

/// Parse a single `bytes=a-b` range like Python `byte_range`.
/// `Ok(None)` = ignore header (unknown unit / multipart), `Err` = unsatisfiable.
#[allow(clippy::result_unit_err)]
pub fn byte_range(value: Option<&str>, size: u64) -> Result<Option<(u64, u64)>, ()> {
    let Some(value) = value else {
        return Ok(None);
    };
    if !value.starts_with("bytes=") || value.contains(',') {
        return Ok(None);
    }
    let spec = &value["bytes=".len()..];
    let Some((first, last)) = spec.split_once('-') else {
        return Err(());
    };
    let digits = |s: &str| s.chars().all(|c| c.is_ascii_digit());
    if !digits(first) || !digits(last) || (first.is_empty() && last.is_empty()) || size == 0 {
        return Err(());
    }
    if first.len().max(last.len()) > 20 {
        return Err(());
    }
    if first.is_empty() {
        let length: u64 = last.parse().map_err(|_| ())?;
        if length == 0 {
            return Err(());
        }
        return Ok(Some((size.saturating_sub(length), size - 1)));
    }
    let start: u64 = first.parse().map_err(|_| ())?;
    let end = if last.is_empty() {
        size - 1
    } else {
        last.parse::<u64>().map_err(|_| ())?.min(size - 1)
    };
    if start >= size || start > end {
        return Err(());
    }
    Ok(Some((start, end)))
}

fn hv(value: &str) -> HeaderValue {
    HeaderValue::from_str(value).unwrap_or_else(|_| HeaderValue::from_static(""))
}

fn mtime_ns_of(meta: &std::fs::Metadata) -> i64 {
    meta.mtime() * 1_000_000_000 + meta.mtime_nsec()
}

/// Resolve `relative` inside `root` and refuse symlink escapes.
pub fn open_source_path(root: &Path, relative: &str) -> Result<PathBuf, ApiError> {
    let rel = Path::new(relative);
    let mut cleaned = PathBuf::new();
    for comp in rel.components() {
        match comp {
            Component::Normal(c) => cleaned.push(c),
            Component::CurDir => {}
            _ => return Err(ApiError::not_found("audio_not_found")),
        }
    }
    let joined = root.join(cleaned);
    let (Ok(real_root), Ok(real)) = (root.canonicalize(), joined.canonicalize()) else {
        return Err(ApiError::not_found("audio_not_found"));
    };
    if !real.starts_with(&real_root) {
        return Err(ApiError::not_found("audio_not_found"));
    }
    Ok(real)
}

pub struct AudioFile {
    pub path: PathBuf,
    pub size_bytes: i64,
    pub mtime_ns: Option<i64>,
    pub media_type: &'static str,
}

pub async fn serve_audio(
    audio: &AudioFile,
    method: &Method,
    request_headers: &HeaderMap,
    extra: &[(&'static str, String)],
) -> ApiResult<Response> {
    let mut file = match tokio::fs::File::open(&audio.path).await {
        Ok(f) => f,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Err(ApiError::not_found("audio_not_found"))
        }
        Err(_) => return Err(ApiError::conflict("audio_unavailable")),
    };
    let meta = file
        .metadata()
        .await
        .map_err(|_| ApiError::conflict("audio_unavailable"))?;
    if meta.len() as i64 != audio.size_bytes
        || audio
            .mtime_ns
            .is_some_and(|expected| mtime_ns_of(&meta) != expected)
    {
        return Err(ApiError::conflict("file_changed_rescan_required"));
    }
    let size = meta.len();
    let stamp = format!(
        "{}:{}:{}:{}",
        meta.dev(),
        meta.ino(),
        meta.size(),
        mtime_ns_of(&meta)
    );
    let etag = format!("\"{}\"", hex::encode(Sha256::digest(stamp.as_bytes())));
    let modified = meta
        .modified()
        .map(httpdate::fmt_http_date)
        .unwrap_or_default();

    let mut builder = Response::builder()
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::ETAG, hv(&etag))
        .header(header::LAST_MODIFIED, hv(&modified))
        .header(header::CACHE_CONTROL, "private, no-store")
        .header("x-content-type-options", "nosniff")
        .header(header::CONTENT_TYPE, audio.media_type);
    for (name, value) in extra {
        builder = builder.header(*name, hv(value));
    }

    let mut requested = if method == Method::GET {
        request_headers
            .get(header::RANGE)
            .and_then(|v| v.to_str().ok())
    } else {
        None
    };
    if let Some(if_range) = request_headers
        .get(header::IF_RANGE)
        .and_then(|v| v.to_str().ok())
    {
        if if_range != etag && if_range != modified {
            requested = None;
        }
    }
    let selected = match byte_range(requested, size) {
        Ok(v) => v,
        Err(()) => {
            return Ok(builder
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::CONTENT_RANGE, format!("bytes */{size}"))
                .header(header::CONTENT_LENGTH, 0)
                .body(Body::empty())
                .unwrap());
        }
    };
    let (start, end) = selected.unwrap_or((0, size.saturating_sub(1)));
    let length = if size == 0 { 0 } else { end - start + 1 };
    builder = builder.header(header::CONTENT_LENGTH, length);
    if selected.is_some() {
        builder = builder
            .status(StatusCode::PARTIAL_CONTENT)
            .header(header::CONTENT_RANGE, format!("bytes {start}-{end}/{size}"));
    }
    if method == Method::HEAD {
        return Ok(builder.body(Body::empty()).unwrap());
    }
    if length > 0 {
        file.seek(std::io::SeekFrom::Start(start))
            .await
            .map_err(|_| ApiError::conflict("audio_unavailable"))?;
    }
    if length <= MAX_RANGE_BUFFER {
        let mut data = vec![0u8; length as usize];
        file.read_exact(&mut data)
            .await
            .map_err(|_| ApiError::conflict("audio_unavailable"))?;
        return Ok(builder.body(Body::from(data)).unwrap());
    }
    let stream = futures_util::stream::unfold((file, length), |(mut file, remaining)| async move {
        if remaining == 0 {
            return None;
        }
        let mut buf = vec![0u8; remaining.min(MAX_RANGE_BUFFER) as usize];
        match file.read(&mut buf).await {
            Ok(0) => Some((
                Err(std::io::Error::other("Audio changed while streaming")),
                (file, 0),
            )),
            Ok(n) => {
                buf.truncate(n);
                Some((
                    Ok::<_, std::io::Error>(Bytes::from(buf)),
                    (file, remaining - n as u64),
                ))
            }
            Err(e) => Some((Err(e), (file, 0))),
        }
    });
    Ok(builder.body(Body::from_stream(stream)).unwrap())
}

// ---------------------------------------------------------------------------
// Settings / plan
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct Settings {
    pub retention_days: i64,
    pub max_size_mb: i64,
    pub max_concurrent: i64,
    pub version: i64,
    pub generation: i64,
}

fn load_settings(state: &AppState) -> ApiResult<Settings> {
    state.db.read(|conn| {
        conn.query_row(
            "SELECT retention_days, max_size_mb, max_concurrent, version, generation
             FROM transcoding_settings WHERE id=1",
            [],
            |r| {
                Ok(Settings {
                    retention_days: r.get(0)?,
                    max_size_mb: r.get(1)?,
                    max_concurrent: r.get(2)?,
                    version: r.get(3)?,
                    generation: r.get(4)?,
                })
            },
        )
        .map_err(Into::into)
    })
}

fn unix_now() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

#[derive(Debug, Clone)]
pub struct Observed {
    pub codec: String,
    pub container: String,
    pub lossless: bool,
    pub bitrate_kbps: Option<i64>,
    pub sample_rate: Option<i64>,
    pub channels: i64,
    pub bit_depth: Option<i64>,
    pub duration_ms: i64,
}

impl Observed {
    fn to_json(&self) -> Value {
        json!({
            "codec": self.codec,
            "container": self.container,
            "lossless": self.lossless,
            "bitrate_kbps": self.bitrate_kbps,
            "sample_rate": self.sample_rate,
            "channels": self.channels,
            "bit_depth": self.bit_depth,
            "duration_ms": self.duration_ms,
        })
    }
}

#[derive(Debug, Clone)]
pub struct Record {
    pub id: String,
    pub path: String,
    pub format: String,
    pub size_bytes: i64,
    pub mtime_ns: i64,
    pub status: String,
    pub library_id: String,
    pub storage_backend: String,
    pub library_root: String,
}

#[derive(Debug, Clone)]
pub struct Plan {
    pub track_id: String,
    pub record: Record,
    pub source: Observed,
    pub bitrate: Option<i64>,
    pub start_ms: i64,
    pub key: String,
    pub requested_bitrate: Option<i64>,
}

impl Plan {
    pub fn public(&self, cache_state: &str) -> Value {
        let transcode = self.bitrate.is_some();
        let reason = if transcode {
            "lossless_to_aac"
        } else if self.requested_bitrate.is_some() {
            "lossy_passthrough"
        } else {
            "original_requested"
        };
        let output = if transcode {
            json!({
                "codec": "aac",
                "container": "m4a",
                "profile": "LC",
                "bitrate_kbps": self.bitrate,
                "sample_rate": 48000,
                "channels": self.source.channels.min(2),
            })
        } else {
            self.source.to_json()
        };
        let stream_url = if transcode {
            format!(
                "/api/v1/tracks/{}/stream?{}",
                self.track_id,
                url::form_urlencoded::Serializer::new(String::new())
                    .append_pair("format", "aac")
                    .append_pair(
                        "bitrate_kbps",
                        &self.requested_bitrate.unwrap_or_default().to_string()
                    )
                    .append_pair("start_ms", &self.start_ms.to_string())
                    .finish()
            )
        } else {
            format!("/api/v1/tracks/{}/stream", self.track_id)
        };
        json!({
            "mode": if transcode { "transcode" } else { "original" },
            "reason": reason,
            "source": self.source.to_json(),
            "output": output,
            "duration_ms": self.source.duration_ms,
            "start_ms": self.start_ms,
            "requested_bitrate_kbps": self.requested_bitrate,
            "cache_state": cache_state,
            "stream_url": stream_url,
        })
    }
}

fn load_record(state: &AppState, user: &AuthUser, track_id: &str) -> ApiResult<Option<Record>> {
    let scope = user.sql_scope();
    state.db.read_scoped(&scope, |conn| {
        conn.prepare_cached(
            "SELECT t.id, t.path, t.format, t.size_bytes, t.mtime_ns, t.status, t.library_id,
                    l.storage_backend, l.root
             FROM tracks t JOIN libraries l ON l.id = t.library_id
             WHERE library_visible(t.library_id) AND t.id = ?1",
        )?
        .query_row(params![track_id], |r| {
            Ok(Record {
                id: r.get(0)?,
                path: r.get(1)?,
                format: r.get(2)?,
                size_bytes: r.get(3)?,
                mtime_ns: r.get(4)?,
                status: r.get(5)?,
                library_id: r.get(6)?,
                storage_backend: r.get(7)?,
                library_root: r.get(8)?,
            })
        })
        .optional()
        .map_err(Into::into)
    })
}

async fn probe_source(path: &Path, format: &str) -> Result<Observed, ApiError> {
    let output = Command::new("ffprobe")
        .args([
            "-v",
            "error",
            "-select_streams",
            "a:0",
            "-show_entries",
            "stream=codec_name,sample_rate,channels,bits_per_raw_sample,bits_per_sample,bit_rate,duration:format=format_name,duration,bit_rate",
            "-of",
            "json",
        ])
        .arg(path)
        .stdin(std::process::Stdio::null())
        .output()
        .await
        .map_err(|_| ApiError::conflict("audio_unavailable"))?;
    if !output.status.success() {
        return Err(ApiError::conflict("audio_unavailable"));
    }
    let v: Value = serde_json::from_slice(&output.stdout)
        .map_err(|_| ApiError::conflict("audio_unavailable"))?;
    let stream = v["streams"]
        .get(0)
        .ok_or_else(|| ApiError::conflict("unsupported_audio_codec"))?;
    let codec_name = stream["codec_name"].as_str().unwrap_or("").to_lowercase();
    let format_name = v["format"]["format_name"].as_str().unwrap_or("");
    let (codec, lossless) = if codec_name == "flac" {
        ("flac".to_string(), true)
    } else if codec_name == "mp3" && format_name.split(',').any(|f| f == "mp3") {
        ("mp3".to_string(), false)
    } else if format_name
        .split(',')
        .any(|f| f == "mov" || f == "mp4" || f == "m4a")
    {
        let codec = if codec_name.starts_with("mp4a") {
            "aac".to_string()
        } else {
            codec_name.clone()
        };
        if !["aac", "alac", "ac3", "ac-3", "eac3", "ec-3", "opus", "mp3"].contains(&codec.as_str())
        {
            return Err(ApiError::conflict("unsupported_audio_codec"));
        }
        let codec = match codec.as_str() {
            "ac3" => "ac-3".to_string(),
            "eac3" => "ec-3".to_string(),
            _ => codec,
        };
        let lossless = codec == "alac";
        (codec, lossless)
    } else {
        return Err(ApiError::conflict("unsupported_audio_codec"));
    };
    let num = |value: &Value| -> Option<f64> {
        value
            .as_str()
            .and_then(|s| s.parse::<f64>().ok())
            .or_else(|| value.as_f64())
    };
    let duration = num(&stream["duration"])
        .or_else(|| num(&v["format"]["duration"]))
        .unwrap_or(0.0);
    if !duration.is_finite() || duration <= 0.0 {
        return Err(ApiError::conflict("audio_unavailable"));
    }
    let bitrate = num(&stream["bit_rate"]).or_else(|| num(&v["format"]["bit_rate"]));
    let bits = num(&stream["bits_per_raw_sample"])
        .or_else(|| num(&stream["bits_per_sample"]))
        .map(|b| b as i64)
        .filter(|b| *b > 0);
    Ok(Observed {
        codec,
        container: format.to_string(),
        lossless,
        bitrate_kbps: bitrate
            .map(|b| (b / 1000.0).round() as i64)
            .filter(|b| *b > 0),
        sample_rate: num(&stream["sample_rate"]).map(|s| s as i64),
        channels: num(&stream["channels"])
            .map(|c| c as i64)
            .filter(|c| *c > 0)
            .unwrap_or(2),
        bit_depth: bits,
        duration_ms: (duration * 1000.0).round() as i64,
    })
}

// ---------------------------------------------------------------------------
// Transcoder (entries, cache, encoder tasks)
// ---------------------------------------------------------------------------

pub struct Entry {
    key: String,
    path: Mutex<PathBuf>,
    final_path: PathBuf,
    plan: Option<Plan>,
    size: AtomicU64,
    readers: AtomicI64,
    complete: AtomicBool,
    purge: AtomicBool,
    error: Mutex<Option<String>>,
    ready: AtomicBool,
    done: AtomicBool,
}

impl Entry {
    fn error(&self) -> Option<String> {
        self.error.lock().clone()
    }
}

#[derive(Default)]
struct Inner {
    entries: HashMap<String, Arc<Entry>>,
    retired: Vec<Arc<Entry>>,
    probes: HashMap<String, Observed>,
    epoch: u64,
}

pub struct Transcoder {
    root: PathBuf,
    inner: Mutex<Inner>,
}

pub enum TxError {
    Api(ApiError),
    Busy {
        status: StatusCode,
        detail: &'static str,
    },
}

impl From<ApiError> for TxError {
    fn from(e: ApiError) -> Self {
        Self::Api(e)
    }
}

impl IntoResponse for TxError {
    fn into_response(self) -> Response {
        match self {
            Self::Api(e) => e.into_response(),
            Self::Busy { status, detail } => (
                status,
                [(header::RETRY_AFTER, "2")],
                Json(json!({ "detail": detail })),
            )
                .into_response(),
        }
    }
}

static REGISTRY: OnceLock<Mutex<HashMap<PathBuf, Arc<Transcoder>>>> = OnceLock::new();

/// One transcoder per data directory (Python: one per application instance).
pub fn transcoder(state: &AppState) -> Arc<Transcoder> {
    let registry = REGISTRY.get_or_init(|| Mutex::new(HashMap::new()));
    let key = state.config.data_dir.clone();
    let mut map = registry.lock();
    map.entry(key)
        .or_insert_with(|| Arc::new(Transcoder::start(state)))
        .clone()
}

fn live_usage(inner: &Inner) -> i64 {
    inner
        .entries
        .values()
        .filter(|e| !e.complete.load(Ordering::SeqCst))
        .map(|e| e.size.load(Ordering::SeqCst) as i64)
        .sum::<i64>()
        + inner
            .retired
            .iter()
            .map(|e| e.size.load(Ordering::SeqCst) as i64)
            .sum::<i64>()
}

fn active_jobs(inner: &Inner) -> i64 {
    inner
        .entries
        .values()
        .chain(inner.retired.iter())
        .filter(|e| !e.done.load(Ordering::SeqCst))
        .count() as i64
}

fn db_usage(state: &AppState) -> ApiResult<i64> {
    state.db.read(|conn| {
        conn.query_row(
            "SELECT COALESCE(sum(size_bytes), 0) FROM transcoding_cache",
            [],
            |r| r.get(0),
        )
        .map_err(Into::into)
    })
}

struct ReleaseGuard {
    tx: Arc<Transcoder>,
    entry: Arc<Entry>,
}

impl Drop for ReleaseGuard {
    fn drop(&mut self) {
        self.tx.release(&self.entry);
    }
}

impl Transcoder {
    fn start(state: &AppState) -> Self {
        let root = state.config.cache_dir().join("transcoding");
        let _ = std::fs::create_dir_all(&root);
        // Remove partial / orphaned files that no cache row references.
        let known: std::collections::HashSet<String> = state
            .db
            .read(|conn| {
                let mut stmt = conn.prepare("SELECT filename FROM transcoding_cache")?;
                let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
                Ok(rows.filter_map(Result::ok).collect())
            })
            .unwrap_or_default();
        if let Ok(dir) = std::fs::read_dir(&root) {
            for item in dir.flatten() {
                let name = item.file_name().to_string_lossy().to_string();
                if (name.ends_with(".part") || name.ends_with(".m4a")) && !known.contains(&name) {
                    let _ = std::fs::remove_file(item.path());
                }
            }
        }
        Self {
            root,
            inner: Mutex::new(Inner::default()),
        }
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    fn cleanup(&self, state: &AppState, clear: bool, required: i64) -> ApiResult<Value> {
        let mut inner = self.inner.lock();
        self.cleanup_locked(state, &mut inner, clear, required)
    }

    fn cleanup_locked(
        &self,
        state: &AppState,
        inner: &mut Inner,
        clear: bool,
        required: i64,
    ) -> ApiResult<Value> {
        let settings = load_settings(state)?;
        let rows: Vec<(String, String, i64, f64)> = state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT key, filename, size_bytes, accessed_at FROM transcoding_cache
                 ORDER BY accessed_at",
            )?;
            let rows = stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))?;
            Ok(rows.filter_map(Result::ok).collect())
        })?;
        if clear {
            state.db.write(|conn| {
                conn.execute(
                    "UPDATE transcoding_settings SET generation=generation+1, version=version+1 WHERE id=1",
                    [],
                )?;
                Ok(())
            })?;
        }
        let mut total: i64 = rows.iter().map(|r| r.2).sum::<i64>() + live_usage(inner);
        let (mut freed, mut removed, mut deferred) = (0i64, 0i64, 0i64);
        let now = unix_now();
        for (key, filename, size, accessed) in rows {
            if !clear
                && accessed > now - (settings.retention_days * 86400) as f64
                && total + required <= settings.max_size_mb * MIB
            {
                continue;
            }
            let entry = inner.entries.remove(&key);
            state.db.write(|conn| {
                conn.execute("DELETE FROM transcoding_cache WHERE key=?1", params![key])?;
                Ok(())
            })?;
            removed += 1;
            match entry {
                Some(e) if e.readers.load(Ordering::SeqCst) > 0 => {
                    e.purge.store(true, Ordering::SeqCst);
                    inner.retired.push(e);
                    deferred += 1;
                }
                _ => {
                    let _ = std::fs::remove_file(self.root.join(&filename));
                    freed += size;
                    total -= size;
                }
            }
        }
        if clear {
            for (_, e) in inner.entries.drain().collect::<Vec<_>>() {
                e.purge.store(true, Ordering::SeqCst);
                inner.retired.push(e);
                deferred += 1;
            }
        }
        for e in inner.retired.clone() {
            Self::discard(inner, &e);
        }
        inner.epoch += 1;
        Ok(json!({ "freed_bytes": freed, "removed": removed, "deferred": deferred }))
    }

    fn discard(inner: &mut Inner, entry: &Arc<Entry>) {
        if entry.readers.load(Ordering::SeqCst) > 0 || !entry.done.load(Ordering::SeqCst) {
            return;
        }
        let _ = std::fs::remove_file(&*entry.path.lock());
        let _ = std::fs::remove_file(&entry.final_path);
        inner.retired.retain(|e| !Arc::ptr_eq(e, entry));
        if inner
            .entries
            .get(&entry.key)
            .is_some_and(|e| Arc::ptr_eq(e, entry))
        {
            inner.entries.remove(&entry.key);
        }
    }

    fn release(&self, entry: &Arc<Entry>) {
        let mut inner = self.inner.lock();
        entry.readers.fetch_sub(1, Ordering::SeqCst);
        if entry.purge.load(Ordering::SeqCst) || entry.error().is_some() {
            Self::discard(&mut inner, entry);
        }
    }

    fn touch(state: &AppState, key: &str) {
        let _ = state.db.write(|conn| {
            conn.execute(
                "UPDATE transcoding_cache SET accessed_at=?1 WHERE key=?2",
                params![unix_now(), key],
            )?;
            Ok(())
        });
    }

    pub fn cache_state(&self, state: &AppState, plan: &Plan) -> ApiResult<&'static str> {
        if plan.bitrate.is_none() {
            return Ok("none");
        }
        let inner = self.inner.lock();
        if let Some(entry) = inner.entries.get(&plan.key) {
            if !entry.purge.load(Ordering::SeqCst) {
                return Ok(if entry.complete.load(Ordering::SeqCst) {
                    "hit"
                } else {
                    "encoding"
                });
            }
        }
        let row: Option<(String, f64)> = state.db.read(|conn| {
            conn.query_row(
                "SELECT filename, accessed_at FROM transcoding_cache WHERE key=?1",
                params![plan.key],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(Into::into)
        })?;
        if let Some((filename, accessed)) = row {
            let retention = load_settings(state)?.retention_days;
            if accessed >= unix_now() - (retention * 86400) as f64
                && self.root.join(filename).is_file()
            {
                return Ok("hit");
            }
        }
        Ok("miss")
    }

    pub fn usage(&self, state: &AppState) -> ApiResult<i64> {
        let inner = self.inner.lock();
        Ok(db_usage(state)? + live_usage(&inner))
    }

    pub fn overview(&self, state: &AppState) -> ApiResult<Value> {
        let inner = self.inner.lock();
        let settings = load_settings(state)?;
        let count: i64 = state.db.read(|conn| {
            conn.query_row("SELECT count(*) FROM transcoding_cache", [], |r| r.get(0))
                .map_err(Into::into)
        })?;
        Ok(json!({
            "retention_days": settings.retention_days,
            "max_size_mb": settings.max_size_mb,
            "max_concurrent": settings.max_concurrent,
            "version": settings.version,
            "cache_bytes": db_usage(state)? + live_usage(&inner),
            "cache_entries": count,
            "active_jobs": active_jobs(&inner),
            "ffmpeg_available": which("ffmpeg") && which("ffprobe"),
        }))
    }

    fn acquire(self: &Arc<Self>, state: &AppState, plan: &Plan) -> Result<Arc<Entry>, TxError> {
        let mut inner = self.inner.lock();
        self.cleanup_locked(state, &mut inner, false, 0)?;
        if let Some(entry) = inner.entries.get(&plan.key).cloned() {
            if !entry.purge.load(Ordering::SeqCst) {
                entry.readers.fetch_add(1, Ordering::SeqCst);
                Self::touch(state, &plan.key);
                return Ok(entry);
            }
        }
        let row: Option<(String, i64)> = state.db.read(|conn| {
            conn.query_row(
                "SELECT filename, size_bytes FROM transcoding_cache WHERE key=?1",
                params![plan.key],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(Into::into)
        })?;
        if let Some((filename, size)) = row {
            let path = self.root.join(&filename);
            let valid = std::fs::symlink_metadata(&path)
                .map(|m| m.is_file() && m.len() as i64 == size)
                .unwrap_or(false);
            if valid {
                let entry = Arc::new(Entry {
                    key: plan.key.clone(),
                    path: Mutex::new(path.clone()),
                    final_path: path,
                    plan: None,
                    size: AtomicU64::new(size as u64),
                    readers: AtomicI64::new(1),
                    complete: AtomicBool::new(true),
                    purge: AtomicBool::new(false),
                    error: Mutex::new(None),
                    ready: AtomicBool::new(true),
                    done: AtomicBool::new(true),
                });
                inner.entries.insert(plan.key.clone(), entry.clone());
                Self::touch(state, &plan.key);
                return Ok(entry);
            }
            state.db.write(|conn| {
                conn.execute(
                    "DELETE FROM transcoding_cache WHERE key=?1",
                    params![plan.key],
                )?;
                Ok(())
            })?;
        }
        if *state.shutdown.borrow() || !self.root.is_dir() {
            return Err(ApiError::service_unavailable("transcoding_unavailable").into());
        }
        if !which("ffmpeg") || !which("ffprobe") {
            return Err(ApiError::service_unavailable("ffmpeg_unavailable").into());
        }
        let max_concurrent = load_settings(state)?.max_concurrent;
        if active_jobs(&inner) >= max_concurrent {
            return Err(TxError::Busy {
                status: StatusCode::TOO_MANY_REQUESTS,
                detail: "transcoding_busy",
            });
        }
        let stem = format!("{}.{}", plan.key, uuid::Uuid::new_v4().simple());
        let part = self.root.join(format!("{stem}.part"));
        let final_path = self.root.join(format!("{stem}.m4a"));
        let entry = Arc::new(Entry {
            key: plan.key.clone(),
            path: Mutex::new(part),
            final_path,
            plan: Some(plan.clone()),
            size: AtomicU64::new(0),
            readers: AtomicI64::new(1),
            complete: AtomicBool::new(false),
            purge: AtomicBool::new(false),
            error: Mutex::new(None),
            ready: AtomicBool::new(false),
            done: AtomicBool::new(false),
        });
        inner.entries.insert(plan.key.clone(), entry.clone());
        let this = self.clone();
        let task_state = state.clone();
        let task_entry = entry.clone();
        tokio::spawn(async move {
            this.encode(task_state, task_entry).await;
        });
        Ok(entry)
    }

    fn command(plan: &Plan, source: &Path) -> Vec<std::ffi::OsString> {
        let mut args: Vec<std::ffi::OsString> = Vec::new();
        for s in [
            "-nostdin",
            "-v",
            "error",
            "-xerror",
            "-threads",
            "1",
            "-protocol_whitelist",
            "file,pipe",
            "-ss",
        ] {
            args.push(s.into());
        }
        args.push(format!("{:.3}", plan.start_ms as f64 / 1000.0).into());
        args.push("-i".into());
        args.push(source.as_os_str().to_owned());
        let channels = plan.source.channels.min(2).to_string();
        let bitrate = format!("{}k", plan.bitrate.unwrap_or(128));
        for s in [
            "-map",
            "0:a:0",
            "-vn",
            "-sn",
            "-dn",
            "-map_metadata",
            "-1",
            "-c:a",
            "aac",
            "-profile:a",
            "aac_low",
            "-b:a",
            &bitrate,
            "-ar",
            "48000",
            "-ac",
            &channels,
            "-threads",
            "1",
            "-movflags",
            "+empty_moov+default_base_moof+frag_keyframe",
            "-frag_duration",
            "1000000",
            "-f",
            "mp4",
            "pipe:1",
        ] {
            args.push(s.into());
        }
        args
    }

    async fn verify(entry: &Entry) -> anyhow::Result<()> {
        let plan = entry
            .plan
            .as_ref()
            .ok_or_else(|| anyhow::anyhow!("no plan"))?;
        let path = entry.path.lock().clone();
        let output = tokio::time::timeout(
            Duration::from_secs(15),
            Command::new("ffprobe")
                .args([
                    "-v",
                    "error",
                    "-select_streams",
                    "a:0",
                    "-show_entries",
                    "stream=codec_name,duration,sample_rate,channels:format=duration",
                    "-of",
                    "json",
                ])
                .arg(&path)
                .stdin(std::process::Stdio::null())
                .output(),
        )
        .await??;
        if !output.status.success() {
            anyhow::bail!("ffprobe failed");
        }
        let v: Value = serde_json::from_slice(&output.stdout)?;
        let stream = v["streams"]
            .get(0)
            .ok_or_else(|| anyhow::anyhow!("no stream"))?;
        let duration = stream["duration"]
            .as_str()
            .and_then(|s| s.parse::<f64>().ok())
            .or_else(|| {
                v["format"]["duration"]
                    .as_str()
                    .and_then(|s| s.parse::<f64>().ok())
            })
            .unwrap_or(f64::NAN);
        let expected = (plan.source.duration_ms - plan.start_ms) as f64 / 1000.0;
        if stream["codec_name"] != "aac"
            || stream["sample_rate"] != "48000"
            || !duration.is_finite()
            || (duration - expected).abs() > 0.3
        {
            anyhow::bail!("Invalid AAC output");
        }
        Ok(())
    }

    async fn encode(self: Arc<Self>, state: AppState, entry: Arc<Entry>) {
        let result = self.run_encode(&state, &entry).await;
        if let Err(error) = result {
            tracing::warn!(error = %error, key = %entry.key, "aac transcoding failed");
            *entry.error.lock() = Some("transcoding_failed".to_string());
            entry.purge.store(true, Ordering::SeqCst);
        }
        let mut inner = self.inner.lock();
        entry.done.store(true, Ordering::SeqCst);
        entry.ready.store(true, Ordering::SeqCst);
        if entry.purge.load(Ordering::SeqCst) {
            Self::discard(&mut inner, &entry);
        }
    }

    async fn run_encode(&self, state: &AppState, entry: &Arc<Entry>) -> anyhow::Result<()> {
        let plan = entry
            .plan
            .as_ref()
            .ok_or_else(|| anyhow::anyhow!("no plan"))?;
        let source = open_source_path(Path::new(&plan.record.library_root), &plan.record.path)
            .map_err(|e| anyhow::anyhow!(e.detail().to_string()))?;
        let before = tokio::fs::metadata(&source).await?;
        if before.len() as i64 != plan.record.size_bytes
            || mtime_ns_of(&before) != plan.record.mtime_ns
        {
            anyhow::bail!("Source changed");
        }
        let part = entry.path.lock().clone();
        let mut output = tokio::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&part)
            .await?;
        let mut child = Command::new("ffmpeg")
            .args(Self::command(plan, &source))
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .kill_on_drop(true)
            .spawn()?;
        let mut stdout = child
            .stdout
            .take()
            .ok_or_else(|| anyhow::anyhow!("no stdout"))?;
        let deadline = Instant::now()
            + Duration::from_secs((plan.source.duration_ms / 500).clamp(60, 3600) as u64);
        let mut buf = vec![0u8; 64 * 1024];
        let mut cached_max: Option<i64> = None;
        let mut cached_db = 0i64;
        let mut since_check = 0i64;
        let mut seen_epoch = u64::MAX;
        loop {
            if *state.shutdown.borrow() || Instant::now() > deadline {
                anyhow::bail!("Encoder stopped");
            }
            if entry.readers.load(Ordering::SeqCst) <= 0
                && (entry.purge.load(Ordering::SeqCst) || plan.start_ms > 0)
            {
                anyhow::bail!("Reader disconnected");
            }
            let n = match tokio::time::timeout(Duration::from_millis(500), stdout.read(&mut buf))
                .await
            {
                Err(_) => continue,
                Ok(result) => result?,
            };
            if n == 0 {
                break;
            }
            let n_i = n as i64;
            {
                let mut inner = self.inner.lock();
                if entry.readers.load(Ordering::SeqCst) <= 0
                    && (entry.purge.load(Ordering::SeqCst) || plan.start_ms > 0)
                {
                    anyhow::bail!("Reader disconnected");
                }
                let mut live = live_usage(&inner);
                if cached_max.is_none()
                    || seen_epoch != inner.epoch
                    || since_check >= 2 * MIB
                    || cached_db + live + n_i > cached_max.unwrap_or(0)
                {
                    let max = load_settings(state)?.max_size_mb * MIB;
                    cached_max = Some(max);
                    cached_db = db_usage(state)?;
                    if cached_db + live + n_i > max {
                        self.cleanup_locked(state, &mut inner, false, n_i)?;
                        live = live_usage(&inner);
                        cached_db = db_usage(state)?;
                    }
                    since_check = 0;
                    seen_epoch = inner.epoch;
                }
                if cached_db + live + n_i > cached_max.unwrap_or(0) {
                    anyhow::bail!("Cache storage exhausted");
                }
                entry.size.fetch_add(n as u64, Ordering::SeqCst);
                since_check += n_i;
            }
            output.write_all(&buf[..n]).await?;
            output.flush().await?;
            if entry.size.load(Ordering::SeqCst) > 1024 {
                entry.ready.store(true, Ordering::SeqCst);
            }
        }
        let status = tokio::time::timeout(Duration::from_secs(5), child.wait()).await??;
        if !status.success() || entry.size.load(Ordering::SeqCst) <= 1024 {
            anyhow::bail!("Encoding failed");
        }
        drop(output);
        let after = tokio::fs::metadata(&source).await?;
        if after.len() != before.len() || mtime_ns_of(&after) != mtime_ns_of(&before) {
            anyhow::bail!("Source changed");
        }
        Self::verify(entry).await?;
        let mut inner = self.inner.lock();
        std::fs::rename(&part, &entry.final_path)?;
        *entry.path.lock() = entry.final_path.clone();
        entry.complete.store(true, Ordering::SeqCst);
        if !entry.purge.load(Ordering::SeqCst) {
            let filename = entry
                .final_path
                .file_name()
                .map(|f| f.to_string_lossy().to_string())
                .unwrap_or_default();
            let size = entry.size.load(Ordering::SeqCst) as i64;
            state.db.write(|conn| {
                conn.execute(
                    "INSERT OR REPLACE INTO transcoding_cache VALUES (?1, ?2, ?3, ?4, ?5)",
                    params![entry.key, filename, plan.track_id, size, unix_now()],
                )?;
                Ok(())
            })?;
            inner.epoch += 1;
        }
        Ok(())
    }

    /// Admission with the short wait Python grants for fast seek/quality switches.
    async fn acquire_waiting(
        self: &Arc<Self>,
        state: &AppState,
        plan: &Plan,
    ) -> Result<Arc<Entry>, TxError> {
        let deadline = Instant::now() + SLOT_WAIT;
        loop {
            match self.acquire(state, plan) {
                Ok(entry) => return Ok(entry),
                Err(TxError::Busy { status, detail }) => {
                    if Instant::now() >= deadline {
                        return Err(TxError::Busy { status, detail });
                    }
                    if *state.shutdown.borrow() {
                        return Err(ApiError::service_unavailable("transcoding_unavailable").into());
                    }
                    tokio::time::sleep(Duration::from_millis(50)).await;
                }
                Err(other) => return Err(other),
            }
        }
    }
}

fn which(binary: &str) -> bool {
    std::env::var_os("PATH")
        .map(|paths| std::env::split_paths(&paths).any(|dir| dir.join(binary).is_file()))
        .unwrap_or(false)
}

// ---------------------------------------------------------------------------
// Planning
// ---------------------------------------------------------------------------

#[derive(Debug, Default, Deserialize)]
pub struct StreamQuery {
    format: Option<String>,
    bitrate_kbps: Option<String>,
    start_ms: Option<String>,
}

struct Params {
    format: Option<String>,
    bitrate: Option<i64>,
    start_ms: i64,
}

fn parse_params(q: &StreamQuery) -> ApiResult<Params> {
    let format = match q.format.as_deref() {
        None => None,
        Some("aac") => Some("aac".to_string()),
        Some(_) => return Err(ApiError::unprocessable("invalid_transcoding_parameters")),
    };
    let bitrate = match q.bitrate_kbps.as_deref() {
        None => None,
        Some(v) => Some(
            v.trim()
                .parse::<i64>()
                .map_err(|_| ApiError::unprocessable("invalid_transcoding_parameters"))?,
        ),
    };
    let start_ms = match q.start_ms.as_deref() {
        None => 0,
        Some(v) => v
            .trim()
            .parse::<i64>()
            .ok()
            .filter(|v| (0..=86_400_000).contains(v))
            .ok_or_else(|| ApiError::unprocessable("invalid_transcoding_parameters"))?,
    };
    Ok(Params {
        format,
        bitrate,
        start_ms,
    })
}

async fn make_plan(
    state: &AppState,
    user: &AuthUser,
    track_id: &str,
    params: &Params,
) -> Result<Plan, ApiError> {
    let format = params.format.as_deref();
    let bitrate = params.bitrate;
    if (format.is_none() && (bitrate.is_some() || params.start_ms > 0))
        || (format == Some("aac") && !bitrate.is_some_and(|b| RATES.contains(&b)))
    {
        return Err(ApiError::unprocessable("invalid_transcoding_parameters"));
    }
    let record = load_record(state, user, track_id)?
        .ok_or_else(|| ApiError::not_found("track_not_found"))?;
    if record.status != "available" {
        return Err(ApiError::conflict("track_unavailable"));
    }
    if record.storage_backend == "gdrive" {
        // Remote (Google Drive) media is materialized by ws-providers; no local copy here.
        return Err(ApiError::not_found("audio_not_found"));
    }
    let path = open_source_path(Path::new(&record.library_root), &record.path)?;
    let meta = tokio::fs::metadata(&path).await.map_err(|e| {
        if e.kind() == std::io::ErrorKind::NotFound {
            ApiError::not_found("audio_not_found")
        } else {
            ApiError::conflict("audio_unavailable")
        }
    })?;
    if meta.len() as i64 != record.size_bytes || mtime_ns_of(&meta) != record.mtime_ns {
        return Err(ApiError::conflict("file_changed_rescan_required"));
    }
    let signature = json!([
        track_id,
        record.path,
        record.size_bytes,
        record.mtime_ns,
        meta.dev(),
        meta.ino(),
        meta.size(),
        mtime_ns_of(&meta)
    ])
    .to_string();
    let tx = transcoder(state);
    let cached = tx.inner.lock().probes.get(&signature).cloned();
    let observed = match cached {
        Some(o) => o,
        None => {
            let o = probe_source(&path, &record.format).await?;
            let after = tokio::fs::metadata(&path)
                .await
                .map_err(|_| ApiError::conflict("audio_unavailable"))?;
            if after.len() != meta.len() || mtime_ns_of(&after) != mtime_ns_of(&meta) {
                return Err(ApiError::conflict("file_changed_rescan_required"));
            }
            let mut inner = tx.inner.lock();
            if inner.probes.len() >= 512 {
                inner.probes.clear();
            }
            inner.probes.insert(signature.clone(), o.clone());
            o
        }
    };
    let encode = format == Some("aac") && observed.lossless;
    if encode && params.start_ms >= observed.duration_ms {
        return Err(ApiError::Custom {
            status: StatusCode::RANGE_NOT_SATISFIABLE,
            detail: "playback_position_out_of_range".to_string(),
        });
    }
    let target = if encode {
        Some(
            bitrate
                .unwrap_or(128)
                .min(if observed.channels == 1 { 256 } else { 320 }),
        )
    } else {
        None
    };
    let offset = if encode { params.start_ms } else { 0 };
    let key = if encode {
        let generation = load_settings(state)?.generation;
        hex::encode(Sha256::digest(
            json!([
                signature,
                target,
                offset,
                48000,
                observed.channels.min(2),
                1,
                generation
            ])
            .to_string()
            .as_bytes(),
        ))
    } else {
        String::new()
    };
    Ok(Plan {
        track_id: track_id.to_string(),
        record,
        source: observed,
        bitrate: target,
        start_ms: offset,
        key,
        requested_bitrate: bitrate,
    })
}

// ---------------------------------------------------------------------------
// Handlers
// ---------------------------------------------------------------------------

fn original_audio(plan: &Plan) -> ApiResult<(AudioFile, Vec<(&'static str, String)>)> {
    let path = open_source_path(Path::new(&plan.record.library_root), &plan.record.path)?;
    Ok((
        AudioFile {
            path,
            size_bytes: plan.record.size_bytes,
            mtime_ns: Some(plan.record.mtime_ns),
            media_type: media_type(&plan.record.format),
        },
        vec![
            ("x-wildstring-playback", "original".to_string()),
            ("x-wildstring-codec", plan.source.codec.clone()),
        ],
    ))
}

async fn stream_track(
    State(state): State<AppState>,
    user: AuthUser,
    method: Method,
    AxumPath(track_id): AxumPath<String>,
    Query(query): Query<StreamQuery>,
    headers: HeaderMap,
) -> Result<Response, TxError> {
    let params = parse_params(&query)?;
    if params.format.is_some() || params.bitrate.is_some() || params.start_ms > 0 {
        let plan = make_plan(&state, &user, &track_id, &params).await?;
        return transcode_response(&state, &plan, &method, &headers).await;
    }
    let record = load_record(&state, &user, &track_id)?
        .ok_or_else(|| ApiError::not_found("track_not_found"))?;
    if record.status != "available" {
        return Err(ApiError::conflict("track_unavailable").into());
    }
    if record.storage_backend == "gdrive" {
        return Err(ApiError::not_found("audio_not_found").into());
    }
    let audio = AudioFile {
        path: open_source_path(Path::new(&record.library_root), &record.path)?,
        size_bytes: record.size_bytes,
        mtime_ns: Some(record.mtime_ns),
        media_type: media_type(&record.format),
    };
    Ok(serve_audio(&audio, &method, &headers, &[]).await?)
}

async fn transcode_response(
    state: &AppState,
    plan: &Plan,
    method: &Method,
    headers: &HeaderMap,
) -> Result<Response, TxError> {
    let Some(bitrate) = plan.bitrate else {
        let (audio, extra) = original_audio(plan)?;
        return Ok(serve_audio(&audio, method, headers, &extra).await?);
    };
    let tx = transcoder(state);
    let out_headers: Vec<(&'static str, String)> = vec![
        ("x-wildstring-playback", "transcode".to_string()),
        ("x-wildstring-codec", "aac".to_string()),
        ("x-wildstring-bitrate-kbps", bitrate.to_string()),
        ("x-wildstring-start-ms", plan.start_ms.to_string()),
        (
            "x-wildstring-duration-ms",
            plan.source.duration_ms.to_string(),
        ),
        ("cache-control", "private, no-store".to_string()),
        ("x-content-type-options", "nosniff".to_string()),
    ];
    let entry = if method == Method::HEAD {
        let _ = tx.cleanup(state, false, 0);
        if tx.cache_state(state, plan)? == "hit" {
            tx.acquire(state, plan)?
        } else {
            let mut builder = Response::builder()
                .header(header::CONTENT_TYPE, "audio/mp4")
                .header(header::ACCEPT_RANGES, "none")
                .header("x-wildstring-cache", tx.cache_state(state, plan)?);
            for (k, v) in &out_headers {
                builder = builder.header(HeaderName::from_static(k), hv(v));
            }
            return Ok(builder.body(Body::empty()).unwrap());
        }
    } else {
        tx.acquire_waiting(state, plan).await?
    };
    let guard = ReleaseGuard {
        tx: tx.clone(),
        entry: entry.clone(),
    };
    while !entry.ready.load(Ordering::SeqCst) {
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    if let Some(error) = entry.error() {
        return Err(ApiError::service_unavailable(error).into());
    }
    let cached_file = {
        let _inner = tx.inner.lock();
        if entry.complete.load(Ordering::SeqCst) {
            Some(entry.final_path.clone())
        } else {
            None
        }
    };
    if let Some(final_path) = cached_file {
        let meta = tokio::fs::metadata(&final_path)
            .await
            .map_err(|_| ApiError::not_found("audio_not_found"))?;
        let audio = AudioFile {
            path: final_path,
            size_bytes: meta.len() as i64,
            mtime_ns: Some(mtime_ns_of(&meta)),
            media_type: "audio/mp4",
        };
        let mut extra = out_headers;
        extra.push(("x-wildstring-cache", "hit".to_string()));
        let response = serve_audio(&audio, method, headers, &extra).await;
        drop(guard);
        return Ok(response?);
    }
    // Live encoding: follow the growing part file.
    let part = entry.path.lock().clone();
    let file = tokio::fs::File::open(&part)
        .await
        .map_err(|_| ApiError::conflict("audio_unavailable"))?;
    let stream = futures_util::stream::unfold(
        (file, entry.clone(), guard, false),
        |(mut file, entry, guard, finished_once)| async move {
            if finished_once {
                return None;
            }
            loop {
                // Observe completion BEFORE reading: EOF can race the final write.
                let finished = entry.done.load(Ordering::SeqCst);
                let mut buf = vec![0u8; 64 * 1024];
                match file.read(&mut buf).await {
                    Ok(n) if n > 0 => {
                        buf.truncate(n);
                        return Some((
                            Ok::<_, std::io::Error>(Bytes::from(buf)),
                            (file, entry, guard, false),
                        ));
                    }
                    Ok(_) if finished => {
                        if entry.error().is_some() {
                            return Some((
                                Err(std::io::Error::other("Transcoding interrupted")),
                                (file, entry, guard, true),
                            ));
                        }
                        return None;
                    }
                    Ok(_) => tokio::time::sleep(Duration::from_millis(30)).await,
                    Err(e) => return Some((Err(e), (file, entry, guard, true))),
                }
            }
        },
    );
    let mut builder = Response::builder()
        .header(header::CONTENT_TYPE, "audio/mp4")
        .header(header::ACCEPT_RANGES, "none")
        .header("x-wildstring-cache", "encoding");
    for (k, v) in &out_headers {
        builder = builder.header(HeaderName::from_static(k), hv(v));
    }
    Ok(builder.body(Body::from_stream(stream)).unwrap())
}

async fn playback_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Query(query): Query<StreamQuery>,
) -> ApiResult<Json<Value>> {
    let params = parse_params(&query)?;
    let plan = make_plan(&state, &user, &track_id, &params).await?;
    let tx = transcoder(&state);
    let cache = tx.cache_state(&state, &plan)?;
    Ok(Json(plan.public(cache)))
}

pub fn require_client(headers: &HeaderMap) -> ApiResult<()> {
    let ok = headers
        .get("x-wildstring-client")
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| ["web", "android", "ios", "macos"].contains(&v));
    if ok {
        Ok(())
    } else {
        Err(ApiError::forbidden("client_header_required"))
    }
}

async fn get_overview(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    Ok(Json(transcoder(&state).overview(&state)?))
}

fn strict_int(
    body: &serde_json::Map<String, Value>,
    key: &str,
    min: i64,
    max: i64,
) -> ApiResult<i64> {
    body.get(key)
        .and_then(Value::as_i64)
        .filter(|v| (min..=max).contains(v))
        .ok_or_else(|| ApiError::unprocessable(format!("invalid_{key}")))
}

async fn put_settings(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    require_client(&headers)?;
    let body = body
        .as_object()
        .ok_or_else(|| ApiError::unprocessable("invalid_body"))?;
    if body.keys().any(|k| {
        !["version", "retention_days", "max_size_mb", "max_concurrent"].contains(&k.as_str())
    }) {
        return Err(ApiError::unprocessable("extra_fields_not_permitted"));
    }
    let version = strict_int(body, "version", 1, i64::MAX)?;
    let retention = strict_int(body, "retention_days", 1, 365)?;
    let max_size = strict_int(body, "max_size_mb", 16, 1_048_576)?;
    let max_concurrent = strict_int(body, "max_concurrent", 1, 8)?;
    let tx = transcoder(&state);
    {
        let _inner = tx.inner.lock();
        state.db.write(|conn| {
            let changed = conn.execute(
                "UPDATE transcoding_settings SET retention_days=?1, max_size_mb=?2, max_concurrent=?3, version=version+1
                 WHERE id=1 AND version=?4",
                params![retention, max_size, max_concurrent, version],
            )?;
            if changed != 1 {
                return Err(ApiError::conflict("settings_version_conflict"));
            }
            Ok(())
        })?;
    }
    tx.cleanup(&state, false, 0)?;
    Ok(Json(tx.overview(&state)?))
}

async fn clear_cache(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    require_client(&headers)?;
    let tx = transcoder(&state);
    let mut result = tx.cleanup(&state, true, 0)?;
    result["cache"] = tx.overview(&state)?;
    Ok(Json(result))
}
