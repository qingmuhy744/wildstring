"""Tests for P0 MCP enhancements: slim summaries, filters, new tools, and 422 issues."""

from __future__ import annotations

import json
import os
import shutil
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Event

import pytest
from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from mutagen.flac import FLAC
from test_assets import image, put_lyrics, put_picture
from test_mcp_http import rpc
from test_mcp_music import BASE, create_token, result, tool
from test_personal_library import HEADERS, music

from wildstring.agent_platform import AgentPlatform
from wildstring.library.repository import LibraryRepository
from wildstring.library.scanner import scan_library
from wildstring.management import Management
from wildstring.providers import Providers


def _seed_two_albums(settings):
    p1 = music(settings, "clean-1.flac", ["Alice"], ["Alice"], album="Clean Pop", number=1)
    p2 = music(settings, "clean-2.flac", ["Alice"], ["Alice"], album="Clean Pop", number=2)
    for path in (p1, p2):
        tags = FLAC(path)
        tags["date"] = "2020-01-01"
        tags.save()
        put_picture(path, image())
    put_lyrics(p1, "[00:01.00]Hello world")

    music(settings, "broken-1.flac", ["Bob"], ["Bob"], album="Broken Live", number=1)
    music(settings, "broken-2.flac", ["Bob"], ["Bob"], album="Broken Live", number=1)
    scan_library(settings)


def test_list_tasks_and_get_task_pagination_and_issue_filters(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    _seed_two_albums(settings)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read", "tasks:write"])
        service = api.app.state.agent_platform

        submitted = result(api, token, "submit_inspection", {"use_ai": False})
        service.execute_task(service.claim_task())

        listed_default = result(api, token, "list_tasks")
        assert listed_default["total"] == 1
        item = listed_default["items"][0]
        assert item["id"] == submitted["id"]
        assert "results" not in item
        assert "track_ids" not in item["parameters"]
        assert "metadata_versions" not in item["parameters"]
        assert item["counts"]["total"] == 4

        listed_full = result(api, token, "list_tasks", {"summary": False})
        assert len(listed_full["items"][0]["results"]) == 4

        grouped = result(
            api,
            token,
            "get_task",
            {
                "task_id": submitted["id"],
                "group_by_issue": True,
                "only_issues": True,
                "result_offset": 0,
                "limit": 1,
            },
        )
        assert "track_ids" not in grouped["parameters"]
        assert "metadata_versions" not in grouped["parameters"]
        assert grouped["result_total"] >= 2
        assert len(grouped["results"]) == 1
        assert grouped["has_more"] is True
        assert any(g["code"] == "track_number_conflict" for g in grouped["issue_groups"])

        by_issue = result(
            api,
            token,
            "get_task",
            {"task_id": submitted["id"], "issue": "track_number_conflict", "limit": 10},
        )
        assert by_issue["result_total"] == 2
        assert by_issue["has_more"] is False
        assert all("track_number_conflict" in r["issues"] for r in by_issue["results"])

        only_issues = result(
            api,
            token,
            "get_task",
            {"task_id": submitted["id"], "only_issues": True, "limit": 10},
        )
        assert only_issues["result_total"] == 3
        assert all(r["issues"] for r in only_issues["results"])


def test_list_drafts_summary_and_reject_draft(settings, authenticated_client, monkeypatch):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    _seed_two_albums(settings)

    with authenticated_client(settings) as api:
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        track = result(api, token, "search_tracks", {"q": "clean-1"})["items"][0]
        full_track = result(api, token, "get_track", {"track_id": track["id"]})

        draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Update comment",
                "payload": {
                    "track_id": track["id"],
                    "metadata_version": full_track["metadata_version"],
                    "overrides": {"description": "note"},
                },
            },
        )
        assert draft["status"] == "pending"

        playlist_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "playlist",
                "title": "Mix",
                "payload": {"name": "Mix", "track_ids": [track["id"]]},
            },
        )

        summary = result(api, token, "list_drafts")
        assert summary["total"] == 2
        for item in summary["items"]:
            assert {"id", "kind", "title", "status", "version", "created_at", "updated_at"} <= set(
                item
            )
            assert "payload" not in item
            assert "before" not in item
            assert "evidence" not in item
            assert "preview_digest" not in item

        full = result(api, token, "list_drafts", {"summary": False})
        assert all("payload" in item and "before" in item for item in full["items"])

        assert (
            tool(
                api,
                token,
                "reject_draft",
                {"draft_id": draft["id"], "version": draft["version"] + 1},
            ).status_code
            == 409
        )
        rejected = result(
            api,
            token,
            "reject_draft",
            {"draft_id": draft["id"], "version": draft["version"]},
        )
        assert rejected["status"] == "rejected"
        assert (
            tool(
                api,
                token,
                "apply_draft",
                {
                    "draft_id": draft["id"],
                    "version": draft["version"],
                    "idempotency_key": "reject-test-1",
                },
            ).status_code
            == 409
        )

        # Rejecting an already-applied draft returns 409 conflict.
        assert (
            api.post(
                BASE + f"/drafts/{playlist_draft['id']}/approve",
                headers=HEADERS,
                json={"version": playlist_draft["version"]},
            ).status_code
            == 200
        )
        applied_pl = result(
            api,
            token,
            "apply_draft",
            {
                "draft_id": playlist_draft["id"],
                "version": playlist_draft["version"],
                "idempotency_key": "apply-pl-1",
            },
        )
        assert applied_pl["status"] == "applied"
        assert (
            tool(
                api,
                token,
                "reject_draft",
                {"draft_id": playlist_draft["id"], "version": playlist_draft["version"]},
            ).status_code
            == 409
        )

        # Non-owner listener cannot reject owner drafts, even if given another user's draft id (404),
        # and can reject their own playlist draft.
        libs = result(api, token, "list_music_libraries")["items"]
        created = api.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "listener_reject",
                "password": "listener-secure-password-789",
                "profile": "listener",
                "library_ids": [item["id"] for item in libs],
            },
        )
        assert created.status_code == 201
        with TestClient(api.app) as listener_client:
            assert (
                listener_client.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={
                        "username": "listener_reject",
                        "password": "listener-secure-password-789",
                    },
                ).status_code
                == 200
            )
            ltoken = create_token(listener_client, ["library:read", "drafts:write"])
            own_pl = result(
                listener_client,
                ltoken,
                "create_draft",
                {
                    "kind": "playlist",
                    "title": "Listener Mix",
                    "payload": {"name": "Listener Mix", "track_ids": [track["id"]]},
                },
            )
            assert (
                tool(
                    listener_client,
                    ltoken,
                    "reject_draft",
                    {"draft_id": playlist_draft["id"], "version": playlist_draft["version"]},
                ).status_code
                == 404
            )
            own_rejected = result(
                listener_client,
                ltoken,
                "reject_draft",
                {"draft_id": own_pl["id"], "version": own_pl["version"]},
            )
            assert own_rejected["status"] == "rejected"


