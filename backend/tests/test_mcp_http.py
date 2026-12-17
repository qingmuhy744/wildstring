"""Real SDK HTTP transport inside the app, scoped and isolated per request."""

import base64
import struct
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest
from test_personal_library import HEADERS, music

from wildstring import mcp_bridge
from wildstring.library.scanner import scan_library


def credential(api, scopes):
    response = api.post(
        "/api/v1/agent/credentials",
        headers=HEADERS,
        json={"name": "HTTP MCP test", "scopes": scopes},
    )
    assert response.status_code == 200
    return response.json()


def rpc(api, token, method, arguments=None):
    return api.post(
        "/mcp",
        headers={
            "Authorization": "Bearer " + token,
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": "2025-11-25",
        },
        json={"jsonrpc": "2.0", "id": 1, "method": method, "params": arguments or {}},
    )


def test_native_http_initialization_discovery_draft_gate_and_revocation(
    settings, authenticated_client
):
    music(settings, "HTTP-MCP.flac", ["合成艺人"], [], album="合成专辑")
    scan_library(settings)
    with authenticated_client(settings) as api:
        saved = credential(api, ["library:read", "drafts:write", "drafts:apply"])
        token = saved["token"]
        initialized = rpc(
            api,
            token,
            "initialize",
            {
                "protocolVersion": "2025-11-25",
                "capabilities": {},
                "clientInfo": {"name": "test-client", "version": "1"},
            },
        )
        assert initialized.status_code == 200, initialized.text
        assert initialized.json()["result"]["protocolVersion"] == "2025-11-25"
        icons = initialized.json()["result"]["serverInfo"]["icons"]
        assert len(icons) == 2
        assert icons[0]["mimeType"] == "image/png"
        assert icons[0]["sizes"] == ["64x64"]
        assert icons[0]["src"].startswith("data:image/png;base64,")
        assert base64.b64decode(icons[0]["src"].split(",", 1)[1]).startswith(b"\x89PNG\r\n\x1a\n")
        assert icons[1]["mimeType"] == "image/svg+xml"
        assert icons[1]["sizes"] == ["any"]
        assert icons[1]["src"].startswith("data:image/svg+xml;base64,")
        assert base64.b64decode(icons[1]["src"].split(",", 1)[1]).lstrip().startswith(b"<svg")
        catalog = rpc(api, token, "tools/list").json()["result"]["tools"]
        names = {item["name"] for item in catalog}
        assert {"search_tracks", "create_draft", "apply_draft"} <= names
        assert "get_system_status" not in names
        result = rpc(api, token, "tools/call", {"name": "search_tracks", "arguments": {}})
        assert result.status_code == 200, result.text
        track = result.json()["result"]["structuredContent"]["result"]["items"][0]
        draft = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "playlist",
                    "title": "HTTP MCP preview",
                    "payload": {"name": "HTTP MCP playlist", "track_ids": [track["id"]]},
                },
            },
        ).json()["result"]["structuredContent"]["result"]
        denied = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "apply_draft",
                "arguments": {
                    "draft_id": draft["id"],
                    "version": draft["version"],
                    "idempotency_key": "http-mcp-fixture",
                },
            },
        ).json()["result"]
        assert denied["isError"] and "draft_approval_required" in denied["content"][0]["text"]
        revoked = api.delete("/api/v1/agent/credentials/" + saved["id"], headers=HEADERS)
        assert revoked.status_code == 200
        assert rpc(api, token, "tools/list").status_code == 401


