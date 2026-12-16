"""Cast Bridge hub: personal edge node registry, `/api/cast/ws`, REST control, and `/api/v1/events`."""

import asyncio
import json
import secrets
import sqlite3
from collections.abc import AsyncIterator, Callable
from contextlib import suppress
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Annotated, Any, Literal
from urllib.parse import urlsplit
from uuid import uuid4

import anyio
from fastapi import APIRouter, Depends, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import Response, StreamingResponse
from pydantic import BaseModel, ConfigDict, Field

from wildstring.auth import Auth, token_hash
from wildstring.books.access import book_record
from wildstring.database import Database
from wildstring.library.fs import open_source
from wildstring.library.repository import LibraryRepository
from wildstring.library.scope import library_context
from wildstring.library.streaming import MEDIA_TYPES
from wildstring.permissions import scopes_for
from wildstring.podcast_resources import AUDIO_MIME_TYPES
from wildstring.podcasts import PodcastManager

_FORMAT_TO_MIME = {
    "mp3": "audio/mpeg",
    "flac": "audio/flac",
    "m4a": "audio/mp4",
    "ogg": "audio/ogg",
    "opus": "audio/opus",
}

_ACTIVE_COMMAND_TIMEOUT_SECONDS = 10.0
_STOP_SUPERSEDED_ACTIONS = frozenset({"play_queue", "pause", "resume", "seek", "next", "previous"})


def _now_iso() -> str:
    return datetime.now(UTC).isoformat()


class CastNodeCreateBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: str = Field(min_length=1, max_length=64)


class CastCommandBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    node_id: str = Field(min_length=1, max_length=64)
    device_id: str = Field(min_length=1, max_length=256)
    action: Literal[
        "play_queue",
        "seek",
        "pause",
        "resume",
        "next",
        "previous",
        "set_volume",
        "set_mute",
        "stop",
        "refresh_devices",
    ]
    track_ids: list[str] = Field(default_factory=list, max_length=500)
    start_index: int = Field(default=0, ge=0)
    position_ms: int | None = Field(default=None, ge=0, le=86_400_000)
    volume: int | None = Field(default=None, ge=0, le=100)
    muted: bool | None = None


@dataclass
class _DeviceCommandState:
    next_seq: int = 0
    stop_seq: int = 0
    pre_send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    pending_stops: int = 0
    stops_flushed: asyncio.Event = field(default_factory=asyncio.Event)
    in_flight: int = 0

    def __post_init__(self) -> None:
        self.stops_flushed.set()


@dataclass
class _NodeConnection:
    node_id: str
    owner_user_id: str
    node_name: str
    websocket: WebSocket
    loop: asyncio.AbstractEventLoop
    lan_ip: str = ""
    version: str = ""
    protocols: list[str] = field(default_factory=list)
    capabilities: list[str] = field(default_factory=list)
    devices: list[dict[str, Any]] = field(default_factory=list)
    states: dict[str, dict[str, Any]] = field(default_factory=dict)
    pending_acks: dict[int, asyncio.Future[tuple[bool, str | None]]] = field(default_factory=dict)
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    device_commands: dict[str, _DeviceCommandState] = field(default_factory=dict)

    def device_command_state(self, device_id: str) -> _DeviceCommandState:
        state = self.device_commands.get(device_id)
        if state is None:
            state = _DeviceCommandState()
            self.device_commands[device_id] = state
        return state

    def has_device(self, device_id: str) -> bool:
        return any(str(d.get("id") or "") == device_id for d in self.devices)

    def prune_device_command_state(self, device_id: str, state: _DeviceCommandState) -> None:
        if (
            state.in_flight == 0
            and self.device_commands.get(device_id) is state
            and not self.has_device(device_id)
        ):
            self.device_commands.pop(device_id, None)


@dataclass(eq=False)
class _AccountEventSubscription:
    queue: asyncio.Queue[tuple[str, dict[str, Any]] | None]
    loop: asyncio.AbstractEventLoop
    recheck: bool = True


