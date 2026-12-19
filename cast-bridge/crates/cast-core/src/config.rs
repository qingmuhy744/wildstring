use serde::{Deserialize, Serialize};
use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use url::Url;

use crate::CastError;

pub const DEFAULT_CACHE_DIR: &str = "/tmp/wildstring-cast-cache";
pub const DEFAULT_MAX_CACHE_MB: usize = 64;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum CacheMode {
    Memory,
    #[default]
    TempDir,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Config {
    pub server_url: String,
    pub token: String,
    pub node_name: String,
    #[serde(default)]
    pub interface: Option<String>,
    #[serde(default)]
    pub listen_port: u16,
    #[serde(default)]
    pub cache_mode: CacheMode,
    #[serde(default = "default_cache_dir")]
    pub cache_dir: PathBuf,
    #[serde(default = "default_max_cache_mb")]
    pub max_cache_mb: usize,
    #[serde(default)]
    pub allow_persistent_cache: bool,
}

fn default_cache_dir() -> PathBuf {
    PathBuf::from(DEFAULT_CACHE_DIR)
}

fn default_max_cache_mb() -> usize {
    DEFAULT_MAX_CACHE_MB
}

pub fn redact_token(token: &str) -> String {
    if token.is_empty() {
        return String::new();
    }
    if token.len() >= 12 {
        let prefix: String = token.chars().take(6).collect();
        format!("{prefix}***")
    } else {
        "[REDACTED]".to_string()
    }
}

impl fmt::Debug for Config {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Config")
            .field("server_url", &self.server_url)
            .field("token", &redact_token(&self.token))
            .field("node_name", &self.node_name)
            .field("interface", &self.interface)
            .field("listen_port", &self.listen_port)
            .field("cache_mode", &self.cache_mode)
            .field("cache_dir", &self.cache_dir)
            .field("max_cache_mb", &self.max_cache_mb)
            .field("allow_persistent_cache", &self.allow_persistent_cache)
            .finish()
    }
}

impl Config {
    pub fn validate(&self) -> Result<(), CastError> {
        let parsed = Url::parse(self.server_url.trim())
            .map_err(|err| CastError::Config(format!("invalid server_url: {err}")))?;
        if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none() {
            return Err(CastError::Config(
                "server_url must use http:// or https:// with a valid host".into(),
            ));
        }
        if self.token.trim().is_empty() {
            return Err(CastError::Config("token must not be empty".into()));
        }
        if self.node_name.trim().is_empty() {
            return Err(CastError::Config("node_name must not be empty".into()));
        }
        validate_cache_options(
            self.cache_mode,
            &self.cache_dir,
            self.max_cache_mb,
            self.allow_persistent_cache,
        )?;
        Ok(())
    }

    pub fn load(path: &Path) -> Result<Self, CastError> {
        let content = fs::read_to_string(path).map_err(|err| {
            CastError::Config(format!("failed to read config {}: {err}", path.display()))
        })?;
        let cfg: Self = toml::from_str(&content).map_err(|err| {
            CastError::Config(format!("failed to parse config {}: {err}", path.display()))
        })?;
        cfg.validate()?;
        Ok(cfg)
    }

    pub fn save(&self, path: &Path) -> Result<(), CastError> {
        self.validate()?;
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent).map_err(|err| {
                    CastError::Config(format!(
                        "failed to create config directory {}: {err}",
                        parent.display()
                    ))
                })?;
            }
        }
        let body = toml::to_string_pretty(self)
            .map_err(|err| CastError::Config(format!("failed to serialize config: {err}")))?;
        write_secret_file(path, body.as_bytes())
    }

    pub fn max_cache_bytes(&self) -> usize {
        self.max_cache_mb.saturating_mul(1024 * 1024)
    }
}

pub fn validate_cache_options(
    cache_mode: CacheMode,
    cache_dir: &Path,
    max_cache_mb: usize,
    allow_persistent_cache: bool,
) -> Result<(), CastError> {
    if max_cache_mb == 0 {
        return Err(CastError::Config("max_cache_mb must be at least 1".into()));
    }
    if cache_mode == CacheMode::TempDir && !allow_persistent_cache {
        let display = cache_dir.to_string_lossy();
        if display == "/overlay" || display.starts_with("/overlay/") {
            return Err(CastError::Config(
                "refusing to write audio cache under /overlay flash without allow_persistent_cache=true".into(),
            ));
        }
    }
    Ok(())
}

pub fn default_config_path() -> PathBuf {
    if let Ok(home) = std::env::var("HOME") {
        if !home.trim().is_empty() {
            return PathBuf::from(home).join(".config/wildstring-cast/config.toml");
        }
    }
    PathBuf::from("/etc/wildstring-cast/config.toml")
}

#[cfg(unix)]
fn write_secret_file(path: &Path, data: &[u8]) -> Result<(), CastError> {
    use std::io::Write;
    use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};

    let mut file = fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(path)
        .map_err(|err| CastError::Config(format!("failed to open {}: {err}", path.display())))?;
    file.set_permissions(fs::Permissions::from_mode(0o600))
        .map_err(|err| {
            CastError::Config(format!("failed to chmod 0600 {}: {err}", path.display()))
        })?;
    file.set_len(0)
        .and_then(|_| file.write_all(data))
        .and_then(|_| file.sync_all())
        .map_err(|err| CastError::Config(format!("failed to write {}: {err}", path.display())))?;
    Ok(())
}

#[cfg(not(unix))]
fn write_secret_file(path: &Path, data: &[u8]) -> Result<(), CastError> {
    fs::write(path, data)
        .map_err(|err| CastError::Config(format!("failed to write {}: {err}", path.display())))
}
