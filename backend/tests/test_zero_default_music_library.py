"""Zero-default music library cold start, equal CRUD lifecycle, and schema 68 upgrade."""

import json
import shutil
import sqlite3
from pathlib import Path
from uuid import uuid4

from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from mutagen.flac import FLAC
from test_management import wait_for
from test_personal_library import FIXTURE, HEADERS

from wildstring.database import SCHEMA_VERSION, Database
from wildstring.library.scanner import scan_library
from wildstring.main import create_app

LISTENER_PASSWORD = "cold-start-listener-pw"


def _write_tagged_flac(
    dest: Path, *, title: str = "测试曲目", artist: str = "测试歌手", album: str = "测试专辑"
) -> bytes:
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(FIXTURE, dest)
    tags = FLAC(dest)
    tags.clear()
    tags["title"] = [title]
    tags["artist"] = [artist]
    tags["album"] = [album]
    tags["albumartist"] = [artist]
    tags["tracknumber"] = ["1"]
    tags.save()
    return dest.read_bytes()


def test_zero_music_library_cold_start_and_non_music_workflows(
    settings, authenticated_client, tmp_path
):
    cold_settings = settings.model_copy(update={"library_dir": tmp_path / "unused-music-root"})
    with authenticated_client(cold_settings) as client:
        assert client.get("/api/v1/libraries").json() == []
        ready = client.get("/health/ready")
        assert ready.status_code == 200
        assert ready.json()["checks"] == {
            "data_directory": "ok",
            "music_directory": "ok",
            "database": "ok",
        }
        assert not cold_settings.library_dir.exists()
        assert not (cold_settings.data_dir / "libraries").exists()

        # Music read routes return clean empty states without implicitly creating a library.
        assert client.get("/api/v1/tracks").json()["total"] == 0
        assert client.get("/api/v1/albums").json()["total"] == 0
        assert client.get("/api/v1/artists").json()["total"] == 0
        assert client.get("/api/v1/browse-index?kind=tracks").json()["total"] == 0
        assert client.get("/api/v1/scans").json() == []

        # Personal playlists and playback state are user-owned and work with 0 music libraries.
        playlists = client.get("/api/v1/playlists").json()["items"]
        assert len(playlists) == 1 and playlists[0]["kind"] == "favorites"
        manual = client.post("/api/v1/playlists", headers=HEADERS, json={"name": "零库歌单"})
        assert manual.status_code == 201
        playback = client.get("/api/v1/playback/state")
        assert playback.status_code == 200 and playback.json()["version"] == 0
        saved_playback = client.put(
            "/api/v1/playback/state",
            headers=HEADERS,
            json={
                "version": 0,
                "device_id": "web-zero",
                "track_ids": [],
                "index": 0,
                "position_ms": 0,
                "mode": "sequential",
            },
        )
        assert saved_playback.status_code == 200 and saved_playback.json()["version"] == 1

        # Recommendations, global management, books, and podcasts work with 0 music libraries.
        assert client.get("/api/v1/recommendations/preferences").json()["count"] == 20
        assert client.get("/api/v1/recommendations/daily").json()["items"] == []
        assert client.get("/api/v1/recommendations/daily/cached").status_code == 204
        assert client.get("/api/v1/recommendations/external").json()["status"] == "disabled"
        overview = client.get("/api/v1/manage/overview")
        assert overview.status_code == 200
        body = overview.json()
        assert body["library_configured"] is False
        assert body["schema_version"] == SCHEMA_VERSION
        assert client.get("/api/v1/manage/jobs").json()["total"] == 0
        for path in (
            "/api/v1/manage/providers",
            "/api/v1/manage/source-plugins",
            "/api/v1/manage/diagnostics/status",
            "/api/v1/manage/transcoding",
            "/api/v1/book-libraries",
            "/api/v1/podcasts",
        ):
            assert client.get(path).status_code == 200, path

        book_source = tmp_path / "book-src"
        book_source.mkdir()
        book_lib = client.post(
            "/api/v1/book-libraries",
            headers=HEADERS,
            json={
                "name": "独立书库",
                "source_roots": [str(book_source)],
                "storage_mode": "hardlink",
            },
        )
        assert book_lib.status_code == 201

        # Music-library writes return deterministic 409 music_library_required for owners.
        for method, path, kwargs in (
            ("POST", "/api/v1/manage/jobs", {"json": {"kind": "scan"}}),
            ("PUT", "/api/v1/manage/preferences", {"json": {"name": "新名称", "version": 1}}),
            ("PUT", "/api/v1/recommendations/preferences", {"json": {"version": 1, "count": 10}}),
            ("POST", "/api/v1/recommendations/daily/refresh", {"json": {}}),
            (
                "POST",
                "/api/v1/agent/schedules",
                {"json": {"name": "每日检查", "enabled": True, "interval_hours": 24}},
            ),
        ):
            res = client.request(method, path, headers=HEADERS, **kwargs)
            assert res.status_code == 409, f"{method} {path}: {res.text}"
            assert res.json()["detail"] == "music_library_required"

        # Non-owners receive 403 library_access_required on music management routes.
        created_user = client.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "zero-listener",
                "password": LISTENER_PASSWORD,
                "profile": "listener",
            },
        )
        assert created_user.status_code == 201
        created_editor = client.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "zero-editor",
                "password": LISTENER_PASSWORD,
                "profile": "editor",
                "library_ids": [],
            },
        )
        assert created_editor.status_code == 201
        with TestClient(client.app) as ordinary:
            assert (
                ordinary.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={"username": "zero-listener", "password": LISTENER_PASSWORD},
                ).status_code
                == 200
            )
            assert ordinary.get("/api/v1/manage/jobs").status_code == 403
            assert ordinary.get("/api/v1/playlists").status_code == 200
        with TestClient(client.app) as editor:
            assert (
                editor.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={"username": "zero-editor", "password": LISTENER_PASSWORD},
                ).status_code
                == 200
            )
            denied_sched = editor.post(
                "/api/v1/agent/schedules",
                headers=HEADERS,
                json={"name": "每日检查", "enabled": True, "interval_hours": 24},
            )
            assert denied_sched.status_code == 403
            assert denied_sched.json()["detail"] == "library_access_required"

        with Database(settings.data_dir).connect() as db:
            assert db.execute("SELECT count(*) FROM libraries").fetchone()[0] == 0
            assert db.execute("SELECT count(*) FROM agent_schedules").fetchone()[0] == 0


