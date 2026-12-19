"""Tests for schema 71, atomic draft revert, session batch revert, and gated MCP revert_draft."""

from __future__ import annotations

import json
import shutil
import sqlite3
from datetime import UTC, datetime, timedelta
from pathlib import Path

from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from test_assets import image, put_lyrics
from test_cover_preview import suggestion
from test_mcp_http import rpc
from test_mcp_music import BASE, create_token, result, tool
from test_metadata_review import seed as seed_review
from test_personal_library import HEADERS, music
from test_source_plugins import BASE as PLUGINS
from test_source_plugins import package

from wildstring.agent_platform import AgentPlatform
from wildstring.agent_schema import migrate_draft_revert
from wildstring.library.artwork import CoverSelections
from wildstring.library.edits import MetadataEditor, MetadataUpdate, Overrides
from wildstring.library.lyric_edits import LyricsEditor, LyricsUpdate
from wildstring.library.playlists import PlaylistStore
from wildstring.library.scanner import scan_library
from wildstring.management import Management
from wildstring.providers import Providers


def _approve_and_apply(api, draft, key_prefix="revert-apply"):
    if draft["status"] == "pending":
        app_res = api.post(
            BASE + f"/drafts/{draft['id']}/approve",
            headers=HEADERS,
            json={
                "version": draft["version"],
                **(
                    {"preview_digest": draft["preview_digest"]}
                    if draft.get("preview_digest")
                    else {}
                ),
            },
        )
        assert app_res.status_code == 200, app_res.text
        draft = app_res.json()
    res = api.post(
        BASE + f"/drafts/{draft['id']}/apply",
        headers=HEADERS,
        json={
            "version": draft["version"],
            "idempotency_key": f"{key_prefix}-{draft['id']}",
            **({"preview_digest": draft["preview_digest"]} if draft.get("preview_digest") else {}),
        },
    )
    assert res.status_code == 200, res.text
    return res.json()


def test_schema_70_to_71_migration_idempotent(tmp_path):
    db_file = tmp_path / "wildstring.sqlite3"
    with sqlite3.connect(db_file) as conn:
        conn.executescript(
            """
            PRAGMA user_version = 70;
            CREATE TABLE agent_drafts (
                id TEXT PRIMARY KEY, user_id TEXT NOT NULL, library_id TEXT,
                kind TEXT NOT NULL, title TEXT NOT NULL, payload TEXT NOT NULL,
                evidence TEXT NOT NULL, before_values TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'pending', version INTEGER NOT NULL DEFAULT 1,
                approved_version INTEGER, approved_by TEXT, created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL, result TEXT, idempotency_key TEXT, trace_id TEXT NOT NULL
            );
            """
        )
        migrate_draft_revert(conn)
        migrate_draft_revert(conn)
        assert conn.execute("PRAGMA user_version").fetchone()[0] == 71
        cols = {row[1] for row in conn.execute("PRAGMA table_info(agent_drafts)")}
        assert {"revert_values", "reverted_at"} <= cols


def test_revert_metadata_restores_empty_and_prior_overrides_and_terminal_guards(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    music(settings, "track-a.flac", ["Alpha"], ["Alpha"], album="Album A", number=1)
    music(settings, "track-b.flac", ["Beta"], ["Beta"], album="Album B", number=2)
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        editor = MetadataEditor(service.repository)

        # Case 1: Empty overrides before apply -> reverted back to {}
        tracks = result(api, token, "search_tracks")["items"]
        ta = next(t for t in tracks if t["title"] == "track-a.flac")
        tb = next(t for t in tracks if t["title"] == "track-b.flac")

        d1 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Set album A",
                "payload": {
                    "track_id": ta["id"],
                    "metadata_version": 1,
                    "overrides": {"album": "Album A Updated", "description": "added"},
                },
            },
        )
        a1 = _approve_and_apply(api, d1)
        assert a1["status"] == "applied"
        assert a1["revertible"] is True
        assert a1["reverted_at"] is None
        assert "revert_values" not in a1
        assert editor.read(ta["id"])["effective"]["album"] == "Album A Updated"

        # Case 2: Prior overrides preserved and reverted accurately
        editor.save(
            tb["id"],
            MetadataUpdate(
                version=1, overrides=Overrides(album="Prior B", composers=["Orig Composer"])
            ),
        )
        d2 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Overwrite B",
                "payload": {
                    "track_id": tb["id"],
                    "metadata_version": 2,
                    "overrides": {"album": "New B", "description": "temp"},
                },
            },
        )
        a2 = _approve_and_apply(api, d2)
        assert editor.read(tb["id"])["overrides"] == {
            "album": "New B",
            "composers": ["Orig Composer"],
            "description": "temp",
        }

        # External edit causes 409 draft_revert_conflict and preserves state
        editor.save(
            tb["id"],
            MetadataUpdate(version=3, overrides=Overrides(album="Manual Drift")),
            source="manual",
        )
        conflict = api.post(
            BASE + f"/drafts/{a2['id']}/revert",
            headers=HEADERS,
            json={"version": a2["version"]},
        )
        assert conflict.status_code == 409
        assert conflict.json()["detail"]["code"] == "draft_revert_conflict"
        assert conflict.json()["detail"]["conflicts"][0]["object_id"] == tb["id"]
        assert editor.read(tb["id"])["overrides"]["album"] == "Manual Drift"

        # Revert d1 cleanly -> restores empty {}
        rev1 = api.post(
            BASE + f"/drafts/{a1['id']}/revert",
            headers=HEADERS,
            json={"version": a1["version"]},
        )
        assert rev1.status_code == 200, rev1.text
        rev1_body = rev1.json()
        assert rev1_body["status"] == "reverted"
        assert rev1_body["revertible"] is False
        assert rev1_body["reverted_at"] is not None
        assert rev1_body["version"] == a1["version"] + 1
        assert editor.read(ta["id"])["overrides"] == {}
        assert editor.read(ta["id"])["effective"]["album"] == "Album A"
        assert editor.read(ta["id"])["version"] == 3

        # Terminal reverted state cannot be patched, approved, rejected, applied, or re-reverted
        assert (
            api.patch(
                BASE + f"/drafts/{a1['id']}",
                headers=HEADERS,
                json={"version": rev1_body["version"], "title": "Nope"},
            ).status_code
            == 409
        )
        assert (
            api.post(
                BASE + f"/drafts/{a1['id']}/approve",
                headers=HEADERS,
                json={"version": rev1_body["version"]},
            ).status_code
            == 409
        )
        assert (
            api.post(
                BASE + f"/drafts/{a1['id']}/reject",
                headers=HEADERS,
                json={"version": rev1_body["version"]},
            ).status_code
            == 409
        )
        reapply = api.post(
            BASE + f"/drafts/{a1['id']}/apply",
            headers=HEADERS,
            json={"version": rev1_body["version"], "idempotency_key": "reapply-key-1"},
        )
        assert reapply.status_code == 409 and reapply.json()["detail"] == "draft_already_reverted"
        rerevert_stale = api.post(
            BASE + f"/drafts/{a1['id']}/revert",
            headers=HEADERS,
            json={"version": a1["version"]},
        )
        assert (
            rerevert_stale.status_code == 409
            and rerevert_stale.json()["detail"] == "draft_already_reverted"
        )

        # Filtered history & reverted status listing includes reverted drafts
        hist = api.get(BASE + "/drafts", params={"status": "history"}).json()
        assert any(
            item["id"] == a1["id"] and item["status"] == "reverted" for item in hist["items"]
        )
        revs = result(api, token, "list_drafts", {"status": "reverted"})
        assert revs["total"] == 1 and revs["items"][0]["id"] == a1["id"]
        assert revs["items"][0]["revertible"] is False


