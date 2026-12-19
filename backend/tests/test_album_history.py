"""History is independent of track edits, and all shared cover references survive cleanup."""

import json
import os
from unittest.mock import patch

from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from test_album_metadata import MANAGE, albums, detail, edit
from test_assets import image
from test_personal_library import HEADERS, music
from test_users import login, new_user

from wildstring.database import Database
from wildstring.library.artwork import CoverStore
from wildstring.library.artwork_references import referenced_artwork
from wildstring.library.scanner import scan_library
from wildstring.library.sidecar import export_music


def upload(api, album_id, color="red"):
    result = api.post(
        f"/api/v1/manage/albums/{album_id}/cover",
        files={"file": ("cover.png", image(color), "image/png")},
        data={"save_sidecar": "false"},
        headers=HEADERS,
    )
    assert result.is_success, result.text
    return result.json()["image_sha256"]


def test_album_history_versions_rename_redo_and_access(settings, authenticated_client):
    seed_test_music_library(settings)
    music(settings, "Archive/01.flac", ["A"], ["A"])
    scan_library(settings)
    with authenticated_client(settings) as api:
        first = albums(api)["共同专辑"]["id"]
        old = f"/api/v1/manage/albums/{first}/history"
        assert api.get(old).json()["items"] == []
        assert edit(api, first, album_description="  one  ").is_success
        assert edit(api, first, album_description="one").is_success
        renamed = edit(
            api,
            first,
            album_description="two",
            album_metadata_version=2,
            overrides={"album": "Renamed"},
        ).json()["album_id"]
        assert renamed != first
        assert api.get(old).status_code == 404
        path = f"/api/v1/manage/albums/{renamed}/history"
        history = api.get(path, params={"kind": "album_metadata", "limit": 1}).json()
        assert history["total"] == 2 and len(history["items"]) == 1
        latest = history["items"][0]
        assert "before_snapshot" not in latest and latest["user_id"] == "admin"
        assert latest["source"] == "manual" and latest["before_version"] == 2
        assert api.get(path + "?offset=1").json()["items"][0]["before_version"] == 0
        assert api.get(path + "?kind=track_metadata").status_code == 422
        url = path + "/" + latest["id"]
        assert api.get(url).json()["before_snapshot"] == {"description": "one"}
        assert api.get(url + "/cover?target=after").status_code == 404
        restore = url + "/restore"
        assert api.post(restore, headers=HEADERS, json={}).status_code == 422
        assert api.post(restore, headers=HEADERS, json={"version": 2}).status_code == 409
        assert api.post(restore, headers=HEADERS, json={"version": 3}).is_success
        assert detail(api, renamed)["description"] == "one"
        redo = api.get(path).json()["items"][0]
        assert (redo["source"], redo["source_ref"]) == ("restore", latest["id"])
        assert api.post(
            f"{path}/{redo['id']}/restore", headers=HEADERS, json={"version": 4}
        ).is_success
        assert detail(api, renamed)["description"] == "two"
        manifest = json.loads(
            (settings.library_dir / "Archive/.wildstring/manifest.json").read_text()
        )
        assert manifest["album_metadata"][renamed]["description"] == "two"
        new_user(api)
        with TestClient(api.app) as listener:
            assert login(listener).is_success
            assert listener.get(path).status_code == 403
            assert listener.get(url).status_code == 403
            assert listener.post(restore, headers=HEADERS, json={"version": 5}).status_code == 403


