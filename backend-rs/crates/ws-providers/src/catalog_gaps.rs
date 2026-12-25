use axum::{extract::State, routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{normalize_text, parse_string_list};

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct CatalogGapRequest {
    pub artist: String,
    #[serde(default = "default_limit")]
    pub limit: usize,
}

fn default_limit() -> usize {
    10
}

pub fn router() -> Router<AppState> {
    Router::new().route("/api/v1/ai/catalog-gaps", post(check_gaps))
}

fn essentials_for(artist: &str) -> Vec<(&'static str, &'static str, &'static str)> {
    match normalize_text(artist).as_str() {
        "许嵩" => vec![
            ("有何不可", "自定义", "2009"),
            ("素颜", "单曲", "2010"),
            ("断桥残雪", "半城烟沙", "2007"),
            ("清明雨上", "自定义", "2009"),
            ("庐州月", "寻雾启示", "2010"),
            ("半城烟沙", "半城烟沙", "2010"),
            ("灰色头像", "寻雾启示", "2010"),
            ("惊鸿一面", "不如吃茶去", "2014"),
            ("千百度", "苏格拉没有底", "2011"),
            ("雅俗共赏", "青年晚报", "2016"),
        ],
        "周杰伦" => vec![
            ("晴天", "叶惠美", "2003"),
            ("七里香", "七里香", "2004"),
            ("稻香", "魔杰座", "2008"),
            ("青花瓷", "我很忙", "2007"),
            ("夜曲", "十一月的萧邦", "2005"),
            ("不能说的秘密", "不能说的秘密", "2007"),
            ("花海", "魔杰座", "2008"),
            ("爱在西元前", "范特西", "2001"),
            ("安静", "范特西", "2001"),
            ("告白气球", "周杰伦的床边故事", "2016"),
        ],
        "陈奕迅" => vec![
            ("十年", "黑·白·灰", "2003"),
            ("富士山下", "What's Going On...?", "2006"),
            ("红玫瑰", "认了吧", "2007"),
            ("浮夸", "U87", "2005"),
            ("好久不见", "认了吧", "2007"),
            ("单车", "Shall We Dance? Shall We Talk!", "2001"),
            ("最佳损友", "Life Continues...", "2006"),
            ("K歌之王", "打得火热", "2000"),
            ("爱情转移", "认了吧", "2007"),
            ("孤勇者", "单曲", "2021"),
        ],
        "林俊杰" => vec![
            ("江南", "第二天堂", "2004"),
            ("修炼爱情", "因你而在", "2013"),
            ("可惜没如果", "新地球", "2014"),
            ("一千年以后", "编号89757", "2005"),
            ("背对背拥抱", "100天", "2009"),
            ("不为谁而作的歌", "和自己对话", "2015"),
            ("醉赤壁", "JJ陆", "2008"),
            ("小酒窝", "JJ陆", "2008"),
            ("曹操", "曹操", "2006"),
            ("那些你很冒险的梦", "学不会", "2011"),
        ],
        "王菲" => vec![
            ("红豆", "唱游", "1998"),
            ("传奇", "寓言", "2003"),
            ("容易受伤的女人", "Coming Home", "1992"),
            ("流年", "王菲", "2001"),
            ("百年孤寂", "只爱陌生人", "1999"),
            ("约定", "玩具", "1997"),
            ("天空", "天空", "1994"),
            ("棋子", "天空", "1994"),
            ("致青春", "致我们终将逝去的青春", "2013"),
            ("人间", "王菲", "1997"),
        ],
        "落日飞车" => vec![
            ("My Jinji", "JINJI KIKKO", "2016"),
            ("I Know You Know I Love You", "Bossa Nova", "2011"),
            ("Slow", "CASSETTE", "2018"),
            ("Burgundy Red", "JINJI KIKKO", "2016"),
            ("Greedy", "Vanilla Villa", "2019"),
            ("Vanilla", "Vanilla Villa", "2019"),
            ("New Drug", "JINJI KIKKO", "2016"),
            ("Little Balcony", "Little Balcony", "2021"),
            ("Candlelight", "SOFT STORM", "2020"),
            ("Jellyfish", "Little Balcony", "2021"),
        ],
        _ => vec![],
    }
}

fn similarity(a: &str, b: &str) -> f64 {
    if a == b {
        return 1.0;
    }
    if a.is_empty() || b.is_empty() {
        return 0.0;
    }
    if a.contains(b) || b.contains(a) {
        return (a.len().min(b.len()) as f64 / a.len().max(b.len()) as f64).max(0.8);
    }
    let ac: Vec<char> = a.chars().collect();
    let bc: Vec<char> = b.chars().collect();
    let mut dp = vec![0usize; bc.len() + 1];
    let mut prev = vec![0usize; bc.len() + 1];
    for i in 1..=ac.len() {
        std::mem::swap(&mut prev, &mut dp);
        dp[0] = 0;
        for j in 1..=bc.len() {
            dp[j] = if ac[i - 1] == bc[j - 1] {
                prev[j - 1] + 1
            } else {
                prev[j].max(dp[j - 1])
            };
        }
    }
    let lcs = dp[bc.len()] as f64;
    (2.0 * lcs) / (ac.len() + bc.len()) as f64
}

async fn check_gaps(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CatalogGapRequest>,
) -> ApiResult<Json<Value>> {
    let artist = body.artist.trim().to_string();
    if artist.is_empty() || artist.chars().count() > 100 {
        return Err(ApiError::unprocessable("invalid_artist"));
    }
    let limit = body.limit.clamp(3, 50);
    let targets: Vec<_> = essentials_for(&artist).into_iter().take(limit).collect();
    if targets.is_empty() {
        return Ok(Json(json!({
            "artist": artist,
            "scope": "top0",
            "total_target": 0,
            "matched_count": 0,
            "missing_count": 0,
            "coverage_percent": 0,
            "matched": [],
            "missing": [],
            "summary": format!("暂未收录【{artist}】的内置代表作参考。"),
        })));
    }

    let norm_artist = normalize_text(&artist);
    let scope = user.sql_scope();
    let local_tracks: Vec<(String, String, Option<String>, i64, String, String)> =
        state.db.read_scoped(&scope, |conn| {
            let mut stmt = conn.prepare(
                "SELECT id, title, artists, album, duration_ms, format
                 FROM tracks
                 WHERE status = 'available' AND library_visible(library_id) = 1",
            )?;
            let rows = stmt.query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, String>(5)?,
                ))
            })?;
            let mut out = Vec::new();
            for row in rows {
                let (id, title, artists_raw, album, duration_ms, format) = row?;
                let parsed = parse_string_list(artists_raw);
                if parsed.iter().any(|a| normalize_text(a) == norm_artist) {
                    let nt = normalize_text(&title);
                    out.push((id, title, album, duration_ms, format, nt));
                }
            }
            Ok(out)
        })?;

    let mut matched = Vec::new();
    let mut missing = Vec::new();

    type LocalTrack = (String, String, Option<String>, i64, String, String);
    for (idx, (title, album, year)) in targets.iter().enumerate() {
        let tn = normalize_text(title);
        let mut best: Option<(&LocalTrack, f64)> = None;
        for local in &local_tracks {
            let score = similarity(&tn, &local.5);
            if score >= 0.72 && best.is_none_or(|b| score > b.1) {
                best = Some((local, score));
            }
        }
        if let Some((m, _)) = best {
            matched.push(json!({
                "title": title,
                "matched_title": m.1,
                "track_id": m.0,
                "album": m.2,
                "duration_ms": m.3,
                "format": m.4,
            }));
        } else {
            missing.push(json!({
                "title": title,
                "album": album,
                "year": year,
                "rank": idx + 1,
                "reason": "本地曲库暂缺",
            }));
        }
    }

    let total = targets.len();
    let matched_count = matched.len();
    let missing_count = missing.len();
    let coverage_percent = if total > 0 {
        ((matched_count * 100) as f64 / total as f64).round() as i64
    } else {
        0
    };

    Ok(Json(json!({
        "artist": artist,
        "scope": format!("top{total}"),
        "total_target": total,
        "matched_count": matched_count,
        "missing_count": missing_count,
        "coverage_percent": coverage_percent,
        "matched": matched,
        "missing": missing,
        "summary": format!("{artist} 代表作覆盖 {matched_count}/{total}（{coverage_percent}%），暂缺 {missing_count} 首。"),
    })))
}
