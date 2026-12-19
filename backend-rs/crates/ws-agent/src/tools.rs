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
            description: "列出书籍库中的书籍",
            scope: "books:review",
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
                    "SELECT id, library_id, title, artist, album, album_id, duration, genre, year
                     FROM tracks
                     WHERE (?1 = '' OR title LIKE ?2 OR artist LIKE ?2 OR album LIKE ?2)
                     ORDER BY title COLLATE NOCASE
                     LIMIT ?3 OFFSET ?4",
                )?;
                let rows = stmt.query_map(params![q, like, limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, Option<String>>(1)?,
                        "title": r.get::<_, String>(2)?,
                        "artist": r.get::<_, Option<String>>(3)?,
                        "album": r.get::<_, Option<String>>(4)?,
                        "album_id": r.get::<_, Option<String>>(5)?,
                        "duration": r.get::<_, Option<f64>>(6)?,
                        "genre": r.get::<_, Option<String>>(7)?,
                        "year": r.get::<_, Option<i64>>(8)?,
                    }))
                })?;
                let items: Vec<Value> = rows.filter_map(Result::ok).collect();
                Ok(json!({ "items": items, "count": items.len() }))
            })
        }),
        "search_albums" => state.db.read(|conn| {
            with_sql_scope(&scope, || {
                let mut stmt = conn.prepare(
                    "SELECT id, library_id, title, artist, year, track_count
                     FROM albums
                     WHERE (?1 = '' OR title LIKE ?2 OR artist LIKE ?2)
                     ORDER BY title COLLATE NOCASE
                     LIMIT ?3 OFFSET ?4",
                )?;
                let rows = stmt.query_map(params![q, like, limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, Option<String>>(1)?,
                        "title": r.get::<_, String>(2)?,
                        "artist": r.get::<_, Option<String>>(3)?,
                        "year": r.get::<_, Option<i64>>(4)?,
                        "track_count": r.get::<_, Option<i64>>(5)?,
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
                     FROM artists
                     WHERE (?1 = '' OR name LIKE ?2)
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
                        "SELECT id, library_id, title, artist, album, album_id, duration, genre, year, metadata_version
                         FROM tracks WHERE id=?1",
                        params![track_id],
                        |r| {
                            Ok(json!({
                                "id": r.get::<_, String>(0)?,
                                "library_id": r.get::<_, Option<String>>(1)?,
                                "title": r.get::<_, String>(2)?,
                                "artist": r.get::<_, Option<String>>(3)?,
                                "album": r.get::<_, Option<String>>(4)?,
                                "album_id": r.get::<_, Option<String>>(5)?,
                                "duration": r.get::<_, Option<f64>>(6)?,
                                "genre": r.get::<_, Option<String>>(7)?,
                                "year": r.get::<_, Option<i64>>(8)?,
                                "metadata_version": r.get::<_, Option<i64>>(9)?,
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
        "list_books" => state.db.read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, library_id, title, author FROM books ORDER BY title COLLATE NOCASE LIMIT ?1 OFFSET ?2",
            )?;
            let items: Vec<Value> = stmt
                .query_map(params![limit, offset], |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, Option<String>>(1)?,
                        "title": r.get::<_, String>(2)?,
                        "author": r.get::<_, Option<String>>(3)?,
                    }))
                })
                .map(|it| it.filter_map(Result::ok).collect())
                .unwrap_or_default();
            Ok(json!({ "items": items, "count": items.len() }))
        }),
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