def test_inspect_library_only_issues_severity_and_library_summary(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    _seed_two_albums(settings)

    lyrics_calls: list[object] = []
    original_lyrics = AgentPlatform.lyrics_present

    def counted_lyrics(self, identity):
        lyrics_calls.append(identity)
        return original_lyrics(self, identity)

    monkeypatch.setattr(AgentPlatform, "lyrics_present", counted_lyrics)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read"])

        covers = result(
            api,
            token,
            "inspect_library",
            {"rules": ["missing_cover"], "only_issues": True},
        )
        assert len(lyrics_calls) == 0
        assert covers["scanned_tracks"] == 4
        assert covers["total"] == 2
        assert covers["issue_counts"] == {"missing_cover": 2}
        assert {item["album"] for item in covers["items"]} == {"Broken Live"}

        warnings = result(
            api,
            token,
            "inspect_library",
            {"severity": "warning", "only_issues": True},
        )
        assert len(lyrics_calls) == 0
        assert warnings["total"] == 2
        assert warnings["issue_counts"] == {"track_number_conflict": 2}
        assert all(item["issues"] == ["track_number_conflict"] for item in warnings["items"])

        summary = result(api, token, "get_library_summary")
        assert len(lyrics_calls) == 0
        assert summary["tracks_total"] == 4
        assert summary["albums_total"] == 2
        assert summary["artists_total"] == 2
        assert summary["missing_cover"] == 2
        assert summary["missing_release_date"] == 2
        assert summary["albums_missing_cover"] == 1
        assert summary["albums_missing_release_date"] == 1
        assert summary["issue_counts"]["track_number_conflict"] == 2
        assert summary["issue_counts"]["missing_cover"] == 2
        assert "missing_lyrics" not in summary["issue_counts"]

        lyrics_only = result(
            api,
            token,
            "inspect_library",
            {"rules": ["missing_lyrics"], "only_issues": True},
        )
        assert len(lyrics_calls) == 4
        assert lyrics_only["total"] == 3
        assert all(item["issues"] == ["missing_lyrics"] for item in lyrics_only["items"])


def test_inspect_library_and_summary_with_six_plus_real_timestamp_tracks(
    settings, authenticated_client, monkeypatch
):
    from wildstring.library import inspection

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    inspection.clear_inspection_cache()

    base_ns = 1_795_330_757_200_158_626
    for idx in range(8):
        path = music(
            settings,
            f"album-{idx + 1:02d}.flac",
            ["Alice"],
            ["Alice"],
            album="Large Timestamp Album",
            number=idx + 1,
        )
        tags = FLAC(path)
        tags["date"] = "2020-01-01"
        if idx >= 6:
            del tags["tracknumber"]
        tags.save()
        put_picture(path, image())
        put_lyrics(path, f"[00:01.00]Line {idx + 1}")
        ts = base_ns + idx * 1_000_000_001
        os.utime(path, ns=(ts, ts))
    scan_library(settings)

    try:
        with authenticated_client(settings) as api:
            token = create_token(api, ["library:read"])
            album = result(api, token, "search_albums", {"q": "Large Timestamp Album"})["items"][0]

            only_issues = result(
                api,
                token,
                "inspect_library",
                {"album_id": album["id"], "only_issues": True},
            )
            assert only_issues["scanned_tracks"] == 8
            assert only_issues["total"] == 2
            assert only_issues["issue_counts"] == {"missing_track_number": 2}
            assert len(only_issues["items"]) == 2
            assert all(item["issues"] == ["missing_track_number"] for item in only_issues["items"])

            all_tracks = result(api, token, "inspect_library", {"limit": 10})
            assert all_tracks["total"] == 8
            assert len(all_tracks["items"]) == 8

            summary = result(api, token, "get_library_summary")
            assert summary["tracks_total"] == 8
            assert summary["albums_total"] == 1
            assert summary["issue_counts"]["missing_track_number"] == 2
    finally:
        inspection.clear_inspection_cache()


def test_search_filters_and_browse_index(settings, authenticated_client, monkeypatch):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    _seed_two_albums(settings)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read"])

        alice = result(api, token, "search_artists", {"q": "Alice"})["items"][0]
        bob = result(api, token, "search_artists", {"q": "Bob"})["items"][0]

        clean_albums = result(api, token, "search_albums", {"missing_cover": False})
        assert [a["title"] for a in clean_albums["items"]] == ["Clean Pop"]
        missing_date_albums = result(api, token, "search_albums", {"missing_release_date": True})
        assert [a["title"] for a in missing_date_albums["items"]] == ["Broken Live"]
        bob_albums = result(api, token, "search_albums", {"artist_id": bob["id"]})
        assert [a["title"] for a in bob_albums["items"]] == ["Broken Live"]

        clean_album_id = clean_albums["items"][0]["id"]
        by_album = result(api, token, "search_tracks", {"album_id": clean_album_id})
        assert by_album["total"] == 2
        by_artist_missing = result(
            api,
            token,
            "search_tracks",
            {"artist_id": alice["id"], "missing_cover": False, "missing_release_date": False},
        )
        assert by_artist_missing["total"] == 2
        assert (
            result(
                api,
                token,
                "search_tracks",
                {"missing_cover": True, "missing_release_date": True},
            )["total"]
            == 2
        )

        repo = LibraryRepository(api.app.state.agent_platform.database, settings.library_dir)
        for kind in ("tracks", "albums", "artists"):
            assert repo.browse_index(kind)["total"] >= 2


def test_list_music_libraries_and_get_playlist(
    settings, authenticated_client, monkeypatch, tmp_path
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read", "personal:read"])
        empty = result(api, token, "list_music_libraries")
        assert empty == {"items": [], "total": 0}

    seed_test_music_library(settings, default_access=False, with_source=True)
    music(settings, "lib1.flac", ["A"], ["A"], album="A1")
    scan_library(settings)

    second_source = tmp_path / "lib2-source"
    second_source.mkdir()
    fixture_mp3 = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.mp3"

    with authenticated_client(settings) as api:
        first_lib = api.get("/api/v1/libraries").json()[0]
        created_lib = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Second Library", "source_roots": [str(second_source)]},
        )
        assert created_lib.status_code == 201, created_lib.text
        second_lib = created_lib.json()
        shutil.copyfile(fixture_mp3, Path(second_lib["managed_root"]) / "lib2.mp3")
        scan_library(settings.model_copy(update={"library_dir": Path(second_lib["managed_root"])}))

        owner_token = create_token(api, ["library:read", "personal:read"])
        libs = result(api, owner_token, "list_music_libraries")
        assert libs["total"] == 2
        assert {item["id"] for item in libs["items"]} == {first_lib["id"], second_lib["id"]}
        for item in libs["items"]:
            assert "root" not in item and "managed_root" not in item
            assert item["track_count"] == 1 and item["album_count"] == 1

        # Calling search_tracks across two libs without library_id still asks for selection,
        # while list_music_libraries works without library_id.
        assert tool(api, owner_token, "search_tracks", {}).status_code == 422

        # Playlist creation & get_playlist projection
        t1 = result(api, owner_token, "search_tracks", {"library_id": first_lib["id"]})["items"][0]
        created_pl = api.post(
            "/api/v1/playlists",
            headers=HEADERS,
            json={"name": "Night Drive", "kind": "manual"},
        )
        assert created_pl.status_code == 201
        pl_id = created_pl.json()["id"]
        assert (
            api.post(
                f"/api/v1/playlists/{pl_id}/tracks",
                headers=HEADERS,
                json={"version": created_pl.json()["version"], "track_ids": [t1["id"]]},
            ).status_code
            == 200
        )

        fetched = result(
            api,
            owner_token,
            "get_playlist",
            {"playlist_id": pl_id, "limit": 10, "offset": 0},
        )
        assert fetched["playlist"]["id"] == pl_id
        assert fetched["playlist"]["kind"] == "manual"
        assert fetched["playlist"]["version"] >= 2
        assert fetched["total"] == 1
        assert fetched["items"][0]["id"] == t1["id"]
        assert "path" not in fetched["items"][0]

        # Non-owner scoped to first_lib only sees first_lib and gets 404 for owner's playlist.
        u = api.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "scoped_listener",
                "password": "listener-secure-password-321",
                "profile": "listener",
                "library_ids": [first_lib["id"]],
            },
        )
        assert u.status_code == 201
        with TestClient(api.app) as other:
            assert (
                other.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={
                        "username": "scoped_listener",
                        "password": "listener-secure-password-321",
                    },
                ).status_code
                == 200
            )
            otoken = create_token(other, ["library:read", "personal:read"])
            olibs = result(other, otoken, "list_music_libraries")
            assert [item["id"] for item in olibs["items"]] == [first_lib["id"]]
            assert tool(other, otoken, "get_playlist", {"playlist_id": pl_id}).status_code == 404


def test_mcp_422_issues_passthrough_and_tool_descriptions(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read", "library:manage", "tasks:write", "drafts:write"])
        raw_token = token["Authorization"].removeprefix("Bearer ")

        # REST route preserves {"detail": "agent_invalid_input"} shape.
        rest = tool(api, token, "list_tasks", {"limit": 999})
        assert rest.status_code == 422
        assert rest.json() == {"detail": "agent_invalid_input"}

        # MCP JSON-RPC surfaces structured issues while preserving agent_invalid_input.
        mcp_res = rpc(
            api,
            raw_token,
            "tools/call",
            {"name": "list_tasks", "arguments": {"limit": 999}},
        )
        assert mcp_res.status_code == 200
        res_body = mcp_res.json()["result"]
        assert res_body["isError"] is True
        assert "agent_invalid_input" in res_body["content"][0]["text"]
        structured = json.loads(res_body["content"][0]["text"])
        assert structured["error"] == "agent_invalid_input"
        assert structured["issues"] and structured["issues"][0]["field"] == "limit"
        assert res_body["structuredContent"] == structured

        catalog = {
            item["name"]: item["description"]
            for item in rpc(api, raw_token, "tools/list").json()["result"]["tools"]
        }
        assert "get_cover_candidates" in catalog["request_metadata_refresh"]
        assert "request_metadata_refresh" in catalog["get_cover_candidates"]
        assert "get_application_policy" in catalog["create_draft"]


def test_playlist_patch_draft_preserves_hidden_tracks_and_reverts(
    settings, authenticated_client, monkeypatch, tmp_path
):

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)
    seed_test_music_library(settings, default_access=False, with_source=True)
    music(settings, "p-one.flac", ["A"], ["A"], album="Mix", number=1)
    music(settings, "p-two.flac", ["A"], ["A"], album="Mix", number=2)
    music(settings, "p-three.flac", ["A"], ["A"], album="Mix", number=3)
    scan_library(settings)

    lib2_source = tmp_path / "pl-lib2-src"
    lib2_source.mkdir()
    fixture_mp3 = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.mp3"

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        lib1_id = api.get("/api/v1/libraries").json()[0]["id"]
        lib2 = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Hidden PL Lib", "source_roots": [str(lib2_source)]},
        ).json()
        shutil.copyfile(fixture_mp3, Path(lib2["managed_root"]) / "hidden.mp3")
        scan_library(settings.model_copy(update={"library_dir": Path(lib2["managed_root"])}))

        owner_tok = create_token(
            api, ["library:read", "personal:read", "drafts:write", "drafts:apply"]
        )
        t1, t2, t3 = [
            item["id"]
            for item in sorted(
                result(api, owner_tok, "search_tracks", {"library_id": lib1_id})["items"],
                key=lambda r: r["title"],
            )
        ]
        t_hidden = result(api, owner_tok, "search_tracks", {"library_id": lib2["id"]})["items"][0][
            "id"
        ]

        # Create a scoped listener who sees ONLY lib1_id
        assert (
            api.post(
                "/api/v1/manage/users",
                headers=HEADERS,
                json={
                    "username": "pl_patch_user",
                    "password": "patch-password-123",
                    "profile": "listener",
                    "library_ids": [lib1_id],
                },
            ).status_code
            == 201
        )
        with TestClient(api.app) as scoped:
            assert (
                scoped.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={"username": "pl_patch_user", "password": "patch-password-123"},
                ).status_code
                == 200
            )
            stoken = create_token(
                scoped, ["library:read", "personal:read", "drafts:write", "drafts:apply"]
            )
            # Enable automatic playlist application
            assert (
                scoped.put(
                    BASE + "/application-policy",
                    headers=HEADERS,
                    json={"mode": "automatic", "kinds": ["playlist"], "version": 1},
                ).status_code
                == 200
            )
            with service.database.connect() as db:
                uid = db.execute("SELECT id FROM users WHERE username='pl_patch_user'").fetchone()[
                    0
                ]
            with service.database.connect(write=True) as db:
                pid = "patch-pl-1"
                db.execute(
                    "INSERT INTO playlists(id,library_id,name,kind,created_at,updated_at,user_id) VALUES (?,NULL,'Before Mix','manual','2026-01-01','2026-01-01',?)",
                    (pid, uid),
                )
                for idx, tid in enumerate([t1, t_hidden, t2]):
                    db.execute("INSERT INTO playlist_tracks VALUES (?,?,?)", (pid, tid, idx))

            # Validation errors
            for bad_payload in (
                {
                    "operation": "patch",
                    "playlist_id": pid,
                    "playlist_version": 1,
                    "track_ids": [t2],
                    "add_track_ids": [t3],
                },
                {"operation": "patch", "name": "Missing Target"},
                {"operation": "patch", "playlist_id": pid, "playlist_version": 1},
                {
                    "operation": "patch",
                    "playlist_id": pid,
                    "playlist_version": 1,
                    "add_track_ids": [t3, t3],
                },
                {
                    "operation": "patch",
                    "playlist_id": pid,
                    "playlist_version": 1,
                    "add_track_ids": [t3],
                    "remove_track_ids": [t3],
                },
            ):
                assert (
                    tool(
                        scoped,
                        stoken,
                        "create_draft",
                        {"kind": "playlist", "title": "Bad", "payload": bad_payload},
                    ).status_code
                    == 422
                )
            # Removing hidden or non-member track returns 404
            for missing_id in (t_hidden, t3):
                assert (
                    tool(
                        scoped,
                        stoken,
                        "create_draft",
                        {
                            "kind": "playlist",
                            "title": "Missing",
                            "payload": {
                                "operation": "patch",
                                "playlist_id": pid,
                                "playlist_version": 1,
                                "remove_track_ids": [missing_id],
                            },
                        },
                    ).status_code
                    == 404
                )

            # No-op patch rejected with 422
            assert (
                tool(
                    scoped,
                    stoken,
                    "create_draft",
                    {
                        "kind": "playlist",
                        "title": "Noop",
                        "payload": {
                            "operation": "patch",
                            "playlist_id": pid,
                            "playlist_version": 1,
                            "add_track_ids": [t1],
                        },
                    },
                ).status_code
                == 422
            )

            # Physical 5000 limit enforced on patch (including hidden members)
            big_pid = "patch-pl-full"
            with service.database.connect(write=True) as db:
                db.execute("PRAGMA foreign_keys = OFF")
                db.execute(
                    "INSERT INTO playlists(id,library_id,name,kind,created_at,updated_at,user_id) VALUES (?,NULL,'Full Mix','manual','2026-01-01','2026-01-01',?)",
                    (big_pid, uid),
                )
                db.executemany(
                    "INSERT INTO playlist_tracks VALUES (?,?,?)",
                    [(big_pid, f"synthetic-{i}", i) for i in range(5000)],
                )
            assert (
                tool(
                    scoped,
                    stoken,
                    "create_draft",
                    {
                        "kind": "playlist",
                        "title": "Over 5000 limit",
                        "payload": {
                            "operation": "patch",
                            "playlist_id": big_pid,
                            "playlist_version": 1,
                            "add_track_ids": [t3],
                        },
                    },
                ).status_code
                == 422
            )

            # Valid patch draft -> auto-applied -> preserves t_hidden, removes t1, keeps t2, appends t3
            patched = result(
                scoped,
                stoken,
                "create_draft",
                {
                    "kind": "playlist",
                    "title": "Rename and patch mix",
                    "payload": {
                        "operation": "patch",
                        "playlist_id": pid,
                        "playlist_version": 1,
                        "name": "After Mix",
                        "add_track_ids": [t3],
                        "remove_track_ids": [t1],
                    },
                },
            )
            assert patched["status"] == "applied"
            assert "payload" not in patched and "before" not in patched
            full_patched = result(scoped, stoken, "get_draft", {"draft_id": patched["id"]})
            assert full_patched["before"] == {
                "name": "Before Mix",
                "track_count": 2,
                "operation": "patch",
            }
            assert patched["revertible"] is True
            with service.database.connect() as db:
                prow = db.execute(
                    "SELECT name, version FROM playlists WHERE id=?", (pid,)
                ).fetchone()
                physical_after = [
                    r[0]
                    for r in db.execute(
                        "SELECT track_id FROM playlist_tracks WHERE playlist_id=? ORDER BY position",
                        (pid,),
                    ).fetchall()
                ]
            assert prow["name"] == "After Mix" and prow["version"] == 2
            assert physical_after == [t_hidden, t2, t3]

            # Revert via MCP revert_draft restores original name and exact physical list incl. t_hidden
            reverted = result(
                scoped,
                stoken,
                "revert_draft",
                {"draft_id": patched["id"], "version": patched["version"]},
            )
            assert reverted["status"] == "reverted"
            with service.database.connect() as db:
                prow_rev = db.execute(
                    "SELECT name, version FROM playlists WHERE id=?", (pid,)
                ).fetchone()
                physical_rev = [
                    r[0]
                    for r in db.execute(
                        "SELECT track_id FROM playlist_tracks WHERE playlist_id=? ORDER BY position",
                        (pid,),
                    ).fetchall()
                ]
            assert prow_rev["name"] == "Before Mix" and prow_rev["version"] == 3
            assert physical_rev == [t1, t_hidden, t2]