@pytest.mark.parametrize(
    ("revoked", "error"),
    [(True, "agent_authorization_revoked"), (False, "agent_scope_required")],
)
def test_native_http_rechecks_credential_after_request_authentication(
    settings, authenticated_client, monkeypatch, revoked, error
):
    with authenticated_client(settings) as api:
        saved = credential(api, ["library:read", "drafts:write"])
        service = api.app.state.agent_platform
        authenticate = service.actor

        def change_credential_after_authentication(request):
            actor = authenticate(request)
            assert actor.credential_id == saved["id"]
            assert "drafts:write" in actor.scopes
            with service.database.connect(write=True) as db:
                if revoked:
                    db.execute(
                        "UPDATE agent_credentials SET revoked_at=created_at WHERE id=?",
                        (saved["id"],),
                    )
                else:
                    db.execute(
                        "UPDATE agent_credentials SET scopes=? WHERE id=?",
                        ('["library:read"]', saved["id"]),
                    )
            return actor

        monkeypatch.setattr(service, "actor", change_credential_after_authentication)
        response = rpc(
            api,
            saved["token"],
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "playlist",
                    "title": "MCP authorization changed",
                    "payload": {"name": "Unauthorized draft", "track_ids": []},
                },
            },
        )
        assert response.status_code == 200, response.text
        result = response.json()["result"]
        assert result["isError"]
        assert result["content"][0]["text"] == error
        with service.database.connect() as db:
            assert db.execute("SELECT count(*) FROM agent_drafts").fetchone()[0] == 0


def test_get_playlist_rechecks_revocation_before_initializing_favorites(
    settings, authenticated_client, monkeypatch
):
    with authenticated_client(settings) as api:
        saved = credential(api, ["personal:read"])
        service = api.app.state.agent_platform
        authenticate = service.actor

        def revoke_after_authentication(request):
            actor = authenticate(request)
            with service.database.connect(write=True) as db:
                db.execute(
                    "DELETE FROM playlists WHERE user_id=? AND kind='favorites'", (actor.user_id,)
                )
                db.execute(
                    "UPDATE agent_credentials SET revoked_at=created_at WHERE id=?",
                    (saved["id"],),
                )
            return actor

        monkeypatch.setattr(service, "actor", revoke_after_authentication)
        response = rpc(
            api,
            saved["token"],
            "tools/call",
            {"name": "get_playlist", "arguments": {"playlist_id": "missing"}},
        )
        assert response.status_code == 200, response.text
        result = response.json()["result"]
        assert result["isError"]
        assert result["content"][0]["text"] == "agent_authorization_revoked"
        with service.database.connect() as db:
            assert (
                db.execute("SELECT count(*) FROM playlists WHERE kind='favorites'").fetchone()[0]
                == 0
            )