def test_first_library_hardlink_and_empty_in_place_storage_mode_toggle(
    settings, authenticated_client, tmp_path
):
    src_hardlink = tmp_path / "src-hardlink"
    src_empty = tmp_path / "src-empty"
    src_empty.mkdir()
    audio_file = src_hardlink / "song.flac"
    original_bytes = _write_tagged_flac(audio_file, title="硬链首曲")

    with authenticated_client(settings) as client:
        first = client.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={
                "name": "硬链首个音乐库",
                "source_roots": [str(src_hardlink)],
                "storage_mode": "hardlink",
            },
        )
        assert first.status_code == 201, first.text
        created = first.json()
        assert "is_default" not in created
        assert created["storage_mode"] == "hardlink"

        empty_res = client.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "可切换空库", "source_roots": [str(src_empty)], "storage_mode": "copy"},
        )
        assert empty_res.status_code == 201, empty_res.text
        empty_lib = empty_res.json()

        # Empty local library can switch storage_mode in place between copy and hardlink.
        toggled = client.put(
            f"/api/v1/libraries/{empty_lib['id']}",
            headers=HEADERS,
            json={
                "name": empty_lib["name"],
                "source_roots": [str(src_empty)],
                "storage_mode": "hardlink",
                "version": empty_lib["version"],
            },
        )
        assert toggled.status_code == 200, toggled.text
        assert toggled.json()["storage_mode"] == "hardlink"

        toggled_back = client.put(
            f"/api/v1/libraries/{empty_lib['id']}",
            headers=HEADERS,
            json={
                "name": empty_lib["name"],
                "source_roots": [str(src_empty)],
                "storage_mode": "copy",
                "version": toggled.json()["version"],
            },
        )
        assert toggled_back.status_code == 200 and toggled_back.json()["storage_mode"] == "copy"

        # Import into the hardlink library, verify inode sharing & refusal of in-place toggle once populated.
        job = client.post(
            "/api/v1/manage/jobs",
            headers=HEADERS | {"X-Wildstring-Library": created["id"]},
            json={"kind": "import", "source_id": "all", "path": "."},
        )
        assert job.status_code == 202, job.text
        job_id = job.json()["id"]
        status = wait_for(
            lambda: client.get(f"/api/v1/manage/jobs/{job_id}").json(),
            lambda job: job["finished_at"] is not None,
        )
        assert status["status"] == "completed", status
        imported_files = list(Path(created["managed_root"]).rglob("*.flac"))
        assert len(imported_files) == 1
        assert imported_files[0].samefile(audio_file)
        assert audio_file.read_bytes() == original_bytes

        populated_toggle = client.put(
            f"/api/v1/libraries/{created['id']}",
            headers=HEADERS,
            json={
                "name": created["name"],
                "source_roots": [str(src_hardlink)],
                "storage_mode": "copy",
                "version": created["version"],
            },
        )
        assert populated_toggle.status_code == 409
        assert populated_toggle.json()["detail"] == "library_migration_required"


