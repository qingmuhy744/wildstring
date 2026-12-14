"""Tests for Schema 77 edit_history migration, track history recording, and restore flows."""

from __future__ import annotations

import io
import json
import sqlite3
from pathlib import Path
from uuid import uuid4
from zipfile import ZipFile

from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from test_multiple_libraries import listener
from test_personal_library import HEADERS, music
from test_providers import RECORDING, enable
from test_source_plugins import BASE as PLUGINS
from test_source_plugins import MANIFEST as PLUGIN_MANIFEST
from test_users import login, new_user

from wildstring.agent_platform import AgentPlatform
from wildstring.database import SCHEMA_VERSION, Database
from wildstring.library.rebind import stage_metadata
from wildstring.library.scanner import scan_library
from wildstring.library.sidecar import album_folder, export_music, restore_music_track
from wildstring.providers import Providers


def _approve_and_apply_draft(api, payload):
    draft_res = api.post("/api/v1/agent/drafts", headers=HEADERS, json=payload)
    assert draft_res.status_code == 200, draft_res.text
    draft = draft_res.json()
    if draft["status"] == "pending":
        approve_res = api.post(
            f"/api/v1/agent/drafts/{draft['id']}/approve",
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
        assert approve_res.status_code == 200, approve_res.text
        draft = approve_res.json()
    apply_res = api.post(
        f"/api/v1/agent/drafts/{draft['id']}/apply",
        headers=HEADERS,
        json={
            "version": draft["version"],
            "idempotency_key": f"eh-{draft['id']}",
            **({"preview_digest": draft["preview_digest"]} if draft.get("preview_digest") else {}),
        },
    )
    assert apply_res.status_code == 200, apply_res.text
    return apply_res.json()


def _install_lyric_source_plugin(api, track: dict):
    adapter = f"""
class Plugin:
    def search(self, context, query):
        return [{{"id": "c1", "title": {track["title"]!r}, "artists": {track["artists"]!r}, "duration_ms": {track["duration_ms"]}, "source_url": "https://example.com/c1"}}]
    def metadata(self, context, request):
        return [{{"id": "c1", "title": {track["title"]!r}, "artists": {track["artists"]!r}, "duration_ms": {track["duration_ms"]}, "fields": {{"title": {track["title"]!r}, "artists": {track["artists"]!r}}}, "source_url": "https://example.com/c1"}}]
    def lyrics(self, context, candidate):
        return {{"original": "[00:01.00]源插件首句\\n[00:02.00]源插件次句", "normalized": {{"kind": "synced", "format": "krc", "lines": [{{"time_ms": 1000, "text": "源插件首句", "words": [{{"start_ms": 1000, "end_ms": 2000, "text": "源插件首句"}}]}}], "layers": {{"translation": [{{"time_ms": 1000, "text": "源插件译文"}}]}}}}}}
"""
    output = io.BytesIO()
    with ZipFile(output, "w") as archive:
        archive.writestr("manifest.json", json.dumps(PLUGIN_MANIFEST))
        archive.writestr("adapter.py", adapter)
    imp = api.post(PLUGINS + "/import", content=output.getvalue(), headers=HEADERS)
    assert imp.status_code == 200, imp.text
    plugin_id = imp.json()["id"]
    en = api.put(
        PLUGINS + f"/{plugin_id}",
        headers=HEADERS,
        json={"enabled": True, "version": imp.json()["version"]},
    )
    assert en.status_code == 200, en.text
    return plugin_id


def test_schema_76_to_77_drops_metadata_history_and_creates_edit_history(settings):
    music(settings, "migrate.flac", ["Alpha"], ["Alpha"])
    scan_library(settings)
    db = Database(settings.data_dir)
    with db.connect(scoped=False) as conn:
        track = conn.execute("SELECT id FROM tracks LIMIT 1").fetchone()
        assert track is not None
        track_id = track["id"]

    # Downgrade DB layout to v76 with legacy metadata_history and no edit_history.
    with sqlite3.connect(db.path) as raw:
        raw.execute("PRAGMA foreign_keys = OFF")
        raw.execute("DROP TABLE IF EXISTS edit_history")
        raw.execute(
            """CREATE TABLE metadata_history (
                id TEXT PRIMARY KEY,
                track_id TEXT NOT NULL,
                user_id TEXT NOT NULL,
                before_values TEXT NOT NULL,
                after_version INTEGER NOT NULL,
                created_at TEXT NOT NULL,
                undone INTEGER NOT NULL DEFAULT 0
            )"""
        )
        raw.execute(
            "INSERT INTO metadata_history VALUES ('old-1', ?, 'admin', '{}', 2, '2026-01-01', 0)",
            (track_id,),
        )
        raw.execute("PRAGMA user_version = 76")

    db.initialize()
    db.initialize()  # idempotent check

    with db.connect(scoped=False) as conn:
        version = conn.execute("PRAGMA user_version").fetchone()[0]
        assert version == SCHEMA_VERSION == 77
        legacy_table = conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='metadata_history'"
        ).fetchone()
        assert legacy_table is None
        new_table = conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='edit_history'"
        ).fetchone()
        assert new_table is not None
        indexes = {
            r["name"]
            for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='edit_history'"
            ).fetchall()
        }
        assert {
            "edit_history_object",
            "edit_history_created",
            "edit_history_library_kind",
        } <= indexes
        surviving = conn.execute("SELECT id FROM tracks WHERE id=?", (track_id,)).fetchone()
        assert surviving is not None


