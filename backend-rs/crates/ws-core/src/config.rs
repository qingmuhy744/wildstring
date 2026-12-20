use std::path::{Path, PathBuf};

#[derive(Debug, Clone)]
pub struct Config {
    pub environment: String,
    pub host: String,
    pub port: u16,
    pub data_dir: PathBuf,
    pub music_dir: PathBuf,
    pub podcasts_dir: PathBuf,
    pub web_dir: Option<PathBuf>,
    pub admin_password: Option<String>,
    pub server_timing: bool,
    pub cookie_secure: bool,
    pub podcast_identity_auto_backfill: bool,
    pub podcast_allow_fake_ip: bool,
    pub podcast_search_regions: Vec<String>,
    pub trusted_proxies: Vec<String>,
    pub tmp_dir: PathBuf,
}

impl Config {
    pub fn from_env() -> Self {
        let environment = env_str("WILDSTRING_ENVIRONMENT", "production");
        let host = env_str("WILDSTRING_HOST", "0.0.0.0");
        let port = env_str("WILDSTRING_PORT", "8000")
            .parse::<u16>()
            .unwrap_or(8000);
        let data_dir = PathBuf::from(env_str("WILDSTRING_DATA_DIR", "data"));
        let music_dir = PathBuf::from(env_str("WILDSTRING_MUSIC_DIR", "music"));
        let podcasts_dir = std::env::var("WILDSTRING_PODCASTS_DIR")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| data_dir.join("podcasts"));
        let web_dir = std::env::var("WILDSTRING_WEB_DIR")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .filter(|p| p.join("index.html").is_file())
            .or_else(|| {
                let candidate = PathBuf::from("../frontend/web/dist");
                if candidate.join("index.html").is_file() {
                    Some(candidate)
                } else {
                    None
                }
            });
        let admin_password = std::env::var("WILDSTRING_ADMIN_PASSWORD")
            .ok()
            .filter(|s| !s.is_empty());
        let server_timing = env_bool("WILDSTRING_SERVER_TIMING", false);
        let cookie_secure = env_bool("WILDSTRING_COOKIE_SECURE", false);
        let podcast_identity_auto_backfill =
            env_bool("WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL", true);
        let podcast_allow_fake_ip = env_bool("WILDSTRING_PODCAST_ALLOW_FAKE_IP", false);
        let podcast_search_regions = env_str("WILDSTRING_PODCAST_SEARCH_REGIONS", "CN,US")
            .split(',')
            .map(|s| s.trim().to_uppercase())
            .filter(|s| !s.is_empty())
            .collect();
        let trusted_proxies = env_str("WILDSTRING_TRUSTED_PROXIES", "")
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect();
        let tmp_dir = std::env::var("TMPDIR")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| data_dir.join(".tmp"));

        Self {
            environment,
            host,
            port,
            data_dir,
            music_dir,
            podcasts_dir,
            web_dir,
            admin_password,
            server_timing,
            cookie_secure,
            podcast_identity_auto_backfill,
            podcast_allow_fake_ip,
            podcast_search_regions,
            trusted_proxies,
            tmp_dir,
        }
    }

    pub fn for_test(data_dir: impl AsRef<Path>, music_dir: impl AsRef<Path>) -> Self {
        let data_dir = data_dir.as_ref().to_path_buf();
        let music_dir = music_dir.as_ref().to_path_buf();
        let podcasts_dir = data_dir.join("podcasts");
        let tmp_dir = data_dir.join(".tmp");
        Self {
            environment: "test".to_string(),
            host: "127.0.0.1".to_string(),
            port: 0,
            data_dir,
            music_dir,
            podcasts_dir,
            web_dir: None,
            admin_password: Some("test-admin-password-123".to_string()),
            server_timing: true,
            cookie_secure: false,
            podcast_identity_auto_backfill: false,
            podcast_allow_fake_ip: true,
            podcast_search_regions: vec!["CN".to_string(), "US".to_string()],
            trusted_proxies: vec![],
            tmp_dir,
        }
    }

    pub fn library_dir(&self) -> PathBuf {
        self.data_dir.join("library")
    }

    pub fn cache_dir(&self) -> PathBuf {
        self.data_dir.join("cache")
    }

    pub fn db_path(&self) -> PathBuf {
        self.data_dir.join("wildstring.sqlite3")
    }

    pub fn ensure_dirs(&self) -> std::io::Result<()> {
        std::fs::create_dir_all(&self.data_dir)?;
        std::fs::create_dir_all(&self.podcasts_dir)?;
        std::fs::create_dir_all(self.library_dir())?;
        std::fs::create_dir_all(self.cache_dir().join("covers"))?;
        std::fs::create_dir_all(self.cache_dir().join("transcoding"))?;
        std::fs::create_dir_all(&self.tmp_dir)?;
        Ok(())
    }

    /// Direct process temp files away from undersized container `/tmp` tmpfs mounts.
    /// Call only once during single-instance CLI startup, never from parallel tests.
    pub fn apply_process_tmpdir(&self) {
        std::env::set_var("TMPDIR", &self.tmp_dir);
    }
}

fn env_str(key: &str, default: &str) -> String {
    std::env::var(key)
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| default.to_string())
}

fn env_bool(key: &str, default: bool) -> bool {
    match std::env::var(key).ok().as_deref().map(str::trim) {
        Some("1") | Some("true") | Some("TRUE") | Some("yes") | Some("YES") => true,
        Some("0") | Some("false") | Some("FALSE") | Some("no") | Some("NO") => false,
        _ => default,
    }
}
