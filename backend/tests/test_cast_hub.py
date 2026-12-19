"""Tests for schema v72, scoped Cast Node tokens, `/api/cast/ws`, REST control, and `/api/v1/events`."""

from __future__ import annotations

import asyncio
import hashlib
import json
import shutil
import sqlite3
import threading
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
from pathlib import Path
from unittest.mock import Mock
from urllib.error import HTTPError

import pytest
from conftest import seed_test_music_library
from fastapi import HTTPException
from fastapi.testclient import TestClient
from mutagen.flac import FLAC, Picture
from starlette.websockets import WebSocketDisconnect
from test_assets import image
from test_podcast_publishers import seed as seed_podcasts

from wildstring.cast_hub import CastCommandBody, CastHub, _NodeConnection
from wildstring.cast_schema import migrate as migrate_cast_nodes
from wildstring.library.scanner import scan_library
from wildstring.permissions import PROFILE_SCOPES

HEADERS = {"X-Wildstring-Client": "web"}
FLAC_FIXTURE = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.flac"
MP3_FIXTURE = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.mp3"


def _seed_flac_with_cover(target_path: Path, title: str) -> None:
    target_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(FLAC_FIXTURE, target_path)
    tags = FLAC(target_path)
    tags["title"] = title
    tags["artist"] = ["测试艺人"]
    tags["album"] = "测试专辑"
    pic = Picture()
    pic.type = 3
    pic.mime = "image/png"
    pic.data = image("red", (16, 16))
    tags.clear_pictures()
    tags.add_picture(pic)
    tags.save()


def _create_member_client(
    admin_client: TestClient, username: str, library_ids: list[str]
) -> TestClient:
    password = "member-test-password-123"
    res = admin_client.post(
        "/api/v1/manage/users",
        headers=HEADERS,
        json={
            "username": username,
            "password": password,
            "profile": "listener",
            "library_ids": library_ids,
        },
    )
    assert res.status_code == 201, res.text
    client = TestClient(admin_client.app)
    login = client.post(
        "/api/v1/auth/login",
        headers=HEADERS,
        json={"username": username, "password": password},
    )
    assert login.status_code == 200, login.text
    return client


def _cookie_header(client: TestClient) -> bytes:
    pairs = [f"{name}={value}" for name, value in client.cookies.items()]
    return "; ".join(pairs).encode()


def test_schema_71_to_72_migration_idempotent(tmp_path):
    db_file = tmp_path / "wildstring.sqlite3"
    with sqlite3.connect(db_file) as conn:
        conn.execute("PRAGMA user_version = 71")
        migrate_cast_nodes(conn)
        migrate_cast_nodes(conn)
        assert conn.execute("PRAGMA user_version").fetchone()[0] == 72
        tables = {
            row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
        }
        assert "cast_nodes" in tables
        cols = {row[1] for row in conn.execute("PRAGMA table_info(cast_nodes)")}
        assert {"id", "owner_user_id", "token_prefix", "token_hash", "revoked_at"} <= cols


def test_cast_node_crud_sha256_storage_and_user_isolation(settings, authenticated_client, tmp_path):
    seed_test_music_library(settings, default_access=True, with_source=True)
    with authenticated_client(settings) as admin:
        lib_id = admin.get("/api/v1/libraries").json()[0]["id"]
        alice = _create_member_client(admin, "alice", [lib_id])

        created = admin.post(
            "/api/v1/cast/nodes",
            headers=HEADERS,
            json={"name": "客厅 OpenWrt"},
        )
        assert created.status_code == 201, created.text
        payload = created.json()
        node = payload["node"]
        token = payload["token"]
        assert token.startswith("wsc_")
        assert node["token_prefix"] == token[:12]
        assert node["online"] is False

        # Database stores SHA-256 digest only, never the raw token.
        db_path = settings.data_dir / "wildstring.sqlite3"
        with sqlite3.connect(db_path) as conn:
            row = conn.execute(
                "SELECT owner_user_id, token_prefix, token_hash, revoked_at FROM cast_nodes WHERE id=?",
                (node["id"],),
            ).fetchone()
            assert row is not None
            assert row[0] == "admin"
            assert row[1] == token[:12]
            assert row[2] == hashlib.sha256(token.encode()).hexdigest()
            assert row[2] != token
            assert row[3] is None

        # Alice cannot list, view devices of, command, or revoke Admin's node.
        assert alice.get("/api/v1/cast/nodes").json()["items"] == []
        assert alice.get("/api/v1/cast/devices").json()["nodes"] == []
        forbidden_delete = alice.delete(f"/api/v1/cast/nodes/{node['id']}", headers=HEADERS)
        assert forbidden_delete.status_code == 404
        assert (
            alice.post(
                "/api/v1/cast/commands",
                headers=HEADERS,
                json={"node_id": node["id"], "device_id": "dlna:dev1", "action": "pause"},
            ).status_code
            == 404
        )

        # Admin lists and revokes cleanly.
        assert len(admin.get("/api/v1/cast/nodes").json()["items"]) == 1
        revoked = admin.delete(f"/api/v1/cast/nodes/{node['id']}", headers=HEADERS)
        assert revoked.status_code == 204
        assert admin.get("/api/v1/cast/nodes").json()["items"] == []
        missing_delete = admin.delete(f"/api/v1/cast/nodes/{node['id']}", headers=HEADERS)
        assert missing_delete.status_code == 404


def test_cast_node_bearer_token_media_scope_and_revocation(
    settings, authenticated_client, tmp_path
):
    seed_test_music_library(settings, default_access=True, with_source=True)
    _seed_flac_with_cover(settings.library_dir / "shared.flac", "公开曲目")
    scan_library(settings)

    hidden_source = tmp_path / "hidden-source"
    hidden_source.mkdir()
    with authenticated_client(settings) as admin:
        shared_lib = admin.get("/api/v1/libraries").json()[0]
        hidden_res = admin.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={
                "name": "隐私曲库",
                "source_roots": [str(hidden_source)],
                "default_access": False,
            },
        )
        assert hidden_res.status_code == 201, hidden_res.text
        hidden_lib = hidden_res.json()
        shutil.copyfile(MP3_FIXTURE, Path(hidden_lib["managed_root"]) / "secret.mp3")
        scan_library(settings.model_copy(update={"library_dir": Path(hidden_lib["managed_root"])}))

        all_tracks = admin.get("/api/v1/tracks").json()["items"]
        shared_track = next(t for t in all_tracks if t["library_id"] == shared_lib["id"])
        secret_track = next(t for t in all_tracks if t["library_id"] == hidden_lib["id"])

        alice = _create_member_client(admin, "alice", [shared_lib["id"]])
        node_res = alice.post("/api/v1/cast/nodes", headers=HEADERS, json={"name": "卧室音箱桥"})
        assert node_res.status_code == 201, node_res.text
        node_id = node_res.json()["node"]["id"]
        bearer_headers = {"Authorization": f"Bearer {node_res.json()['token']}"}

        anon = TestClient(admin.app)
        # Allowed on owner's visible track stream (GET + HEAD) and cover.
        assert (
            anon.get(
                f"/api/v1/tracks/{shared_track['id']}/stream", headers=bearer_headers
            ).status_code
            == 200
        )
        assert (
            anon.head(
                f"/api/v1/tracks/{shared_track['id']}/stream", headers=bearer_headers
            ).status_code
            == 200
        )
        assert (
            anon.get(
                f"/api/v1/tracks/{shared_track['id']}/cover", headers=bearer_headers
            ).status_code
            == 200
        )

        # Blocked on library invisible to token owner.
        assert (
            anon.get(
                f"/api/v1/tracks/{secret_track['id']}/stream", headers=bearer_headers
            ).status_code
            == 404
        )
        assert (
            anon.get(
                f"/api/v1/tracks/{secret_track['id']}/cover", headers=bearer_headers
            ).status_code
            == 404
        )

        # Blocked on all non-media authenticated API endpoints (`/auth/status` stays unauthenticated).
        assert (
            anon.get("/api/v1/auth/status", headers=bearer_headers).json()["authenticated"] is False
        )
        for path in (
            "/api/v1/tracks",
            "/api/v1/manage/overview",
            "/api/v1/cast/nodes",
            "/api/v1/cast/devices",
            "/api/v1/events",
        ):
            assert anon.get(path, headers=bearer_headers).status_code == 401, path

        # Invalid or revoked Bearer tokens are rejected immediately.
        assert (
            anon.get(
                f"/api/v1/tracks/{shared_track['id']}/stream",
                headers={"Authorization": "Bearer wsc_invalid_token"},
            ).status_code
            == 401
        )
        revoked_node = alice.delete(f"/api/v1/cast/nodes/{node_id}", headers=HEADERS)
        assert revoked_node.status_code == 204
        assert (
            anon.get(
                f"/api/v1/tracks/{shared_track['id']}/stream", headers=bearer_headers
            ).status_code
            == 401
        )


