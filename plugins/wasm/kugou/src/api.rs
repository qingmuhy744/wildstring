use std::collections::{BTreeMap, HashMap};
use std::time::{SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use md5::{Digest, Md5};
use serde_json::{json, Map, Value};

const GATEWAY_DOMAIN: &str = "https://gateway.kugou.com";
const LYRICS_DOMAIN: &str = "https://lyrics.kugou.com";
const APPID: &str = "1005";
const CLIENTVER: &str = "20489";
const ANDROID_SIGN_SALT: &str = "OIlwieks28dk2k092lksi2UIkp";
const KRC_KEY: [u8; 16] = [
    64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206, 210, 110, 105,
];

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

fn urlencode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                const HEX: &[u8; 16] = b"0123456789ABCDEF";
                out.push('%');
                out.push(HEX[(b >> 4) as usize] as char);
                out.push(HEX[(b & 0x0f) as usize] as char);
            }
        }
    }
    out
}

pub fn signature_android(params: &BTreeMap<String, String>, body: &str) -> String {
    let mut buf = String::from(ANDROID_SIGN_SALT);
    for (k, v) in params {
        buf.push_str(k);
        buf.push('=');
        buf.push_str(v);
    }
    buf.push_str(body);
    buf.push_str(ANDROID_SIGN_SALT);
    let mut hasher = Md5::new();
    hasher.update(buf.as_bytes());
    hex::encode(hasher.finalize())
}

pub fn decode_krc(encoded_base64: &str) -> Option<String> {
    let raw = BASE64.decode(encoded_base64.trim().as_bytes()).ok()?;
    if raw.len() <= 4 {
        return None;
    }
    let decrypted: Vec<u8> = raw[4..]
        .iter()
        .enumerate()
        .map(|(i, b)| b ^ KRC_KEY[i % KRC_KEY.len()])
        .collect();
    let inflated = miniz_oxide::inflate::decompress_to_vec_zlib(&decrypted).ok()?;
    String::from_utf8(inflated).ok()
}

fn unix_seconds() -> String {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs().to_string())
        .unwrap_or_else(|_| "0".into())
}

fn default_params(cookies: &HashMap<String, String>) -> (BTreeMap<String, String>, HashMap<String, String>) {
    let dfid = cookies.get("dfid").map(String::as_str).unwrap_or("-");
    let mid = cookies
        .get("KUGOU_API_MID")
        .map(String::as_str)
        .unwrap_or("0");
    let clienttime = unix_seconds();
    let mut params = BTreeMap::new();
    params.insert("dfid".into(), dfid.into());
    params.insert("mid".into(), mid.into());
    params.insert("uuid".into(), "-".into());
    params.insert("appid".into(), APPID.into());
    params.insert("clientver".into(), CLIENTVER.into());
    params.insert("clienttime".into(), clienttime.clone());
    if let Some(token) = cookies.get("token").filter(|s| !s.is_empty()) {
        params.insert("token".into(), token.clone());
    }
    if let Some(uid) = cookies.get("userid").filter(|s| !s.is_empty() && *s != "0") {
        params.insert("userid".into(), uid.clone());
    }
    let mut headers = HashMap::new();
    headers.insert("dfid".into(), dfid.into());
    headers.insert("clienttime".into(), clienttime);
    headers.insert("mid".into(), mid.into());
    headers.insert("kg-rc".into(), "1".into());
    headers.insert("kg-thash".into(), "5d816a0".into());
    headers.insert("kg-rec".into(), "1".into());
    headers.insert("kg-rf".into(), "B9EDA08A64250DEFFBCADDEE00F8F25F".into());
    (params, headers)
}

