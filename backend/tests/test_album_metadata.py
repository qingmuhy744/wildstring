"""Album descriptions have an independent lifetime, including scans and portable restores."""

import json

import pytest
from mutagen.flac import FLAC
from test_music_sidecar import _wipe_database
from test_personal_library import HEADERS, music

from wildstring.database import Database
from wildstring.library import album_metadata
from wildstring.library.scanner import scan_library

MANAGE = "/api/v1/manage/metadata/albums"


def albums(api):
    return {item["title"]: item for item in api.get("/api/v1/albums").json()["items"]}


def edit(api, album_id, **kwargs):
    return api.put(MANAGE, headers=HEADERS, json={"album_id": album_id, **kwargs})


def detail(api, album_id):
    return api.get("/api/v1/albums/" + album_id).json()


def test_aggregate_and_separate_track_album_versions(settings, authenticated_client):
    for i in (1, 2):
        music(settings, f"{i}.flac", ["Band"], ["Band"], number=i)
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        for i, track in enumerate(api.get("/api/v1/tracks").json()["items"]):
            response = api.put(
                f"/api/v1/manage/tracks/{track['id']}/metadata",
                headers=HEADERS,
                json={
                    "version": 1,
                    "overrides": {
                        "description": f"Song {i}",
                        "release_date": ["2021", "1998"][i],
                        "label": ["Studio", "studio"][i],
                        "genres": [["Rock", "Blues"], ["ＲＯＣＫ"]][i],
                        "tags": [["Z", "a"], ["A"]][i],
                    },
                },
            )
            assert response.is_success, response.text
        item = albums(api)["共同专辑"]
        assert "description" not in item
        album = detail(api, aid)
        for obj in (item, album):
            assert obj["label"].lower() == "studio"
            assert obj["release_date"] == "1998"
            assert obj["genres"] == ["Blues", "Rock"]
            assert obj["tags"] == ["a", "Z"]
        assert (album["description"], album["metadata_version"]) == ("", 0)
        before = api.get(MANAGE, params={"album_id": aid}).json()
        assert before["description"] == "" and before["album_metadata_version"] == 0
        assert (
            edit(api, aid, album_description="坏版本", album_metadata_version=1).status_code == 409
        )
        assert edit(api, aid, album_description="x" * 8001).status_code == 422
        assert (
            edit(api, aid, overrides={"description": "  独立\r\n简\x01介  "}).json()["updated"] == 0
        )
        saved = api.get(MANAGE, params={"album_id": aid}).json()
        assert saved["tracks"] == before["tracks"]
        assert (saved["description"], saved["album_metadata_version"]) == ("独立\n简介", 1)
        error = edit(
            api,
            aid,
            overrides={"label": "Changed"},
            album_description="Lost",
            album_metadata_version=0,
        )
        assert (
            error.status_code == 409 and error.json()["detail"] == "album_metadata_version_conflict"
        )
        assert edit(
            api,
            aid,
            tracks=[{"track_id": saved["tracks"][0]["track_id"], "version": 2}],
            overrides={"label": "Other"},
            album_description="new",
            album_metadata_version=1,
        ).is_success
        result = detail(api, aid)
        assert (result["label"], result["metadata_version"], result["description"]) == (
            "",
            2,
            "new",
        )
        assert [
            track["metadata"]["description"]
            for track in api.get(MANAGE, params={"album_id": aid}).json()["tracks"]
        ] == [t["metadata"]["description"] for t in before["tracks"]]