def test_inspection_index_lru_cache_hits_and_invalidates(
    settings, authenticated_client, monkeypatch
):
    from wildstring.library import inspection
    from wildstring.library.edits import MetadataEditor, MetadataUpdate, Overrides

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    _seed_two_albums(settings)
    inspection.clear_inspection_cache()

    builds = 0
    orig_init = inspection.InspectionIndex.__init__

    def counted_init(self, *args, **kwargs):
        nonlocal builds
        builds += 1
        return orig_init(self, *args, **kwargs)

    monkeypatch.setattr(inspection.InspectionIndex, "__init__", counted_init)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read"])
        result(api, token, "inspect_library", {"limit": 2, "offset": 0})
        result(api, token, "inspect_library", {"limit": 2, "offset": 2})
        result(api, token, "get_library_summary")
        assert builds == 1

        # Edit track metadata -> version fingerprint changes -> rebuilds once on next call
        track = result(api, token, "search_tracks", {"limit": 1})["items"][0]
        editor = MetadataEditor(api.app.state.agent_platform.repository)
        editor.save(
            track["id"], MetadataUpdate(version=1, overrides=Overrides(album="Cache Broken"))
        )
        result(api, token, "inspect_library", {"limit": 2, "offset": 0})
        assert builds == 2


def test_summary_sql_projection_and_submit_inspection_scope_library(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    _seed_two_albums(settings)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read", "drafts:write", "drafts:apply", "tasks:write"])
        service = api.app.state.agent_platform
        assert (
            api.put(
                BASE + "/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["playlist"], "version": 1},
            ).status_code
            == 200
        )
        track = result(api, token, "search_tracks")["items"][0]
        pl_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "playlist",
                "title": "Summary SQL Check",
                "payload": {"name": "Summary SQL Check", "track_ids": [track["id"]]},
            },
        )
        assert pl_draft["status"] == "applied"
        listed = result(api, token, "list_drafts", {"summary": True})
        summary_row = next(item for item in listed["items"] if item["id"] == pl_draft["id"])
        assert summary_row["revertible"] is True
        assert "payload" not in summary_row and "before" not in summary_row
        assert "revert_values" not in json.dumps(summary_row)

        # submit_inspection supports scope='library' with all available tracks beyond max_tracks=1
        submitted = result(
            api,
            token,
            "submit_inspection",
            {"scope": "library", "max_tracks": 1, "use_ai": False},
        )
        service.execute_task(service.claim_task())
        detail = result(api, token, "get_task", {"task_id": submitted["id"]})
        assert detail["counts"]["total"] == 4


def test_cover_reuse_same_album_preview_apply_and_revert(
    settings, authenticated_client, monkeypatch, tmp_path
):
    from wildstring.library.scope import library_context

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)
    seed_test_music_library(settings, default_access=False, with_source=True)
    p1 = music(settings, "reuse-1.flac", ["Band"], ["Band"], album="Reuse Album", number=1)
    put_picture(p1, image((35, 110, 175)))
    music(settings, "reuse-2.flac", ["Band"], ["Band"], album="Reuse Album", number=2)
    music(settings, "reuse-3.flac", ["Band"], ["Band"], album="Reuse Album", number=3)
    music(settings, "other-album.flac", ["Band"], ["Band"], album="Other Album", number=1)
    scan_library(settings)

    lib2_source = tmp_path / "cover-lib2-src"
    lib2_source.mkdir()

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        lib1_id = api.get("/api/v1/libraries").json()[0]["id"]
        lib2 = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Cover Lib 2", "source_roots": [str(lib2_source)]},
        ).json()
        lib2_root = settings.model_copy(update={"library_dir": Path(lib2["managed_root"])})
        music(lib2_root, "lib2-track.flac", ["Other"], ["Other"], album="Lib2 Album")
        scan_library(lib2_root)

        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        tracks = {
            t["title"]: t
            for t in result(api, token, "search_tracks", {"library_id": lib1_id})["items"]
        }
        r1 = tracks["reuse-1.flac"]
        r2 = tracks["reuse-2.flac"]
        r3 = tracks["reuse-3.flac"]
        other = tracks["other-album.flac"]

        # Reject invalid combinations and missing/cross-album/no-cover edge cases
        assert (
            tool(
                api,
                token,
                "create_draft",
                {
                    "kind": "cover",
                    "title": "Mixed",
                    "library_id": lib1_id,
                    "payload": {
                        "suggestion_id": "s1",
                        "metadata_version": 1,
                        "source_track_id": r1["id"],
                        "source_metadata_version": 1,
                        "targets": [{"track_id": r2["id"], "metadata_version": 1}],
                    },
                },
            ).status_code
            == 422
        )
        assert (
            tool(
                api,
                token,
                "create_draft",
                {
                    "kind": "cover",
                    "title": "Missing targets",
                    "library_id": lib1_id,
                    "payload": {"source_track_id": r1["id"], "source_metadata_version": 1},
                },
            ).status_code
            == 422
        )
        self_target = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Self target",
                "library_id": lib1_id,
                "payload": {
                    "source_track_id": r1["id"],
                    "source_metadata_version": 1,
                    "targets": [{"track_id": r1["id"], "metadata_version": 1}],
                },
            },
        )
        assert (
            self_target.status_code == 422
            and self_target.json()["detail"] == "invalid_cover_targets"
        )
        server_owned = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Forged sha",
                "library_id": lib1_id,
                "payload": {
                    "source_track_id": r1["id"],
                    "source_metadata_version": 1,
                    "targets": [{"track_id": r2["id"], "metadata_version": 1}],
                    "image_sha256": "a" * 64,
                },
            },
        )
        assert (
            server_owned.status_code == 422
            and server_owned.json()["detail"] == "cover_snapshot_server_owned"
        )
        no_own = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Target lacks own cover",
                "library_id": lib1_id,
                "payload": {
                    "source_track_id": r2["id"],
                    "source_metadata_version": 1,
                    "targets": [{"track_id": r3["id"], "metadata_version": 1}],
                },
            },
        )
        assert no_own.status_code == 409 and no_own.json()["detail"] == "source_track_has_no_cover"
        cross_album = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Cross album",
                "library_id": lib1_id,
                "payload": {
                    "source_track_id": r1["id"],
                    "source_metadata_version": 1,
                    "targets": [{"track_id": other["id"], "metadata_version": 1}],
                },
            },
        )
        assert (
            cross_album.status_code == 409
            and cross_album.json()["detail"] == "album_membership_changed"
        )

        # Valid same-album cover reuse created WITHOUT passing library_id (inferred from source_track_id)
        draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Reuse Album Cover",
                "payload": {
                    "source_track_id": r1["id"],
                    "source_metadata_version": 1,
                    "targets": [
                        {"track_id": r2["id"], "metadata_version": 1},
                        {"track_id": r3["id"], "metadata_version": 1},
                    ],
                },
            },
        )
        assert draft["status"] == "pending"
        assert draft["preview_digest"]
        assert draft["track_count"] == 2
        assert "payload" not in draft and "before" not in draft
        full_draft = result(api, token, "get_draft", {"draft_id": draft["id"]})
        assert full_draft["before"]["provider"] == "album_track"
        assert full_draft["before"]["source_url"] is None
        assert full_draft["before"]["source_track_id"] == r1["id"]
        assert [item["track_id"] for item in full_draft["before"]["items"]] == [
            r2["id"],
            r3["id"],
        ]
        preview = api.get(BASE + f"/drafts/{draft['id']}/cover-preview", headers=HEADERS)
        assert preview.status_code == 200 and preview.headers["content-type"] == "image/jpeg"

        combined = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata_batch",
                "title": "Combined metadata and cover",
                "payload": {
                    "cover_draft_id": draft["id"],
                    "items": [
                        {
                            "track_id": track["id"],
                            "metadata_version": 1,
                            "overrides": {"tags": ["label"]},
                        }
                        for track in (r1, r2)
                    ],
                },
            },
        )
        assert combined["status"] == "pending" and combined["track_count"] == 3
        listed = result(api, token, "list_drafts", {"status": "pending"})["items"]
        assert {item["id"]: item["track_count"] for item in listed} == {
            draft["id"]: 2,
            combined["id"]: 3,
        }

        # If source track cover is replaced before apply, apply must fail with 409 cover_candidate_changed
        with library_context("admin", lib1_id):
            from wildstring.library.artwork import CoverSelections

            sel = CoverSelections(api.app.state.providers)
            alt_sha = sel.store(image((200, 30, 30)))
            with service.database.connect(write=True) as db:
                db.execute(
                    "INSERT INTO artwork_choices(track_id,filename,source_url,mode) VALUES (?,?,?,?)",
                    (r1["id"], alt_sha, "upload", "chosen"),
                )
        stale_apply = api.post(
            BASE + f"/drafts/{draft['id']}/accept",
            headers=HEADERS,
            json={
                "version": draft["version"],
                "idempotency_key": "reuse-stale",
                "preview_digest": draft["preview_digest"],
            },
        )
        assert (
            stale_apply.status_code == 409
            and stale_apply.json()["detail"] == "cover_candidate_changed"
        )

        # Create a fresh draft using the new uploaded cover on r1 and accept atomically
        fresh = result(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Reuse Uploaded Album Cover",
                "payload": {
                    "source_track_id": r1["id"],
                    "source_metadata_version": 1,
                    "targets": [
                        {"track_id": r2["id"], "metadata_version": 1},
                        {"track_id": r3["id"], "metadata_version": 1},
                    ],
                },
            },
        )
        applied = api.post(
            BASE + f"/drafts/{fresh['id']}/accept",
            headers=HEADERS,
            json={
                "version": fresh["version"],
                "idempotency_key": "reuse-apply-1",
                "preview_digest": fresh["preview_digest"],
            },
        )
        assert applied.status_code == 200, applied.text
        app_data = applied.json()
        assert app_data["status"] == "applied"
        assert app_data["revertible"] is True
        assert app_data["result"]["track_ids"] == [r2["id"], r3["id"]]
        with service.database.connect() as db:
            for tid in (r2["id"], r3["id"]):
                trow = db.execute("SELECT has_cover FROM tracks WHERE id=?", (tid,)).fetchone()
                crow = db.execute(
                    "SELECT filename,source_url FROM artwork_choices WHERE track_id=?", (tid,)
                ).fetchone()
                assert trow["has_cover"] == 1
                assert crow["filename"] == alt_sha and crow["source_url"] is None

        # MCP revert_draft reverts both targets back to has_cover=0 and removes choices
        reverted = result(
            api,
            token,
            "revert_draft",
            {
                "draft_id": app_data["id"],
                "version": app_data["version"],
                "library_id": lib1_id,
            },
        )
        assert reverted["status"] == "reverted"
        with service.database.connect() as db:
            for tid in (r2["id"], r3["id"]):
                assert (
                    db.execute("SELECT has_cover FROM tracks WHERE id=?", (tid,)).fetchone()[0] == 0
                )
                assert (
                    db.execute("SELECT 1 FROM artwork_choices WHERE track_id=?", (tid,)).fetchone()
                    is None
                )


