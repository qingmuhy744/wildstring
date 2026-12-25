use axum::{
    extract::{Path, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::Response,
    routing::{delete, get, patch, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use uuid::Uuid;
use ws_core::auth::AuthUser;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::{
    future_iso, is_valid_scope, now_iso, page, parse_pagination, random_token, sha256_hex, Actor,
    SCOPES,
};
use crate::protocol::{
    check_endpoint, execute_model_request, gemini_model_id, is_valid_protocol, load_connection,
    normalize_protocol, usage_summary, validate_base_url, ModelRequestParams,
};
use crate::runs::{load_conversation_json, sse_for_run, start_run, StartRunInput};
use crate::secrets::{delete_secret, put_secret};
use crate::tools::{execute_tool, tool_catalog, tool_definitions};

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/agent/capabilities", get(capabilities))
        .route("/api/v1/agent/tools", get(list_tools))
        .route("/api/v1/agent/tools/{name}", post(call_tool))
        .route(
            "/api/v1/agent/credentials",
            get(list_credentials).post(create_credential),
        )
        .route(
            "/api/v1/agent/credentials/{identity}",
            delete(revoke_credential),
        )
        .route(
            "/api/v1/agent/application-policy",
            get(get_application_policy).put(put_application_policy),
        )
        .route(
            "/api/v1/agent/endpoint-policy",
            get(get_endpoint_policy).put(put_endpoint_policy),
        )
        .route(
            "/api/v1/agent/connections",
            get(list_connections).post(create_connection),
        )
        .route(
            "/api/v1/agent/connections/{identity}",
            patch(update_connection).delete(delete_connection),
        )
        .route(
            "/api/v1/agent/connections/{identity}/test",
            post(test_connection),
        )
        .route(
            "/api/v1/agent/conversations",
            get(list_conversations)
                .post(create_conversation)
                .delete(delete_all_conversations),
        )
        .route(
            "/api/v1/agent/conversations/{identity}",
            get(get_conversation)
                .patch(rename_conversation)
                .delete(delete_conversation),
        )
        .route(
            "/api/v1/agent/conversations/{identity}/summary",
            delete(clear_summary),
        )
        .route(
            "/api/v1/agent/conversations/{identity}/messages",
            post(send_message),
        )
        .route(
            "/api/v1/agent/conversations/{identity}/runs/{run_id}/retry",
            post(retry_run),
        )
        .route(
            "/api/v1/agent/conversations/{identity}/runs/{run_id}/events",
            get(run_events),
        )
        .route("/api/v1/agent/drafts", get(list_drafts).post(create_draft))
        .route("/api/v1/agent/drafts/revert-batch", post(revert_batch))
        .route(
            "/api/v1/agent/drafts/{identity}",
            get(get_draft).patch(patch_draft),
        )
        .route("/api/v1/agent/drafts/{identity}/accept", post(accept_draft))
        .route("/api/v1/agent/drafts/{identity}/apply", post(apply_draft))
        .route(
            "/api/v1/agent/drafts/{identity}/approve",
            post(approve_draft),
        )
        .route("/api/v1/agent/drafts/{identity}/reject", post(reject_draft))
        .route("/api/v1/agent/drafts/{identity}/revert", post(revert_draft))
        .route(
            "/api/v1/agent/drafts/{identity}/cover-preview",
            get(draft_cover_preview),
        )
        .route(
            "/api/v1/agent/memories",
            get(list_memories).post(create_memory),
        )
        .route(
            "/api/v1/agent/memories/{identity}",
            patch(update_memory).delete(delete_memory),
        )
        .route(
            "/api/v1/agent/assistant-preferences",
            get(get_assistant_preferences).put(put_assistant_preferences),
        )
        .route("/api/v1/agent/metadata-review", get(metadata_review))
        .route(
            "/api/v1/agent/metadata-review/albums",
            get(metadata_review_albums),
        )
        .route(
            "/api/v1/agent/metadata-review/accept",
            post(metadata_review_accept),
        )
        .route(
            "/api/v1/agent/metadata-review/reject",
            post(metadata_review_reject),
        )
        .route(
            "/api/v1/agent/metadata-review/stale/purge",
            post(metadata_review_purge_stale),
        )
        .route(
            "/api/v1/agent/metadata-review/cover",
            post(metadata_review_cover),
        )
        .route(
            "/api/v1/agent/books/{book_id}/curation-draft",
            post(book_curation_draft),
        )
        .route(
            "/api/v1/agent/book-libraries/{library_id}/rule-draft",
            post(book_rule_draft),
        )
        .route(
            "/api/v1/agent/book-libraries/{library_id}/curate-batch",
            post(book_curate_batch),
        )
        .route(
            "/api/v1/agent/book-curation-jobs/{job_id}",
            get(book_curation_job),
        )
}

#[derive(Deserialize, Default)]
struct PageQuery {
    limit: Option<usize>,
    offset: Option<usize>,
    status: Option<String>,
}

// --- Capabilities & Tools ---

async fn capabilities(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, false)?;
    Ok(Json(json!({
        "version": 1,
        "scopes": SCOPES,
        "tools": tool_definitions(),
        "features": {
            "drafts": true,
            "draft_accept_and_apply": true,
            "draft_revert": true,
            "automatic_application": true,
            "notifications": true,
            "telegram": true,
            "inspections": true,
            "schedules": true,
            "assistant": true,
            "research": true,
            "context_summary": true,
            "long_term_memory": true,
        },
        "profile": actor.profile(),
    })))
}

async fn list_tools(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, false)?;
    Ok(Json(json!({ "tools": tool_catalog(&actor) })))
}

async fn call_tool(
    State(state): State<AppState>,
    user: AuthUser,
    Path(name): Path<String>,
    Json(arguments): Json<Value>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, false)?;
    let trace_id = Uuid::new_v4().simple().to_string();
    let result = execute_tool(&state, &actor, &name, &arguments)?;
    Ok(Json(json!({ "result": result, "trace_id": trace_id })))
}

// --- Credentials (Personal Scoped API Tokens) ---

