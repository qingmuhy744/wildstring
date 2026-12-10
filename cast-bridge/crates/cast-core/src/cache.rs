use std::collections::{HashMap, VecDeque};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use bytes::Bytes;
use futures_util::Stream;
use futures_util::StreamExt;
use tempfile::TempDir;

use crate::config::{validate_cache_options, CacheMode};
use crate::CastError;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CachedMeta {
    pub key: String,
    pub content_type: String,
    pub total_len: u64,
}

#[derive(Debug, Clone)]
pub enum CachePayload {
    Memory(Bytes),
    File { path: PathBuf, len: u64 },
}

#[derive(Debug, Clone)]
pub struct CachedEntry {
    pub meta: CachedMeta,
    pub payload: CachePayload,
}

#[derive(Debug)]
enum StorageKind {
    Memory,
    TempDir {
        _root: TempDir,
        dir_path: PathBuf,
        seq: u64,
    },
}

#[derive(Debug)]
struct StoredItem {
    meta: CachedMeta,
    payload: CachePayload,
}

#[derive(Debug)]
struct Inner {
    max_bytes: usize,
    used_bytes: usize,
    storage: StorageKind,
    order: VecDeque<String>,
    entries: HashMap<String, StoredItem>,
}

impl Inner {
    fn evict_key(&mut self, key: &str) {
        if let Some(removed) = self.entries.remove(key) {
            self.used_bytes = self
                .used_bytes
                .saturating_sub(removed.meta.total_len as usize);
            self.order.retain(|existing| existing != key);
            if let CachePayload::File { path, .. } = removed.payload {
                let _ = fs::remove_file(path);
            }
        }
    }

    fn clear(&mut self) {
        let keys: Vec<String> = self.order.iter().cloned().collect();
        for key in keys {
            self.evict_key(&key);
        }
    }

    fn ensure_room_for(&mut self, needed: usize, keep_key: Option<&str>) -> Result<(), CastError> {
        if needed > self.max_bytes {
            return Err(CastError::Cache(format!(
                "entry size ({needed} bytes) exceeds max cache limit ({} bytes)",
                self.max_bytes
            )));
        }
        while self.used_bytes.saturating_add(needed) > self.max_bytes {
            let candidate = self
                .order
                .iter()
                .find(|k| keep_key != Some(k.as_str()))
                .cloned();
            match candidate {
                Some(key) => self.evict_key(&key),
                None => break,
            }
        }
        if self.used_bytes.saturating_add(needed) > self.max_bytes {
            return Err(CastError::Cache(format!(
                "insufficient cache capacity for {needed} bytes (max {})",
                self.max_bytes
            )));
        }
        Ok(())
    }
}

#[derive(Debug, Clone)]
pub struct BoundedAudioCache {
    inner: Arc<Mutex<Inner>>,
}

impl BoundedAudioCache {
    pub fn new(
        mode: CacheMode,
        cache_dir: impl AsRef<Path>,
        max_bytes: usize,
        allow_persistent_cache: bool,
    ) -> Result<Self, CastError> {
        let cache_dir = cache_dir.as_ref();
        let max_mb_approx = max_bytes.div_ceil(1024 * 1024).max(1);
        validate_cache_options(mode, cache_dir, max_mb_approx, allow_persistent_cache)?;
        if max_bytes == 0 {
            return Err(CastError::Cache("max_bytes must be greater than 0".into()));
        }
        let storage = match mode {
            CacheMode::Memory => StorageKind::Memory,
            CacheMode::TempDir => {
                fs::create_dir_all(cache_dir).map_err(|err| {
                    CastError::Cache(format!(
                        "failed to create cache dir {}: {err}",
                        cache_dir.display()
                    ))
                })?;
                let temp = tempfile::Builder::new()
                    .prefix("wildstring-cast-")
                    .tempdir_in(cache_dir)
                    .map_err(|err| {
                        CastError::Cache(format!(
                            "failed to initialize temp cache dir under {}: {err}",
                            cache_dir.display()
                        ))
                    })?;
                let dir_path = temp.path().to_path_buf();
                StorageKind::TempDir {
                    _root: temp,
                    dir_path,
                    seq: 0,
                }
            }
        };
        Ok(Self {
            inner: Arc::new(Mutex::new(Inner {
                max_bytes,
                used_bytes: 0,
                storage,
                order: VecDeque::new(),
                entries: HashMap::new(),
            })),
        })
    }

    pub fn max_bytes(&self) -> usize {
        self.inner
            .lock()
            .expect("cache mutex poisoned")
            .max_bytes
    }

    pub fn current_bytes(&self) -> usize {
        self.inner
            .lock()
            .expect("cache mutex poisoned")
            .used_bytes
    }