def test_revert_metadata_batch_and_linked_cover_child_draft(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    for n in (1, 2):
        music(settings, f"batch-{n}.flac", ["Artist"], ["Artist"], album="Batch", number=n)
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        review = seed_review(api, service)
        items = review["items"]
        monkeypatch.setattr(service.providers, "request", lambda *args, **kwargs: image("red"))
        cover = api.post(
            BASE + "/metadata-review/cover",
            headers=HEADERS,
            json={
                "kind": "cover",
                "title": "Cover preview",
                "payload": {
                    "suggestion_id": items[0]["suggestions"][0]["id"],
                    "metadata_version": items[0]["metadata_version"],
                    "targets": [
                        {"track_id": item["id"], "metadata_version": item["metadata_version"]}
                        for item in items
                    ],
                },
            },
        ).json()
        chosen = {
            "idempotency_key": "batch-with-cover-1",
            "cover_draft_id": cover["id"],
            "items": [
                {
                    "track_id": item["id"],
                    "suggestion_id": item["suggestions"][0]["id"],
                    "metadata_version": item["metadata_version"],
                    "candidate_digest": item["suggestions"][0]["candidate_digest"],
                    "fields": ["genres"],
                }
                for item in items
            ],
        }
        applied = api.post(BASE + "/metadata-review/accept", headers=HEADERS, json=chosen)
        assert applied.status_code == 200, applied.text
        parent = applied.json()["draft"]
        assert parent["revertible"] is True

        # Child cover draft cannot be reverted independently
        child_before = api.get(BASE + f"/drafts/{cover['id']}", headers=HEADERS).json()
        assert child_before["status"] == "applied" and child_before["revertible"] is False
        assert (
            api.post(
                BASE + f"/drafts/{cover['id']}/revert",
                headers=HEADERS,
                json={"version": child_before["version"]},
            ).status_code
            == 409
        )

        # Revert parent metadata_batch -> restores metadata + cover AND transitions child to reverted
        rev = api.post(
            BASE + f"/drafts/{parent['id']}/revert",
            headers=HEADERS,
            json={"version": parent["version"]},
        )
        assert rev.status_code == 200, rev.text
        assert rev.json()["status"] == "reverted"
        child_after = api.get(BASE + f"/drafts/{cover['id']}", headers=HEADERS).json()
        assert child_after["status"] == "reverted"
        assert child_after["reverted_at"] is not None
        album_id = api.get("/api/v1/albums").json()["items"][0]["id"]
        history = api.get(f"/api/v1/manage/albums/{album_id}/history?kind=cover").json()["items"]
        assert [e["source"] for e in history] == ["agent_revert", "agent_draft"]
        assert all(
            e["source_ref"] == parent["id"] and e["summary"]["tracks_updated"] == 2 for e in history
        )
        editor = MetadataEditor(service.repository)
        for item in items:
            assert editor.read(item["id"])["overrides"] == {}
            assert editor.read(item["id"])["version"] == 3
        with service.database.connect() as db:
            assert db.execute("SELECT count(*) FROM artwork_choices").fetchone()[0] == 0
            assert all(r[0] == 0 for r in db.execute("SELECT has_cover FROM tracks"))
            audits = db.execute("SELECT action FROM agent_audit WHERE action='revert'").fetchall()
            assert len(audits) == 3  # 2 tracks + child cover draft


def test_revert_cover_absent_present_and_missing_snapshot(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    music(settings, "cover-track.flac", ["Band"], ["Band"])
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        monkeypatch.setattr(service.providers, "cover_data", lambda _url: (image("blue"), b"thumb"))
        _, track_obj, cand, _ = suggestion(api)
        selections = CoverSelections(service.providers)

        # Initially has no cover -> apply cover -> revert removes artwork_choices & has_cover=0
        d1 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Cover 1",
                "payload": {"suggestion_id": cand["id"], "metadata_version": 1},
            },
        )
        a1 = _approve_and_apply(api, d1, "cov-1")
        with service.database.connect() as db:
            assert db.execute("SELECT has_cover FROM tracks").fetchone()[0] == 1
        r1 = api.post(
            BASE + f"/drafts/{a1['id']}/revert",
            headers=HEADERS,
            json={"version": a1["version"]},
        )
        assert r1.status_code == 200, r1.text
        with service.database.connect() as db:
            assert db.execute("SELECT count(*) FROM artwork_choices").fetchone()[0] == 0
            assert db.execute("SELECT has_cover FROM tracks").fetchone()[0] == 0

        # Track starts with existing chosen cover green -> draft replaces with blue
        green_bytes = image("green")
        green_sha = selections.store(green_bytes)
        track_id = track_obj["id"]
        with service.database.connect(write=True) as db:
            db.execute(
                "INSERT INTO artwork_choices(track_id,filename,source_url,mode) VALUES (?,?,?,?)",
                (track_id, green_sha, "https://example.com/green.jpg", "chosen"),
            )
            db.execute("UPDATE tracks SET has_cover=1 WHERE id=?", (track_id,))
        service.providers.enqueue([track_id])
        service.providers.step()
        all_suggs = api.get(f"/api/v1/manage/providers/tracks/{track_id}").json()["suggestions"]
        cand2 = next(s for s in all_suggs if s["metadata_version"] == 3)
        d2 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Cover 2",
                "payload": {"suggestion_id": cand2["id"], "metadata_version": 3},
            },
        )
        a2 = _approve_and_apply(api, d2, "cov-2")

        # Deleting old artwork snapshot returns 409 cover_snapshot_unavailable without partial changes
        old_file = selections.folder / green_sha
        old_file.unlink()
        missing = api.post(
            BASE + f"/drafts/{a2['id']}/revert",
            headers=HEADERS,
            json={"version": a2["version"]},
        )
        assert (
            missing.status_code == 409 and missing.json()["detail"] == "cover_snapshot_unavailable"
        )
        assert api.get(BASE + f"/drafts/{a2['id']}").json()["status"] == "applied"

        # Restore file -> revert succeeds and restores green_sha
        old_file.write_bytes(green_bytes)
        r2 = api.post(
            BASE + f"/drafts/{a2['id']}/revert",
            headers=HEADERS,
            json={"version": a2["version"]},
        )
        assert r2.status_code == 200, r2.text
        with service.database.connect() as db:
            assert (
                db.execute(
                    "SELECT filename FROM artwork_choices WHERE track_id=?", (track_id,)
                ).fetchone()[0]
                == green_sha
            )


