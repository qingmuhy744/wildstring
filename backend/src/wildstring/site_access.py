"""Optional, persistent request Host allowlist, independent of forwarded headers."""

import ipaddress
import json
import re
import sqlite3
from urllib.parse import urlsplit

import anyio
from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator
from starlette.responses import JSONResponse

from wildstring.server_settings import SERVER_ROW, connection_policy_applies


def normalize_host(value: str) -> str:
    if not value or value != value.strip() or any(char in value for char in "/\\@?#%"):
        raise ValueError("Use a hostname or IP without URL, port or path")
    try:
        return ipaddress.ip_address(value).compressed
    except ValueError:
        pass
    try:
        host = value.rstrip(".").encode("idna").decode("ascii").lower()
    except UnicodeError:
        raise ValueError("Invalid hostname") from None
    if len(host) > 253 or any(
        not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label)
        for label in host.split(".")
    ):
        raise ValueError("Invalid hostname")
    return host


class AccessUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    enabled: bool
    hosts: list[str] = Field(max_length=50)
    version: int = Field(ge=1)

    @field_validator("hosts")
    @classmethod
    def valid_hosts(cls, values):
        return list(dict.fromkeys(normalize_host(value) for value in values))

    @model_validator(mode="after")
    def nonempty(self):
        if self.enabled and not self.hosts:
            raise ValueError("An enabled allowlist must contain a host")
        return self


ACCESS_ROW = "SELECT * FROM site_access WHERE id=1"


class SiteAccess:
    def __init__(self, database):
        self.database = database

    def read(self):
        return self.read_middleware()[0]

    def read_middleware(self, include_policy=False):
        server_row = None
        with self.database.connect(scoped=False) as connection:
            row = connection.setting(ACCESS_ROW)
            if include_policy:
                try:
                    server_row = connection.setting(SERVER_ROW)
                except sqlite3.Error as error:
                    # Host enforcement still takes precedence over a policy read error.
                    server_row = error
        return {
            "enabled": bool(row["enabled"]),
            "hosts": json.loads(row["hosts"]),
            "version": row["version"],
        }, server_row

    def router(self, auth):
        router = APIRouter(
            prefix="/api/v1/manage/access", dependencies=[Depends(auth.require_owner)]
        )

        @router.get("")
        def read():
            return self.read()

        @router.put("", dependencies=[Depends(auth.require_client)])
        def update(body: AccessUpdate):
            with self.database.connect(write=True) as connection:
                result = connection.execute(
                    "UPDATE site_access SET enabled=?,hosts=?,version=version+1 WHERE id=1 AND version=?",
                    (body.enabled, json.dumps(body.hosts), body.version),
                )
                if result.rowcount != 1:
                    raise HTTPException(409, "settings_version_conflict")
            return self.read()

        return router


class HostAllowlist:
    def __init__(self, app, access):
        self.app, self.access = app, access

    async def __call__(self, scope, receive, send):
        # Health probes expose no account/library data and remain available after a lockout.
        if scope["type"] != "http" or scope["path"] in {"/health", "/health/ready"}:
            await self.app(scope, receive, send)
            return
        path = scope["path"]
        is_mcp = path == "/mcp" or path.startswith("/mcp/")
        is_no_store = is_mcp or path == "/oauth" or path.startswith("/oauth/")
        private_headers = {"Cache-Control": "no-store"} if is_no_store else None

        try:
            with_policy = connection_policy_applies(path)
            settings, server_row = await anyio.to_thread.run_sync(
                self.access.read_middleware, with_policy
            )
        except (sqlite3.Error, OSError):
            await JSONResponse(
                {"detail": "access_settings_unavailable"}, status_code=503, headers=private_headers
            )(scope, receive, send)
            return
        if settings["enabled"]:
            values = [value for name, value in scope["headers"] if name.lower() == b"host"]
            allowed = False
            if len(values) == 1:
                try:
                    authority = values[0].decode("ascii")
                    if (
                        any(char.isspace() for char in authority)
                        or any(char in authority for char in "/\\@?#%")
                        or authority.endswith(":")
                        or (
                            authority.startswith("[")
                            and not re.fullmatch(r"\[[0-9a-fA-F:.]+\](?::\d+)?", authority)
                        )
                        or (
                            not authority.startswith("[")
                            and ("[" in authority or "]" in authority or authority.count(":") > 1)
                        )
                    ):
                        raise ValueError("Invalid Host")
                    parsed = urlsplit("//" + authority)
                    if (
                        parsed.username is not None
                        or parsed.password is not None
                        or parsed.path
                        or parsed.query
                        or parsed.fragment
                    ):
                        raise ValueError("Invalid Host")
                    if parsed.port is not None and not 1 <= parsed.port <= 65535:
                        raise ValueError("Invalid port")
                    allowed = normalize_host(parsed.hostname or "") in settings["hosts"]
                except (ValueError, UnicodeError):
                    allowed = False
            if not allowed:
                await JSONResponse(
                    {"detail": "host_not_allowed"}, status_code=400, headers=private_headers
                )(scope, receive, send)
                return

        async def private_send(message):
            if message["type"] == "http.response.start" and (
                is_no_store or path.startswith("/api/v1/")
            ):
                raw_headers = list(message.get("headers", []))
                cache_control = b"no-store" if is_no_store else b"private, no-store"
                if not is_no_store and any(
                    key.lower() == b"cache-control"
                    and value.strip().lower() == b"private, no-cache"
                    for key, value in raw_headers
                ):
                    cache_control = b"private, no-cache"
                message = dict(message)
                message["headers"] = [
                    (key, value) for key, value in raw_headers if key.lower() != b"cache-control"
                ] + [(b"cache-control", cache_control)]
            await send(message)

        if with_policy:
            scope["server_settings_row"] = server_row
        await self.app(scope, receive, private_send)