async fn list_credentials(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, scopes, created_at, expires_at, revoked_at, version
             FROM agent_credentials WHERE user_id=?1 ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            let scopes: Value =
                serde_json::from_str(&r.get::<_, String>(2)?).unwrap_or_else(|_| json!([]));
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(1)?,
                "scopes": scopes,
                "created_at": r.get::<_, String>(3)?,
                "expires_at": r.get::<_, String>(4)?,
                "revoked_at": r.get::<_, Option<String>>(5)?,
                "version": r.get::<_, i64>(6)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct CreateCredentialBody {
    name: String,
    #[serde(default)]
    scopes: Vec<String>,
    #[serde(default = "default_ttl_days")]
    expires_days: i64,
}
fn default_ttl_days() -> i64 {
    30
}

async fn create_credential(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateCredentialBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let name = body.name.trim();
    if name.is_empty() || name.chars().count() > 80 {
        return Err(ApiError::unprocessable("invalid_credential_name"));
    }
    let scopes: Vec<String> = if body.scopes.is_empty() {
        vec!["library:read".into(), "personal:read".into()]
    } else {
        for s in &body.scopes {
            if !is_valid_scope(s) {
                return Err(ApiError::unprocessable("invalid_scope"));
            }
            if !actor.scopes.contains(s) {
                return Err(ApiError::forbidden("agent_scope_required"));
            }
        }
        body.scopes.clone()
    };
    let days = body.expires_days.clamp(1, 365);
    let id = Uuid::new_v4().to_string();
    let token = random_token("ws_", 24);
    let th = sha256_hex(&token);
    let now = now_iso();
    let expires_at = future_iso(days * 86_400);
    let scopes_json = serde_json::to_string(&scopes).unwrap_or_else(|_| "[]".into());
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_credentials (id, user_id, name, token_hash, scopes, created_at, expires_at, version)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 1)",
            params![id, actor.user_id(), name, th, scopes_json, now, expires_at],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::OK,
        Json(json!({
            "id": id,
            "name": name,
            "token": token,
            "scopes": scopes,
            "created_at": now,
            "expires_at": expires_at,
            "revoked_at": Value::Null,
            "version": 1,
        })),
    ))
}

async fn revoke_credential(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_credentials SET revoked_at=?1, version=version+1 WHERE id=?2 AND user_id=?3 AND revoked_at IS NULL",
            params![now, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("credential_not_found"));
    }
    Ok(Json(
        json!({ "ok": true, "id": identity, "revoked_at": now }),
    ))
}

// --- Policies ---

fn load_pref_section(
    state: &AppState,
    user_id: &str,
    key: &str,
    default: Value,
) -> ApiResult<Value> {
    state.db.read(|conn| {
        let raw: Option<String> = conn
            .query_row(
                "SELECT value FROM agent_preferences WHERE user_id=?1",
                params![user_id],
                |r| r.get(0),
            )
            .optional()?;
        let parsed: Value = raw
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_else(|| json!({}));
        Ok(parsed.get(key).cloned().unwrap_or(default))
    })
}

fn save_pref_section(state: &AppState, user_id: &str, key: &str, val: Value) -> ApiResult<Value> {
    state.db.write(|conn| {
        let raw: Option<String> = conn
            .query_row(
                "SELECT value FROM agent_preferences WHERE user_id=?1",
                params![user_id],
                |r| r.get(0),
            )
            .optional()?;
        let mut parsed: Value = raw
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_else(|| json!({}));
        if let Some(obj) = parsed.as_object_mut() {
            obj.insert(key.to_string(), val.clone());
        }
        conn.execute(
            "INSERT INTO agent_preferences (user_id, value) VALUES (?1, ?2)
             ON CONFLICT(user_id) DO UPDATE SET value=excluded.value",
            params![user_id, parsed.to_string()],
        )?;
        Ok(val)
    })
}

async fn get_application_policy(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let mut allowed: Vec<&str> = if actor.user.role.is_owner() {
        vec![
            "metadata",
            "metadata_batch",
            "album_metadata",
            "lyrics",
            "lyrics_batch",
            "lyrics_revision",
            "cover",
            "playlist",
            "intake",
            "book_curation",
            "book_curation_batch",
            "book_rule",
            "book_transcript_review",
            "podcast_transcript_review",
        ]
    } else {
        let mut base = vec!["playlist"];
        if actor.profile() == "librarian" {
            base.push("podcast_transcript_review");
        }
        base
    };
    allowed.dedup();
    let saved = load_pref_section(&state, actor.user_id(), "application_policy", json!({}))?;
    let mode = saved
        .get("mode")
        .and_then(Value::as_str)
        .unwrap_or("manual");
    let version = saved.get("version").and_then(Value::as_i64).unwrap_or(1);
    let kinds: Vec<String> = saved
        .get("kinds")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .filter(|k| allowed.contains(k))
                .map(String::from)
                .collect()
        })
        .unwrap_or_else(|| allowed.iter().map(|s| (*s).to_string()).collect());
    Ok(Json(json!({
        "mode": mode,
        "kinds": kinds,
        "version": version,
        "allowed_kinds": allowed,
    })))
}

async fn put_application_policy(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let val = save_pref_section(&state, actor.user_id(), "application_policy", body)?;
    Ok(Json(val))
}

async fn get_endpoint_policy(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    actor.require("diagnostics:read", true)?;
    let val = state.db.read(|conn| {
        let row: Option<(String, i64)> = conn
            .query_row(
                "SELECT allowed_hosts, allow_private FROM agent_policy WHERE id=1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        Ok(match row {
            Some((hosts, allow_priv)) => json!({
                "allowed_hosts": serde_json::from_str::<Value>(&hosts).unwrap_or_else(|_| json!([])),
                "allow_private": allow_priv != 0,
            }),
            None => json!({ "allowed_hosts": [], "allow_private": false }),
        })
    })?;
    Ok(Json(val))
}

#[derive(Deserialize)]
struct EndpointPolicyBody {
    #[serde(default)]
    allowed_hosts: Vec<String>,
    #[serde(default)]
    allow_private: bool,
}

async fn put_endpoint_policy(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<EndpointPolicyBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    actor.require("diagnostics:read", true)?;
    let hosts_json = serde_json::to_string(&body.allowed_hosts).unwrap_or_else(|_| "[]".into());
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_policy (id, allowed_hosts, allow_private) VALUES (1, ?1, ?2)
             ON CONFLICT(id) DO UPDATE SET allowed_hosts=excluded.allowed_hosts, allow_private=excluded.allow_private",
            params![hosts_json, if body.allow_private { 1i64 } else { 0i64 }],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "allowed_hosts": body.allowed_hosts,
        "allow_private": body.allow_private,
    })))
}