fn build_query(params: &BTreeMap<String, String>) -> String {
    params
        .iter()
        .map(|(k, v)| format!("{}={}", urlencode(k), urlencode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

fn check_response(reply: HttpReply) -> Result<Value, String> {
    if reply.status == 429 {
        return Err("source_plugin_rate_limited".into());
    }
    let body: Value =
        serde_json::from_slice(&reply.body).map_err(|_| "source_plugin_invalid_response".to_string())?;
    if !body.is_object() {
        return Err("source_plugin_invalid_response".into());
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

fn request_kugou(
    fetch: FetchFn,
    base: &str,
    path: &str,
    method: &str,
    mut params: BTreeMap<String, String>,
    mut headers: HashMap<String, String>,
    body: &str,
    sign: bool,
) -> Result<Value, String> {
    if sign {
        let sig = signature_android(&params, body);
        params.insert("signature".into(), sig);
    }
    if !body.is_empty() {
        headers.insert("Content-Type".into(), "application/json".into());
    }
    let url = format!("{base}{path}?{}", build_query(&params));
    check_response(fetch(method, &url, headers, body.as_bytes())?)
}

pub fn handle_search(fetch: FetchFn, value: &Value, cookie: &str) -> Result<Value, String> {
    let keyword = value.as_str().unwrap_or("").trim();
    if keyword.is_empty() {
        return Ok(json!([]));
    }
    let cookies = parse_cookies(cookie);
    let (mut params, mut headers) = default_params(&cookies);
    params.insert("keyword".into(), keyword.into());
    params.insert("page".into(), "1".into());
    params.insert("pagesize".into(), "3".into());
    params.insert("platform".into(), "AndroidFilter".into());
    params.insert("iscorrection".into(), "1".into());
    params.insert("privilegefilter".into(), "0".into());
    params.insert("area_code".into(), "1".into());
    params.insert("dopicfull".into(), "1".into());
    headers.insert("x-router".into(), "complexsearch.kugou.com".into());
    let result = request_kugou(fetch, GATEWAY_DOMAIN, "/v2/search/song", "GET", params, headers, "", true)?;
    let data = result.get("data");
    let songs = data
        .and_then(|d| d.get("lists").or_else(|| d.get("info")))
        .and_then(Value::as_array)
        .map(|s| s.as_slice())
        .unwrap_or(&[]);
    let mut out = Vec::new();
    for song in songs.iter().take(3) {
        let id = [
            "MixSongID",
            "mixsongid",
            "AlbumAudioID",
            "album_audio_id",
        ]
        .iter()
        .map(|k| value_as_id(song.get(*k)))
        .find(|s| !s.is_empty())
        .unwrap_or_default();
        if id.is_empty() {
            continue;
        }
        let file_hash = song
            .get("FileHash")
            .or_else(|| song.get("hash"))
            .and_then(Value::as_str)
            .unwrap_or("");
        let title = clean(song.get("SongName").or_else(|| song.get("FileName")));
        let artists: Vec<String> = song
            .get("SingerName")
            .and_then(Value::as_str)
            .unwrap_or("")
            .split('、')
            .map(|a| clean(Some(&json!(a))))
            .filter(|a| !a.is_empty())
            .collect();
        let duration_ms = match value_as_i64(song.get("Duration").or_else(|| song.get("duration"))) {
            Some(sec) if sec > 0 => json!(sec * 1000),
            _ => Value::Null,
        };
        out.push(json!({
            "id": id,
            "title": title,
            "artists": artists,
            "album": clean(song.get("AlbumName")),
            "duration_ms": duration_ms,
            "release_id": value_as_id(song.get("AlbumID")),
            "source_url": format!("https://www.kugou.com/song/#hash={file_hash}"),
            "token": { "hash": file_hash },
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
    let mut resource = Vec::new();
    for item in candidates_arr.iter().take(16) {
        let id = value_as_id(item.get("id"));
        if let Ok(num) = id.parse::<i64>() {
            if !candidates.contains_key(&id) {
                resource.push(json!({ "entity_id": num }));
                candidates.insert(id, item.clone());
            }
        }
    }
    if resource.is_empty() {
        return Ok(json!([]));
    }
    let cookies = parse_cookies(cookie);
    let (params, mut headers) = default_params(&cookies);
    headers.insert("x-router".into(), "openapi.kugou.com".into());
    headers.insert("KG-TID".into(), "238".into());
    let body = json!({
        "data": resource,
        "fields": "album_info,base,authors.base",
    })
    .to_string();
    let result = request_kugou(fetch, GATEWAY_DOMAIN, "/kmr/v2/audio", "POST", params, headers, &body, true)?;
    let records = result
        .get("data")
        .and_then(Value::as_array)
        .map(|s| s.as_slice())
        .unwrap_or(&[]);
    let mut out = Vec::new();
    for record in records {
        let base = record.get("base");
        let id = [
            record.get("album_audio_id"),
            record.get("entity_id"),
            base.and_then(|b| b.get("album_audio_id")),
            base.and_then(|b| b.get("id")),
        ]
        .into_iter()
        .map(value_as_id)
        .find(|s| !s.is_empty())
        .unwrap_or_default();
        let Some(candidate) = candidates.get(&id) else {
            continue;
        };
        let album = record.get("album_info");
        let artists: Vec<String> = record
            .get("authors")
            .and_then(Value::as_array)
            .map(|items| {
                items
                    .iter()
                    .map(|a| {
                        let inner = a.get("base").unwrap_or(a);
                        clean(inner.get("author_name").or_else(|| inner.get("name")))
                    })
                    .filter(|s| !s.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        let cand_artists: Vec<String> = candidate
            .get("artists")
            .and_then(Value::as_array)
            .map(|arr| arr.iter().map(|v| clean(Some(v))).collect())
            .unwrap_or_default();
        let final_artists = if artists.is_empty() { cand_artists } else { artists };
        let title = {
            let t = clean(base.and_then(|b| b.get("audio_name")));
            if t.is_empty() { clean(candidate.get("title")) } else { t }
        };
        let album_name = {
            let a = clean(album.and_then(|al| al.get("album_name")));
            if a.is_empty() { clean(candidate.get("album")) } else { a }
        };
        let mut fields = Map::new();
        fields.insert("title".into(), json!(title));
        fields.insert("artists".into(), json!(final_artists));
        fields.insert("album".into(), json!(album_name));
        if include_release {
            if let Some(date) = album.and_then(|al| al.get("publish_date")).and_then(Value::as_str) {
                let d: String = date.chars().take(10).collect();
                if !d.is_empty() {
                    fields.insert("release_date".into(), json!(d));
                }
            }
        }
        let duration_ms = match value_as_i64(base.and_then(|b| b.get("duration"))) {
            Some(sec) if sec > 0 => json!(sec * 1000),
            _ => candidate.get("duration_ms").cloned().unwrap_or(Value::Null),
        };
        let file_hash = candidate
            .get("token")
            .and_then(|t| t.get("hash"))
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .or_else(|| base.and_then(|b| b.get("hash")).and_then(Value::as_str))
            .unwrap_or("");
        let release_id = {
            let r = value_as_id(album.and_then(|al| al.get("album_id")));
            if r.is_empty() { value_as_id(candidate.get("release_id")) } else { r }
        };
        let cover_url = if include_release {
            album
                .and_then(|al| al.get("sizable_cover").or_else(|| al.get("cover")))
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(|s| json!(s.replace("{size}", "500")))
                .unwrap_or(Value::Null)
        } else {
            Value::Null
        };
        let mut item = candidate.as_object().cloned().unwrap_or_default();
        item.insert("release_id".into(), json!(release_id));
        item.insert("title".into(), json!(title));
        item.insert("artists".into(), json!(final_artists));
        item.insert("duration_ms".into(), duration_ms);
        item.insert("fields".into(), Value::Object(fields));
        item.insert("token".into(), json!({ "hash": file_hash }));
        item.insert("cover_url".into(), cover_url);
        item.insert("raw".into(), record.clone());
        out.push(Value::Object(item));
    }
    Ok(Value::Array(out))
}

pub fn handle_lyrics(fetch: FetchFn, value: &Value, cookie: &str) -> Result<Value, String> {
    let title = clean(value.get("title"));
    let artists: Vec<String> = value
        .get("artists")
        .and_then(Value::as_array)
        .map(|arr| arr.iter().map(|v| clean(Some(v))).collect())
        .unwrap_or_default();
    let keyword = format!("{title} {}", artists.join(" ")).trim().to_string();
    let hash = value
        .get("token")
        .and_then(|t| t.get("hash"))
        .and_then(Value::as_str)
        .unwrap_or("");
    let duration = value_as_i64(value.get("duration_ms")).unwrap_or(0);
    let mut search_params = BTreeMap::new();
    search_params.insert("album_audio_id".into(), "0".into());
    search_params.insert("appid".into(), APPID.into());
    search_params.insert("clientver".into(), CLIENTVER.into());
    search_params.insert("duration".into(), duration.to_string());
    search_params.insert("hash".into(), hash.into());
    search_params.insert("keyword".into(), keyword);
    search_params.insert("lrctxt".into(), "1".into());
    search_params.insert("man".into(), "yes".into());
    let found = request_kugou(fetch, LYRICS_DOMAIN, "/v1/search", "GET", search_params, HashMap::new(), "", false)?;
    let candidates = found
        .get("candidates")
        .or_else(|| found.get("data").and_then(|d| d.get("candidates")))
        .and_then(Value::as_array)
        .map(|s| s.as_slice())
        .unwrap_or(&[]);
    let Some(choice) = candidates.first() else {
        return Ok(Value::Null);
    };
    let lid = value_as_id(choice.get("id"));
    let accesskey = choice
        .get("accesskey")
        .and_then(Value::as_str)
        .unwrap_or("");
    if lid.is_empty() || accesskey.is_empty() {
        return Ok(Value::Null);
    }
    let cookies = parse_cookies(cookie);
    let (mut dl_params, dl_headers) = default_params(&cookies);
    dl_params.insert("ver".into(), "1".into());
    dl_params.insert("client".into(), "android".into());
    dl_params.insert("id".into(), lid);
    dl_params.insert("accesskey".into(), accesskey.into());
    dl_params.insert("fmt".into(), "krc".into());
    dl_params.insert("charset".into(), "utf8".into());
    let data = request_kugou(fetch, LYRICS_DOMAIN, "/download", "GET", dl_params, dl_headers, "", true)?;
    let Some(content) = data.get("content").and_then(Value::as_str) else {
        return Ok(Value::Null);
    };
    let contenttype = value_as_i64(data.get("contenttype")).unwrap_or(0);
    let original = if contenttype != 0 {
        BASE64
            .decode(content.trim().as_bytes())
            .ok()
            .and_then(|b| String::from_utf8(b).ok())
            .unwrap_or_default()
    } else {
        decode_krc(content).unwrap_or_default()
    };
    if original.trim().is_empty() {
        return Ok(Value::Null);
    }
    Ok(json!({
        "format": if contenttype != 0 { "lrc" } else { "krc" },
        "original": original,
        "translation": "",
        "romanization": "",
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn krc_roundtrip_decode() {
        let plain = "[1000,2000]<0,500,0>hello";
        let compressed = miniz_oxide::deflate::compress_to_vec_zlib(plain.as_bytes(), 6);
        let mut raw = b"krc1".to_vec();
        for (i, b) in compressed.iter().enumerate() {
            raw.push(b ^ KRC_KEY[i % KRC_KEY.len()]);
        }
        let encoded = BASE64.encode(&raw);
        assert_eq!(decode_krc(&encoded).as_deref(), Some(plain));
    }

    #[test]
    fn android_signature_is_md5_hex() {
        let mut params = BTreeMap::new();
        params.insert("a".into(), "1".into());
        params.insert("b".into(), "2".into());
        let sig = signature_android(&params, "");
        assert_eq!(sig.len(), 32);
    }
}