def test_revert_lyrics_existed_false_true_file_changed_and_mcp_revert(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)
    path_a = music(settings, "lyric-a.flac", ["Band"], ["Band"])
    music(settings, "lyric-b.flac", ["Band"], ["Band"])
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        assert api.post(PLUGINS + "/import", headers=HEADERS, content=package()).status_code == 200
        assert (
            api.put(
                PLUGINS + "/fixture-source", headers=HEADERS, json={"version": 1, "enabled": True}
            ).status_code
            == 200
        )
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        tracks = result(api, token, "search_tracks")["items"]
        ta = next(t for t in tracks if t["title"] == "lyric-a.flac")
        tb = next(t for t in tracks if t["title"] == "lyric-b.flac")

        # Existing lyrics on track B before draft
        le = LyricsEditor(service.repository)
        b_info = le.read(tb["id"])
        le.save(
            tb["id"],
            LyricsUpdate(
                version=b_info["version"],
                file_version=b_info["file_version"],
                text="[00:01.00]Original B",
            ),
        )

        for track in (ta, tb):
            result(api, token, "request_lyrics_lookup", {"track_id": track["id"]})
            assert api.app.state.providers.sources.step()

        cand_a = result(api, token, "get_lyric_candidates", {"track_id": ta["id"]})["items"][0]
        cand_b = result(api, token, "get_lyric_candidates", {"track_id": tb["id"]})["items"][0]

        da = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "lyrics",
                    "title": "Lyrics A",
                    "payload": {
                        "candidate_id": cand_a["id"],
                        "version": cand_a["lyrics_version"],
                        "file_version": cand_a["file_version"],
                        "offset_ms": 0,
                    },
                },
            ),
            "lyr-a",
        )
        db_draft = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "lyrics",
                    "title": "Lyrics B",
                    "payload": {
                        "candidate_id": cand_b["id"],
                        "version": cand_b["lyrics_version"],
                        "file_version": cand_b["file_version"],
                        "offset_ms": 0,
                    },
                },
            ),
            "lyr-b",
        )

        # MCP allows reverting single-track lyrics within 7 days
        assert da["mcp_revertible"] is True
        old_stamp = (datetime.now(UTC) - timedelta(days=8)).isoformat()
        with service.database.connect(write=True) as db:
            snap_raw, orig_updated = db.execute(
                "SELECT revert_values, updated_at FROM agent_drafts WHERE id=?", (da["id"],)
            ).fetchone()
            snap = json.loads(snap_raw)
            orig_applied = snap["applied_at"]
            snap["applied_at"] = old_stamp
            db.execute(
                "UPDATE agent_drafts SET revert_values=?, updated_at=? WHERE id=?",
                (json.dumps(snap), old_stamp, da["id"]),
            )
        expired_draft = result(api, token, "get_draft", {"draft_id": da["id"]})
        assert expired_draft["revertible"] is True and expired_draft["mcp_revertible"] is False
        mcp_expired = tool(
            api, token, "revert_draft", {"draft_id": da["id"], "version": da["version"]}
        )
        assert (
            mcp_expired.status_code == 409
            and mcp_expired.json()["detail"] == "draft_revert_window_expired"
        )
        with service.database.connect(write=True) as db:
            snap["applied_at"] = orig_applied
            db.execute(
                "UPDATE agent_drafts SET revert_values=?, updated_at=? WHERE id=?",
                (json.dumps(snap), orig_updated, da["id"]),
            )

        # Session revert on B restores prior user text & bumps version
        rev_b = api.post(
            BASE + f"/drafts/{db_draft['id']}/revert",
            headers=HEADERS,
            json={"version": db_draft["version"]},
        )
        assert rev_b.status_code == 200, rev_b.text
        b_after = le.read(tb["id"])
        assert b_after["override"] == "[00:01.00]Original B"
        assert b_after["version"] == 4

        # Modifying underlying audio lyrics triggers 409 lyrics_file_changed on both MCP and session revert
        put_lyrics(path_a, "[00:05.00]Modified source file")
        scan_library(settings)
        mcp_file_changed = tool(
            api, token, "revert_draft", {"draft_id": da["id"], "version": da["version"]}
        )
        assert (
            mcp_file_changed.status_code == 409
            and mcp_file_changed.json()["detail"] == "lyrics_file_changed"
        )
        file_changed = api.post(
            BASE + f"/drafts/{da['id']}/revert",
            headers=HEADERS,
            json={"version": da["version"]},
        )
        assert (
            file_changed.status_code == 409
            and file_changed.json()["detail"] == "lyrics_file_changed"
        )

        # Verify existed=False revert on fresh track clears override monotonically (version 1 -> 2 -> 3)
        path_c = music(settings, "lyric-c.flac", ["Band"], ["Band"])
        scan_library(settings)
        tc = next(
            t
            for t in result(api, token, "search_tracks")["items"]
            if t["id"] not in {ta["id"], tb["id"]}
        )
        result(api, token, "request_lyrics_lookup", {"track_id": tc["id"]})
        assert api.app.state.providers.sources.step()
        cand_c = result(api, token, "get_lyric_candidates", {"track_id": tc["id"]})["items"][0]
        dc = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "lyrics",
                    "title": "Lyrics C",
                    "payload": {
                        "candidate_id": cand_c["id"],
                        "version": cand_c["lyrics_version"],
                        "file_version": cand_c["file_version"],
                        "offset_ms": 0,
                    },
                },
            ),
            "lyr-c",
        )
        mcp_rev_c = tool(
            api, token, "revert_draft", {"draft_id": dc["id"], "version": dc["version"]}
        )
        assert mcp_rev_c.status_code == 200, mcp_rev_c.text
        rev_c_data = mcp_rev_c.json()["result"]
        assert rev_c_data["status"] == "reverted"
        assert rev_c_data["revertible"] is False and rev_c_data["mcp_revertible"] is False
        c_after = le.read(tc["id"])
        assert c_after["version"] == 3
        assert c_after["override"] is None
        c_quality = result(api, token, "get_lyrics_quality", {"track_id": tc["id"]})
        assert c_quality["quality"]["level"] == 0
        assert path_c.exists()


def test_revert_playlist_update_preserves_hidden_tracks_and_create(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    music(settings, "vis.flac", ["Band"], ["Band"])
    hidden_path = music(settings, "hidden.flac", ["Band"], ["Band"])
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        store = PlaylistStore(service.repository)
        tracks = api.get("/api/v1/tracks").json()["items"]
        vis_id = next(t["id"] for t in tracks if t["title"] == "vis.flac")
        hid_id = next(t["id"] for t in tracks if t["title"] == "hidden.flac")

        # Create playlist draft -> revert deletes it while version == 1
        d_create = _approve_and_apply(
            api,
            api.post(
                BASE + "/drafts",
                headers=HEADERS,
                json={
                    "kind": "playlist",
                    "title": "New list",
                    "payload": {"name": "Temp Mix", "track_ids": [vis_id]},
                },
            ).json(),
            "pl-create",
        )
        created_pid = d_create["result"]["playlist_id"]
        assert api.get(f"/api/v1/playlists/{created_pid}").status_code == 200
        rev_create = api.post(
            BASE + f"/drafts/{d_create['id']}/revert",
            headers=HEADERS,
            json={"version": d_create["version"]},
        )
        assert rev_create.status_code == 200, rev_create.text
        assert api.get(f"/api/v1/playlists/{created_pid}").status_code == 404

        # Created playlist modified later (version 2) -> 409 draft_revert_conflict
        d_create2 = _approve_and_apply(
            api,
            api.post(
                BASE + "/drafts",
                headers=HEADERS,
                json={
                    "kind": "playlist",
                    "title": "Keep list",
                    "payload": {"name": "Keep Mix", "track_ids": [vis_id]},
                },
            ).json(),
            "pl-create2",
        )
        pid2 = d_create2["result"]["playlist_id"]
        store.edit_tracks(pid2, 1, append=[hid_id])
        conflict_create = api.post(
            BASE + f"/drafts/{d_create2['id']}/revert",
            headers=HEADERS,
            json={"version": d_create2["version"]},
        )
        assert conflict_create.status_code == 409
        assert conflict_create.json()["detail"]["code"] == "draft_revert_conflict"

        # Update playlist that has a missing/invisible track -> both apply & revert keep hidden slot intact
        pl = api.post(
            "/api/v1/playlists",
            headers=HEADERS,
            json={"name": "Before Name", "kind": "manual"},
        ).json()
        store.edit_tracks(pl["id"], pl["version"], append=[hid_id, vis_id])
        hidden_path.unlink()
        scan_library(settings)
        pl_before = store.get(pl["id"])

        d_update = _approve_and_apply(
            api,
            api.post(
                BASE + "/drafts",
                headers=HEADERS,
                json={
                    "kind": "playlist",
                    "title": "Rename playlist",
                    "payload": {
                        "name": "After Name",
                        "playlist_id": pl["id"],
                        "playlist_version": pl_before["version"],
                        "track_ids": [vis_id],
                    },
                },
            ).json(),
            "pl-upd",
        )
        assert store.get(pl["id"])["name"] == "After Name"

        rev_upd = api.post(
            BASE + f"/drafts/{d_update['id']}/revert",
            headers=HEADERS,
            json={"version": d_update["version"]},
        )
        assert rev_upd.status_code == 200, rev_upd.text
        assert store.get(pl["id"])["name"] == "Before Name"
        with service.database.connect() as db:
            raw_ids = [
                r[0]
                for r in db.execute(
                    "SELECT track_id FROM playlist_tracks WHERE playlist_id=? ORDER BY position",
                    (pl["id"],),
                ).fetchall()
            ]
        assert raw_ids == [hid_id, vis_id]


def test_revert_batch_chaining_mixed_libraries_conflict_rollback_and_session_guard(
    settings, authenticated_client, monkeypatch, tmp_path
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    seed_test_music_library(settings, default_access=True, with_source=False)
    music(settings, "lib1.flac", ["Band"], ["Band"])
    scan_library(settings)
    lib2_source = tmp_path / "lib2-source"
    lib2_source.mkdir(parents=True, exist_ok=True)
    fixture_audio = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.flac"

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        created_lib = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Second", "source_roots": [str(lib2_source)]},
        )
        assert created_lib.status_code == 201, created_lib.text
        lib2 = created_lib.json()
        shutil.copyfile(fixture_audio, Path(lib2["managed_root"]) / "lib2.flac")
        scan_library(settings.model_copy(update={"library_dir": Path(lib2["managed_root"])}))

        libs = result(api, token, "list_music_libraries")["items"]
        lib1_id = next(i["id"] for i in libs if i["id"] != lib2["id"])
        t1 = result(api, token, "search_tracks", {"library_id": lib1_id})["items"][0]
        t2 = result(api, token, "search_tracks", {"library_id": lib2["id"]})["items"][0]

        # Sequential edits on t1 (same trace, identical timestamps possible), t2 in lib2, and playlist
        d1 = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Step 1",
                    "library_id": lib1_id,
                    "payload": {
                        "track_id": t1["id"],
                        "metadata_version": 1,
                        "overrides": {"album": "Step 1"},
                    },
                },
            ),
            "b1",
        )
        d2 = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Step 2",
                    "library_id": lib1_id,
                    "payload": {
                        "track_id": t1["id"],
                        "metadata_version": 2,
                        "overrides": {"album": "Step 2"},
                    },
                },
            ),
            "b2",
        )
        # Force identical updated_at on d1 and d2 to test max_applied_version tie-breaker
        with service.database.connect(write=True) as db:
            db.execute(
                "UPDATE agent_drafts SET updated_at=? WHERE id IN (?,?)",
                (d2["updated_at"], d1["id"], d2["id"]),
            )

        d3 = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Lib 2 edit",
                    "library_id": lib2["id"],
                    "payload": {
                        "track_id": t2["id"],
                        "metadata_version": 1,
                        "overrides": {"album": "Lib2 Updated"},
                    },
                },
            ),
            "b3",
        )
        d4 = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "playlist",
                    "title": "Batch PL",
                    "payload": {"name": "Batch PL", "track_ids": [t1["id"]]},
                },
            ),
            "b4",
        )

        # Bearer token blocked from both /revert and /revert-batch
        assert (
            api.post(
                BASE + "/drafts/revert-batch",
                headers=token,
                json={"draft_ids": [d1["id"], d2["id"]]},
            ).status_code
            == 403
        )
        assert (
            api.post(
                BASE + f"/drafts/{d1['id']}/revert",
                headers=token,
                json={"version": d1["version"]},
            ).status_code
            == 403
        )

        # Duplicate IDs rejected with 422
        assert (
            api.post(
                BASE + "/drafts/revert-batch",
                headers=HEADERS,
                json={"draft_ids": [d1["id"], d1["id"]]},
            ).status_code
            == 422
        )

        # Drift on d3 causes entire batch to roll back atomically (nothing reverted!)
        from wildstring.library.scope import library_context

        with library_context("admin", lib2["id"]):
            MetadataEditor(service.repository_for(service.current_actor("admin"))).save(
                t2["id"], MetadataUpdate(version=2, overrides=Overrides(album="Drifted"))
            )
        failed = api.post(
            BASE + "/drafts/revert-batch",
            headers=HEADERS,
            json={"draft_ids": [d1["id"], d2["id"], d3["id"], d4["id"]]},
        )
        assert (
            failed.status_code == 409 and failed.json()["detail"]["code"] == "draft_revert_conflict"
        )
        assert api.get(BASE + f"/drafts/{d1['id']}").json()["status"] == "applied"
        assert api.get(BASE + f"/drafts/{d2['id']}").json()["status"] == "applied"
        assert api.get(f"/api/v1/playlists/{d4['result']['playlist_id']}").status_code == 200

        # Batch of [d1, d2, d4] across chained t1 + playlist succeeds atomically
        ok = api.post(
            BASE + "/drafts/revert-batch",
            headers=HEADERS,
            json={"draft_ids": [d1["id"], d2["id"], d4["id"]]},
        )
        assert ok.status_code == 200, ok.text
        assert set(ok.json()["reverted_ids"]) == {d1["id"], d2["id"], d4["id"]}
        with library_context("admin", lib1_id):
            assert (
                MetadataEditor(service.repository_for(service.current_actor("admin"))).read(
                    t1["id"]
                )["overrides"]
                == {}
            )
        assert api.get(f"/api/v1/playlists/{d4['result']['playlist_id']}").status_code == 404