// --- Model Connections ---

type ConnectionRow = (
    String,
    String,
    String,
    String,
    String,
    String,
    i64,
    Option<String>,
    i64,
    i64,
    i64,
    i64,
    i64,
    String,
    String,
    String,
);

fn connection_row_to_public(state: &AppState, user_id: &str, row: ConnectionRow) -> Value {
    let (
        id,
        owner_id,
        name,
        scope,
        base_url,
        model,
        timeout,
        secret_ref,
        shared,
        bg,
        budget,
        enabled,
        version,
        capabilities_raw,
        options_raw,
        created_at,
    ) = row;
    let capabilities: Value = serde_json::from_str(&capabilities_raw).unwrap_or_else(|_| json!({}));
    let options: Value = serde_json::from_str(&options_raw).unwrap_or_else(|_| json!({}));
    let usage = usage_summary(state, user_id, &id, budget);
    let mut obj = json!({
        "id": id,
        "name": name,
        "scope": scope,
        "base_url": base_url,
        "model": model,
        "timeout": timeout,
        "has_api_key": secret_ref.is_some(),
        "shared": shared != 0,
        "background_allowed": bg != 0,
        "daily_call_budget": budget,
        "enabled": enabled != 0,
        "version": version,
        "capabilities": capabilities,
        "created_at": created_at,
        "read_only": owner_id != user_id,
        "can_manage": owner_id == user_id,
    });
    if let (Some(dst), Some(opts)) = (obj.as_object_mut(), options.as_object()) {
        for (k, v) in opts {
            dst.insert(k.clone(), v.clone());
        }
        if !dst.contains_key("protocol") {
            dst.insert("protocol".to_string(), json!(normalize_protocol(&scope)));
        }
        if let Some(uobj) = usage.as_object() {
            for (k, v) in uobj {
                dst.insert(k.clone(), v.clone());
            }
        }
    }
    obj
}

fn load_public_connection(state: &AppState, actor: &Actor, identity: &str) -> ApiResult<Value> {
    let row = state.db.read(|conn| {
        conn.query_row(
            "SELECT c.id, c.user_id, c.name, c.scope, c.base_url, c.model, c.timeout, c.secret_ref,
                    c.shared, c.background_allowed, c.daily_call_budget, c.enabled, c.version,
                    c.capabilities, c.options, c.created_at
             FROM agent_connections c
             JOIN users u ON u.id=c.user_id
             WHERE c.id=?1 AND (c.user_id=?2 OR (c.shared=1 AND u.enabled=1))",
            params![identity, actor.user_id()],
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
                    r.get(10)?,
                    r.get(11)?,
                    r.get(12)?,
                    r.get(13)?,
                    r.get(14)?,
                    r.get(15)?,
                ))
            },
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some(row) = row else {
        return Err(ApiError::not_found("ai_connection_not_found"));
    };
    Ok(connection_row_to_public(state, actor.user_id(), row))
}

async fn list_connections(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let rows = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT c.id, c.user_id, c.name, c.scope, c.base_url, c.model, c.timeout, c.secret_ref,
                    c.shared, c.background_allowed, c.daily_call_budget, c.enabled, c.version,
                    c.capabilities, c.options, c.created_at
             FROM agent_connections c
             JOIN users u ON u.id=c.user_id
             WHERE c.user_id=?1 OR (c.scope='instance' AND c.shared=1 AND u.enabled=1 AND u.profile='owner') OR (c.shared=1 AND u.enabled=1)
             ORDER BY c.created_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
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
                r.get(10)?,
                r.get(11)?,
                r.get(12)?,
                r.get(13)?,
                r.get(14)?,
                r.get(15)?,
            ))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    let items: Vec<Value> = rows
        .into_iter()
        .map(|row| connection_row_to_public(&state, actor.user_id(), row))
        .collect();
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct ConnectionBody {
    name: String,
    #[serde(default = "default_conn_scope")]
    scope: String,
    base_url: String,
    model: String,
    #[serde(default)]
    api_key: Option<String>,
    #[serde(default)]
    clear_api_key: bool,
    #[serde(default = "default_timeout")]
    timeout: i64,
    #[serde(default)]
    shared: bool,
    #[serde(default)]
    background_allowed: bool,
    #[serde(default = "default_budget")]
    daily_call_budget: i64,
    #[serde(default = "default_true")]
    enabled: bool,
    #[serde(default)]
    version: Option<i64>,
    #[serde(default)]
    protocol: Option<String>,
    #[serde(default)]
    provider: Option<String>,
    #[serde(default)]
    reasoning_effort: Option<String>,
    #[serde(default)]
    max_output_tokens: Option<i64>,
    #[serde(default)]
    native_search: Option<bool>,
    #[serde(default)]
    stream_output: Option<bool>,
    #[serde(default)]
    options: Option<Value>,
}
fn default_conn_scope() -> String {
    "personal".to_string()
}
fn default_timeout() -> i64 {
    90
}
fn default_budget() -> i64 {
    100
}
fn default_true() -> bool {
    true
}

