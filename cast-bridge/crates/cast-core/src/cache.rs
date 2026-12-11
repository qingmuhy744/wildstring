use std::collections::{HashMap, VecDeque};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use bytes::Bytes;
use futures_util::Stream;
use futures_util::StreamExt;
use tempfile::{NamedTempFile, TempDir};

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
    TempDir(TempDir),
}

#[derive(Debug)]
struct StoredItem {
    entry: CachedEntry,
    leases: usize,
}

#[derive(Debug)]
struct Inner {
    max_bytes: usize,
    used_bytes: usize,
    reserved_bytes: usize,
    storage: StorageKind,
    order: VecDeque<String>,
    entries: HashMap<String, StoredItem>,
}

impl Inner {
    fn evict_key(&mut self, key: &str) {
        if let Some(removed) = self.entries.remove(key) {
            self.used_bytes -= removed.entry.meta.total_len as usize;
            self.order.retain(|existing| existing != key);
            if let CachePayload::File { path, .. } = removed.entry.payload {
                let _ = fs::remove_file(path);
            }
        }
    }

    fn available_bytes(&self) -> usize {
        self.max_bytes
            - self.reserved_bytes
            - self
                .entries
                .values()
                .filter(|item| item.leases > 0)
                .map(|item| item.entry.meta.total_len as usize)
                .sum::<usize>()
    }

    fn check_capacity(&self, needed: usize) -> Result<(), CastError> {
        if needed > self.available_bytes() {
            return Err(CastError::Cache(format!(
                "insufficient cache capacity for {needed} bytes (max {})",
                self.max_bytes
            )));
        }
        Ok(())
    }

    fn make_room(&mut self, needed: usize) -> Result<(), CastError> {
        self.check_capacity(needed)?;
        while needed > self.max_bytes - self.used_bytes - self.reserved_bytes {
            let key = self
                .order
                .iter()
                .find(|k| self.entries[*k].leases == 0)
                .cloned()
                .expect("capacity checked before insertion");
            self.evict_key(&key);
        }
        Ok(())
    }

    fn insert(
        &mut self,
        key: String,
        content_type: String,
        len: usize,
        payload: CachePayload,
    ) -> CachedEntry {
        self.evict_key(&key);
        let entry = CachedEntry {
            meta: CachedMeta {
                key: key.clone(),
                content_type,
                total_len: len as u64,
            },
            payload,
        };
        self.used_bytes += len;
        self.order.push_back(key.clone());
        self.entries.insert(
            key,
            StoredItem {
                entry: entry.clone(),
                leases: 0,
            },
        );
        entry
    }
}

#[derive(Debug)]
pub struct CacheLease {
    pub(crate) entry: CachedEntry,
    cache: BoundedAudioCache,
}

impl CacheLease {
    pub fn entry(&self) -> &CachedEntry {
        &self.entry
    }
}

impl Drop for CacheLease {
    fn drop(&mut self) {
        let mut guard = self.cache.inner.lock().expect("cache mutex poisoned");
        let key = &self.entry.meta.key;
        let item = guard.entries.get_mut(key).expect("leased entry must exist");
        item.leases -= 1;
        if item.leases == 0 {
            guard.evict_key(key);
        }
    }
}

struct Reservation<'a> {
    cache: &'a BoundedAudioCache,
    bytes: usize,
}

impl Reservation<'_> {
    fn grow_to(&mut self, total: usize) -> Result<(), CastError> {
        if total > self.bytes {
            let added = total - self.bytes;
            let mut inner = self.cache.inner.lock().expect("cache mutex poisoned");
            inner.make_room(added)?;
            inner.reserved_bytes += added;
            self.bytes = total;
        }
        Ok(())
    }
}