def test_cast_podcast_media_scope_and_ranges(settings, authenticated_client, monkeypatch):
    with authenticated_client(settings) as admin:
        hub = admin.app.state.cast_hub
        manager = admin.app.state.podcasts
        seed_podcasts(hub.database)
        alice = _create_member_client(admin, "alice", [])
        bob = _create_member_client(admin, "bob", [])
        with hub.database.connect(write=True) as db:
            user = db.execute("SELECT id FROM users WHERE username='alice'").fetchone()[0]
            db.execute("INSERT INTO podcast_user_catalog VALUES (?, 'east')", (user,))
            db.execute("UPDATE podcasts SET cover_url='https://example.com/art' WHERE id='east'")
            db.execute(
                "UPDATE podcast_episodes SET duration_seconds=42, "
                "audio_url='https://example.com/audio.M4A?key=123' WHERE id='ep-east'"
            )
        folder = manager._podcast_dir("east")
        folder.mkdir(exist_ok=True)
        (folder / "cover.jpg").write_bytes(image("red", (16, 16)))
        track = "podcast_ep_ep-east"
        cover = "/api/v1/podcasts/east/cover"
        assert hub._resolve_queue_tracks(user, [track]) == [
            {
                "track_id": track,
                "title": "east",
                "artist": "ETW Studio",
                "album": "east",
                "duration_ms": 42000,
                "mime_type": "audio/mp4",
                "cover_url": cover,
            }
        ]
        for episode in ("ep-coffee", "missing", ""):
            with pytest.raises(HTTPException) as exc:
                hub._resolve_queue_tracks(user, [track, f"podcast_ep_{episode}"])
            assert (exc.value.status_code, exc.value.detail) == (404, "track_not_found")

        nodes = "/api/v1/cast/nodes"
        own = alice.post(nodes, headers=HEADERS, json={"name": "Alice"}).json()
        other = bob.post(nodes, headers=HEADERS, json={"name": "Bob"}).json()
        node = TestClient(admin.app, headers={"Authorization": f"Bearer {own['token']}"})
        denied = {"Authorization": f"Bearer {other['token']}"}
        episode = "/api/v1/podcasts/episodes/ep-east"
        stream = episode + "/stream?proxy=1&cache=1"
        assert node.get(cover).headers["content-type"] == "image/jpeg"
        assert node.get(episode).status_code == 401
        assert node.get(episode + "/progress").status_code == 401
        assert node.post(episode + "/download", headers=HEADERS).status_code == 401
        assert admin.get(cover, headers=denied).status_code == 404
        assert node.get(stream, headers=denied).status_code == 404
        assert node.head(stream, headers=denied).status_code == 404

        cache = Mock()
        monkeypatch.setattr(manager, "queue_playback_cache", cache)
        opener = Mock()
        monkeypatch.setattr("wildstring.podcasts.podcast_opener", lambda *args: opener)
        audio = b"0123456789"
        ranged = {"Range": "bytes=2-5"}
        for local in (False, True):
            if local:
                path = folder / "saved.mp3"
                path.write_bytes(audio)
                with hub.database.connect(write=True) as db:
                    db.execute(
                        "UPDATE podcast_episodes SET local_path=?,download_status='downloaded' WHERE id='ep-east'",
                        (str(path),),
                    )
                assert hub._resolve_queue_tracks(user, [track])[0]["mime_type"] == "audio/mpeg"
                assert node.get(stream, headers=denied).status_code == 404
            cache.reset_mock()
            for method in ("HEAD", "GET"):
                opener.reset_mock()
                response = BytesIO(audio[2:6])
                response.status = 206
                response.headers = {"Content-Range": "bytes 2-5/10", "Content-Length": "4"}
                opener.open.return_value = response
                result = node.request(method, stream, headers=ranged)
                assert result.status_code == 206
                assert result.headers["content-range"] == "bytes 2-5/10"
                assert result.headers["content-length"] == "4"
                assert result.content == (b"" if method == "HEAD" else audio[2:6])
                if local:
                    opener.open.assert_not_called()
                else:
                    request = opener.open.call_args.args[0]
                    assert request.get_header("Range") == "bytes=2-5"
                    assert not request.has_header("Authorization")
                    assert response.closed
            cache.assert_called_once_with("ep-east", user, "unknown")
            if not local:
                opener.open.side_effect = HTTPError(
                    "https://example.com/audio", 416, "range", {"Content-Range": "bytes */10"}, None
                )
                result = node.get(episode + "/stream", headers={"Range": "bytes=10-"})
                assert result.status_code == 416
                assert result.headers["content-range"] == "bytes */10"
        revoke = alice.delete(f"{nodes}/{own['node']['id']}", headers=HEADERS)
        assert revoke.status_code == 204
        assert node.get(stream).status_code == node.get(cover).status_code == 401


def test_cast_missing_podcast_media(settings, authenticated_client):
    with authenticated_client(settings) as client:
        hub = client.app.state.cast_hub
        seed_podcasts(hub.database)
        with hub.database.connect(write=True) as db:
            db.execute("UPDATE podcasts SET author='' WHERE id='east'")
            db.execute("UPDATE podcast_episodes SET audio_url='' WHERE id='ep-other'")
        track = hub._resolve_queue_tracks("admin", ["podcast_ep_ep-east"])[0]
        assert track["cover_url"] is None
        assert track["artist"] == "east"
        for resolver, identity in (
            (hub, "ep-other"),
            (CastHub(hub.database, hub.auth, hub.repository), "ep-east"),
        ):
            with pytest.raises(HTTPException) as exc:
                resolver._resolve_queue_tracks("admin", [f"podcast_ep_{identity}"])
            assert (exc.value.status_code, exc.value.detail) == (404, "track_not_found")


