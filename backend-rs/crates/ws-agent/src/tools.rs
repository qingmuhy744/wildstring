use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};
use uuid::Uuid;
use ws_core::db::with_sql_scope;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::{now_iso, Actor};

#[derive(Debug, Clone)]
pub struct ToolDef {
    pub name: &'static str,
    pub description: &'static str,
    pub scope: &'static str,
    pub read_only: bool,
    pub admin_only: bool,
    pub input_schema: fn() -> Value,
}

pub fn all_tools() -> Vec<ToolDef> {
    vec![
        ToolDef {
            name: "search_tracks",
            description: "搜索真实曲库歌曲，支持关键字及 album_id、artist_id、genre 筛选",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "q": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 },
                        "album_id": { "type": "string" },
                        "artist_id": { "type": "string" },
                        "genre": { "type": "string" },
                        "missing_cover": { "type": "boolean" },
                        "missing_release_date": { "type": "boolean" }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "search_albums",
            description: "搜索曲库专辑",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "q": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 },
                        "artist_id": { "type": "string" }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "search_artists",
            description: "搜索曲库艺人",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "q": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_track",
            description: "读取真实歌曲和元数据版本，不含音频路径",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": { "track_id": { "type": "string" } },
                    "required": ["track_id"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_personal_library",
            description: "读取当前用户的收藏歌曲、歌单摘要与长期记忆数量",
            scope: "personal:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_playlists",
            description: "列出当前用户可见的歌单",
            scope: "personal:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_podcasts",
            description: "列出已订阅播客",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_books",
            description: "分页检索可访问的书目",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "q": { "type": "string" },
                        "library_id": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_book_libraries",
            description: "列出可访问的书库",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || json!({ "type": "object", "properties": {}, "additionalProperties": false }),
        },
        ToolDef {
            name: "get_book_detail",
            description: "读取书目、状态摘要和分页章节。books:review 用 transcript_chapter 读逐字稿，续页带 job_id、transcript_version 和 transcript_offset。另有 books:text 时加 reference_book_id 匹配合集。",
            scope: "library:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "book_id": { "type": "string" },
                        "transcript_chapter": { "type": "integer", "minimum": 0 },
                        "transcript_version": { "type": "integer", "minimum": 1 },
                        "transcript_offset": { "type": "integer", "minimum": 0 },
                        "job_id": { "type": "string" },
                        "reference_book_id": { "type": "string" },
                        "reference_revision": { "type": "string" },
                        "reference_spine": { "type": "integer", "minimum": 0 },
                        "reference_offset": { "type": "integer", "minimum": 0 },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "required": ["book_id"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_application_policy",
            description: "读取本人整理方式和自动应用类型；只能由用户在站内修改授权",
            scope: "drafts:write",
            read_only: true,
            admin_only: false,
            input_schema: || json!({ "type": "object", "properties": {}, "additionalProperties": false }),
        },
        ToolDef {
            name: "get_draft",
            description: "读取本人草案",
            scope: "drafts:write",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": { "draft_id": { "type": "string" } },
                    "required": ["draft_id"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_lyrics_for_review",
            description: "分页读取指定曲目歌词行供审阅，返回 version、file_version、source_digest 与逐行文本。修改请通过 create_draft(kind=\"lyrics_revision\") 提交。",
            scope: "lyrics:review",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "track_id": { "type": "string" },
                        "version": { "type": "integer", "minimum": 1 },
                        "source_digest": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "required": ["track_id"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_podcast_transcripts",
            description: "分页列出尚未整集确认的逐字稿。外部客户端会收到节目与单集标题，按 episode_id 调用 get_podcast_transcript 查看正文。",
            scope: "library:manage",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "podcast_id": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_podcast_transcript",
            description: "按段分页读取播客逐字稿。续页带 transcript_version，冲突后从头重读。用 create_draft(kind=\"podcast_transcript_review\") 提交有依据的局部修改或整集确认。",
            scope: "library:manage",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "episode_id": { "type": "string" },
                        "transcript_version": { "type": "integer", "minimum": 1 },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "required": ["episode_id"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_drafts",
            description: "列出当前用户的变更草案",
            scope: "drafts:write",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "status": { "type": "string" },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "create_draft",
            description: "创建待审核的变更草案（不会直接修改曲库）",
            scope: "drafts:write",
            read_only: false,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "kind": { "type": "string" },
                        "title": { "type": "string" },
                        "payload": { "type": "object" },
                        "evidence": { "type": "array" },
                        "library_id": { "type": "string" }
                    },
                    "required": ["kind", "title", "payload"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "list_memories",
            description: "列出当前用户的个人长期记忆",
            scope: "personal:read",
            read_only: true,
            admin_only: false,
            input_schema: || json!({ "type": "object", "properties": {}, "additionalProperties": false }),
        },
        ToolDef {
            name: "save_memory",
            description: "新增一条个人长期记忆",
            scope: "personal:write",
            read_only: false,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": { "content": { "type": "string" } },
                    "required": ["content"],
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_notifications",
            description: "读取当前用户的站内通知",
            scope: "notifications:read",
            read_only: true,
            admin_only: false,
            input_schema: || {
                json!({
                    "type": "object",
                    "properties": {
                        "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                        "offset": { "type": "integer", "minimum": 0 }
                    },
                    "additionalProperties": false
                })
            },
        },
        ToolDef {
            name: "get_diagnostics",
            description: "读取服务运行诊断摘要（仅管理员）",
            scope: "diagnostics:read",
            read_only: true,
            admin_only: true,
            input_schema: || json!({ "type": "object", "properties": {}, "additionalProperties": false }),
        },
    ]
}

pub fn tool_definitions() -> Vec<Value> {
    all_tools()
        .into_iter()
        .map(|t| {
            json!({
                "name": t.name,
                "description": t.description,
                "scope": t.scope,
                "read_only": t.read_only,
                "admin_only": t.admin_only,
                "input_schema": (t.input_schema)(),
            })
        })
        .collect()
}

pub fn tool_allowed(actor: &Actor, name: &str) -> bool {
    all_tools().into_iter().any(|t| {
        t.name == name
            && actor.scopes.contains(t.scope)
            && (!t.admin_only || actor.user.role.is_owner())
    })
}

pub fn tool_catalog(actor: &Actor) -> Vec<Value> {
    all_tools()
        .into_iter()
        .filter(|t| actor.scopes.contains(t.scope) && (!t.admin_only || actor.user.role.is_owner()))
        .map(|t| {
            json!({
                "name": t.name,
                "description": t.description,
                "scope": t.scope,
                "read_only": t.read_only,
                "input_schema": (t.input_schema)(),
            })
        })
        .collect()
}

pub fn execute_tool(state: &AppState, actor: &Actor, name: &str, args: &Value) -> ApiResult<Value> {
    let def = all_tools()
        .into_iter()
        .find(|t| t.name == name)
        .ok_or_else(|| ApiError::not_found("unknown_or_forbidden_tool"))?;
    actor.require(def.scope, def.admin_only)?;

    let scope = actor.user.sql_scope();
    let limit = args
        .get("limit")
        .and_then(Value::as_u64)
        .unwrap_or(20)
        .clamp(1, 100) as i64;
    let offset = args
        .get("offset")
        .and_then(Value::as_u64)
        .unwrap_or(0)
        .min(100_000) as i64;
    let q = args
        .get("q")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("");
    let like = format!("%{q}%");

    match name {
        "search_tracks" => state.db.read(|conn| {
            with_sql_scope(&scope, || {
                let mut stmt = conn.prepare(
                    "SELECT id, library_id, title, artists, album, album_id, duration_ms, extra
                     FROM tracks
                     WHERE status = 'available'
                       AND (?1 = '' OR title LIKE ?2 OR artists LIKE ?2 OR album LIKE ?2 OR search_text LIKE ?2)
                     ORDER BY title COLLATE NOCASE
                     LIMIT ?3 OFFSET ?4",
                )?;
                let rows = stmt.query_map(params![q, like, limit, offset], |r| {
                    let artists_raw: String = r.get::<_, Option<String>>(3)?.unwrap_or_default();
                    let artists: Vec<String> =
                        serde_json::from_str(&artists_raw).unwrap_or_default();
                    let extra_raw: String = r.get::<_, Option<String>>(7)?.unwrap_or_default();
                    let extra: Value =
                        serde_json::from_str(&extra_raw).unwrap_or_else(|_| json!({}));
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, Option<String>>(1)?,
                        "title": r.get::<_, String>(2)?,
                        "artists": artists,
                        "artist": artists.join(", "),
                        "album": r.get::<_, Option<String>>(4)?,
                        "album_id": r.get::<_, Option<String>>(5)?,
                        "duration_ms": r.get::<_, Option<i64>>(6)?,
                        "genres": extra.get("genres").cloned().unwrap_or_else(|| json!([])),
                        "release_date": extra.get("release_date").cloned().unwrap_or(Value::Null),
                    }))
                })?;
                let items: Vec<Value> = rows.filter_map(Result::ok).collect();
                Ok(json!({ "items": items, "count": items.len() }))
            })
        }),
        "search_albums" => state.db.read(|conn| {
            with_sql_scope(&scope, || {
                let mut stmt = conn.prepare(
                    "SELECT album_id, library_id, album, album_artists, COUNT(*) AS track_count, SUM(duration_ms) AS duration_ms
                     FROM tracks
                     WHERE status = 'available'
                       AND album_id IS NOT NULL AND album_id != ''
                       AND (?1 = '' OR album LIKE ?2 OR album_artists LIKE ?2 OR search_text LIKE ?2)
                     GROUP BY album_id
                     ORDER BY album COLLATE NOCASE
                     LIMIT ?3 OFFSET ?4",
                )?;
                let rows = stmt.query_map(params![q, like, limit, offset], |r| {
                    let aa_raw: String = r.get::<_, Option<String>>(3)?.unwrap_or_default();
                    let artists: Vec<String> = serde_json::from_str(&aa_raw).unwrap_or_default();
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, Option<String>>(1)?,
                        "title": r.get::<_, Option<String>>(2)?,
                        "artists": artists,
                        "artist": artists.join(", "),
                        "track_count": r.get::<_, i64>(4)?,
                        "duration_ms": r.get::<_, Option<i64>>(5)?,
                    }))
                })?;
                let items: Vec<Value> = rows.filter_map(Result::ok).collect();
                Ok(json!({ "items": items, "count": items.len() }))
            })
        }),
        "search_artists" => state.db.read(|conn| {
            with_sql_scope(&scope, || {
                let mut stmt = conn.prepare(
                    "SELECT id, library_id, name
                     FROM people
                     WHERE (?1 = '' OR name LIKE ?2 OR normalized LIKE ?2)
                     ORDER BY name COLLATE NOCASE
                     LIMIT ?3 OFFSET ?4",
                )?;
                let rows = stmt.query_map(params![q, like, limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, Option<String>>(1)?,
                        "name": r.get::<_, String>(2)?,
                    }))
                })?;
                let items: Vec<Value> = rows.filter_map(Result::ok).collect();
                Ok(json!({ "items": items, "count": items.len() }))
            })
        }),
        "get_track" => {
            let track_id = args
                .get("track_id")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("track_id_required"))?;
            state.db.read(|conn| {
                let row: Option<Value> = conn
                    .query_row(
                        "SELECT t.id, t.library_id, t.title, t.artists, t.album, t.album_id, t.duration_ms, t.extra, COALESCE(m.version, 1)
                         FROM tracks t
                         LEFT JOIN track_metadata m ON m.track_id = t.id
                         WHERE t.id = ?1",
                        params![track_id],
                        |r| {
                            let artists_raw: String =
                                r.get::<_, Option<String>>(3)?.unwrap_or_default();
                            let artists: Vec<String> =
                                serde_json::from_str(&artists_raw).unwrap_or_default();
                            let extra_raw: String =
                                r.get::<_, Option<String>>(7)?.unwrap_or_default();
                            let extra: Value =
                                serde_json::from_str(&extra_raw).unwrap_or_else(|_| json!({}));
                            Ok(json!({
                                "id": r.get::<_, String>(0)?,
                                "library_id": r.get::<_, Option<String>>(1)?,
                                "title": r.get::<_, String>(2)?,
                                "artists": artists,
                                "artist": artists.join(", "),
                                "album": r.get::<_, Option<String>>(4)?,
                                "album_id": r.get::<_, Option<String>>(5)?,
                                "duration_ms": r.get::<_, Option<i64>>(6)?,
                                "genres": extra.get("genres").cloned().unwrap_or_else(|| json!([])),
                                "release_date": extra.get("release_date").cloned().unwrap_or(Value::Null),
                                "metadata_version": r.get::<_, i64>(8)?,
                            }))
                        },
                    )
                    .optional()?;
                row.ok_or_else(|| ApiError::not_found("track_not_found"))
            })
        }
        "get_personal_library" => state.db.read(|conn| {
            let memories: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM agent_memories WHERE user_id=?1",
                    params![actor.user_id()],
                    |r| r.get(0),
                )
                .unwrap_or(0);
            let favorites: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM favorites WHERE user_id=?1",
                    params![actor.user_id()],
                    |r| r.get(0),
                )
                .unwrap_or(0);
            let playlists: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM playlists WHERE owner_user_id=?1",
                    params![actor.user_id()],
                    |r| r.get(0),
                )
                .unwrap_or(0);
            Ok(json!({
                "user_id": actor.user_id(),
                "favorites_count": favorites,
                "playlists_count": playlists,
                "memories_count": memories,
            }))
        }),
        "list_playlists" => state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, name, description FROM playlists WHERE owner_user_id=?1 ORDER BY name COLLATE NOCASE LIMIT ?2 OFFSET ?3",
            )?;
            let rows = stmt
                .query_map(params![actor.user_id(), limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "name": r.get::<_, String>(1)?,
                        "description": r.get::<_, Option<String>>(2)?,
                    }))
                })
                .ok();
            let items: Vec<Value> = rows
                .map(|it| it.filter_map(Result::ok).collect())
                .unwrap_or_default();
            Ok(json!({ "items": items, "count": items.len() }))
        }),
        "list_podcasts" => state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, title, author, feed_url FROM podcasts ORDER BY title COLLATE NOCASE LIMIT ?1 OFFSET ?2",
            )?;
            let items: Vec<Value> = stmt
                .query_map(params![limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "title": r.get::<_, String>(1)?,
                        "author": r.get::<_, Option<String>>(2)?,
                        "feed_url": r.get::<_, Option<String>>(3)?,
                    }))
                })
                .map(|it| it.filter_map(Result::ok).collect())
                .unwrap_or_default();
            Ok(json!({ "items": items, "count": items.len() }))
        }),
        "list_books" => {
            let lib_id = args.get("library_id").and_then(Value::as_str);
            state.db.read(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT id, library_id, title, authors_json, series_name, has_ebook, has_audiobook
                     FROM books
                     WHERE (?1 IS NULL OR library_id=?1)
                       AND (?2 = '' OR title LIKE ?3 OR authors_json LIKE ?3)
                     ORDER BY title COLLATE NOCASE LIMIT ?4 OFFSET ?5",
                )?;
                let items: Vec<Value> = stmt
                    .query_map(params![lib_id, q, like, limit, offset], |r| {
                        let authors_raw: String = r.get(3)?;
                        let authors: Value =
                            serde_json::from_str(&authors_raw).unwrap_or_else(|_| json!([]));
                        Ok(json!({
                            "id": r.get::<_, String>(0)?,
                            "library_id": r.get::<_, String>(1)?,
                            "title": r.get::<_, String>(2)?,
                            "authors": authors,
                            "series_name": r.get::<_, Option<String>>(4)?,
                            "has_ebook": r.get::<_, i64>(5)? != 0,
                            "has_audiobook": r.get::<_, i64>(6)? != 0,
                        }))
                    })?
                    .filter_map(Result::ok)
                    .collect();
                Ok(json!({ "items": items, "count": items.len() }))
            })
        }
        "list_book_libraries" => state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, name, default_access, storage_mode, version FROM book_libraries ORDER BY name COLLATE NOCASE",
            )?;
            let items: Vec<Value> = stmt
                .query_map([], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "name": r.get::<_, String>(1)?,
                        "default_access": r.get::<_, String>(2)?,
                        "storage_mode": r.get::<_, String>(3)?,
                        "version": r.get::<_, i64>(4)?,
                    }))
                })?
                .filter_map(Result::ok)
                .collect();
            Ok(json!({ "items": items, "count": items.len() }))
        }),
        "get_book_detail" => {
            let book_id = args
                .get("book_id")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("book_id_required"))?;
            let chapter_opt = args.get("transcript_chapter").and_then(Value::as_i64);
            let ref_book_id = args.get("reference_book_id").and_then(Value::as_str);
            if chapter_opt.is_some() {
                actor.require("books:review", false)?;
            }
            if ref_book_id.is_some() {
                actor.require("books:text", false)?;
            }
            state.db.read(|conn| {
                let book: Option<Value> = conn
                    .query_row(
                        "SELECT id, library_id, title, subtitle, authors_json, narrators_json,
                                series_name, series_index, publisher, published_year, language,
                                description, tags_json, has_ebook, has_audiobook
                         FROM books WHERE id=?1",
                        params![book_id],
                        |r| {
                            Ok(json!({
                                "id": r.get::<_, String>(0)?,
                                "library_id": r.get::<_, String>(1)?,
                                "title": r.get::<_, String>(2)?,
                                "subtitle": r.get::<_, Option<String>>(3)?,
                                "authors": serde_json::from_str::<Value>(&r.get::<_, String>(4)?).unwrap_or_else(|_| json!([])),
                                "narrators": serde_json::from_str::<Value>(&r.get::<_, String>(5)?).unwrap_or_else(|_| json!([])),
                                "series_name": r.get::<_, Option<String>>(6)?,
                                "series_index": r.get::<_, Option<f64>>(7)?,
                                "publisher": r.get::<_, Option<String>>(8)?,
                                "published_year": r.get::<_, Option<i64>>(9)?,
                                "language": r.get::<_, Option<String>>(10)?,
                                "description": r.get::<_, Option<String>>(11)?,
                                "tags": serde_json::from_str::<Value>(&r.get::<_, String>(12)?).unwrap_or_else(|_| json!([])),
                                "has_ebook": r.get::<_, i64>(13)? != 0,
                                "has_audiobook": r.get::<_, i64>(14)? != 0,
                            }))
                        },
                    )
                    .optional()?;
                let Some(book) = book else {
                    return Err(ApiError::not_found("book_not_found"));
                };
                let chapters_total: i64 = conn
                    .query_row(
                        "SELECT COUNT(*) FROM book_audiobook_chapters WHERE book_id=?1 AND hidden=0",
                        params![book_id],
                        |r| r.get(0),
                    )
                    .unwrap_or(0);
                let mut ch_stmt = conn.prepare(
                    "SELECT chapter_index, title, duration_ms, section_title
                     FROM book_audiobook_chapters
                     WHERE book_id=?1 AND hidden=0
                     ORDER BY chapter_index ASC LIMIT ?2 OFFSET ?3",
                )?;
                let chapters: Vec<Value> = ch_stmt
                    .query_map(params![book_id, limit, offset], |r| {
                        Ok(json!({
                            "chapter_index": r.get::<_, i64>(0)?,
                            "title": r.get::<_, String>(1)?,
                            "duration_ms": r.get::<_, i64>(2)?,
                            "section_title": r.get::<_, Option<String>>(3)?,
                        }))
                    })
                    .map(|it| it.filter_map(Result::ok).collect())
                    .unwrap_or_default();

                let mut resp = json!({
                    "book": book,
                    "chapters_total": chapters_total,
                    "chapters": chapters,
                    "chapter_limit": limit,
                    "has_more_chapters": (offset + chapters.len() as i64) < chapters_total,
                    "skipped_files": [],
                });

                if let Some(ch_idx) = chapter_opt {
                    let req_job_id = args.get("job_id").and_then(Value::as_str);
                    let req_ver = args.get("transcript_version").and_then(Value::as_i64);
                    let tx_offset = args
                        .get("transcript_offset")
                        .and_then(Value::as_u64)
                        .unwrap_or(0) as usize;
                    let row: Option<(String, i64, String)> = conn
                        .query_row(
                            "SELECT id, version, result_json FROM compute_jobs
                             WHERE book_id=?1 AND chapter_index=?2 AND status='completed' AND result_json IS NOT NULL
                             ORDER BY rowid DESC LIMIT 1",
                            params![book_id, ch_idx],
                            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                        )
                        .optional()?;
                    let Some((job_id, version, result_raw)) = row else {
                        return Err(ApiError::not_found("book_transcript_not_found"));
                    };
                    if req_job_id.is_some_and(|j| j != job_id)
                        || req_ver.is_some_and(|v| v != version)
                    {
                        return Err(ApiError::conflict("book_transcript_conflict"));
                    }
                    let parsed: Value = serde_json::from_str(&result_raw).unwrap_or_else(|_| json!({}));
                    let segs = parsed
                        .get("polished")
                        .or_else(|| parsed.get("raw"))
                        .and_then(Value::as_array)
                        .cloned()
                        .unwrap_or_default();
                    let total = segs.len();
                    let items: Vec<Value> = segs
                        .into_iter()
                        .enumerate()
                        .skip(tx_offset)
                        .take(30)
                        .map(|(i, mut s)| {
                            let text = s.get("text").and_then(Value::as_str).unwrap_or("").to_string();
                            let truncated = text.chars().count() > 2000;
                            let clipped: String = text.chars().take(2000).collect();
                            if let Some(obj) = s.as_object_mut() {
                                obj.insert("index".to_string(), json!(i));
                                obj.insert("text".to_string(), json!(clipped));
                                obj.insert("text_truncated".to_string(), json!(truncated));
                            }
                            s
                        })
                        .collect();
                    let has_more = tx_offset + items.len() < total;
                    resp["transcript"] = json!({
                        "book_id": book_id,
                        "chapter_index": ch_idx,
                        "job_id": job_id,
                        "transcript_version": version,
                        "total": total,
                        "offset": tx_offset,
                        "items": items,
                        "has_more": has_more,
                    });
                }
                Ok(resp)
            })
        }
        "get_application_policy" => state.db.read(|conn| {
            let raw: Option<String> = conn
                .query_row(
                    "SELECT value FROM agent_preferences WHERE user_id=?1",
                    params![actor.user_id()],
                    |r| r.get(0),
                )
                .optional()?;
            let val = raw
                .and_then(|s| serde_json::from_str::<Value>(&s).ok())
                .and_then(|v| v.get("application_policy").cloned())
                .unwrap_or_else(|| json!({ "mode": "manual", "kinds": [], "version": 1 }));
            Ok(val)
        }),
        "get_draft" => {
            let draft_id = args
                .get("draft_id")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("draft_id_required"))?;
            state.db.read(|conn| {
                let row: Option<Value> = conn
                    .query_row(
                        "SELECT id, library_id, kind, title, payload, evidence, before_values, status, version, approved_version, approved_by, created_at, updated_at, result, trace_id, reverted_at
                         FROM agent_drafts WHERE id=?1 AND user_id=?2",
                        params![draft_id, actor.user_id()],
                        |r| {
                            Ok(json!({
                                "id": r.get::<_, String>(0)?,
                                "library_id": r.get::<_, Option<String>>(1)?,
                                "kind": r.get::<_, String>(2)?,
                                "title": r.get::<_, String>(3)?,
                                "payload": serde_json::from_str::<Value>(&r.get::<_, String>(4)?).unwrap_or_else(|_| json!({})),
                                "evidence": serde_json::from_str::<Value>(&r.get::<_, String>(5)?).unwrap_or_else(|_| json!([])),
                                "before_values": serde_json::from_str::<Value>(&r.get::<_, String>(6)?).unwrap_or_else(|_| json!({})),
                                "status": r.get::<_, String>(7)?,
                                "version": r.get::<_, i64>(8)?,
                                "approved_version": r.get::<_, Option<i64>>(9)?,
                                "approved_by": r.get::<_, Option<String>>(10)?,
                                "created_at": r.get::<_, String>(11)?,
                                "updated_at": r.get::<_, String>(12)?,
                                "result": r.get::<_, Option<String>>(13)?.and_then(|s| serde_json::from_str::<Value>(&s).ok()),
                                "trace_id": r.get::<_, String>(14)?,
                                "reverted_at": r.get::<_, Option<String>>(15)?,
                            }))
                        },
                    )
                    .optional()?;
                row.ok_or_else(|| ApiError::not_found("draft_not_found"))
            })
        }
        "get_lyrics_for_review" => {
            let track_id = args
                .get("track_id")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("track_id_required"))?;
            let req_ver = args.get("version").and_then(Value::as_i64);
            let req_digest = args.get("source_digest").and_then(Value::as_str);
            let off = offset as usize;
            let lim = limit as usize;
            state.db.read(|conn| {
                with_sql_scope(&scope, || {
                    let exists: Option<i64> = conn
                        .query_row(
                            "SELECT COALESCE(m.version, 1) FROM tracks t
                             LEFT JOIN track_metadata m ON m.track_id = t.id
                             WHERE t.id=?1 AND t.status='available' AND library_visible(t.library_id)",
                            params![track_id],
                            |r| r.get(0),
                        )
                        .optional()?;
                    let Some(file_version) = exists else {
                        return Err(ApiError::not_found("track_not_found"));
                    };
                    let row: Option<(Option<String>, i64)> = conn
                        .query_row(
                            "SELECT text, version FROM track_lyrics WHERE track_id=?1",
                            params![track_id],
                            |r| Ok((r.get(0)?, r.get(1)?)),
                        )
                        .optional()?;
                    let (raw_text, version) = row.unwrap_or((None, 1));
                    let text = raw_text.unwrap_or_default();
                    let source_digest = crate::common::sha256_hex(&text);
                    if req_ver.is_some_and(|v| v != version)
                        || req_digest.is_some_and(|d| d != source_digest)
                    {
                        return Err(ApiError::conflict("lyrics_version_conflict"));
                    }
                    let lines: Vec<String> = text.lines().map(String::from).collect();
                    let total = lines.len();
                    let items: Vec<Value> = lines
                        .into_iter()
                        .enumerate()
                        .skip(off)
                        .take(lim)
                        .map(|(i, line)| {
                            let truncated = line.chars().count() > 512;
                            let clipped: String = line.chars().take(512).collect();
                            json!({
                                "index": i,
                                "line_id": format!("line-{i}"),
                                "sung": !clipped.trim().is_empty() && !clipped.trim().starts_with('['),
                                "time_ms": Value::Null,
                                "text": clipped,
                                "text_truncated": truncated,
                            })
                        })
                        .collect();
                    let has_more = off + items.len() < total;
                    Ok(json!({
                        "track_id": track_id,
                        "version": version,
                        "file_version": file_version,
                        "source_digest": source_digest,
                        "items": items,
                        "total": total,
                        "offset": off,
                        "limit": lim,
                        "has_more": has_more,
                    }))
                })
            })
        }
        "list_podcast_transcripts" => {
            let podcast_id = args.get("podcast_id").and_then(Value::as_str);
            state.db.read(|conn| {
                let total: i64 = conn
                    .query_row(
                        "SELECT COUNT(*) FROM podcast_episode_transcripts t
                         JOIN podcast_episodes e ON e.id=t.episode_id
                         JOIN podcasts p ON p.id=e.podcast_id
                         WHERE t.status='ready' AND t.review_scope!='complete'
                           AND (?1 IS NULL OR e.podcast_id=?1)",
                        params![podcast_id],
                        |r| r.get(0),
                    )
                    .unwrap_or(0);
                let mut stmt = conn.prepare(
                    "SELECT t.episode_id, t.transcript_version, t.segment_count, t.review_scope,
                            t.updated_at, e.podcast_id, substr(p.title, 1, 200), substr(e.title, 1, 200)
                     FROM podcast_episode_transcripts t
                     JOIN podcast_episodes e ON e.id=t.episode_id
                     JOIN podcasts p ON p.id=e.podcast_id
                     WHERE t.status='ready' AND t.review_scope!='complete'
                       AND (?1 IS NULL OR e.podcast_id=?1)
                     ORDER BY t.updated_at DESC, t.episode_id
                     LIMIT ?2 OFFSET ?3",
                )?;
                let items: Vec<Value> = stmt
                    .query_map(params![podcast_id, limit, offset], |r| {
                        Ok(json!({
                            "episode_id": r.get::<_, String>(0)?,
                            "transcript_version": r.get::<_, i64>(1)?,
                            "segment_count": r.get::<_, i64>(2)?,
                            "review_scope": r.get::<_, String>(3)?,
                            "updated_at": r.get::<_, String>(4)?,
                            "podcast_id": r.get::<_, String>(5)?,
                            "podcast_title": r.get::<_, String>(6)?,
                            "episode_title": r.get::<_, String>(7)?,
                        }))
                    })
                    .map(|it| it.filter_map(Result::ok).collect())
                    .unwrap_or_default();
                let has_more = offset + items.len() as i64 > 0 && offset + items.len() as i64 > total
                    || (offset + items.len() as i64) < total;
                Ok(json!({
                    "items": items,
                    "total": total,
                    "limit": limit,
                    "offset": offset,
                    "has_more": has_more && (offset + items.len() as i64) < total,
                }))
            })
        }
        "get_podcast_transcript" => {
            let episode_id = args
                .get("episode_id")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("episode_id_required"))?;
            let req_ver = args.get("transcript_version").and_then(Value::as_i64);
            let off = offset as usize;
            let lim = args.get("limit").and_then(Value::as_u64).unwrap_or(30).clamp(1, 100) as usize;
            state.db.read(|conn| {
                type PodcastTxRow = (String, String, i64, String, String, String, String, String, String, String);
                let row: Option<PodcastTxRow> = conn
                    .query_row(
                        "SELECT t.episode_id, p.id, t.transcript_version, t.review_scope,
                                t.speaker_map_json, COALESCE(t.polished_segments_json, t.raw_segments_json),
                                p.title, e.title, COALESCE(p.description, ''), COALESCE(e.description, '')
                         FROM podcast_episode_transcripts t
                         JOIN podcast_episodes e ON e.id=t.episode_id
                         JOIN podcasts p ON p.id=e.podcast_id
                         WHERE t.episode_id=?1 AND t.status='ready'",
                        params![episode_id],
                        |r| {
                            Ok((
                                r.get(0)?,
                                r.get(1)?,
                                r.get(2)?,
                                r.get(3)?,
                                r.get(4)?,
                                r.get(5)?,
                                r.get(6)?,
                                r.get(7)?,
                                r.get(8)?,
                                r.get(9)?,
                            ))
                        },
                    )
                    .optional()?;
                let Some((ep_id, pod_id, ver, review_scope, smap_raw, segs_raw, ptitle, etitle, pdesc, edesc)) = row else {
                    return Err(ApiError::not_found("podcast_transcript_not_found"));
                };
                if req_ver.is_some_and(|v| v != ver) {
                    return Err(ApiError::conflict("podcast_transcript_conflict"));
                }
                let aliases: Value = serde_json::from_str(&smap_raw).unwrap_or_else(|_| json!({}));
                let segs: Vec<Value> = serde_json::from_str(&segs_raw).unwrap_or_default();
                let total = segs.len();
                let items: Vec<Value> = segs
                    .into_iter()
                    .enumerate()
                    .skip(off)
                    .take(lim)
                    .map(|(i, s)| {
                        let text = s.get("text").and_then(Value::as_str).unwrap_or("");
                        let truncated = text.chars().count() > 2000;
                        let clipped: String = text.chars().take(2000).collect();
                        let speaker = s.get("speaker").and_then(Value::as_str).unwrap_or("");
                        let cluster = s.get("cluster_id").and_then(Value::as_str).unwrap_or(speaker);
                        let alias = aliases
                            .get(cluster)
                            .and_then(Value::as_str)
                            .unwrap_or(speaker);
                        json!({
                            "index": i,
                            "start": s.get("start").cloned().unwrap_or(Value::Null),
                            "end": s.get("end").cloned().unwrap_or(Value::Null),
                            "cluster_id": cluster,
                            "speaker": alias,
                            "speaker_alias": alias,
                            "speaker_overridden": s.get("speaker_override").and_then(Value::as_bool).unwrap_or(false),
                            "text": clipped,
                            "text_truncated": truncated,
                        })
                    })
                    .collect();
                let has_more = off + items.len() < total;
                Ok(json!({
                    "episode_id": ep_id,
                    "podcast_id": pod_id,
                    "transcript_version": ver,
                    "review_scope": review_scope,
                    "podcast_title": ptitle.chars().take(200).collect::<String>(),
                    "podcast_title_truncated": ptitle.chars().count() > 200,
                    "episode_title": etitle.chars().take(200).collect::<String>(),
                    "episode_title_truncated": etitle.chars().count() > 200,
                    "podcast_description": pdesc.chars().take(2000).collect::<String>(),
                    "podcast_description_truncated": pdesc.chars().count() > 2000,
                    "episode_description": edesc.chars().take(4000).collect::<String>(),
                    "episode_description_truncated": edesc.chars().count() > 4000,
                    "items": items,
                    "total": total,
                    "limit": lim,
                    "offset": off,
                    "has_more": has_more,
                }))
            })
        }
        "list_drafts" => {
            let status = args.get("status").and_then(Value::as_str);
            state.db.read(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT id, kind, title, status, version, created_at, updated_at
                     FROM agent_drafts
                     WHERE user_id=?1 AND (?2 IS NULL OR status=?2)
                     ORDER BY updated_at DESC LIMIT ?3 OFFSET ?4",
                )?;
                let items: Vec<Value> = stmt
                    .query_map(params![actor.user_id(), status, limit, offset], |r| {
                        Ok(json!({
                            "id": r.get::<_, String>(0)?,
                            "kind": r.get::<_, String>(1)?,
                            "title": r.get::<_, String>(2)?,
                            "status": r.get::<_, String>(3)?,
                            "version": r.get::<_, i64>(4)?,
                            "created_at": r.get::<_, String>(5)?,
                            "updated_at": r.get::<_, String>(6)?,
                        }))
                    })?
                    .filter_map(Result::ok)
                    .collect();
                Ok(json!({ "items": items, "count": items.len() }))
            })
        }
        "create_draft" => {
            let kind = args
                .get("kind")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("kind_required"))?;
            let title = args
                .get("title")
                .and_then(Value::as_str)
                .ok_or_else(|| ApiError::unprocessable("title_required"))?;
            let payload = args.get("payload").cloned().unwrap_or_else(|| json!({}));
            let evidence = args.get("evidence").cloned().unwrap_or_else(|| json!([]));
            let library_id = args.get("library_id").and_then(Value::as_str);

            match kind {
                "lyrics_revision" => actor.require("lyrics:review", false)?,
                "podcast_transcript_review" => actor.require("library:manage", false)?,
                "book_transcript_review" => {
                    actor.require("books:review", false)?;
                    if payload.get("reference_book_id").is_some_and(|v| !v.is_null()) {
                        actor.require("books:text", false)?;
                    }
                }
                _ => {}
            }

            let id = Uuid::new_v4().to_string();
            let trace_id = Uuid::new_v4().simple().to_string();
            let now = now_iso();
            state.db.write(|conn| {
                conn.execute(
                    "INSERT INTO agent_drafts (id, user_id, library_id, kind, title, payload, evidence, before_values, status, version, created_at, updated_at, trace_id)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, '{}', 'pending', 1, ?8, ?8, ?9)",
                    params![
                        id,
                        actor.user_id(),
                        library_id,
                        kind,
                        title,
                        payload.to_string(),
                        evidence.to_string(),
                        now,
                        trace_id
                    ],
                )?;
                Ok(())
            })?;
            Ok(json!({
                "id": id,
                "kind": kind,
                "title": title,
                "status": "pending",
                "version": 1,
                "trace_id": trace_id,
            }))
        }
        "list_memories" => state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, content, version, created_at, updated_at FROM agent_memories WHERE user_id=?1 ORDER BY updated_at DESC",
            )?;
            let items: Vec<Value> = stmt
                .query_map(params![actor.user_id()], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "content": r.get::<_, String>(1)?,
                        "version": r.get::<_, i64>(2)?,
                        "created_at": r.get::<_, String>(3)?,
                        "updated_at": r.get::<_, String>(4)?,
                    }))
                })?
                .filter_map(Result::ok)
                .collect();
            Ok(json!({ "items": items, "count": items.len() }))
        }),
        "save_memory" => {
            let content = args
                .get("content")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| ApiError::unprocessable("content_required"))?;
            let id = Uuid::new_v4().to_string();
            let now = now_iso();
            state.db.write(|conn| {
                conn.execute(
                    "INSERT INTO agent_memories (id, user_id, content, version, created_at, updated_at) VALUES (?1, ?2, ?3, 1, ?4, ?4)",
                    params![id, actor.user_id(), content, now],
                )?;
                Ok(())
            })?;
            Ok(json!({ "id": id, "content": content, "version": 1, "created_at": now, "updated_at": now }))
        }
        "get_notifications" => state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT n.id, e.kind, e.title, e.summary, e.severity, n.read_at, n.created_at
                 FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id
                 WHERE n.user_id=?1 ORDER BY n.created_at DESC LIMIT ?2 OFFSET ?3",
            )?;
            let items: Vec<Value> = stmt
                .query_map(params![actor.user_id(), limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "kind": r.get::<_, String>(1)?,
                        "title": r.get::<_, String>(2)?,
                        "summary": r.get::<_, String>(3)?,
                        "severity": r.get::<_, String>(4)?,
                        "read_at": r.get::<_, Option<String>>(5)?,
                        "created_at": r.get::<_, String>(6)?,
                    }))
                })?
                .filter_map(Result::ok)
                .collect();
            Ok(json!({ "items": items, "count": items.len() }))
        }),
        "get_diagnostics" => {
            let events_count = state.diagnostics_events.lock().len();
            Ok(json!({
                "status": "ok",
                "version": ws_core::APP_VERSION,
                "diagnostics_events_buffered": events_count,
            }))
        }
        _ => Err(ApiError::not_found("unknown_or_forbidden_tool")),
    }
}