impl Drop for Reservation<'_> {
    fn drop(&mut self) {
        if self.bytes > 0 {
            let mut inner = self.cache.inner.lock().expect("cache mutex poisoned");
            inner.reserved_bytes -= self.bytes;
        }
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
                StorageKind::TempDir(temp)
            }
        };
        Ok(Self {
            inner: Arc::new(Mutex::new(Inner {
                max_bytes,
                used_bytes: 0,
                reserved_bytes: 0,
                storage,
                order: VecDeque::new(),
                entries: HashMap::new(),
            })),
        })
    }

    pub fn max_bytes(&self) -> usize {
        self.inner.lock().expect("cache mutex poisoned").max_bytes
    }

    pub fn current_bytes(&self) -> usize {
        self.inner.lock().expect("cache mutex poisoned").used_bytes
    }

    pub(crate) fn available_bytes(&self) -> usize {
        self.inner
            .lock()
            .expect("cache mutex poisoned")
            .available_bytes()
    }

    pub(crate) fn lease(&self, key: &str) -> Option<CacheLease> {
        self.lease_entry(&mut self.inner.lock().expect("cache mutex poisoned"), key)
    }

    fn lease_entry(&self, inner: &mut Inner, key: &str) -> Option<CacheLease> {
        let item = inner.entries.get_mut(key)?;
        item.leases += 1;
        Some(CacheLease {
            entry: item.entry.clone(),
            cache: self.clone(),
        })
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
        if let Some(item) = guard.entries.get(&key).filter(|item| item.leases > 0) {
            return Ok(item.entry.clone());
        }
        guard.make_room(len)?;
        let payload = match &guard.storage {
            StorageKind::Memory => CachePayload::Memory(data),
            StorageKind::TempDir(dir) => {
                let mut file = create_temp_cache_file(dir)?;
                file.write_all(&data).map_err(cache_write_error)?;
                keep_temp_cache_file(file, len)?
            }
        };
        Ok(guard.insert(key, content_type, len, payload))
    }

    pub async fn lease_stream<S, E>(
        &self,
        key: impl Into<String>,
        content_type: impl Into<String>,
        content_length: Option<u64>,
        mut stream: S,
    ) -> Result<CacheLease, CastError>
    where
        S: Stream<Item = Result<Bytes, E>> + Unpin,
        E: std::fmt::Display,
    {
        let key = key.into();
        let content_type = content_type.into();
        let mut reservation = Reservation {
            cache: self,
            bytes: 0,
        };
        let mut temp_file = {
            let mut guard = self.inner.lock().expect("cache mutex poisoned");
            if let Some(entry) = self.lease_entry(&mut guard, &key) {
                return Ok(entry);
            }
            match &guard.storage {
                StorageKind::Memory => None,
                StorageKind::TempDir(dir) => Some(create_temp_cache_file(dir)?),
            }
        };

        if let Some(len) = content_length {
            reservation.grow_to(usize::try_from(len).unwrap_or(usize::MAX))?;
        }
        let mut buf = Vec::new();
        let mut total = 0;
        while let Some(chunk) = stream.next().await {
            let chunk =
                chunk.map_err(|err| CastError::Upstream(format!("stream read error: {err}")))?;
            total += chunk.len();
            reservation.grow_to(total)?;
            if let Some(file) = &mut temp_file {
                file.write_all(&chunk).map_err(cache_write_error)?;
            } else {
                buf.extend_from_slice(&chunk);
            }
        }

        let mut guard = self.inner.lock().expect("cache mutex poisoned");
        if let Some(entry) = self.lease_entry(&mut guard, &key) {
            return Ok(entry);
        }
        let payload = match temp_file {
            Some(file) => keep_temp_cache_file(file, total)?,
            None => CachePayload::Memory(Bytes::from(buf)),
        };
        guard.reserved_bytes -= std::mem::take(&mut reservation.bytes);
        guard.insert(key.clone(), content_type, total, payload);
        Ok(self.lease_entry(&mut guard, &key).expect("entry inserted"))
    }

    pub fn get(&self, key: &str) -> Option<CachedEntry> {
        let guard = self.inner.lock().expect("cache mutex poisoned");
        guard.entries.get(key).map(|item| item.entry.clone())
    }

    pub fn remove(&self, key: &str) {
        let mut guard = self.inner.lock().expect("cache mutex poisoned");
        if guard.entries.get(key).is_some_and(|item| item.leases == 0) {
            guard.evict_key(key);
        }
    }

    pub fn clear(&self) {
        let mut guard = self.inner.lock().expect("cache mutex poisoned");
        let keys: Vec<_> = guard
            .order
            .iter()
            .filter(|key| guard.entries[*key].leases == 0)
            .cloned()
            .collect();
        for key in keys {
            guard.evict_key(&key);
        }
    }
}

fn create_temp_cache_file(dir: &TempDir) -> Result<NamedTempFile, CastError> {
    NamedTempFile::new_in(dir.path())
        .map_err(|err| CastError::Cache(format!("failed to create cache file: {err}")))
}

fn cache_write_error(err: std::io::Error) -> CastError {
    CastError::Cache(format!("failed to write cache file: {err}"))
}

fn keep_temp_cache_file(file: NamedTempFile, len: usize) -> Result<CachePayload, CastError> {
    let (_, path) = file
        .keep()
        .map_err(|err| CastError::Cache(format!("failed to keep cache file: {err}")))?;
    Ok(CachePayload::File {
        path,
        len: len as u64,
    })
}