def test_mcp_revert_draft_privacy_window_permissions_and_notifications(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    music(settings, "mcp-track.flac", ["Artist"], ["Artist"], number=1)
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        # Enable automatic policy for playlist + metadata
        assert (
            api.put(
                BASE + "/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["playlist", "metadata"], "version": 1},
            ).status_code
            == 200
        )
        write_only = create_token(api, ["library:read", "drafts:write"])
        full_tok = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        bearer = full_tok["Authorization"][7:]
        track = result(api, full_tok, "search_tracks")["items"][0]

        # Auto-applied metadata draft
        auto_meta = result(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "metadata",
                "title": "Auto title",
                "payload": {
                    "track_id": track["id"],
                    "metadata_version": 1,
                    "overrides": {"album": "MCP Album"},
                },
            },
        )
        assert auto_meta["status"] == "applied"
        assert auto_meta["revertible"] is True
        assert "revert_values" not in json.dumps(auto_meta)

        # Notification shows draft_revertible=True and draft_version
        inbox_before = api.get(BASE + "/notifications").json()
        applied_notice = next(
            i
            for i in inbox_before["items"]
            if i["draft_id"] == auto_meta["id"] and i["event_type"] == "draft.applied"
        )
        assert applied_notice["draft_revertible"] is True
        assert applied_notice["draft_version"] == auto_meta["version"]
        assert applied_notice["draft_kind"] == "metadata"
        assert applied_notice["read_at"] is None

        # Without drafts:apply scope -> 403
        assert (
            tool(
                api,
                write_only,
                "revert_draft",
                {"draft_id": auto_meta["id"], "version": auto_meta["version"]},
            ).status_code
            == 403
        )

        # Simulate legacy draft (revert_values=NULL) -> 409 draft_not_revertible
        legacy_pl = result(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "playlist",
                "title": "Legacy PL",
                "payload": {"name": "Legacy", "track_ids": [track["id"]]},
            },
        )
        with service.database.connect(write=True) as db:
            db.execute("UPDATE agent_drafts SET revert_values=NULL WHERE id=?", (legacy_pl["id"],))
        assert (
            tool(
                api,
                full_tok,
                "revert_draft",
                {"draft_id": legacy_pl["id"], "version": legacy_pl["version"]},
            ).status_code
            == 409
        )

        # Revert via real HTTP MCP /mcp RPC
        mcp_ok = rpc(
            api,
            bearer,
            "tools/call",
            {
                "name": "revert_draft",
                "arguments": {"draft_id": auto_meta["id"], "version": auto_meta["version"]},
            },
        ).json()["result"]
        assert not mcp_ok.get("isError"), mcp_ok
        reverted_payload = mcp_ok["structuredContent"]["result"]
        assert reverted_payload["status"] == "reverted"
        assert reverted_payload["revertible"] is False
        assert "revert_values" not in json.dumps(reverted_payload)

        # Notifications updated & draft.reverted emitted
        inbox_after = api.get(BASE + "/notifications").json()
        by_type = {
            i["event_type"]: i for i in inbox_after["items"] if i["draft_id"] == auto_meta["id"]
        }
        assert by_type["draft.applied"]["draft_status"] == "reverted"
        assert by_type["draft.applied"]["draft_revertible"] is False
        assert by_type["draft.applied"]["read_at"] is not None
        assert by_type["draft.reverted"]["draft_status"] == "reverted"
        assert by_type["draft.reverted"]["read_at"] is None  # MCP-triggered -> unread alert

        # 7-day window exceeded -> MCP rejected with draft_revert_window_expired, while session succeeds
        expired_pl = result(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "playlist",
                "title": "Old PL",
                "payload": {"name": "Old Mix", "track_ids": [track["id"]]},
            },
        )
        old_stamp = (datetime.now(UTC) - timedelta(days=8)).isoformat()
        with service.database.connect(write=True) as db:
            row = db.execute(
                "SELECT revert_values FROM agent_drafts WHERE id=?", (expired_pl["id"],)
            ).fetchone()
            snap = json.loads(row[0])
            snap["applied_at"] = old_stamp
            db.execute(
                "UPDATE agent_drafts SET revert_values=?, updated_at=? WHERE id=?",
                (json.dumps(snap), old_stamp, expired_pl["id"]),
            )
        expired_res = rpc(
            api,
            bearer,
            "tools/call",
            {
                "name": "revert_draft",
                "arguments": {"draft_id": expired_pl["id"], "version": expired_pl["version"]},
            },
        ).json()["result"]
        assert expired_res["isError"] is True
        assert "draft_revert_window_expired" in expired_res["content"][0]["text"]
        assert (
            api.post(
                BASE + f"/drafts/{expired_pl['id']}/revert",
                headers=HEADERS,
                json={"version": expired_pl["version"]},
            ).status_code
            == 200
        )

        # MCP structured conflicts passthrough on draft_revert_conflict
        conflict_pl = result(
            api,
            full_tok,
            "create_draft",
            {
                "kind": "playlist",
                "title": "Conflict PL",
                "payload": {"name": "C1", "track_ids": [track["id"]]},
            },
        )
        PlaylistStore(service.repository).edit_tracks(
            conflict_pl["result"]["playlist_id"], 1, append=[track["id"]]
        )
        mcp_conflict = rpc(
            api,
            bearer,
            "tools/call",
            {
                "name": "revert_draft",
                "arguments": {"draft_id": conflict_pl["id"], "version": conflict_pl["version"]},
            },
        ).json()["result"]
        assert mcp_conflict["isError"] is True
        assert mcp_conflict["structuredContent"]["error"] == "draft_revert_conflict"
        assert (
            mcp_conflict["structuredContent"]["conflicts"][0]["object_id"]
            == conflict_pl["result"]["playlist_id"]
        )

        # Another user cannot see or revert owner's draft
        created = api.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "other_revert",
                "password": "other-password-123",
                "profile": "listener",
            },
        )
        assert created.status_code == 201
        with TestClient(api.app) as other:
            assert (
                other.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={"username": "other_revert", "password": "other-password-123"},
                ).status_code
                == 200
            )
            otok = create_token(other, ["library:read", "drafts:write", "drafts:apply"])
            assert (
                tool(
                    other,
                    otok,
                    "revert_draft",
                    {"draft_id": conflict_pl["id"], "version": conflict_pl["version"]},
                ).status_code
                == 404
            )