def test_cast_ws_roundtrip_commands_state_and_revoke(settings, authenticated_client, tmp_path):
    seed_test_music_library(settings, default_access=True, with_source=True)
    _seed_flac_with_cover(settings.library_dir / "track1.flac", "星际回响")
    scan_library(settings)

    hidden_source = tmp_path / "private-src"
    hidden_source.mkdir()
    with authenticated_client(settings) as admin:
        shared_lib = admin.get("/api/v1/libraries").json()[0]
        hidden_lib = admin.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={
                "name": "不可见库",
                "source_roots": [str(hidden_source)],
                "default_access": False,
            },
        ).json()
        shutil.copyfile(MP3_FIXTURE, Path(hidden_lib["managed_root"]) / "private.mp3")
        scan_library(settings.model_copy(update={"library_dir": Path(hidden_lib["managed_root"])}))

        tracks = admin.get("/api/v1/tracks").json()["items"]
        shared_track = next(t for t in tracks if t["library_id"] == shared_lib["id"])
        private_track = next(t for t in tracks if t["library_id"] == hidden_lib["id"])

        alice = _create_member_client(admin, "alice", [shared_lib["id"]])
        database = admin.app.state.cast_hub.database
        seed_podcasts(database)
        with database.connect(write=True) as db:
            db.execute(
                "INSERT INTO podcast_user_catalog SELECT id, 'east' FROM users WHERE username='alice'"
            )
        node_payload = alice.post(
            "/api/v1/cast/nodes", headers=HEADERS, json={"name": "书房路由"}
        ).json()
        node_id = node_payload["node"]["id"]
        token = node_payload["token"]

        anon = TestClient(admin.app)
        with pytest.raises(WebSocketDisconnect):
            with anon.websocket_connect(
                "/api/cast/ws", headers={"Authorization": "Bearer wrong-token"}
            ):
                pass

        with anon.websocket_connect(
            "/api/cast/ws", headers={"Authorization": f"Bearer {token}"}
        ) as ws:
            ws.send_json(
                {
                    "type": "node_hello",
                    "node_name": "openwrt-study",
                    "version": "0.1.0",
                    "protocols": ["dlna", "airplay2"],
                    "lan_ip": "192.168.21.1",
                    "capabilities": ["dlna", "airplay2"],
                }
            )
            ws.send_json({"type": "heartbeat"})
            assert ws.receive_json() == {"type": "heartbeat_ack"}

            ws.send_json(
                {
                    "type": "device_snapshot",
                    "devices": [
                        {
                            "id": "dlna:xiaoai-7972",
                            "protocol": "dlna",
                            "name": "小爱音箱-7972",
                            "manufacturer": "Mi, Inc.",
                            "model": "S12",
                            "host": "192.168.21.138",
                            "port": 9999,
                            "capabilities": {
                                "can_seek": True,
                                "can_pause": True,
                                "can_set_volume": True,
                                "can_mute": True,
                                "can_next_uri": False,
                                "codecs": ["mp3", "flac"],
                            },
                        }
                    ],
                }
            )
            ws.send_json({"type": "heartbeat"})
            assert ws.receive_json() == {"type": "heartbeat_ack"}

            snap = alice.get("/api/v1/cast/devices").json()
            assert len(snap["nodes"]) == 1
            assert snap["nodes"][0]["online"] is True
            assert snap["nodes"][0]["lan_ip"] == "192.168.21.1"
            assert snap["devices"][0]["target_id"] == f"{node_id}:dlna:xiaoai-7972"

            # Unauthorized track in play_queue fails with 404 before sending over WS.
            denied = alice.post(
                "/api/v1/cast/commands",
                headers=HEADERS,
                json={
                    "node_id": node_id,
                    "device_id": "dlna:xiaoai-7972",
                    "action": "play_queue",
                    "track_ids": [private_track["id"]],
                },
            )
            assert denied.status_code == 404

            # Dispatch commands from a worker thread while replying command_ack on WS thread.
            with ThreadPoolExecutor(max_workers=1) as pool:
                play_fut = pool.submit(
                    alice.post,
                    "/api/v1/cast/commands",
                    headers=HEADERS,
                    json={
                        "node_id": node_id,
                        "device_id": "dlna:xiaoai-7972",
                        "action": "play_queue",
                        "track_ids": [shared_track["id"], "podcast_ep_ep-east"],
                        "start_index": 0,
                        "position_ms": 1500,
                    },
                )
                wire_play = ws.receive_json()
                assert wire_play["type"] == "command"
                assert wire_play["device_id"] == "dlna:xiaoai-7972"
                assert wire_play["action"] == "play_queue"
                assert wire_play["start_index"] == 0
                assert wire_play["position_ms"] == 1500
                assert len(wire_play["tracks"]) == 2
                assert wire_play["tracks"][1]["track_id"] == "podcast_ep_ep-east"
                assert "audio_url" not in wire_play["tracks"][1]
                assert wire_play["tracks"][0]["track_id"] == shared_track["id"]
                assert wire_play["tracks"][0]["mime_type"] == "audio/flac"
                assert (
                    wire_play["tracks"][0]["cover_url"]
                    == f"/api/v1/tracks/{shared_track['id']}/cover"
                )
                ws.send_json(
                    {"type": "command_ack", "command_id": wire_play["command_id"], "ok": True}
                )
                assert play_fut.result(timeout=5).status_code == 200

                for body, expected in (
                    (
                        {"action": "set_volume", "volume": 20},
                        {"action": "set_volume", "volume": 20},
                    ),
                    ({"action": "pause"}, {"action": "pause"}),
                    (
                        {"action": "seek", "position_ms": 4200},
                        {"action": "seek", "position_ms": 4200},
                    ),
                ):
                    fut = pool.submit(
                        alice.post,
                        "/api/v1/cast/commands",
                        headers=HEADERS,
                        json={"node_id": node_id, "device_id": "dlna:xiaoai-7972", **body},
                    )
                    wire_cmd = ws.receive_json()
                    for key, val in expected.items():
                        assert wire_cmd[key] == val
                    ws.send_json(
                        {"type": "command_ack", "command_id": wire_cmd["command_id"], "ok": True}
                    )
                    assert fut.result(timeout=5).status_code == 200

                fut = pool.submit(
                    alice.post,
                    "/api/v1/cast/commands",
                    headers=HEADERS,
                    json={"node_id": node_id, "device_id": "dlna:xiaoai-7972", "action": "resume"},
                )
                wire_cmd = ws.receive_json()
                ws.send_json(
                    {
                        "type": "command_ack",
                        "command_id": wire_cmd["command_id"],
                        "ok": False,
                        "error": "speaker_not_ready",
                    }
                )
                failed = fut.result(timeout=5)
                assert failed.status_code == 502
                assert failed.json()["detail"] == "speaker_not_ready"

            ws.send_json(
                {
                    "type": "playback_state_update",
                    "device_id": "dlna:xiaoai-7972",
                    "state": "playing",
                    "track_id": shared_track["id"],
                    "position_ms": 4200,
                    "duration_ms": shared_track["duration_ms"],
                    "volume": 20,
                    "muted": False,
                }
            )
            ws.send_json({"type": "heartbeat"})
            assert ws.receive_json() == {"type": "heartbeat_ack"}
            updated = alice.get("/api/v1/cast/devices").json()
            state_entry = updated["states"][f"{node_id}:dlna:xiaoai-7972"]
            assert state_entry["state"] == "playing"
            assert state_entry["volume"] == 20
            assert state_entry["position_ms"] == 4200

            ws.send_json({"type": "device_snapshot", "devices": []})
            ws.send_json(
                {
                    "type": "playback_state_update",
                    "device_id": "dlna:xiaoai-7972",
                    "state": "playing",
                }
            )
            ws.send_json({"type": "heartbeat"})
            assert ws.receive_json() == {"type": "heartbeat_ack"}
            retired = alice.get("/api/v1/cast/devices").json()
            assert retired["devices"] == []
            assert retired["states"] == {}

            # Revoking node disconnects the active WebSocket cleanly.
            revoked_ws = alice.delete(f"/api/v1/cast/nodes/{node_id}", headers=HEADERS)
            assert revoked_ws.status_code == 204
            with pytest.raises(WebSocketDisconnect) as exc_info:
                ws.receive_text()
            assert exc_info.value.code == 4001

        after_revoke = alice.get("/api/v1/cast/devices").json()
        assert after_revoke["nodes"] == []
        assert after_revoke["devices"] == []
        assert after_revoke["states"] == {}