fn validate_and_merge_options(body: &ConnectionBody, prev: Option<&Value>) -> ApiResult<Value> {
    let mut map = prev.and_then(Value::as_object).cloned().unwrap_or_default();
    if let Some(opts) = body.options.as_ref().and_then(Value::as_object) {
        for (k, v) in opts {
            map.insert(k.clone(), v.clone());
        }
    }
    if let Some(ref proto) = body.protocol {
        if !is_valid_protocol(proto) {
            return Err(ApiError::unprocessable("unsupported_protocol"));
        }
        map.insert("protocol".to_string(), json!(normalize_protocol(proto)));
    } else if !map.contains_key("protocol") {
        let inferred = if matches!(
            body.scope.as_str(),
            "openai"
                | "openai_compatible"
                | "anthropic"
                | "gemini"
                | "responses"
                | "chat_completions"
        ) {
            normalize_protocol(&body.scope)
        } else {
            "chat_completions"
        };
        map.insert("protocol".to_string(), json!(inferred));
    }
    if let Some(ref prov) = body.provider {
        map.insert("provider".to_string(), json!(prov));
    } else if !map.contains_key("provider") {
        let proto = map
            .get("protocol")
            .and_then(Value::as_str)
            .unwrap_or("chat_completions");
        let default_prov = match proto {
            "gemini" => "gemini",
            "anthropic" => "anthropic",
            _ => "generic",
        };
        map.insert("provider".to_string(), json!(default_prov));
    }
    if let Some(ref eff) = body.reasoning_effort {
        map.insert("reasoning_effort".to_string(), json!(eff));
    } else if !map.contains_key("reasoning_effort") {
        map.insert("reasoning_effort".to_string(), json!("low"));
    }
    if let Some(toks) = body.max_output_tokens {
        map.insert(
            "max_output_tokens".to_string(),
            json!(toks.clamp(128, 32768)),
        );
    } else if !map.contains_key("max_output_tokens") {
        map.insert("max_output_tokens".to_string(), json!(8192));
    }
    if let Some(ns) = body.native_search {
        map.insert("native_search".to_string(), json!(ns));
    } else if !map.contains_key("native_search") {
        map.insert("native_search".to_string(), json!(false));
    }
    if let Some(so) = body.stream_output {
        map.insert("stream_output".to_string(), json!(so));
    } else if !map.contains_key("stream_output") {
        map.insert("stream_output".to_string(), json!(true));
    }

    let proto = map
        .get("protocol")
        .and_then(Value::as_str)
        .unwrap_or("chat_completions");
    if proto == "gemini" {
        gemini_model_id(&body.model)?;
    }
    Ok(Value::Object(map))
}

fn validate_api_key(key: &str) -> ApiResult<()> {
    if key.len() > 4096 || key.bytes().any(|b| !(32..=126).contains(&b)) {
        return Err(ApiError::unprocessable("invalid_api_key"));
    }
    Ok(())
}

async fn create_connection(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ConnectionBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let name = body.name.trim();
    if name.is_empty() || name.chars().count() > 100 {
        return Err(ApiError::unprocessable("invalid_connection_name"));
    }
    if body.scope == "instance" || body.shared {
        actor.require("diagnostics:read", true)?;
    }
    if !matches!(
        body.scope.as_str(),
        "personal"
            | "instance"
            | "openai"
            | "anthropic"
            | "gemini"
            | "openai_compatible"
            | "responses"
            | "chat_completions"
    ) {
        return Err(ApiError::unprocessable("unsupported_protocol"));
    }
    let base_url = validate_base_url(&body.base_url)?;
    check_endpoint(&state, &actor, &base_url, false)?;
    let opts = validate_and_merge_options(&body, None)?;
    if let Some(ref key) = body.api_key {
        validate_api_key(key)?;
    }

    let id = Uuid::new_v4().to_string();
    let now = now_iso();
    let secret_ref = if let Some(ref key) = body.api_key {
        if !key.is_empty() {
            Some(put_secret(&state.config.data_dir, &id, key)?)
        } else {
            None
        }
    } else {
        None
    };

    let db_res = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_connections (id, user_id, name, scope, base_url, model, timeout, secret_ref, shared, background_allowed, daily_call_budget, enabled, version, capabilities, created_at, options)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, 1, '{}', ?13, ?14)",
            params![
                id,
                actor.user_id(),
                name,
                body.scope,
                base_url,
                body.model.trim(),
                body.timeout.clamp(1, 120),
                secret_ref,
                if body.shared { 1i64 } else { 0i64 },
                if body.background_allowed { 1i64 } else { 0i64 },
                body.daily_call_budget.clamp(0, 10_000),
                if body.enabled { 1i64 } else { 0i64 },
                now,
                opts.to_string(),
            ],
        )?;
        Ok(())
    });
    if let Err(err) = db_res {
        delete_secret(&state.config.data_dir, secret_ref.as_deref());
        return Err(err);
    }
    let created = load_public_connection(&state, &actor, &id)?;
    Ok((StatusCode::CREATED, Json(created)))
}

async fn update_connection(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<ConnectionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    if body.scope == "instance" || body.shared {
        actor.require("diagnostics:read", true)?;
    }
    if !matches!(
        body.scope.as_str(),
        "personal"
            | "instance"
            | "openai"
            | "anthropic"
            | "gemini"
            | "openai_compatible"
            | "responses"
            | "chat_completions"
    ) {
        return Err(ApiError::unprocessable("unsupported_protocol"));
    }
    let base_url = validate_base_url(&body.base_url)?;
    check_endpoint(&state, &actor, &base_url, false)?;

    let prev: Option<(i64, Option<String>, String)> = state.db.read(|conn| {
        conn.query_row(
            "SELECT version, secret_ref, options FROM agent_connections WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some((prev_version, old_secret, prev_opts_raw)) = prev else {
        return Err(ApiError::not_found("ai_connection_not_found"));
    };
    if let Some(req_ver) = body.version {
        if req_ver != prev_version {
            return Err(ApiError::conflict("ai_connection_version_conflict"));
        }
    }
    let prev_opts: Value = serde_json::from_str(&prev_opts_raw).unwrap_or_else(|_| json!({}));
    let opts = validate_and_merge_options(&body, Some(&prev_opts))?;

    let new_secret = if body.clear_api_key {
        None
    } else if let Some(ref key) = body.api_key {
        validate_api_key(key)?;
        if key.is_empty() {
            None
        } else {
            Some(put_secret(&state.config.data_dir, &identity, key)?)
        }
    } else {
        old_secret.clone()
    };

    let db_res = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE agent_connections
             SET name=?1, scope=?2, base_url=?3, model=?4, timeout=?5, secret_ref=?6,
                 shared=?7, background_allowed=?8, daily_call_budget=?9, enabled=?10,
                 options=?11, version=version+1, capabilities='{}'
             WHERE id=?12 AND user_id=?13 AND version=?14",
            params![
                body.name.trim(),
                body.scope,
                base_url,
                body.model.trim(),
                body.timeout.clamp(1, 120),
                new_secret,
                if body.shared { 1i64 } else { 0i64 },
                if body.background_allowed { 1i64 } else { 0i64 },
                body.daily_call_budget.clamp(0, 10_000),
                if body.enabled { 1i64 } else { 0i64 },
                opts.to_string(),
                identity,
                actor.user_id(),
                prev_version,
            ],
        )?;
        if n == 0 {
            return Err(ApiError::conflict("ai_connection_version_conflict"));
        }
        Ok(())
    });
    if let Err(err) = db_res {
        if new_secret != old_secret {
            delete_secret(&state.config.data_dir, new_secret.as_deref());
        }
        return Err(err);
    }
    if old_secret != new_secret {
        delete_secret(&state.config.data_dir, old_secret.as_deref());
    }
    Ok(Json(load_public_connection(&state, &actor, &identity)?))
}