    pub fn put_bytes(
        &self,
        key: impl Into<String>,
        content_type: impl Into<String>,
        data: Bytes,
    ) -> Result<CachedEntry, CastError> {
        let key = key.into();
        let content_type = content_type.into();
        let len = data.len();
        let mut guard = self.inner.lock().expect("cache mutex poisoned");
        guard.evict_key(&key);
        guard.ensure_room_for(len, Some(&key))?;

        let payload = match &mut guard.storage {
            StorageKind::Memory => CachePayload::Memory(data),
            StorageKind::TempDir { dir_path, seq, .. } => {
                *seq += 1;
                let file_path = dir_path.join(format!("item-{seq}.bin"));
                let mut file = fs::File::create(&file_path).map_err(|err| {
                    CastError::Cache(format!(
                        "failed to create cache file {}: {err}",
                        file_path.display()
                    ))
                })?;
                file.write_all(&data).map_err(|err| {
                    let _ = fs::remove_file(&file_path);
                    CastError::Cache(format!(
                        "failed to write cache file {}: {err}",
                        file_path.display()
                    ))
                })?;
                CachePayload::File {
                    path: file_path,
                    len: len as u64,
                }
            }
        };

        let meta = CachedMeta {
            key: key.clone(),
            content_type,
            total_len: len as u64,
        };
        let entry = CachedEntry {
            meta: meta.clone(),
            payload: payload.clone(),
        };
        guard.used_bytes += len;
        guard.order.push_back(key.clone());
        guard.entries.insert(key, StoredItem { meta, payload });
        Ok(entry)
    }

    pub async fn put_stream<S, E>(
        &self,
        key: impl Into<String>,
        content_type: impl Into<String>,
        mut stream: S,
    ) -> Result<CachedEntry, CastError>
    where
        S: Stream<Item = Result<Bytes, E>> + Unpin,
        E: std::fmt::Display,
    {
        let key = key.into();
        let content_type = content_type.into();
        let (max_bytes, temp_file_path) = {
            let mut guard = self.inner.lock().expect("cache mutex poisoned");
            guard.evict_key(&key);
            let max_bytes = guard.max_bytes;
            let temp_path = match &mut guard.storage {
                StorageKind::Memory => None,
                StorageKind::TempDir { dir_path, seq, .. } => {
                    *seq += 1;
                    Some(dir_path.join(format!("item-{seq}.bin")))
                }
            };
            (max_bytes, temp_path)
        };

        match temp_file_path {
            None => {
                let mut buf = Vec::new();
                while let Some(chunk_res) = stream.next().await {
                    let chunk = chunk_res
                        .map_err(|err| CastError::Upstream(format!("stream read error: {err}")))?;
                    if buf.len().saturating_add(chunk.len()) > max_bytes {
                        return Err(CastError::Cache(format!(
                            "stream exceeds cache limit ({max_bytes} bytes)"
                        )));
                    }
                    buf.extend_from_slice(&chunk);
                }
                self.put_bytes(key, content_type, Bytes::from(buf))
            }
            Some(file_path) => {
                let mut file = fs::File::create(&file_path).map_err(|err| {
                    CastError::Cache(format!(
                        "failed to create cache file {}: {err}",
                        file_path.display()
                    ))
                })?;
                let mut total: usize = 0;
                while let Some(chunk_res) = stream.next().await {
                    let chunk = match chunk_res {
                        Ok(c) => c,
                        Err(err) => {
                            let _ = fs::remove_file(&file_path);
                            return Err(CastError::Upstream(format!("stream read error: {err}")));
                        }
                    };
                    if total.saturating_add(chunk.len()) > max_bytes {
                        let _ = fs::remove_file(&file_path);
                        return Err(CastError::Cache(format!(
                            "stream exceeds cache limit ({max_bytes} bytes)"
                        )));
                    }
                    if let Err(err) = file.write_all(&chunk) {
                        let _ = fs::remove_file(&file_path);
                        return Err(CastError::Cache(format!(
                            "failed to write cache file {}: {err}",
                            file_path.display()
                        )));
                    }
                    total += chunk.len();
                }
                if let Err(err) = file.flush() {
                    let _ = fs::remove_file(&file_path);
                    return Err(CastError::Cache(format!(
                        "failed to flush cache file {}: {err}",
                        file_path.display()
                    )));
                }

                let mut guard = self.inner.lock().expect("cache mutex poisoned");
                if let Err(err) = guard.ensure_room_for(total, Some(&key)) {
                    let _ = fs::remove_file(&file_path);
                    return Err(err);
                }
                let meta = CachedMeta {
                    key: key.clone(),
                    content_type,
                    total_len: total as u64,
                };
                let payload = CachePayload::File {
                    path: file_path,
                    len: total as u64,
                };
                let entry = CachedEntry {
                    meta: meta.clone(),
                    payload: payload.clone(),
                };
                guard.used_bytes += total;
                guard.order.push_back(key.clone());
                guard.entries.insert(key, StoredItem { meta, payload });
                Ok(entry)
            }
        }
    }

    pub fn get(&self, key: &str) -> Option<CachedEntry> {
        let guard = self.inner.lock().expect("cache mutex poisoned");
        guard.entries.get(key).map(|item| CachedEntry {
            meta: item.meta.clone(),
            payload: item.payload.clone(),
        })
    }

    pub fn remove(&self, key: &str) {
        let mut guard = self.inner.lock().expect("cache mutex poisoned");
        guard.evict_key(key);
    }

    pub fn clear(&self) {
        let mut guard = self.inner.lock().expect("cache mutex poisoned");
        guard.clear();
    }
}
