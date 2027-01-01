use crate::{cache::Cache, save};
use axum::http::StatusCode;
use cookie_store::{CookieStore, serde::json};
use reqwest::Url;
use serde::{Deserialize, Serialize};
use std::{
    fs::{self, File},
    io::{self, BufReader},
    path::{Path, PathBuf},
};
use uuid::Uuid;

#[derive(Clone, Serialize, Deserialize)]
pub struct Server {
    pub id: Uuid,
    pub url: String,
}

#[derive(Clone, Copy, Default, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum CloseBehavior {
    #[default]
    Tray,
    Quit,
}

#[derive(Clone, Default, Serialize, Deserialize)]
pub struct Config {
    pub servers: Vec<Server>,
    pub active: Option<Uuid>,
    pub loopback_port: Option<u16>,
    #[serde(default)]
    pub close_behavior: CloseBehavior,
    #[serde(default)]
    pub tray_hint_shown: bool,
}

pub struct Servers {
    root: PathBuf,
    pub config: Config,
    pub current: Option<Profile>,
    // A completed request must still belong to the selected login.
    pub generation: Uuid,
    pub switching: bool,
    pub tray_available: fn() -> bool,
}

pub struct Profile {
    pub server: Server,
    pub cache: Cache,
    jar: CookieStore,
    dir: PathBuf,
}

pub fn normalize(input: &str) -> Result<String, StatusCode> {
    let bad = StatusCode::BAD_REQUEST;
    let input = input.trim();
    let (scheme, rest) = input.split_once("://").ok_or(bad)?;
    if !matches!(scheme.to_ascii_lowercase().as_str(), "http" | "https")
        || rest.starts_with('/')
        || input.contains(['\\', '\n', '\t', '\r'])
        || rest.split('/').next().unwrap_or("").contains('@')
    {
        return Err(bad);
    }
    let url = Url::parse(input).map_err(|_| bad)?;
    if !url.has_host() || url.fragment().is_some() || url.query().is_some() {
        return Err(bad);
    }
    Ok(url.as_str().trim_end_matches('/').to_owned())
}

impl Servers {
    pub fn open(root: PathBuf) -> io::Result<Self> {
        fs::create_dir_all(&root)?;
        let config: Config = match File::open(root.join("servers.json")) {
            Ok(file) => serde_json::from_reader(file)?,
            Err(e) if e.kind() == io::ErrorKind::NotFound => Config::default(),
            Err(e) => return Err(e),
        };
        let current = config
            .servers
            .iter()
            .find(|s| Some(s.id) == config.active)
            .map(|s| Profile::open(&root, s))
            .transpose()?;
        Ok(Self {
            root,
            config,
            current,
            generation: Uuid::new_v4(),
            switching: false,
            tray_available: || false,
        })
    }

    pub fn update(&mut self, config: Config) -> io::Result<()> {
        let changed = self.config.active != config.active;
        let selected = config.servers.iter().find(|s| Some(s.id) == config.active);
        let new_profile = if changed {
            selected.map(|s| Profile::open(&self.root, s)).transpose()?
        } else {
            None
        };
        save(&self.root, "servers.json", |f| {
            Ok(serde_json::to_writer(f, &config)?)
        })?;
        if changed {
            self.generation = Uuid::new_v4();
            self.current = new_profile;
            self.switching = true;
        }
        let previous = std::mem::replace(&mut self.config, config);
        for old in previous.servers {
            if !self.config.servers.iter().any(|s| s.id == old.id) {
                fs::remove_dir_all(self.root.join(old.id.to_string()))?;
            }
        }
        Ok(())
    }
}

impl Profile {
    fn open(root: &Path, server: &Server) -> io::Result<Self> {
        let dir = root.join(server.id.to_string());
        fs::create_dir_all(&dir)?;
        let jar = match File::open(dir.join("cookies.json")) {
            Ok(f) => json::load(BufReader::new(f)).map_err(io::Error::other)?,
            Err(e) if e.kind() == io::ErrorKind::NotFound => CookieStore::default(),
            Err(e) => return Err(e),
        };
        let mut profile = Self {
            dir: dir.clone(),
            server: server.clone(),
            jar,
            cache: Cache::open(dir.join("audio"))?,
        };
        profile.expire()?;
        Ok(profile)
    }

    pub fn cookies(&self, url: &Url) -> String {
        self.jar
            .get_request_values(url)
            .map(|(k, v)| format!("{k}={v}"))
            .collect::<Vec<_>>()
            .join("; ")
    }

    pub fn signed_in(&self) -> bool {
        self.jar.iter_unexpired().any(|c| {
            matches!(
                c.name(),
                "wildstring_session" | "wildstring_session_http" | "wildstring_session_https"
            ) && !c.value().is_empty()
        })
    }

    pub fn expire(&mut self) -> io::Result<()> {
        if !self.signed_in() && self.cache.used_bytes() != 0 {
            self.cache.clear()?;
        }
        Ok(())
    }

    pub fn logout(&mut self) -> io::Result<()> {
        self.jar.clear();
        self.save_cookies()?;
        self.cache.clear()
    }

    pub fn set_cookies(
        &mut self,
        url: &Url,
        headers: &reqwest::header::HeaderMap,
    ) -> io::Result<bool> {
        let before = self.cookies(url);
        for value in headers.get_all(reqwest::header::SET_COOKIE) {
            if let Ok(raw) = value.to_str() {
                // Like a browser, ignore cookies rejected by domain/path parsing.
                let _ = self.jar.parse(raw, url);
            }
        }
        let changed = self.cookies(url) != before;
        if changed {
            self.cache.clear()?;
        }
        self.save_cookies()?;
        Ok(changed)
    }

    fn save_cookies(&self) -> io::Result<()> {
        save(&self.dir, "cookies.json", |f| {
            json::save_incl_expired_and_nonpersistent(&self.jar, f).map_err(io::Error::other)
        })
    }
}
