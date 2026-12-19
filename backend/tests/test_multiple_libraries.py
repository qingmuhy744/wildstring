"""Library grants must fence real data, assets, playlists and queued imports."""

import shutil
import time
from pathlib import Path

import pytest
from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from test_recommendation_connections import chart, save, source_provider

from wildstring.database import Database
from wildstring.library.scanner import scan_library

HEADERS = {"X-Wildstring-Client": "web"}
FIXTURE = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.mp3"


@pytest.fixture
def catalog(settings, authenticated_client, tmp_path):
    seed_test_music_library(settings, default_access=True, with_source=True)
    shutil.copyfile(FIXTURE, settings.library_dir / "first.mp3")
    scan_library(settings)
    source = tmp_path / "second-source"
    source.mkdir()
    with authenticated_client(settings) as client:
        default = client.get("/api/v1/libraries").json()[0]
        response = client.post(
            "/api/v1/libraries",
            headers=HEADERS,
            json={"name": "古典音乐", "source_roots": [str(source)]},
        )
        assert response.status_code == 201, response.text
        second = response.json()
        shutil.copyfile(FIXTURE, Path(second["managed_root"]) / "second.mp3")
        scan_library(settings.model_copy(update={"library_dir": Path(second["managed_root"])}))
        tracks = client.get("/api/v1/tracks").json()["items"]
        assert len(tracks) == 2
        yield client, default, second, tracks, source


def listener(client, library_ids, profile="listener"):
    response = client.post(
        "/api/v1/manage/users",
        headers=HEADERS,
        json={
            "username": "library-user",
            "password": "library-test-password",
            "profile": profile,
            "library_ids": library_ids,
        },
    )
    assert response.status_code == 201, response.text
    other = TestClient(client.app)
    assert (
        other.post(
            "/api/v1/auth/login",
            headers=HEADERS,
            json={"username": "library-user", "password": "library-test-password"},
        ).status_code
        == 200
    )
    return other, response.json()["id"]


def test_entire_library_inspection_uses_the_selected_library(catalog):
    client, first, second, tracks, _ = catalog
    request_headers = HEADERS | {"X-Wildstring-Library": second["id"]}
    tasks = "/api/v1/agent/tasks"
    submitted = client.post(tasks, headers=request_headers, json={"scope": "library"})
    assert submitted.status_code == 200, submitted.text
    task = submitted.json()
    assert task["library_id"] == second["id"]
    assert task["counts"]["total"] == 1
    endpoint = tasks + "/" + task["id"]
    expected = next(track["id"] for track in tracks if track["library_id"] == second["id"])
    assert client.get(endpoint, headers=request_headers).json()["parameters"]["track_ids"] == [
        expected
    ]
    other, _ = listener(client, [first["id"]], profile="librarian")
    try:
        assert other.get(endpoint, headers=request_headers).status_code in (403, 404)
    finally:
        other.close()


def test_folder_preview_only_walks_the_selected_subdirectory(
    settings, authenticated_client, monkeypatch
):
    from wildstring.library import intake

    selected = settings.music_dir / "selected"
    selected.mkdir(parents=True)
    (settings.music_dir / "other").mkdir()
    seed_test_music_library(settings, with_source=True)
    shutil.copyfile(FIXTURE, selected / "one.mp3")
    shutil.copyfile(FIXTURE, settings.music_dir / "other" / "two.mp3")
    walked = []
    walk = intake.os.walk

    def recorded(root, **kwargs):
        walked.append(Path(root))
        yield from walk(root, **kwargs)

    with authenticated_client(settings) as client:
        source_id = client.get("/api/v1/manage/library/sources").json()["items"][0]["id"]
        monkeypatch.setattr(intake.os, "walk", recorded)
        response = client.post(
            "/api/v1/manage/library/import/preview",
            headers=HEADERS,
            json={"source_id": source_id, "path": "selected"},
        )
        assert response.status_code == 200, response.text
        assert response.json()["files"] == ["selected/one.mp3"]
        assert walked == [selected]
        assert (
            client.get(
                "/api/v1/manage/library/folders", params={"source_id": "unknown"}
            ).status_code
            == 404
        )


def test_grants_filter_catalog_and_block_direct_objects_and_assets(catalog):
    client, first, second, tracks, _ = catalog
    other, _ = listener(client, [second["id"]])
    try:
        assert [r["id"] for r in other.get("/api/v1/libraries").json()] == [second["id"]]
        page = other.get("/api/v1/tracks").json()
        assert page["total"] == 1
        permitted = next(t for t in tracks if t["library_id"] == second["id"])
        forbidden = next(t for t in tracks if t["library_id"] == first["id"])
        assert (
            client.get(
                f"/api/v1/manage/tracks/{permitted['id']}/metadata",
                headers={"X-Wildstring-Library": first["id"]},
            ).status_code
            == 200
        )
        assert page["items"][0]["id"] == permitted["id"]
        assert other.get("/api/v1/albums").json()["total"] == 1
        assert other.get("/api/v1/browse-index?kind=tracks").json()["total"] == 1
        for suffix in ("", "/stream", "/cover", "/lyrics"):
            assert other.get(f"/api/v1/tracks/{forbidden['id']}{suffix}").status_code == 404
        assert other.get(f"/api/v1/albums/{forbidden['album_id']}").status_code == 404
        assert other.get(f"/api/v1/tracks/{permitted['id']}/stream").status_code == 200
        assert (
            other.get("/api/v1/tracks", headers={"X-Wildstring-Library": first["id"]}).status_code
            == 404
        )
    finally:
        other.close()


