"""Batch book APIs keep the permission and storage boundaries of single operations."""

import json
from hashlib import sha256
from pathlib import Path
from shutil import copyfile

from fastapi.testclient import TestClient
from test_bookshelf import create_library, save_dual_carrier_state
from test_multiple_libraries import HEADERS

from wildstring.database import Database

AUDIO_FIXTURE = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"


def upload_book(client, library, title):
    created = client.post(
        "/api/v1/books/upload",
        headers=HEADERS,
        data={"library_id": library["id"]},
        files={"file": (f"{title}.txt", b"Chapter 1\nText to read.", "text/plain")},
    )
    assert created.status_code == 201, created.text
    return created.json()["id"]


def account(owner, profile):
    credentials = {"username": profile, "password": "batch-test-password"}
    created = owner.post(
        "/api/v1/manage/users",
        headers=HEADERS,
        json=credentials | {"profile": profile, "library_ids": []},
    )
    assert created.status_code == 201, created.text
    client = TestClient(owner.app)
    assert client.post("/api/v1/auth/login", headers=HEADERS, json=credentials).status_code == 200
    return client


def books(client, action, *book_ids, **fields):
    return client.post(
        "/api/v1/books/batch",
        headers=HEADERS,
        json={"action": action, "book_ids": list(book_ids), **fields},
    )


def test_batch_permissions_visibility_metadata_and_personal_progress(
    settings, authenticated_client
):
    with authenticated_client(settings) as owner:
        shared = create_library(owner, "Shared batch", default_access="all")
        private = create_library(owner, "Private batch")
        first = upload_book(owner, shared, "First")
        second = upload_book(owner, shared, "Second")
        hidden = upload_book(owner, private, "Hidden")
        guest, editor, librarian = (
            account(owner, role) for role in ("listener", "editor", "librarian")
        )
        assert (
            owner.post(
                "/api/v1/books/batch", json={"action": "delete", "book_ids": [first]}
            ).status_code
            == 403
        )
        assert books(guest, "metadata", first, metadata={"authors": ["Nobody"]}).status_code == 403
        assert books(editor, "rescan", first).status_code == 403
        assert books(editor, "delete", first).status_code == 403
        assert books(editor, "remove_carrier", first, carrier="ebook").status_code == 403
        assert books(owner, "remove_carrier", first).status_code == 422
        assert books(owner, "clear_progress", *[str(i) for i in range(101)]).status_code == 422
        assert books(owner, "clear_progress").status_code == 422

        for invalid in (
            {},
            {"tags_mode": "replace"},
            {"tags_mode": "add", "authors": []},
            {"title": "x"},
        ):
            assert books(owner, "metadata", first, metadata=invalid).status_code == 422

        assert (
            owner.patch(
                f"/api/v1/books/{first}/metadata",
                headers=HEADERS,
                json={"tags": ["first", "old"], "language": "zh"},
            ).status_code
            == 200
        )
        result = books(
            editor,
            "metadata",
            second,
            hidden,
            first,
            second,
            "missing",
            metadata={
                "authors": ["Editor"],
                "publisher": "Press",
                "tags": ["old", "new", "new"],
                "tags_mode": "add",
            },
        )
        assert result.status_code == 200, result.text
        assert result.json() == {
            "action": "metadata",
            "total": 4,
            "succeeded": [second, first],
            "skipped": [],
            "failed": [
                {"book_id": book_id, "reason": "book_not_found"} for book_id in (hidden, "missing")
            ],
            "requeued_skipped_count": 0,
        }
        assert str(settings.data_dir) not in result.text
        assert books(librarian, "delete", hidden).json()["failed"] == [
            {"book_id": hidden, "reason": "book_not_found"}
        ]

        def metadata(book_id):
            return owner.get(f"/api/v1/books/{book_id}/metadata").json()

        assert metadata(first)["tags"] == ["first", "old", "new"]
        assert metadata(second)["tags"] == ["old", "new"]
        assert metadata(first)["metadata_version"] == 3
        assert metadata(second)["metadata_version"] == 2
        assert metadata(hidden)["metadata_version"] == 1
        assert metadata(hidden)["authors"] == []
        assert books(
            editor, "metadata", first, second, metadata={"tags": ["old"], "tags_mode": "remove"}
        ).json()["succeeded"] == [first, second]
        assert metadata(first)["tags"] == ["first", "new"]
        assert metadata(second)["tags"] == ["new"]
        assert books(
            editor, "metadata", first, metadata={"tags": ["last", "last"], "publisher": None}
        ).json()["succeeded"] == [first]
        saved = metadata(first)
        assert (
            saved["language"],
            saved["title"],
            saved["authors"],
            saved["tags"],
            saved["publisher"],
        ) == ("zh", "First", ["Editor"], ["last"], None)
        assert saved["locked_fields"] == ["authors", "language", "publisher", "tags"]
        manifest = Path(shared["managed_root"]) / first / ".wildstring" / "manifest.json"
        portable = json.loads(manifest.read_text())
        assert all(
            portable[key] == saved[key]
            for key in ("authors", "language", "publisher", "tags", "locked_fields")
        )

        path = f"/api/v1/books/{first}"
        assert books(guest, "mark_complete", first, hidden).json()["succeeded"] == [first]
        assert guest.get(path).json()["progress_status"] == "finished"
        assert owner.get(path).json()["progress_status"] == "unread"
        assert books(owner, "mark_complete", first).json()["succeeded"] == [first]
        assert books(guest, "clear_progress", first).json()["succeeded"] == [first]
        assert owner.get(path).json()["progress_status"] == "finished"
        assert guest.get(path).json()["progress_status"] == "unread"


