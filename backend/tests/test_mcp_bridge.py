"""Exercise the real official SDK over stdio, including structured failures."""

import asyncio
import json
import os
import sys
import threading
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
from mcp import Client
from mcp.client.stdio import StdioServerParameters

from wildstring.database import SCHEMA_VERSION
from wildstring.mcp_bridge import Bridge, BridgeError, server_icons

TOKEN = "ws_" + "fixture" * 6


@contextmanager
def tool_server():
    calls = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            assert self.headers["Authorization"] == "Bearer " + TOKEN
            raw = json.dumps(
                {
                    "tools": [
                        {
                            "name": "search_tracks",
                            "description": "Search real library IDs",
                            "inputSchema": {
                                "type": "object",
                                "properties": {"q": {"type": "string"}},
                            },
                            "readOnlyHint": True,
                        }
                    ]
                }
            ).encode()
            self.send_response(200)
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self):
            assert self.headers["Authorization"] == "Bearer " + TOKEN
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            calls.append(body)
            self.send_response(403 if body.get("q") == "forbidden" else 200)
            self.end_headers()
            self.wfile.write(
                json.dumps(
                    {"detail": "credential_revoked"}
                    if body.get("q") == "forbidden"
                    else {
                        "result": {"items": [{"id": "real-track-id", "title": "合成歌曲"}]},
                        "trace_id": "a" * 32,
                    }
                ).encode()
            )

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield "http://127.0.0.1:" + str(server.server_port), calls
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_official_stdio_discovery_call_resource_prompt_and_revocation():
    with tool_server() as (url, calls):

        async def exercise():
            params = StdioServerParameters(
                command=sys.executable,
                args=["-m", "wildstring.mcp_bridge"],
                env=os.environ
                | {
                    "WILDSTRING_MCP_URL": url,
                    "WILDSTRING_MCP_TOKEN": TOKEN,
                    "NO_PROXY": "127.0.0.1",
                },
            )
            async with Client(params) as client:
                tools = await client.list_tools()
                assert (
                    tools.tools[0].name == "search_tracks"
                    and tools.tools[0].annotations.read_only_hint
                )
                result = await client.call_tool("search_tracks", {"q": "合成"})
                assert (
                    not result.is_error
                    and result.structured_content["result"]["items"][0]["id"] == "real-track-id"
                )
                denied = await client.call_tool("search_tracks", {"q": "forbidden"})
                assert denied.is_error and "credential_revoked" in denied.content[0].text
                arbitrary = await client.call_tool("delete_files", {})
                assert arbitrary.is_error
                usage = await client.read_resource("wildstring://usage")
                assert "manual mode requires" in usage.contents[0].text
                assert "automatic mode applies only" in usage.contents[0].text
                assert "excluding batch lyrics" in usage.contents[0].text
                assert "JSON-encoded" in usage.contents[0].text
                assert "Tools cannot change" in usage.contents[0].text
                prompts = await client.list_prompts()
                assert prompts.prompts[0].name == "inspect-library"
                prompt = await client.get_prompt("inspect-library")
                assert "get_application_policy" in prompt.messages[0].content.text
                assert "submit_inspection(scope='library')" in prompt.messages[0].content.text
                assert "excluding batch lyrics" in prompt.messages[0].content.text

        asyncio.run(exercise())
        assert len(calls) == 2 and all("token" not in body for body in calls)