def test_external_matching_and_personal_rankings_follow_selected_visible_libraries(
    catalog, settings, monkeypatch
):
    client, first, second, tracks, _ = catalog
    track = next(track for track in tracks if track["library_id"] == second["id"])
    with Database(settings.data_dir).connect(write=True) as db:
        db.execute(
            "UPDATE tracks SET title='青花瓷', artists='[\"周杰伦\"]', search_text='青花瓷 周杰伦' WHERE id=?",
            (track["id"],),
        )
        db.execute(
            "INSERT INTO user_track_state(user_id,track_id,play_count) VALUES ('admin',?,8)",
            (track["id"],),
        )
    source_provider(monkeypatch, lambda *_: chart("青花瓷", "周杰伦"))
    save(client, external_enabled=True, external_sources=["lastfm_charts"])
    external = "/api/v1/recommendations/external"
    all_libraries = HEADERS | {"X-Wildstring-Library": "all"}
    assert client.get("/api/v1/tracks?q=青花瓷", headers=all_libraries).json()["total"] == 1
    result = client.post(external + "/refresh", headers=all_libraries, json={}).json()
    assert result["items"] == [] and result["source_status"][0]["matched"] == 1
    assert (
        client.get("/api/v1/recommendations/rankings?period=all", headers=all_libraries).json()[
            "items"
        ][0]["track"]["id"]
        == track["id"]
    )

    only_first = HEADERS | {"X-Wildstring-Library": first["id"]}
    assert client.get(external, headers=only_first).json()["source_status"][0]["matched"] == 0
    assert (
        client.get("/api/v1/recommendations/rankings?period=all", headers=only_first).json()[
            "items"
        ]
        == []
    )
    other, _ = listener(client, [first["id"]])
    try:
        save(other, external_enabled=True, external_sources=["lastfm_charts"])
        result = other.post(external + "/refresh", headers=all_libraries, json={}).json()
        assert result["source_status"][0]["matched"] == 0
        assert result["items"][0]["local_track"] is None
        assert result["items"][0]["local_versions"] == []
    finally:
        other.close()


def test_cross_library_playlist_retains_hidden_slots_across_revocation(catalog):
    client, first, second, tracks, _ = catalog
    other, user_id = listener(client, [first["id"], second["id"]])
    try:
        playlist = other.post(
            "/api/v1/playlists", headers=HEADERS, json={"name": "跨库歌单"}
        ).json()
        added = other.post(
            f"/api/v1/playlists/{playlist['id']}/tracks",
            headers=HEADERS,
            json={"version": playlist["version"], "track_ids": [t["id"] for t in tracks]},
        )
        assert added.status_code == 200, added.text
        assert added.json()["track_count"] == 2
        access = client.get(f"/api/v1/libraries/access/{user_id}").json()
        changed = client.put(
            f"/api/v1/libraries/access/{user_id}",
            headers=HEADERS,
            json={"version": access["version"], "library_ids": [first["id"]]},
        )
        assert changed.status_code == 200
        visible = other.get(f"/api/v1/playlists/{playlist['id']}/tracks").json()
        assert visible["total"] == 1
        assert visible["items"][0]["library_id"] == first["id"]
        restored = client.put(
            f"/api/v1/libraries/access/{user_id}",
            headers=HEADERS,
            json={"version": changed.json()["version"], "library_ids": [first["id"], second["id"]]},
        )
        assert restored.status_code == 200
        assert other.get(f"/api/v1/playlists/{playlist['id']}/tracks").json()["total"] == 2
    finally:
        other.close()