def test_track_metadata_all_sources_noop_cap_and_restore_redo(
    settings, authenticated_client, monkeypatch
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    path = music(settings, "Artist/Album/01.flac", ["Band"], ["Band"], album="Original Album")
    scan_library(settings)

    with authenticated_client(settings) as api:
        track = api.get("/api/v1/tracks").json()["items"][0]
        tid = track["id"]
        meta_url = f"/api/v1/manage/tracks/{tid}/metadata"

        # 1. Manual edit records history; identical no-op edit does not record duplicate row.
        initial = api.get(meta_url).json()
        res1 = api.put(
            meta_url,
            headers=HEADERS,
            json={"version": initial["version"], "overrides": {"title": "Manual Title"}},
        )
        assert res1.status_code == 200
        noop = api.put(
            meta_url,
            headers=HEADERS,
            json={"version": res1.json()["version"], "overrides": {"title": "Manual Title"}},
        )
        assert noop.status_code == 200
        hist1 = api.get(f"/api/v1/manage/tracks/{tid}/history").json()
        assert hist1["total"] == 1
        assert hist1["items"][0]["source"] == "manual"
        assert hist1["items"][0]["summary"]["changed_fields"] == ["title"]

        # 2. Folder batch edit records source="folder-batch".
        folders = api.get("/api/v1/manage/metadata/folders").json()["items"]
        folder = next(item["folder"] for item in folders)
        folder_put = api.put(
            "/api/v1/manage/metadata/folders",
            headers=HEADERS,
            json={
                "folder": folder,
                "tracks": [{"track_id": tid, "version": noop.json()["version"]}],
                "overrides": {"genres": ["Post-Rock"]},
            },
        )
        assert folder_put.status_code == 200

        # 3. Provider suggestion apply records provider source and suggestion_id source_ref.
        providers = api.app.state.providers
        providers.stop()
        providers.exit.clear()
        en = enable(api, auto_new=False)
        assert en.status_code == 200
        providers.suggestions = lambda _, **_kwargs: (
            [
                (
                    "musicbrainz",
                    f"https://musicbrainz.org/recording/{RECORDING}",
                    {"label": "Warm Records"},
                    None,
                    {},
                )
            ],
            [],
        )
        providers.enqueue([tid])
        providers.step()
        sug = api.get(f"/api/v1/manage/providers/tracks/{tid}").json()["suggestions"][0]
        cur_ver = api.get(meta_url).json()["version"]
        sug_apply = api.post(
            f"/api/v1/manage/providers/suggestions/{sug['id']}/apply",
            headers=HEADERS,
            json={"version": cur_ver, "fields": ["label"]},
        )
        assert sug_apply.status_code == 200

        # 4. Agent metadata draft apply & revert record agent_draft and agent_revert with draft_id.
        draft = _approve_and_apply_draft(
            api,
            {
                "kind": "metadata",
                "title": "Draft Title",
                "payload": {
                    "track_id": tid,
                    "metadata_version": sug_apply.json()["version"],
                    "overrides": {"title": "AI Title"},
                },
            },
        )
        rev = api.post(
            f"/api/v1/agent/drafts/{draft['id']}/revert",
            headers=HEADERS,
            json={"version": draft["version"]},
        )
        assert rev.status_code == 200

        # 5. Sidecar import records source="sidecar".
        lib_id = api.get("/api/v1/libraries").json()[0]["id"]
        db = api.app.state.management.database
        exported = export_music(db, settings.library_dir, lib_id)
        assert exported >= 1
        folder = album_folder(Path(track["path"]))
        manifest_path = settings.library_dir / folder / ".wildstring" / "manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        manifest["tracks"][0]["catalog_number"] = "CAT-77"
        manifest["tracks"][0]["locked_fields"] = list(
            dict.fromkeys([*manifest["tracks"][0].get("locked_fields", []), "catalog_number"])
        )
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
        imported = restore_music_track(
            db,
            settings.library_dir,
            lib_id,
            Path(track["path"]),
            settings.library_dir,
            folder,
            sync_unlocked=True,
        )
        assert imported is True

        # 6. Direct rebind.stage_metadata records source="rebind".
        cur_meta = api.get(meta_url).json()
        with db.connect(write=True) as conn:
            conn.execute("BEGIN IMMEDIATE")
            stage_metadata(
                conn,
                lib_id,
                {
                    "track_id": tid,
                    "path": track["path"],
                    "version": cur_meta["version"],
                    "lyrics_version": None,
                    "changes": {
                        "composers": {"value": ["Rebound Composer"]},
                        "lyrics": {"value": "Rebound lyrics"},
                    },
                },
            )

        hist_all = api.get(f"/api/v1/manage/tracks/{tid}/history?limit=50").json()
        sources = [entry["source"] for entry in hist_all["items"]]
        assert "manual" in sources
        assert "folder-batch" in sources
        assert any(src.startswith("musicbrainz:") for src in sources)
        assert "agent_draft" in sources
        assert "agent_revert" in sources
        assert "sidecar" in sources
        rebound = next(e for e in hist_all["items"] if e["object_kind"] == "track_lyrics")
        assert rebound["source"] == "rebind"
        assert (rebound["before_version"], rebound["after_version"]) == (1, 2)
        assert any(
            e["source"] == "rebind" and e["object_kind"] == "track_metadata"
            for e in hist_all["items"]
        )
        draft_entry = next(e for e in hist_all["items"] if e["source"] == "agent_draft")
        assert draft_entry["source_ref"] == draft["id"]
        revert_entry = next(e for e in hist_all["items"] if e["source"] == "agent_revert")
        assert revert_entry["source_ref"] == draft["id"]

        # 7. Restore before and redo after, plus stale 409 check.
        detail_res = api.get(f"/api/v1/manage/tracks/{tid}/history/{draft_entry['id']}")
        assert detail_res.status_code == 200
        detail = detail_res.json()
        assert detail["before_snapshot"]["overrides"]["title"] == "Manual Title"
        assert detail["after_snapshot"]["overrides"]["title"] == "AI Title"

        latest_meta = api.get(meta_url).json()
        stale_restore = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{draft_entry['id']}/restore",
            headers=HEADERS,
            json={"target": "after", "version": latest_meta["version"] - 1},
        )
        assert stale_restore.status_code == 409
        assert stale_restore.json()["detail"] == "metadata_version_conflict"

        restore_ai = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{draft_entry['id']}/restore",
            headers=HEADERS,
            json={"target": "after", "version": latest_meta["version"]},
        )
        assert restore_ai.status_code == 200
        assert restore_ai.json()["record"]["overrides"]["title"] == "AI Title"

        restore_entry = api.get(f"/api/v1/manage/tracks/{tid}/history?limit=1").json()["items"][0]
        assert restore_entry["source"] == "restore"
        assert restore_entry["source_ref"] == draft_entry["id"]

        # Redo back to state before the restore (undo the mistaken restore).
        redo_res = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{restore_entry['id']}/restore",
            headers=HEADERS,
            json={"target": "before", "version": restore_ai.json()["record"]["version"]},
        )
        assert redo_res.status_code == 200
        assert redo_res.json()["record"]["overrides"]["title"] == "Manual Title"

        # 8. Per-object 20-version cap keeps newest 20 rows.
        ver = redo_res.json()["record"]["version"]
        for idx in range(25):
            step = api.put(
                meta_url,
                headers=HEADERS,
                json={"version": ver, "overrides": {"title": f"Cap Title {idx}"}},
            )
            assert step.status_code == 200
            ver = step.json()["version"]
        capped = api.get(f"/api/v1/manage/tracks/{tid}/history?kind=track_metadata&limit=50").json()
        assert capped["total"] == 20
        assert capped["items"][0]["after_version"] == ver
        assert path.exists()