def test_native_http_credentials_origins_limits_and_parallel_scope_isolation(
    settings, authenticated_client
):
    with authenticated_client(settings) as api:
        first = credential(api, ["library:read"])["token"]
        second = credential(api, ["notifications:read"])["token"]
        assert (
            api.post("/mcp", json={"jsonrpc": "2.0", "method": "tools/list", "id": 1}).status_code
            == 401
        )
        assert (
            api.post(
                "/mcp",
                headers={"Authorization": "Bearer " + first, "Origin": "https://evil.example"},
                json={},
            ).status_code
            == 403
        )
        assert (
            api.post(
                "/mcp",
                headers={
                    "Authorization": "Bearer " + first,
                    "Origin": "http://testserver:80",
                    "Accept": "application/json, text/event-stream",
                    "MCP-Protocol-Version": "2025-11-25",
                },
                json={"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            ).status_code
            == 200
        )
        oversized = api.post(
            "/mcp",
            headers={
                "Authorization": "Bearer " + first,
                "Content-Type": "application/json",
                "Accept": "application/json, text/event-stream",
            },
            content=" " * (128 * 1024 + 1),
        )
        assert oversized.status_code == 413

        def catalog(token):
            result = rpc(api, token, "tools/list")
            assert result.status_code == 200, result.text
            return {t["name"] for t in result.json()["result"]["tools"]}

        tokens = [first, second] * 4
        with ThreadPoolExecutor(max_workers=4) as pool:
            catalogs = list(pool.map(catalog, tokens))
        for token, names in zip(tokens, catalogs, strict=True):
            assert ("search_tracks" in names) == (token == first)
            assert ("list_notifications" in names) == (token == second)


def test_official_sdk_http_client_over_real_socket(settings, authenticated_client):
    import asyncio
    import threading
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    import httpx2
    from mcp.client.session import ClientSession
    from mcp.client.streamable_http import streamable_http_client

    with authenticated_client(settings) as api:
        saved = credential(api, ["library:read", "library:manage", "personal:read"])

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def route(self):
                raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                response = api.request(
                    self.command,
                    self.path,
                    content=raw or None,
                    headers={
                        key: value
                        for key, value in self.headers.items()
                        if key.lower()
                        in {
                            "authorization",
                            "content-type",
                            "accept",
                            "mcp-protocol-version",
                            "mcp-session-id",
                        }
                    },
                )
                self.send_response(response.status_code)
                self.send_header(
                    "Content-Type", response.headers.get("Content-Type", "application/json")
                )
                self.send_header("Content-Length", str(len(response.content)))
                self.end_headers()
                self.wfile.write(response.content)

            do_POST = route
            do_GET = route
            do_DELETE = route

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        async def exercise():
            async with httpx2.AsyncClient(
                headers={"Authorization": "Bearer " + saved["token"]}, trust_env=False
            ) as http:
                async with streamable_http_client(
                    f"http://127.0.0.1:{server.server_port}/mcp", http_client=http
                ) as (read, write):
                    async with ClientSession(read, write, read_timeout_seconds=10) as session:
                        initialized = await session.initialize()
                        assert initialized.server_info.name == "WildString"
                        assert initialized.server_info.icons is not None
                        assert [
                            (icon.mime_type, icon.sizes) for icon in initialized.server_info.icons
                        ] == [
                            ("image/png", ["64x64"]),
                            ("image/svg+xml", ["any"]),
                        ]
                        catalog = await session.list_tools()
                        names = {t.name for t in catalog.tools}
                        assert {
                            "get_gain_settings",
                            "get_import_settings",
                            "get_lyrics_quality",
                        } <= names
                        result = await session.call_tool("get_import_settings", {})
                        assert not result.is_error
                        assert result.structured_content["result"]["download_policy"][
                            "wait_for_album"
                        ]
                        invalid = await session.call_tool("list_intake_items", {"limit": 101})
                        assert invalid.is_error and "agent_invalid_input" in invalid.content[0].text

        try:
            asyncio.run(exercise())
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)


def test_mcp_icon_assets_match_web_favicons():
    repo_root = Path(__file__).resolve().parents[2]
    public_dir = repo_root / "frontend" / "web" / "public"
    if not public_dir.is_dir():
        pytest.skip("Web public assets are unavailable outside the source checkout")
    package_dir = Path(mcp_bridge.__file__).resolve().parent
    assert (package_dir / "mcp_icon.svg").read_bytes() == (public_dir / "favicon.svg").read_bytes()
    ico = (public_dir / "favicon.ico").read_bytes()
    count = struct.unpack_from("<H", ico, 4)[0]
    png_64 = None
    for index in range(count):
        w, h, _, _, _, _, size, offset = struct.unpack_from("<BBBBHHII", ico, 6 + index * 16)
        if (w or 256) == 64 and (h or 256) == 64:
            png_64 = ico[offset : offset + size]
            break
    assert png_64 is not None
    assert (package_dir / "mcp_icon_64.png").read_bytes() == png_64


def test_native_http_high_concurrency_burst_and_scope_isolation(settings, authenticated_client):
    music(settings, "Burst-1.flac", ["并发艺人"], ["并发艺人"], album="并发专辑", number=1)
    music(settings, "Burst-2.flac", ["并发艺人"], ["并发艺人"], album="并发专辑", number=2)
    scan_library(settings)
    with authenticated_client(settings) as api:
        admin_token = credential(
            api,
            [
                "library:read",
                "personal:read",
                "drafts:write",
                "tasks:write",
                "diagnostics:read",
                "notifications:read",
            ],
        )["token"]
        restricted_token = credential(api, ["notifications:read"])["token"]

        work = [
            (
                admin_token,
                "initialize",
                {
                    "protocolVersion": "2025-11-25",
                    "capabilities": {},
                    "clientInfo": {"name": "burst-client", "version": "1"},
                },
            ),
            (admin_token, "tools/list", {}),
            (admin_token, "tools/call", {"name": "get_system_status", "arguments": {}}),
            (admin_token, "tools/call", {"name": "get_library_summary", "arguments": {}}),
            (admin_token, "tools/call", {"name": "search_tracks", "arguments": {"q": "Burst"}}),
            (admin_token, "tools/call", {"name": "search_albums", "arguments": {"q": "并发"}}),
            (admin_token, "tools/call", {"name": "list_drafts", "arguments": {"summary": True}}),
            (admin_token, "tools/call", {"name": "list_tasks", "arguments": {"summary": True}}),
            (admin_token, "tools/call", {"name": "list_music_libraries", "arguments": {}}),
            (restricted_token, "tools/list", {}),
            (restricted_token, "tools/call", {"name": "list_notifications", "arguments": {}}),
            (restricted_token, "tools/call", {"name": "search_tracks", "arguments": {}}),
        ]

        def send_one(item):
            token, method, params = item
            response = rpc(api, token, method, params)
            return token, method, params, response.status_code, response.json()

        with ThreadPoolExecutor(max_workers=12) as pool:
            outcomes = list(pool.map(send_one, work))

        for token, method, params, status_code, body in outcomes:
            assert status_code == 200, (method, params, body)
            if method == "tools/list":
                names = {t["name"] for t in body["result"]["tools"]}
                assert ("search_tracks" in names) == (token == admin_token)
                assert "list_notifications" in names
            elif method == "tools/call":
                call_result = body["result"]
                if token == restricted_token and params["name"] == "search_tracks":
                    assert call_result["isError"] is True
                    assert "unknown_or_forbidden_tool" in call_result["content"][0]["text"]
                else:
                    assert not call_result.get("isError"), (params, call_result)
                    assert "result" in call_result["structuredContent"]


def test_native_http_hot_path_caches_schemas_and_avoids_duplicate_actor_queries(
    settings, authenticated_client, monkeypatch
):
    from fastapi import HTTPException

    from wildstring import agent_common

    music(settings, "HotPath.flac", ["热路径艺人"], ["热路径艺人"], album="热路径专辑", number=1)
    scan_library(settings)
    agent_common._cached_tool_definitions.cache_clear()
    agent_common._tool_definitions_by_name.cache_clear()

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        saved = credential(
            api,
            ["library:read", "drafts:write", "drafts:apply", "diagnostics:read"],
        )
        token = saved["token"]
        assert (
            api.post("/mcp", json={"jsonrpc": "2.0", "method": "tools/list", "id": 1}).status_code
            == 401
        )

        assert rpc(api, token, "tools/list").status_code == 200
        assert rpc(api, token, "tools/list").status_code == 200
        assert (
            rpc(
                api, token, "tools/call", {"name": "get_system_status", "arguments": {}}
            ).status_code
            == 200
        )
        assert agent_common._cached_tool_definitions.cache_info().misses == 1
        assert agent_common._tool_definitions_by_name.cache_info().misses == 1

        orig_actor = service.actor
        orig_refresh = service.refresh_actor
        counts = {"actor": 0, "refresh": 0}

        def wrapped_actor(*args, **kwargs):
            counts["actor"] += 1
            return orig_actor(*args, **kwargs)

        def wrapped_refresh(*args, **kwargs):
            counts["refresh"] += 1
            return orig_refresh(*args, **kwargs)

        monkeypatch.setattr(service, "actor", wrapped_actor)
        monkeypatch.setattr(service, "refresh_actor", wrapped_refresh)

        res = rpc(api, token, "tools/call", {"name": "list_drafts", "arguments": {"summary": True}})
        assert res.status_code == 200 and not res.json()["result"].get("isError")
        assert counts == {"actor": 1, "refresh": 0}

        # Mutating tools refresh at execution, and apply_draft rechecks in its domain path.
        track = rpc(api, token, "tools/call", {"name": "search_tracks", "arguments": {}}).json()[
            "result"
        ]["structuredContent"]["result"]["items"][0]
        assert counts == {"actor": 2, "refresh": 0}
        draft = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "playlist",
                    "title": "HotPath Draft",
                    "payload": {"name": "HotPath Mix", "track_ids": [track["id"]]},
                },
            },
        ).json()["result"]["structuredContent"]["result"]
        assert counts["actor"] == 3 and counts["refresh"] >= 1
        assert (
            api.post(
                f"/api/v1/agent/drafts/{draft['id']}/approve",
                headers=HEADERS,
                json={"version": draft["version"]},
            ).status_code
            == 200
        )
        counts["actor"] = 0
        counts["refresh"] = 0
        applied = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "apply_draft",
                "arguments": {
                    "draft_id": draft["id"],
                    "version": draft["version"],
                    "idempotency_key": "hotpath-apply-1",
                },
            },
        )
        assert applied.status_code == 200 and not applied.json()["result"].get("isError")
        assert counts == {"actor": 1, "refresh": 2}

        # Direct refresh_actor coverage: valid, narrowed credential scope, session actor, revoked, disabled user.
        session_actor = service.current_actor("admin")
        assert service.refresh_actor(session_actor).user_id == "admin"

        cred_actor = agent_common.Actor(
            "admin",
            1,
            frozenset({"library:read", "diagnostics:read"}),
            saved["id"],
            profile="owner",
        )
        with service.database.connect(write=True) as db:
            db.execute(
                "UPDATE agent_credentials SET scopes=? WHERE id=?",
                ('["library:read"]', saved["id"]),
            )
        narrowed = service.refresh_actor(cred_actor)
        assert narrowed.scopes == frozenset({"library:read"})

        with service.database.connect(write=True) as db:
            db.execute(
                "UPDATE agent_credentials SET revoked_at=? WHERE id=?",
                ("2026-01-01T00:00:00Z", saved["id"]),
            )
        with pytest.raises(HTTPException) as revoked_err:
            service.refresh_actor(cred_actor)
        assert revoked_err.value.status_code == 403
        assert revoked_err.value.detail == "agent_authorization_revoked"

        active2 = credential(api, ["library:read"])
        actor2 = agent_common.Actor(
            "admin", 1, frozenset({"library:read"}), active2["id"], profile="owner"
        )
        with service.database.connect(write=True) as db:
            db.execute("UPDATE users SET enabled=0 WHERE id='admin'")
        try:
            with pytest.raises(HTTPException) as disabled_err:
                service.refresh_actor(actor2)
            assert disabled_err.value.status_code == 403
        finally:
            with service.database.connect(write=True) as db:
                db.execute("UPDATE users SET enabled=1 WHERE id='admin'")