class AccountEventBroker:
    """In-memory per-account SSE event fan-out with bounded slow-consumer drop."""

    def __init__(self, heartbeat_seconds: float = 15.0, max_queue_size: int = 64):
        self.heartbeat_seconds = heartbeat_seconds
        self.max_queue_size = max_queue_size
        self._subscribers: dict[str, set[_AccountEventSubscription]] = {}
        self._closed = False

    @staticmethod
    def _push_bounded(
        queue: asyncio.Queue[tuple[str, dict[str, Any]] | None],
        item: tuple[str, dict[str, Any]] | None,
    ) -> None:
        try:
            queue.put_nowait(item)
        except asyncio.QueueFull:
            with suppress(asyncio.QueueEmpty):
                queue.get_nowait()
            with suppress(asyncio.QueueFull):
                queue.put_nowait(item)

    def publish(self, user_id: str, event: str, data: dict[str, Any]) -> None:
        if self._closed:
            return
        targets = list(self._subscribers.get(user_id, ()))
        if not targets:
            return
        try:
            running_loop = asyncio.get_running_loop()
        except RuntimeError:
            running_loop = None
        item = (event, data)
        for sub in targets:
            queue, loop = sub.queue, sub.loop
            if running_loop is loop:
                self._push_bounded(queue, item)
            elif not loop.is_closed():
                loop.call_soon_threadsafe(self._push_bounded, queue, item)

    def publish_many(
        self,
        user_ids: Any,
        event: str,
        data: dict[str, Any],
    ) -> None:
        if self._closed:
            return
        targets = []
        for user_id in set(user_ids):
            targets.extend(self._subscribers.get(user_id, ()))
        if not targets:
            return
        try:
            running_loop = asyncio.get_running_loop()
        except RuntimeError:
            running_loop = None
        item = (event, data)
        for sub in targets:
            queue, loop = sub.queue, sub.loop
            if running_loop is loop:
                self._push_bounded(queue, item)
            elif not loop.is_closed():
                loop.call_soon_threadsafe(self._push_bounded, queue, item)

    def sessions_changed(self, user_id: str | None) -> None:
        def wake(sub):
            sub.recheck = True
            self._push_bounded(sub.queue, None)

        groups = (
            self._subscribers.copy().values()
            if user_id is None
            else (self._subscribers.get(user_id, ()),)
        )
        for group in groups:
            for sub in list(group):
                if not sub.loop.is_closed():
                    sub.loop.call_soon_threadsafe(wake, sub)

    async def stream(
        self, user_id: str, session_is_active: Callable[[], bool]
    ) -> AsyncIterator[str]:
        if self._closed:
            return
        loop = asyncio.get_running_loop()
        queue: asyncio.Queue[tuple[str, dict[str, Any]] | None] = asyncio.Queue(
            maxsize=self.max_queue_size
        )
        sub = _AccountEventSubscription(queue, loop)
        self._subscribers.setdefault(user_id, set()).add(sub)
        next_check = 0.0
        heartbeat = False
        item = None
        try:
            while not self._closed:
                if sub.recheck or loop.time() >= next_check:
                    sub.recheck = False
                    if not await anyio.to_thread.run_sync(session_is_active):
                        break
                    next_check = loop.time() + self.heartbeat_seconds
                    if sub.recheck or self._closed:
                        continue
                if heartbeat:
                    yield ": ping\n\n"
                elif item is not None:
                    event, payload = item
                    yield f"event: {event}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"
                try:
                    item = await asyncio.wait_for(
                        queue.get(), timeout=max(0, next_check - loop.time())
                    )
                    heartbeat = False
                except TimeoutError:
                    heartbeat = True
        finally:
            subs = self._subscribers.get(user_id)
            if subs is not None:
                subs.discard(sub)
                if not subs:
                    self._subscribers.pop(user_id, None)

    def close_all(self) -> None:
        self._closed = True
        try:
            running_loop = asyncio.get_running_loop()
        except RuntimeError:
            running_loop = None
        for subs in list(self._subscribers.values()):
            for sub in list(subs):
                queue, loop = sub.queue, sub.loop
                if running_loop is loop:
                    self._push_bounded(queue, None)
                elif not loop.is_closed():
                    loop.call_soon_threadsafe(self._push_bounded, queue, None)