def test_list_drafts_summary_compacts_batch_results_and_preserves_details(
    settings, authenticated_client, monkeypatch
):
    from wildstring.library.scope import library_context

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    seed_test_music_library(settings, default_access=False, with_source=True)
    p1 = music(settings, "batch-cover-1.flac", ["Band"], ["Band"], album="Batch Album", number=1)
    put_picture(p1, image((40, 120, 180)))
    music(settings, "batch-cover-2.flac", ["Band"], ["Band"], album="Batch Album", number=2)
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        lib_id = service.repository.library_id()
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        assert (
            api.put(
                BASE + "/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["metadata_batch", "cover"], "version": 1},
            ).status_code
            == 200
        )
        with library_context("admin", lib_id):
            tracks = result(api, token, "search_tracks", {"limit": 10})["items"]
            t1, t2 = tracks[0], tracks[1]
            meta_draft = result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata_batch",
                    "title": "Batch metadata normalize",
                    "payload": {
                        "items": [
                            {
                                "track_id": t1["id"],
                                "metadata_version": 1,
                                "overrides": {"release_date": "2021-05-01"},
                            },
                            {
                                "track_id": t2["id"],
                                "metadata_version": 1,
                                "overrides": {"release_date": "2021-05-01"},
                            },
                        ]
                    },
                },
            )
            assert meta_draft["status"] == "applied"
            assert meta_draft["result"]["track_count"] == 2
            assert "track_ids" not in meta_draft["result"]
            assert "payload" not in meta_draft and "before" not in meta_draft

            src = next(t for t in tracks if t["title"] == "batch-cover-1.flac")
            dst = next(t for t in tracks if t["title"] == "batch-cover-2.flac")
            cover_draft = result(
                api,
                token,
                "create_draft",
                {
                    "kind": "cover",
                    "title": "Copy cover to sibling",
                    "payload": {
                        "source_track_id": src["id"],
                        "source_metadata_version": 2,
                        "targets": [{"track_id": dst["id"], "metadata_version": 2}],
                    },
                },
            )
            assert cover_draft["status"] == "applied"

        listed_summary = result(api, token, "list_drafts")
        by_id = {item["id"]: item for item in listed_summary["items"]}

        meta_sum = by_id[meta_draft["id"]]
        assert "payload" not in meta_sum and "before" not in meta_sum
        assert meta_sum["result"]["track_count"] == 2
        assert meta_sum["result"]["application_mode"] == "automatic"
        assert "track_ids" not in meta_sum["result"]
        assert "metadata_versions" not in meta_sum["result"]

        cover_sum = by_id[cover_draft["id"]]
        assert cover_sum["result"]["track_count"] == 1
        assert cover_sum["result"]["track_id"] == dst["id"]
        assert cover_sum["result"]["image_sha256"]
        assert cover_sum["result"]["metadata_version"] == 3
        assert "track_ids" not in cover_sum["result"]

        # Full detail remains intact via get_draft, list_drafts(summary=False), and REST GET /drafts.
        full_list = result(api, token, "list_drafts", {"summary": False})
        full_meta = next(item for item in full_list["items"] if item["id"] == meta_draft["id"])
        assert full_meta["result"]["track_ids"] == [t1["id"], t2["id"]]
        assert full_meta["result"]["metadata_versions"] == {t1["id"]: 2, t2["id"]: 2}

        got_meta = result(api, token, "get_draft", {"draft_id": meta_draft["id"]})
        assert got_meta["result"]["track_ids"] == [t1["id"], t2["id"]]
        assert got_meta["result"]["metadata_versions"] == {t1["id"]: 2, t2["id"]: 2}

        rest_list = api.get(BASE + "/drafts", headers=HEADERS).json()
        rest_meta = next(item for item in rest_list["items"] if item["id"] == meta_draft["id"])
        assert rest_meta["result"]["track_ids"] == [t1["id"], t2["id"]]


def test_draft_result_summary_unit_matrix():
    from wildstring.agent_platform import Core

    # 200+ track metadata_batch shrinks >10 KB down to <120 bytes.
    ids = [f"t{i:032x}" for i in range(220)]
    full_meta = {
        "track_ids": ids,
        "metadata_versions": dict.fromkeys(ids, 2),
        "application_mode": "automatic",
        "policy_version": 3,
    }
    assert len(json.dumps(full_meta)) > 10_000
    compact_meta = Core.draft_result_summary(full_meta)
    assert compact_meta == {
        "application_mode": "automatic",
        "policy_version": 3,
        "track_count": 220,
    }
    assert len(json.dumps(compact_meta)) < 120

    # lyrics_batch
    assert Core.draft_result_summary(
        {
            "scan_id": "scan-1",
            "track_ids": ["t1", "t2", "t3"],
            "versions": {"t1": 2, "t2": 2, "t3": 2},
            "application_mode": "manual",
        }
    ) == {"scan_id": "scan-1", "application_mode": "manual", "track_count": 3}

    # book_curation_batch and book_curation
    assert Core.draft_result_summary(
        {
            "book_ids": ["b1", "b2"],
            "library_ids": ["lib-1"],
            "superseded_draft_ids": ["d-old-1", "d-old-2"],
            "application_mode": "manual",
        }
    ) == {
        "application_mode": "manual",
        "book_count": 2,
        "library_count": 1,
        "superseded_count": 2,
    }
    assert Core.draft_result_summary(
        {
            "book_id": "b1",
            "library_id": "lib-1",
            "superseded_draft_ids": ["d-old"],
            "application_mode": "automatic",
        }
    ) == {
        "book_id": "b1",
        "library_id": "lib-1",
        "application_mode": "automatic",
        "superseded_count": 1,
    }

    # book_rule
    assert Core.draft_result_summary(
        {
            "rules": {"series_aliases": {"a": "b"}, "noise_words": ["x"]},
            "library_id": "lib-1",
            "version": 4,
            "updated_at": 123.0,
            "applied_count": 5,
            "skipped": {"locked_protected": 1, "sidecar_protected": 0},
            "superseded_draft_ids": ["r-old"],
            "application_mode": "manual",
        }
    ) == {
        "library_id": "lib-1",
        "version": 4,
        "updated_at": 123.0,
        "applied_count": 5,
        "skipped": {"locked_protected": 1, "sidecar_protected": 0},
        "application_mode": "manual",
        "superseded_count": 1,
    }

    # Single-object, diagnostic, and null results stay intact
    for passthrough in (
        None,
        {"automatic_error": "draft_approval_required"},
        {"reason": "book_state_changed", "superseded_by": "d1"},
        {"track_id": "t1", "metadata_version": 2, "application_mode": "manual"},
        {"playlist_id": "p1", "application_mode": "automatic", "policy_version": 1},
        {"item_id": "i1", "version": 2, "state": "approved", "application_mode": "manual"},
    ):
        assert Core.draft_result_summary(passthrough) == passthrough