@pytest.mark.parametrize("queue", [("A", "B", "A"), ("A", "A", "B")])
def test_cast_reports_queue_occurrence_in_snapshot(settings, authenticated_client, queue):
    with authenticated_client(settings) as client:
        paired = client.post("/api/v1/cast/nodes", headers=HEADERS, json={"name": "Bridge"}).json()
        node_id = paired["node"]["id"]
        headers = {"Authorization": f"Bearer {paired['token']}"}
        device = "dlna:one"
        with client.websocket_connect("/api/cast/ws", headers=headers) as ws:
            ws.send_json(
                {
                    "type": "device_snapshot",
                    "devices": [{"id": device, "name": "Speaker", "protocol": "dlna"}],
                }
            )
            report = {"type": "playback_state_update", "device_id": device, "state": "playing"}
            for index, track in enumerate(queue):
                ws.send_json(report | {"track_id": track, "queue_index": index})
                ws.send_json({"type": "heartbeat"})
                assert ws.receive_json() == {"type": "heartbeat_ack"}
                state = client.get("/api/v1/cast/devices").json()["states"][f"{node_id}:{device}"]
                assert (state["track_id"], state["queue_index"]) == (track, index)

            for extra in (
                {},
                {"queue_index": -1},
                {"queue_index": True},
                {"queue_index": "2"},
                {"queue_index": 2.0},
            ):
                ws.send_json(report | extra)
                ws.send_json({"type": "heartbeat"})
                assert ws.receive_json() == {"type": "heartbeat_ack"}
                state = client.get("/api/v1/cast/devices").json()["states"][f"{node_id}:{device}"]
                assert state["queue_index"] is None


def test_cast_natural_end_in_snapshot_and_state_event(settings, authenticated_client, monkeypatch):
    with authenticated_client(settings) as client:
        paired = client.post("/api/v1/cast/nodes", headers=HEADERS, json={"name": "Bridge"}).json()
        headers = {"Authorization": f"Bearer {paired['token']}"}
        events = client.app.state.cast_hub.events
        publish = Mock(wraps=events.publish)
        monkeypatch.setattr(events, "publish", publish)
        device = {"id": "dlna:one", "name": "Speaker", "protocol": "dlna"}
        with client.websocket_connect("/api/cast/ws", headers=headers) as ws:
            ws.send_json({"type": "device_snapshot", "devices": [device]})
            report = {
                "type": "playback_state_update",
                "device_id": device["id"],
                "track_id": "podcast_ep_a",
                "position_ms": 1_800_000,
                "state": "stopped",
            }
            for extra, expected in (
                ({"stop_reason": "ended"}, "ended"),
                ({}, None),
                ({"stop_reason": "unexpected"}, None),
                ({"state": "playing", "stop_reason": "ended"}, None),
            ):
                ws.send_json(report | extra)
                ws.send_json({"type": "heartbeat"})
                assert ws.receive_json() == {"type": "heartbeat_ack"}
                states = client.get("/api/v1/cast/devices").json()["states"]
                state = states[f"{paired['node']['id']}:{device['id']}"]
                assert state["stop_reason"] == expected
                assert state["position_ms"] == 1_800_000 and state["queue_index"] is None
                assert publish.call_args.args[1:] == ("cast.state", state)


def test_cast_snapshot_restored_on_reconnect(settings, authenticated_client):
    with authenticated_client(settings) as client:
        paired = client.post("/api/v1/cast/nodes", headers=HEADERS, json={"name": "Bridge"}).json()
        headers = {"Authorization": f"Bearer {paired['token']}"}
        devices = [{"id": "dlna:one", "name": "Speaker", "protocol": "dlna"}]

        for _ in range(2):
            with client.websocket_connect("/api/cast/ws", headers=headers) as ws:
                ws.send_json({"type": "node_hello", "node_name": "Bridge", "protocols": ["dlna"]})
                ws.send_json({"type": "heartbeat"})
                assert ws.receive_json() == {"type": "heartbeat_ack"}
                assert client.get("/api/v1/cast/devices").json()["devices"] == []

                ws.send_json({"type": "device_snapshot", "devices": devices})
                ws.send_json({"type": "heartbeat"})
                assert ws.receive_json() == {"type": "heartbeat_ack"}
                snapshot = client.get("/api/v1/cast/devices").json()
                assert [device["id"] for device in snapshot["devices"]] == ["dlna:one"]

            assert client.get("/api/v1/cast/devices").json()["devices"] == []


async def _open_events(app, cookie: bytes):
    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": "GET",
        "scheme": "http",
        "path": "/api/v1/events",
        "raw_path": b"/api/v1/events",
        "query_string": b"",
        "headers": [(b"host", b"testserver"), (b"cookie", cookie)],
        "client": ("127.0.0.1", 12345),
        "server": ("testserver", 80),
        "state": {},
    }
    started = asyncio.Queue()
    chunks: asyncio.Queue[bytes | None] = asyncio.Queue()
    disconnect_event = asyncio.Event()

    async def receive():
        await disconnect_event.wait()
        return {"type": "http.disconnect"}

    async def send(message):
        if message["type"] == "http.response.start":
            await started.put(message)
        elif message["type"] == "http.response.body":
            body = message.get("body", b"")
            if body:
                await chunks.put(body)
            if not message.get("more_body", False):
                await chunks.put(None)

    task = asyncio.create_task(app(scope, receive, send))
    start_msg = await asyncio.wait_for(started.get(), timeout=2.0)
    return start_msg, chunks, disconnect_event, task


