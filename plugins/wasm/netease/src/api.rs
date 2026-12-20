use std::collections::{HashMap, HashSet};

use serde_json::{json, Map, Value};

use crate::crypto::{eapi_encode, form_urlencode, weapi_encode};

const WEAPI_DOMAIN: &str = "https://music.163.com";
const EAPI_DOMAIN: &str = "https://interface.music.163.com";
const WEAPI_UA: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36 Edg/124.0.0.0";
const EAPI_UA: &str = "NeteaseMusic 9.0.90/5038 (iPhone; iOS 16.2; zh_CN)";

pub type FetchFn = fn(&str, &str, HashMap<String, String>, &[u8]) -> Result<HttpReply, String>;

pub struct HttpReply {
    pub status: u16,
    pub body: Vec<u8>,
}

fn clean(value: Option<&Value>) -> String {
    let raw = match value {
        Some(Value::String(s)) => s.as_str(),
        Some(Value::Number(n)) => return n.to_string(),
        _ => return String::new(),
    };
    let mut out = String::with_capacity(raw.len());
    let mut in_tag = false;
    for ch in raw.chars() {
        match ch {
            '<' => in_tag = true,
            '>' if in_tag => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out.trim().chars().take(1000).collect()
}

fn positive_int(value: Option<&Value>) -> Option<i64> {
    let n = match value {
        Some(Value::Number(num)) => num.as_i64(),
        Some(Value::String(s)) => s.trim().parse::<i64>().ok(),
        _ => None,
    }?;
    if n > 0 && n <= 99999 {
        Some(n)
    } else {
        None
    }
}

fn value_as_i64(value: Option<&Value>) -> Option<i64> {
    match value {
        Some(Value::Number(num)) => num.as_i64().or_else(|| num.as_f64().map(|f| f as i64)),
        Some(Value::String(s)) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

fn value_as_id(value: Option<&Value>) -> String {
    match value {
        Some(Value::String(s)) => s.trim().to_string(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

/// Howard Hinnant's civil-from-days conversion: Unix timestamp (ms) -> UTC YYYY-MM-DD.
fn format_utc_date(ms: i64) -> Option<String> {
    if ms <= 0 {
        return None;
    }
    let days = ms.div_euclid(86_400_000);
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if m <= 2 { y + 1 } else { y };
    Some(format!("{year:04}-{m:02}-{d:02}"))
}

fn parse_cookies(raw: &str) -> HashMap<String, String> {
    let mut map = HashMap::new();
    for part in raw.split(';') {
        if let Some((k, v)) = part.split_once('=') {
            let key = k.trim();
            if !key.is_empty() {
                map.insert(key.to_string(), v.trim().to_string());
            }
        }
    }
    map
}

fn cookie_header(cookies: &HashMap<String, String>) -> String {
    let mut merged: Vec<(&str, &str)> = Vec::with_capacity(cookies.len() + 6);
    for (k, v) in cookies {
        merged.push((k.as_str(), v.as_str()));
    }
    for (k, v) in [
        ("__remember_me", "true"),
        ("os", "pc"),
        ("appver", "3.1.17.204416"),
        ("channel", "netease"),
        ("deviceId", "WildStringSourcePlugin"),
    ] {
        if !cookies.contains_key(k) {
            merged.push((k, v));
        }
    }
    merged
        .into_iter()
        .map(|(k, v)| format!("{}={}", form_urlencode(k), form_urlencode(v)))
        .collect::<Vec<_>>()
        .join("; ")
}

fn eapi_header_value(cookies: &HashMap<String, String>) -> Value {
    let mut obj = Map::new();
    obj.insert("osver".into(), json!("16.2"));
    obj.insert(
        "deviceId".into(),
        json!(cookies
            .get("deviceId")
            .map(String::as_str)
            .unwrap_or("WildStringSourcePlugin")),
    );
    obj.insert(
        "os".into(),
        json!(cookies.get("os").map(String::as_str).unwrap_or("iPhone OS")),
    );
    obj.insert(
        "appver".into(),
        json!(cookies
            .get("appver")
            .map(String::as_str)
            .unwrap_or("9.0.90")),
    );
    obj.insert("versioncode".into(), json!("140"));
    obj.insert("resolution".into(), json!("1920x1080"));
    obj.insert(
        "__csrf".into(),
        json!(cookies.get("__csrf").map(String::as_str).unwrap_or("")),
    );
    obj.insert(
        "channel".into(),
        json!(cookies
            .get("channel")
            .map(String::as_str)
            .unwrap_or("distribution")),
    );
    if let Some(v) = cookies.get("MUSIC_U") {
        if !v.is_empty() {
            obj.insert("MUSIC_U".into(), json!(v));
        }
    }
    if let Some(v) = cookies.get("MUSIC_A") {
        if !v.is_empty() {
            obj.insert("MUSIC_A".into(), json!(v));
        }
    }
    if let Some(v) = cookies.get("NMTID") {
        if !v.is_empty() {
            obj.insert("NMTID".into(), json!(v));
        }
    }
    Value::Object(obj)
}

fn check_netease_response(reply: HttpReply) -> Result<Value, String> {
    if reply.status == 429 {
        return Err("source_plugin_rate_limited".into());
    }
    let body: Value =
        serde_json::from_slice(&reply.body).map_err(|_| "source_plugin_invalid_response".to_string())?;
    if !body.is_object() {
        return Err("source_plugin_invalid_response".into());
    }
    if let Some(code) = value_as_i64(body.get("code")) {
        if code == 429 || code == -460 || code == -462 {
            return Err("source_plugin_rate_limited".into());
        }
        if code != 0 && code != 200 {
            return Err("source_plugin_auth_or_rejected".into());
        }
    }
    if let Some(err_code) = value_as_i64(body.get("error_code")) {
        if err_code != 0 {
            return Err("source_plugin_auth_or_rejected".into());
        }
    }
    if reply.status >= 400 {
        return Err("source_plugin_auth_or_rejected".into());
    }
    Ok(body)
}

fn call_weapi(
    fetch: FetchFn,
    api_path: &str,
    mut payload: Map<String, Value>,
    cookie_raw: &str,
) -> Result<Value, String> {
    let cookies = parse_cookies(cookie_raw);
    let csrf = cookies.get("__csrf").cloned().unwrap_or_default();
    payload.insert("csrf_token".into(), json!(csrf));
    payload.insert("e_r".into(), json!(false));
    let json_body =
        serde_json::to_string(&Value::Object(payload)).map_err(|_| "source_plugin_worker_failed".to_string())?;
    let body = weapi_encode(&json_body, &format!("{api_path}:{json_body}"));
    let rel = api_path.strip_prefix("/api/").unwrap_or(api_path);
    let url = format!("{WEAPI_DOMAIN}/weapi/{rel}");
    let mut headers = HashMap::new();
    headers.insert(
        "Content-Type".into(),
        "application/x-www-form-urlencoded".into(),
    );
    headers.insert("Referer".into(), WEAPI_DOMAIN.into());
    headers.insert("User-Agent".into(), WEAPI_UA.into());
    headers.insert("Cookie".into(), cookie_header(&cookies));
    check_netease_response(fetch("POST", &url, headers, body.as_bytes())?)
}

fn call_eapi(
    fetch: FetchFn,
    api_path: &str,
    mut payload: Map<String, Value>,
    cookie_raw: &str,
) -> Result<Value, String> {
    let cookies = parse_cookies(cookie_raw);
    payload.insert("e_r".into(), json!(false));
    payload.insert("header".into(), eapi_header_value(&cookies));
    let json_body =
        serde_json::to_string(&Value::Object(payload)).map_err(|_| "source_plugin_worker_failed".to_string())?;
    let body = eapi_encode(api_path, &json_body);
    let rel = api_path.strip_prefix("/api/").unwrap_or(api_path);
    let url = format!("{EAPI_DOMAIN}/eapi/{rel}");
    let mut headers = HashMap::new();
    headers.insert(
        "Content-Type".into(),
        "application/x-www-form-urlencoded".into(),
    );
    headers.insert("User-Agent".into(), EAPI_UA.into());
    headers.insert("Cookie".into(), cookie_header(&cookies));
    check_netease_response(fetch("POST", &url, headers, body.as_bytes())?)
}

fn song_artists(song: &Value) -> Vec<String> {
    let arr = song
        .get("ar")
        .or_else(|| song.get("artists"))
        .and_then(Value::as_array);
    match arr {
        Some(items) => items.iter().map(|a| clean(a.get("name"))).collect(),
        None => Vec::new(),
    }
}

fn song_album(song: &Value) -> Option<&Value> {
    song.get("al").or_else(|| song.get("album"))
}

fn song_duration_ms(song: &Value) -> Value {
    match value_as_i64(song.get("dt").or_else(|| song.get("duration"))) {
        Some(d) if d > 0 => json!(d),
        _ => Value::Null,
    }
}

pub fn handle_search(fetch: FetchFn, value: &Value, cookie: &str) -> Result<Value, String> {
    let query = value.as_str().unwrap_or("").trim();
    if query.is_empty() {
        return Ok(json!([]));
    }
    let mut payload = Map::new();
    payload.insert("s".into(), json!(query));
    payload.insert("type".into(), json!(1));
    payload.insert("limit".into(), json!(3));
    payload.insert("offset".into(), json!(0));
    payload.insert("total".into(), json!(true));
    let data = call_eapi(fetch, "/api/cloudsearch/pc", payload, cookie)?;
    let songs = data
        .get("result")
        .and_then(|r| r.get("songs"))
        .and_then(Value::as_array)
        .map(|s| s.as_slice())
        .unwrap_or(&[]);
    let mut out = Vec::new();
    for song in songs.iter().take(3) {
        let id = value_as_id(song.get("id"));
        if id.is_empty() {
            continue;
        }
        let album = song_album(song);
        let release_id = album.map(|a| value_as_id(a.get("id"))).unwrap_or_default();
        out.push(json!({
            "id": id,
            "title": clean(song.get("name")),
            "artists": song_artists(song),
            "album": clean(album.and_then(|a| a.get("name"))),
            "duration_ms": song_duration_ms(song),
            "release_id": release_id,
            "source_url": format!("https://music.163.com/song?id={id}"),
        }));
    }
    Ok(Value::Array(out))
}

pub fn handle_metadata(fetch: FetchFn, value: &Value, cookie: &str) -> Result<Value, String> {
    let candidates_arr = value
        .get("candidates")
        .and_then(Value::as_array)
        .ok_or_else(|| "source_plugin_invalid_response".to_string())?;
    let include_release = value
        .get("include_release")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let mut candidates: HashMap<String, Value> = HashMap::new();
    let mut id_objs = Vec::new();
    for item in candidates_arr.iter().take(16) {
        let id = value_as_id(item.get("id"));
        if !id.is_empty() && id.bytes().all(|b| b.is_ascii_digit()) && !candidates.contains_key(&id) {
            id_objs.push(format!(r#"{{"id":{id}}}"#));
            candidates.insert(id, item.clone());
        }
    }
    if id_objs.is_empty() {
        return Ok(json!([]));
    }
    let mut detail_payload = Map::new();
    detail_payload.insert("c".into(), json!(format!("[{}]", id_objs.join(","))));
    let result = call_weapi(fetch, "/api/v3/song/detail", detail_payload, cookie)?;
    let songs = result
        .get("songs")
        .and_then(Value::as_array)
        .map(|s| s.as_slice())
        .unwrap_or(&[]);

    let matched: Vec<&Value> = songs
        .iter()
        .filter(|s| candidates.contains_key(&value_as_id(s.get("id"))))
        .collect();

    let mut albums: HashMap<String, Option<Value>> = HashMap::new();
    if include_release {
        let mut seen = HashSet::new();
        for song in &matched {
            let aid = song_album(song)
                .map(|a| value_as_id(a.get("id")))
                .unwrap_or_default();
            if !aid.is_empty() && aid.bytes().all(|b| b.is_ascii_digit()) && seen.insert(aid.clone()) {
                match call_weapi(fetch, &format!("/api/v1/album/{aid}"), Map::new(), cookie) {
                    Ok(resp) => {
                        albums.insert(aid, resp.get("album").cloned());
                    }
                    Err(code) if code == "source_plugin_rate_limited" || code == "lyric_scan_paused" => {
                        return Err(code);
                    }
                    Err(_) => {
                        albums.insert(aid, None);
                    }
                }
            }
        }
    }

    let mut output = Vec::new();
    for song in matched {
        let id = value_as_id(song.get("id"));
        let album = song_album(song);
        let aid = album.map(|a| value_as_id(a.get("id"))).unwrap_or_default();
        if include_release && !aid.is_empty() {
            match albums.get(&aid) {
                Some(Some(_)) => {}
                _ => continue,
            }
        }
        let details = albums
            .get(&aid)
            .and_then(Option::as_ref)
            .or(album);
        let title = clean(song.get("name"));
        let artists = song_artists(song);
        let album_name = clean(details.and_then(|d| d.get("name")));
        let mut fields = Map::new();
        fields.insert("title".into(), json!(title));
        fields.insert("artists".into(), json!(artists));
        fields.insert("album".into(), json!(album_name));
        if include_release {
            if let Some(pub_ms) = value_as_i64(details.and_then(|d| d.get("publishTime"))) {
                if let Some(date) = format_utc_date(pub_ms) {
                    fields.insert("release_date".into(), json!(date));
                }
            }
        }
        if let Some(no) = positive_int(song.get("no")) {
            fields.insert("track_number".into(), json!(no));
        }
        if let Some(cd) = positive_int(song.get("cd")) {
            fields.insert("disc_number".into(), json!(cd));
        }
        let cover_url = if include_release {
            details
                .and_then(|d| d.get("picUrl"))
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(|s| json!(s))
                .unwrap_or(Value::Null)
        } else {
            Value::Null
        };

        let mut item = candidates
            .get(&id)
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default();
        item.insert("id".into(), json!(id));
        item.insert("release_id".into(), json!(aid));
        item.insert("title".into(), json!(title));
        item.insert("artists".into(), json!(artists));
        item.insert("duration_ms".into(), song_duration_ms(song));
        item.insert("fields".into(), Value::Object(fields));
        item.insert("cover_url".into(), cover_url);
        item.insert(
            "raw".into(),
            json!({
                "song": song,
                "album": details.cloned().unwrap_or(Value::Null),
            }),
        );
        output.push(Value::Object(item));
    }
    Ok(Value::Array(output))
}

fn lyric_str(data: &Value, primary: &str, fallback: Option<&str>) -> String {
    let pick = |key: &str| {
        data.get(key)
            .and_then(|v| v.get("lyric"))
            .and_then(Value::as_str)
            .unwrap_or("")
    };
    let first = pick(primary);
    if !first.is_empty() {
        return first.to_string();
    }
    fallback.map(pick).unwrap_or("").to_string()
}

pub fn handle_lyrics(fetch: FetchFn, value: &Value, cookie: &str) -> Result<Value, String> {
    let id = value_as_id(value.get("id"));
    if id.is_empty() || !id.bytes().all(|b| b.is_ascii_digit()) {
        return Err("source_plugin_invalid_response".into());
    }
    let mut payload = Map::new();
    payload.insert("id".into(), json!(id));
    payload.insert("cp".into(), json!(false));
    payload.insert("tv".into(), json!(0));
    payload.insert("lv".into(), json!(0));
    payload.insert("rv".into(), json!(0));
    payload.insert("kv".into(), json!(0));
    payload.insert("yv".into(), json!(0));
    payload.insert("ytv".into(), json!(0));
    payload.insert("yrv".into(), json!(0));
    let data = call_eapi(fetch, "/api/song/lyric/v1", payload, cookie)?;
    let yrc = lyric_str(&data, "yrc", None);
    let lrc = lyric_str(&data, "lrc", None);
    let (format, original) = if !yrc.is_empty() {
        ("yrc", yrc)
    } else {
        ("lrc", lrc)
    };
    if original.trim().is_empty() {
        return Ok(Value::Null);
    }
    let translation = lyric_str(&data, "ytlrc", Some("tlyric"));
    let romanization = lyric_str(&data, "yromalrc", Some("romalrc"));
    Ok(json!({
        "format": format,
        "original": original,
        "translation": translation,
        "romanization": romanization,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utc_date_conversion() {
        assert_eq!(format_utc_date(1_704_067_200_000).as_deref(), Some("2024-01-01"));
        assert_eq!(format_utc_date(0), None);
        assert_eq!(format_utc_date(1_577_836_800_000).as_deref(), Some("2020-01-01"));
    }

    #[test]
    fn clean_strips_html() {
        assert_eq!(clean(Some(&json!("  <b>林声</b>  "))), "林声");
    }
}