@contextmanager
def backend_bridge(api, token):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def route(self):
            raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
            # No Cookie from the owning TestClient: the MCP token alone must
            # carry authority, and must never acquire a site approval session.
            response = api.request(
                self.command,
                self.path,
                content=raw or None,
                headers={
                    "Authorization": self.headers.get("Authorization", ""),
                    "Content-Type": "application/json",
                },
            )
            self.send_response(response.status_code)
            if "x-wildstring-input-issues" in response.headers:
                self.send_header(
                    "X-Wildstring-Input-Issues",
                    response.headers["x-wildstring-input-issues"],
                )
            self.end_headers()
            self.wfile.write(response.content)

        do_GET = route
        do_POST = route

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    try:
        params = StdioServerParameters(
            command=sys.executable,
            args=["-m", "wildstring.mcp_bridge"],
            env=os.environ
            | {
                "WILDSTRING_MCP_URL": f"http://127.0.0.1:{server.server_port}",
                "WILDSTRING_MCP_TOKEN": token,
                "NO_PROXY": "127.0.0.1",
            },
        )
        yield params
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_stdio_real_backend_draft_approval_apply_diagnostics_and_revoke(
    settings, authenticated_client
):
    from test_personal_library import HEADERS, music

    from wildstring.library.scanner import scan_library

    music(settings, "MCP合成.flac", ["合成艺人"], [], album="合成专辑")
    scan_library(settings)
    with authenticated_client(settings) as api:
        created = api.post(
            "/api/v1/agent/credentials",
            headers=HEADERS,
            json={
                "name": "MCP fixture",
                "scopes": [
                    "library:read",
                    "drafts:write",
                    "drafts:apply",
                    "tasks:write",
                    "notifications:read",
                    "diagnostics:read",
                ],
            },
        )
        assert created.status_code == 200
        credential = created.json()
        track = api.get("/api/v1/tracks").json()["items"][0]
        assert api.put(
            f"/api/v1/manage/tracks/{track['id']}/metadata",
            headers=HEADERS,
            json={
                "version": 1,
                "overrides": {"tags": ["伤感"], "label": "北窗唱片", "lyricists": ["合成词作者"]},
            },
        ).is_success

        async def exercise(params):
            async with Client(params) as client:
                tools = await client.list_tools()
                assert {"search_tracks", "create_draft", "apply_draft", "get_system_status"} <= {
                    item.name for item in tools.tools
                }
                search = await client.call_tool(
                    "search_tracks", {"tag": "伤感", "label": "北窗唱片", "role": "lyricist"}
                )
                identity = search.structured_content["result"]["items"][0]["id"]
                bad_filter = await client.call_tool("search_tracks", {"tag": "x" * 129})
                assert bad_filter.is_error
                assert bad_filter.structured_content["issues"][0]["field"] == "tag"
                draft = await client.call_tool(
                    "create_draft",
                    {
                        "kind": "playlist",
                        "title": "MCP草案",
                        "payload": {"name": "MCP歌单", "track_ids": [identity]},
                    },
                )
                data = draft.structured_content["result"]
                args = {
                    "draft_id": data["id"],
                    "version": data["version"],
                    "idempotency_key": "fixture-key",
                }
                denied = await client.call_tool("apply_draft", args)
                assert denied.is_error and "draft_approval_required" in denied.content[0].text
                # Only the human-facing Cookie route can grant concrete approval.
                approved = api.post(
                    "/api/v1/agent/drafts/" + data["id"] + "/approve",
                    headers=HEADERS,
                    json={"version": data["version"]},
                )
                assert approved.status_code == 200
                applied = await client.call_tool("apply_draft", args)
                assert not applied.is_error, applied.content
                again = await client.call_tool("apply_draft", args)
                assert (
                    again.structured_content["result"]["result"]
                    == applied.structured_content["result"]["result"]
                )
                notices = await client.call_tool("list_notifications", {})
                notice_result = notices.structured_content["result"]
                by_type = {
                    item["event_type"]: item
                    for item in notice_result["items"]
                    if item["draft_id"] == data["id"]
                }
                assert set(by_type) == {"draft.pending", "draft.applied"}
                assert by_type["draft.pending"]["read_at"] is not None
                assert by_type["draft.pending"]["draft_status"] == "applied"
                assert by_type["draft.applied"]["read_at"] is None
                assert by_type["draft.applied"]["draft_status"] == "applied"
                assert notice_result["unread_count"] == 1
                status = await client.call_tool("get_system_status", {})
                assert status.structured_content["result"]["schema_version"] == SCHEMA_VERSION
                invalid = await client.call_tool("list_tasks", {"limit": 999})
                assert invalid.is_error
                assert invalid.structured_content["error"] == "agent_invalid_input"
                assert invalid.structured_content["issues"][0]["field"] == "limit"
                rest_invalid = api.post(
                    "/api/v1/agent/tools/list_tasks",
                    headers={"Authorization": "Bearer " + credential["token"]},
                    json={"limit": 999},
                )
                assert rest_invalid.status_code == 422
                assert rest_invalid.json() == {"detail": "agent_invalid_input"}
                deletion_response = api.delete(
                    "/api/v1/agent/credentials/" + credential["id"], headers=HEADERS
                )
                assert deletion_response.status_code == 200
                revoked = await client.call_tool("search_tracks", {})
                assert revoked.is_error and "agent_credential_invalid" in revoked.content[0].text

        with backend_bridge(api, credential["token"]) as params:
            asyncio.run(exercise(params))