def test_web_cross_library_revert_and_revoked_access(
    settings, authenticated_client, monkeypatch, tmp_path
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    seed_test_music_library(settings, default_access=False, with_source=True)
    music(settings, "web-lib1.flac", ["Alpha"], ["Alpha"], album="Album 1")
    scan_library(settings)

    lib2_source = tmp_path / "web-lib2-src"
    lib2_source.mkdir()

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        lib1_id = api.get("/api/v1/libraries").json()[0]["id"]
        created_lib2 = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Web Lib 2", "source_roots": [str(lib2_source)]},
        )
        assert created_lib2.status_code == 201, created_lib2.text
        lib2 = created_lib2.json()
        lib2_root = settings.model_copy(update={"library_dir": Path(lib2["managed_root"])})
        music(lib2_root, "web-lib2-a.flac", ["Beta"], ["Beta"], album="Album 2A")
        music(lib2_root, "web-lib2-b.flac", ["Beta"], ["Beta"], album="Album 2B")
        scan_library(lib2_root)

        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        t1 = result(api, token, "search_tracks", {"library_id": lib1_id})["items"][0]
        lib2_tracks = sorted(
            result(api, token, "search_tracks", {"library_id": lib2["id"]})["items"],
            key=lambda item: item["title"],
        )
        t2, t2_single = lib2_tracks[0], lib2_tracks[1]

        d1 = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Lib1 Update",
                    "library_id": lib1_id,
                    "payload": {
                        "track_id": t1["id"],
                        "metadata_version": 1,
                        "overrides": {"album": "Lib1 After"},
                    },
                },
            ),
            "web-cross-1",
        )
        d2 = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Lib2 Update",
                    "library_id": lib2["id"],
                    "payload": {
                        "track_id": t2["id"],
                        "metadata_version": 1,
                        "overrides": {"album": "Lib2 After"},
                    },
                },
            ),
            "web-cross-2",
        )
        d2_single = _approve_and_apply(
            api,
            result(
                api,
                token,
                "create_draft",
                {
                    "kind": "metadata",
                    "title": "Lib2 Single",
                    "library_id": lib2["id"],
                    "payload": {
                        "track_id": t2_single["id"],
                        "metadata_version": 1,
                        "overrides": {"album": "Lib2 Single"},
                    },
                },
            ),
            "web-cross-2b",
        )

        # Even when Web header pins X-Wildstring-Library=lib1_id, single revert on lib2 works.
        web_headers = HEADERS | {"X-Wildstring-Library": lib1_id}
        single_ok = api.post(
            BASE + f"/drafts/{d2_single['id']}/revert",
            headers=web_headers,
            json={"version": d2_single["version"]},
        )
        assert single_ok.status_code == 200, single_ok.text
        assert single_ok.json()["status"] == "reverted"

        # Disabling lib2 revokes visibility -> revert-batch must fail atomically and keep d1/d2 applied.
        with service.database.connect(write=True) as db:
            db.execute("UPDATE libraries SET enabled=0 WHERE id=?", (lib2["id"],))
        revoked_batch = api.post(
            BASE + "/drafts/revert-batch",
            headers=web_headers,
            json={"draft_ids": [d1["id"], d2["id"]]},
        )
        assert revoked_batch.status_code == 404
        assert (
            api.get(BASE + f"/drafts/{d1['id']}", headers=web_headers).json()["status"] == "applied"
        )
        with service.database.connect() as db:
            assert (
                db.execute("SELECT status FROM agent_drafts WHERE id=?", (d2["id"],)).fetchone()[0]
                == "applied"
            )

        # Re-enable lib2 -> grouped batch undo succeeds even with X-Wildstring-Library=lib1_id.
        with service.database.connect(write=True) as db:
            db.execute("UPDATE libraries SET enabled=1 WHERE id=?", (lib2["id"],))
        batch_ok = api.post(
            BASE + "/drafts/revert-batch",
            headers=web_headers,
            json={"draft_ids": [d1["id"], d2["id"]]},
        )
        assert batch_ok.status_code == 200, batch_ok.text
        assert set(batch_ok.json()["reverted_ids"]) == {d1["id"], d2["id"]}
        assert (
            api.get(
                f"/api/v1/tracks/{t2['id']}", headers={"X-Wildstring-Library": lib2["id"]}
            ).json()["album"]
            != "Lib2 After"
        )