async fn delete_connection(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let old_secret: Option<String> = state.db.write(|conn| {
        let row: Option<Option<String>> = conn
            .query_row(
                "SELECT secret_ref FROM agent_connections WHERE id=?1 AND user_id=?2",
                params![identity, actor.user_id()],
                |r| r.get(0),
            )
            .optional()?;
        let Some(secret_ref) = row else {
            return Err(ApiError::not_found("ai_connection_not_found"));
        };
        conn.execute(
            "DELETE FROM agent_connections WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
        )?;
        Ok(secret_ref)
    })?;
    delete_secret(&state.config.data_dir, old_secret.as_deref());
    Ok(Json(json!({ "ok": true, "id": identity })))
}

async fn test_connection(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let cfg = load_connection(&state, &actor, &identity, false)?;
    let mut status = json!({
        "text": false,
        "structured": false,
        "tools": false,
        "tools_roundtrip": false,
        "native_search": "unverified",
        "tested_at": now_iso(),
    });
    let res: ApiResult<()> = async {
        let first = execute_model_request(
            &state,
            &actor,
            &cfg,
            &[json!({ "role": "user", "content": "Reply OK." })],
            ModelRequestParams {
                allow_native_search: false,
                ..Default::default()
            },
        )
        .await?;
        let text_ok = first
            .get("content")
            .and_then(Value::as_str)
            .is_some_and(|s| !s.is_empty());
        status["text"] = json!(text_ok);

        let probe_tool = json!({
            "type": "function",
            "function": {
                "name": "probe_connection",
                "description": "Return the supplied synthetic marker.",
                "parameters": {
                    "type": "object",
                    "properties": { "marker": { "type": "string" } },
                    "required": ["marker"],
                    "additionalProperties": false,
                }
            }
        });
        let second = execute_model_request(
            &state,
            &actor,
            &cfg,
            &[json!({
                "role": "user",
                "content": "Call probe_connection with marker wildstring-probe. Do not answer without the tool call."
            })],
            ModelRequestParams {
                allow_native_search: false,
                tools: Some(std::slice::from_ref(&probe_tool)),
                ..Default::default()
            },
        )
        .await?;
        let calls = second.get("tool_calls").and_then(Value::as_array);
        let tools_ok = calls.is_some_and(|arr| {
            arr.first().is_some_and(|c| {
                let fn_obj = &c["function"];
                let args: Value = fn_obj
                    .get("arguments")
                    .and_then(Value::as_str)
                    .and_then(|s| serde_json::from_str(s).ok())
                    .unwrap_or(Value::Null);
                fn_obj.get("name").and_then(Value::as_str) == Some("probe_connection")
                    && args == json!({ "marker": "wildstring-probe" })
            })
        });
        status["tools"] = json!(tools_ok);

        let third = execute_model_request(
            &state,
            &actor,
            &cfg,
            &[json!({
                "role": "user",
                "content": "Select only the synthetic candidate id fixture-track-1 (title 合成摇滚). Reply exactly JSON {\"track_ids\":[\"fixture-track-1\"]}. Do not invent other IDs."
            })],
            ModelRequestParams {
                allow_native_search: false,
                ..Default::default()
            },
        )
        .await?;
        let structured_ok = third
            .get("content")
            .and_then(Value::as_str)
            .and_then(|s| serde_json::from_str::<Value>(s.trim()).ok())
            .is_some_and(|v| v == json!({ "track_ids": ["fixture-track-1"] }));
        status["structured"] = json!(structured_ok);

        if !tools_ok {
            status["error_code"] = json!("ai_tools_not_verified");
        } else if !structured_ok {
            status["error_code"] = json!("ai_structured_not_verified");
        } else if let Some(call_id) = calls
            .and_then(|a| a.first())
            .and_then(|c| c.get("id"))
            .and_then(Value::as_str)
        {
            let mut msg2 = json!({
                "role": "assistant",
                "content": second.get("content").cloned().unwrap_or(Value::Null),
                "tool_calls": second.get("tool_calls").cloned().unwrap_or_else(|| json!([])),
            });
            if let Some(obj) = msg2.as_object_mut() {
                for (k, v) in crate::protocol::continuation(&second) {
                    obj.insert(k, v);
                }
            }
            let final_msg = execute_model_request(
                &state,
                &actor,
                &cfg,
                &[
                    json!({
                        "role": "user",
                        "content": "Call probe_connection with marker wildstring-probe, then repeat the returned marker."
                    }),
                    msg2,
                    json!({
                        "role": "tool",
                        "tool_call_id": call_id,
                        "content": "{\"marker\":\"wildstring-probe\"}",
                    }),
                ],
                ModelRequestParams {
                    allow_native_search: false,
                    tools: Some(std::slice::from_ref(&probe_tool)),
                    tool_choice: "none",
                    ..Default::default()
                },
            )
            .await?;
            let no_calls = final_msg
                .get("tool_calls")
                .and_then(Value::as_array)
                .is_none_or(|a| a.is_empty());
            let has_marker = final_msg
                .get("content")
                .and_then(Value::as_str)
                .is_some_and(|s| s.contains("wildstring-probe"));
            let rt_ok = no_calls && has_marker;
            status["tools_roundtrip"] = json!(rt_ok);
            if !rt_ok {
                status["error_code"] = json!("ai_tools_roundtrip_not_verified");
            }
        }
        Ok(())
    }
    .await;
    if let Err(err) = res {
        status["error_code"] = json!(err.detail());
    }
    let status_json = status.to_string();
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE agent_connections SET capabilities=?1 WHERE id=?2 AND version=?3",
            params![status_json, identity, cfg.version],
        )?;
        Ok(())
    });
    Ok(Json(status))
}