def test_track_lyrics_all_sources_and_restore_conflict(
    settings, authenticated_client, monkeypatch, tmp_path
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    music(settings, "Artist/Album/02.flac", ["Band"], ["Band"], album="Lyrics Album")
    scan_library(settings)

    with authenticated_client(settings) as api:
        track = api.get("/api/v1/tracks").json()["items"][0]
        _install_lyric_source_plugin(api, track)
        tid = track["id"]
        lyr_url = f"/api/v1/manage/tracks/{tid}/lyrics"
        sources = api.app.state.providers.sources

        # 1. Manual lyrics edit.
        init_lyr = api.get(lyr_url).json()
        edit1 = api.put(
            lyr_url,
            headers=HEADERS,
            json={
                "version": init_lyr["version"],
                "file_version": init_lyr["file_version"],
                "text": "[00:01.00]手工首版",
            },
        )
        assert edit1.status_code == 200

        # 2. Online lyric candidate direct apply.
        lookup = api.post(f"/api/v1/manage/tracks/{tid}/online-lyrics", headers=HEADERS)
        assert lookup.status_code == 200
        assert sources.step()
        cand = api.get(f"/api/v1/manage/tracks/{tid}/online-lyrics").json()["items"][0]
        cand_apply = api.post(
            f"/api/v1/manage/lyric-candidates/{cand['id']}/apply",
            headers=HEADERS,
            json={
                "version": edit1.json()["version"],
                "file_version": edit1.json()["file_version"],
                "offset_ms": 0,
            },
        )
        assert cand_apply.status_code == 200

        # 3. Lyric scan apply & scan restore.
        # First clear lyrics to plain text so scan finds a higher-quality synced candidate.
        plain_edit = api.put(
            lyr_url,
            headers=HEADERS,
            json={
                "version": cand_apply.json()["version"],
                "file_version": cand_apply.json()["file_version"],
                "text": "纯文本歌词",
            },
        )
        assert plain_edit.status_code == 200
        scan_create = api.post(
            "/api/v1/manage/lyric-scans",
            headers=HEADERS,
            json={"scope": "album", "scope_id": track["album_id"], "force": True},
        )
        assert scan_create.status_code == 200, scan_create.text
        scan_id = scan_create.json()["id"]
        for _ in range(10):
            sources.scans.step()
            scan_detail = api.get(f"/api/v1/manage/lyric-scans/{scan_id}").json()
            if scan_detail["status"] == "completed":
                break
        scan_item = scan_detail["items"][0]
        scan_apply = api.post(
            f"/api/v1/manage/lyric-scans/{scan_id}/apply",
            headers=HEADERS,
            json={"item_ids": [scan_item["id"]]},
        )
        assert scan_apply.status_code == 200
        assert scan_apply.json()["items"][0]["status"] == "applied"
        scan_restore = api.post(
            f"/api/v1/manage/lyric-scan-items/{scan_item['id']}/restore",
            headers=HEADERS,
        )
        assert scan_restore.status_code == 200

        # 4. Agent lyrics draft apply & revert (fresh lookup at current lyrics_version).
        lookup2 = api.post(f"/api/v1/manage/tracks/{tid}/online-lyrics", headers=HEADERS)
        assert lookup2.status_code == 200
        assert sources.step()
        cur_lyr = api.get(lyr_url).json()
        cur_cand = api.get(f"/api/v1/manage/tracks/{tid}/online-lyrics").json()["items"][0]
        lyrics_draft = _approve_and_apply_draft(
            api,
            {
                "kind": "lyrics",
                "title": "Apply Online Lyrics Draft",
                "payload": {
                    "candidate_id": cur_cand["id"],
                    "version": cur_lyr["version"],
                    "file_version": cur_lyr["file_version"],
                    "offset_ms": 100,
                },
            },
        )
        rev_lyrics = api.post(
            f"/api/v1/agent/drafts/{lyrics_draft['id']}/revert",
            headers=HEADERS,
            json={"version": lyrics_draft["version"]},
        )
        assert rev_lyrics.status_code == 200

        hist = api.get(f"/api/v1/manage/tracks/{tid}/history?kind=track_lyrics&limit=20").json()
        lyric_sources = [entry["source"] for entry in hist["items"]]
        assert "manual" in lyric_sources
        assert "online_lyrics" in lyric_sources
        assert "lyric_scan" in lyric_sources
        assert "scan_restore" in lyric_sources
        assert "agent_draft" in lyric_sources
        assert "agent_revert" in lyric_sources

        manual_entry = next(e for e in reversed(hist["items"]) if e["source"] == "manual")
        detail = api.get(f"/api/v1/manage/tracks/{tid}/history/{manual_entry['id']}").json()
        assert detail["before_snapshot"]["text"] is None
        assert detail["after_snapshot"]["text"] == "[00:01.00]手工首版"

        cur = api.get(lyr_url).json()
        # Missing file_version returns 422.
        missing_fv = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{manual_entry['id']}/restore",
            headers=HEADERS,
            json={"target": "before", "version": cur["version"]},
        )
        assert missing_fv.status_code == 422

        # Wrong file_version returns 409 lyrics_version_conflict.
        wrong_fv = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{manual_entry['id']}/restore",
            headers=HEADERS,
            json={"target": "before", "version": cur["version"], "file_version": "0" * 64},
        )
        assert wrong_fv.status_code == 409
        assert wrong_fv.json()["detail"] == "lyrics_version_conflict"

        # Restore back to NULL (file lyrics) succeeds and creates a restore entry.
        restored_null = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{manual_entry['id']}/restore",
            headers=HEADERS,
            json={
                "target": "before",
                "version": cur["version"],
                "file_version": cur["file_version"],
            },
        )
        assert restored_null.status_code == 200
        assert restored_null.json()["record"]["override"] is None

        # Redo manual lyrics text + candidate snapshot restoration works too.
        cand_entry = next(e for e in hist["items"] if e["source"] == "online_lyrics")
        restored_cand = api.post(
            f"/api/v1/manage/tracks/{tid}/history/{cand_entry['id']}/restore",
            headers=HEADERS,
            json={
                "target": "after",
                "version": restored_null.json()["record"]["version"],
                "file_version": restored_null.json()["record"]["file_version"],
            },
        )
        assert restored_cand.status_code == 200
        assert restored_cand.json()["record"]["selected_candidate"] is not None
        assert "源插件首句" in restored_cand.json()["record"]["text"]


