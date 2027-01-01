use std::{
    fs,
    io::{self, Write},
    path::{Path, PathBuf},
};

use axum::{
    body::Body,
    http::{HeaderMap, HeaderValue, Method, Request, StatusCode, header},
    response::Response,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tempfile::{NamedTempFile, TempPath};
use tokio::{fs::File, io::AsyncWriteExt};
use tower_http::services::ServeFile;

const MIB: u64 = 1024 * 1024;
const DEFAULT_LIMIT_MB: u64 = 2048;
const INDEX: &str = "index.json";

#[derive(Serialize)]
pub(crate) struct CacheView {
    directory: String,
    used_bytes: u64,
    limit_mb: u64,
    items: Vec<Item>,
}

impl Default for CacheView {
    fn default() -> Self {
        Self {
            directory: String::new(),
            used_bytes: 0,
            limit_mb: DEFAULT_LIMIT_MB,
            items: Vec::new(),
        }
    }
}

#[derive(Clone, Deserialize, Serialize)]
struct Item {
    path: String,
    title: String,
    size_bytes: u64,
}

#[derive(Deserialize, Serialize)]
struct Entry {
    #[serde(flatten)]
    item: Item,
    content_type: String,
}

#[derive(Deserialize, Serialize)]
pub(crate) struct Cache {
    #[serde(skip)]
    directory: PathBuf,
    limit_mb: u64,
    // Most recent first. Persist the order so eviction survives restarts.
    entries: Vec<Entry>,
}

pub(crate) struct Download {
    file: File,
    temp: TempPath,
    limit: u64,
    entry: Entry,
}

fn is_audio(content_type: &str) -> bool {
    let kind = content_type
        .split(';')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase();
    // The Go podcast proxy also uses these types for MP4 and unrecognized extensions.
    kind.starts_with("audio/") || matches!(kind.as_str(), "video/mp4" | "application/octet-stream")
}

fn media_file(directory: &Path, path: &str) -> PathBuf {
    directory.join(format!("{:x}.media", Sha256::digest(path)))
}

impl Download {
    pub(crate) async fn write(mut self, mut response: reqwest::Response) -> io::Result<Self> {
        let headers = response.headers();
        let content_type = headers
            .get(header::CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default();
        if response.status() != StatusCode::OK
            || headers.contains_key(header::CONTENT_RANGE)
            || !is_audio(content_type)
        {
            return Err(io::Error::other("expected a complete audio response"));
        }
        self.entry.content_type = content_type.to_owned();
        let expected = headers
            .get(header::CONTENT_LENGTH)
            .and_then(|value| value.to_str().ok()?.parse::<u64>().ok());
        if expected.is_some_and(|len| len > self.limit) {
            return Err(io::Error::other("audio exceeds cache limit"));
        }
        let mut size = 0;
        let mut first = None;
        while let Some(chunk) = response.chunk().await.map_err(io::Error::other)? {
            size += chunk.len() as u64;
            if size > self.limit {
                return Err(io::Error::other("audio exceeds cache limit"));
            }
            if first.is_none() {
                first = chunk.iter().copied().find(|b| !b.is_ascii_whitespace());
                if matches!(first, Some(b'<' | b'{' | b'[')) {
                    return Err(io::Error::other("received a document instead of audio"));
                }
            }
            self.file.write_all(&chunk).await?;
        }
        if first.is_none() || expected.is_some_and(|len| len != size) {
            return Err(io::Error::other("empty or incomplete audio"));
        }
        self.file.flush().await?;
        self.entry.item.size_bytes = size;
        Ok(self)
    }
}

impl Cache {
    pub(crate) fn open(directory: PathBuf) -> io::Result<Self> {
        fs::create_dir_all(&directory)?;
        let index = directory.join(INDEX);
        let saved = match fs::read(&index) {
            Ok(bytes) => serde_json::from_slice::<Self>(&bytes)
                .inspect_err(|e| {
                    eprintln!(
                        "warning: corrupt audio cache index at {}:{}, starting empty",
                        e.line(),
                        e.column()
                    );
                    if let Err(e) = fs::rename(index, directory.join("index.json.corrupt")) {
                        eprintln!("warning: could not back up the audio cache index: {e}");
                    }
                })
                .ok(),
            Err(e) if e.kind() == io::ErrorKind::NotFound => None,
            Err(e) => return Err(e),
        };
        let Some(mut cache) = saved else {
            return Ok(Self {
                directory,
                limit_mb: DEFAULT_LIMIT_MB,
                entries: Vec::new(),
            });
        };
        cache.entries.retain(|entry| {
            entry.item.size_bytes > 0
                && is_audio(&entry.content_type)
                && media_file(&directory, &entry.item.path)
                    .symlink_metadata()
                    .is_ok_and(|m| m.is_file() && m.len() == entry.item.size_bytes)
        });
        cache.directory = directory;
        Ok(cache)
    }

    fn save(&self) -> io::Result<()> {
        crate::save(&self.directory, INDEX, |f| {
            f.write_all(&serde_json::to_vec(self)?)
        })
    }

    pub(crate) fn used_bytes(&self) -> u64 {
        self.entries.iter().map(|e| e.item.size_bytes).sum()
    }

    pub(crate) fn view(&self) -> CacheView {
        CacheView {
            directory: self.directory.display().to_string(),
            used_bytes: self.used_bytes(),
            limit_mb: self.limit_mb,
            items: self.entries.iter().map(|e| e.item.clone()).collect(),
        }
    }

    pub(crate) fn prepare(&self, path: &str, title: &str) -> io::Result<Download> {
        if self.limit_mb == 0 {
            return Err(io::Error::other("audio cache is disabled"));
        }
        let (file, temp) = NamedTempFile::new_in(&self.directory)?.into_parts();
        Ok(Download {
            file: File::from_std(file),
            temp,
            limit: self.limit_mb.saturating_mul(MIB),
            entry: Entry {
                item: Item {
                    path: path.into(),
                    title: title.into(),
                    size_bytes: 0,
                },
                content_type: String::new(),
            },
        })
    }

    pub(crate) fn commit(&mut self, download: Download) -> io::Result<()> {
        let item = &download.entry.item;
        let limit = self.limit_mb.saturating_mul(MIB);
        if item.size_bytes == 0 || item.size_bytes > limit {
            return Err(io::Error::other("audio does not fit current cache limit"));
        }
        drop(download.file);
        download
            .temp
            .persist(media_file(&self.directory, &item.path))?;
        self.entries.retain(|e| e.item.path != item.path);
        self.entries.insert(0, download.entry);
        self.trim(limit)
    }

    fn remove(&mut self, index: usize) -> u64 {
        // Logout must revoke access even if the audio file is still in use.
        let item = self.entries.remove(index).item;
        let file = media_file(&self.directory, &item.path);
        if let Err(e) = fs::remove_file(file)
            && e.kind() != io::ErrorKind::NotFound
        {
            eprintln!("warning: could not remove cached audio: {e}");
        }
        item.size_bytes
    }

    fn trim(&mut self, limit: u64) -> io::Result<()> {
        let mut used = self.used_bytes();
        while used > limit {
            used -= self.remove(self.entries.len() - 1);
        }
        self.save()
    }

    pub(crate) fn set_limit(&mut self, mb: u64) -> io::Result<()> {
        self.limit_mb = mb;
        self.trim(mb.saturating_mul(MIB))
    }

    pub(crate) fn clear(&mut self) -> io::Result<()> {
        self.trim(0)
    }

    pub(crate) fn evict(&mut self, path: &str) -> io::Result<()> {
        if let Some(i) = self.entries.iter().position(|e| e.item.path == path) {
            self.remove(i);
            self.save()?;
        }
        Ok(())
    }

    pub(crate) async fn serve(
        &mut self,
        path: &str,
        method: Method,
        mut headers: HeaderMap,
    ) -> io::Result<Option<Response>> {
        let Some(i) = self.entries.iter().position(|e| e.item.path == path) else {
            return Ok(None);
        };
        let entry = &self.entries[i];
        // ServeFile rejects suffixes larger than the file. Such a suffix covers all bytes.
        if headers
            .get(header::RANGE)
            .and_then(|range| {
                range
                    .to_str()
                    .ok()?
                    .strip_prefix("bytes=-")?
                    .parse::<u64>()
                    .ok()
            })
            .is_some_and(|suffix| suffix > entry.item.size_bytes)
        {
            headers.insert(header::RANGE, HeaderValue::from_static("bytes=0-"));
        }
        let mut request = Request::new(());
        *request.method_mut() = method;
        *request.headers_mut() = headers;
        let mut response = ServeFile::new(media_file(&self.directory, path))
            .try_call(request)
            .await?
            .map(Body::new);
        if response.status() == StatusCode::NOT_FOUND {
            self.evict(path)?;
            return Ok(None);
        }
        let headers = response.headers_mut();
        headers.insert(
            header::CONTENT_TYPE,
            entry.content_type.parse().map_err(io::Error::other)?,
        );
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
        headers.insert(
            header::X_CONTENT_TYPE_OPTIONS,
            HeaderValue::from_static("nosniff"),
        );
        headers.insert(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static("sandbox; default-src 'none'"),
        );
        if response.status() == StatusCode::RANGE_NOT_SATISFIABLE {
            *response.body_mut() = Body::empty();
            response
                .headers_mut()
                .insert(header::CONTENT_LENGTH, HeaderValue::from_static("0"));
        } else if response.status().is_success() && i > 0 {
            self.entries[..=i].rotate_right(1);
            self.save()?;
        }
        Ok(Some(response))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;
    use axum::http;

    const PATH: &str = "/api/v1/tracks/42/stream?format=aac";

    fn response(status: u16, kind: &str, body: impl Into<reqwest::Body>) -> reqwest::Response {
        http::Response::builder()
            .status(status)
            .header(header::CONTENT_TYPE, kind)
            .body(body.into())
            .unwrap()
            .into()
    }

    async fn put(cache: &mut Cache, path: &str, data: impl Into<reqwest::Body>) {
        let download = cache
            .prepare(path, "Track")
            .unwrap()
            .write(response(200, "audio/mp4", data))
            .await
            .unwrap();
        cache.commit(download).unwrap();
    }

    #[test]
    fn corrupt_index_is_backed_up_and_cache_can_be_used_again() {
        for broken in [r#"{"limit_mb":1,"#, r#"{"limit_mb":1,"entries":false}"#] {
            let dir = tempfile::tempdir().unwrap();
            fs::write(dir.path().join(INDEX), broken).unwrap();
            let mut cache = Cache::open(dir.path().into()).unwrap();
            assert!(cache.view().items.is_empty());
            assert_eq!(cache.view().limit_mb, DEFAULT_LIMIT_MB);
            cache.set_limit(2).unwrap();
            assert_eq!(
                fs::read_to_string(dir.path().join("index.json.corrupt")).unwrap(),
                broken
            );
            assert_eq!(Cache::open(dir.path().into()).unwrap().view().limit_mb, 2);
        }
    }

    #[tokio::test]
    async fn clear_continues_after_a_failed_delete_and_forgets_leftover_audio() {
        let dir = tempfile::tempdir().unwrap();
        let mut cache = Cache::open(dir.path().into()).unwrap();
        put(&mut cache, PATH, "old").await;
        put(&mut cache, "other", "new").await;

        // Block remove_file on the oldest item even when running with elevated permissions.
        let blocked = media_file(dir.path(), PATH);
        fs::remove_file(&blocked).unwrap();
        fs::create_dir(&blocked).unwrap();
        cache.clear().unwrap();
        assert!(cache.view().items.is_empty());
        assert!(!media_file(dir.path(), "other").exists());

        // A leftover file that becomes readable again must not survive a login change.
        fs::remove_dir(&blocked).unwrap();
        fs::write(&blocked, "old").unwrap();
        let mut reopened = Cache::open(dir.path().into()).unwrap();
        assert!(
            reopened
                .serve(PATH, Method::GET, HeaderMap::new())
                .await
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn index_paths_cannot_point_outside_the_cache() {
        let root = tempfile::tempdir().unwrap();
        let directory = root.path().join("audio");
        fs::create_dir(&directory).unwrap();
        let outside = root.path().join("outside");
        fs::write(&outside, b"local").unwrap();
        fs::write(
            directory.join(INDEX),
            br#"{"limit_mb":1,"entries":[
            {"path":"../outside","title":"Track","size_bytes":5,"content_type":"audio/mpeg"}
        ]}"#,
        )
        .unwrap();
        let mut cache = Cache::open(directory).unwrap();
        assert!(cache.view().items.is_empty());
        cache.clear().unwrap();
        assert_eq!(fs::read(outside).unwrap(), b"local");
    }

    #[tokio::test]
    async fn serves_full_and_single_ranges_after_restart() {
        let dir = tempfile::tempdir().unwrap();
        let mut cache = Cache::open(dir.path().into()).unwrap();
        assert_eq!(cache.view().limit_mb, 2048);
        put(&mut cache, PATH, "0123456789").await;
        let mut cache = Cache::open(dir.path().into()).unwrap();
        assert!(
            cache
                .serve("/api/v1/tracks/42/stream", Method::GET, HeaderMap::new())
                .await
                .unwrap()
                .is_none()
        );
        for (range, status, content_range, body) in [
            ("", 200, None, "0123456789"),
            ("bytes=2-4", 206, Some("bytes 2-4/10"), "234"),
            ("bytes=7-", 206, Some("bytes 7-9/10"), "789"),
            ("bytes=-2", 206, Some("bytes 8-9/10"), "89"),
            ("bytes=-20", 206, Some("bytes 0-9/10"), "0123456789"),
            ("bytes=10-", 416, Some("bytes */10"), ""),
            ("bytes=0-1,3-5", 416, Some("bytes */10"), ""),
        ] {
            for method in [Method::GET, Method::HEAD] {
                let mut headers = HeaderMap::new();
                if !range.is_empty() {
                    headers.insert(header::RANGE, HeaderValue::from_static(range));
                }
                let result = cache
                    .serve(PATH, method.clone(), headers)
                    .await
                    .unwrap()
                    .unwrap();
                assert_eq!(result.status(), status, "{method} {range}");
                let h = result.headers();
                assert_eq!(h[header::CONTENT_TYPE], "audio/mp4");
                assert_eq!(h[header::ACCEPT_RANGES], "bytes");
                assert_eq!(h[header::CONTENT_LENGTH], body.len().to_string());
                assert_eq!(
                    h.get(header::CONTENT_RANGE).map(|v| v.to_str().unwrap()),
                    content_range
                );
                let bytes = to_bytes(result.into_body(), 10).await.unwrap();
                assert_eq!(bytes, if method == Method::HEAD { "" } else { body });
            }
        }
    }

    #[tokio::test]
    async fn invalid_downloads_leave_no_partial_files_or_replacements() {
        let dir = tempfile::tempdir().unwrap();
        let mut cache = Cache::open(dir.path().into()).unwrap();
        cache.set_limit(1).unwrap();
        put(&mut cache, PATH, "original").await;
        let broken = reqwest::Body::wrap_stream(futures_util::stream::iter([
            Ok("partial"),
            Err(io::Error::other("interrupted")),
        ]));
        let mut incomplete = response(200, "audio/mpeg", "short");
        incomplete
            .headers_mut()
            .insert(header::CONTENT_LENGTH, HeaderValue::from_static("10"));
        for invalid in [
            response(206, "audio/mpeg", "part"),
            response(200, "text/html", "login"),
            response(200, "application/octet-stream", "  <html>login"),
            response(200, "audio/mpeg", ""),
            response(200, "audio/mpeg", broken),
            response(200, "audio/mpeg", vec![1; MIB as usize + 1]),
            incomplete,
        ] {
            assert!(
                cache
                    .prepare(PATH, "Replacement")
                    .unwrap()
                    .write(invalid)
                    .await
                    .is_err()
            );
        }
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 2);
        assert_eq!(fs::read(media_file(dir.path(), PATH)).unwrap(), b"original");
    }

    #[tokio::test]
    async fn evicts_least_recently_played_and_rechecks_limit_on_commit() {
        let dir = tempfile::tempdir().unwrap();
        let mut cache = Cache::open(dir.path().into()).unwrap();
        cache.set_limit(1).unwrap();
        put(&mut cache, "A", vec![1; MIB as usize / 2]).await;
        put(&mut cache, "B", vec![2; MIB as usize / 2]).await;
        cache
            .serve("A", Method::GET, HeaderMap::new())
            .await
            .unwrap()
            .unwrap();
        let mut cache = Cache::open(dir.path().into()).unwrap();
        put(&mut cache, "C", "new").await;
        assert_eq!(cache.view().used_bytes, MIB / 2 + 3);
        assert!(!media_file(dir.path(), "B").exists());
        cache.evict("A").unwrap();
        assert_eq!(cache.view().used_bytes, 3);
        cache.clear().unwrap();
        assert_eq!(cache.view().limit_mb, 1);
        assert!(cache.view().items.is_empty());
        let pending = cache
            .prepare("D", "Track")
            .unwrap()
            .write(response(200, "video/mp4", "pending"))
            .await
            .unwrap();
        cache.set_limit(0).unwrap();
        assert!(cache.commit(pending).is_err());
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}