def test_events_sse_isolation_heartbeat_and_cleanup(settings, authenticated_client):
    seed_test_music_library(settings, default_access=True, with_source=True)
    with authenticated_client(settings) as admin:
        lib_id = admin.get("/api/v1/libraries").json()[0]["id"]
        alice = _create_member_client(admin, "alice", [lib_id])
        admin.app.state.cast_hub.events.heartbeat_seconds = 0.05
        hub = admin.app.state.cast_hub

        async def exercise_sse():
            alice_cookie = _cookie_header(alice)
            admin_cookie = _cookie_header(admin)

            start_a, chunks_a, stop_a, task_a = await _open_events(admin.app, alice_cookie)
            start_b, chunks_b, stop_b, task_b = await _open_events(admin.app, admin_cookie)
            try:
                assert start_a["status"] == 200
                hdrs_a = {k.lower(): v for k, v in start_a["headers"]}
                assert b"text/event-stream" in hdrs_a[b"content-type"]
                assert b"no-store" in hdrs_a[b"cache-control"]
                assert hdrs_a[b"x-accel-buffering"] == b"no"

                # Idle heartbeat `: ping\n\n`
                hb_chunk = await asyncio.wait_for(chunks_a.get(), timeout=1.0)
                assert hb_chunk == b": ping\n\n"

                # Drain any queued heartbeat on admin before publishing to alice only.
                while not chunks_b.empty():
                    chunks_b.get_nowait()

                hub.events.publish(
                    "admin", "cast.devices", {"nodes": [], "devices": [], "states": {}}
                )
                # Publish cast.state exclusively to alice's user_id.
                with hub.database.connect(scoped=False) as db:
                    alice_id = db.execute("SELECT id FROM users WHERE username='alice'").fetchone()[
                        0
                    ]
                hub.events.publish(
                    alice_id,
                    "cast.state",
                    {"device_id": "dlna:xiaoai", "state": "playing", "volume": 20},
                )

                got_state = b""
                for _ in range(5):
                    part = await asyncio.wait_for(chunks_a.get(), timeout=1.0)
                    if part and b"event: cast.state" in part:
                        got_state = part
                        break
                assert b"event: cast.state" in got_state
                assert json.loads(got_state.decode().split("data: ", 1)[1])["volume"] == 20

                # Admin's stream should see its own cast.devices event, never Alice's cast.state.
                admin_seen = b""
                for _ in range(5):
                    part = await asyncio.wait_for(chunks_b.get(), timeout=1.0)
                    if part and b"event: " in part:
                        admin_seen += part
                        if b"event: cast.devices" in admin_seen:
                            break
                assert b"cast.state" not in admin_seen
            finally:
                stop_a.set()
                stop_b.set()
                hub.events.close_all()
                await asyncio.wait_for(task_a, timeout=2.0)
                await asyncio.wait_for(task_b, timeout=2.0)
                assert hub.events._subscribers == {}

        asyncio.run(exercise_sse())


@pytest.mark.parametrize(
    "transport,trusted_proxy,forwarded,host,accepted",
    [
        ("wss", False, None, "testserver", True),
        ("wss", False, None, "wrong.example", False),
        ("ws", False, None, "testserver", False),
        ("ws", False, "https", "testserver", False),
        ("ws", True, "https", "testserver", True),
        ("ws", True, "https", "wrong.example", False),
        ("wss", True, "http", "testserver", False),
    ],
)
def test_cast_websocket_checks_host_and_transport_before_authentication(
    settings, authenticated_client, monkeypatch, transport, trusted_proxy, forwarded, host, accepted
):
    if trusted_proxy:
        settings.trusted_proxies = "testclient"
    with authenticated_client(settings) as admin:
        hub = admin.app.state.cast_hub
        node = admin.post("/api/v1/cast/nodes", json={"name": "LAN"}, headers=HEADERS).json()
        with hub.database.connect(write=True) as db:
            db.execute("UPDATE site_access SET enabled=1, hosts='[\"testserver\"]'")
            db.execute("UPDATE server_settings SET connection_policy='https_only'")
        authenticate = hub.auth.authenticate_cast_node_token
        attempted = []

        def track_authentication(token):
            attempted.append(token)
            return authenticate(token)

        monkeypatch.setattr(hub.auth, "authenticate_cast_node_token", track_authentication)
        headers = {"Host": host, "Authorization": f"Bearer {node['token']}"}
        if forwarded:
            headers.update({"X-Forwarded-Proto": forwarded, "X-Forwarded-Host": "testserver"})
        connection = admin.websocket_connect(
            f"{transport}://testserver/api/cast/ws", headers=headers
        )
        if accepted:
            with connection as ws:
                ws.send_json({"type": "heartbeat"})
                assert ws.receive_json() == {"type": "heartbeat_ack"}
            assert attempted == [node["token"]]
        else:
            with pytest.raises(WebSocketDisconnect) as exc_info, connection:
                pytest.fail("Disallowed WebSocket was accepted")
            assert exc_info.value.code == 1008
            assert attempted == []


def test_hub_restart_uses_a_new_command_id_range(settings, authenticated_client, monkeypatch):
    seeds = iter((1 << 51, 1 << 50))
    monkeypatch.setattr("wildstring.cast_hub.secrets.randbits", lambda bits: next(seeds))
    with authenticated_client(settings) as client:
        first = client.app.state.cast_hub
        restarted = CastHub(first.database, first.auth, first.repository)
        previous_ids = [first._next_id() for _ in range(3)]
        current_ids = [restarted._next_id() for _ in range(3)]
        assert set(previous_ids).isdisjoint(current_ids)
        for ids in (previous_ids, current_ids):
            assert ids == list(range(ids[0], ids[0] + 3))
            assert 0 < ids[0] < ids[-1] < 2**53


@pytest.mark.parametrize("revocation", ["logout", "disable", "policy", "expire", "db_disable"])
def test_events_sse_ends_after_session_revocation(settings, authenticated_client, revocation):
    with authenticated_client(settings) as admin:
        alice = _create_member_client(admin, "alice", [])
        hub = admin.app.state.cast_hub
        external = revocation in {"expire", "db_disable"}
        hub.events.heartbeat_seconds = 0.1 if external else 60

        async def exercise_sse():
            start, chunks, disconnect, task = await _open_events(admin.app, _cookie_header(alice))
            assert start["status"] == 200
            try:
                # Wait for an event to prove the stream is open and has authenticated.
                with hub.database.connect(scoped=False) as db:
                    user = db.execute(
                        "SELECT id, version FROM users WHERE username='alice'"
                    ).fetchone()
                hub.events.publish(user["id"], "cast.devices", {"devices": []})
                assert b"event: cast.devices" in await asyncio.wait_for(chunks.get(), timeout=2)
                if revocation == "logout":
                    reply = await asyncio.to_thread(
                        alice.post, "/api/v1/auth/logout", headers=HEADERS
                    )
                    assert reply.status_code == 204
                elif revocation == "disable":
                    reply = await asyncio.to_thread(
                        admin.put,
                        f"/api/v1/manage/users/{user['id']}",
                        headers=HEADERS,
                        json={"version": user["version"], "profile": "listener", "enabled": False},
                    )
                    assert reply.status_code == 200
                elif revocation == "policy":
                    reply = await asyncio.to_thread(
                        admin.patch,
                        "/api/v1/manage/server",
                        headers=HEADERS,
                        json={"connection_policy": "https_only"},
                    )
                    assert reply.status_code == 200
                else:
                    with hub.database.connect(write=True) as db:
                        if revocation == "expire":
                            db.execute(
                                "UPDATE sessions SET expires_at=0 WHERE user_id=?", (user["id"],)
                            )
                        else:
                            db.execute("UPDATE users SET enabled=0 WHERE id=?", (user["id"],))
                assert await asyncio.wait_for(chunks.get(), timeout=2) is None
            finally:
                disconnect.set()
                await asyncio.wait_for(task, timeout=2)
            assert hub.events._subscribers == {}

        asyncio.run(exercise_sse())


