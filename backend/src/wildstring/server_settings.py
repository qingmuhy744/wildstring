"""Persistent server identity and explicit, per-field environment overrides."""

import sqlite3
import uuid
from typing import Literal

import anyio
from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator
from starlette.responses import JSONResponse
from starlette.websockets import WebSocket


def migrate(connection):
    connection.execute(
        "CREATE TABLE IF NOT EXISTS server_settings ("
        "id INTEGER PRIMARY KEY CHECK(id=1), instance_id TEXT NOT NULL, "
        "name TEXT, connection_policy TEXT)"
    )
    connection.execute(
        "INSERT OR IGNORE INTO server_settings(id,instance_id) VALUES(1,?)", (str(uuid.uuid4()),)
    )
    columns = {row[1] for row in connection.execute("PRAGMA table_info(sessions)")}
    if "transport" not in columns:
        connection.execute("ALTER TABLE sessions ADD COLUMN transport TEXT NOT NULL DEFAULT ''")
    connection.execute("PRAGMA user_version = 48")
    # initialize() enables WAL immediately afterward, outside a transaction.
    connection.commit()


class ServerUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    name: str | None = Field(default=None, min_length=1, max_length=80)
    connection_policy: Literal["mixed", "https_only"] | None = None

    @field_validator("name", mode="before")
    @classmethod
    def trim_name(cls, value):
        return value.strip() if isinstance(value, str) else value


SERVER_ROW = "SELECT * FROM server_settings WHERE id=1"


class ServerSettings:
    def __init__(self, database, settings):
        self.database, self.settings = database, settings

    def read(self, *, connection: sqlite3.Connection | None = None):
        if connection is not None:
            row = connection.execute(SERVER_ROW).fetchone()
        else:
            with self.database.connect(scoped=False) as db:
                row = db.setting(SERVER_ROW)
        return self.values(row)

    def values(self, row):
        values = {"instance_id": row["instance_id"], "sources": {}}
        for key, default in (("name", "撒野"), ("connection_policy", "legacy")):
            environment = getattr(self.settings, "server_name" if key == "name" else key)
            if row[key] is not None:
                values[key], values["sources"][key] = row[key], "database"
            elif environment is not None:
                if key == "connection_policy":
                    values[key], values["sources"][key] = environment, "environment"
                else:
                    try:
                        effective = ServerUpdate.model_validate({key: environment})
                        values[key], values["sources"][key] = (
                            getattr(effective, key),
                            "environment",
                        )
                    except ValidationError:
                        values[key], values["sources"][key] = default, "default"
            else:
                values[key], values["sources"][key] = default, "default"
        return values

    def public(self):
        return {key: value for key, value in self.read().items() if key != "sources"}

    def router(self, auth):
        router = APIRouter()

        @router.get("/api/v1/server")
        def public():
            return self.public()

        @router.get("/api/v1/manage/server", dependencies=[Depends(auth.require_owner)])
        def read():
            return self.read()

        @router.patch(
            "/api/v1/manage/server",
            dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
        )
        def update(body: ServerUpdate):
            changes = body.model_dump(exclude_unset=True)
            revoked_sessions = False
            # Validate inheritance before clearing a working DB override.
            for key, value in changes.items():
                if value is None and key == "name":
                    fallback = self.settings.server_name
                    if fallback is not None:
                        try:
                            ServerUpdate.model_validate({key: fallback})
                        except ValidationError:
                            raise HTTPException(422, "environment_setting_invalid") from None
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                previous = connection.execute(
                    "SELECT connection_policy FROM server_settings WHERE id=1"
                ).fetchone()[0]
                if "connection_policy" in changes and previous != changes["connection_policy"]:
                    # Revoking HTTP/legacy sessions is permanent, including after reverting
                    # to mixed. HTTPS sessions stay usable with the new policy.
                    revoked_sessions = bool(
                        connection.execute("DELETE FROM sessions WHERE transport!='https'").rowcount
                    )
                for key, value in changes.items():
                    statement = (
                        "UPDATE server_settings SET name=? WHERE id=1"
                        if key == "name"
                        else "UPDATE server_settings SET connection_policy=? WHERE id=1"
                    )
                    connection.execute(statement, (value,))
            if revoked_sessions:
                auth.sessions_changed()
            return self.read()

        return router


def connection_policy_applies(path):
    return (
        path.startswith("/api/v1/")
        or path == "/api/cast/ws"
        or path.rstrip("/") == "/mcp"
        or path == "/oauth"
        or path.startswith("/oauth/")
    )


async def reject_connection(scope, receive, send, detail, status_code, headers=None):
    if scope["type"] == "websocket":
        await WebSocket(scope, receive, send).close(code=1008)
    else:
        await JSONResponse({"detail": detail}, status_code=status_code, headers=headers)(
            scope, receive, send
        )


class ConnectionSecurity:
    """Enforce transport policy before API or Cast authentication."""

    def __init__(self, app, server_settings):
        self.app, self.server_settings = app, server_settings

    async def __call__(self, scope, receive, send):
        if scope["type"] not in {"http", "websocket"} or not connection_policy_applies(
            scope["path"]
        ):
            await self.app(scope, receive, send)
            return
        try:
            if "server_settings_row" in scope:
                row = scope.pop("server_settings_row")
                if isinstance(row, sqlite3.Error):
                    raise row
                settings = self.server_settings.values(row)
            else:
                settings = await anyio.to_thread.run_sync(self.server_settings.read)
        except (sqlite3.Error, OSError):
            await reject_connection(scope, receive, send, "server_settings_unavailable", 503)
            return
        scope.setdefault("state", {})["connection_policy"] = settings["connection_policy"]
        secure_scheme = "wss" if scope["type"] == "websocket" else "https"
        if (
            settings["connection_policy"] == "https_only"
            and scope["scheme"] != secure_scheme
            and scope["path"] != "/api/v1/server"
        ):
            await reject_connection(scope, receive, send, "https_required", 403)
            return
        await self.app(scope, receive, send)