// --- Conversations & Runs ---

async fn list_conversations(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, title, connection_id, created_at, updated_at
             FROM agent_conversations WHERE user_id=?1 ORDER BY updated_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "title": r.get::<_, String>(1)?,
                "connection_id": r.get::<_, Option<String>>(2)?,
                "created_at": r.get::<_, String>(3)?,
                "updated_at": r.get::<_, String>(4)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct CreateConvBody {
    #[serde(default = "default_conv_title")]
    title: String,
    #[serde(default)]
    connection_id: Option<String>,
}
fn default_conv_title() -> String {
    "新对话".to_string()
}

async fn create_conversation(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateConvBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let id = Uuid::new_v4().to_string();
    let now = now_iso();
    let title = body.title.trim();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_conversations (id, user_id, title, connection_id, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?5)",
            params![id, actor.user_id(), title, body.connection_id, now],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::OK,
        Json(json!({
            "id": id,
            "title": title,
            "connection_id": body.connection_id,
            "created_at": now,
            "updated_at": now,
            "context_summary": Value::Null,
            "messages": [],
            "runs": [],
        })),
    ))
}

async fn get_conversation(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    Ok(Json(load_conversation_json(&state, &actor, &identity)?))
}

#[derive(Deserialize)]
struct RenameConvBody {
    title: String,
}

async fn rename_conversation(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<RenameConvBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_conversations SET title=?1, updated_at=?2 WHERE id=?3 AND user_id=?4",
            params![body.title.trim(), now_iso(), identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("conversation_not_found"));
    }
    Ok(Json(
        json!({ "ok": true, "id": identity, "title": body.title.trim() }),
    ))
}

async fn delete_conversation(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "DELETE FROM agent_conversations WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("conversation_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity })))
}

async fn delete_all_conversations(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let deleted = state.db.write(|conn| {
        Ok(conn.execute(
            "DELETE FROM agent_conversations WHERE user_id=?1",
            params![actor.user_id()],
        )?)
    })?;
    Ok(Json(json!({ "ok": true, "deleted": deleted })))
}

async fn clear_summary(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    state.db.write(|conn| {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM agent_conversations WHERE id=?1 AND user_id=?2",
                params![identity, actor.user_id()],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("conversation_not_found"));
        }
        conn.execute(
            "DELETE FROM agent_contexts WHERE conversation_id=?1",
            params![identity],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
struct SendMessageBody {
    content: String,
    #[serde(default)]
    connection_id: Option<String>,
    #[serde(default)]
    max_calls: Option<usize>,
    #[serde(default)]
    locale: Option<String>,
}

#[derive(Deserialize, Default)]
struct RetryRunBody {
    #[serde(default)]
    connection_id: Option<String>,
    #[serde(default)]
    max_calls: Option<usize>,
    #[serde(default)]
    locale: Option<String>,
}

#[derive(Deserialize, Default)]
struct StreamQuery {
    #[serde(default)]
    stream: String,
}

#[derive(Deserialize, Default)]
struct EventsQuery {
    #[serde(default)]
    after_seq: u64,
}

fn wants_sse(headers: &HeaderMap, stream_q: &str) -> bool {
    if stream_q == "1" {
        return true;
    }
    headers
        .get(header::ACCEPT)
        .and_then(|v| v.to_str().ok())
        .map(|s| {
            s.split(',').any(|part| {
                part.split(';')
                    .next()
                    .unwrap_or("")
                    .trim()
                    .eq_ignore_ascii_case("text/event-stream")
            })
        })
        .unwrap_or(false)
}

async fn send_message(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Path(identity): Path<String>,
    Query(sq): Query<StreamQuery>,
    Json(body): Json<SendMessageBody>,
) -> ApiResult<Response> {
    let actor = Actor::from_auth(&state, user, true)?;
    let content = body.content.trim().to_string();
    if content.is_empty() || content.chars().count() > 8000 {
        return Err(ApiError::unprocessable("message_content_required"));
    }
    start_run(
        state,
        actor,
        identity,
        StartRunInput {
            content,
            connection_id: body.connection_id,
            max_calls: body.max_calls,
            locale: body.locale,
            retry_id: None,
            stream: wants_sse(&headers, &sq.stream),
        },
    )
    .await
}

async fn retry_run(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Path((identity, run_id)): Path<(String, String)>,
    Query(sq): Query<StreamQuery>,
    body: Option<Json<RetryRunBody>>,
) -> ApiResult<Response> {
    let actor = Actor::from_auth(&state, user, true)?;
    let opts = body.map(|Json(b)| b).unwrap_or_default();
    start_run(
        state,
        actor,
        identity,
        StartRunInput {
            content: String::new(),
            connection_id: opts.connection_id,
            max_calls: opts.max_calls,
            locale: opts.locale,
            retry_id: Some(run_id),
            stream: wants_sse(&headers, &sq.stream),
        },
    )
    .await
}

async fn run_events(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Path((identity, run_id)): Path<(String, String)>,
    Query(q): Query<EventsQuery>,
) -> ApiResult<Response> {
    let actor = Actor::from_auth(&state, user, true)?;
    let last_id = headers
        .get("last-event-id")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<u64>().ok())
        .unwrap_or(0);
    let after_seq = q.after_seq.max(last_id);
    sse_for_run(&state, &actor, &identity, &run_id, after_seq)
}

// --- Drafts ---

fn row_to_draft(r: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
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
}

const DRAFT_COLS: &str = "id, library_id, kind, title, payload, evidence, before_values, status, version, approved_version, approved_by, created_at, updated_at, result, trace_id, reverted_at";

async fn list_drafts(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let sql = format!(
            "SELECT {DRAFT_COLS} FROM agent_drafts WHERE user_id=?1 AND (?2 IS NULL OR status=?2) ORDER BY updated_at DESC"
        );
        let mut stmt = conn.prepare(&sql)?;
        let rows = stmt.query_map(params![actor.user_id(), q.status], row_to_draft)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct CreateDraftBody {
    kind: String,
    title: String,
    #[serde(default)]
    payload: Value,
    #[serde(default)]
    evidence: Value,
    #[serde(default)]
    library_id: Option<String>,
}

async fn create_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateDraftBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let id = Uuid::new_v4().to_string();
    let trace_id = Uuid::new_v4().simple().to_string();
    let now = now_iso();
    let payload = if body.payload.is_null() {
        json!({})
    } else {
        body.payload
    };
    let evidence = if body.evidence.is_null() {
        json!([])
    } else {
        body.evidence
    };
    let draft = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_drafts (id, user_id, library_id, kind, title, payload, evidence, before_values, status, version, created_at, updated_at, trace_id)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, '{}', 'pending', 1, ?8, ?8, ?9)",
            params![id, actor.user_id(), body.library_id, body.kind, body.title.trim(), payload.to_string(), evidence.to_string(), now, trace_id],
        )?;
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
        conn.query_row(&sql, params![id], row_to_draft).map_err(ApiError::from)
    })?;
    Ok((StatusCode::CREATED, Json(draft)))
}