def test_two_sources_import_to_one_managed_library_without_changing_sources(
    catalog, settings, tmp_path
):
    client, _, second, _, source = catalog
    extra = tmp_path / "extra-source"
    extra.mkdir()
    shutil.copyfile(FIXTURE, source / "one.mp3")
    shutil.copyfile(FIXTURE, extra / "duplicate.mp3")
    response = client.put(
        f"/api/v1/libraries/{second['id']}",
        headers=HEADERS,
        json={
            "version": second["version"],
            "name": "两个文件夹",
            "source_roots": [str(source), str(extra)],
        },
    )
    assert response.status_code == 200, response.text
    scoped = {**HEADERS, "X-Wildstring-Library": second["id"]}
    roots = client.get("/api/v1/manage/library/sources", headers=scoped).json()["items"]
    assert len(roots) == 2
    for root in roots:
        response = client.get(
            f"/api/v1/manage/library/folders?source_id={root['id']}", headers=scoped
        )
        assert response.status_code == 200
        assert {entry["name"] for entry in response.json()["items"]} == (
            {"one.mp3"} if root["path"] == str(source) else {"duplicate.mp3"}
        )
        preview = client.post(
            "/api/v1/manage/library/import/preview",
            headers=scoped,
            json={"source_id": root["id"], "path": "."},
        )
        assert preview.status_code == 200
        assert preview.json()["files"] == (
            ["one.mp3"] if root["path"] == str(source) else ["duplicate.mp3"]
        )
    queued = client.post("/api/v1/manage/jobs", headers=scoped, json={"kind": "import"})
    assert queued.status_code == 202, queued.text
    result = queued.json()
    deadline = time.monotonic() + 15
    while result["status"] in {"queued", "running"} and time.monotonic() < deadline:
        time.sleep(0.1)
        result = client.get(f"/api/v1/manage/jobs/{result['id']}", headers=scoped).json()
    assert result["status"] in {"completed", "completed_with_errors"}, result
    with Database(settings.data_dir).connect() as db:
        imported = db.execute(
            "SELECT source_root,target_path FROM imported_files WHERE target_root=?",
            (second["managed_root"],),
        ).fetchall()
        assert {row["source_root"] for row in imported} == {
            str(source.resolve()),
            str(extra.resolve()),
        }
        assert len({row["target_path"] for row in imported}) == 1
    assert (source / "one.mp3").read_bytes() == FIXTURE.read_bytes()
    assert (extra / "duplicate.mp3").read_bytes() == FIXTURE.read_bytes()


def test_new_account_can_have_no_music_grants_and_cannot_escalate(catalog):
    client, _, second, _, _ = catalog
    other, user_id = listener(client, [])
    try:
        assert other.get("/api/v1/libraries").json() == []
        assert other.get("/api/v1/tracks").json()["total"] == 0
        assert other.get("/api/v1/albums").json()["total"] == 0
        assert (
            other.put(
                f"/api/v1/libraries/access/{user_id}",
                headers=HEADERS,
                json={"version": 1, "library_ids": [second["id"]]},
            ).status_code
            == 403
        )
    finally:
        other.close()


def test_import_history_is_scoped_and_legacy_unlinked_runs_are_owner_only(catalog, settings):
    client, first, second, _, _ = catalog
    other, _ = listener(client, [first["id"]], profile="librarian")
    try:
        with Database(settings.data_dir).connect(write=True) as db:
            for identity, library_id, path in (
                ("import-first", first["id"], "first/visible.flac"),
                ("import-second", second["id"], "second/hidden.flac"),
                ("import-legacy", None, "legacy/unlinked.flac"),
            ):
                db.execute(
                    "INSERT INTO import_runs VALUES (?,?,?,?,?,?)",
                    (
                        identity,
                        "completed",
                        identity,
                        identity,
                        '{"copied":1}',
                        f'[{{"path":"{path}","code":"fixture"}}]',
                    ),
                )
                if library_id:
                    db.execute(
                        """INSERT INTO admin_jobs(
                            id,library_id,kind,full,status,created_at,finished_at,import_id
                        ) VALUES (?,?,'import',0,'completed',?,?,?)""",
                        (f"job-{identity}", library_id, identity, identity, identity),
                    )

        assert {item["id"] for item in other.get("/api/v1/imports").json()} == {"import-first"}
        assert {item["id"] for item in client.get("/api/v1/imports").json()} == {
            "import-first",
            "import-second",
            "import-legacy",
        }
    finally:
        other.close()


def test_schema35_upgrade_preserves_ids_accounts_playlists_progress_and_audio(
    settings, authenticated_client
):
    from migration_support import pre36

    from wildstring.database import SCHEMA_VERSION

    shutil.copyfile(FIXTURE, settings.library_dir / "legacy.mp3")
    original = (settings.library_dir / "legacy.mp3").read_bytes()
    scan_library(settings)
    with authenticated_client(settings) as client:
        track = client.get("/api/v1/tracks").json()["items"][0]
        library = client.get("/api/v1/libraries").json()[0]
        other, user_id = listener(client, [library["id"]])
        try:
            playlist = other.post(
                "/api/v1/playlists", headers=HEADERS, json={"name": "旧歌单"}
            ).json()
            saved = other.post(
                f"/api/v1/playlists/{playlist['id']}/tracks",
                headers=HEADERS,
                json={"version": playlist["version"], "track_ids": [track["id"]]},
            )
            assert saved.status_code == 200
        finally:
            other.close()
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "INSERT INTO podcasts(id,title,feed_url,created_at) VALUES ('legacy-podcast','旧节目','https://example.com/old.xml',CURRENT_TIMESTAMP)"
            )
            db.execute(
                "INSERT INTO podcast_episodes(id,podcast_id,guid,title,audio_url,created_at) VALUES ('legacy-episode','legacy-podcast','old','旧单集','https://example.com/old.mp3',CURRENT_TIMESTAMP)"
            )
            db.execute(
                "INSERT INTO podcast_progress(user_id,episode_id,position_seconds,version,last_listened_at) VALUES (?,'legacy-episode',123,4,CURRENT_TIMESTAMP)",
                (user_id,),
            )
    database = Database(settings.data_dir)
    with database.connect(write=True) as db:
        pre36(db)
        db.execute("PRAGMA user_version=35")
    database.initialize()
    with authenticated_client(settings) as client:
        assert client.get("/api/v1/libraries").json()[0]["id"] == library["id"]
        assert client.get(f"/api/v1/libraries/access/{user_id}").json()["library_ids"] == [
            library["id"]
        ]
        other = TestClient(client.app)
        try:
            assert (
                other.post(
                    "/api/v1/auth/login",
                    headers=HEADERS,
                    json={"username": "library-user", "password": "library-test-password"},
                ).status_code
                == 200
            )
            assert (
                other.get(f"/api/v1/playlists/{playlist['id']}/tracks").json()["items"][0]["id"]
                == track["id"]
            )
            assert other.get("/api/v1/podcasts?followed=true").json() == []
        finally:
            other.close()
    with database.connect() as db:
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        assert tuple(
            db.execute(
                "SELECT position_seconds,version FROM podcast_progress WHERE user_id=?", (user_id,)
            ).fetchone()
        ) == (123, 4)
    assert (settings.library_dir / "legacy.mp3").read_bytes() == original