def test_whole_album_rename_split_and_conflicting_merge(settings, authenticated_client):
    for index in range(16):
        music(settings, f"{index}.flac", ["Singer"], [], number=index + 1)
    scan_library(settings)
    with authenticated_client(settings) as api:
        original = albums(api)["共同专辑"]["id"]
        assert edit(api, original, album_description="kept").is_success
        renamed = edit(api, original, overrides={"album_artists": ["Group"]}).json()["album_id"]
        assert original != renamed and detail(api, renamed)["description"] == "kept"
        tracks = api.get(MANAGE, params={"album_id": renamed}).json()["tracks"]
        split = edit(
            api,
            renamed,
            tracks=[{"track_id": tracks[0]["track_id"], "version": tracks[0]["metadata_version"]}],
            overrides={"album": "Solo"},
        ).json()["album_id"]
        assert detail(api, split)["description"] == ""
        assert detail(api, renamed)["description"] == "kept"
        assert edit(api, split, album_description="solo note").is_success
        assert edit(api, split, overrides={"album": "共同专辑"}).json()["album_id"] == renamed
        target = detail(api, renamed)
        assert target["description"] == "kept" and target["track_count"] == 16
        with Database(settings.data_dir).connect() as db:
            assert (
                album_metadata.read(db, target["library_id"], split)["description"] == "solo note"
            )
            assert album_metadata.read(db, target["library_id"], original) == {
                "description": "",
                "version": 2,
            }


def test_rename_back_advances_the_cleared_target_version(settings, authenticated_client):
    music(settings, "song.flac", ["Singer"], ["Band"])
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        assert edit(api, aid, album_description="keep").is_success
        renamed = edit(api, aid, overrides={"album": "New"}).json()["album_id"]
        assert detail(api, renamed)["metadata_version"] == 1
        assert edit(api, renamed, overrides={"album": "共同专辑"}).json()["album_id"] == aid
        restored = detail(api, aid)
        assert (restored["description"], restored["metadata_version"]) == ("keep", 3)


def test_rescan_and_divergent_batch_do_not_follow_last_track(settings, authenticated_client):
    paths = [music(settings, f"{n}/song.flac", ["Singer"], ["Group"], number=n) for n in (1, 2)]
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        assert edit(api, aid, album_description="migrate").is_success
        for path in paths:
            tags = FLAC(path)
            tags["album"] = "New"
            tags.save()
        scan_library(settings, full=True)
        renamed = albums(api)["New"]["id"]
        assert renamed != aid and detail(api, renamed)["description"] == "migrate"
        for path in paths:
            assert "migrate" in (path.parent / ".wildstring/manifest.json").read_text()
        split = edit(api, renamed, overrides={"album_artists": []}).json()["album_ids"]
        assert len(split) == 2 and all(detail(api, new)["description"] == "" for new in split)


def test_album_sidecar_shared_folder_and_shared_album(settings, authenticated_client):
    for n, (folder, title) in enumerate([("a", "One"), ("a", "Two"), ("b", "One")], 1):
        music(settings, f"{folder}/{n}.flac", ["Band"], ["Band"], album=title, number=n)
    scan_library(settings)
    with authenticated_client(settings) as api:
        for name, item in albums(api).items():
            assert edit(api, item["id"], album_description=name + " note").is_success
        for folder, count in (("a", 2), ("b", 1)):
            data = json.loads(
                (settings.library_dir / folder / ".wildstring/manifest.json").read_text()
            )
            assert len(data["album_metadata"]) == count
            for entry in data["tracks"]:
                assert (
                    data["album_metadata"][entry["album_key"]]["description"]
                    == entry["album"] + " note"
                )
                assert not entry.get("description")
    _wipe_database(settings.data_dir)
    Database(settings.data_dir).initialize()
    scan_library(settings)
    with authenticated_client(settings) as api:
        items = albums(api)
        assert set(items) == {"One", "Two"}
        for name, item in items.items():
            assert detail(api, item["id"])["description"] == name + " note"
            assert detail(api, item["id"])["metadata_version"] == 1


def test_import_restores_album_from_hash_bound_group_and_preserves_source(
    settings, authenticated_client
):
    import hashlib

    from test_importer import source

    from wildstring.library.importer import import_music
    from wildstring.library.sidecar import MUSIC

    path = source(settings)
    sha = hashlib.sha256(path.read_bytes()).hexdigest()
    manifest = path.parent / ".wildstring/manifest.json"
    manifest.parent.mkdir()
    key = "a" * 64
    raw = json.dumps(
        {
            "schema": MUSIC,
            "album_metadata": {key: {"description": "Album note"}},
            "tracks": [
                {
                    "sha256": sha,
                    "album_key": key,
                    "description": "Track note",
                    "locked_fields": ["description"],
                }
            ],
        }
    )
    manifest.write_text(raw)
    assert import_music(settings)["status"] == "completed"
    with authenticated_client(settings) as api:
        album = albums(api)["测试专辑"]
        assert detail(api, album["id"])["description"] == "Album note"
        group = api.get(MANAGE, params={"album_id": album["id"]}).json()
        assert group["tracks"][0]["metadata"]["description"] == "Track note"
        history = api.get(f"/api/v1/manage/albums/{album['id']}/history").json()["items"]
        assert [(e["object_kind"], e["source"]) for e in history] == [("album_metadata", "sidecar")]
    assert manifest.read_text() == raw
    assert hashlib.sha256(path.read_bytes()).hexdigest() == sha