@pytest.mark.parametrize(
    "url",
    [
        "file:///etc/passwd",
        "https://user:password@example.com",
        "https://example.com?token=secret",
        "http://192.168.1.2",
        "https://example.com/#secret",
    ],
)
def test_bridge_rejects_unsafe_connection_without_echoing(url):
    with pytest.raises(BridgeError, match="^invalid_mcp_connection$"):
        Bridge(url, TOKEN)


def test_bridge_server_advertises_inline_icons():
    icons = server_icons()
    assert [(icon.mime_type, icon.sizes) for icon in icons] == [
        ("image/png", ["64x64"]),
        ("image/svg+xml", ["any"]),
    ]
    server = Bridge("https://music.example.com", TOKEN).server()
    init_options = server.create_initialization_options()
    assert init_options.icons == icons


@pytest.mark.parametrize("transport", ["stdio", "http"])
def test_music_lyrics_quality_and_album_metadata_draft_transports(
    settings, authenticated_client, transport
):
    from test_mcp_http import credential, rpc
    from test_multiple_libraries import listener
    from test_personal_library import HEADERS, music

    from wildstring.library.scanner import scan_library

    for n in (1, 2):
        music(settings, f"disc/{n}.flac", ["Singer"], ["Band"], number=n)
    (settings.library_dir / "disc/1.lrc").write_text(
        "\n".join(f"[00:{i:02d}.00]line-{i}" for i in range(30))
    )
    scan_library(settings)
    with authenticated_client(settings) as api:
        track_id = next(
            t["id"]
            for t in api.get("/api/v1/tracks").json()["items"]
            if t["title"] == "disc/1.flac"
        )
        album = api.get("/api/v1/albums").json()["items"][0]
        aid = album["id"]
        source = settings.library_dir.parent / "other-source"
        source.mkdir()
        other = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Other", "source_roots": [str(source)]},
        ).json()["id"]
        owner_token = credential(api, ["library:read", "drafts:write", "drafts:apply"])["token"]
        manifest = settings.library_dir / "disc/.wildstring/manifest.json"

        async def exercise(client=None, *, restricted=False):
            async def call(name, args, error=None):
                if client:
                    response = await client.call_tool(name, args)
                    failed = response.is_error
                    data = response.structured_content
                    text = response.content[0].text
                else:
                    response = rpc(
                        api, token, "tools/call", {"name": name, "arguments": args}
                    ).json()["result"]
                    failed = response.get("isError", False)
                    data = response.get("structuredContent")
                    text = response["content"][0]["text"]
                if error:
                    assert failed and error in text, text
                    return data
                assert not failed, text
                return data["result"]

            if restricted:
                await call("get_lyrics_quality", {"track_id": track_id}, "track_not_found")
                await call("get_album_tracks", {"album_id": aid}, "track_not_found")
                await call(
                    "create_draft",
                    {
                        "kind": "album_metadata",
                        "title": "Hidden",
                        "payload": {
                            "album_id": aid,
                            "metadata_version": 0,
                            "description": "private",
                        },
                    },
                    "track_not_found",
                )
                return
            tools = (
                [t.model_dump(by_alias=True) for t in (await client.list_tools()).tools]
                if client
                else rpc(api, token, "tools/list").json()["result"]["tools"]
            )
            lyrics = next(t for t in tools if t["name"] == "get_lyrics_quality")
            assert lyrics["inputSchema"]["required"] == ["track_id"]
            assert lyrics["annotations"]["readOnlyHint"] is True
            bad = await call("get_lyrics_quality", {"track_id": ""}, "agent_invalid_input")
            assert bad["issues"]
            info = await call("get_lyrics_quality", {"track_id": track_id})
            assert info["truncated"] and info["omitted_middle_lines"] == 20
            assert [line["text"] for line in info["lines"]] == [
                f"line-{n}" for n in (*range(5), *range(25, 30))
            ]
            assert info["quality"]["timed_coverage"] == 1
            assert info["quality"]["timeline_monotonic"] is True
            schema = next(t for t in tools if t["name"] == "create_draft")["inputSchema"]
            branch = next(
                v["properties"]["payload"]
                for v in schema["oneOf"]
                if v["properties"]["kind"]["const"] == "album_metadata"
            )
            assert (
                set(branch["properties"])
                == set(branch["required"])
                == {"album_id", "metadata_version", "description"}
            )
            assert "revert_values" not in json.dumps(schema)
            page = await call("get_album_tracks", {"album_id": aid, "limit": 1})
            assert len(page["items"]) == 1 and page["total"] == 2
            assert {"label", "genres", "tags", "description", "metadata_version"} <= page[
                "album"
            ].keys()
            assert page["album"]["metadata_version"] == 0
            payload = {"album_id": aid, "metadata_version": 0, "description": "简介" * 4000}
            args = {
                "kind": "album_metadata",
                "title": "新简介",
                "payload": payload,
                "idempotency_key": "album-case-01",
            }
            await call(
                "get_album_tracks", {"library_id": other, "album_id": aid}, "track_not_found"
            )
            await call("create_draft", args | {"library_id": other}, "track_not_found")
            for change in (
                {"description": "x" * 8001},
                {"revert_values": {}},
                {"metadata_version": -1},
            ):
                bad = await call(
                    "create_draft", args | {"payload": payload | change}, "agent_invalid_input"
                )
                assert bad["issues"]
            compact = await call("create_draft", args)
            assert "before" not in compact and "payload" not in compact
            assert len(json.dumps(compact).encode()) < 1200
            full = await call("create_draft", args | {"summary": False})
            assert full["id"] == compact["id"]
            ref = {"draft_id": full["id"]}
            review = await call("get_draft", ref)
            assert review["payload"] == payload
            assert (
                review["before"]
                == full["before"]
                == {
                    "album_id": aid,
                    "album_title": "共同专辑",
                    "artists": ["Band"],
                    "description": "",
                    "metadata_version": 0,
                }
            )
            assert "revert_values" not in review
            url = "/api/v1/agent/drafts/" + full["id"] + "/approve"
            version = {"version": full["version"]}
            assert (
                api.post(
                    url, headers=HEADERS, json=version | {"preview_digest": "0" * 64}
                ).status_code
                == 409
            )
            assert api.post(
                url, headers=HEADERS, json=version | {"preview_digest": full["preview_digest"]}
            ).is_success
            apply = ref | version | {"idempotency_key": "album-apply"}
            await call("apply_draft", apply | {"library_id": other}, "library_not_found")
            stale = await call("create_draft", args | {"idempotency_key": "album-stale"})
            assert api.post(
                "/api/v1/agent/drafts/" + stale["id"] + "/approve",
                headers=HEADERS,
                json={"version": stale["version"], "preview_digest": stale["preview_digest"]},
            ).is_success
            applied = await call("apply_draft", apply)
            await call(
                "apply_draft",
                {
                    "draft_id": stale["id"],
                    "version": stale["version"],
                    "idempotency_key": "stale-apply",
                },
                "album_metadata_version_conflict",
            )
            assert applied["status"] == "applied" and applied["mcp_revertible"]
            assert (
                json.loads(manifest.read_text())["album_metadata"][aid]["description"]
                == payload["description"]
            )
            assert (await call("get_album_tracks", {"album_id": aid}))["album"][
                "description"
            ] == payload["description"]
            await call(
                "create_draft",
                args | {"idempotency_key": "album-case-02"},
                "album_metadata_version_conflict",
            )
            undo = ref | {"version": applied["version"]}
            await call("revert_draft", undo | {"library_id": other}, "library_not_found")
            reverted = await call("revert_draft", undo)
            assert reverted["status"] == "reverted"
            assert json.loads(manifest.read_text())["album_metadata"][aid]["description"] == ""
            final = await call("get_album_tracks", {"album_id": aid})
            assert final["album"]["metadata_version"] == 2 and final["album"]["description"] == ""
            assert all(t["metadata_version"] == 1 for t in final["items"])

        async def stdio(params, restricted):
            async with Client(params) as client:
                await exercise(client, restricted=restricted)

        guest, _ = listener(api, [other])
        try:
            guest_token = credential(guest, ["library:read", "drafts:write"])["token"]
        finally:
            guest.close()
        for token, restricted in ((guest_token, True), (owner_token, False)):
            if transport == "stdio":
                with backend_bridge(api, token) as params:
                    asyncio.run(stdio(params, restricted))
            else:
                asyncio.run(exercise(restricted=restricted))