def test_queued_import_rechecks_revoked_grants_before_copying(catalog):
    client, _, second, _, source = catalog
    client.app.state.management.stop()
    shutil.copyfile(FIXTURE, source / "pending.mp3")
    other, user_id = listener(client, [second["id"]], profile="librarian")
    try:
        job = other.post(
            f"/api/v1/manage/jobs?library_id={second['id']}",
            headers=HEADERS,
            json={"kind": "import", "source_id": "all"},
        )
        assert job.status_code == 202, job.text
        version = client.get(f"/api/v1/libraries/access/{user_id}").json()["version"]
        assert (
            client.put(
                f"/api/v1/libraries/access/{user_id}",
                headers=HEADERS,
                json={"version": version, "library_ids": []},
            ).status_code
            == 200
        )
        with Database(client.app.state.management.database.path.parent).connect() as db:
            record = dict(
                db.execute("SELECT * FROM admin_jobs WHERE id=?", (job.json()["id"],)).fetchone()
            )
        client.app.state.management.execute(record)
        with client.app.state.management.database.connect() as db:
            assert (
                db.execute("SELECT status FROM admin_jobs WHERE id=?", (record["id"],)).fetchone()[
                    0
                ]
                == "failed"
            )
        assert (source / "pending.mp3").exists()
        assert len(list(Path(second["managed_root"]).rglob("*.mp3"))) == 1
    finally:
        other.close()


def test_ai_cross_library_playlist_preserves_hidden_references_when_edited(catalog):
    client, first, second, tracks, _ = catalog
    other, user_id = listener(client, [first["id"], second["id"]])
    base = "/api/v1/agent"

    def draft_and_apply(payload):
        response = other.post(
            base + "/drafts",
            headers=HEADERS,
            json={"kind": "playlist", "title": "跨库歌单草案", "payload": payload},
        )
        assert response.status_code == 200, response.text
        draft = response.json()
        assert (
            other.post(
                base + f"/drafts/{draft['id']}/approve", headers=HEADERS, json={"version": 1}
            ).status_code
            == 200
        )
        applied = other.post(
            base + f"/drafts/{draft['id']}/apply",
            headers=HEADERS,
            json={"version": 1, "idempotency_key": "apply-" + draft["id"]},
        )
        assert applied.status_code == 200, applied.text
        return applied.json()["result"]["playlist_id"]

    try:
        playlist_id = draft_and_apply(
            {"name": "跨库 AI 歌单", "track_ids": [t["id"] for t in tracks]}
        )
        version = client.get(f"/api/v1/libraries/access/{user_id}").json()["version"]
        access = client.put(
            f"/api/v1/libraries/access/{user_id}",
            headers=HEADERS,
            json={"version": version, "library_ids": [first["id"]]},
        ).json()
        playlist = other.get(f"/api/v1/playlists/{playlist_id}").json()
        visible = next(t for t in tracks if t["library_id"] == first["id"])
        draft_and_apply(
            {
                "name": "修改可见部分",
                "playlist_id": playlist_id,
                "playlist_version": playlist["version"],
                "track_ids": [visible["id"]],
            }
        )
        assert (
            client.put(
                f"/api/v1/libraries/access/{user_id}",
                headers=HEADERS,
                json={"version": access["version"], "library_ids": [first["id"], second["id"]]},
            ).status_code
            == 200
        )
        assert [
            t["id"] for t in other.get(f"/api/v1/playlists/{playlist_id}/tracks").json()["items"]
        ] == [t["id"] for t in tracks]
    finally:
        other.close()