def test_album_hydration_uses_one_query_for_the_page(settings):
    from wildstring.library.repository import LibraryRepository

    for n in range(4):
        music(settings, f"{n}.flac", ["Band"], ["Band"], album=f"Record {n}")
    scan_library(settings)
    repo = LibraryRepository(Database(settings.data_dir), settings.library_dir)
    queries = []
    with repo.database.connect(scoped=False) as db:
        params = repo._query_scope(db)
        rows = db.execute("SELECT DISTINCT album_id AS id FROM tracks").fetchall()
        db.set_trace_callback(queries.append)
        try:
            items = repo._hydrate_albums(db, rows, params)
        finally:
            db.set_trace_callback(None)
    assert len(items) == 4
    assert len(queries) == 1


def test_album_draft_auto_application_revert_and_drift(settings, authenticated_client):
    from test_mcp_music import BASE, create_token, result, tool

    music(settings, "auto.flac", ["Band"], ["Band"])
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        assert edit(api, aid, album_description="original").is_success
        token = create_token(api, ["library:read", "drafts:write", "drafts:apply"])
        policy = api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={"mode": "automatic", "kinds": ["album_metadata"], "version": 1},
        )
        assert policy.is_success

        def apply(version):
            draft = result(
                api,
                token,
                "create_draft",
                {
                    "kind": "album_metadata",
                    "title": "Edit note",
                    "payload": {
                        "album_id": aid,
                        "metadata_version": version,
                        "description": "automatic",
                    },
                },
            )
            assert (
                draft["status"] == "applied" and draft["result"]["application_mode"] == "automatic"
            )
            return {"draft_id": draft["id"], "version": draft["version"]}

        reverted = result(api, token, "revert_draft", apply(1))
        assert reverted["status"] == "reverted" and detail(api, aid)["description"] == "original"
        history = api.get(f"/api/v1/manage/albums/{aid}/history").json()["items"]
        assert [e["source"] for e in history] == ["agent_revert", "agent_draft", "manual"]
        assert history[0]["source_ref"] == history[1]["source_ref"] == reverted["id"]
        undo = apply(3)
        assert edit(
            api, aid, album_description="human correction", album_metadata_version=4
        ).is_success
        conflict = tool(api, token, "revert_draft", undo)
        assert (
            conflict.status_code == 409
            and conflict.json()["detail"]["code"] == "draft_revert_conflict"
        )
        assert detail(api, aid)["description"] == "human correction"


def test_rescan_split_to_two_destinations(settings, authenticated_client):
    paths = [music(settings, f"{i}.flac", ["Band"], ["Band"], number=i) for i in (1, 2)]
    scan_library(settings)
    with authenticated_client(settings) as api:
        original = albums(api)["共同专辑"]["id"]
        assert edit(api, original, album_description="do not copy").is_success
        for path in paths:
            tags = FLAC(path)
            tags["album"] = path.stem
            tags.save()
        scan_library(settings, full=True)
        items = albums(api)
        assert len(items) == 2
        assert all(detail(api, item["id"])["description"] == "" for item in items.values())