def test_draft_write_tools_return_compact_summary_by_default_and_preserve_opt_out(
    settings, authenticated_client, monkeypatch, tmp_path
):
    from test_bookshelf import create_library
    from test_multiple_libraries import HEADERS as MULTI_HEADERS

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    seed_test_music_library(settings, default_access=False, with_source=True)
    music(settings, "summary-1.flac", ["Band"], ["Band"], album="Summary Album", number=1)
    music(settings, "summary-2.flac", ["Band"], ["Band"], album="Summary Album", number=2)
    scan_library(settings)

    book_src = tmp_path / "book-source" / "Novel"
    book_src.mkdir(parents=True)
    fixture_mp3 = Path(__file__).parents[2] / "tests/fixtures/audio/playback.mp3"
    shutil.copyfile(fixture_mp3, book_src / "01.mp3")
    sequel_src = book_src.with_name("Sequel")
    sequel_src.mkdir()
    shutil.copyfile(fixture_mp3, sequel_src / "01.mp3")

    with authenticated_client(settings) as api:
        token = create_token(
            api,
            ["library:read", "library:manage", "personal:read", "drafts:write", "drafts:apply"],
        )
        bearer = token["Authorization"][7:]
        tracks = result(api, token, "search_tracks", {"limit": 10})["items"]
        t1, t2 = tracks[0], tracks[1]

        # 1. Pending create_draft via /mcp defaults to compact summary (omits payload/before/evidence, keeps preview_digest).
        pending_rpc = rpc(
            api,
            bearer,
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "metadata_batch",
                    "title": "Compact pending draft",
                    "evidence": [{"source": "MusicBrainz", "summary": "Verified release date"}],
                    "payload": {
                        "items": [
                            {
                                "track_id": t1["id"],
                                "metadata_version": 1,
                                "overrides": {"release_date": "2020-01-01"},
                            },
                            {
                                "track_id": t2["id"],
                                "metadata_version": 1,
                                "overrides": {"release_date": "2020-01-01"},
                            },
                        ]
                    },
                },
            },
        ).json()["result"]
        assert not pending_rpc.get("isError")
        compact_pending = pending_rpc["structuredContent"]["result"]
        assert compact_pending["status"] == "pending"
        assert compact_pending["preview_digest"]
        assert compact_pending["track_count"] == 2 and compact_pending["result"] is None
        assert "payload" not in compact_pending
        assert "before" not in compact_pending
        assert "evidence" not in compact_pending
        assert len(json.dumps(compact_pending, ensure_ascii=False)) < 600
        listed = result(api, token, "list_drafts", {"status": "pending"})["items"][0]
        assert listed["id"] == compact_pending["id"] and listed["track_count"] == 2

        # Non-boolean summary is rejected cleanly (422).
        assert (
            tool(
                api,
                token,
                "create_draft",
                {
                    "kind": "playlist",
                    "title": "Bad summary",
                    "summary": "true",
                    "payload": {"name": "Bad", "track_ids": [t1["id"]]},
                },
            ).status_code
            == 422
        )

        # reject_draft compact default vs summary=False
        rejected_compact = result(
            api,
            token,
            "reject_draft",
            {"draft_id": compact_pending["id"], "version": compact_pending["version"]},
        )
        assert rejected_compact["status"] == "rejected"
        assert "payload" not in rejected_compact and "before" not in rejected_compact

        pending_full = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Full opt-out metadata",
                "evidence": [{"source": "User", "summary": "Manual note"}],
                "summary": False,
                "payload": {
                    "track_id": t1["id"],
                    "metadata_version": 1,
                    "overrides": {"genres": ["Pop"]},
                },
            },
        )
        assert pending_full["payload"]["track_id"] == t1["id"]
        assert pending_full["before"]["title"] == t1["title"]
        assert pending_full["evidence"][0]["source"] == "User"

        rejected_full = result(
            api,
            token,
            "reject_draft",
            {
                "draft_id": pending_full["id"],
                "version": pending_full["version"],
                "summary": False,
            },
        )
        assert rejected_full["status"] == "rejected"
        assert rejected_full["payload"]["track_id"] == t1["id"]
        assert rejected_full["before"]["title"] == t1["title"]

        # REST POST /drafts remains unchanged and returns full payload + before.
        rest_created = api.post(
            BASE + "/drafts",
            headers=HEADERS,
            json={
                "kind": "playlist",
                "title": "REST playlist",
                "payload": {"name": "REST Mix", "track_ids": [t1["id"]]},
            },
        )
        assert rest_created.status_code == 200
        rest_draft = rest_created.json()
        assert rest_draft["payload"]["name"] == "REST Mix"
        assert rest_draft["before"] == {}
        with api.app.state.agent_platform.database.connect() as db:
            row = db.execute(
                "SELECT creation_key, creation_fingerprint FROM agent_drafts WHERE id=?",
                (rest_draft["id"],),
            ).fetchone()
            assert row["creation_key"] is None
            assert len(row["creation_fingerprint"]) == 64

        # apply_draft compact default + idempotent replay vs summary=False
        assert (
            api.post(
                BASE + f"/drafts/{rest_draft['id']}/approve",
                headers=HEADERS,
                json={"version": rest_draft["version"]},
            ).status_code
            == 200
        )
        apply_args = {
            "draft_id": rest_draft["id"],
            "version": rest_draft["version"],
            "idempotency_key": "apply-summary-check",
        }
        applied_compact = result(api, token, "apply_draft", apply_args)
        assert applied_compact["status"] == "applied"
        assert "payload" not in applied_compact and "before" not in applied_compact
        assert result(api, token, "apply_draft", apply_args) == applied_compact
        applied_full = result(api, token, "apply_draft", apply_args | {"summary": False})
        assert applied_full["payload"]["name"] == "REST Mix"
        assert applied_full["before"] == {}

        # Auto-applied metadata_batch -> compact summary -> revert_draft compact vs summary=False
        assert (
            api.put(
                BASE + "/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["metadata_batch"], "version": 1},
            ).status_code
            == 200
        )
        auto_batch = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata_batch",
                "title": "Auto compact batch",
                "payload": {
                    "items": [
                        {
                            "track_id": t1["id"],
                            "metadata_version": 1,
                            "overrides": {"tags": ["经典"]},
                        },
                        {
                            "track_id": t2["id"],
                            "metadata_version": 1,
                            "overrides": {"tags": ["经典"]},
                        },
                    ]
                },
            },
        )
        assert auto_batch["status"] == "applied"
        assert auto_batch["revertible"] is True
        assert "payload" not in auto_batch and "before" not in auto_batch
        assert auto_batch["result"]["track_count"] == 2
        assert "track_ids" not in auto_batch["result"]
        assert "metadata_versions" not in auto_batch["result"]

        reverted_compact = result(
            api,
            token,
            "revert_draft",
            {"draft_id": auto_batch["id"], "version": auto_batch["version"]},
        )
        assert reverted_compact["status"] == "reverted"
        assert "payload" not in reverted_compact and "before" not in reverted_compact

        # Verify summary=False on revert_draft returns full details too.
        auto_meta2 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata_batch",
                "title": "Second batch for revert full",
                "payload": {
                    "items": [
                        {
                            "track_id": t1["id"],
                            "metadata_version": 3,
                            "overrides": {"tags": ["怀旧"]},
                        }
                    ]
                },
            },
        )
        reverted_full = result(
            api,
            token,
            "revert_draft",
            {
                "draft_id": auto_meta2["id"],
                "version": auto_meta2["version"],
                "summary": False,
            },
        )
        assert reverted_full["status"] == "reverted"
        assert reverted_full["payload"]["items"][0]["track_id"] == t1["id"]

        # Book curation early branch in execute_tool: summary=True default vs summary=False vs invalid.
        lib = create_library(api, "Compact Book Shelf", source_roots=[str(book_src.parent)])
        assert (
            api.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=MULTI_HEADERS).status_code
            == 200
        )
        book, sequel = api.get("/api/v1/books").json()["items"]
        detail = result(api, token, "get_book_detail", {"book_id": book["id"]})
        assert (
            tool(
                api,
                token,
                "create_draft",
                {
                    "kind": "book_curation",
                    "title": "Invalid book summary",
                    "summary": 1,
                    "payload": {
                        "book_id": book["id"],
                        "state_digest": detail["state_digest"],
                        "metadata": {"series_name": "Series A"},
                    },
                },
            ).status_code
            == 422
        )
        book_compact = result(
            api,
            token,
            "create_draft",
            {
                "kind": "book_curation",
                "title": "Compact book draft",
                "payload": {
                    "book_id": book["id"],
                    "state_digest": detail["state_digest"],
                    "metadata": {"series_name": "Series A"},
                },
            },
        )
        assert book_compact["status"] == "pending"
        assert book_compact["preview_digest"]
        assert "payload" not in book_compact and "before" not in book_compact

        book_full = result(
            api,
            token,
            "create_draft",
            {
                "kind": "book_curation",
                "title": "Full book draft",
                "summary": False,
                "payload": {
                    "book_id": book["id"],
                    "state_digest": detail["state_digest"],
                    "metadata": {"series_name": "Series B"},
                },
            },
        )
        assert book_full["payload"]["metadata"]["series_name"] == "Series B"
        assert "metadata" in book_full["before"]

        sequel_detail = result(api, token, "get_book_detail", {"book_id": sequel["id"]})
        batch_args = {
            "kind": "book_curation_batch",
            "title": "Align the series",
            "idempotency_key": "compact-book-batch",
            "payload": {
                "items": [
                    {
                        "book_id": item["id"],
                        "state_digest": current["state_digest"],
                        "metadata": {"series_name": "Series A"},
                    }
                    for item, current in ((book, detail), (sequel, sequel_detail))
                ]
            },
        }
        batch_rpc = rpc(
            api, bearer, "tools/call", {"name": "create_draft", "arguments": batch_args}
        ).json()["result"]
        assert not batch_rpc.get("isError"), batch_rpc
        batch = batch_rpc["structuredContent"]["result"]
        assert batch["status"] == "pending" and batch["result"] is None
        assert batch["preview_digest"] and batch["book_count"] == 2
        assert "payload" not in batch and "before" not in batch and "evidence" not in batch
        batch_full = result(api, token, "create_draft", batch_args | {"summary": False})
        assert batch_full["id"] == batch["id"]
        assert [item["book_id"] for item in batch_full["payload"]["items"]] == [
            book["id"],
            sequel["id"],
        ]
        listed_batch = next(
            item
            for item in result(api, token, "list_drafts", {"status": "pending"})["items"]
            if item["id"] == batch["id"]
        )
        assert listed_batch["book_count"] == 2 and listed_batch["result"] is None