def test_intake_approval_resolves_the_items_actual_source_folder(catalog, settings, tmp_path):
    from mutagen.flac import FLAC
    from PIL import Image

    client, _, second, _, source = catalog
    Image.new("RGB", (16, 16)).save(Path(second["managed_root"]) / "cover.png")
    extra = tmp_path / "review-source"
    extra.mkdir()
    path = extra / "needs-tags.flac"
    shutil.copyfile(FIXTURE.with_suffix(".flac"), path)
    tags = FLAC(path)
    tags.clear()
    tags.save()
    updated = client.put(
        f"/api/v1/libraries/{second['id']}",
        headers=HEADERS,
        json={
            "version": second["version"],
            "name": second["name"],
            "source_roots": [str(source), str(extra)],
        },
    )
    assert updated.status_code == 200
    source_id = next(
        item["id"] for item in updated.json()["sources"] if item["root"] == str(extra.resolve())
    )
    with Database(settings.data_dir).connect(write=True) as db:
        db.execute(
            "UPDATE library_sources SET id='zz-review-source' WHERE library_id=? AND id=?",
            (second["id"], source_id),
        )
    source_id = "zz-review-source"
    scoped = {**HEADERS, "X-Wildstring-Library": second["id"]}
    job = client.post(
        "/api/v1/manage/jobs", headers=scoped, json={"kind": "import", "source_id": source_id}
    ).json()
    deadline = time.monotonic() + 15
    while job["status"] in {"queued", "running"} and time.monotonic() < deadline:
        time.sleep(0.1)
        job = client.get(f"/api/v1/manage/jobs/{job['id']}", headers=scoped).json()
    items = client.get("/api/v1/manage/intake/items", headers=scoped).json()["items"]
    item = next(item for item in items if item["source_path"] == path.name)
    assert item["state"] == "review", item
    assert not list((settings.data_dir / "intake" / item["id"]).rglob("cover.png"))
    response = client.post(
        f"/api/v1/manage/intake/items/{item['id']}/approve",
        headers=scoped,
        json={
            "version": item["version"],
            "overrides": {
                "title": "已核对",
                "artists": ["艺人"],
                "album": "专辑",
                "album_artists": ["艺人"],
            },
        },
    )
    assert response.status_code == 200, response.text


def test_discovery_survives_a_source_replaced_after_its_snapshot(catalog, monkeypatch):
    from wildstring.library.scope import current_library

    client, _, second, _, _ = catalog
    manager = client.app.state.management
    manager.stop()
    manager.discovery_due.clear()
    visited = []

    def source_changes():
        context = current_library.get()
        visited.append(context.library_id)
        if context.library_id == second["id"]:
            with manager.database.connect(write=True) as db:
                db.execute(
                    "UPDATE library_sources SET id='replacement-source' WHERE library_id=?",
                    (second["id"],),
                )
            # The same lookup used by automatic imports must reject the stale source identity.
            _ = manager.settings
        return False

    monkeypatch.setattr(manager.intake, "has_work", source_changes)
    manager.discover_sources()
    assert second["id"] in visited
    assert len(visited) == 2


def test_new_account_defaults_are_configurable_without_changing_existing_grants(catalog):
    client, first, second, _, _ = catalog
    other, user_id = listener(client, [])
    before = client.get(f"/api/v1/libraries/access/{user_id}").json()
    assert first["default_access"] is True
    assert second["default_access"] is False
    for library, enabled in ((first, False), (second, True)):
        for source in library["sources"]:
            Path(source["root"]).mkdir(parents=True, exist_ok=True)
        result = client.put(
            f"/api/v1/libraries/{library['id']}",
            headers=HEADERS,
            json={
                "name": library["name"],
                "source_roots": [s["root"] for s in library["sources"]],
                "version": library["version"],
                "default_access": enabled,
            },
        )
        assert result.status_code == 200, result.text
    assert (
        client.get(f"/api/v1/libraries/access/{user_id}").json()["library_ids"]
        == before["library_ids"]
    )
    for username, explicit, expected in [
        ("defaults", None, [second["id"]]),
        ("empty", [], []),
        ("override", [first["id"]], [first["id"]]),
    ]:
        body = {"username": username, "password": "default-access-test-password"}
        if explicit is not None:
            body["library_ids"] = explicit
        created = client.post("/api/v1/manage/users", headers=HEADERS, json=body)
        assert created.status_code == 201, created.text
        assert (
            client.get(f"/api/v1/libraries/access/{created.json()['id']}").json()["library_ids"]
            == expected
        )
    other.close()


def test_music_folder_picker_shortcuts_follow_purpose_and_existing_dirs(
    settings, authenticated_client, tmp_path, monkeypatch
):
    home = tmp_path / "home"
    home.mkdir()
    monkeypatch.setenv("HOME", str(home))
    music_managed = settings.data_dir / "libraries"
    with authenticated_client(settings) as client:
        endpoint = "/api/v1/libraries/folders"

        def locations(purpose=None):
            response = client.get(endpoint, params={"purpose": purpose} if purpose else {})
            assert response.status_code == 200, response.text
            items = response.json()["items"]
            assert all(item["name"] and item["path"] for item in items)
            return [(item["kind"], item["path"]) for item in items]

        root = ("server_root", "/")
        common = [("home", str(home)), root]
        storage = ("managed_storage", str(settings.library_dir.parent))
        assert locations("music_source") == common
        assert locations("music_managed") == [storage, *common]
        assert locations() == [storage, root]
        assert not settings.music_dir.exists()
        assert not music_managed.exists()
        assert client.get(endpoint, params={"purpose": "invalid"}).status_code == 422

        settings.music_dir.mkdir()
        music_managed.mkdir()
        source = ("music_source", str(settings.music_dir))
        managed = ("music_managed_root", str(music_managed))
        assert locations("music_source") == [source, *common]
        assert locations("music_managed") == [managed, *common]
        assert locations() == [source, managed, root]

        monkeypatch.setenv("HOME", str(settings.music_dir))
        assert locations("music_source") == [source, root]