@pytest.mark.parametrize("stale_sidecar", [False, True])
def test_renamed_album_recreated_with_old_drafts(settings, authenticated_client, stale_sidecar):
    from test_mcp_music import BASE, create_token, result

    original = music(settings, "first/song.flac", ["Singer"], ["Band"])
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        token = create_token(api, ["drafts:write", "drafts:apply"])

        def propose(version):
            return result(
                api,
                token,
                "create_draft",
                {
                    "kind": "album_metadata",
                    "title": "Wrong album",
                    "payload": {
                        "album_id": aid,
                        "metadata_version": version,
                        "description": "draft note",
                    },
                },
            )

        def accept(draft):
            return api.post(
                BASE + f"/drafts/{draft['id']}/accept",
                headers=HEADERS,
                json={
                    "version": draft["version"],
                    "preview_digest": draft["preview_digest"],
                    "idempotency_key": draft["id"],
                },
            )

        applied = accept(propose(0)).json()
        assert applied["result"]["metadata_version"] == 1
        pending = propose(1)
        old_manifest = (original.parent / ".wildstring/manifest.json").read_bytes()
        renamed = edit(api, aid, overrides={"album": "New"}).json()["album_id"]
        assert detail(api, renamed)["description"] == "draft note"
        # A stale, hash-matched sidecar must not repopulate the cleared description.
        copy = settings.library_dir / "second"
        copy.mkdir()
        (copy / original.name).write_bytes(original.read_bytes())
        if stale_sidecar:
            (copy / ".wildstring").mkdir()
            (copy / ".wildstring/manifest.json").write_bytes(old_manifest)
        scan_library(settings)
        recreated = detail(api, aid)
        managed = api.get(MANAGE, params={"album_id": aid}).json()
        fresh = propose(recreated["metadata_version"])
        before = api.get(BASE + f"/drafts/{fresh['id']}").json()["before"]
        assert edit(
            api,
            aid,
            album_description="human edit",
            album_metadata_version=recreated["metadata_version"],
        ).is_success
        undo = api.post(
            BASE + f"/drafts/{applied['id']}/revert",
            headers=HEADERS,
            json={"version": applied["version"]},
        )
        assert undo.status_code == 409 and undo.json()["detail"]["code"] == "draft_revert_conflict"
        stale = accept(pending)
        assert (
            stale.status_code == 409 and stale.json()["detail"] == "album_metadata_version_conflict"
        )
        assert before == {
            "album_id": aid,
            "album_title": "共同专辑",
            "artists": ["Band"],
            "description": "",
            "metadata_version": 2,
        }
        assert (recreated["description"], recreated["metadata_version"]) == ("", 2)
        assert (managed["description"], managed["album_metadata_version"]) == ("", 2)
        final = detail(api, aid)
        assert (final["description"], final["metadata_version"]) == ("human edit", 3)


@pytest.mark.parametrize("rename_via", ["album_edit", "track_edit", "rescan"])
def test_version_zero_album_rename_watermarks_old_id_and_blocks_stale_draft(
    settings, authenticated_client, rename_via
):
    from test_mcp_music import BASE, create_token, result

    original = music(settings, "first/song.flac", ["Singer"], ["Band"])
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        library_id = detail(api, aid)["library_id"]
        token = create_token(api, ["drafts:write", "drafts:apply"])
        draft = result(
            api,
            token,
            "create_draft",
            {
                "kind": "album_metadata",
                "title": "Add note to v0 album",
                "payload": {
                    "album_id": aid,
                    "metadata_version": 0,
                    "description": "stale v0 note",
                },
            },
        )
        with Database(settings.data_dir).connect() as db:
            assert (
                db.execute(
                    "SELECT 1 FROM album_metadata WHERE library_id=? AND album_id=?",
                    (library_id, aid),
                ).fetchone()
                is None
            )

        if rename_via == "album_edit":
            renamed = edit(api, aid, overrides={"album": "Renamed"}).json()["album_id"]
        elif rename_via == "track_edit":
            track = api.get("/api/v1/tracks").json()["items"][0]
            res = api.put(
                f"/api/v1/manage/tracks/{track['id']}/metadata",
                headers=HEADERS,
                json={"version": 1, "overrides": {"album": "Renamed"}},
            )
            assert res.is_success, res.text
            renamed = albums(api)["Renamed"]["id"]
        else:
            tags = FLAC(original)
            tags["album"] = "Renamed"
            tags.save()
            scan_library(settings, full=True)
            renamed = albums(api)["Renamed"]["id"]

        assert renamed != aid
        assert (detail(api, renamed)["description"], detail(api, renamed)["metadata_version"]) == (
            "",
            0,
        )
        with Database(settings.data_dir).connect() as db:
            assert (
                db.execute(
                    "SELECT 1 FROM album_metadata WHERE library_id=? AND album_id=?",
                    (library_id, renamed),
                ).fetchone()
                is None
            )
            assert album_metadata.read(db, library_id, aid) == {"description": "", "version": 1}

        recreated_dir = settings.library_dir / "recreated"
        recreated_dir.mkdir()
        music(settings, "recreated/song.flac", ["Singer"], ["Band"])
        scan_library(settings)

        recreated = detail(api, aid)
        assert (recreated["description"], recreated["metadata_version"]) == ("", 1)

        stale = api.post(
            BASE + f"/drafts/{draft['id']}/accept",
            headers=HEADERS,
            json={
                "version": draft["version"],
                "preview_digest": draft["preview_digest"],
                "idempotency_key": draft["id"],
            },
        )
        assert (
            stale.status_code == 409 and stale.json()["detail"] == "album_metadata_version_conflict"
        )
        with Database(settings.data_dir).connect() as db:
            assert album_metadata.read(db, library_id, aid) == {"description": "", "version": 1}