def test_metadata_batch_shared_overrides_expansion_precedence_and_revert(
    settings, authenticated_client, monkeypatch
):
    from wildstring.library.scope import library_context

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    lib_id = seed_test_music_library(settings, default_access=False, with_source=True)
    music(settings, "shared-1.flac", ["许嵩"], ["许嵩"], album="自定义专辑", number=1)
    music(settings, "shared-2.flac", ["许嵩"], ["许嵩"], album="自定义专辑", number=2)
    scan_library(settings)

    with authenticated_client(settings) as api:
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        bearer = token["Authorization"][7:]
        tracks = result(api, token, "search_tracks", {"limit": 10})["items"]
        t1 = next(t for t in tracks if t["title"] == "shared-1.flac")
        t2 = next(t for t in tracks if t["title"] == "shared-2.flac")
        album_id = t1["album_id"]

        # Release lock still guards ALBUM_FIELDS supplied via shared_overrides.
        result(
            api,
            token,
            "set_album_release_lock",
            {
                "album_id": album_id,
                "provider": "musicbrainz",
                "release_id": "rel-shared-1",
            },
        )
        locked = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata_batch",
                "title": "Blocked by lock",
                "payload": {
                    "items": [{"track_id": t1["id"], "metadata_version": 1}],
                    "shared_overrides": {"release_date": "2010-05-01"},
                },
            },
        )
        assert (
            locked.status_code == 409
            and locked.json()["detail"] == "album_release_lock_requires_source"
        )
        result(api, token, "clear_album_release_lock", {"album_id": album_id, "version": 1})

        # Empty shared_overrides or omitted overrides without shared_overrides fail cleanly.
        assert (
            tool(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata_batch",
                    "title": "Empty shared",
                    "payload": {
                        "items": [{"track_id": t1["id"], "metadata_version": 1}],
                        "shared_overrides": {},
                    },
                },
            ).status_code
            == 422
        )
        assert (
            tool(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata_batch",
                    "title": "No overrides",
                    "payload": {
                        "items": [{"track_id": t1["id"], "metadata_version": 1}],
                    },
                },
            ).status_code
            == 422
        )

        # Automatic mode applies shared_overrides + per-item precedence canonically via /mcp.
        assert (
            api.put(
                BASE + "/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["metadata_batch"], "version": 1},
            ).status_code
            == 200
        )
        rpc_resp = rpc(
            api,
            bearer,
            "tools/call",
            {
                "name": "create_draft",
                "arguments": {
                    "kind": "metadata_batch",
                    "title": "Shared genre and tags",
                    "payload": {
                        "album_ids": [album_id],
                        "shared_overrides": {
                            "genres": ["中国风", "华语流行"],
                            "tags": ["古风", "伤感"],
                        },
                        "items": [
                            {"track_id": t1["id"], "metadata_version": 1},
                            {
                                "track_id": t2["id"],
                                "metadata_version": 1,
                                "overrides": {
                                    "tags": ["古风", "代表作"],
                                    "release_date": "2010-05-01",
                                },
                            },
                        ],
                    },
                },
            },
        ).json()["result"]
        assert not rpc_resp.get("isError")
        created = rpc_resp["structuredContent"]["result"]
        assert created["status"] == "applied"
        assert created["revertible"] is True
        assert created["result"]["track_count"] == 2
        assert "payload" not in created and "before" not in created

        # Canonical payload stored in DB has expanded per-item overrides and no shared_overrides.
        full_draft = result(api, token, "get_draft", {"draft_id": created["id"]})
        assert "shared_overrides" not in full_draft["payload"]
        assert full_draft["payload"]["album_ids"] == [album_id]
        by_track = {item["track_id"]: item["overrides"] for item in full_draft["payload"]["items"]}
        assert by_track[t1["id"]] == {
            "genres": ["中国风", "华语流行"],
            "tags": ["古风", "伤感"],
        }
        assert by_track[t2["id"]] == {
            "genres": ["中国风", "华语流行"],
            "tags": ["古风", "代表作"],
            "release_date": "2010-05-01",
        }

        with library_context("admin", lib_id):
            d1 = result(api, token, "get_track", {"track_id": t1["id"]})
            d2 = result(api, token, "get_track", {"track_id": t2["id"]})
            assert d1["metadata"]["effective"]["genres"] == ["中国风", "华语流行"]
            assert d1["metadata"]["effective"]["tags"] == ["古风", "伤感"]
            assert d2["metadata"]["effective"]["tags"] == ["古风", "代表作"]
            assert d2["metadata"]["effective"]["release_date"] == "2010-05-01"

        # Atomic revert restores both tracks cleanly.
        reverted = result(
            api,
            token,
            "revert_draft",
            {"draft_id": created["id"], "version": created["version"]},
        )
        assert reverted["status"] == "reverted"
        with library_context("admin", lib_id):
            r1 = result(api, token, "get_track", {"track_id": t1["id"]})
            r2 = result(api, token, "get_track", {"track_id": t2["id"]})
            assert r1["metadata"]["effective"]["genres"] == []
            assert r1["metadata"]["effective"]["tags"] == []
            assert r2["metadata"]["effective"]["tags"] == []
            assert r2["metadata"]["effective"]["release_date"] is None


def test_list_metadata_values_counts_filter_and_library_isolation(
    settings, authenticated_client, monkeypatch, tmp_path
):
    from test_multiple_libraries import listener

    from wildstring.library.edits import MetadataEditor, MetadataUpdate, Overrides
    from wildstring.library.scope import library_context

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)

    lib1_id = seed_test_music_library(
        settings, name="Primary Music", default_access=False, with_source=True
    )
    music(settings, "vocab-1.flac", ["许嵩"], ["许嵩"], album="V1", number=1)
    music(settings, "vocab-2.flac", ["周杰伦"], ["周杰伦"], album="V2", number=1)
    music(settings, "vocab-missing.flac", ["摇滚乐队"], ["摇滚乐队"], album="V3", number=1)
    scan_library(settings)

    src2 = tmp_path / "lib2-source"
    src2.mkdir(parents=True)

    with authenticated_client(settings) as api:
        admin_token = create_token(api, ["library:read", "library:manage"])
        lib2_resp = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Jazz Vault", "source_roots": [str(src2)]},
        )
        assert lib2_resp.status_code == 201, lib2_resp.text
        lib2 = lib2_resp.json()
        lib2_settings = settings.model_copy(update={"library_dir": Path(lib2["managed_root"])})
        music(lib2_settings, "jazz.flac", ["Miles"], ["Miles"], album="Kind", number=1)
        scan_library(lib2_settings)

        service = api.app.state.agent_platform
        with library_context("admin", lib1_id):
            lib1_repo = service.repository.for_user("admin")
            t_rows = {t["title"]: t for t in lib1_repo.tracks(limit=20)["items"]}
            editor = MetadataEditor(lib1_repo)
            editor.save(
                t_rows["vocab-1.flac"]["id"],
                MetadataUpdate(
                    version=1,
                    overrides=Overrides(
                        genres=["中国风", "华语流行"],
                        tags=["古风", "伤感"],
                        composers=["许嵩"],
                        lyricists=["许嵩"],
                        label="海蝶音乐",
                        release_date="2009-01-10",
                    ),
                ),
            )
            editor.save(
                t_rows["vocab-2.flac"]["id"],
                MetadataUpdate(
                    version=1,
                    overrides=Overrides(
                        genres=["中国风"],
                        tags=["伤感", "代表作"],
                        composers=["周杰伦"],
                        lyricists=["方文山"],
                        label="杰威尔",
                        release_date="2008-10-15",
                    ),
                ),
            )
            editor.save(
                t_rows["vocab-missing.flac"]["id"],
                MetadataUpdate(
                    version=1,
                    overrides=Overrides(genres=["摇滚"], tags=["现场"], label="HiddenLabel"),
                ),
            )
            with service.database.connect(write=True) as db:
                db.execute(
                    "UPDATE tracks SET status='missing' WHERE id=?",
                    (t_rows["vocab-missing.flac"]["id"],),
                )

        with library_context("admin", lib2["id"]):
            lib2_repo = service.repository.for_user("admin")
            t_jazz = lib2_repo.tracks(limit=10)["items"][0]
            MetadataEditor(lib2_repo).save(
                t_jazz["id"],
                MetadataUpdate(
                    version=1,
                    overrides=Overrides(
                        genres=["爵士"],
                        tags=["深夜"],
                        label="Blue Note",
                        release_date="1959-08-17",
                    ),
                ),
            )

        # Listener has access only to lib1, plus read-only scope (not admin).
        other, listener_id = listener(api, [lib1_id])
        try:
            listener_token = create_token(other, ["library:read"])

            default_res = result(
                other, listener_token, "list_metadata_values", {"library_id": lib1_id}
            )
            assert default_res["library_id"] == lib1_id
            assert default_res["tracks_total"] == 2
            assert default_res["fields"]["genres"] == {
                "items": [{"value": "中国风", "count": 2}, {"value": "华语流行", "count": 1}],
                "total_distinct": 2,
                "tracks_with_value": 2,
                "truncated": False,
            }
            assert default_res["fields"]["tags"] == {
                "items": [
                    {"value": "伤感", "count": 2},
                    {"value": "代表作", "count": 1},
                    {"value": "古风", "count": 1},
                ],
                "total_distinct": 3,
                "tracks_with_value": 2,
                "truncated": False,
            }

            # Filter q narrows items + total_distinct while tracks_with_value stays accurate.
            filtered = result(
                other,
                listener_token,
                "list_metadata_values",
                {"library_id": lib1_id, "q": "风"},
            )
            assert filtered["fields"]["genres"]["items"] == [{"value": "中国风", "count": 2}]
            assert filtered["fields"]["genres"]["total_distinct"] == 1
            assert filtered["fields"]["genres"]["tracks_with_value"] == 2
            assert filtered["fields"]["tags"]["items"] == [{"value": "古风", "count": 1}]

            # Credit, label, release_year fields + limit truncation.
            rich = result(
                other,
                listener_token,
                "list_metadata_values",
                {
                    "library_id": lib1_id,
                    "fields": ["composers", "lyricists", "arrangers", "label", "release_year"],
                    "limit": 1,
                },
            )
            assert rich["fields"]["composers"]["total_distinct"] == 2
            assert len(rich["fields"]["composers"]["items"]) == 1
            assert rich["fields"]["composers"]["truncated"] is True
            assert rich["fields"]["arrangers"] == {
                "items": [],
                "total_distinct": 0,
                "tracks_with_value": 0,
                "truncated": False,
            }
            assert rich["fields"]["label"]["tracks_with_value"] == 2
            assert rich["fields"]["release_year"]["total_distinct"] == 2

            # Listener cannot query ungranted lib2 (masked as 404); admin can query lib2 cleanly.
            assert (
                tool(
                    other,
                    listener_token,
                    "list_metadata_values",
                    {"library_id": lib2["id"]},
                ).status_code
                == 404
            )
            lib2_res = result(api, admin_token, "list_metadata_values", {"library_id": lib2["id"]})
            assert lib2_res["tracks_total"] == 1
            assert lib2_res["fields"]["genres"]["items"] == [{"value": "爵士", "count": 1}]
            assert lib2_res["fields"]["tags"]["items"] == [{"value": "深夜", "count": 1}]

            # Zero-library user returns explicit empty payload cleanly.
            assert (
                api.put(
                    f"/api/v1/libraries/access/{listener_id}",
                    headers=HEADERS,
                    json={"version": 1, "library_ids": []},
                ).status_code
                == 200
            )
            empty_res = result(other, listener_token, "list_metadata_values", {})
            assert empty_res["library_id"] is None
            assert empty_res["tracks_total"] == 0
            assert empty_res["fields"]["genres"]["items"] == []
        finally:
            other.close()