class _FakeNodeWebSocket:
    def __init__(self) -> None:
        self.sent: list[dict[str, object]] = []
        self.on_command: Callable[[dict[str, object]], None] | None = None

    async def send_text(self, text: str) -> None:
        frame = json.loads(text)
        self.sent.append(frame)
        if frame.get("type") == "command" and self.on_command is not None:
            self.on_command(frame)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        return None


def _seed_two_tracks(settings, authenticated_client):
    seed_test_music_library(settings, default_access=True, with_source=True)
    _seed_flac_with_cover(settings.library_dir / "track_a.flac", "Track A")
    _seed_flac_with_cover(settings.library_dir / "track_b.flac", "Track B")
    scan_library(settings)
    return authenticated_client(settings)


def _attach_memory_node(
    hub: CastHub,
    loop: asyncio.AbstractEventLoop,
    device_ids: tuple[str, ...] = ("dlna:a", "dlna:b"),
) -> tuple[str, _NodeConnection, _FakeNodeWebSocket]:
    node, _token = hub.create_node("admin", "Memory Bridge")
    ws = _FakeNodeWebSocket()
    conn = _NodeConnection(
        node_id=node["id"],
        owner_user_id="admin",
        node_name=node["name"],
        websocket=ws,  # type: ignore[arg-type]
        loop=loop,
        devices=[
            {"id": dev_id, "name": dev_id, "protocol": dev_id.split(":", 1)[0]}
            for dev_id in device_ids
        ],
    )
    hub._connections[node["id"]] = conn
    return node["id"], conn, ws


def test_cast_hub_stop_preempts_blocked_play_queue_and_queued_controls(
    settings, authenticated_client, monkeypatch
):
    with _seed_two_tracks(settings, authenticated_client) as admin:
        hub = admin.app.state.cast_hub
        tracks = admin.get("/api/v1/tracks").json()["items"]
        track_fast = next(t for t in tracks if t["title"] == "Track A")
        track_slow = next(t for t in tracks if t["title"] == "Track B")
        real_resolve = hub._resolve_queue_tracks

        async def exercise() -> None:
            loop = asyncio.get_running_loop()
            node_id, conn, ws = _attach_memory_node(hub, loop, ("dlna:a",))
            resolve_entered = asyncio.Event()
            resolve_release = threading.Event()
            bg_tasks: list[asyncio.Task[None]] = []

            def gated_resolve(user_id: str, track_ids: list[str]):
                if track_slow["id"] in track_ids:
                    loop.call_soon_threadsafe(resolve_entered.set)
                    assert resolve_release.wait(timeout=5)
                return real_resolve(user_id, track_ids)

            monkeypatch.setattr(hub, "_resolve_queue_tracks", gated_resolve)

            def auto_ack(frame: dict[str, object]) -> None:
                ack_payload = json.dumps(
                    {"type": "command_ack", "command_id": frame["command_id"], "ok": True}
                )
                bg_tasks.append(loop.create_task(hub._handle_node_message(conn, ack_payload)))

            ws.on_command = auto_ack

            try:
                play_task = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="dlna:a",
                            action="play_queue",
                            track_ids=[track_slow["id"]],
                        ),
                    )
                )
                await asyncio.wait_for(resolve_entered.wait(), timeout=2)

                # A pause queued before stop must stay behind play_queue and also be dropped.
                queued_pause_task = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(node_id=node_id, device_id="dlna:a", action="pause"),
                    )
                )
                for _ in range(3):
                    await asyncio.sleep(0)
                assert ws.sent == []

                stop_res = await asyncio.wait_for(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(node_id=node_id, device_id="dlna:a", action="stop"),
                    ),
                    timeout=2,
                )
                assert stop_res["ok"] is True
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [("dlna:a", "stop")]

                resolve_release.set()
                play_res = await asyncio.wait_for(play_task, timeout=2)
                pause_res = await asyncio.wait_for(queued_pause_task, timeout=2)
                assert play_res["ok"] is False
                assert play_res["error"] == "superseded"
                assert pause_res["ok"] is False
                assert pause_res["error"] == "superseded"
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [("dlna:a", "stop")]

                # A fresh play_queue issued after stop must still be forwarded normally.
                next_play_res = await asyncio.wait_for(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="dlna:a",
                            action="play_queue",
                            track_ids=[track_fast["id"]],
                        ),
                    ),
                    timeout=2,
                )
                assert next_play_res["ok"] is True
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [
                    ("dlna:a", "stop"),
                    ("dlna:a", "play_queue"),
                ]
                assert conn.pending_acks == {}
            finally:
                resolve_release.set()
                await asyncio.gather(*bg_tasks, return_exceptions=True)
                hub._fail_pending(conn, "test_cleanup")
                hub._connections.pop(node_id, None)

        asyncio.run(exercise())


def test_cast_hub_pause_preserves_causal_order_behind_play_queue_without_waiting_for_ack(
    settings, authenticated_client, monkeypatch
):
    with _seed_two_tracks(settings, authenticated_client) as admin:
        hub = admin.app.state.cast_hub
        tracks = admin.get("/api/v1/tracks").json()["items"]
        track_slow = next(t for t in tracks if t["title"] == "Track B")
        real_resolve = hub._resolve_queue_tracks

        async def exercise() -> None:
            loop = asyncio.get_running_loop()
            node_id, conn, ws = _attach_memory_node(hub, loop, ("dlna:a",))
            resolve_entered = asyncio.Event()
            resolve_release = threading.Event()
            two_sent = asyncio.Event()

            def gated_resolve(user_id: str, track_ids: list[str]):
                loop.call_soon_threadsafe(resolve_entered.set)
                assert resolve_release.wait(timeout=5)
                return real_resolve(user_id, track_ids)

            monkeypatch.setattr(hub, "_resolve_queue_tracks", gated_resolve)

            def on_command(_frame: dict[str, object]) -> None:
                if len(ws.sent) >= 2:
                    two_sent.set()

            ws.on_command = on_command

            try:
                play_task = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="dlna:a",
                            action="play_queue",
                            track_ids=[track_slow["id"]],
                        ),
                    )
                )
                await asyncio.wait_for(resolve_entered.wait(), timeout=2)

                pause_task = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(node_id=node_id, device_id="dlna:a", action="pause"),
                    )
                )
                for _ in range(5):
                    await asyncio.sleep(0)
                assert ws.sent == []

                # Release DB resolution while holding back Bridge ACKs: both commands must arrive
                # at the node in causal order [play_queue, pause] without waiting for play_queue's ACK.
                resolve_release.set()
                await asyncio.wait_for(two_sent.wait(), timeout=2)
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [
                    ("dlna:a", "play_queue"),
                    ("dlna:a", "pause"),
                ]
                assert not play_task.done()
                assert not pause_task.done()

                for frame in ws.sent:
                    await hub._handle_node_message(
                        conn,
                        json.dumps(
                            {
                                "type": "command_ack",
                                "command_id": frame["command_id"],
                                "ok": True,
                            }
                        ),
                    )

                play_res = await asyncio.wait_for(play_task, timeout=2)
                pause_res = await asyncio.wait_for(pause_task, timeout=2)
                assert play_res["ok"] is True
                assert pause_res["ok"] is True
                assert conn.pending_acks == {}
            finally:
                resolve_release.set()
                hub._fail_pending(conn, "test_cleanup")
                hub._connections.pop(node_id, None)

        asyncio.run(exercise())


