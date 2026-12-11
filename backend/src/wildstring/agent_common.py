"""Agent contracts shared by routes and service mixins, without platform imports."""

from __future__ import annotations

import functools
import hashlib
import json
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta

from fastapi import HTTPException
from pydantic import ValidationError

from wildstring.agent_diagnostics import DEFINITIONS as DIAGNOSTIC_TOOLS
from wildstring.agent_models import SCOPES


def encoded(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def future(seconds):
    return (datetime.now(UTC) + timedelta(seconds=seconds)).isoformat()


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


class AgentInputError(HTTPException):
    def __init__(
        self,
        failure: ValidationError | None = None,
        *,
        issues: list[dict[str, str]] | None = None,
    ):
        super().__init__(422, "agent_invalid_input")
        if issues is not None:
            self.issues = [
                {
                    "field": str(item.get("field") or "$")[:120],
                    "type": str(item.get("type") or "value_error")[:60],
                    "message": str(item.get("message") or "Invalid input")[:160],
                }
                for item in issues[:8]
            ]
        elif failure is not None:
            self.issues = [
                {
                    "field": ".".join(str(part) for part in issue["loc"])[:120] or "$",
                    "type": issue["type"],
                    "message": issue["msg"][:160],
                }
                for issue in failure.errors(
                    include_url=False, include_input=False, include_context=False
                )[:8]
            ]
        else:
            self.issues = []

    @classmethod
    def from_issues(cls, issues: list[dict[str, str]]) -> AgentInputError:
        return cls(issues=issues)


def input_error(field: str, issue_type: str, message: str) -> AgentInputError:
    return AgentInputError(issues=[{"field": field, "type": issue_type, "message": message}])


def validate(model, value):
    try:
        return model.model_validate(value)
    except ValidationError as failure:
        raise AgentInputError(failure) from None
    except (TypeError, ValueError) as failure:
        raise input_error("$", "value_error", str(failure) or "Invalid input") from None


@dataclass(frozen=True)
class Actor:
    user_id: str
    version: int
    scopes: frozenset[str] = frozenset(SCOPES)
    credential_id: str | None = None
    profile: str = "listener"

    def require(self, scope, *, admin=False):
        if scope not in self.scopes or (admin and self.profile != "owner"):
            raise HTTPException(
                403, "agent_scope_required" if scope not in self.scopes else "admin_required"
            )


TOOLS = {
    "search_tracks": (
        "搜索真实曲库歌曲，支持关键字及 album_id、artist_id、missing_cover、missing_release_date 筛选",
        "library:read",
        True,
        {
            "q": "string",
            "limit": "integer",
            "offset": "integer",
            "album_id": "string",
            "artist_id": "string",
            "missing_cover": "boolean",
            "missing_release_date": "boolean",
        },
    ),
    "search_albums": (
        "搜索曲库专辑，支持关键字及 artist_id、missing_cover、missing_release_date 筛选",
        "library:read",
        True,
        {
            "q": "string",
            "limit": "integer",
            "offset": "integer",
            "artist_id": "string",
            "missing_cover": "boolean",
            "missing_release_date": "boolean",
        },
    ),
    "search_artists": (
        "搜索曲库艺人",
        "library:read",
        True,
        {"q": "string", "limit": "integer", "offset": "integer"},
    ),
    "get_track": (
        "读取真实歌曲和元数据版本，不含音频路径",
        "library:read",
        True,
        {"track_id": "string"},
    ),
    "get_personal_library": (
        "读取本人收藏、歌单或收听历史",
        "personal:read",
        True,
        {"kind": "string", "limit": "integer", "offset": "integer"},
    ),
    "get_application_policy": (
        "读取本人整理方式和自动应用类型；只能由用户在站内修改授权",
        "drafts:write",
        True,
        {},
    ),
    "create_draft": (
        "生成有版本和依据的草案（修改曲库前先读 get_application_policy；可传可选 idempotency_key 支持创建重试幂等；metadata_batch 支持 shared_overrides；playlist 增量修改可传 operation='patch'；lyrics_batch 基于 lyric_scan 且固定待站内人工确认；cover 支持 suggestion_id 或同专辑 source_track_id 复用）；默认 summary=true 省略 payload/before/evidence 并折叠批量 result（传 summary=false 或调用 get_draft 获取完整明细）；用户开启自动整理且凭据有 drafts:apply 时，授权类型会直接应用；以返回 status 为准，共享曲库修改需要管理员。book_curation 的 payload 仅接受 book_id、state_digest、metadata、chapters、skipped_files。没有 HTTPS 来源链接时省略 evidence[].url。",
        "drafts:write",
        False,
        {
            "kind": "string",
            "title": "string",
            "payload": "object",
            "evidence": "array",
            "idempotency_key": "string",
            "summary": "boolean",
        },
    ),
    "get_draft": ("读取本人草案", "drafts:write", True, {"draft_id": "string"}),
    "apply_draft": (
        "应用已在站内批准的草案，或按用户当前自动整理授权应用待确认草案；仍校验版本和权限；默认 summary=true 返回精简结果（传 summary=false 返回完整草案）",
        "drafts:apply",
        False,
        {
            "draft_id": "string",
            "version": "integer",
            "idempotency_key": "string",
            "summary": "boolean",
        },
    ),
    "submit_inspection": (
        "提交持久巡检，默认本地规则（支持 scope=recent|library）；显式开启AI并选择连接和预算时会调用模型并可能计费，结果按用户的整理授权审核或应用",
        "tasks:write",
        False,
        {
            "track_ids": "array",
            "scope": "string",
            "max_tracks": "integer",
            "max_calls": "integer",
            "use_ai": "boolean",
            "rules": "array",
            "connection_id": "string",
        },
    ),
    "cancel_task": ("协作取消本人任务", "tasks:write", False, {"task_id": "string"}),
    "list_notifications": (
        "读取本人站内通知，不改变已读状态",
        "notifications:read",
        True,
        {"limit": "integer", "offset": "integer"},
    ),
}


TOOLS.update(DIAGNOSTIC_TOOLS)

TOOLS.update(
    {
        "get_metadata_suggestions": (
            "读取已有联网元数据候选及证据，不自动查询或应用",
            "library:read",
            True,
            {"track_id": "string"},
        ),
        "request_metadata_refresh": (
            "管理员提交指定歌曲的联网候选查询，同时产生元数据与封面候选（随后用 get_metadata_suggestions 或 get_cover_candidates 读取），不自动应用结果",
            "tasks:write",
            False,
            {"track_ids": "array", "force": "boolean"},
        ),
    }
)

LIBRARY_TARGET_REQUIRED = frozenset(
    {
        "search_tracks",
        "search_albums",
        "search_artists",
        "get_library_summary",
        "list_metadata_values",
        "get_personal_library",
        "inspect_library",
        "submit_inspection",
        "get_import_settings",
        "set_import_settings",
        "discover_imports",
        "list_intake_items",
        "submit_library_task",
        "list_library_tasks",
        "submit_lyric_scan",
        "list_lyric_scans",
    }
)


REQUIRED_TOOL_FIELDS: dict[str, tuple[str, ...]] = {
    "get_track": ("track_id",),
    "get_metadata_suggestions": ("track_id",),
    "request_metadata_refresh": ("track_ids",),
    "get_draft": ("draft_id",),
    "apply_draft": ("draft_id", "version", "idempotency_key"),
    "create_draft": ("kind", "title", "payload"),
    "cancel_task": ("task_id",),
    "get_personal_library": ("kind",),
    "get_operation_trace": ("trace_id",),
    "get_task_diagnostics": ("task_id",),
}


@functools.lru_cache(maxsize=1)
def _cached_tool_definitions() -> tuple[dict, ...]:
    from wildstring.agent_book_models import DEFINITIONS as BOOK_TOOLS
    from wildstring.agent_music_models import DEFINITIONS as MUSIC_TOOLS
    from wildstring.agent_tool_schemas import describe

    definitions = [
        {
            "name": name,
            "description": desc,
            "scope": scope,
            "read_only": readonly,
            "input_schema": describe(
                name,
                {
                    "type": "object",
                    "properties": {
                        key: {
                            "type": value,
                            **(
                                {"items": {"type": "string"}}
                                if value == "array" and key == "track_ids"
                                else {"items": {"type": "object"}}
                                if value == "array"
                                else {}
                            ),
                        }
                        for key, value in properties.items()
                    },
                    "required": list(REQUIRED_TOOL_FIELDS.get(name, ())),
                    "additionalProperties": False,
                },
            ),
        }
        for name, (desc, scope, readonly, properties) in TOOLS.items()
    ] + [
        {
            "name": name,
            "description": desc,
            "scope": scope,
            "read_only": readonly,
            "input_schema": model.model_json_schema(),
        }
        for name, (desc, scope, readonly, model) in MUSIC_TOOLS.items()
    ]
    for definition in definitions:
        definition["input_schema"]["properties"]["library_id"] = {
            "type": "string",
            "minLength": 1,
            "maxLength": 128,
            "description": "可选的音乐库 ID；只影响按音乐库执行的工具。",
        }
    return tuple(
        definitions
        + [
            {
                "name": name,
                "description": desc,
                "scope": scope,
                "read_only": readonly,
                "input_schema": model.model_json_schema(),
            }
            for name, (desc, scope, readonly, model) in BOOK_TOOLS.items()
        ]
    )


@functools.lru_cache(maxsize=1)
def _tool_definitions_by_name() -> dict[str, dict]:
    return {tool["name"]: tool for tool in _cached_tool_definitions()}


def tool_definitions():
    return list(_cached_tool_definitions())


def tool_definition(name: str) -> dict | None:
    return _tool_definitions_by_name().get(name)