def test_uploaded_cover_and_sidecar_retention_through_revert(
    settings, authenticated_client, monkeypatch
):
    from test_providers import RECORDING, enable

    from wildstring.library.sidecar import export_music

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)
    music(settings, "Artist/Album/01.flac", ["Artist"], ["Artist"], album="Album", number=1)
    scan_library(settings)

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        track = api.get("/api/v1/tracks").json()["items"][0]
        album_id = track["album_id"]
        red_png = image("red")
        up = api.post(
            f"/api/v1/manage/albums/{album_id}/cover",
            headers=HEADERS,
            files={"file": ("cover.png", red_png, "image/png")},
            data={"save_sidecar": "false"},
        )
        assert up.status_code == 200, up.text
        orig_sha = up.json()["image_sha256"]
        artwork_dir = settings.data_dir / "artwork"
        # Simulate a legacy upload whose only remaining copy is the portable sidecar.
        assert (settings.library_dir / "Artist/Album/.wildstring/cover.jpg").is_file()
        (artwork_dir / orig_sha).unlink()

        providers = api.app.state.providers
        assert enable(api, auto_new=False).status_code == 200
        url = f"https://coverartarchive.org/release/{RECORDING}/67890.jpg"
        providers.suggestions = lambda _, **_kwargs: (
            [
                (
                    "musicbrainz",
                    f"https://musicbrainz.org/recording/{RECORDING}",
                    {"album": "Album Updated"},
                    url,
                    {},
                )
            ],
            [],
        )
        monkeypatch.setattr(providers, "cover_data", lambda _url: (image("blue"), b"thumb"))
        providers.enqueue([track["id"]])
        providers.step()
        cand = api.get(f"/api/v1/manage/providers/tracks/{track['id']}").json()["suggestions"][0]
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )

        # Case 1: cover draft replacing an uploaded/sidecar cover
        cover_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Replace uploaded cover",
                "payload": {
                    "suggestion_id": cand["id"],
                    "metadata_version": cand["metadata_version"],
                },
            },
        )
        applied_cover = _approve_and_apply(api, cover_draft, "sidecar-cov")
        assert (artwork_dir / orig_sha).is_file()

        # Re-running sidecar export while draft is applied must retain orig_sha in artwork/
        lib_id = api.get("/api/v1/libraries").json()[0]["id"]
        export_music(service.database, settings.library_dir, lib_id)
        assert (artwork_dir / orig_sha).is_file()

        reverted = api.post(
            BASE + f"/drafts/{applied_cover['id']}/revert",
            headers=HEADERS,
            json={"version": applied_cover["version"]},
        )
        assert reverted.status_code == 200, reverted.text
        with service.database.connect() as db:
            row = db.execute(
                "SELECT filename, source_url FROM artwork_choices WHERE track_id=?",
                (track["id"],),
            ).fetchone()
            assert row["filename"] == orig_sha
            assert row["source_url"] == "upload"

        history = api.get(f"/api/v1/manage/albums/{album_id}/history?kind=cover").json()["items"]
        assert [e["source"] for e in history] == ["agent_revert", "agent_draft", "manual"]
        assert history[0]["source_ref"] == history[1]["source_ref"] == applied_cover["id"]

        # Case 2: metadata_batch with linked cover replacing uploaded/sidecar cover
        providers.enqueue([track["id"]])
        providers.step()
        all_suggs = api.get(f"/api/v1/manage/providers/tracks/{track['id']}").json()["suggestions"]
        cand2 = next(s for s in all_suggs if s["metadata_version"] == 4)
        child_cover = result(
            api,
            token,
            "create_draft",
            {
                "kind": "cover",
                "title": "Linked cover",
                "payload": {
                    "suggestion_id": cand2["id"],
                    "metadata_version": cand2["metadata_version"],
                },
            },
        )
        batch_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "metadata_batch",
                "title": "Linked batch",
                "payload": {
                    "items": [
                        {
                            "track_id": track["id"],
                            "metadata_version": cand2["metadata_version"],
                            "overrides": {"album": "Album After"},
                        }
                    ],
                    "cover_draft_id": child_cover["id"],
                },
            },
        )
        applied_batch = _approve_and_apply(api, batch_draft, "sidecar-batch")
        assert (artwork_dir / orig_sha).is_file()

        # Genuine loss of pinned blob still fails loudly with 409 cover_snapshot_unavailable
        saved_bytes = (artwork_dir / orig_sha).read_bytes()
        (artwork_dir / orig_sha).unlink()
        missing = api.post(
            BASE + f"/drafts/{applied_batch['id']}/revert",
            headers=HEADERS,
            json={"version": applied_batch["version"]},
        )
        assert (
            missing.status_code == 409 and missing.json()["detail"] == "cover_snapshot_unavailable"
        )

        # Once blob is present, revert succeeds and restores orig_sha
        Selections = CoverSelections(providers)
        Selections.store(saved_bytes)
        batch_ok = api.post(
            BASE + f"/drafts/{applied_batch['id']}/revert",
            headers=HEADERS,
            json={"version": applied_batch["version"]},
        )
        assert batch_ok.status_code == 200, batch_ok.text


def test_lyric_draft_apply_version_guard_and_multilib_candidate_scope(
    settings, authenticated_client, monkeypatch, tmp_path
):
    from wildstring.library.scope import library_context
    from wildstring.source_models import LyricChoice

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)
    seed_test_music_library(settings, default_access=False, with_source=True)
    music(settings, "lyric-guard-1.flac", ["Band 1"], ["Band 1"])
    scan_library(settings)

    lib2_src = tmp_path / "lyr-lib2-src"
    lib2_src.mkdir()
    fixture_mp3 = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.mp3"

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        lib1_id = api.get("/api/v1/libraries").json()[0]["id"]
        lib2 = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Lyric Lib 2", "source_roots": [str(lib2_src)]},
        ).json()
        shutil.copyfile(fixture_mp3, Path(lib2["managed_root"]) / "lyric-guard-2.mp3")
        scan_library(settings.model_copy(update={"library_dir": Path(lib2["managed_root"])}))

        assert api.post(PLUGINS + "/import", headers=HEADERS, content=package()).status_code == 200
        assert (
            api.put(
                PLUGINS + "/fixture-source", headers=HEADERS, json={"version": 1, "enabled": True}
            ).status_code
            == 200
        )
        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        t1 = result(api, token, "search_tracks", {"library_id": lib1_id})["items"][0]
        t2 = result(api, token, "search_tracks", {"library_id": lib2["id"]})["items"][0]

        result(api, token, "request_lyrics_lookup", {"track_id": t1["id"], "library_id": lib1_id})
        assert api.app.state.providers.sources.step()
        cand1 = result(
            api, token, "get_lyric_candidates", {"track_id": t1["id"], "library_id": lib1_id}
        )["items"][0]

        # Create draft, then edit DB lyrics manually before applying -> apply must fail 409!
        stale_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics",
                "title": "Apply before manual edit",
                "library_id": lib1_id,
                "payload": {
                    "candidate_id": cand1["id"],
                    "version": cand1["lyrics_version"],
                    "file_version": cand1["file_version"],
                    "offset_ms": 0,
                },
            },
        )
        with library_context("admin", lib1_id):
            le = LyricsEditor(service.repository_for(service.current_actor("admin")))
            cur = le.read(t1["id"])
            le.save(
                t1["id"],
                LyricsUpdate(
                    version=cur["version"],
                    file_version=cur["file_version"],
                    text="[00:01.00]Manual Newer Lyrics",
                ),
            )
        assert (
            api.post(
                BASE + f"/drafts/{stale_draft['id']}/approve",
                headers=HEADERS,
                json={"version": stale_draft["version"]},
            ).status_code
            == 200
        )
        conflict = api.post(
            BASE + f"/drafts/{stale_draft['id']}/apply",
            headers=HEADERS,
            json={"version": stale_draft["version"], "idempotency_key": "stale-lyr-apply"},
        )
        assert (
            conflict.status_code == 409 and conflict.json()["detail"] == "lyrics_version_conflict"
        )
        assert (
            "Manual Newer Lyrics"
            in api.get(
                f"/api/v1/tracks/{t1['id']}/lyrics", headers={"X-Wildstring-Library": lib1_id}
            ).text
        )

        # Interactive sources.apply without scan_item keeps its existing behavior on cand1
        with library_context("admin", lib1_id):
            applied_direct = api.app.state.providers.sources.apply(
                cand1["id"],
                LyricChoice(version=2, file_version=cand1["file_version"]),
            )
            assert applied_direct["version"] == 3

        # Multi-library: create lyrics draft from lib2 candidate WITHOUT passing library_id!
        result(
            api, token, "request_lyrics_lookup", {"track_id": t2["id"], "library_id": lib2["id"]}
        )
        assert api.app.state.providers.sources.step()
        cand2 = result(
            api, token, "get_lyric_candidates", {"track_id": t2["id"], "library_id": lib2["id"]}
        )["items"][0]

        # Mismatched explicit library_id=lib1_id must reject
        mismatch = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics",
                "title": "Wrong lib",
                "library_id": lib1_id,
                "payload": {
                    "candidate_id": cand2["id"],
                    "version": cand2["lyrics_version"],
                    "file_version": cand2["file_version"],
                    "offset_ms": 0,
                },
            },
        )
        assert mismatch.status_code == 404

        # Omitting library_id derives lib2 from candidate_id and reverts cleanly via session
        derived = result(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics",
                "title": "Derived lib2 lyrics",
                "payload": {
                    "candidate_id": cand2["id"],
                    "version": cand2["lyrics_version"],
                    "file_version": cand2["file_version"],
                    "offset_ms": 0,
                },
            },
        )
        with service.database.connect() as db:
            assert (
                db.execute(
                    "SELECT library_id FROM agent_drafts WHERE id=?", (derived["id"],)
                ).fetchone()[0]
                == lib2["id"]
            )
        app_res = api.post(
            BASE + f"/drafts/{derived['id']}/accept",
            headers=HEADERS | {"X-Wildstring-Library": lib1_id},
            json={"version": derived["version"], "idempotency_key": "derived-lib2-lyr"},
        )
        assert app_res.status_code == 200, app_res.text
        rev_res = api.post(
            BASE + f"/drafts/{app_res.json()['id']}/revert",
            headers=HEADERS | {"X-Wildstring-Library": lib1_id},
            json={"version": app_res.json()["version"]},
        )
        assert rev_res.status_code == 200, rev_res.text
        assert rev_res.json()["status"] == "reverted"