def test_cast_hub_devices_do_not_block_each_other(settings, authenticated_client, monkeypatch):
    with _seed_two_tracks(settings, authenticated_client) as admin:
        hub = admin.app.state.cast_hub
        tracks = admin.get("/api/v1/tracks").json()["items"]
        track_fast = next(t for t in tracks if t["title"] == "Track A")
        track_slow = next(t for t in tracks if t["title"] == "Track B")
        real_resolve = hub._resolve_queue_tracks

        async def exercise() -> None:
            loop = asyncio.get_running_loop()
            node_id, conn, ws = _attach_memory_node(hub, loop, ("dlna:a", "dlna:b"))
            resolve_entered = asyncio.Event()
            resolve_release = threading.Event()
            bg_tasks: list[asyncio.Task[None]] = []

            def gated_resolve(user_id: str, track_ids: list[str]):
                if track_slow["id"] in track_ids:
                    loop.call_soon_threadsafe(resolve_entered.set)
                    assert resolve_release.wait(timeout=5)
                return real_resolve(user_id, track_ids)

            monkeypatch.setattr(hub, "_resolve_queue_tracks", gated_resolve)

            def auto_ack(frame: dict[str, object]) -> None:
                ack_payload = json.dumps(
                    {"type": "command_ack", "command_id": frame["command_id"], "ok": True}
                )
                bg_tasks.append(loop.create_task(hub._handle_node_message(conn, ack_payload)))

            ws.on_command = auto_ack

            try:
                play_a = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="dlna:a",
                            action="play_queue",
                            track_ids=[track_slow["id"]],
                        ),
                    )
                )
                await asyncio.wait_for(resolve_entered.wait(), timeout=2)

                pause_b = await asyncio.wait_for(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(node_id=node_id, device_id="dlna:b", action="pause"),
                    ),
                    timeout=2,
                )
                play_b = await asyncio.wait_for(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="dlna:b",
                            action="play_queue",
                            track_ids=[track_fast["id"]],
                        ),
                    ),
                    timeout=2,
                )
                assert pause_b["ok"] is True
                assert play_b["ok"] is True
                assert not play_a.done()
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [
                    ("dlna:b", "pause"),
                    ("dlna:b", "play_queue"),
                ]

                resolve_release.set()
                play_a_res = await asyncio.wait_for(play_a, timeout=2)
                assert play_a_res["ok"] is True
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [
                    ("dlna:b", "pause"),
                    ("dlna:b", "play_queue"),
                    ("dlna:a", "play_queue"),
                ]
                assert conn.pending_acks == {}
            finally:
                resolve_release.set()
                await asyncio.gather(*bg_tasks, return_exceptions=True)
                hub._fail_pending(conn, "test_cleanup")
                hub._connections.pop(node_id, None)

        asyncio.run(exercise())


def test_cast_hub_stop_preempts_in_flight_play_queue_waiting_for_ack(
    settings, authenticated_client
):
    with _seed_two_tracks(settings, authenticated_client) as admin:
        hub = admin.app.state.cast_hub
        tracks = admin.get("/api/v1/tracks").json()["items"]
        track_fast = next(t for t in tracks if t["title"] == "Track A")

        async def exercise() -> None:
            loop = asyncio.get_running_loop()
            node_id, conn, ws = _attach_memory_node(hub, loop, ("airplay2:a",))
            play_sent = asyncio.Event()
            stop_sent = asyncio.Event()

            def on_command(frame: dict[str, object]) -> None:
                if frame["action"] == "play_queue":
                    play_sent.set()
                elif frame["action"] == "stop":
                    stop_sent.set()

            ws.on_command = on_command

            try:
                play_task = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="airplay2:a",
                            action="play_queue",
                            track_ids=[track_fast["id"]],
                        ),
                    )
                )
                await asyncio.wait_for(play_sent.wait(), timeout=2)
                assert not play_task.done()

                stop_task = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(node_id=node_id, device_id="airplay2:a", action="stop"),
                    )
                )
                await asyncio.wait_for(stop_sent.wait(), timeout=2)
                assert [(f["device_id"], f["action"]) for f in ws.sent] == [
                    ("airplay2:a", "play_queue"),
                    ("airplay2:a", "stop"),
                ]

                play_cmd_id = ws.sent[0]["command_id"]
                stop_cmd_id = ws.sent[1]["command_id"]
                await hub._handle_node_message(
                    conn,
                    json.dumps(
                        {
                            "type": "command_ack",
                            "command_id": play_cmd_id,
                            "ok": False,
                            "error": "airplay_start_cancelled",
                        }
                    ),
                )
                await hub._handle_node_message(
                    conn,
                    json.dumps({"type": "command_ack", "command_id": stop_cmd_id, "ok": True}),
                )

                stop_res = await asyncio.wait_for(stop_task, timeout=2)
                assert stop_res["ok"] is True
                with pytest.raises(HTTPException) as exc:
                    await asyncio.wait_for(play_task, timeout=2)
                assert (exc.value.status_code, exc.value.detail) == (
                    502,
                    "airplay_start_cancelled",
                )
                assert conn.pending_acks == {}
            finally:
                hub._fail_pending(conn, "test_cleanup")
                hub._connections.pop(node_id, None)

        asyncio.run(exercise())


def test_cast_hub_cleans_up_per_device_command_state(settings, authenticated_client, monkeypatch):
    with _seed_two_tracks(settings, authenticated_client) as admin:
        hub = admin.app.state.cast_hub
        tracks = admin.get("/api/v1/tracks").json()["items"]
        track_slow = next(t for t in tracks if t["title"] == "Track B")
        real_resolve = hub._resolve_queue_tracks

        async def exercise() -> None:
            loop = asyncio.get_running_loop()
            node_id, conn, ws = _attach_memory_node(hub, loop, ("dlna:a", "dlna:b", "dlna:c"))
            resolve_entered = asyncio.Event()
            resolve_release = threading.Event()
            bg_tasks: list[asyncio.Task[None]] = []

            def gated_resolve(user_id: str, track_ids: list[str]):
                loop.call_soon_threadsafe(resolve_entered.set)
                assert resolve_release.wait(timeout=5)
                return real_resolve(user_id, track_ids)

            monkeypatch.setattr(hub, "_resolve_queue_tracks", gated_resolve)

            def auto_ack(frame: dict[str, object]) -> None:
                ack_payload = json.dumps(
                    {"type": "command_ack", "command_id": frame["command_id"], "ok": True}
                )
                bg_tasks.append(loop.create_task(hub._handle_node_message(conn, ack_payload)))

            ws.on_command = auto_ack

            try:
                await hub.dispatch_command(
                    "admin",
                    CastCommandBody(node_id=node_id, device_id="dlna:a", action="pause"),
                )
                await hub.dispatch_command(
                    "admin",
                    CastCommandBody(node_id=node_id, device_id="dlna:c", action="pause"),
                )
                play_b = asyncio.create_task(
                    hub.dispatch_command(
                        "admin",
                        CastCommandBody(
                            node_id=node_id,
                            device_id="dlna:b",
                            action="play_queue",
                            track_ids=[track_slow["id"]],
                        ),
                    )
                )
                await asyncio.wait_for(resolve_entered.wait(), timeout=2)
                assert set(conn.device_commands) == {"dlna:a", "dlna:b", "dlna:c"}

                # Snapshot drops idle dlna:c immediately, while retaining in-flight dlna:b until exit.
                await hub._handle_node_message(
                    conn,
                    json.dumps(
                        {
                            "type": "device_snapshot",
                            "devices": [{"id": "dlna:a", "name": "dlna:a", "protocol": "dlna"}],
                        }
                    ),
                )
                assert set(conn.device_commands) == {"dlna:a", "dlna:b"}

                resolve_release.set()
                with pytest.raises(HTTPException) as exc:
                    await asyncio.wait_for(play_b, timeout=2)
                assert (exc.value.status_code, exc.value.detail) == (404, "cast_device_not_found")
                assert set(conn.device_commands) == {"dlna:a"}

                hub._fail_pending(conn, "cast_node_disconnected")
                assert conn.device_commands == {}
            finally:
                resolve_release.set()
                await asyncio.gather(*bg_tasks, return_exceptions=True)
                hub._fail_pending(conn, "test_cleanup")
                hub._connections.pop(node_id, None)

        asyncio.run(exercise())