def test_owner_tool_catalog_budget(settings, authenticated_client):
    import json

    from wildstring.agent_models import SCOPES

    with authenticated_client(settings) as api:
        token = credential(api, list(SCOPES))["token"]
        catalog = rpc(api, token, "tools/list").json()["result"]
        tools = catalog["tools"]
        schema = next(tool for tool in tools if tool["name"] == "create_draft")["inputSchema"]

        def size(value):
            return len(json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode())

        assert len(tools) == 68
        assert size(catalog) < 62_398 + 1024
        assert size(schema) < 15_580 + 1024


def test_native_http_decodes_json_string_structured_arguments_and_guides_lazy_errors(
    settings, authenticated_client
):
    import json

    music(settings, "Lazy-HTTP-MCP.flac", ["合成艺人"], [], album="合成专辑")
    scan_library(settings)
    with authenticated_client(settings) as api:
        saved = credential(
            api,
            ["library:read", "library:manage", "personal:write", "drafts:write", "drafts:apply"],
        )
        token = saved["token"]
        catalog = rpc(api, token, "tools/list").json()["result"]["tools"]
        draft_schema = next(item for item in catalog if item["name"] == "create_draft")[
            "inputSchema"
        ]
        assert draft_schema["properties"]["payload"]["type"] == "object"
        assert draft_schema["properties"]["evidence"]["type"] == "array"

        tracks_res = rpc(api, token, "tools/call", {"name": "search_tracks", "arguments": {}})
        assert tracks_res.status_code == 200
        track = tracks_res.json()["result"]["structuredContent"]["result"]["items"][0]

        inspect_res = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "inspect_library",
                "arguments": {"track_ids": json.dumps([track["id"]])},
            },
        )
        assert inspect_res.status_code == 200
        inspect_body = inspect_res.json()["result"]
        assert not inspect_body.get("isError")
        assert len(inspect_body["structuredContent"]["result"]["items"]) == 1

        lock_res = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "set_album_release_lock",
                "arguments": {
                    "album_id": track["album_id"],
                    "provider": "musicbrainz",
                    "release_id": "rel-1",
                    "snapshot": json.dumps({"release_title": "Edition A"}),
                },
            },
        )
        assert lock_res.status_code == 200
        lock_body = lock_res.json()["result"]
        assert not lock_body.get("isError")
        assert lock_body["structuredContent"]["result"]["snapshot"] == {
            "release_title": "Edition A"
        }

        gain_res = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "adjust_gain",
                "arguments": {
                    "track_id": track["id"],
                    "adjustment": json.dumps({"scope": "track", "gain_db": -1.5, "version": 0}),
                },
            },
        )
        assert gain_res.status_code == 200
        gain_body = gain_res.json()["result"]
        assert not gain_body.get("isError")
        assert gain_body["structuredContent"]["result"]["track"]["gain_db"] == -1.5

        literal_title = '{"literal": true}'
        draft_res = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "metadata",
                    "title": literal_title,
                    "payload": json.dumps(
                        {
                            "track_id": track["id"],
                            "metadata_version": 1,
                            "overrides": {"tags": ["lazy-json"]},
                        }
                    ),
                    "evidence": json.dumps([{"source": "archive", "summary": "verified"}]),
                    "summary": False,
                },
            },
        )
        assert draft_res.status_code == 200
        draft_body = draft_res.json()["result"]
        assert not draft_body.get("isError"), draft_body
        created = draft_body["structuredContent"]["result"]
        assert created["title"] == literal_title
        assert created["payload"]["overrides"]["tags"] == ["lazy-json"]
        assert created["evidence"] == [{"source": "archive", "summary": "verified", "url": None}]

        corrupted = rpc(
            api,
            token,
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "metadata",
                    "title": "Corrupted lazy call",
                    "payload": True,
                    "evidence": [True],
                },
            },
        )
        assert corrupted.status_code == 200
        corrupted_body = corrupted.json()["result"]
        assert corrupted_body["isError"]
        assert corrupted_body["structuredContent"]["error"] == "agent_invalid_input"
        assert any(
            "JSON-encoded" in issue["message"]
            for issue in corrupted_body["structuredContent"]["issues"]
        )

        for bad_payload in ("{broken", "[1, 2]"):
            malformed = rpc(
                api,
                token,
                "tools/call",
                {
                    "name": "create_draft",
                    "arguments": {
                        "kind": "metadata",
                        "title": "Malformed json string",
                        "payload": bad_payload,
                    },
                },
            )
            assert malformed.status_code == 200
            malformed_body = malformed.json()["result"]
            assert malformed_body["isError"]
            assert malformed_body["structuredContent"]["error"] == "agent_invalid_input"
            assert malformed_body["structuredContent"]["issues"][0]["field"] == "payload"
            assert malformed_body["structuredContent"]["issues"][0]["type"] == "object_type"

        rest_rejected = api.post(
            "/api/v1/agent/drafts",
            headers=HEADERS,
            json={
                "kind": "metadata",
                "title": "REST stays strict",
                "payload": json.dumps({"track_id": track["id"], "metadata_version": 1}),
            },
        )
        assert rest_rejected.status_code == 422
        assert rest_rejected.json()["detail"][0]["type"] == "dict_type"