async fn get_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let draft = state.db.read(|conn| {
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1 AND user_id=?2");
        conn.query_row(&sql, params![identity, actor.user_id()], row_to_draft)
            .optional()?
            .ok_or_else(|| ApiError::not_found("draft_not_found"))
    })?;
    Ok(Json(draft))
}

#[derive(Deserialize)]
struct PatchDraftBody {
    version: i64,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    payload: Option<Value>,
}

async fn patch_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<PatchDraftBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let draft = state.db.write(|conn| {
        let cur: Option<(String, String)> = conn
            .query_row(
                "SELECT title, payload FROM agent_drafts WHERE id=?1 AND user_id=?2 AND version=?3 AND status='pending'",
                params![identity, actor.user_id(), body.version],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((cur_title, cur_payload)) = cur else {
            return Err(ApiError::conflict("draft_version_conflict"));
        };
        let new_title = body.title.unwrap_or(cur_title);
        let new_payload = body.payload.map(|v| v.to_string()).unwrap_or(cur_payload);
        conn.execute(
            "UPDATE agent_drafts SET title=?1, payload=?2, version=version+1, updated_at=?3 WHERE id=?4",
            params![new_title, new_payload, now, identity],
        )?;
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
        conn.query_row(&sql, params![identity], row_to_draft).map_err(ApiError::from)
    })?;
    Ok(Json(draft))
}

#[derive(Deserialize)]
struct VersionBody {
    version: i64,
}

async fn approve_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<VersionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let draft = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE agent_drafts SET status='approved', approved_version=version, approved_by=?1, version=version+1, updated_at=?2
             WHERE id=?3 AND user_id=?4 AND version=?5 AND status='pending'",
            params![actor.user_id(), now, identity, actor.user_id(), body.version],
        )?;
        if n == 0 {
            return Err(ApiError::conflict("draft_version_conflict"));
        }
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
        conn.query_row(&sql, params![identity], row_to_draft).map_err(ApiError::from)
    })?;
    Ok(Json(draft))
}

async fn reject_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<VersionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let draft = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE agent_drafts SET status='rejected', version=version+1, updated_at=?1
             WHERE id=?2 AND user_id=?3 AND version=?4 AND status IN ('pending','approved')",
            params![now, identity, actor.user_id(), body.version],
        )?;
        if n == 0 {
            return Err(ApiError::conflict("draft_version_conflict"));
        }
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
        conn.query_row(&sql, params![identity], row_to_draft)
            .map_err(ApiError::from)
    })?;
    Ok(Json(draft))
}

async fn apply_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<VersionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let draft =
        state.db.write(|conn| {
            let result = json!({ "applied": true, "applied_at": now });
            let n = conn.execute(
            "UPDATE agent_drafts SET status='applied', result=?1, version=version+1, updated_at=?2
             WHERE id=?3 AND user_id=?4 AND version=?5 AND status='approved'",
            params![result.to_string(), now, identity, actor.user_id(), body.version],
        )?;
            if n == 0 {
                return Err(ApiError::conflict("draft_must_be_approved_before_apply"));
            }
            let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
            conn.query_row(&sql, params![identity], row_to_draft)
                .map_err(ApiError::from)
        })?;
    Ok(Json(draft))
}

async fn accept_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<VersionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let draft = state.db.write(|conn| {
        let result = json!({ "applied": true, "applied_at": now });
        let n = conn.execute(
            "UPDATE agent_drafts SET status='applied', approved_version=version, approved_by=?1, result=?2, version=version+1, updated_at=?3
             WHERE id=?4 AND user_id=?5 AND version=?6 AND status IN ('pending','approved')",
            params![actor.user_id(), result.to_string(), now, identity, actor.user_id(), body.version],
        )?;
        if n == 0 {
            return Err(ApiError::conflict("draft_version_conflict"));
        }
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
        conn.query_row(&sql, params![identity], row_to_draft).map_err(ApiError::from)
    })?;
    Ok(Json(draft))
}

async fn revert_draft(
    State(state): State<AppState>,
    headers: HeaderMap,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<VersionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_revert_auth(&state, &headers, user)?;
    let now = now_iso();
    let draft = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE agent_drafts SET status='reverted', reverted_at=?1, version=version+1, updated_at=?1
             WHERE id=?2 AND user_id=?3 AND version=?4 AND status='applied'",
            params![now, identity, actor.user_id(), body.version],
        )?;
        if n == 0 {
            return Err(ApiError::conflict("draft_not_applied_or_version_conflict"));
        }
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE id=?1");
        conn.query_row(&sql, params![identity], row_to_draft).map_err(ApiError::from)
    })?;
    Ok(Json(draft))
}

#[derive(Deserialize)]
struct RevertBatchBody {
    draft_ids: Vec<String>,
}

async fn revert_batch(
    State(state): State<AppState>,
    headers: HeaderMap,
    user: AuthUser,
    Json(body): Json<RevertBatchBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_revert_auth(&state, &headers, user)?;
    let now = now_iso();
    let mut reverted = Vec::new();
    state.db.write(|conn| {
        for did in &body.draft_ids {
            let n = conn.execute(
                "UPDATE agent_drafts SET status='reverted', reverted_at=?1, version=version+1, updated_at=?1
                 WHERE id=?2 AND user_id=?3 AND status='applied'",
                params![now, did, actor.user_id()],
            )?;
            if n > 0 {
                reverted.push(did.clone());
            }
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "reverted": reverted })))
}