@pytest.mark.parametrize("relative_parent", [".", "nested"])
def test_music_managed_picker_omits_runtime_fallback(
    settings, authenticated_client, monkeypatch, relative_parent
):
    settings.library_dir = settings.data_dir / relative_parent / "default-library"
    settings.library_dir.parent.mkdir(parents=True, exist_ok=True)
    monkeypatch.setenv("HOME", str(settings.data_dir))
    with authenticated_client(settings) as client:
        endpoint = "/api/v1/libraries/folders"
        response = client.get(endpoint, params={"purpose": "music_managed"})
        assert response.status_code == 200, response.text
        assert [item["path"] for item in response.json()["items"]] == ["/"]
        legacy = client.get(endpoint)
        assert legacy.status_code == 200, legacy.text
        assert [(item["kind"], item["path"]) for item in legacy.json()["items"]] == [
            ("managed_storage", str(settings.library_dir.parent)),
            ("server_root", "/"),
        ]
        assert not (settings.data_dir / "libraries").exists()


def test_folder_picker_skips_symlinked_managed_shortcuts(settings, authenticated_client, tmp_path):
    target = tmp_path / "other-storage"
    target.mkdir()
    endpoint = "/api/v1/libraries/folders"
    with authenticated_client(settings) as client:
        for directory in ("libraries", "books"):
            (settings.data_dir / directory).symlink_to(target, target_is_directory=True)

        for purpose in (None, "music_managed", "book_managed"):
            response = client.get(endpoint, params={"purpose": purpose} if purpose else {})
            assert response.status_code == 200, response.text
            kinds = {item["kind"] for item in response.json()["items"]}
            assert kinds.isdisjoint({"music_managed_root", "book_managed_root"})
            if purpose != "book_managed":
                assert "managed_storage" in kinds


def test_folder_picker_skips_home_within_music_source(
    settings, authenticated_client, tmp_path, monkeypatch
):
    home = tmp_path / "home"
    settings.music_dir = home / "music-source"
    nested_home = settings.music_dir / "nested-home"
    nested_home.mkdir(parents=True)
    endpoint = "/api/v1/libraries/folders"
    with authenticated_client(settings) as client:
        for purpose in ("book_source", "music_managed", "book_managed"):
            monkeypatch.setenv("HOME", str(nested_home))
            response = client.get(endpoint, params={"purpose": purpose})
            assert response.status_code == 200, response.text
            assert all(item["kind"] != "home" for item in response.json()["items"])

            monkeypatch.setenv("HOME", str(home))
            response = client.get(endpoint, params={"purpose": purpose})
            assert response.status_code == 200, response.text
            assert ("home", str(home)) in [
                (item["kind"], item["path"]) for item in response.json()["items"]
            ]


def test_folder_picker_skips_unreadable_shortcuts(
    settings, authenticated_client, tmp_path, monkeypatch
):
    from wildstring.library import folders

    settings.music_dir.mkdir()
    home = tmp_path / "home"
    home.mkdir()
    monkeypatch.setenv("HOME", str(home))
    with authenticated_client(settings) as client:
        access = folders.os.access
        with monkeypatch.context() as patch:
            patch.setattr(
                folders.os,
                "access",
                lambda path, mode: path not in (settings.music_dir, home) and access(path, mode),
            )
            for purpose in ("music_source", "book_source"):
                response = client.get("/api/v1/libraries/folders", params={"purpose": purpose})
                assert response.status_code == 200, response.text
                assert [item["kind"] for item in response.json()["items"]] == ["server_root"]


def test_folder_picker_is_owner_only_and_never_returns_files_or_aliases(catalog, tmp_path):
    client, _, _, _, source = catalog
    (source / "专辑").mkdir()
    (source / ".hidden").mkdir()
    (source / "secret.txt").write_text("never returned")
    (source / "alias").symlink_to(tmp_path, target_is_directory=True)
    result = client.get("/api/v1/libraries/folders", params={"path": str(source)})
    assert result.status_code == 200, result.text
    assert result.json()["items"] == [{"name": "专辑", "path": str(source / "专辑")}]
    assert result.json()["parent"] == str(source.parent)
    assert (
        client.get("/api/v1/libraries/folders", params={"path": str(source / "alias")}).status_code
        == 422
    )
    assert (
        client.get("/api/v1/libraries/folders", params={"path": str(source / "..")}).status_code
        == 422
    )
    assert (
        client.get(
            "/api/v1/libraries/folders", params={"path": str(source / "secret.txt")}
        ).status_code
        == 404
    )
    assert (
        client.get(
            "/api/v1/libraries/folders", params={"path": str(source / "missing")}
        ).status_code
        == 404
    )
    assert client.get("/api/v1/libraries/folders", params={"path": "relative"}).status_code == 422
    other, _ = listener(client, [], profile="librarian")
    assert other.get("/api/v1/libraries/folders", params={"path": str(source)}).status_code == 403
    other.close()


