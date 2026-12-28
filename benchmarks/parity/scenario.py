"""Scripted ~95-step cross-domain parity scenario executed against each backend."""

from __future__ import annotations

import http.cookiejar
import json
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from .fingerprint import extract_fingerprint, normalize_volatile

CLIENT_HEADER = {"X-Wildstring-Client": "web"}
TRACK_INDEX_KEYS = ["0–9", *"ABCDEFGHIJKLMNOPQRSTUVWXYZ", "#"]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


@dataclass
class HttpResult:
    status: int
    headers: dict[str, str]
    raw: bytes
    body: Any = None
    is_json: bool = False


class Session:
    """Thin stdlib HTTP client with cookie jar and loopback-only direct opener."""

    def __init__(self, base_url: str, timeout: float = 15.0):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}),
            NoRedirect(),
            urllib.request.HTTPCookieProcessor(self.jar),
        )

    def request(
        self,
        method: str,
        path: str,
        *,
        body: Any = None,
        headers: dict[str, str] | None = None,
        use_cookies: bool = True,
    ) -> HttpResult:
        data = None
        req_headers = dict(CLIENT_HEADER)
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            req_headers["Content-Type"] = "application/json"
        if headers:
            req_headers.update(headers)
        req = urllib.request.Request(  # nosec B310: fixed loopback container URL
            self.base_url + path,
            data=data,
            headers=req_headers,
            method=method,
        )
        opener = (
            self.opener
            if use_cookies
            else urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
        )
        try:
            with opener.open(req, timeout=self.timeout) as resp:  # nosec B310
                raw = resp.read()
                status = resp.status
                resp_headers = {k.lower(): v for k, v in resp.headers.items()}
        except urllib.error.HTTPError as err:
            raw = err.read()
            status = err.code
            resp_headers = {k.lower(): v for k, v in err.headers.items()}
        is_json = False
        parsed = None
        content_type = resp_headers.get("content-type", "")
        if raw and ("json" in content_type or raw[:1] in (b"{", b"[")):
            try:
                parsed = json.loads(raw.decode("utf-8"))
                is_json = True
            except (UnicodeDecodeError, json.JSONDecodeError):
                # Retain raw response bytes for non-JSON comparisons.
                pass
        elif raw and "text/event-stream" in content_type:
            for line in raw.decode("utf-8", errors="replace").splitlines():
                if line.startswith("data:"):
                    payload = line[5:].strip()
                    if payload:
                        try:
                            parsed = json.loads(payload)
                            is_json = True
                            break
                        except json.JSONDecodeError:
                            continue
        return HttpResult(
            status=status,
            headers=resp_headers,
            raw=raw,
            body=parsed,
            is_json=is_json,
        )


@dataclass
class Context:
    session: Session
    password: str
    expected: dict[str, Any]
    state: dict[str, Any] = field(default_factory=dict)

    def lib_headers(self) -> dict[str, str]:
        lib_id = self.state.get("library_id")
        return {"X-Wildstring-Library": lib_id} if lib_id else {}


def _extract_id(body: Any, *keys: str) -> str | None:
    if isinstance(body, dict):
        for key in keys:
            val = body.get(key)
            if isinstance(val, str) and val:
                return val
    return None


def _safe_len(body: Any, key: str = "items") -> int | None:
    if isinstance(body, dict) and isinstance(body.get(key), list):
        return len(body[key])
    if isinstance(body, list):
        return len(body)
    return None


def _browse_checks(
    body: Any, expected_total: int, expected_buckets: dict[str, int] | None = None
) -> dict[str, Any]:
    if not isinstance(body, dict):
        return {}
    groups = body.get("groups")
    out: dict[str, Any] = {"total": body.get("total")}
    if isinstance(groups, list):
        out["group_count"] = len(groups)
        out["group_keys"] = [g.get("key") for g in groups if isinstance(g, dict)]
        if expected_buckets is not None and len(groups) == len(TRACK_INDEX_KEYS):
            offset = 0
            buckets_ok = True
            for i, key in enumerate(TRACK_INDEX_KEYS):
                g = groups[i]
                cnt = expected_buckets.get(key, 0)
                if (
                    g.get("key") != key
                    or g.get("count") != cnt
                    or g.get("offset") != (offset if cnt else None)
                ):
                    buckets_ok = False
                    break
                offset += cnt
            out["buckets_match"] = buckets_ok
    out["total_matches"] = body.get("total") == expected_total
    return out


def _mcp_tool_names(body: Any) -> dict[str, Any]:
    if not isinstance(body, dict):
        return {}
    result = body.get("result")
    if isinstance(result, dict) and isinstance(result.get("tools"), list):
        return {"has_tools": len(result["tools"]) > 0}
    return {"has_tools": False}


def _wait_import_job(ctx: Context, job_id: str, timeout: float = 120.0) -> HttpResult:
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = ctx.session.request(
            "GET",
            f"/api/v1/manage/jobs/{job_id}",
            headers=ctx.lib_headers(),
        )
        if last.is_json and isinstance(last.body, dict) and last.body.get("finished_at"):
            return last
        time.sleep(0.2)
    if last is None:
        raise RuntimeError("Import job polling never executed")
    return last