def test_schema_hides_cover_snapshot_structured_issues_annotations_and_mcp_revertible(
    settings, authenticated_client, monkeypatch
):
    from datetime import UTC, datetime, timedelta

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)

    seed_test_music_library(settings, default_access=True, with_source=True)
    music(settings, "debt-1.flac", ["Singer"], ["Singer"], album="Debt Album", number=1)
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        full_tok = create_token(
            api,
            [
                "library:read",
                "library:manage",
                "personal:read",
                "personal:write",
                "drafts:write",
                "drafts:apply",
                "tasks:write",
                "diagnostics:read",
            ],
        )
        raw_token = full_tok["Authorization"].removeprefix("Bearer ")
        track = api.get("/api/v1/tracks").json()["items"][0]

        # 1. create_draft public schema hides server-owned cover_snapshot & CoverSelection,
        # while runtime still rejects client-submitted cover_snapshot.
        tools_by_name = {
            item["name"]: item
            for item in rpc(api, raw_token, "tools/list").json()["result"]["tools"]
        }
        create_schema = tools_by_name["create_draft"]["inputSchema"]
        assert "CoverSelection" not in create_schema.get("$defs", {})
        batch_variant = next(
            entry["properties"]["payload"]
            for entry in create_schema["oneOf"]
            if entry["properties"]["kind"]["const"] == "metadata_batch"
        )
        assert "cover_snapshot" not in batch_variant.get("properties", {})
        rejected_snapshot = tool(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "metadata_batch",
                "title": "Inject snapshot",
                "payload": {
                    "items": [
                        {
                            "track_id": track["id"],
                            "metadata_version": 1,
                            "overrides": {"tags": ["test"]},
                        }
                    ],
                    "cover_snapshot": {"suggestion_id": "s1", "metadata_version": 1},
                },
            },
        )
        assert rejected_snapshot.status_code == 422
        assert rejected_snapshot.json() == {"detail": "cover_snapshot_server_owned"}

        # 2. Accurate destructiveHint annotations in tools/list.
        for destructive_name in (
            "create_draft",
            "apply_draft",
            "reject_draft",
            "revert_draft",
            "cancel_task",
            "clear_album_release_lock",
            "set_album_release_lock",
            "set_gain_settings",
            "adjust_gain",
            "set_import_settings",
            "discover_imports",
            "set_lyric_scan_settings",
            "control_lyric_scan",
            "resume_task",
        ):
            assert tools_by_name[destructive_name]["annotations"]["destructiveHint"] is True, (
                destructive_name
            )
        for non_destructive_name in (
            "get_track",
            "submit_inspection",
            "test_external_services",
        ):
            assert tools_by_name[non_destructive_name]["annotations"]["destructiveHint"] is False, (
                non_destructive_name
            )

        # 3. Hand-written validation checks preserve REST {"detail":"agent_invalid_input"}
        # while exposing structured issues over HTTP headers and MCP JSON-RPC.
        for bad_tool, bad_args, expected_fields in (
            (
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Bad metadata payload",
                    "payload": {"track_id": track["id"], "extra": 1},
                },
                {"payload.metadata_version", "payload.overrides", "payload.extra"},
            ),
            ("get_track", {"track_id": track["id"], "unexpected": 1}, {"unexpected"}),
            ("get_draft", {}, {"draft_id"}),
            ("request_metadata_refresh", {"track_ids": []}, {"track_ids"}),
            ("search_tracks", {"q": 123}, {"q"}),
        ):
            rest_bad = tool(api, full_tok, bad_tool, bad_args)
            assert rest_bad.status_code == 422, bad_tool
            assert rest_bad.json() == {"detail": "agent_invalid_input"}, bad_tool
            header_issues = json.loads(rest_bad.headers["X-Wildstring-Input-Issues"])
            assert expected_fields <= {item["field"] for item in header_issues}, bad_tool

            mcp_bad = rpc(
                api,
                raw_token,
                "tools/call",
                {"name": bad_tool, "arguments": bad_args},
            ).json()["result"]
            assert mcp_bad["isError"] is True, bad_tool
            assert mcp_bad["structuredContent"]["error"] == "agent_invalid_input"
            assert expected_fields <= {
                item["field"] for item in mcp_bad["structuredContent"]["issues"]
            }

        # 4. mcp_revertible distinguishes MCP-eligible window/kind vs session-only revertible.
        assert (
            api.put(
                f"{BASE}/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["playlist", "metadata"], "version": 1},
            ).status_code
            == 200
        )
        fresh_pl = result(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "playlist",
                "title": "Fresh PL",
                "payload": {"name": "Fresh Mix", "track_ids": [track["id"]]},
            },
        )
        assert fresh_pl["status"] == "applied"
        assert fresh_pl["revertible"] is True
        assert fresh_pl["mcp_revertible"] is True

        expired_meta = result(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Expired Meta",
                "payload": {
                    "track_id": track["id"],
                    "metadata_version": 1,
                    "overrides": {"tags": ["old"]},
                },
            },
        )
        assert expired_meta["mcp_revertible"] is True
        old_stamp = (datetime.now(UTC) - timedelta(days=8)).isoformat()
        with service.database.connect(write=True) as db:
            snap_row = db.execute(
                "SELECT revert_values, library_id FROM agent_drafts WHERE id=?",
                (expired_meta["id"],),
            ).fetchone()
            snap = json.loads(snap_row[0])
            snap["applied_at"] = old_stamp
            db.execute(
                "UPDATE agent_drafts SET revert_values=?, updated_at=? WHERE id=?",
                (json.dumps(snap), old_stamp, expired_meta["id"]),
            )
            # Batch lyrics stay session-only (mcp_revertible=False), whereas fresh single-track lyrics are MCP-revertible.
            db.execute(
                "INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,created_at,updated_at,trace_id,status,revert_values) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    "lyrics-session-only-1",
                    "admin",
                    snap_row[1],
                    "lyrics_batch",
                    "Applied Lyrics Batch",
                    json.dumps({"scan_id": "scan-1", "items": []}),
                    "[]",
                    "{}",
                    old_stamp,
                    datetime.now(UTC).isoformat(),
                    "trace-lyrics-batch-1",
                    "applied",
                    json.dumps({"applied_at": datetime.now(UTC).isoformat()}),
                ),
            )
            db.execute(
                "INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,created_at,updated_at,trace_id,status,revert_values) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    "lyrics-mcp-fresh-1",
                    "admin",
                    snap_row[1],
                    "lyrics",
                    "Applied Fresh Lyrics",
                    json.dumps({"candidate_id": "c1", "version": 1, "file_version": 1}),
                    "[]",
                    "{}",
                    old_stamp,
                    datetime.now(UTC).isoformat(),
                    "trace-lyrics-fresh-1",
                    "applied",
                    json.dumps({"applied_at": datetime.now(UTC).isoformat()}),
                ),
            )
            db.execute(
                "INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,created_at,updated_at,trace_id,status,revert_values) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    "lyrics-mcp-expired-1",
                    "admin",
                    snap_row[1],
                    "lyrics",
                    "Applied Expired Lyrics",
                    json.dumps({"candidate_id": "c2", "version": 1, "file_version": 1}),
                    "[]",
                    "{}",
                    old_stamp,
                    old_stamp,
                    "trace-lyrics-expired-1",
                    "applied",
                    json.dumps({"applied_at": old_stamp}),
                ),
            )

        listed_summary = result(api, full_tok, "list_drafts", {"limit": 20})["items"]
        by_id_summary = {item["id"]: item for item in listed_summary}
        assert by_id_summary[fresh_pl["id"]]["revertible"] is True
        assert by_id_summary[fresh_pl["id"]]["mcp_revertible"] is True
        assert by_id_summary[expired_meta["id"]]["revertible"] is True
        assert by_id_summary[expired_meta["id"]]["mcp_revertible"] is False
        assert by_id_summary["lyrics-session-only-1"]["revertible"] is True
        assert by_id_summary["lyrics-session-only-1"]["mcp_revertible"] is False
        assert by_id_summary["lyrics-mcp-fresh-1"]["revertible"] is True
        assert by_id_summary["lyrics-mcp-fresh-1"]["mcp_revertible"] is True
        assert by_id_summary["lyrics-mcp-expired-1"]["revertible"] is True
        assert by_id_summary["lyrics-mcp-expired-1"]["mcp_revertible"] is False

        expired_detail = result(api, full_tok, "get_draft", {"draft_id": expired_meta["id"]})
        assert expired_detail["mcp_revertible"] is False
        batch_detail = result(api, full_tok, "get_draft", {"draft_id": "lyrics-session-only-1"})
        assert batch_detail["mcp_revertible"] is False
        fresh_lyrics_detail = result(api, full_tok, "get_draft", {"draft_id": "lyrics-mcp-fresh-1"})
        assert fresh_lyrics_detail["mcp_revertible"] is True
        expired_lyrics_detail = result(
            api, full_tok, "get_draft", {"draft_id": "lyrics-mcp-expired-1"}
        )
        assert expired_lyrics_detail["mcp_revertible"] is False