class CastHub:
    """Manages user-scoped Cast Nodes, WebSocket links, REST control, and SSE fan-out."""

    def __init__(
        self,
        database: Database,
        auth: Auth,
        repository: LibraryRepository,
        *,
        podcast_manager: PodcastManager | None = None,
        events: AccountEventBroker | None = None,
    ):
        self.database = database
        self.auth = auth
        self.repository = repository
        self.podcast_manager = podcast_manager
        self.events = events or AccountEventBroker()
        self._connections: dict[str, _NodeConnection] = {}
        # Start each hub in a random part of the JSON safe-integer range. Leaving
        # the upper half free gives the monotonic counter room to grow.
        self._next_command_id = secrets.randbits(52)

    def _next_id(self) -> int:
        self._next_command_id += 1
        return self._next_command_id

    @staticmethod
    def _parse_json_list(raw: str | None) -> list[str]:
        if not raw:
            return []
        try:
            val = json.loads(raw)
        except ValueError:
            return []
        return [str(x) for x in val] if isinstance(val, list) else []

    def _public_node(self, row: sqlite3.Row) -> dict[str, Any]:
        conn = self._connections.get(row["id"])
        return {
            "id": row["id"],
            "name": row["name"],
            "token_prefix": row["token_prefix"],
            "online": conn is not None,
            "lan_ip": conn.lan_ip if conn and conn.lan_ip else row["lan_ip"],
            "version": conn.version if conn and conn.version else row["version"],
            "protocols": conn.protocols if conn else self._parse_json_list(row["protocols_json"]),
            "capabilities": (
                conn.capabilities if conn else self._parse_json_list(row["capabilities_json"])
            ),
            "created_at": row["created_at"],
            "last_seen_at": row["last_seen_at"],
        }

    def list_nodes(self, user_id: str) -> list[dict[str, Any]]:
        with self.database.connect(scoped=False) as db:
            rows = db.execute(
                "SELECT * FROM cast_nodes WHERE owner_user_id=? AND revoked_at IS NULL "
                "ORDER BY created_at DESC",
                (user_id,),
            ).fetchall()
        return [self._public_node(row) for row in rows]

    def create_node(self, user_id: str, name: str) -> tuple[dict[str, Any], str]:
        cleaned = name.strip()
        if not cleaned:
            raise HTTPException(422, "invalid_cast_node_name")
        node_id = uuid4().hex
        token = f"wsc_{secrets.token_urlsafe(32)}"
        prefix = token[:12]
        digest = token_hash(token)
        created_at = _now_iso()
        with self.database.connect(write=True) as db:
            db.execute(
                "INSERT INTO cast_nodes "
                "(id, owner_user_id, name, token_prefix, token_hash, created_at) "
                "VALUES (?, ?, ?, ?, ?, ?)",
                (node_id, user_id, cleaned, prefix, digest, created_at),
            )
            row = db.execute("SELECT * FROM cast_nodes WHERE id=?", (node_id,)).fetchone()
        assert row is not None
        return self._public_node(row), token

    def _revoke_node_db(self, user_id: str, node_id: str) -> bool:
        with self.database.connect(write=True) as db:
            res = db.execute(
                "UPDATE cast_nodes SET revoked_at=? "
                "WHERE id=? AND owner_user_id=? AND revoked_at IS NULL",
                (_now_iso(), node_id, user_id),
            )
        return res.rowcount > 0

    def _mark_node_hello_db(
        self,
        node_id: str,
        lan_ip: str,
        version: str,
        protocols: list[str],
        capabilities: list[str],
    ) -> None:
        with self.database.connect(write=True) as db:
            db.execute(
                "UPDATE cast_nodes SET lan_ip=?, version=?, protocols_json=?, capabilities_json=?, "
                "last_seen_at=? WHERE id=?",
                (
                    lan_ip,
                    version,
                    json.dumps(protocols),
                    json.dumps(capabilities),
                    _now_iso(),
                    node_id,
                ),
            )

    def _touch_node_seen_db(self, node_id: str) -> None:
        with self.database.connect(write=True) as db:
            db.execute("UPDATE cast_nodes SET last_seen_at=? WHERE id=?", (_now_iso(), node_id))

    def _owned_active_node(self, user_id: str, node_id: str) -> bool:
        with self.database.connect(scoped=False) as db:
            row = db.execute(
                "SELECT 1 FROM cast_nodes WHERE id=? AND owner_user_id=? AND revoked_at IS NULL",
                (node_id, user_id),
            ).fetchone()
        return row is not None

    def snapshot_for_user(self, user_id: str) -> dict[str, Any]:
        nodes = self.list_nodes(user_id)
        devices: list[dict[str, Any]] = []
        states: dict[str, dict[str, Any]] = {}
        for node in nodes:
            conn = self._connections.get(node["id"])
            if conn is None:
                continue
            for dev in conn.devices:
                dev_id = str(dev.get("id") or "")
                if not dev_id:
                    continue
                target_id = f"{conn.node_id}:{dev_id}"
                enriched = {
                    **dev,
                    "node_id": conn.node_id,
                    "node_name": conn.node_name,
                    "target_id": target_id,
                }
                devices.append(enriched)
            for dev_id, st in conn.states.items():
                states[f"{conn.node_id}:{dev_id}"] = st
        return {"nodes": nodes, "devices": devices, "states": states}

    async def _publish_devices(self, user_id: str) -> None:
        snap = await anyio.to_thread.run_sync(self.snapshot_for_user, user_id)
        self.events.publish(user_id, "cast.devices", snap)

    @staticmethod
    def _fail_pending(conn: _NodeConnection, message: str) -> None:
        def _resolve() -> None:
            for fut in list(conn.pending_acks.values()):
                if not fut.done():
                    fut.set_result((False, message))
            conn.pending_acks.clear()
            conn.device_commands.clear()

        try:
            running_loop = asyncio.get_running_loop()
        except RuntimeError:
            running_loop = None
        if running_loop is conn.loop or conn.loop.is_closed():
            _resolve()
        else:
            conn.loop.call_soon_threadsafe(_resolve)

    @staticmethod
    async def _run_on_conn_loop(conn: _NodeConnection, coro) -> Any:
        if asyncio.get_running_loop() is conn.loop:
            return await coro
        if conn.loop.is_closed():
            coro.close()
            raise HTTPException(409, "cast_node_offline")
        return await asyncio.wrap_future(asyncio.run_coroutine_threadsafe(coro, conn.loop))

    @staticmethod
    async def _close_conn_ws(conn: _NodeConnection, code: int, reason: str) -> None:
        with suppress(Exception):
            await conn.websocket.close(code=code, reason=reason)

    async def revoke_node(self, user_id: str, node_id: str) -> None:
        revoked = await anyio.to_thread.run_sync(self._revoke_node_db, user_id, node_id)
        if not revoked:
            raise HTTPException(404, "cast_node_not_found")
        conn = self._connections.get(node_id)
        if conn is not None:
            self._connections.pop(node_id, None)
            self._fail_pending(conn, "cast_node_revoked")
            with suppress(Exception):
                await self._run_on_conn_loop(conn, self._close_conn_ws(conn, 4001, "node_revoked"))
        await self._publish_devices(user_id)

    def _resolve_episode(self, user_id: str, track_id: str) -> dict[str, Any]:
        if self.podcast_manager is None:
            raise HTTPException(404, "track_not_found")
        try:
            episode = self.podcast_manager.get_episode(
                track_id.removeprefix("podcast_ep_"), user_id, include_local_path=True
            )
        except HTTPException as exc:
            if exc.status_code != 404:
                raise
            raise HTTPException(404, "track_not_found") from exc
        if not episode or not episode["audio_url"]:
            raise HTTPException(404, "track_not_found")
        path = episode["local_path"] or urlsplit(episode["audio_url"]).path
        return {
            "track_id": track_id,
            "title": episode["title"],
            "artist": episode["author"] or episode["podcast_title"],
            "album": episode["podcast_title"],
            "duration_ms": episode["duration_seconds"] * 1000,
            "mime_type": AUDIO_MIME_TYPES.get(Path(path).suffix.lower(), "audio/mpeg"),
            "cover_url": f"/api/v1/podcasts/{episode['podcast_id']}/cover"
            if episode["cover_url"]
            else None,
        }

    def _resolve_book_chapter(self, user_id: str, track_id: str) -> dict[str, Any]:
        parts = track_id.removeprefix("book_ch_").rsplit("_", 1)
        if len(parts) != 2 or not parts[0] or not parts[1].isascii() or not parts[1].isdigit():
            raise HTTPException(404, "track_not_found")
        book_id, index = parts
        with self.database.connect(scoped=False) as db:
            user = db.execute(
                "SELECT id,profile FROM users WHERE id=? AND enabled=1", (user_id,)
            ).fetchone()
            if user is None or "books:read" not in scopes_for(user):
                raise HTTPException(404, "track_not_found")
            try:
                book = book_record(db, book_id, user)
            except HTTPException as exc:
                raise HTTPException(404, "track_not_found") from exc
            # Hidden chapters can be played explicitly. Only continuous playback skips them.
            chapter = db.execute(
                """SELECT c.*, f.duration_ms AS file_duration_ms, f.codec, f.managed_path,
                          f.relative_name, EXISTS (
                            SELECT 1 FROM book_audiobook_chapters other
                            WHERE other.book_id=c.book_id AND other.file_index=c.file_index
                              AND other.chapter_index!=c.chapter_index
                          ) AS shared_file
                   FROM book_audiobook_chapters c JOIN book_audiobook_files f
                   USING (book_id, file_index) WHERE c.book_id=? AND c.chapter_index=?""",
                (book_id, index),
            ).fetchone()
            if chapter is None:
                raise HTTPException(404, "track_not_found")
            file_index = chapter["file_index"]
            if book["storage_backend"] == "gdrive":
                if not db.execute(
                    """SELECT 1 FROM remote_media_objects WHERE entity_kind='book_audiobook_file'
                       AND entity_id=? AND library_id=? AND available=1""",
                    (f"{book_id}:{file_index}", book["library_id"]),
                ).fetchone():
                    raise HTTPException(404, "track_not_found")
            else:
                try:
                    with open_source(Path(book["managed_root"]), Path(chapter["managed_path"])):
                        pass
                except OSError as exc:
                    raise HTTPException(404, "track_not_found") from exc

        base = f"/api/v1/books/{book_id}"
        suffix = Path(chapter["relative_name"]).suffix.lower().lstrip(".")
        codec = (chapter["codec"] or "").lower()
        track = {
            "track_id": track_id,
            "title": chapter["title"] or book["title"],
            "artist": ", ".join(json.loads(book["authors_json"])) or book["title"],
            "album": book["title"],
            "duration_ms": chapter["duration_ms"],
            "mime_type": MEDIA_TYPES.get(suffix, MEDIA_TYPES.get(codec, "audio/mpeg")),
            "cover_url": f"{base}/cover" if book["cover_path"] else None,
            "stream_path": f"{base}/audiobook/files/{file_index}/stream",
        }
        start, end = chapter["start_file_ms"], chapter["end_file_ms"]
        if start > 0 or end < chapter["file_duration_ms"] or chapter["shared_file"]:
            track.update(clip_start_ms=start, clip_end_ms=end)
        return track

    def _resolve_queue_tracks(self, user_id: str, track_ids: list[str]) -> list[dict[str, Any]]:
        scoped_repo = self.repository.for_user(user_id)
        resolved: list[dict[str, Any]] = []
        with library_context(user_id, None):
            for track_id in track_ids:
                if track_id.startswith("book_ch_"):
                    resolved.append(self._resolve_book_chapter(user_id, track_id))
                    continue
                if track_id.startswith("podcast_ep_"):
                    resolved.append(self._resolve_episode(user_id, track_id))
                    continue
                track = scoped_repo.track(track_id)
                if track is None:
                    raise HTTPException(404, "track_not_found")
                if track.get("status") != "available":
                    raise HTTPException(409, "track_unavailable")
                artists = track.get("artists") or []
                artist_name = track.get("artist_credit") or ", ".join(str(a) for a in artists)
                has_cover = bool(track.get("has_cover"))
                resolved.append(
                    {
                        "track_id": track["id"],
                        "title": track["title"],
                        "artist": artist_name,
                        "album": track.get("album") or "",
                        "duration_ms": track.get("duration_ms"),
                        "mime_type": _FORMAT_TO_MIME.get(
                            str(track.get("format") or ""), "audio/mpeg"
                        ),
                        "cover_url": f"/api/v1/tracks/{track['id']}/cover" if has_cover else None,
                    }
                )
        return resolved

    @staticmethod
    def _build_command_wire(command_id: int, body: CastCommandBody) -> dict[str, Any]:
        wire: dict[str, Any] = {
            "type": "command",
            "command_id": command_id,
            "device_id": body.device_id,
            "action": body.action,
        }
        if body.action == "play_queue":
            if not body.track_ids or body.start_index >= len(body.track_ids):
                raise HTTPException(422, "invalid_cast_command")
            wire["start_index"] = body.start_index
            if body.position_ms is not None:
                wire["position_ms"] = body.position_ms
        elif body.action == "seek":
            if body.position_ms is None:
                raise HTTPException(422, "invalid_cast_command")
            wire["position_ms"] = body.position_ms
        elif body.action == "set_volume":
            if body.volume is None:
                raise HTTPException(422, "invalid_cast_command")
            wire["volume"] = body.volume
        elif body.action == "set_mute":
            if body.muted is None:
                raise HTTPException(422, "invalid_cast_command")
            wire["muted"] = body.muted
        return wire

    async def dispatch_command(self, user_id: str, body: CastCommandBody) -> dict[str, Any]:
        conn = self._connections.get(body.node_id)
        verified_owned = False
        if conn is None or conn.owner_user_id != user_id:
            owned = await anyio.to_thread.run_sync(self._owned_active_node, user_id, body.node_id)
            if not owned:
                raise HTTPException(404, "cast_node_not_found")
            conn = self._connections.get(body.node_id)
            if conn is None or conn.owner_user_id != user_id:
                raise HTTPException(409, "cast_node_offline")
            verified_owned = True

        async def _dispatch_on_conn_loop() -> dict[str, Any]:
            nonlocal verified_owned
            if self._connections.get(body.node_id) is not conn or conn.owner_user_id != user_id:
                raise HTTPException(409, "cast_node_offline")

            if body.action != "refresh_devices" and not conn.has_device(body.device_id):
                if not verified_owned:
                    owned = await anyio.to_thread.run_sync(
                        self._owned_active_node, user_id, body.node_id
                    )
                    if not owned:
                        raise HTTPException(404, "cast_node_not_found")
                raise HTTPException(404, "cast_device_not_found")

            command_id = self._next_id()
            wire = self._build_command_wire(command_id, body)
            is_stop_superseded = body.action in _STOP_SUPERSEDED_ACTIONS

            async def _ensure_owned() -> None:
                nonlocal verified_owned
                if not verified_owned:
                    owned = await anyio.to_thread.run_sync(
                        self._owned_active_node, user_id, body.node_id
                    )
                    if not owned:
                        raise HTTPException(404, "cast_node_not_found")
                    verified_owned = True

            async def _send_frame(
                payload: str,
                deadline: float,
                dev_state: _DeviceCommandState | None = None,
                seq: int = 0,
            ) -> asyncio.Future[tuple[bool, str | None]] | None:
                try:
                    async with asyncio.timeout_at(deadline):
                        async with conn.send_lock:
                            if (
                                dev_state is not None
                                and is_stop_superseded
                                and seq < dev_state.stop_seq
                            ):
                                return None
                            if (
                                self._connections.get(body.node_id) is not conn
                                or conn.owner_user_id != user_id
                            ):
                                raise HTTPException(409, "cast_node_offline")
                            if body.action != "refresh_devices" and not conn.has_device(
                                body.device_id
                            ):
                                raise HTTPException(404, "cast_device_not_found")
                            fut: asyncio.Future[tuple[bool, str | None]] = conn.loop.create_future()
                            conn.pending_acks[command_id] = fut
                            try:
                                await conn.websocket.send_text(payload)
                            except Exception as exc:
                                conn.pending_acks.pop(command_id, None)
                                raise HTTPException(409, "cast_node_offline") from exc
                            except BaseException:
                                conn.pending_acks.pop(command_id, None)
                                raise
                            return fut
                except TimeoutError as exc:
                    raise HTTPException(504, "cast_command_timeout") from exc

            async def _await_ack(
                ack_future: asyncio.Future[tuple[bool, str | None]],
                deadline: float,
            ) -> dict[str, Any]:
                try:
                    async with asyncio.timeout_at(deadline):
                        ok, err_msg = await ack_future
                except TimeoutError as exc:
                    raise HTTPException(504, "cast_command_timeout") from exc
                finally:
                    conn.pending_acks.pop(command_id, None)
                if not ok:
                    raise HTTPException(502, err_msg or "cast_command_failed")
                return {"ok": True, "command_id": command_id}

            if body.action == "refresh_devices":
                await _ensure_owned()
                payload = json.dumps(wire, ensure_ascii=False)
                deadline = conn.loop.time() + _ACTIVE_COMMAND_TIMEOUT_SECONDS
                ack_future = await _send_frame(payload, deadline)
                if ack_future is None:
                    raise HTTPException(409, "cast_node_offline")
                return await _await_ack(ack_future, deadline)

            dev_state = conn.device_command_state(body.device_id)
            dev_state.next_seq += 1
            seq = dev_state.next_seq
            dev_state.in_flight += 1
            ack_future: asyncio.Future[tuple[bool, str | None]] | None = None
            try:
                if body.action == "stop":
                    dev_state.stop_seq = seq
                    dev_state.pending_stops += 1
                    dev_state.stops_flushed.clear()
                    try:
                        await _ensure_owned()
                        payload = json.dumps(wire, ensure_ascii=False)
                        deadline = conn.loop.time() + _ACTIVE_COMMAND_TIMEOUT_SECONDS
                        ack_future = await _send_frame(payload, deadline)
                    finally:
                        dev_state.pending_stops -= 1
                        if dev_state.pending_stops == 0:
                            dev_state.stops_flushed.set()
                    if ack_future is None:
                        raise HTTPException(409, "cast_node_offline")
                    return await _await_ack(ack_future, deadline)

                async with dev_state.pre_send_lock:
                    if is_stop_superseded and seq < dev_state.stop_seq:
                        return {"ok": False, "command_id": command_id, "error": "superseded"}
                    await _ensure_owned()
                    if is_stop_superseded and seq < dev_state.stop_seq:
                        return {"ok": False, "command_id": command_id, "error": "superseded"}
                    if body.action == "play_queue":
                        tracks = await anyio.to_thread.run_sync(
                            self._resolve_queue_tracks, user_id, body.track_ids
                        )
                        wire["tracks"] = tracks
                        if seq < dev_state.stop_seq:
                            return {"ok": False, "command_id": command_id, "error": "superseded"}
                    if dev_state.pending_stops > 0:
                        await dev_state.stops_flushed.wait()
                        if is_stop_superseded and seq < dev_state.stop_seq:
                            return {"ok": False, "command_id": command_id, "error": "superseded"}
                    payload = json.dumps(wire, ensure_ascii=False)
                    deadline = conn.loop.time() + _ACTIVE_COMMAND_TIMEOUT_SECONDS
                    ack_future = await _send_frame(payload, deadline, dev_state, seq)
                    if ack_future is None:
                        return {"ok": False, "command_id": command_id, "error": "superseded"}

                return await _await_ack(ack_future, deadline)
            finally:
                if ack_future is not None:
                    conn.pending_acks.pop(command_id, None)
                dev_state.in_flight -= 1
                conn.prune_device_command_state(body.device_id, dev_state)

        return await self._run_on_conn_loop(conn, _dispatch_on_conn_loop())

    async def handle_websocket(self, websocket: WebSocket) -> None:
        raw_auth = websocket.headers.get("authorization", "").strip()
        scheme, _, raw_token = raw_auth.partition(" ")
        token = raw_token.strip() if scheme.lower() == "bearer" else ""
        auth_result = await anyio.to_thread.run_sync(self.auth.authenticate_cast_node_token, token)
        if auth_result is None:
            await websocket.close(code=1008)
            return

        node, owner_user = auth_result
        node_id = node["id"]
        owner_user_id = owner_user["id"]
        await websocket.accept()

        conn = _NodeConnection(
            node_id=node_id,
            owner_user_id=owner_user_id,
            node_name=node["name"],
            websocket=websocket,
            loop=asyncio.get_running_loop(),
        )
        previous = self._connections.get(node_id)
        self._connections[node_id] = conn
        if previous is not None:
            self._fail_pending(previous, "superseded_connection")
            with suppress(Exception):
                await self._run_on_conn_loop(
                    previous, self._close_conn_ws(previous, 4000, "superseded")
                )

        await anyio.to_thread.run_sync(self._touch_node_seen_db, node_id)
        await self._publish_devices(owner_user_id)

        try:
            while True:
                raw_text = await websocket.receive_text()
                await self._handle_node_message(conn, raw_text)
        except WebSocketDisconnect:
            pass
        finally:
            self._fail_pending(conn, "cast_node_disconnected")
            if self._connections.get(node_id) is conn:
                del self._connections[node_id]
                await self._publish_devices(owner_user_id)

    async def _send_node_error(self, conn: _NodeConnection, code: str, message: str) -> None:
        async with conn.send_lock:
            await conn.websocket.send_text(
                json.dumps({"type": "node_error", "code": code, "message": message})
            )

    async def _handle_node_message(self, conn: _NodeConnection, raw_text: str) -> None:
        try:
            payload = json.loads(raw_text)
        except ValueError:
            await self._send_node_error(conn, "invalid_json", "message must be valid JSON")
            return
        if not isinstance(payload, dict) or not isinstance(payload.get("type"), str):
            await self._send_node_error(conn, "invalid_message", "missing string 'type'")
            return

        msg_type = payload["type"]
        if msg_type == "heartbeat":
            await anyio.to_thread.run_sync(self._touch_node_seen_db, conn.node_id)
            async with conn.send_lock:
                await conn.websocket.send_text(json.dumps({"type": "heartbeat_ack"}))
            return

        if msg_type == "node_hello":
            conn.lan_ip = str(payload.get("lan_ip") or "")
            conn.version = str(payload.get("version") or "")
            raw_protocols = payload.get("protocols")
            conn.protocols = (
                [str(p) for p in raw_protocols] if isinstance(raw_protocols, list) else []
            )
            raw_caps = payload.get("capabilities")
            conn.capabilities = [str(c) for c in raw_caps] if isinstance(raw_caps, list) else []
            await anyio.to_thread.run_sync(
                self._mark_node_hello_db,
                conn.node_id,
                conn.lan_ip,
                conn.version,
                conn.protocols,
                conn.capabilities,
            )
            await self._publish_devices(conn.owner_user_id)
            return

        if msg_type == "device_snapshot":
            raw_devices = payload.get("devices")
            if not isinstance(raw_devices, list):
                await self._send_node_error(conn, "invalid_snapshot", "'devices' must be a list")
                return
            conn.devices = [d for d in raw_devices if isinstance(d, dict)]
            active_ids = {str(d.get("id") or "") for d in conn.devices}
            conn.states = {k: v for k, v in conn.states.items() if k in active_ids}
            conn.device_commands = {
                k: v for k, v in conn.device_commands.items() if k in active_ids or v.in_flight > 0
            }
            await anyio.to_thread.run_sync(self._touch_node_seen_db, conn.node_id)
            await self._publish_devices(conn.owner_user_id)
            return

        if msg_type == "playback_state_update":
            device_id = payload.get("device_id")
            state = payload.get("state")
            if not isinstance(device_id, str) or not device_id or not isinstance(state, str):
                await self._send_node_error(
                    conn, "invalid_state", "'device_id' and 'state' are required"
                )
                return
            if not any(device.get("id") == device_id for device in conn.devices):
                return
            queue_index = payload.get("queue_index")
            normalized = {
                "node_id": conn.node_id,
                "device_id": device_id,
                "target_id": f"{conn.node_id}:{device_id}",
                "state": state,
                "stop_reason": "ended"
                if state == "stopped" and payload.get("stop_reason") == "ended"
                else None,
                "track_id": payload.get("track_id"),
                "queue_index": queue_index
                if type(queue_index) is int and queue_index >= 0
                else None,
                "position_ms": int(payload.get("position_ms") or 0),
                "duration_ms": payload.get("duration_ms"),
                "volume": payload.get("volume"),
                "muted": payload.get("muted"),
                "error": payload.get("error"),
                "updated_at": _now_iso(),
            }
            conn.states[device_id] = normalized
            await anyio.to_thread.run_sync(self._touch_node_seen_db, conn.node_id)
            self.events.publish(conn.owner_user_id, "cast.state", normalized)
            return

        if msg_type == "command_ack":
            cmd_id = payload.get("command_id")
            if not isinstance(cmd_id, int):
                return
            fut = conn.pending_acks.pop(cmd_id, None)
            if fut is not None and not fut.done():
                err = payload.get("error")
                fut.set_result((bool(payload.get("ok")), str(err) if err is not None else None))
            return

        await self._send_node_error(conn, "unknown_type", f"unsupported message type '{msg_type}'")

    async def shutdown(self) -> None:
        self.events.close_all()
        for conn in list(self._connections.values()):
            self._fail_pending(conn, "server_shutdown")
            with suppress(Exception):
                await self._run_on_conn_loop(
                    conn, self._close_conn_ws(conn, 1001, "server_shutdown")
                )
        self._connections.clear()

    def router(self) -> APIRouter:
        router = APIRouter(tags=["cast"])

        @router.websocket("/api/cast/ws")
        async def cast_ws(websocket: WebSocket):
            await self.handle_websocket(websocket)

        @router.get("/api/v1/cast/nodes")
        async def list_nodes(
            response: Response,
            user: Annotated[dict, Depends(self.auth.require_session_async)],
        ):
            response.headers["Cache-Control"] = "no-store"
            items = await anyio.to_thread.run_sync(self.list_nodes, user["id"])
            return {"items": items}

        @router.post(
            "/api/v1/cast/nodes",
            status_code=201,
            dependencies=[Depends(self.auth.require_client)],
        )
        async def create_node(
            body: CastNodeCreateBody,
            response: Response,
            user: Annotated[dict, Depends(self.auth.require_session_async)],
        ):
            response.headers["Cache-Control"] = "no-store"
            node, token = await anyio.to_thread.run_sync(self.create_node, user["id"], body.name)
            await self._publish_devices(user["id"])
            return {"node": node, "token": token}

        @router.delete(
            "/api/v1/cast/nodes/{node_id}",
            status_code=204,
            dependencies=[Depends(self.auth.require_client)],
        )
        async def delete_node(
            node_id: str,
            user: Annotated[dict, Depends(self.auth.require_session_async)],
        ):
            await self.revoke_node(user["id"], node_id)
            return Response(status_code=204)

        @router.get("/api/v1/cast/devices")
        async def list_devices(
            response: Response,
            user: Annotated[dict, Depends(self.auth.require_session_async)],
        ):
            response.headers["Cache-Control"] = "no-store"
            return await anyio.to_thread.run_sync(self.snapshot_for_user, user["id"])

        @router.post(
            "/api/v1/cast/commands",
            dependencies=[Depends(self.auth.require_client)],
        )
        async def send_command(
            body: CastCommandBody,
            user: Annotated[dict, Depends(self.auth.require_session_async)],
        ):
            return await self.dispatch_command(user["id"], body)

        @router.get("/api/v1/events")
        async def account_events(
            request: Request,
            user: Annotated[dict, Depends(self.auth.require_session_async)],
        ):
            return StreamingResponse(
                self.events.stream(
                    user["id"], lambda: self.auth.session_is_active(request, user["id"])
                ),
                media_type="text/event-stream",
                headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
            )

        return router