def test_stdio_bridge_decodes_json_strings_and_guides_lazy_corruption(
    settings, authenticated_client
):
    from test_personal_library import HEADERS, music

    from wildstring.library.scanner import scan_library
    from wildstring.mcp_bridge import (
        MAX_MCP_JSON_STRING_BYTES,
        decode_mcp_arguments,
    )

    schema = {
        "type": "object",
        "properties": {
            "title": {"type": "string"},
            "payload": {"type": "object"},
            "evidence": {"type": "array"},
        },
    }
    assert decode_mcp_arguments(
        schema, {"title": '{"keep": true}', "payload": '{"a": 1}', "evidence": "[]"}
    ) == {"title": '{"keep": true}', "payload": {"a": 1}, "evidence": []}

    for bad in ("{not-json", "[1, 2]", "{" + " " * (MAX_MCP_JSON_STRING_BYTES + 1) + "}"):
        with pytest.raises(BridgeError) as exc:
            decode_mcp_arguments(schema, {"payload": bad})
        assert str(exc.value) == "agent_invalid_input"
        assert exc.value.issues and exc.value.issues[0]["field"] == "payload"

    music(settings, "Stdio-Lazy.flac", ["合成艺人"], [], album="合成专辑")
    scan_library(settings)
    with authenticated_client(settings) as api:
        created = api.post(
            "/api/v1/agent/credentials",
            headers=HEADERS,
            json={"name": "Stdio lazy test", "scopes": ["library:read", "drafts:write"]},
        )
        assert created.status_code == 200
        token = created.json()["token"]
        track = api.get("/api/v1/tracks").json()["items"][0]

        async def exercise(params):
            async with Client(params) as client:
                literal_title = '{"keep": "literal"}'
                ok = await client.call_tool(
                    "create_draft",
                    {
                        "kind": "metadata",
                        "title": literal_title,
                        "payload": json.dumps(
                            {
                                "track_id": track["id"],
                                "metadata_version": 1,
                                "overrides": {"tags": ["stdio-json"]},
                            }
                        ),
                        "evidence": json.dumps([{"source": "local", "summary": "verified"}]),
                        "summary": False,
                    },
                )
                assert not ok.is_error, ok.content
                draft = ok.structured_content["result"]
                assert draft["title"] == literal_title
                assert draft["payload"]["overrides"]["tags"] == ["stdio-json"]

                bad = await client.call_tool(
                    "create_draft",
                    {
                        "kind": "metadata",
                        "title": "Corrupted",
                        "payload": True,
                        "evidence": [True],
                    },
                )
                assert bad.is_error
                assert bad.structured_content["error"] == "agent_invalid_input"
                assert any(
                    "JSON-encoded" in issue["message"] for issue in bad.structured_content["issues"]
                )

        with backend_bridge(api, token) as params:
            asyncio.run(exercise(params))