def run_scenario(
    base_url: str,
    password: str,
    expected: dict[str, Any],
    *,
    timeout: float = 15.0,
) -> list[dict[str, Any]]:
    """Run the full parity scenario against one backend container and return step records."""
    ctx = Context(session=Session(base_url, timeout=timeout), password=password, expected=expected)
    records: list[dict[str, Any]] = []

    def step(
        step_id: str,
        owner: str,
        method: str,
        path: str,
        *,
        display_path: str | None = None,
        body: Any = None,
        headers: dict[str, str] | None = None,
        use_lib: bool = False,
        use_cookies: bool = True,
        checks_fn: Callable[[HttpResult], dict[str, Any]] | None = None,
        on_result: Callable[[HttpResult], None] | None = None,
        skip_reason: str | None = None,
        include_fingerprint: bool = True,
    ) -> HttpResult | None:
        if skip_reason:
            records.append(
                {
                    "id": step_id,
                    "owner": owner,
                    "method": method,
                    "path": display_path or path,
                    "status": None,
                    "skipped": skip_reason,
                    "fingerprint": {},
                    "checks": {},
                }
            )
            return None
        req_headers = {}
        if use_lib:
            req_headers.update(ctx.lib_headers())
        if headers:
            req_headers.update(headers)
        res = ctx.session.request(
            method, path, body=body, headers=req_headers, use_cookies=use_cookies
        )
        if on_result:
            on_result(res)
        checks = checks_fn(res) if checks_fn else {}
        fp = (
            extract_fingerprint(normalize_volatile(res.body))
            if (include_fingerprint and res.is_json)
            else {}
        )
        records.append(
            {
                "id": step_id,
                "owner": owner,
                "method": method,
                "path": display_path or path,
                "status": res.status,
                "fingerprint": fp,
                "checks": checks,
            }
        )
        return res

    # 1. Health & Auth
    step(
        "health",
        "rs-1/go-2",
        "GET",
        "/health",
        checks_fn=lambda r: {"ok": r.status == 200},
    )
    step(
        "health_ready",
        "rs-1/go-2",
        "GET",
        "/health/ready",
        checks_fn=lambda r: {"ok": r.status == 200},
    )
    step(
        "auth_login",
        "rs-1/go-2",
        "POST",
        "/api/v1/auth/login",
        body={"username": "admin", "password": password},
        on_result=lambda r: ctx.state.update(
            admin_id=r.body.get("user", {}).get("id")
            if isinstance(r.body, dict) and isinstance(r.body.get("user"), dict)
            else _extract_id(r.body, "id", "user_id"),
            admin_version=r.body.get("user", {}).get("version")
            if isinstance(r.body, dict) and isinstance(r.body.get("user"), dict)
            else (r.body.get("version") if isinstance(r.body, dict) else None),
        ),
        checks_fn=lambda r: {
            "has_user": isinstance(r.body, dict) and ("user" in r.body or "username" in r.body)
        },
    )
    step(
        "auth_status",
        "rs-1/go-2",
        "GET",
        "/api/v1/auth/status",
        on_result=lambda r: ctx.state.update(
            admin_id=(
                r.body.get("user", {}).get("id")
                if isinstance(r.body, dict) and isinstance(r.body.get("user"), dict)
                else ctx.state.get("admin_id")
            ),
            admin_version=(
                r.body.get("user", {}).get("version")
                if isinstance(r.body, dict) and isinstance(r.body.get("user"), dict)
                else ctx.state.get("admin_version")
            ),
            admin_username=(
                r.body.get("user", {}).get("username")
                if isinstance(r.body, dict) and isinstance(r.body.get("user"), dict)
                else "admin"
            ),
        ),
        checks_fn=lambda r: {
            "authenticated": r.body.get("authenticated") if isinstance(r.body, dict) else None,
        },
    )
    admin_ver = ctx.state.get("admin_version") or 1
    admin_user = ctx.state.get("admin_username") or "admin"
    step(
        "auth_profile_update",
        "rs-1/go-2",
        "PUT",
        "/api/v1/auth/profile",
        body={
            "version": admin_ver,
            "username": admin_user,
            "display_name": "Parity Admin",
            "email": "parity@example.test",
        },
        on_result=lambda r: ctx.state.update(
            admin_version=(
                r.body.get("version")
                if isinstance(r.body, dict) and isinstance(r.body.get("version"), int)
                else admin_ver + 1
            )
        ),
        checks_fn=lambda r: {
            "display_name": r.body.get("display_name") if isinstance(r.body, dict) else None
        },
    )
    step(
        "auth_preferences_update",
        "rs-1/go-2",
        "PUT",
        "/api/v1/auth/preferences",
        body={"language": "zh"},
        checks_fn=lambda r: {
            "language": r.body.get("language") if isinstance(r.body, dict) else None
        },
    )

    # 2. Users CRUD
    step(
        "users_list",
        "rs-1/go-2",
        "GET",
        "/api/v1/manage/users",
        checks_fn=lambda r: {"non_empty": bool(_safe_len(r.body))},
    )
    member_pw = f"ParityUser-{secrets.token_hex(6)}"
    step(
        "user_create",
        "rs-1/go-2",
        "POST",
        "/api/v1/manage/users",
        body={
            "username": "parity_member",
            "password": member_pw,
            "profile": "user",
            "library_ids": [],
        },
        on_result=lambda r: ctx.state.update(
            user_id=_extract_id(r.body, "id"),
            user_version=r.body.get("version") if isinstance(r.body, dict) else None,
        ),
        checks_fn=lambda r: {
            "profile": r.body.get("profile") if isinstance(r.body, dict) else None,
            "username": r.body.get("username") if isinstance(r.body, dict) else None,
        },
    )
    uid = ctx.state.get("user_id")
    u_ver = ctx.state.get("user_version") or 1
    step(
        "user_update",
        "rs-1/go-2",
        "PUT",
        f"/api/v1/manage/users/{uid}",
        display_path="/api/v1/manage/users/{user_id}",
        body={"version": u_ver, "profile": "user", "enabled": True},
        skip_reason=None if uid else "user_create did not return id",
        checks_fn=lambda r: {
            "profile": r.body.get("profile") if isinstance(r.body, dict) else None,
            "enabled": r.body.get("enabled") if isinstance(r.body, dict) else None,
        },
    )

    # 3. Libraries, Import & Grants
    step("libraries_list_initial", "rs-3/go-2", "GET", "/api/v1/libraries")
    step(
        "library_create",
        "rs-3/go-2",
        "POST",
        "/api/v1/libraries",
        body={"name": "Parity", "source_roots": ["/music"]},
        on_result=lambda r: ctx.state.update(library_id=_extract_id(r.body, "id")),
        checks_fn=lambda r: {"name": r.body.get("name") if isinstance(r.body, dict) else None},
    )
    lib_id = ctx.state.get("library_id")
    step(
        "library_sources_list",
        "rs-3/go-2",
        "GET",
        "/api/v1/manage/library/sources",
        use_lib=True,
        on_result=lambda r: ctx.state.update(
            source_id=(
                r.body["items"][0]["id"]
                if isinstance(r.body, dict)
                and isinstance(r.body.get("items"), list)
                and r.body["items"]
                else None
            )
        ),
        checks_fn=lambda r: {"count": _safe_len(r.body)},
        skip_reason=None if lib_id else "library_create did not return id",
    )
    sid = ctx.state.get("source_id")
    step(
        "import_job_create",
        "rs-3/go-2",
        "POST",
        "/api/v1/manage/jobs",
        use_lib=True,
        body={"kind": "import", "source_id": sid, "path": "."},
        on_result=lambda r: ctx.state.update(job_id=_extract_id(r.body, "id")),
        skip_reason=None if (lib_id and sid) else "missing library_id or source_id",
    )
    job_id = ctx.state.get("job_id")
    if job_id:
        final_job = _wait_import_job(ctx, job_id, timeout=120.0)
        records.append(
            {
                "id": "import_job_status",
                "owner": "rs-3/go-2",
                "method": "GET",
                "path": "/api/v1/manage/jobs/{job_id}",
                "status": final_job.status,
                "fingerprint": extract_fingerprint(normalize_volatile(final_job.body))
                if final_job.is_json
                else {},
                "checks": {
                    "job_status": final_job.body.get("status")
                    if isinstance(final_job.body, dict)
                    else None
                },
            }
        )
    else:
        step(
            "import_job_status",
            "rs-3/go-2",
            "GET",
            "/api/v1/manage/jobs/{job_id}",
            skip_reason="no import job_id",
        )

    members_path = f"/api/v1/sharing/music/{lib_id}/members"
    step(
        "library_member_put",
        "rs-1/go-2",
        "PUT",
        f"{members_path}/{uid}",
        display_path="/api/v1/sharing/music/{library_id}/members/{user_id}",
        body={"role": "editor"},
        skip_reason=None if (uid and lib_id) else "missing user_id or library_id",
        checks_fn=lambda r: {"ok": isinstance(r.body, dict) and r.body.get("ok") is True},
    )
    step(
        "library_members_get",
        "rs-1/go-2",
        "GET",
        members_path,
        display_path="/api/v1/sharing/music/{library_id}/members",
        skip_reason=None if (uid and lib_id) else "missing user_id or library_id",
        checks_fn=lambda r: {
            "library_granted": isinstance(r.body, dict)
            and any(
                member.get("id") == uid and member.get("role") == "editor"
                for member in r.body.get("members", [])
            )
        },
    )

    # 4. Catalog & Browse Index (all 3 kinds)
    step(
        "tracks_list",
        "rs-3/go-2",
        "GET",
        "/api/v1/tracks?limit=50",
        use_lib=True,
        on_result=lambda r: ctx.state.update(
            track_ids=[
                t["id"] for t in r.body.get("items", []) if isinstance(t, dict) and t.get("id")
            ]
            if isinstance(r.body, dict) and isinstance(r.body.get("items"), list)
            else [],
            track_id=(
                r.body["items"][0]["id"]
                if isinstance(r.body, dict)
                and isinstance(r.body.get("items"), list)
                and r.body["items"]
                else None
            ),
        ),
        checks_fn=lambda r: {
            "total": r.body.get("total") if isinstance(r.body, dict) else None,
            "total_matches": (r.body.get("total") == expected["tracks"])
            if isinstance(r.body, dict)
            else False,
        },
    )
    step(
        "albums_list",
        "rs-3/go-2",
        "GET",
        "/api/v1/albums",
        use_lib=True,
        on_result=lambda r: ctx.state.update(
            album_id=(
                r.body["items"][0]["id"]
                if isinstance(r.body, dict)
                and isinstance(r.body.get("items"), list)
                and r.body["items"]
                else None
            )
        ),
        checks_fn=lambda r: {
            "total": r.body.get("total") if isinstance(r.body, dict) else None,
            "total_matches": (r.body.get("total") == expected["albums"])
            if isinstance(r.body, dict)
            else False,
        },
    )
    aid = ctx.state.get("album_id")
    step(
        "album_tracks_list",
        "rs-3/go-2",
        "GET",
        f"/api/v1/albums/{aid}/tracks",
        display_path="/api/v1/albums/{album_id}/tracks",
        use_lib=True,
        skip_reason=None if aid else "no album_id",
        checks_fn=lambda r: {"has_items": bool(_safe_len(r.body))},
    )
    q_search = urllib.parse.quote(expected["search"])
    step(
        "albums_search_chinese",
        "rs-3/go-2",
        "GET",
        f"/api/v1/albums?q={q_search}",
        display_path="/api/v1/albums?q=<search>",
        use_lib=True,
        checks_fn=lambda r: {
            "total": r.body.get("total") if isinstance(r.body, dict) else None,
            "first_track_count": (
                r.body["items"][0].get("track_count")
                if isinstance(r.body, dict)
                and isinstance(r.body.get("items"), list)
                and r.body["items"]
                else None
            ),
        },
    )
    step(
        "artists_list",
        "rs-3/go-2",
        "GET",
        "/api/v1/artists",
        use_lib=True,
        checks_fn=lambda r: {
            "total": r.body.get("total") if isinstance(r.body, dict) else None,
            "total_matches": (r.body.get("total") == expected["artists"])
            if isinstance(r.body, dict)
            else False,
        },
    )
    step(
        "browse_index_tracks",
        "rs-3/go-2",
        "GET",
        "/api/v1/browse-index?kind=tracks",
        use_lib=True,
        checks_fn=lambda r: _browse_checks(r.body, expected["tracks"], expected.get("buckets")),
    )
    step(
        "browse_index_albums",
        "rs-3/go-2",
        "GET",
        "/api/v1/browse-index?kind=albums",
        use_lib=True,
        checks_fn=lambda r: _browse_checks(r.body, expected["albums"]),
    )
    step(
        "browse_index_artists",
        "rs-3/go-2",
        "GET",
        "/api/v1/browse-index?kind=artists",
        use_lib=True,
        checks_fn=lambda r: _browse_checks(r.body, expected["artists"]),
    )

    # 5. Track detail / lyrics / playback / cover / stream
    tids = ctx.state.get("track_ids") or []
    tid = ctx.state.get("track_id")
    tid2 = tids[1] if len(tids) > 1 else tid
    step(
        "track_detail",
        "rs-3/go-2",
        "GET",
        f"/api/v1/tracks/{tid}",
        display_path="/api/v1/tracks/{track_id}",
        use_lib=True,
        skip_reason=None if tid else "no track_id",
        checks_fn=lambda r: {"id_echoed": isinstance(r.body, dict) and r.body.get("id") == tid},
    )
    step(
        "track_lyrics",
        "rs-3/go-2",
        "GET",
        f"/api/v1/tracks/{tid}/lyrics",
        display_path="/api/v1/tracks/{track_id}/lyrics",
        use_lib=True,
        skip_reason=None if tid else "no track_id",
    )
    step(
        "track_playback",
        "rs-3/go-2",
        "GET",
        f"/api/v1/tracks/{tid}/playback",
        display_path="/api/v1/tracks/{track_id}/playback",
        use_lib=True,
        skip_reason=None if tid else "no track_id",
    )
    step(
        "track_playback_gain",
        "rs-3/go-2",
        "GET",
        f"/api/v1/tracks/{tid}/playback-gain",
        display_path="/api/v1/tracks/{track_id}/playback-gain",
        use_lib=True,
        skip_reason=None if tid else "no track_id",
    )
    step(
        "playback_gain_settings",
        "rs-3/go-2",
        "GET",
        "/api/v1/playback/gain-settings",
        use_lib=True,
    )
    step("playback_state_get", "rs-3/go-2", "GET", "/api/v1/playback/state", use_lib=True)
    step(
        "track_cover",
        "rs-3/go-2",
        "GET",
        f"/api/v1/tracks/{tid}/cover?size=320",
        display_path="/api/v1/tracks/{track_id}/cover?size=320",
        use_lib=True,
        include_fingerprint=False,
        skip_reason=None if tid else "no track_id",
        checks_fn=lambda r: {
            "non_empty": len(r.raw) > 0,
            "cover_source": r.headers.get("x-wildstring-cover-source"),
            "has_etag": bool(r.headers.get("etag")),
        },
    )
    step(
        "track_stream_head",
        "rs-3/go-2",
        "HEAD",
        f"/api/v1/tracks/{tid}/stream",
        display_path="/api/v1/tracks/{track_id}/stream",
        use_lib=True,
        include_fingerprint=False,
        skip_reason=None if tid else "no track_id",
        checks_fn=lambda r: {
            "has_accept_ranges": r.headers.get("accept-ranges") == "bytes",
        },
    )
    step(
        "track_stream_range",
        "rs-3/go-2",
        "GET",
        f"/api/v1/tracks/{tid}/stream",
        display_path="/api/v1/tracks/{track_id}/stream (Range 0-65535)",
        use_lib=True,
        headers={"Range": "bytes=0-65535"},
        include_fingerprint=False,
        skip_reason=None if tid else "no track_id",
        checks_fn=lambda r: {
            "length": len(r.raw),
            "content_range_prefix": (r.headers.get("content-range") or "").startswith(
                "bytes 0-65535/"
            ),
        },
    )

    # 6. Favorites & Listening
    step(
        "favorite_put",
        "rs-3/go-2",
        "PUT",
        f"/api/v1/tracks/{tid}/favorite",
        display_path="/api/v1/tracks/{track_id}/favorite",
        use_lib=True,
        body={"loved": True},
        skip_reason=None if tid else "no track_id",
        checks_fn=lambda r: {"loved": r.body.get("loved") if isinstance(r.body, dict) else None},
    )
    step(
        "favorites_ids",
        "rs-3/go-2",
        "GET",
        "/api/v1/favorites/ids",
        use_lib=True,
        checks_fn=lambda r: {
            "contains_track": bool(
                tid
                and isinstance(r.body, dict)
                and tid in (r.body.get("ids") or r.body.get("track_ids") or [])
            )
        },
    )
    step(
        "listening_post",
        "rs-3/go-2",
        "POST",
        "/api/v1/listening",
        use_lib=True,
        body={
            "session_id": "00000000-0000-4000-8000-000000000099",
            "track_id": tid,
            "listened_ms": 5000,
            "state": "paused",
        },
        skip_reason=None if tid else "no track_id",
    )

    # 7. Playlists CRUD + reorder + Smart Playlists
    step("playlists_list", "rs-3/go-2", "GET", "/api/v1/playlists", use_lib=True)
    step(
        "playlist_create",
        "rs-3/go-2",
        "POST",
        "/api/v1/playlists",
        use_lib=True,
        body={"name": "Parity Manual"},
        on_result=lambda r: ctx.state.update(
            playlist_id=_extract_id(r.body, "id"),
            playlist_version=r.body.get("version") if isinstance(r.body, dict) else None,
        ),
        checks_fn=lambda r: {"kind": r.body.get("kind") if isinstance(r.body, dict) else None},
    )
    pid = ctx.state.get("playlist_id")
    p_ver = ctx.state.get("playlist_version") or 1
    step(
        "playlist_get",
        "rs-3/go-2",
        "GET",
        f"/api/v1/playlists/{pid}",
        display_path="/api/v1/playlists/{playlist_id}",
        use_lib=True,
        skip_reason=None if pid else "no playlist_id",
    )
    step(
        "playlist_update",
        "rs-3/go-2",
        "PUT",
        f"/api/v1/playlists/{pid}",
        display_path="/api/v1/playlists/{playlist_id}",
        use_lib=True,
        body={"name": "Parity Manual Renamed", "kind": "manual", "version": p_ver},
        on_result=lambda r: ctx.state.update(
            playlist_version=r.body.get("version") if isinstance(r.body, dict) else p_ver
        ),
        skip_reason=None if pid else "no playlist_id",
        checks_fn=lambda r: {"name": r.body.get("name") if isinstance(r.body, dict) else None},
    )
    p_ver = ctx.state.get("playlist_version") or p_ver
    step(
        "playlist_tracks_add",
        "rs-3/go-2",
        "POST",
        f"/api/v1/playlists/{pid}/tracks",
        display_path="/api/v1/playlists/{playlist_id}/tracks",
        use_lib=True,
        body={"version": p_ver, "track_ids": [t for t in [tid, tid2] if t]},
        on_result=lambda r: ctx.state.update(
            playlist_version=r.body.get("version") if isinstance(r.body, dict) else p_ver
        ),
        skip_reason=None if (pid and tid) else "missing playlist_id or track_id",
    )
    step(
        "playlist_tracks_list",
        "rs-3/go-2",
        "GET",
        f"/api/v1/playlists/{pid}/tracks",
        display_path="/api/v1/playlists/{playlist_id}/tracks",
        use_lib=True,
        skip_reason=None if pid else "no playlist_id",
        checks_fn=lambda r: {"count": _safe_len(r.body)},
    )
    p_ver = ctx.state.get("playlist_version") or p_ver
    ordered = list(reversed([t for t in [tid, tid2] if t]))
    step(
        "playlist_order_put",
        "rs-3/go-2",
        "PUT",
        f"/api/v1/playlists/{pid}/order",
        display_path="/api/v1/playlists/{playlist_id}/order",
        use_lib=True,
        body={"version": p_ver, "track_ids": ordered},
        on_result=lambda r: ctx.state.update(
            playlist_version=r.body.get("version") if isinstance(r.body, dict) else p_ver
        ),
        skip_reason=None if (pid and tid) else "missing playlist_id or track_id",
    )
    p_ver = ctx.state.get("playlist_version") or p_ver
    step(
        "playlist_delete",
        "rs-3/go-2",
        "DELETE",
        f"/api/v1/playlists/{pid}?version={p_ver}",
        display_path="/api/v1/playlists/{playlist_id}",
        use_lib=True,
        skip_reason=None if pid else "no playlist_id",
    )
    step(
        "smart_playlist_create",
        "rs-3/go-2",
        "POST",
        "/api/v1/playlists",
        use_lib=True,
        body={
            "name": "Parity Smart MP3",
            "kind": "smart",
            "definition": {
                "all": [{"is": {"filetype": "mp3"}}],
                "sort": "title",
                "order": "asc",
                "limit": 50,
            },
        },
        on_result=lambda r: ctx.state.update(
            smart_id=_extract_id(r.body, "id"),
            smart_version=r.body.get("version") if isinstance(r.body, dict) else None,
        ),
        checks_fn=lambda r: {"kind": r.body.get("kind") if isinstance(r.body, dict) else None},
    )
    smart_id = ctx.state.get("smart_id")
    smart_ver = ctx.state.get("smart_version") or 1
    step(
        "smart_playlist_tracks",
        "rs-3/go-2",
        "GET",
        f"/api/v1/playlists/{smart_id}/tracks",
        display_path="/api/v1/playlists/{smart_id}/tracks",
        use_lib=True,
        skip_reason=None if smart_id else "no smart_id",
        checks_fn=lambda r: {"count": _safe_len(r.body)},
    )
    step(
        "smart_playlist_delete",
        "rs-3/go-2",
        "DELETE",
        f"/api/v1/playlists/{smart_id}?version={smart_ver}",
        display_path="/api/v1/playlists/{smart_id}",
        use_lib=True,
        skip_reason=None if smart_id else "no smart_id",
    )

    # 8. Recommendations
    step(
        "recommendations_preferences",
        "rs-3/go-2",
        "GET",
        "/api/v1/recommendations/preferences",
        use_lib=True,
    )
    step(
        "recommendations_daily",
        "rs-3/go-2",
        "GET",
        "/api/v1/recommendations/daily",
        use_lib=True,
    )
    step(
        "recommendations_daily_cached",
        "rs-3/go-2",
        "GET",
        "/api/v1/recommendations/daily/cached",
        use_lib=True,
    )
    step(
        "recommendations_external",
        "rs-3/go-2",
        "GET",
        "/api/v1/recommendations/external",
        use_lib=True,
    )
    step(
        "recommendations_rankings",
        "rs-3/go-2",
        "GET",
        "/api/v1/recommendations/rankings",
        use_lib=True,
    )

    # 9. Manage metadata edit + history + restore + release lock
    step(
        "manage_track_metadata_get",
        "rs-3/go-2",
        "GET",
        f"/api/v1/manage/tracks/{tid}/metadata",
        display_path="/api/v1/manage/tracks/{track_id}/metadata",
        use_lib=True,
        on_result=lambda r: ctx.state.update(
            track_meta_version=r.body.get("version") if isinstance(r.body, dict) else None,
            orig_title=r.body.get("title") if isinstance(r.body, dict) else None,
        ),
        skip_reason=None if tid else "no track_id",
    )
    m_ver = ctx.state.get("track_meta_version") or 1
    step(
        "manage_track_metadata_put",
        "rs-3/go-2",
        "PUT",
        f"/api/v1/manage/tracks/{tid}/metadata",
        display_path="/api/v1/manage/tracks/{track_id}/metadata",
        use_lib=True,
        body={"version": m_ver, "overrides": {"title": "Parity Edited Title"}},
        on_result=lambda r: ctx.state.update(
            track_meta_version=r.body.get("version") if isinstance(r.body, dict) else m_ver
        ),
        skip_reason=None if tid else "no track_id",
    )
    step(
        "manage_track_history_list",
        "rs-3/go-2",
        "GET",
        f"/api/v1/manage/tracks/{tid}/history",
        display_path="/api/v1/manage/tracks/{track_id}/history",
        use_lib=True,
        on_result=lambda r: ctx.state.update(
            history_entry_id=(
                r.body["items"][0]["id"]
                if isinstance(r.body, dict)
                and isinstance(r.body.get("items"), list)
                and r.body["items"]
                else None
            )
        ),
        skip_reason=None if tid else "no track_id",
        checks_fn=lambda r: {"has_entries": bool(_safe_len(r.body))},
    )
    heid = ctx.state.get("history_entry_id")
    step(
        "manage_track_history_detail",
        "rs-3/go-2",
        "GET",
        f"/api/v1/manage/tracks/{tid}/history/{heid}",
        display_path="/api/v1/manage/tracks/{track_id}/history/{entry_id}",
        use_lib=True,
        skip_reason=None if (tid and heid) else "missing track_id or history_entry_id",
    )
    m_ver = ctx.state.get("track_meta_version") or m_ver
    step(
        "manage_track_history_restore",
        "rs-3/go-2",
        "POST",
        f"/api/v1/manage/tracks/{tid}/history/{heid}/restore",
        display_path="/api/v1/manage/tracks/{track_id}/history/{entry_id}/restore",
        use_lib=True,
        body={"target": "before", "version": m_ver},
        skip_reason=None if (tid and heid) else "missing track_id or history_entry_id",
    )
    step(
        "album_release_lock_get",
        "rs-3/go-2",
        "GET",
        f"/api/v1/manage/albums/{aid}/release-lock",
        display_path="/api/v1/manage/albums/{album_id}/release-lock",
        use_lib=True,
        skip_reason=None if aid else "no album_id",
    )
    step(
        "album_release_lock_put",
        "rs-3/go-2",
        "PUT",
        f"/api/v1/manage/albums/{aid}/release-lock",
        display_path="/api/v1/manage/albums/{album_id}/release-lock",
        use_lib=True,
        body={
            "provider": "musicbrainz",
            "release_id": "00000000-0000-4000-8000-000000000123",
            "source_url": "https://musicbrainz.org/release/00000000-0000-4000-8000-000000000123",
            "snapshot": {"title": "Parity Release"},
        },
        on_result=lambda r: ctx.state.update(
            lock_version=r.body.get("version") if isinstance(r.body, dict) else None
        ),
        skip_reason=None if aid else "no album_id",
    )
    step(
        "album_release_lock_delete",
        "rs-3/go-2",
        "DELETE",
        f"/api/v1/manage/albums/{aid}/release-lock",
        display_path="/api/v1/manage/albums/{album_id}/release-lock",
        use_lib=True,
        skip_reason=None if aid else "no album_id",
    )

    # 10. Lyrics alignment create/list
    step(
        "manage_track_lyrics_get",
        "rs-3/go-2",
        "GET",
        f"/api/v1/manage/tracks/{tid}/lyrics",
        display_path="/api/v1/manage/tracks/{track_id}/lyrics",
        use_lib=True,
        on_result=lambda r: ctx.state.update(
            lyrics_version=r.body.get("version") if isinstance(r.body, dict) else None,
            lyrics_file_version=r.body.get("file_version") if isinstance(r.body, dict) else None,
            lyrics_source_digest=r.body.get("source_digest") if isinstance(r.body, dict) else None,
        ),
        skip_reason=None if tid else "no track_id",
    )
    step(
        "lyrics_alignments_list",
        "rs-3/go-2",
        "GET",
        f"/api/v1/manage/tracks/{tid}/lyrics/alignments",
        display_path="/api/v1/manage/tracks/{track_id}/lyrics/alignments",
        use_lib=True,
        skip_reason=None if tid else "no track_id",
    )
    l_ver = ctx.state.get("lyrics_version")
    l_fver = ctx.state.get("lyrics_file_version")
    l_sdig = ctx.state.get("lyrics_source_digest")
    step(
        "lyrics_alignment_create",
        "rs-3/go-2",
        "POST",
        f"/api/v1/manage/tracks/{tid}/lyrics/alignments",
        display_path="/api/v1/manage/tracks/{track_id}/lyrics/alignments",
        use_lib=True,
        body={
            "version": l_ver,
            "file_version": l_fver,
            "source_digest": l_sdig,
            "text": "hello world\nsecond line",
            "mode": "align",
        },
        skip_reason=None
        if (tid and l_ver is not None and l_fver and l_sdig)
        else "missing lyrics version/digests",
    )

    # 11. Transcoding settings
    step(
        "transcoding_settings_get",
        "rs-3/go-2",
        "GET",
        "/api/v1/manage/transcoding",
        use_lib=True,
    )

    # 12. Podcasts
    step("podcasts_list", "rs-5/go-2", "GET", "/api/v1/podcasts")
    step(
        "podcasts_catalog_settings",
        "rs-5/go-2",
        "GET",
        "/api/v1/podcasts/catalog-settings",
    )
    step(
        "podcasts_playback_settings",
        "rs-5/go-2",
        "GET",
        "/api/v1/podcasts/playback-settings",
    )
    step(
        "podcasts_search_settings",
        "rs-5/go-2",
        "GET",
        "/api/v1/podcasts/search-settings",
    )
    step(
        "podcasts_resources_settings",
        "rs-5/go-2",
        "GET",
        "/api/v1/podcasts/resources/settings",
    )
    step("podcasts_queue", "rs-5/go-2", "GET", "/api/v1/podcasts/queue")
    step(
        "podcasts_queue_preferences",
        "rs-5/go-2",
        "GET",
        "/api/v1/podcasts/queue/preferences",
    )
    step("podcasts_favorites", "rs-5/go-2", "GET", "/api/v1/podcasts/favorites")
    step("podcasts_favorites_ids", "rs-5/go-2", "GET", "/api/v1/podcasts/favorites/ids")

    # 13. Compute workers (with & without track_id) & transcription workers
    step("compute_workers_no_track", "rs-5/go-2", "GET", "/api/v1/compute/workers")
    step(
        "compute_workers_with_track",
        "rs-5/go-2",
        "GET",
        f"/api/v1/compute/workers?track_id={tid}",
        display_path="/api/v1/compute/workers?track_id={track_id}",
        use_lib=True,
        skip_reason=None if tid else "no track_id",
    )
    step("compute_batches_list", "rs-5/go-2", "GET", "/api/v1/compute/batches")
    step(
        "transcription_workers_list",
        "rs-5/go-2",
        "GET",
        "/api/v1/podcasts/transcription-workers",
    )
    step(
        "transcription_worker_create",
        "rs-5/go-2",
        "POST",
        "/api/v1/podcasts/transcription-workers",
        body={"name": "Parity Worker"},
        on_result=lambda r: ctx.state.update(
            worker_id=(
                r.body.get("worker", {}).get("id")
                if isinstance(r.body, dict) and isinstance(r.body.get("worker"), dict)
                else _extract_id(r.body, "id", "worker_id")
            )
        ),
    )
    wid = ctx.state.get("worker_id")
    step(
        "transcription_worker_delete",
        "rs-5/go-2",
        "DELETE",
        f"/api/v1/podcasts/transcription-workers/{wid}",
        display_path="/api/v1/podcasts/transcription-workers/{worker_id}",
        skip_reason=None if wid else "no worker_id",
    )

    # 14. Books & Notes
    step("book_libraries_list", "rs-6/go-2", "GET", "/api/v1/book-libraries")
    step(
        "book_library_create",
        "rs-6/go-2",
        "POST",
        "/api/v1/book-libraries",
        body={"name": "Parity Books", "source_roots": []},
        on_result=lambda r: ctx.state.update(book_library_id=_extract_id(r.body, "id")),
        checks_fn=lambda r: {"name": r.body.get("name") if isinstance(r.body, dict) else None},
    )
    step("books_list", "rs-6/go-2", "GET", "/api/v1/books")
    step("books_note_settings", "rs-6/go-2", "GET", "/api/v1/books/note-settings")
    step("books_notes_search", "rs-6/go-2", "GET", "/api/v1/books/notes/search?q=test")

    # 15. Agent
    step("agent_connections_list", "rs-2/go-2", "GET", "/api/v1/agent/connections")
    step("agent_conversations_list", "rs-2/go-2", "GET", "/api/v1/agent/conversations")
    step(
        "agent_conversation_create",
        "rs-2/go-2",
        "POST",
        "/api/v1/agent/conversations",
        body={"title": "Parity Chat"},
        on_result=lambda r: ctx.state.update(conv_id=_extract_id(r.body, "id")),
    )
    conv_id = ctx.state.get("conv_id")
    step(
        "agent_conversation_get",
        "rs-2/go-2",
        "GET",
        f"/api/v1/agent/conversations/{conv_id}",
        display_path="/api/v1/agent/conversations/{id}",
        skip_reason=None if conv_id else "no conv_id",
    )
    step(
        "agent_conversation_delete",
        "rs-2/go-2",
        "DELETE",
        f"/api/v1/agent/conversations/{conv_id}",
        display_path="/api/v1/agent/conversations/{id}",
        skip_reason=None if conv_id else "no conv_id",
    )
    step("agent_drafts_list", "rs-2/go-2", "GET", "/api/v1/agent/drafts")
    step("agent_memories_list", "rs-2/go-2", "GET", "/api/v1/agent/memories")
    step(
        "agent_memory_create",
        "rs-2/go-2",
        "POST",
        "/api/v1/agent/memories",
        body={"content": "Parity memory note"},
        on_result=lambda r: ctx.state.update(mem_id=_extract_id(r.body, "id")),
    )
    mem_id = ctx.state.get("mem_id")
    step(
        "agent_memory_delete",
        "rs-2/go-2",
        "DELETE",
        f"/api/v1/agent/memories/{mem_id}",
        display_path="/api/v1/agent/memories/{id}",
        skip_reason=None if mem_id else "no mem_id",
    )
    step("agent_notifications_list", "rs-2/go-2", "GET", "/api/v1/agent/notifications")
    step(
        "agent_application_policy",
        "rs-2/go-2",
        "GET",
        "/api/v1/agent/application-policy",
    )

    # 16. Personal Token + MCP + OAuth discovery
    step(
        "agent_credential_create",
        "rs-2/go-2",
        "POST",
        "/api/v1/agent/credentials",
        body={
            "name": "Parity MCP",
            "scopes": ["library:read", "personal:read"],
            "expires_in_days": 7,
        },
        on_result=lambda r: ctx.state.update(
            cred_id=(
                r.body.get("credential", {}).get("id")
                if isinstance(r.body, dict) and isinstance(r.body.get("credential"), dict)
                else _extract_id(r.body, "id")
            ),
            cred_token=(r.body.get("token") if isinstance(r.body, dict) else None),
        ),
    )
    cred_id = ctx.state.get("cred_id")
    cred_token = ctx.state.get("cred_token")
    mcp_headers = (
        {
            "Authorization": f"Bearer {cred_token}",
            "Accept": "application/json, text/event-stream",
        }
        if cred_token
        else {}
    )
    step(
        "mcp_initialize",
        "rs-2/go-2",
        "POST",
        "/mcp",
        use_cookies=False,
        headers=mcp_headers,
        body={
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": "parity-harness", "version": "1.0"},
            },
        },
        on_result=lambda r: ctx.state.update(mcp_session_id=r.headers.get("mcp-session-id")),
        skip_reason=None if cred_token else "no personal MCP token",
        checks_fn=lambda r: {
            "has_protocol": bool(
                isinstance(r.body, dict)
                and isinstance(r.body.get("result"), dict)
                and r.body["result"].get("protocolVersion")
            )
        },
    )
    mcp_tools_headers = dict(mcp_headers)
    if ctx.state.get("mcp_session_id"):
        mcp_tools_headers["Mcp-Session-Id"] = ctx.state["mcp_session_id"]
    step(
        "mcp_tools_list",
        "rs-2/go-2",
        "POST",
        "/mcp",
        use_cookies=False,
        headers=mcp_tools_headers,
        body={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
        skip_reason=None if cred_token else "no personal MCP token",
        checks_fn=lambda r: _mcp_tool_names(r.body),
    )
    step(
        "agent_credential_revoke",
        "rs-2/go-2",
        "DELETE",
        f"/api/v1/agent/credentials/{cred_id}",
        display_path="/api/v1/agent/credentials/{id}",
        skip_reason=None if cred_id else "no cred_id",
    )
    step(
        "oauth_as_discovery",
        "rs-2/go-2",
        "GET",
        "/.well-known/oauth-authorization-server",
        use_cookies=False,
    )
    step(
        "oauth_pr_discovery",
        "rs-2/go-2",
        "GET",
        "/.well-known/oauth-protected-resource",
        use_cookies=False,
    )
    step(
        "oauth_pr_mcp_discovery",
        "rs-2/go-2",
        "GET",
        "/.well-known/oauth-protected-resource/mcp",
        use_cookies=False,
    )
    step("oauth_clients_list", "rs-2/go-2", "GET", "/api/v1/oauth/clients")
    step("oauth_grants_list", "rs-2/go-2", "GET", "/api/v1/oauth/grants")

    # 17. Cast
    step("cast_devices_list", "rs-1/go-2", "GET", "/api/v1/cast/devices")
    step("cast_nodes_list", "rs-1/go-2", "GET", "/api/v1/cast/nodes")

    # 18. Providers, Lyric Scan, Source Plugins
    step("providers_settings_get", "rs-4/go-2", "GET", "/api/v1/manage/providers")
    step("providers_sources_list", "rs-4/go-2", "GET", "/api/v1/manage/providers/sources")
    step(
        "lyric_scan_settings_get",
        "rs-4/go-2",
        "GET",
        "/api/v1/manage/lyric-scan-settings",
    )
    step("lyric_scans_list", "rs-4/go-2", "GET", "/api/v1/manage/lyric-scans")
    step("source_plugins_list", "rs-4/go-2", "GET", "/api/v1/manage/source-plugins")

    # 19. Diagnostics, Server Settings, Site Access
    step("diagnostics_status", "rs-1/go-2", "GET", "/api/v1/manage/diagnostics/status")
    step("server_settings_get", "rs-1/go-2", "GET", "/api/v1/manage/server")
    step("site_access_get", "rs-1/go-2", "GET", "/api/v1/manage/access")

    return records