def test_create_draft_idempotency_key_migration_retry_and_conflict(
    settings, authenticated_client, monkeypatch, tmp_path
):
    import sqlite3

    from wildstring.agent_schema import migrate_draft_creation_key

    # 1. Verify schema 72 -> 73 migration is idempotent and adds creation_key + unique index.
    db_file = tmp_path / "creation-key-migration.sqlite3"
    with sqlite3.connect(db_file) as conn:
        conn.executescript(
            """
            PRAGMA user_version = 72;
            CREATE TABLE agent_drafts (
                id TEXT PRIMARY KEY, user_id TEXT NOT NULL, library_id TEXT,
                kind TEXT NOT NULL, title TEXT NOT NULL, payload TEXT NOT NULL,
                evidence TEXT NOT NULL, before_values TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'pending', version INTEGER NOT NULL DEFAULT 1,
                approved_version INTEGER, approved_by TEXT, created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL, result TEXT, idempotency_key TEXT, trace_id TEXT NOT NULL,
                revert_values TEXT, reverted_at TEXT
            );
            """
        )
        migrate_draft_creation_key(conn)
        migrate_draft_creation_key(conn)
        assert conn.execute("PRAGMA user_version").fetchone()[0] == 73
        cols = {row[1] for row in conn.execute("PRAGMA table_info(agent_drafts)")}
        assert "creation_key" in cols
        indexes = {row[1] for row in conn.execute("PRAGMA index_list(agent_drafts)")}
        assert "agent_creation_key" in indexes

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    library_id = seed_test_music_library(settings, default_access=True, with_source=True)
    music(settings, "idem-1.flac", ["Singer"], ["Singer"], album="Idem Album", number=1)
    scan_library(settings)
    other_settings = settings.model_copy(update={"library_dir": tmp_path / "other-library"})
    other_library_id = seed_test_music_library(other_settings, with_source=False)

    with authenticated_client(settings) as api:
        full_tok = create_token(
            api,
            ["library:read", "personal:read", "drafts:write", "drafts:apply"],
        )
        track = api.get("/api/v1/tracks").json()["items"][0]

        # 2. Pending draft retry returns the exact same draft and does not collide with apply_draft.
        pl_args = {
            "kind": "playlist",
            "title": "Retry Mix",
            "payload": {"name": "Retry Mix", "track_ids": [track["id"]]},
            "idempotency_key": "create-pl-retry-1",
            "summary": False,
        }
        pl1 = result(api, full_tok, "create_draft", pl_args)
        pl2 = result(
            api,
            full_tok,
            "create_draft",
            pl_args
            | {
                "library_id": library_id,
                "summary": True,
                "evidence": [{"source": "User", "summary": "Different request evidence"}],
                "payload": dict(reversed(list(pl_args["payload"].items()))),
            },
        )
        assert pl1["status"] == "pending"
        assert pl2["id"] == pl1["id"]
        assert "payload" not in pl2 and pl2["track_count"] == 1
        assert not {"creation_key", "creation_fingerprint"} & pl1.keys()
        fetched = result(api, full_tok, "get_draft", {"draft_id": pl1["id"]})
        assert not {"creation_key", "creation_fingerprint"} & fetched.keys()
        assert all(
            not {"creation_key", "creation_fingerprint"} & item.keys()
            for item in result(api, full_tok, "list_drafts", {"summary": False})["items"]
        )

        edited = api.patch(
            f"{BASE}/drafts/{pl1['id']}",
            headers=HEADERS,
            json={
                "version": pl1["version"],
                "title": "Renamed",
                "payload": {
                    "name": "Edited mix",
                    "track_ids": [track["id"]],
                },
            },
        )
        assert edited.is_success, edited.text
        retried = result(api, full_tok, "create_draft", pl_args)
        assert retried == edited.json()

        for changed_payload in (edited.json()["payload"], pl_args["payload"] | {"track_ids": []}):
            conflict = tool(api, full_tok, "create_draft", pl_args | {"payload": changed_payload})
            assert conflict.status_code == 409
            assert conflict.json() == {"detail": "draft_idempotency_conflict"}

        # Approving and applying with an independent idempotency_key works cleanly.
        assert (
            api.post(
                f"{BASE}/drafts/{pl1['id']}/approve",
                headers=HEADERS,
                json={"version": retried["version"]},
            ).status_code
            == 200
        )
        applied = result(
            api,
            full_tok,
            "apply_draft",
            {
                "draft_id": pl1["id"],
                "version": retried["version"],
                "idempotency_key": "apply-pl-after-create-1",
            },
        )
        assert applied["status"] == "applied"

        # 3. Conflict checks: reusing creation idempotency_key with a different kind or title -> 409.
        diff_title = tool(
            api,
            full_tok,
            "create_draft",
            pl_args | {"title": "Different Title"},
        )
        assert diff_title.status_code == 409
        assert diff_title.json() == {"detail": "draft_idempotency_conflict"}

        diff_kind = tool(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Retry Mix",
                "payload": {
                    "track_id": track["id"],
                    "metadata_version": 1,
                    "overrides": {"tags": ["new"]},
                },
                "idempotency_key": "create-pl-retry-1",
            },
        )
        assert diff_kind.status_code == 409
        assert diff_kind.json() == {"detail": "draft_idempotency_conflict"}

        # 4. Auto-applied metadata retry after metadata_version bumped returns the applied draft.
        assert (
            api.put(
                f"{BASE}/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["metadata"], "version": 1},
            ).status_code
            == 200
        )
        meta_args = {
            "kind": "metadata",
            "title": "Auto Meta Retry",
            "payload": {
                "track_id": track["id"],
                "metadata_version": 1,
                "overrides": {"tags": ["night"]},
            },
            "idempotency_key": "create-meta-auto-1",
        }
        m1 = result(api, full_tok, "create_draft", meta_args)
        assert m1["status"] == "applied"
        m2 = result(api, full_tok, "create_draft", meta_args)
        assert m2["id"] == m1["id"]
        assert m2["status"] == "applied"

        # Pre-75 rows allow exact retries against the unedited stored payload.
        legacy_args = pl_args | {"idempotency_key": "legacy-playlist-key"}
        legacy = result(api, full_tok, "create_draft", legacy_args)
        with api.app.state.agent_platform.database.connect(write=True) as db:
            db.execute(
                "UPDATE agent_drafts SET creation_fingerprint=NULL WHERE id=?", (legacy["id"],)
            )
        assert result(api, full_tok, "create_draft", legacy_args)["id"] == legacy["id"]
        conflict = tool(
            api,
            full_tok,
            "create_draft",
            legacy_args | {"payload": legacy_args["payload"] | {"track_ids": []}},
        )
        assert conflict.status_code == 409 and conflict.json() == {
            "detail": "draft_idempotency_conflict"
        }

        scoped_args = pl_args | {
            "library_id": library_id,
            "idempotency_key": "scope-playlist-key",
            "payload": {"name": "Scoped empty mix", "track_ids": []},
        }
        scoped = result(api, full_tok, "create_draft", scoped_args)
        implicit_scope = {key: value for key, value in scoped_args.items() if key != "library_id"}
        assert result(api, full_tok, "create_draft", implicit_scope)["id"] == scoped["id"]
        conflict = tool(
            api, full_tok, "create_draft", scoped_args | {"library_id": other_library_id}
        )
        assert conflict.status_code == 409 and conflict.json() == {
            "detail": "draft_idempotency_conflict"
        }


@pytest.mark.parametrize("mismatch", [False, True])
def test_overlapping_draft_creation_rechecks_key_after_auto_apply(
    settings, authenticated_client, monkeypatch, mismatch
):
    from wildstring.agent_platform import Core

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    seed_test_music_library(settings)
    music(settings, "retry.flac", ["Singer"], ["Singer"])
    scan_library(settings)

    with authenticated_client(settings) as api:
        token = create_token(api, ["library:read", "drafts:write", "drafts:apply"])
        track = api.get("/api/v1/tracks").json()["items"][0]
        assert api.put(
            f"{BASE}/application-policy",
            headers=HEADERS,
            json={"mode": "automatic", "kinds": ["metadata"], "version": 1},
        ).is_success
        validate = Core.check_draft_payload
        retry_entered = Event()
        resume_retry = Event()

        def pause_first_validation(self, actor, kind, payload):
            if not retry_entered.is_set():
                retry_entered.set()
                assert resume_retry.wait(10)
            return validate(self, actor, kind, payload)

        monkeypatch.setattr(Core, "check_draft_payload", pause_first_validation)
        args = {
            "kind": "metadata",
            "title": "Concurrent metadata",
            "payload": {
                "track_id": track["id"],
                "metadata_version": 1,
                "overrides": {"tags": ["night"]},
            },
            "idempotency_key": "concurrent-metadata",
        }
        with ThreadPoolExecutor(max_workers=1) as pool:
            overlapping = pool.submit(tool, api, token, "create_draft", args)
            try:
                assert retry_entered.wait(10)
                winner_args = args | {"title": "Different draft"} if mismatch else args
                winner = result(api, token, "create_draft", winner_args)
                assert winner["status"] == "applied"
            finally:
                resume_retry.set()
            response = overlapping.result(timeout=10)
        if mismatch:
            assert response.status_code == 409
            assert response.json() == {"detail": "draft_idempotency_conflict"}
        else:
            assert response.is_success, response.text
            assert response.json()["result"]["id"] == winner["id"]
            assert response.json()["result"]["status"] == "applied"


def test_overlapping_book_rule_creation_rechecks_key_when_preview_becomes_stale(
    settings, authenticated_client, monkeypatch
):
    from test_bookshelf import create_library

    from wildstring.agent_platform import Core

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    with authenticated_client(settings) as api:
        library = create_library(api, "Rules")
        endpoint = f"{BASE}/drafts"
        body = {
            "title": "Update series rules",
            "kind": "book_rule",
            "payload": {
                "library_id": library["id"],
                "proposed_rules": {"noise_words": ["proposal"]},
            },
            "idempotency_key": "overlapping-rule",
        }
        validate = Core.check_draft_payload
        preview_ready = Event()
        resume_retry = Event()

        def pause_first_preview(self, actor, kind, payload):
            checked = validate(self, actor, kind, payload)
            if not preview_ready.is_set():
                preview_ready.set()
                assert resume_retry.wait(10)
            return checked

        monkeypatch.setattr(Core, "check_draft_payload", pause_first_preview)
        with ThreadPoolExecutor(max_workers=1) as pool:
            overlapping = pool.submit(api.post, endpoint, headers=HEADERS, json=body)
            try:
                assert preview_ready.wait(10)
                winner = api.post(endpoint, headers=HEADERS, json=body)
                assert winner.is_success, winner.text
                updated = api.put(
                    f"/api/v1/book-libraries/{library['id']}/rules",
                    headers=HEADERS,
                    json={"rules": {"noise_words": ["manual"]}, "version": library["version"]},
                )
                assert updated.is_success, updated.text
            finally:
                resume_retry.set()
            response = overlapping.result(timeout=10)
        assert response.is_success, response.text
        assert response.json()["id"] == winner.json()["id"]