def test_cover_history_rename_preview_missing_file_and_split(settings, authenticated_client):
    for number in (1, 2):
        music(settings, f"Archive/{number}.flac", ["A"], ["A"], number=number)
    scan_library(settings)
    with authenticated_client(settings) as api:
        aid = albums(api)["共同专辑"]["id"]
        key = upload(api, aid)
        # Also transfer history for an album that never had a description.
        aid = edit(api, aid, overrides={"album": "Renamed"}).json()["album_id"]
        path = f"/api/v1/manage/albums/{aid}"
        url = f"{path}/history"

        def group():
            return api.get(MANAGE, params={"album_id": aid}).json()

        entry = api.get(url + "?kind=cover").json()["items"][0]
        assert entry["summary"]["tracks_updated"] == 2
        preview = f"{url}/{entry['id']}/cover"
        assert api.get(preview + "?target=before").status_code == 404
        assert api.get(preview + "?target=after&track_id=unknown").status_code == 404
        assert api.get(preview + "?target=after").headers["content-type"] == "image/jpeg"
        uploaded = group()
        with patch.object(
            CoverStore, "preserve", autospec=True, side_effect=CoverStore.preserve
        ) as keep:
            deleted = api.delete(path + "/cover", headers=HEADERS)
            assert deleted.is_success, deleted.text
            assert keep.call_count == 1
        removed = group()
        assert not removed["has_custom_cover"]
        restore = f"{url}/{entry['id']}/restore"

        def apply(record, target="after"):
            return api.post(
                restore,
                headers=HEADERS,
                json={
                    "target": target,
                    "cover_version": record["cover_version"],
                },
            )

        assert api.post(restore, headers=HEADERS, json={"version": 1}).status_code == 422
        assert apply(uploaded).status_code == 409
        blob = settings.data_dir / "artwork" / key
        original = blob.read_bytes()
        blob.write_bytes(b"invalid")
        assert apply(removed).status_code == 409
        assert group() == removed
        assert api.get(url).json()["total"] == 2
        blob.write_bytes(original)
        assert apply(removed).is_success
        assert all(t["custom_cover"] == key for t in group()["tracks"])
        assert (settings.library_dir / "Archive/.wildstring/cover.jpg").read_bytes() == original
        assert apply(group(), "before").is_success
        assert not group()["has_custom_cover"]
        assert api.get(url).json()["items"][0]["source"] == "restore"

        track = group()["tracks"][0]
        destination = edit(
            api,
            aid,
            tracks=[{"track_id": track["track_id"], "version": track["metadata_version"]}],
            overrides={"album": "Split"},
        ).json()["album_id"]
        assert destination != aid
        assert (
            api.get(f"/api/v1/manage/albums/{destination}/history/{entry['id']}").status_code == 404
        )
        assert apply(group()).json()["detail"] == "album_membership_changed"
        assert not group()["has_custom_cover"]


def test_artwork_shared_between_libraries_until_last_history_is_gone(
    settings, authenticated_client, tmp_path
):
    first = seed_test_music_library(settings)
    other = settings.model_copy(update={"library_dir": tmp_path / "second"})
    second = seed_test_music_library(other, name="Second", with_source=False)
    for config in (settings, other):
        music(config, "01.flac", ["A"], ["A"])
        scan_library(config)

    database = Database(settings.data_dir)
    with authenticated_client(settings) as api:
        with database.connect() as db:
            ids = dict(db.execute("SELECT library_id,album_id FROM tracks"))
        shared = upload(api, ids[first])
        blob = settings.data_dir / "artwork" / shared
        os.utime(blob, (1, 1))
        # Exported uploads can be discarded only once there are no versions or drafts.
        export_music(database, settings.library_dir, first)
        assert blob.exists()
        duplicate = upload(api, ids[second])
        assert duplicate == shared
        os.utime(blob, (1, 1))
        unique = upload(api, ids[first], "green")
        old = settings.data_dir / "artwork" / unique
        os.utime(old, (1, 1))
        deleted = api.delete(f"/api/v1/manage/albums/{ids[second]}/cover", headers=HEADERS)
        assert deleted.is_success, deleted.text
        with database.connect() as db:
            removed = [r[0] for r in db.execute("SELECT id FROM edit_history")]
            assert referenced_artwork(db) == {shared, unique}
            assert referenced_artwork(db, excluded_history=removed) == {unique}
        deleted = api.delete(f"/api/v1/libraries/{first}", headers=HEADERS)
        assert deleted.status_code == 204, deleted.text
        assert blob.exists() and not old.exists()
        deleted = api.delete(f"/api/v1/libraries/{second}", headers=HEADERS)
        assert deleted.status_code == 204, deleted.text
        assert not blob.exists()


def test_artwork_references_active_and_revertible_drafts(settings):
    library_id = seed_test_music_library(settings)
    database = Database(settings.data_dir)
    keys = [digit * 64 for digit in "abcde"]
    with database.connect(write=True) as db:
        for identity, status, kind, payload, revert in (
            ("preview", "preview", "cover", {"image_sha256": keys[0]}, None),
            (
                "batch",
                "approved",
                "metadata_batch",
                {"cover_snapshot": {"image_sha256": keys[1]}},
                None,
            ),
            ("applied", "applied", "cover", {}, {"targets": [{"filename": keys[2]}]}),
            (
                "applied-batch",
                "applied",
                "metadata_batch",
                {},
                {"cover": {"targets": [{"filename": keys[3]}]}},
            ),
            ("rejected", "rejected", "cover", {"image_sha256": keys[4]}, None),
        ):
            db.execute(
                """INSERT INTO agent_drafts(id,user_id,library_id,kind,title,payload,evidence,
                   before_values,status,created_at,updated_at,trace_id,revert_values)
                   VALUES (?,'admin',?,?,'cover',?,'[]','{}',?,'2026-01-01','2026-01-01','test',?)""",
                (identity, library_id, kind, json.dumps(payload), status, json.dumps(revert)),
            )
        assert referenced_artwork(db) == set(keys[:4])
        assert referenced_artwork(db, excluded_drafts=["applied", "applied-batch"]) == set(keys[:2])