def test_cast_audiobook_chapters_media_and_grants(
    settings, authenticated_client, tmp_path, monkeypatch
):
    root = tmp_path / "managed-books"
    root.mkdir()
    audio = b"0123456789"
    (root / "one.mp3").write_bytes(audio)
    (root / "two.m4b").write_bytes(audio)
    (root / "cover.jpg").write_bytes(image("red", (16, 16)))
    with authenticated_client(settings) as admin:
        hub = admin.app.state.cast_hub
        alice = _create_member_client(admin, "alice", [])
        with hub.database.connect(write=True) as db:
            user = db.execute("SELECT id FROM users WHERE username='alice'").fetchone()[0]
            db.execute(
                """INSERT INTO book_libraries(id,name,managed_root,created_at,updated_at)
                   VALUES ('private','Shelf',?,0,0)""",
                (str(root),),
            )
            db.execute(
                """INSERT INTO books(id,library_id,managed_dir,title,sort_title,has_audiobook,
                                     created_at,updated_at)
                   VALUES ('a_b','private','book','Book','Book',1,0,0)"""
            )
            db.execute(
                """INSERT INTO book_audiobooks(id,book_id,is_multi_file,total_duration_ms,
                                               chapter_count,total_bytes,created_at)
                   VALUES ('audio','a_b',1,30000,3,20,0)"""
            )
            db.executemany(
                """INSERT INTO book_audiobook_files(book_id,file_index,managed_path,relative_name,
                           codec,duration_ms,start_book_ms,file_size,sha256)
                   VALUES ('a_b',?,?,?,?,?,?,10,'hash')""",
                [
                    (0, "one.mp3", "one.mp3", "mp3", 10000, 0),
                    (1, "two.m4b", "two.M4B", "aac", 20000, 10000),
                ],
            )
            db.executemany(
                """INSERT INTO book_audiobook_chapters(book_id,chapter_index,file_index,title,
                       start_file_ms,end_file_ms,start_book_ms,duration_ms,hidden)
                   VALUES ('a_b',?,?,?,?,?,?,10000,?)""",
                [
                    (0, 0, "", 0, 10000, 0, 0),
                    (1, 1, "Part 1", 0, 10000, 10000, 1),
                    (2, 1, "Part 2", 10000, 20000, 20000, 0),
                ],
            )
        base = "/api/v1/books/a_b"
        stream = base + "/audiobook/files/0/stream"
        cover = base + "/cover"
        track = "book_ch_a_b_0"
        assert hub._resolve_queue_tracks("admin", [track]) == [
            {
                "track_id": track,
                "title": "Book",
                "artist": "Book",
                "album": "Book",
                "duration_ms": 10000,
                "mime_type": "audio/mpeg",
                "stream_path": stream,
                "cover_url": None,
            }
        ]
        nodes = "/api/v1/cast/nodes"
        own = alice.post(nodes, headers=HEADERS, json={"name": "Alice"}).json()
        auth = {"Authorization": f"Bearer {own['token']}"}
        node = TestClient(admin.app, headers=auth)
        with pytest.raises(HTTPException) as exc:
            hub._resolve_queue_tracks(user, [track])
        assert (exc.value.status_code, exc.value.detail) == (404, "track_not_found")
        assert admin.get(stream, headers=auth).status_code == node.head(stream).status_code == 404
        with hub.database.connect(write=True) as db:
            db.execute("INSERT INTO book_library_access VALUES ('private',?,'admin',0)", (user,))
            db.execute("""UPDATE books SET authors_json='["A","B"]',cover_path='cover.jpg'
                          WHERE id='a_b'""")
        with monkeypatch.context() as permissions:
            permissions.setitem(
                PROFILE_SCOPES, "listener", PROFILE_SCOPES["listener"] - {"books:read"}
            )
            with pytest.raises(HTTPException) as exc:
                hub._resolve_queue_tracks(user, [track])
            assert (exc.value.status_code, exc.value.detail) == (404, "track_not_found")
            assert node.get(cover).status_code == node.head(stream).status_code == 403
        first, second = hub._resolve_queue_tracks(user, ["book_ch_a_b_1", "book_ch_a_b_2"])
        assert first == {
            "track_id": "book_ch_a_b_1",
            "title": "Part 1",
            "artist": "A, B",
            "album": "Book",
            "duration_ms": 10000,
            "mime_type": "audio/mp4",
            "cover_url": cover,
            "stream_path": base + "/audiobook/files/1/stream",
            "clip_start_ms": 0,
            "clip_end_ms": 10000,
        }
        assert second == first | {
            "track_id": "book_ch_a_b_2",
            "title": "Part 2",
            "clip_start_ms": 10000,
            "clip_end_ms": 20000,
        }
        for bad in ("", "a_b", "_0", "a_b_-1", "a_b_+1", "a_b_1.0", "a_b_３", "a_b_3", "missing_0"):
            with pytest.raises(HTTPException) as exc:
                hub._resolve_queue_tracks(user, [track, "book_ch_" + bad])
            assert (exc.value.status_code, exc.value.detail) == (404, "track_not_found")
        assert node.get(cover).status_code == 200
        result = node.get(stream, headers={"Range": "bytes=2-5"})
        assert result.status_code == 206
        assert result.headers["content-range"] == "bytes 2-5/10"
        assert result.content == audio[2:6]
        head = node.head(stream, headers={"Range": "bytes=2-5"})
        assert head.status_code == 200 and head.content == b""
        assert head.headers["content-length"] == str(len(audio))
        for path in (
            base,
            base + "/audiobook",
            base + "/listening-progress",
            stream.replace("/0/", "/-1/"),
        ):
            assert node.get(path).status_code == 401
        with hub.database.connect(write=True) as db:
            db.execute("DELETE FROM book_library_access WHERE user_id=?", (user,))
        assert node.get(cover).status_code == node.get(stream).status_code == 404
        revoked = alice.delete(f"{nodes}/{own['node']['id']}", headers=HEADERS)
        assert revoked.status_code == 204
        assert admin.get(cover, headers=auth).status_code == node.head(stream).status_code == 401
        (root / "one.mp3").unlink()
        with pytest.raises(HTTPException) as exc:
            hub._resolve_queue_tracks("admin", [track])
        assert (exc.value.status_code, exc.value.detail) == (404, "track_not_found")