def test_owner_creates_empty_child_folder_and_reuses_listing(catalog, tmp_path):
    client, _, _, _, _ = catalog
    parent = tmp_path / "new-storage"
    parent.mkdir()
    listing = client.get("/api/v1/libraries/folders", params={"path": str(parent)}).json()
    assert listing["can_create"] is True
    body = {"parent_path": str(parent), "name": "新的音乐库"}
    assert client.post("/api/v1/libraries/folders", json=body).status_code == 403
    assert list(parent.iterdir()) == []
    created = client.post("/api/v1/libraries/folders", headers=HEADERS, json=body)
    assert created.status_code == 201, created.text
    assert created.json()["path"] == str(parent / body["name"])
    assert created.json()["parent"] == str(parent)
    assert created.json()["items"] == []
    assert created.json()["can_create"] is True
    assert list((parent / body["name"]).iterdir()) == []
    assert client.post("/api/v1/libraries/folders", headers=HEADERS, json=body).status_code == 409
    (parent / "existing-file").write_text("keep existing content")
    response = client.post(
        "/api/v1/libraries/folders",
        headers=HEADERS,
        json={"parent_path": str(parent), "name": "existing-file"},
    )
    assert response.status_code == 409
    assert (parent / "existing-file").read_text() == "keep existing content"


@pytest.mark.parametrize("profile", ["listener", "editor", "librarian"])
def test_folder_creation_remains_owner_only(catalog, tmp_path, profile):
    client, _, _, _, _ = catalog
    other, _ = listener(client, [], profile=profile)
    try:
        response = other.post(
            "/api/v1/libraries/folders",
            headers=HEADERS,
            json={"parent_path": str(tmp_path), "name": "forbidden"},
        )
        assert response.status_code == 403
        assert not (tmp_path / "forbidden").exists()
    finally:
        other.close()


@pytest.mark.parametrize(
    "name",
    [
        "",
        " ",
        ".",
        "..",
        ".hidden",
        "../escape",
        "a/b",
        "a\\b",
        "bad\nname",
        "bad\x00name",
        "音" * 86,
    ],
)
def test_folder_creation_rejects_path_components_and_invalid_names(catalog, tmp_path, name):
    client, _, _, _, _ = catalog
    parent = tmp_path / "empty-parent"
    parent.mkdir()
    response = client.post(
        "/api/v1/libraries/folders",
        headers=HEADERS,
        json={"parent_path": str(parent), "name": name},
    )
    assert response.status_code == 422, response.text
    assert list(parent.iterdir()) == []


def test_folder_creation_keeps_all_configured_sources_read_only(catalog, settings):
    client, _, _, _, second_source = catalog
    settings.music_dir.mkdir(exist_ok=True)
    nested = second_source / "nested"
    nested.mkdir()
    for source in (settings.music_dir, second_source, nested):
        before = set(source.iterdir())
        listing = client.get(
            "/api/v1/libraries/folders", params={"path": str(source), "purpose": "music_managed"}
        ).json()
        assert listing["can_create"] is False
        assert listing["creation_blocked_reason"] == "read_only_source"
        response = client.post(
            "/api/v1/libraries/folders",
            headers=HEADERS,
            json={"parent_path": str(source), "name": "must-not-create"},
        )
        assert response.status_code == 403, response.text
        assert response.json()["detail"] == "folder_source_read_only"
        assert set(source.iterdir()) == before


def test_folder_creation_rejects_missing_paths_files_and_symlink_ancestors(catalog, tmp_path):
    client, _, _, _, source = catalog
    (tmp_path / "plain-file").write_text("keep")
    (tmp_path / "link").symlink_to(source, target_is_directory=True)
    (source / "nested").mkdir()
    for path, code in (
        ("relative", 422),
        (str(tmp_path / "missing"), 404),
        (str(tmp_path / "plain-file"), 404),
        (str(source / ".."), 422),
        (str(tmp_path / "link"), 422),
        (str(tmp_path / "link" / "nested"), 422),
    ):
        response = client.post(
            "/api/v1/libraries/folders",
            headers=HEADERS,
            json={"parent_path": path, "name": "forbidden"},
        )
        assert response.status_code == code, response.text
    assert not (source / "forbidden").exists()
    assert not (source / "nested" / "forbidden").exists()


def test_folder_creation_reports_filesystem_permission_failure(catalog, tmp_path, monkeypatch):
    from wildstring.library import folders

    client, _, _, _, _ = catalog

    def denied(*args, **kwargs):
        raise PermissionError

    with monkeypatch.context() as patch:
        patch.setattr(folders.os, "mkdir", denied)
        response = client.post(
            "/api/v1/libraries/folders",
            headers=HEADERS,
            json={"parent_path": str(tmp_path), "name": "forbidden"},
        )
    assert response.status_code == 403
    assert response.json()["detail"] == "folder_not_writable"
    assert not (tmp_path / "forbidden").exists()