def test_track_history_permissions_and_library_isolation(
    settings, authenticated_client, monkeypatch, tmp_path
):
    monkeypatch.setattr(Providers, "start", lambda self: None)
    monkeypatch.setattr(AgentPlatform, "start", lambda self: None)
    seed_test_music_library(settings)
    music(settings, "LibA/01.flac", ["Band A"], ["Band A"])
    scan_library(settings)

    other_src = tmp_path / "lib-b-src"
    other_src.mkdir()

    with authenticated_client(settings) as owner:
        lib_b_res = owner.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "Library B", "source_roots": [str(other_src)], "default_access": True},
        )
        assert lib_b_res.status_code == 201
        lib_b_id = lib_b_res.json()["id"]

        track = owner.get("/api/v1/tracks").json()["items"][0]
        tid = track["id"]
        edited = owner.put(
            f"/api/v1/manage/tracks/{tid}/metadata",
            headers=HEADERS,
            json={"version": 1, "overrides": {"title": "Edited A"}},
        )
        assert edited.status_code == 200
        entry_id = owner.get(f"/api/v1/manage/tracks/{tid}/history").json()["items"][0]["id"]

        # Cross-library isolation: an editor without access to Library A gets 404.
        lib_a_id = track["library_id"]
        editor_b, _ = listener(owner, [lib_b_id], profile="editor")
        try:
            cross_list = editor_b.get(f"/api/v1/manage/tracks/{tid}/history")
            assert cross_list.status_code == 404
            cross_detail = editor_b.get(f"/api/v1/manage/tracks/{tid}/history/{entry_id}")
            assert cross_detail.status_code == 404
            cross_restore = editor_b.post(
                f"/api/v1/manage/tracks/{tid}/history/{entry_id}/restore",
                headers=HEADERS,
                json={"target": "before", "version": 2},
            )
            assert cross_restore.status_code == 404
        finally:
            editor_b.close()

        # Missing client header on restore -> 403.
        no_client = owner.post(
            f"/api/v1/manage/tracks/{tid}/history/{entry_id}/restore",
            json={"target": "before", "version": 2},
        )
        assert no_client.status_code == 403

        # Listener -> 403.
        new_user(owner, "listener-eh", "listener")
        with TestClient(owner.app) as listener_client:
            login(listener_client, "listener-eh")
            l_hist = listener_client.get(f"/api/v1/manage/tracks/{tid}/history")
            assert l_hist.status_code == 403
            l_rest = listener_client.post(
                f"/api/v1/manage/tracks/{tid}/history/{entry_id}/restore",
                headers=HEADERS,
                json={"target": "before", "version": 2},
            )
            assert l_rest.status_code == 403

        # Editor can read & restore.
        new_user(owner, "editor-eh", "editor")
        with TestClient(owner.app) as editor_client:
            login(editor_client, "editor-eh")
            e_hist = editor_client.get(f"/api/v1/manage/tracks/{tid}/history")
            assert e_hist.status_code == 200 and e_hist.json()["total"] == 1
            e_rest = editor_client.post(
                f"/api/v1/manage/tracks/{tid}/history/{entry_id}/restore",
                headers=HEADERS,
                json={"target": "before", "version": 2},
            )
            assert e_rest.status_code == 200
            assert e_rest.json()["record"]["overrides"] == {}

        # Seeding an isolated edit_history row in Library B verifies cascade doesn't nuke other libraries.
        db = Database(settings.data_dir)
        with db.connect(write=True) as conn:
            conn.execute(
                """INSERT INTO edit_history(
                       id, library_id, object_kind, object_id, user_id, source,
                       before_version, after_version, before_snapshot, after_snapshot, summary, created_at
                   ) VALUES (?,?, 'track_metadata', 'synthetic-b', 'admin', 'manual', 1, 2, '{}', '{"overrides":{}}', '{}', '2026-12-01T00:00:00Z')""",
                (uuid4().hex, lib_b_id),
            )
        del_a = owner.delete(f"/api/v1/libraries/{lib_a_id}", headers=HEADERS)
        assert del_a.status_code == 204
        with db.connect(scoped=False) as conn:
            a_count = conn.execute(
                "SELECT count(*) FROM edit_history WHERE library_id=?", (lib_a_id,)
            ).fetchone()[0]
            b_count = conn.execute(
                "SELECT count(*) FROM edit_history WHERE library_id=?", (lib_b_id,)
            ).fetchone()[0]
            assert a_count == 0
            assert b_count == 1