def test_batch_media_reuses_local_removal_rescan_and_read_only_sources(
    settings, authenticated_client, tmp_path
):
    source = tmp_path / "batch-source"
    source.mkdir()
    audio_file = source / "01.mp3"
    copyfile(AUDIO_FIXTURE, audio_file)
    text = source / "Synopsis.txt"
    text.write_text("Short description to review.")
    hashes = {file: sha256(file.read_bytes()).digest() for file in source.iterdir()}

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        local = create_library(owner, "Local", source_roots=[str(source)], storage_mode="hardlink")
        base = f"/api/v1/book-libraries/{local['id']}"
        queue = base + "/skipped-files"
        assert owner.post(base + "/scan", headers=HEADERS).json()["added_books"] == 1
        (item,) = owner.get(queue, headers=HEADERS).json()["items"]
        dual = item["book_id"]
        assert (
            owner.post(
                f"{queue}/{item['id']}/resolve",
                headers=HEADERS,
                json={"action": "import_ebook", "book_id": dual},
            ).status_code
            == 200
        )
        single = upload_book(owner, create_library(owner, "Uploads"), "Standalone")
        drive = create_library(owner, "Remote")
        remote = upload_book(owner, drive, "Remote book")
        database = Database(settings.data_dir)
        with database.connect(write=True) as db:
            db.execute(
                "UPDATE book_libraries SET storage_backend='gdrive' WHERE id=?", (drive["id"],)
            )

        rescanned = books(owner, "rescan", remote, dual).json()
        assert rescanned["succeeded"] == [dual]
        assert rescanned["skipped"] == [{"book_id": remote, "reason": "remote_library"}]
        path = f"/api/v1/books/{dual}"
        save_dual_carrier_state(owner, path, block_index=0)
        removed = books(owner, "remove_carrier", single, dual, carrier="ebook").json()
        assert removed["succeeded"] == [dual]
        assert removed["skipped"] == [{"book_id": single, "reason": "single_carrier"}]
        assert removed["requeued_skipped_count"] == 1
        preserved = owner.get(path).json()
        assert preserved["id"] == dual and preserved["has_audiobook"] and not preserved["has_ebook"]
        assert preserved["listening_progress"]["chapter_position_ms"] == 120
        assert [
            bookmark["kind"] for bookmark in owner.get(path + "/bookmarks").json()["items"]
        ] == ["audio"]
        assert owner.get(queue, headers=HEADERS).json()["items"][0]["id"] == item["id"]

        result = books(owner, "delete", "missing", dual, single)
        assert result.json()["succeeded"] == [dual, single]
        assert result.json()["failed"] == [{"book_id": "missing", "reason": "book_not_found"}]
        assert not (Path(local["managed_root"]) / dual).exists()
        assert {file: sha256(file.read_bytes()).digest() for file in hashes} == hashes