def test_lyrics_batch_manual_only_atomic_apply_revert_and_mcp_gate(
    settings, authenticated_client, monkeypatch, tmp_path
):
    import io
    from zipfile import ZipFile

    from test_source_plugins import MANIFEST

    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(Management, "start", lambda self: None)
    monkeypatch.setattr("wildstring.plugin_rate.permit", lambda *a, **k: 0)

    seed_test_music_library(settings, default_access=False, with_source=True)
    path_a = music(settings, "lb-a.flac", ["Band"], ["Band"], album="Batch Album", number=1)
    music(settings, "lb-b.flac", ["Band"], ["Band"], album="Batch Album", number=2)
    scan_library(settings)

    lib2_source = tmp_path / "lb-lib2-src"
    lib2_source.mkdir()

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        lib1_id = api.get("/api/v1/libraries").json()[0]["id"]

        # Create second library to test multi-lib scan_id scope inference & cross-lib isolation
        lib2 = api.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "LB Lib 2", "source_roots": [str(lib2_source)]},
        ).json()
        lib2_root = settings.model_copy(update={"library_dir": Path(lib2["managed_root"])})
        music(lib2_root, "lb-other.flac", ["Band"], ["Band"], album="Other Lib Album")
        scan_library(lib2_root)

        token = create_token(
            api, ["library:read", "library:manage", "drafts:write", "drafts:apply"]
        )
        tracks = sorted(
            result(api, token, "search_tracks", {"library_id": lib1_id})["items"],
            key=lambda item: item["title"],
        )
        ta, tb = tracks[0], tracks[1]

        adapter = f"""
class Plugin:
    def search(self, context, query):
        if "lb-a" in query:
            return [{{
                "id": "lb-a.flac",
                "title": "lb-a.flac",
                "artists": ["Band"],
                "duration_ms": {ta["duration_ms"]},
                "source_url": "https://example.com/a",
            }}]
        return [{{
            "id": "lb-b.flac",
            "title": "lb-b.flac",
            "artists": ["Band"],
            "duration_ms": {tb["duration_ms"]},
            "source_url": "https://example.com/b",
        }}]
    def metadata(self, context, request):
        return []
    def lyrics(self, context, candidate):
        return {{
            "format": "qrc",
            "original": "[00:01.00]" + candidate["id"],
            "normalized": {{
                "format": "qrc",
                "kind": "synced",
                "layers": {{"translation": [{{"time_ms": 1000, "text": "译文 " + candidate["id"]}}]}},
                "lines": [{{"time_ms": 1000, "end_ms": 2000, "text": candidate["id"], "words": [{{"start_ms": 1000, "end_ms": 2000, "text": candidate["id"]}}]}}],
            }},
        }}
"""
        pkg = io.BytesIO()
        with ZipFile(pkg, "w") as archive:
            archive.writestr("manifest.json", json.dumps(MANIFEST))
            archive.writestr("adapter.py", adapter)

        assert (
            api.post(PLUGINS + "/import", headers=HEADERS, content=pkg.getvalue()).status_code
            == 200
        )
        assert (
            api.put(
                PLUGINS + "/fixture-source", headers=HEADERS, json={"version": 1, "enabled": True}
            ).status_code
            == 200
        )

        # Seed prior lyrics on tb so revert tests both existed=False (ta) and existed=True (tb)
        from wildstring.library.scope import library_context

        with library_context("admin", lib1_id):
            le = LyricsEditor(service.repository)
            b_info = le.read(tb["id"])
            le.save(
                tb["id"],
                LyricsUpdate(
                    version=b_info["version"],
                    file_version=b_info["file_version"],
                    text="[00:01.00]Original B",
                ),
            )

        # Policy rejects lyrics_batch from automatic kinds
        bad_policy = api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={"mode": "automatic", "kinds": ["lyrics", "lyrics_batch"], "version": 1},
        )
        assert bad_policy.status_code == 403 and bad_policy.json()["detail"] == "admin_required"
        assert (
            api.put(
                BASE + "/application-policy",
                headers=HEADERS,
                json={"mode": "automatic", "kinds": ["playlist", "lyrics", "cover"], "version": 1},
            ).status_code
            == 200
        )

        scans = api.app.state.providers.sources.scans

        def run_scan(*, force=False):
            scan_obj = result(
                api,
                token,
                "submit_lyric_scan",
                {
                    "library_id": lib1_id,
                    "mode": "upgrade",
                    "goal": 5,
                    "rate_profile": "custom",
                    "interval_seconds": 1,
                    "force": force,
                },
            )
            for _ in range(15):
                with service.database.connect(write=True) as db:
                    db.execute("UPDATE plugin_request_gates SET next_at=0")
                    db.execute(
                        "UPDATE lyric_scan_items SET next_at=0 WHERE batch_id=?",
                        (scan_obj["id"],),
                    )
                scans.step()
                cur_state = result(
                    api,
                    token,
                    "get_lyric_scan",
                    {"task_id": scan_obj["id"], "library_id": lib1_id},
                )
                if cur_state["status"] == "completed":
                    assert cur_state["counts"] == {"ready": 2}, cur_state
                    return scan_obj, {row["track_id"]: row for row in cur_state["items"]}
            raise AssertionError(cur_state)

        scan, scan_items = run_scan()
        ia, ib = scan_items[ta["id"]], scan_items[tb["id"]]

        # Invalid payloads: duplicate item_id, mismatched candidate_id, wrong library_id, locked track
        dup_res = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Dup item",
                "library_id": lib1_id,
                "payload": {
                    "scan_id": scan["id"],
                    "items": [
                        {"item_id": ia["id"], "candidate_id": ia["candidate_id"]},
                        {"item_id": ia["id"], "candidate_id": ia["candidate_id"]},
                    ],
                },
            },
        )
        assert dup_res.status_code == 422 and dup_res.json()["detail"] == "duplicate_scan_item"

        mismatch_cand = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Wrong cand",
                "library_id": lib1_id,
                "payload": {
                    "scan_id": scan["id"],
                    "items": [{"item_id": ia["id"], "candidate_id": ib["candidate_id"]}],
                },
            },
        )
        assert (
            mismatch_cand.status_code == 409
            and mismatch_cand.json()["detail"] == "lyric_scan_item_not_ready"
        )

        cross_lib = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Wrong lib",
                "library_id": lib2["id"],
                "payload": {
                    "scan_id": scan["id"],
                    "items": [{"item_id": ia["id"], "candidate_id": ia["candidate_id"]}],
                },
            },
        )
        assert cross_lib.status_code == 404

        lock_url = f"/api/v1/manage/tracks/{tb['id']}/lyric-lock"
        lock_hdrs = HEADERS | {"X-Wildstring-Library": lib1_id}
        lock_info = api.get(lock_url, headers=lock_hdrs).json()
        assert (
            api.put(lock_url, headers=lock_hdrs, json=lock_info | {"locked": True}).status_code
            == 200
        )
        locked_res = tool(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Locked item",
                "library_id": lib1_id,
                "payload": {
                    "scan_id": scan["id"],
                    "items": [{"item_id": ib["id"], "candidate_id": ib["candidate_id"]}],
                },
            },
        )
        assert locked_res.status_code == 409 and locked_res.json()["detail"] == "lyrics_locked"
        lock_info = api.get(lock_url, headers=lock_hdrs).json()
        assert (
            api.put(lock_url, headers=lock_hdrs, json=lock_info | {"locked": False}).status_code
            == 200
        )

        # Valid lyrics_batch created WITHOUT explicit library_id (inferred from scan_id)
        # Remains 'pending' even in automatic mode with drafts:apply, and emits preview_digest
        batch_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Batch Lyrics Upgrade",
                "payload": {
                    "scan_id": scan["id"],
                    "items": [
                        {"item_id": ia["id"], "candidate_id": ia["candidate_id"], "offset_ms": 0},
                        {"item_id": ib["id"], "candidate_id": ib["candidate_id"], "offset_ms": 50},
                    ],
                },
            },
        )
        assert batch_draft["status"] == "pending"
        assert batch_draft["preview_digest"]
        full_batch = result(api, token, "get_draft", {"draft_id": batch_draft["id"]})
        assert full_batch["before"]["count"] == 2
        assert len(full_batch["before"]["items"]) == 2
        assert full_batch["before"]["items"][1]["candidate_lines"]

        # Accept without preview_digest is rejected (409 draft_preview_required)
        no_preview = api.post(
            BASE + f"/drafts/{batch_draft['id']}/accept",
            headers=HEADERS,
            json={"version": batch_draft["version"], "idempotency_key": "lb-no-preview"},
        )
        assert (
            no_preview.status_code == 409
            and no_preview.json()["detail"] == "draft_preview_required"
        )

        # Simulate drift on tb -> entire batch apply rolls back cleanly without applying ta!
        with library_context("admin", lib1_id):
            b_cur = le.read(tb["id"])
            le.save(
                tb["id"],
                LyricsUpdate(
                    version=b_cur["version"],
                    file_version=b_cur["file_version"],
                    text="[00:02.00]Concurrent Edit",
                ),
            )
        stale_apply = api.post(
            BASE + f"/drafts/{batch_draft['id']}/accept",
            headers=HEADERS,
            json={
                "version": batch_draft["version"],
                "idempotency_key": "lb-stale-apply",
                "preview_digest": batch_draft["preview_digest"],
            },
        )
        assert (
            stale_apply.status_code == 409
            and stale_apply.json()["detail"] == "lyrics_version_conflict"
        )
        with library_context("admin", lib1_id):
            assert le.read(ta["id"])["override"] is None
        post_fail_scan = result(
            api, token, "get_lyric_scan", {"task_id": scan["id"], "library_id": lib1_id}
        )
        assert post_fail_scan["counts"] == {"ready": 2}

        # Re-scan after edit to get fresh ready items for atomic apply + revert test
        scan2, s2_items = run_scan(force=True)
        ia2, ib2 = s2_items[ta["id"]], s2_items[tb["id"]]

        fresh_draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Batch Lyrics Upgrade 2",
                "payload": {
                    "scan_id": scan2["id"],
                    "items": [
                        {"item_id": ia2["id"], "candidate_id": ia2["candidate_id"], "offset_ms": 0},
                        {"item_id": ib2["id"], "candidate_id": ib2["candidate_id"], "offset_ms": 0},
                    ],
                },
            },
        )
        accepted = api.post(
            BASE + f"/drafts/{fresh_draft['id']}/accept",
            headers=HEADERS,
            json={
                "version": fresh_draft["version"],
                "idempotency_key": "lb-good-apply",
                "preview_digest": fresh_draft["preview_digest"],
            },
        )
        assert accepted.status_code == 200, accepted.text
        applied = accepted.json()
        assert applied["status"] == "applied"
        assert applied["revertible"] is True
        assert applied["result"]["scan_id"] == scan2["id"]
        assert set(applied["result"]["track_ids"]) == {ta["id"], tb["id"]}

        # MCP revert_draft must reject lyrics_batch via explicit allowlist
        mcp_blocked = tool(
            api,
            token,
            "revert_draft",
            {"draft_id": applied["id"], "version": applied["version"]},
        )
        assert (
            mcp_blocked.status_code == 403
            and mcp_blocked.json()["detail"] == "draft_revert_session_required"
        )

        # Clean session revert restores existed=False (ta) and existed=True (tb) + scan status='restored'
        reverted = api.post(
            BASE + f"/drafts/{applied['id']}/revert",
            headers=HEADERS,
            json={"version": applied["version"]},
        )
        assert reverted.status_code == 200, reverted.text
        rev_data = reverted.json()
        assert rev_data["status"] == "reverted"
        assert rev_data["revertible"] is False
        assert rev_data["reverted_at"] is not None
        with library_context("admin", lib1_id):
            assert le.read(ta["id"])["override"] is None
            assert le.read(tb["id"])["override"] == "[00:02.00]Concurrent Edit"
        with service.database.connect() as db:
            restored_rows = db.execute(
                "SELECT id,status,updated_at FROM lyric_scan_items WHERE batch_id=?",
                (scan2["id"],),
            ).fetchall()
            assert {r["status"] for r in restored_rows} == {"restored"}
            assert all(isinstance(r["updated_at"], float) for r in restored_rows)
        re_revert = api.post(
            BASE + f"/drafts/{rev_data['id']}/revert",
            headers=HEADERS,
            json={"version": rev_data["version"]},
        )
        assert (
            re_revert.status_code == 409 and re_revert.json()["detail"] == "draft_already_reverted"
        )

        # Third scan to test atomic revert conflict (1 of 2 items drifted -> 409 draft_revert_conflict, neither modified)
        scan3, s3_items = run_scan(force=True)
        ia3, ib3 = s3_items[ta["id"]], s3_items[tb["id"]]
        d3 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Batch Lyrics Conflict Check",
                "payload": {
                    "scan_id": scan3["id"],
                    "items": [
                        {"item_id": ia3["id"], "candidate_id": ia3["candidate_id"], "offset_ms": 0},
                        {"item_id": ib3["id"], "candidate_id": ib3["candidate_id"], "offset_ms": 0},
                    ],
                },
            },
        )
        applied3 = api.post(
            BASE + f"/drafts/{d3['id']}/accept",
            headers=HEADERS,
            json={
                "version": d3["version"],
                "idempotency_key": "lb-apply-3",
                "preview_digest": d3["preview_digest"],
            },
        ).json()
        with library_context("admin", lib1_id):
            ta_before_conflict = le.read(ta["id"])["version"]
            tb_cur = le.read(tb["id"])
            le.save(
                tb["id"],
                LyricsUpdate(
                    version=tb_cur["version"],
                    file_version=tb_cur["file_version"],
                    text="[00:05.00]Drifted B After Batch",
                ),
            )
        conflict_rev = api.post(
            BASE + f"/drafts/{applied3['id']}/revert",
            headers=HEADERS,
            json={"version": applied3["version"]},
        )
        assert conflict_rev.status_code == 409
        assert conflict_rev.json()["detail"]["code"] == "draft_revert_conflict"
        assert conflict_rev.json()["detail"]["conflicts"][0]["object_id"] == tb["id"]
        with library_context("admin", lib1_id):
            ta_cur = le.read(ta["id"])
            assert ta_cur["version"] == ta_before_conflict
            le.save(
                ta["id"],
                LyricsUpdate(
                    version=ta_cur["version"],
                    file_version=ta_cur["file_version"],
                    text="[00:01.00]Reset A",
                ),
            )

        # Fourth scan to test underlying audio file change triggers 409 lyrics_file_changed without touching sibling
        scan4, s4_items = run_scan(force=True)
        ia4, ib4 = s4_items[ta["id"]], s4_items[tb["id"]]
        d4 = result(
            api,
            token,
            "create_draft",
            {
                "kind": "lyrics_batch",
                "title": "Batch Lyrics File Change Check",
                "payload": {
                    "scan_id": scan4["id"],
                    "items": [
                        {"item_id": ia4["id"], "candidate_id": ia4["candidate_id"], "offset_ms": 0},
                        {"item_id": ib4["id"], "candidate_id": ib4["candidate_id"], "offset_ms": 0},
                    ],
                },
            },
        )
        applied4 = api.post(
            BASE + f"/drafts/{d4['id']}/accept",
            headers=HEADERS,
            json={
                "version": d4["version"],
                "idempotency_key": "lb-apply-4",
                "preview_digest": d4["preview_digest"],
            },
        ).json()
        with library_context("admin", lib1_id):
            tb_ver_before_file_err = le.read(tb["id"])["version"]
        put_lyrics(path_a, "[00:09.00]Edited Disk File")
        scan_library(settings)
        changed_rev = api.post(
            BASE + f"/drafts/{applied4['id']}/revert",
            headers=HEADERS,
            json={"version": applied4["version"]},
        )
        assert (
            changed_rev.status_code == 409 and changed_rev.json()["detail"] == "lyrics_file_changed"
        )
        with library_context("admin", lib1_id):
            assert le.read(tb["id"])["version"] == tb_ver_before_file_err