def test_delete_music_library_guards_and_full_cleanup(settings, authenticated_client, tmp_path):
    legacy_id = seed_test_music_library(
        settings, name="待删除音乐库", default_access=True, with_source=True
    )
    src_dir = settings.music_dir
    src_dir.mkdir(exist_ok=True)
    src_file = src_dir / "source-only.flac"
    src_bytes = _write_tagged_flac(src_file, title="只读源曲目")
    managed_file = settings.library_dir / "managed.flac"
    _write_tagged_flac(managed_file, title="托管曲目", artist="合作歌手")
    scan_library(settings)

    with authenticated_client(settings) as client:
        # Disabling & re-enabling any music library works cleanly.
        libs = client.get("/api/v1/libraries?include_disabled=true").json()
        target = next(item for item in libs if item["id"] == legacy_id)
        disabled = client.put(
            f"/api/v1/libraries/{legacy_id}",
            headers=HEADERS,
            json={
                "name": target["name"],
                "source_roots": [s["root"] for s in target["sources"]],
                "version": target["version"],
                "enabled": False,
            },
        )
        assert disabled.status_code == 200 and disabled.json()["enabled"] is False
        reenabled = client.put(
            f"/api/v1/libraries/{legacy_id}",
            headers=HEADERS,
            json={
                "name": target["name"],
                "source_roots": [s["root"] for s in target["sources"]],
                "version": disabled.json()["version"],
                "enabled": True,
            },
        )
        assert reenabled.status_code == 200 and reenabled.json()["enabled"] is True

        # Create related records across edit_history, playlists, recommendations, drafts, tasks, intake.
        track = client.get("/api/v1/tracks").json()["items"][0]
        edited = client.put(
            f"/api/v1/manage/tracks/{track['id']}/metadata",
            headers=HEADERS,
            json={"version": 1, "overrides": {"title": "改名曲目"}},
        )
        assert edited.status_code == 200
        with Database(settings.data_dir).connect() as db:
            assert (
                db.execute(
                    "SELECT count(*) FROM edit_history WHERE library_id=?", (legacy_id,)
                ).fetchone()[0]
                == 1
            )
        playlist = client.post(
            "/api/v1/playlists", headers=HEADERS, json={"name": "保留个人歌单"}
        ).json()
        assert (
            client.post(
                f"/api/v1/playlists/{playlist['id']}/tracks",
                headers=HEADERS,
                json={"version": playlist["version"], "track_ids": [track["id"]]},
            ).status_code
            == 200
        )
        assert client.get("/api/v1/recommendations/daily").status_code == 200

        client.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "non-owner-del",
                "password": LISTENER_PASSWORD,
                "profile": "librarian",
            },
        )
        with TestClient(client.app) as non_owner:
            assert (
                non_owner.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={"username": "non-owner-del", "password": LISTENER_PASSWORD},
                ).status_code
                == 200
            )
            non_owner_delete = non_owner.delete(f"/api/v1/libraries/{legacy_id}", headers=HEADERS)
            assert non_owner_delete.status_code == 403

        missing_headers = client.delete(f"/api/v1/libraries/{legacy_id}")
        assert missing_headers.status_code == 403
        missing_library = client.delete("/api/v1/libraries/missing-id", headers=HEADERS)
        assert missing_library.status_code == 404

        # Busy guards: active admin_jobs / lyric_scan_batches.
        client.app.state.management.stop()
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "INSERT INTO admin_jobs(id,library_id,kind,full,status,created_at) VALUES ('busy-job',?,'scan',0,'running','2026-01-01')",
                (legacy_id,),
            )
        busy_resp = client.delete(f"/api/v1/libraries/{legacy_id}", headers=HEADERS)
        assert busy_resp.status_code == 409 and busy_resp.json()["detail"] == "scan_busy"

        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("DELETE FROM admin_jobs WHERE id='busy-job'")
            db.execute(
                "INSERT INTO lyric_scan_batches(id,library_id,options,status,total,created_at,updated_at) VALUES ('busy-lyric',?,'{}','running',0,1.0,1.0)",
                (legacy_id,),
            )
        lyric_busy = client.delete(f"/api/v1/libraries/{legacy_id}", headers=HEADERS)
        assert lyric_busy.status_code == 409 and lyric_busy.json()["detail"] == "library_busy"

        # Unsafe path conflict guard prevents removing protected paths.
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("DELETE FROM lyric_scan_batches WHERE id='busy-lyric'")
            db.execute(
                "UPDATE libraries SET root=? WHERE id=?", (str(settings.music_dir), legacy_id)
            )
        conflict = client.delete(f"/api/v1/libraries/{legacy_id}", headers=HEADERS)
        assert (
            conflict.status_code == 409
            and conflict.json()["detail"] == "library_managed_path_conflict"
        )
        assert src_file.is_file()

        # Restore managed root and insert remaining child table rows to test FK-safe cascade/cleanup.
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE libraries SET root=? WHERE id=?", (str(settings.library_dir), legacy_id)
            )
            db.execute(
                "INSERT INTO intake_items(id,library_id,source_root,source_path,signature,state,changed_at,updated_at) "
                "VALUES ('intake-1',?,?,?,'sig','waiting',1.0,1.0)",
                (legacy_id, str(src_dir), "pending.flac"),
            )
            db.execute(
                "INSERT INTO imported_files(source_root,source_path,target_root,target_path,source_size,source_mtime,sha256,link_mode) "
                "VALUES (?,?,?, 'managed.flac', 10, 1.0, 'abc', 'copy')",
                (str(src_dir), "source-only.flac", str(settings.library_dir)),
            )

        deleted = client.delete(f"/api/v1/libraries/{legacy_id}", headers=HEADERS)
        assert deleted.status_code == 204, deleted.text
        assert client.get("/api/v1/libraries?include_disabled=true").json() == []
        assert not settings.library_dir.exists()
        assert src_file.read_bytes() == src_bytes

        # Personal playlist survives with dead track removed and library_id NULL.
        kept = client.get(f"/api/v1/playlists/{playlist['id']}")
        assert kept.status_code == 200
        assert client.get(f"/api/v1/playlists/{playlist['id']}/tracks").json()["total"] == 0
        with Database(settings.data_dir).connect() as db:
            assert db.execute("PRAGMA foreign_key_check").fetchall() == []
            assert (
                db.execute(
                    "SELECT library_id FROM playlists WHERE id=?", (playlist["id"],)
                ).fetchone()[0]
                is None
            )
            assert db.execute("SELECT count(*) FROM intake_items").fetchone()[0] == 0
            assert db.execute("SELECT count(*) FROM imported_files").fetchone()[0] == 0
            assert db.execute("SELECT count(*) FROM edit_history").fetchone()[0] == 0