async fn draft_cover_preview(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Response> {
    let actor = Actor::from_auth(&state, user, true)?;
    actor.require("library:manage", true)?;
    let exists: Option<String> = state.db.read(|conn| {
        conn.query_row(
            "SELECT kind FROM agent_drafts WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
            |r| r.get(0),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    match exists.as_deref() {
        Some("cover") => Err(ApiError::not_found("cover_preview_unavailable")),
        _ => Err(ApiError::not_found("cover_draft_not_found")),
    }
}

// --- Memories ---

async fn list_memories(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, content, version, created_at, updated_at FROM agent_memories WHERE user_id=?1 ORDER BY updated_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "content": r.get::<_, String>(1)?,
                "version": r.get::<_, i64>(2)?,
                "created_at": r.get::<_, String>(3)?,
                "updated_at": r.get::<_, String>(4)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, 100, 0)))
}

#[derive(Deserialize)]
struct MemoryBody {
    content: String,
}

async fn create_memory(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<MemoryBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let content = body.content.trim();
    if content.is_empty() {
        return Err(ApiError::unprocessable("memory_content_required"));
    }
    let id = Uuid::new_v4().to_string();
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_memories (id, user_id, content, version, created_at, updated_at) VALUES (?1, ?2, ?3, 1, ?4, ?4)",
            params![id, actor.user_id(), content, now],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::OK,
        Json(
            json!({ "id": id, "content": content, "version": 1, "created_at": now, "updated_at": now }),
        ),
    ))
}

async fn update_memory(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<MemoryBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let content = body.content.trim();
    let now = now_iso();
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_memories SET content=?1, version=version+1, updated_at=?2 WHERE id=?3 AND user_id=?4",
            params![content, now, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("memory_not_found"));
    }
    Ok(Json(
        json!({ "id": identity, "content": content, "updated_at": now }),
    ))
}

async fn delete_memory(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "DELETE FROM agent_memories WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("memory_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity })))
}

// --- Assistant Preferences ---

async fn get_assistant_preferences(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let val = load_pref_section(
        &state,
        actor.user_id(),
        "assistant",
        json!({ "default_connection_id": null, "memory_enabled": true, "web_search_enabled": false }),
    )?;
    Ok(Json(val))
}

async fn put_assistant_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let val = save_pref_section(&state, actor.user_id(), "assistant", body)?;
    Ok(Json(val))
}

// --- Metadata Review ---

async fn metadata_review(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let items = state.db.read(|conn| {
        let sql = format!("SELECT {DRAFT_COLS} FROM agent_drafts WHERE user_id=?1 AND status='pending' ORDER BY updated_at DESC");
        let mut stmt = conn.prepare(&sql)?;
        let rows = stmt.query_map(params![actor.user_id()], row_to_draft)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, 100, 0)))
}

async fn metadata_review_albums(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let _actor = Actor::from_auth(&state, user, true)?;
    Ok(Json(page(vec![], 100, 0)))
}

async fn metadata_review_accept(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let _actor = Actor::from_auth(&state, user, true)?;
    Ok(Json(
        json!({ "ok": true, "accepted": body.get("ids").cloned().unwrap_or_else(|| json!([])) }),
    ))
}

async fn metadata_review_reject(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let _actor = Actor::from_auth(&state, user, true)?;
    Ok(Json(
        json!({ "ok": true, "rejected": body.get("ids").cloned().unwrap_or_else(|| json!([])) }),
    ))
}

async fn metadata_review_purge_stale(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let _actor = Actor::from_auth(&state, user, true)?;
    Ok(Json(json!({ "ok": true, "purged": 0 })))
}

async fn metadata_review_cover(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateDraftBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    if body.kind != "cover" {
        return Err(ApiError::unprocessable("cover_required"));
    }
    create_draft(State(state), user, Json(body)).await
}

// --- Book Curation ---

async fn book_curation_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(book_id): Path<String>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let body = CreateDraftBody {
        kind: "book_curation".to_string(),
        title: format!("Book curation draft: {book_id}"),
        payload: json!({ "book_id": book_id }),
        evidence: json!([]),
        library_id: None,
    };
    create_draft(State(state), user, Json(body)).await
}

async fn book_rule_draft(
    State(state): State<AppState>,
    user: AuthUser,
    Path(library_id): Path<String>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let body = CreateDraftBody {
        kind: "book_rule".to_string(),
        title: format!("Book rule draft: {library_id}"),
        payload: json!({ "library_id": library_id }),
        evidence: json!([]),
        library_id: Some(library_id),
    };
    create_draft(State(state), user, Json(body)).await
}

async fn book_curate_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(library_id): Path<String>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let job_id = Uuid::new_v4().to_string();
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_tasks (id, user_id, auth_version, status, stage, parameters, created_at, updated_at, trace_id, library_id)
             VALUES (?1, ?2, ?3, 'queued', 'queued', ?4, ?5, ?5, ?6, ?7)",
            params![
                job_id,
                actor.user_id(),
                actor.user.version,
                json!({ "kind": "book_curate_batch", "library_id": library_id }).to_string(),
                now,
                Uuid::new_v4().simple().to_string(),
                library_id,
            ],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::ACCEPTED,
        Json(json!({ "job_id": job_id, "status": "queued", "library_id": library_id })),
    ))
}

async fn book_curation_job(
    State(state): State<AppState>,
    user: AuthUser,
    Path(job_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let row = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, status, stage, counts, results, created_at, updated_at FROM agent_tasks WHERE id=?1 AND user_id=?2",
            params![job_id, actor.user_id()],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "status": r.get::<_, String>(1)?,
                    "stage": r.get::<_, String>(2)?,
                    "counts": serde_json::from_str::<Value>(&r.get::<_, String>(3)?).unwrap_or_else(|_| json!({})),
                    "results": serde_json::from_str::<Value>(&r.get::<_, String>(4)?).unwrap_or_else(|_| json!([])),
                    "created_at": r.get::<_, String>(5)?,
                    "updated_at": r.get::<_, String>(6)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("job_not_found"))
    })?;
    Ok(Json(row))
}