def test_schema37_policy_migration_preserves_existing_library_grants(catalog, settings):
    from migration_support import pre38

    from wildstring.database import SCHEMA_VERSION

    client, first, second, _, _ = catalog
    other, user_id = listener(client, [second["id"]])
    database = Database(settings.data_dir)
    with database.connect(write=True) as db:
        pre38(db)
        if "is_default" not in {r[1] for r in db.execute("PRAGMA table_info(libraries)")}:
            db.execute("ALTER TABLE libraries ADD COLUMN is_default INTEGER NOT NULL DEFAULT 0")
        db.execute("UPDATE libraries SET is_default=1 WHERE id=?", (first["id"],))
        db.execute("PRAGMA user_version=37")
    database.initialize()
    with database.connect() as db:
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        assert "is_default" not in {r[1] for r in db.execute("PRAGMA table_info(libraries)")}
        assert [
            r[0]
            for r in db.execute(
                "SELECT library_id FROM user_library_access WHERE user_id=?", (user_id,)
            )
        ] == [second["id"]]
        assert dict(db.execute("SELECT id,default_access FROM libraries")) == {
            first["id"]: 1,
            second["id"]: 0,
        }
        assert (
            db.execute("SELECT allow_user_subscriptions FROM podcast_catalog_settings").fetchone()[
                0
            ]
            == 0
        )
    other.close()


def test_duplicate_favorites_playlists_across_libraries_are_deduplicated(catalog, settings):
    client, first, second, tracks, _ = catalog
    database = Database(settings.data_dir)
    with database.connect(write=True) as db:
        owner_id = db.execute("SELECT id FROM users LIMIT 1").fetchone()[0]
        db.execute("DELETE FROM playlists WHERE user_id=? AND kind='favorites'", (owner_id,))
        db.execute("DROP INDEX IF EXISTS one_favorites_playlist")
        db.execute(
            "INSERT OR IGNORE INTO playlists(id,library_id,user_id,name,kind,version,created_at,updated_at) VALUES (?,?,?,'我喜欢','favorites',1,'2026-01-01T00:00:00Z','2026-01-01T00:00:00Z')",
            (f"fav-{first['id']}", first["id"], owner_id),
        )
        db.execute(
            "INSERT OR IGNORE INTO playlists(id,library_id,user_id,name,kind,version,created_at,updated_at) VALUES (?,?,?,'我喜欢','favorites',1,'2026-01-02T00:00:00Z','2026-01-02T00:00:00Z')",
            (f"fav-{second['id']}", second["id"], owner_id),
        )
        for track in tracks:
            db.execute(
                "INSERT OR REPLACE INTO user_track_state(user_id,track_id,loved,loved_at) VALUES (?,?,1,'2026-01-01T00:00:00Z')",
                (owner_id, track["id"]),
            )
        assert (
            db.execute(
                "SELECT count(*) FROM playlists WHERE user_id=? AND kind='favorites'", (owner_id,)
            ).fetchone()[0]
            == 2
        )
        db.execute("PRAGMA user_version = 67")
    database.initialize()

    with database.connect() as db:
        assert (
            db.execute(
                "SELECT count(*) FROM playlists WHERE user_id=? AND kind='favorites'", (owner_id,)
            ).fetchone()[0]
            == 1
        )
    items = client.get("/api/v1/playlists").json()["items"]
    favorites = [item for item in items if item["kind"] == "favorites"]
    assert len(favorites) == 1
    assert favorites[0]["track_count"] == 2


def test_browse_scope_and_session_refresh_after_external_writes(settings, catalog):
    client, first, second, tracks, _ = catalog
    other, user_id = listener(client, [first["id"], second["id"]])
    first_track = next(t for t in tracks if t["library_id"] == first["id"])
    second_track = next(t for t in tracks if t["library_id"] == second["id"])
    database = Database(settings.data_dir)
    try:
        assert other.get("/api/v1/tracks").json()["total"] == 2
        with database.connect(write=True) as db:
            db.execute("UPDATE tracks SET status='unreadable' WHERE id=?", (second_track["id"],))
            db.execute(
                "INSERT INTO user_track_state(user_id,track_id,loved) VALUES (?,?,1)",
                (user_id, first_track["id"]),
            )
        visible = other.get("/api/v1/tracks").json()
        assert visible["total"] == 1 and visible["items"][0]["loved"]
        assert not client.get("/api/v1/tracks").json()["items"][0]["loved"]
        show_all = {"kind": "tracks", "include_unavailable": "true"}
        assert other.get("/api/v1/browse-index", params=show_all).json()["total"] == 2
        assert (
            other.get(
                "/api/v1/tracks", params={"library_id": second["id"], "include_unavailable": "true"}
            ).json()["items"][0]["id"]
            == second_track["id"]
        )

        with database.connect(write=True) as db:
            db.execute(
                "DELETE FROM user_library_access WHERE user_id=? AND library_id=?",
                (user_id, second["id"]),
            )
        assert other.get("/api/v1/browse-index", params=show_all).json()["total"] == 1
        assert other.get(f"/api/v1/tracks/{second_track['id']}/stream").status_code == 404

        with database.connect(write=True) as db:
            db.execute("DELETE FROM sessions WHERE user_id=?", (user_id,))
        assert other.get("/api/v1/tracks").status_code == 401
    finally:
        other.close()