def test_batch_intake_handles_mixed_items_and_checks_current_source(
    settings, authenticated_client, tmp_path
):
    root = tmp_path / "intake-batch"
    folder = root / "Book"
    folder.mkdir(parents=True)
    copyfile(AUDIO_FIXTURE, folder / "01.mp3")
    (folder / "metadata.json").write_text(json.dumps({"authors": ["Directory author"]}))
    (folder / "Synopsis.txt").write_text("[b]Clean synopsis[/b]")
    (folder / "Empty.txt").write_text("  ")
    (folder / "Import.txt").write_text("Text to import.")
    (folder / "Changed.txt").write_text("Initial text.")
    (root / "Unmatched.txt").write_text("No book in this folder.")

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        library = create_library(owner, "Batch intake", source_roots=[str(root)])
        base = f"/api/v1/book-libraries/{library['id']}"
        queue = base + "/skipped-files"
        assert owner.post(base + "/scan", headers=HEADERS).json()["added_books"] == 1
        items = {
            Path(item["relative_path"]).name: item
            for item in owner.get(queue, headers=HEADERS).json()["items"]
        }
        ids = {name: item["id"] for name, item in items.items()}
        batch = queue + "/batch-resolve"

        def resolve(action, *names):
            result = owner.post(
                batch,
                headers=HEADERS,
                json={
                    "action": action,
                    "item_ids": [ids.get(name, name) for name in names],
                },
            )
            assert result.status_code == 200, result.text
            assert str(root) not in result.text
            return result.json()

        assert (
            owner.post(
                batch, headers=HEADERS, json={"action": "ignore", "item_ids": [], "extra": True}
            ).status_code
            == 422
        )
        assert (
            owner.post(
                batch, json={"action": "ignore", "item_ids": [ids["Synopsis.txt"]]}
            ).status_code
            == 403
        )
        for role, status in (("listener", 403), ("librarian", 404)):
            assert (
                account(owner, role)
                .post(
                    batch,
                    headers=HEADERS,
                    json={"action": "ignore", "item_ids": [ids["Synopsis.txt"]]},
                )
                .status_code
                == status
            )
        result = resolve(
            "absorb_description",
            "Empty.txt",
            "Synopsis.txt",
            "Unmatched.txt",
            "missing",
            "Synopsis.txt",
        )
        assert result == {
            "action": "absorb_description",
            "total": 4,
            "succeeded": [ids["Synopsis.txt"]],
            "skipped": [
                {"item_id": ids["Empty.txt"], "reason": "description_invalid"},
                {"item_id": ids["Unmatched.txt"], "reason": "book_required"},
            ],
            "failed": [{"item_id": "missing", "reason": "book_skipped_file_not_found"}],
        }
        target = items["Synopsis.txt"]["book_id"]
        assert (
            owner.get(f"/api/v1/books/{target}/metadata").json()["description"] == "Clean synopsis"
        )
        (folder / "Changed.txt").write_text("A changed source file with a different size.")
        result = resolve("import_ebook", "Changed.txt", "Import.txt")
        assert result["succeeded"] == [ids["Import.txt"]]
        assert result["failed"] == [
            {"item_id": ids["Changed.txt"], "reason": "book_skipped_file_source_changed"}
        ]
        imported = next(
            item
            for item in owner.get(
                queue, headers=HEADERS, params={"status": "imported_ebook"}
            ).json()["items"]
        )
        assert imported["book_id"] != target
        manifest = (
            Path(library["managed_root"]) / imported["book_id"] / ".wildstring" / "manifest.json"
        )
        assert json.loads(manifest.read_text())["authors"] == ["Directory author"]
        result = resolve("ignore", "Synopsis.txt", "Unmatched.txt")
        assert result["skipped"] == [{"item_id": ids["Synopsis.txt"], "reason": "already_resolved"}]
        assert result["succeeded"] == [ids["Unmatched.txt"]]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE book_libraries SET storage_backend='gdrive' WHERE id=?", (library["id"],)
            )
        remote = owner.post(
            batch, headers=HEADERS, json={"action": "ignore", "item_ids": [ids["Empty.txt"]]}
        )
        assert (
            remote.status_code == 409
            and remote.json()["detail"] == "remote_storage_local_operation"
        )


def test_hardlink_scan_and_pairing_use_origin_when_procfs_is_unavailable(
    settings, authenticated_client, tmp_path, monkeypatch
):
    source = tmp_path / "hardlink-source"
    source.mkdir()
    audio = source / "Audio.mp3"
    copyfile(AUDIO_FIXTURE, audio)
    ebook = source / "Reading" / "Reading.txt"
    ebook.parent.mkdir()
    ebook.write_text("第一章\n正文可独立阅读。")
    is_dir = Path.is_dir
    monkeypatch.setattr(Path, "is_dir", lambda path: path != Path("/proc/self/fd") and is_dir(path))

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        library = create_library(
            owner,
            "Hardlink fallback",
            source_roots=[str(source)],
            storage_mode="hardlink",
            auto_pair=False,
        )
        scan = owner.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS)
        assert scan.json()["errors"] == 0 and scan.json()["added_books"] == 2, scan.text
        listing = owner.get("/api/v1/books").json()["items"]
        ebook_id = next(item["id"] for item in listing if item["has_ebook"])
        audio_id = next(item["id"] for item in listing if item["has_audiobook"])
        merged = owner.post(
            f"/api/v1/books/{ebook_id}/pair",
            headers=HEADERS,
            json={"other_book_id": audio_id},
        )
        assert merged.status_code == 200, merged.text
        managed = Path(library["managed_root"]) / ebook_id
        (audio_link,) = managed.glob("*.mp3")
        (ebook_link,) = managed.glob("*.txt")
        assert audio_link.samefile(audio)
        assert ebook_link.samefile(ebook)