def test_version_zero_album_merge_and_clear_on_rename_watermarks(settings, authenticated_client):
    music(settings, "target/song.flac", ["Singer"], ["Band"], album="Keep")
    music(settings, "source/song.flac", ["Singer"], ["Band"], album="Empty")
    scan_library(settings)
    with authenticated_client(settings) as api:
        items = albums(api)
        target_id = items["Keep"]["id"]
        source_id = items["Empty"]["id"]
        library_id = detail(api, target_id)["library_id"]
        assert edit(api, target_id, album_description="kept target").is_success

        # Merging a v0 album into a non-empty target watermarks source without touching target.
        merged = edit(api, source_id, overrides={"album": "Keep"})
        assert merged.is_success, merged.text
        assert detail(api, target_id)["description"] == "kept target"
        assert detail(api, target_id)["metadata_version"] == 1
        with Database(settings.data_dir).connect() as db:
            assert album_metadata.read(db, library_id, source_id) == {
                "description": "",
                "version": 1,
            }

        # Clearing description during a whole-album rename into a fresh album succeeds cleanly.
        music(settings, "clearable/song.flac", ["Singer"], ["Band"], album="ClearMe")
        scan_library(settings)
        clear_id = albums(api)["ClearMe"]["id"]
        assert edit(api, clear_id, album_description="old note").is_success
        cleared = edit(
            api,
            clear_id,
            album_description="",
            album_metadata_version=1,
            overrides={"album": "FreshBlank"},
        )
        assert cleared.is_success, cleared.text
        fresh_id = cleared.json()["album_id"]
        assert (
            detail(api, fresh_id)["description"],
            detail(api, fresh_id)["metadata_version"],
        ) == (
            "",
            0,
        )
        with Database(settings.data_dir).connect() as db:
            assert (
                db.execute(
                    "SELECT 1 FROM album_metadata WHERE library_id=? AND album_id=?",
                    (library_id, fresh_id),
                ).fetchone()
                is None
            )
            assert album_metadata.read(db, library_id, clear_id) == {
                "description": "",
                "version": 3,
            }

        # Clearing description while merging into a non-empty target still conflicts cleanly.
        music(settings, "conflict/song.flac", ["Singer"], ["Band"], album="ConflictSrc")
        scan_library(settings)
        conflict_id = albums(api)["ConflictSrc"]["id"]
        assert edit(api, conflict_id, album_description="will conflict").is_success
        res = edit(
            api,
            conflict_id,
            album_description="",
            album_metadata_version=1,
            overrides={"album": "Keep"},
        )
        assert res.status_code == 409 and res.json()["detail"] == "album_metadata_version_conflict"
        assert detail(api, conflict_id)["description"] == "will conflict"
        assert detail(api, target_id)["description"] == "kept target"
