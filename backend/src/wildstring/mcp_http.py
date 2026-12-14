"""Official-SDK Streamable HTTP, with per-request WildString credentials."""

import re
from contextlib import asynccontextmanager
from urllib.parse import urlsplit
from uuid import uuid4

import anyio
from fastapi import HTTPException
from mcp.server.streamable_http_manager import StreamableHTTPSessionManager
from starlette.requests import Request
from starlette.responses import JSONResponse

from wildstring.agent_common import tool_definition
from wildstring.mcp_bridge import (
    BridgeError,
    BridgeProtocol,
    augment_lazy_wrapper_error,
    decode_mcp_arguments,
)
from wildstring.mcp_oauth import _normalized_authority, protected_resource_metadata_url


class LocalBridge(BridgeProtocol):
    """Reuse the stdio contract, keeping request identity out of shared state."""

    def __init__(self, platform):
        self.platform = platform

    def _resolve_actor(self, context):
        if context is None or context.request is None:
            raise BridgeError("agent_credential_invalid")
        cached = getattr(context.request.state, "mcp_actor", None)
        actor = cached if cached is not None else self.platform.actor(context.request)
        if not actor.credential_id:
            raise BridgeError("agent_credential_required")
        return actor, cached is not None

    @staticmethod
    def _bridge_error(error: HTTPException) -> BridgeError:
        detail = error.detail
        conflicts = None
        if isinstance(detail, dict):
            maybe_conflicts = detail.get("conflicts")
            if isinstance(maybe_conflicts, list):
                conflicts = maybe_conflicts
            code = detail.get("code")
        else:
            code = detail
        issues = getattr(error, "issues", None)
        return BridgeError(
            code
            if isinstance(code, str) and re.fullmatch(r"[a-z0-9_]{1,100}", code)
            else "agent_tool_failed",
            issues=issues if isinstance(issues, list) else None,
            conflicts=conflicts,
        )

    def call_tool_sync(self, name, arguments, context=None):
        schema = {}
        raw_args = {} if arguments is None else arguments
        try:
            actor, authenticated = self._resolve_actor(context)
            if not re.fullmatch(r"[a-z_]{1,80}", name) or not self.platform.tool_allowed(
                actor, name
            ):
                raise BridgeError("unknown_or_forbidden_tool")
            schema = (tool_definition(name) or {}).get("input_schema", {})
            decoded = decode_mcp_arguments(schema, raw_args)
            result = self.platform.execute_tool(
                actor, name, decoded, request_authenticated=authenticated
            )
            trace = getattr(context.request.state, "trace_id", None) or uuid4().hex
            self.platform.log("agent.tool.executed", actor, trace_id=trace, tool=name)
            return {"result": result, "trace_id": trace}
        except HTTPException as error:
            raise augment_lazy_wrapper_error(self._bridge_error(error), schema, raw_args) from None

    def request(self, path, payload=None, context=None):
        if path.startswith("/tools/"):
            return self.call_tool_sync(path.removeprefix("/tools/"), payload, context)
        if path != "/tools":
            raise BridgeError("unknown_or_forbidden_tool")
        try:
            actor, _ = self._resolve_actor(context)
            return {"tools": self.platform.tool_catalog(actor)}
        except HTTPException as error:
            raise self._bridge_error(error) from None


class HTTPMCP:
    def __init__(self, platform):
        self.platform = platform
        self.manager = None

    @asynccontextmanager
    async def run(self):
        manager = StreamableHTTPSessionManager(
            LocalBridge(self.platform).server(),
            stateless=True,
            json_response=True,
            max_request_body_size=128 * 1024,
        )
        async with manager.run():
            self.manager = manager
            try:
                yield
            finally:
                self.manager = None

    async def __call__(self, scope, receive, send):
        request = Request(scope, receive)
        # HostAllowlist validates Host using the same live deployment settings
        # as every other route. Browser origins must additionally match it.
        origin = request.headers.get("origin")
        try:
            if origin:
                parsed = urlsplit(origin)
                if (
                    parsed.scheme not in {"http", "https"}
                    or _normalized_authority(parsed.scheme, parsed.netloc)
                    != _normalized_authority(parsed.scheme, request.headers.get("host", ""))
                    or parsed.username
                    or parsed.password
                    or parsed.query
                    or parsed.fragment
                    or parsed.path not in {"", "/"}
                ):
                    raise HTTPException(403, "mcp_origin_forbidden")
            if not request.headers.get("authorization", "").startswith("Bearer ws_"):
                raise HTTPException(401, "agent_credential_required")
            request.state.mcp_actor = await anyio.to_thread.run_sync(self.platform.actor, request)
            if self.manager is None:
                raise HTTPException(503, "mcp_unavailable")
        except (HTTPException, ValueError) as error:
            status = error.status_code if isinstance(error, HTTPException) else 403
            detail = error.detail if isinstance(error, HTTPException) else "mcp_origin_forbidden"
            response = JSONResponse(
                {"detail": detail},
                status_code=status,
                headers={
                    "WWW-Authenticate": (
                        f'Bearer resource_metadata="{protected_resource_metadata_url(request)}"'
                    )
                }
                if status == 401
                else None,
            )
            await response(scope, receive, send)
            return
        await self.manager.handle_request(scope, receive, send)