def test_schema67_to_68_upgrade_preserves_legacy_state_and_deduplicates_favorites(settings):
    legacy_id = seed_test_music_library(
        settings, name="Legacy", default_access=True, with_source=True
    )
    second_root = settings.data_dir / "libraries" / "second"
    second_root.mkdir(parents=True, exist_ok=True)
    _write_tagged_flac(settings.library_dir / "legacy.flac", title="老曲目")
    scan_library(settings)

    db = Database(settings.data_dir)
    with db.connect() as conn:
        track_id = conn.execute("SELECT id FROM tracks LIMIT 1").fetchone()[0]
    second_id = uuid4().hex

    # Simulate exact v67 schema for playlists, playback_states, and agent_drafts.
    with sqlite3.connect(db.path) as raw:
        raw.execute("PRAGMA foreign_keys = OFF")
        if "is_default" not in {r[1] for r in raw.execute("PRAGMA table_info(libraries)")}:
            raw.execute("ALTER TABLE libraries ADD COLUMN is_default INTEGER NOT NULL DEFAULT 0")
        raw.execute("UPDATE libraries SET is_default=1 WHERE id=?", (legacy_id,))
        raw.execute(
            "INSERT INTO libraries(id,root,name,enabled,is_default,default_access,storage_mode) VALUES (?,?,?,1,0,0,'copy')",
            (second_id, str(second_root), "Second"),
        )
        raw.execute("DROP TABLE playlists")
        raw.execute("""
            CREATE TABLE playlists (
                id TEXT PRIMARY KEY,
                library_id TEXT NOT NULL REFERENCES libraries(id),
                name TEXT NOT NULL,
                kind TEXT NOT NULL CHECK(kind IN ('manual', 'smart', 'favorites')),
                definition TEXT,
                version INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                user_id TEXT NOT NULL DEFAULT 'admin'
            )
        """)
        raw.execute(
            "INSERT INTO playlists VALUES ('fav-1',?,'我喜欢','favorites',NULL,1,'2026-01-01','2026-01-01','admin')",
            (legacy_id,),
        )
        raw.execute(
            "INSERT INTO playlists VALUES ('fav-2',?,'我喜欢','favorites',NULL,1,'2026-01-02','2026-01-02','admin')",
            (second_id,),
        )
        raw.execute(
            "INSERT INTO playlists VALUES ('manual-1',?,'保留歌单','manual',NULL,2,'2026-01-03','2026-01-03','admin')",
            (legacy_id,),
        )
        raw.execute("INSERT INTO playlist_tracks VALUES ('fav-2',?,0)", (track_id,))
        raw.execute("INSERT INTO playlist_tracks VALUES ('manual-1',?,0)", (track_id,))

        raw.execute("DROP TABLE playback_states")
        raw.execute("""
            CREATE TABLE playback_states (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                library_id TEXT NOT NULL REFERENCES libraries(id),
                version INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                track_ids TEXT NOT NULL,
                position_index INTEGER NOT NULL,
                position_ms INTEGER NOT NULL,
                mode TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                playback_state TEXT NOT NULL DEFAULT 'unknown',
                paused_at TEXT,
                PRIMARY KEY(user_id, library_id)
            )
        """)
        raw.execute(
            "INSERT INTO playback_states VALUES ('admin',?,1,'old-dev','[]',0,0,'sequential','2026-01-01T00:00:00Z','paused',NULL)",
            (legacy_id,),
        )
        raw.execute(
            "INSERT INTO playback_states VALUES ('admin',?,4,'new-dev',?,0,500,'shuffle','2026-01-05T00:00:00Z','playing',NULL)",
            (second_id, json.dumps([track_id])),
        )

        raw.execute("DROP TABLE agent_drafts")
        raw.execute("""
            CREATE TABLE agent_drafts (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id),
                library_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                title TEXT NOT NULL,
                payload TEXT NOT NULL,
                evidence TEXT NOT NULL,
                before_values TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'pending',
                version INTEGER NOT NULL DEFAULT 1,
                approved_version INTEGER,
                approved_by TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                result TEXT,
                idempotency_key TEXT,
                trace_id TEXT NOT NULL
            )
        """)
        raw.execute("PRAGMA user_version = 67")
        raw.commit()

    db.initialize()
    with db.connect() as conn:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        assert "is_default" not in {r[1] for r in conn.execute("PRAGMA table_info(libraries)")}
        assert conn.execute("PRAGMA foreign_key_check").fetchall() == []
        assert conn.execute("SELECT count(*) FROM libraries").fetchone()[0] == 2
        favs = conn.execute(
            "SELECT id FROM playlists WHERE user_id='admin' AND kind='favorites'"
        ).fetchall()
        assert len(favs) == 1 and favs[0][0] == "fav-1"
        assert (
            conn.execute(
                "SELECT track_id FROM playlist_tracks WHERE playlist_id='fav-1'"
            ).fetchone()[0]
            == track_id
        )
        assert (
            conn.execute(
                "SELECT count(*) FROM playlist_tracks WHERE playlist_id='manual-1'"
            ).fetchone()[0]
            == 1
        )
        pb = conn.execute(
            "SELECT device_id, version, track_ids FROM playback_states WHERE user_id='admin'"
        ).fetchone()
        assert tuple(pb) == ("new-dev", 4, json.dumps([track_id]))

    with TestClient(create_app(settings)):
        pass

    # Verify nullable agent_drafts after v67->v68 migration.
    with db.connect(write=True) as conn:
        conn.execute(
            "INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,before_values,created_at,updated_at,trace_id) "
            "VALUES ('d-null','admin',NULL,'playlist','无库草案','{}','[]','{}','2026-01-01','2026-01-01','trace')"
        )
