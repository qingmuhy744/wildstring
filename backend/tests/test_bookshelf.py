"""Book libraries share the server's storage boundary and use separate grants."""

import json
import math
import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from test_multiple_libraries import HEADERS, listener

from wildstring.database import SCHEMA_VERSION, Database


def create_library(client, name, **fields):
    response = client.post("/api/v1/book-libraries", headers=HEADERS, json={"name": name, **fields})
    assert response.status_code == 201, response.text
    return response.json()


def test_book_picker_shortcuts_and_source_protection(
    settings, authenticated_client, tmp_path, monkeypatch
):
    settings.music_dir.mkdir()
    source = tmp_path / "books-source"
    source.mkdir()
    home = tmp_path / "home"
    home.mkdir()
    monkeypatch.setenv("HOME", str(home))
    managed = settings.data_dir / "books"
    endpoint = "/api/v1/libraries/folders"
    with authenticated_client(settings) as client:

        def locations(purpose):
            response = client.get(endpoint, params={"purpose": purpose})
            assert response.status_code == 200, response.text
            return [(item["kind"], item["path"]) for item in response.json()["items"]]

        common = [("home", str(home)), ("server_root", "/")]
        assert locations("book_source") == common
        assert locations("book_managed") == common
        assert not managed.exists()
        create_library(client, "Reading", source_roots=[str(source)])
        assert locations("book_source") == common
        assert locations("book_managed") == [("book_managed_root", str(managed)), *common]

        legacy = client.get(endpoint)
        assert legacy.status_code == 200, legacy.text
        assert [item["kind"] for item in legacy.json()["items"]] == [
            "music_source",
            "managed_storage",
            "book_managed_root",
            "server_root",
        ]
        listing = client.get(endpoint, params={"purpose": "book_source", "path": str(source)})
        assert listing.status_code == 200, listing.text
        assert listing.json()["can_create"] is False
        assert listing.json()["creation_blocked_reason"] == "read_only_source"
        response = client.post(
            endpoint,
            headers=HEADERS,
            json={"parent_path": str(source), "name": "must-not-create"},
        )
        assert response.status_code == 403, response.text
        assert response.json()["detail"] == "folder_source_read_only"
        assert not (source / "must-not-create").exists()


def test_book_library_sources_have_one_row_per_directory(settings, authenticated_client, tmp_path):
    sources = [tmp_path / "source-one", tmp_path / "source-two"]
    for source in sources:
        source.mkdir()
    custom = tmp_path / "custom-books"
    with authenticated_client(settings) as client:
        created = create_library(client, "Reading", source_roots=list(map(str, sources)))
        assert Path(created["managed_root"]) == settings.data_dir / "books" / created["id"]
        assert Path(created["managed_root"]).is_dir()
        shared = create_library(client, "Shared", managed_root=str(custom), default_access="all")
        assert shared["managed_root"] == str(custom)
        assert custom.is_dir()

    with Database(settings.data_dir).connect() as db:
        registered = db.execute(
            "SELECT root, watch_enabled FROM book_library_sources WHERE library_id=? ORDER BY root",
            (created["id"],),
        )
        assert [tuple(row) for row in registered] == [(str(path), 1) for path in sources]
        assert db.execute(
            "SELECT storage_mode, default_access FROM book_libraries WHERE id=?",
            (created["id"],),
        ).fetchone()[:] == ("copy", "restricted")
        assert db.execute("PRAGMA foreign_key_check").fetchall() == []


def test_book_hardlink_migration_uses_shared_storage(settings, authenticated_client, tmp_path):
    source = tmp_path / "book-source"
    source.mkdir()
    original = source / "Story.txt"
    original.write_text("第一章\n用于迁移的正文", encoding="utf-8")
    target = tmp_path / "book-target"
    with authenticated_client(settings) as owner:
        library = create_library(owner, "Move books", source_roots=[str(source)])
        endpoint = f"/api/v1/book-libraries/{library['id']}"
        scan = owner.post(f"{endpoint}/scan", headers=HEADERS)
        assert scan.status_code == 200, scan.text
        (book,) = owner.get("/api/v1/books").json()["items"]
        applied = owner.post(
            f"{endpoint}/migrations",
            headers=HEADERS,
            json={
                "version": library["version"],
                "target_storage_mode": "hardlink",
                "managed_root": str(target),
            },
        )
        assert applied.status_code == 202, applied.text
        for _ in range(120):
            (job,) = owner.get(f"{endpoint}/migrations").json()["items"]
            if job["status"] in {"failed", "completed"}:
                break
            time.sleep(0.05)
        assert job["status"] == "completed", job
        assert "rebind" not in job
        (published,) = target.rglob("*.txt")
        assert published.samefile(original)
        assert list(Path(library["managed_root"]).rglob("*.txt"))
        assert owner.get(f"/api/v1/books/{book['id']}").status_code == 200


def test_restricted_books_require_a_book_grant_and_hide_paths(settings, authenticated_client):
    with authenticated_client(settings) as owner:
        private = create_library(owner, "Private")
        public = create_library(owner, "Public", default_access="all")
        library_id = private["id"]
        reader, user_id = listener(owner, [])
        with Database(settings.data_dir).connect(write=True) as db:
            db.executemany(
                """INSERT INTO books(id,library_id,managed_dir,title,sort_title,created_at,updated_at)
                VALUES (?,?,?,?,?,1,1)""",
                [
                    ("private-book", library_id, "private-local-path", "Private", "Private"),
                    ("public-book", public["id"], "public-local-path", "Public", "Public"),
                ],
            )

        assert TestClient(owner.app).get("/api/v1/books").status_code == 401
        assert owner.get("/api/v1/books/private-book").status_code == 200
        assert reader.get("/api/v1/book-libraries").json()["items"][0]["id"] == public["id"]
        assert reader.get("/api/v1/books").json()["items"][0]["id"] == "public-book"
        denied = reader.get("/api/v1/books/private-book")
        missing = reader.get("/api/v1/books/missing")
        assert denied.status_code == missing.status_code == 404
        assert denied.json() == missing.json()
        assert reader.get("/api/v1/books", params={"library_id": library_id}).status_code == 404
        grant = f"/api/v1/book-libraries/{library_id}/access/{user_id}"
        assert reader.put(grant, headers=HEADERS, json={"granted": True}).status_code == 403
        assert owner.put(grant, headers=HEADERS, json={"granted": True}).status_code == 200

        response = reader.get(
            "/api/v1/books/private-book", headers={"X-Wildstring-Library": "missing-music-library"}
        )
        assert response.status_code == 200
        assert response.json() == {
            "id": "private-book",
            "library_id": library_id,
            "title": "Private",
            "metadata_version": 1,
            "locked_fields": [],
            "overrides": {},
            "subtitle": None,
            "authors": [],
            "narrators": [],
            "series_name": None,
            "series_index": None,
            "description": None,
            "ebook_summary": None,
            "audiobook_summary": None,
            "publisher": None,
            "published_year": None,
            "language": None,
            "isbn10": None,
            "isbn13": None,
            "tags": [],
            "has_cover": False,
            "has_ebook": False,
            "has_audiobook": False,
            "progress_status": "unread",
            "resume_kind": None,
            "reading_progress": None,
            "listening_progress": None,
        }
        assert owner.put(grant, headers=HEADERS, json={"granted": False}).status_code == 200
        assert reader.get("/api/v1/books/private-book").status_code == 404


def test_book_and_music_storage_boundaries_include_migration_reservations(
    settings, authenticated_client, tmp_path
):
    music_source = settings.music_dir
    music_source.mkdir()
    book_source = tmp_path / "book-source"
    book_source.mkdir()
    empty_child = book_source / "empty"
    empty_child.mkdir()
    music_extra = tmp_path / "new-music-source"
    music_extra.mkdir()
    reserved_target = tmp_path / "reserved-by-book-migration"
    reserved_target.mkdir()
    book_endpoint = "/api/v1/book-libraries"
    music_endpoint = "/api/v1/libraries"

    with authenticated_client(settings) as client:
        music_create = client.post(
            music_endpoint,
            headers=HEADERS,
            json={"name": "Music Source", "source_roots": [str(music_source)]},
        )
        assert music_create.status_code == 201, music_create.text
        book = create_library(client, "Reading", source_roots=[str(book_source)])
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                """INSERT INTO book_library_migrations
                   (id,library_id,source_root,target_root,library_version,created_by,created_at,updated_at)
                   VALUES ('book-move',?,?,?,1,'admin',1,1)""",
                (book["id"], book["managed_root"], str(reserved_target)),
            )

        book_into_music = client.post(
            book_endpoint, headers=HEADERS, json={"name": "Bad", "managed_root": str(music_source)}
        )
        assert book_into_music.status_code == 422
        assert book_into_music.json()["detail"] == "library_target_invalid"
        fresh_book_source = tmp_path / "fresh-book-source"
        fresh_book_source.mkdir()
        for runtime_target in (
            settings.data_dir / "dev-audiobooks" / "managed",
            settings.data_dir / "books",
        ):
            book_in_runtime = client.post(
                book_endpoint,
                headers=HEADERS,
                json={
                    "name": "BadRuntime",
                    "source_roots": [str(fresh_book_source)],
                    "managed_root": str(runtime_target),
                },
            )
            assert book_in_runtime.status_code == 422
            assert book_in_runtime.json()["detail"] == "library_target_runtime_books"
        book_overlaps_own_source = client.post(
            book_endpoint,
            headers=HEADERS,
            json={
                "name": "BadSelfOverlap",
                "source_roots": [str(fresh_book_source)],
                "managed_root": str(fresh_book_source / "nested"),
            },
        )
        assert book_overlaps_own_source.status_code == 422
        assert book_overlaps_own_source.json()["detail"] == "library_target_overlaps_source"
        source_into_music = client.post(
            book_endpoint,
            headers=HEADERS,
            json={"name": "Bad", "source_roots": [str(music_source)]},
        )
        assert source_into_music.status_code == 422
        assert source_into_music.json()["detail"] == "library_sources_overlap"
        for target in (empty_child, reserved_target):
            music_into_books = client.post(
                music_endpoint,
                headers=HEADERS,
                json={
                    "name": "Bad",
                    "source_roots": [str(music_extra)],
                    "managed_root": str(target),
                },
            )
            assert music_into_books.status_code == 422
            assert music_into_books.json()["detail"] == "library_target_invalid"
        music_source_into_books = client.post(
            music_endpoint,
            headers=HEADERS,
            json={"name": "Bad", "source_roots": [str(book_source)]},
        )
        assert music_source_into_books.status_code == 422
        assert music_source_into_books.json()["detail"] == "library_sources_overlap"
        write_into_source = client.post(
            music_endpoint + "/folders",
            headers=HEADERS,
            json={"parent_path": str(book_source), "name": "should-not-exist"},
        )
        assert write_into_source.status_code == 403
        assert write_into_source.json()["detail"] == "folder_source_read_only"
        assert not (book_source / "should-not-exist").exists()


def test_upload_scanning_portable_metadata_and_personal_checkpoints(
    settings, authenticated_client, tmp_path
):
    source = tmp_path / "book-source"
    source.mkdir()
    original = source / "Scanner.txt"
    original.write_text("第一章\n来自扫描的正文")
    with authenticated_client(settings) as owner:
        library = create_library(
            owner,
            "Shared",
            source_roots=[str(source)],
            default_access="all",
            storage_mode="hardlink",
        )
        library_id = library["id"]
        scan = owner.post(f"/api/v1/book-libraries/{library_id}/scan", headers=HEADERS)
        assert scan.status_code == 200, scan.text
        assert scan.json()["added_books"] == 1, scan.text
        scanned = owner.get("/api/v1/books").json()["items"][0]
        with Database(settings.data_dir).connect() as db:
            record = db.execute(
                "SELECT * FROM book_ebooks WHERE book_id=?", (scanned["id"],)
            ).fetchone()
        assert record["link_mode"] == "hardlink"
        assert (
            original.stat().st_ino
            == (Path(library["managed_root"]) / record["managed_path"]).stat().st_ino
        )

        denied = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": library_id},
            files={"file": ("masked.txt", b"ID3masked", "text/plain")},
        )
        assert denied.status_code == 422
        assert denied.json()["detail"] == "audio_upload_forbidden"
        response = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": library_id},
            files={"file": ("Reader.txt", "第一章\n听见撒野".encode(), "text/plain")},
        )
        assert response.status_code == 201, response.text
        identity = response.json()["id"]
        prefix = f"/api/v1/books/{identity}"
        manifest = owner.get(prefix + "/ebook/manifest").json()
        assert manifest["chapters"][0]["title"] == "第一章"
        assert (
            owner.get(prefix + "/ebook/search", params={"q": "撒野"}).json()["items"][0][
                "char_offset"
            ]
            == 2
        )
        assert (
            owner.get(prefix + "/ebook/download", headers={"Range": "bytes=0-2"}).status_code == 206
        )
        changed = owner.patch(
            prefix + "/metadata",
            headers=HEADERS,
            json={"title": "精选撒野", "publisher": None, "series_index": None},
        )
        assert changed.status_code == 200, changed.text

        reader, _ = listener(owner, [])
        progress = prefix + "/reading-progress"
        body = {
            "device_id": "device",
            "session_id": "reading-session-00001",
            "base_version": 0,
            "sequence": 1,
            "spine_index": 0,
            "block_index": 1,
            "char_offset": 2,
        }
        assert owner.put(progress, headers=HEADERS, json=body).json()["version"] == 1
        conflict = owner.put(
            progress, headers=HEADERS, json=body | {"session_id": "reading-session-00002"}
        )
        assert conflict.status_code == 409
        assert reader.get(progress).json()["version"] == 0
        assert owner.get("/api/v1/books").json()["items"][0]["resume_kind"] == "reading"
        reader_book = next(
            book for book in reader.get("/api/v1/books").json()["items"] if book["id"] == identity
        )
        assert reader_book["resume_kind"] is None
        assert reader_book["progress_status"] == "unread"
        assert reader_book["reading_progress"] is None
        reader_detail = reader.get(prefix).json()
        assert {key: reader_detail[key] for key in reader_book} == reader_book
        details = owner.get(prefix).json()
        assert details["reading_progress"]["spine_index"] == 0
        assert details["reading_progress"]["chapter_title"] == "第一章"
        assert details["reading_progress"]["overall_ratio"] > 0
        assert details["reading_progress"]["completed"] is False
        assert details["listening_progress"] is None
        listed = owner.get("/api/v1/books").json()["items"][0]
        assert {key: details[key] for key in listed} == listed
        annotation = {
            "spine_index": 0,
            "start_block_index": 1,
            "start_char_offset": 0,
            "end_block_index": 1,
            "end_char_offset": 2,
            "selected_text": "听见",
            "color": "sage",
        }
        created = owner.post(prefix + "/annotations", headers=HEADERS, json=annotation)
        assert created.status_code == 201
        saved = owner.get(prefix + "/annotations").json()["items"][0]
        database = Database(settings.data_dir)
        with database.connect(write=True) as db:
            db.execute("PRAGMA user_version = 60")
        database.initialize()
        assert owner.get(prefix + "/annotations").json()["items"] == [saved]
        edited = owner.put(
            prefix + f"/annotations/{saved['id']}",
            headers=HEADERS,
            json=annotation | {"color": "#Ab12Cf"},
        )
        assert edited.status_code == 200
        assert edited.json()["color"] == "#ab12cf"
        for invalid in ("#abc", "#ab122233", "SAGE", "#abcdeg", "#ffffff\n"):
            response = owner.post(
                prefix + "/annotations", headers=HEADERS, json=annotation | {"color": invalid}
            )
            assert response.status_code == 422
        mark = owner.post(
            prefix + "/bookmarks",
            headers=HEADERS,
            json={
                "kind": "ebook",
                "spine_index": 0,
                "block_index": 1,
                "char_offset": 2,
                "note": "only the owner sees this",
            },
        )
        assert mark.status_code == 201, mark.text
        assert reader.get(prefix + "/bookmarks").json() == {"items": []}
        export = owner.post(f"/api/v1/book-libraries/{library_id}/export-sidecars", headers=HEADERS)
        assert export.json()["sidecars_written"] == 2, export.text
        path = Path(library["managed_root"]) / identity / ".wildstring" / "manifest.json"
        manifest_text = path.read_text()
        assert "精选撒野" in manifest_text
        manifest = json.loads(manifest_text)
        assert {"publisher", "series_index"} <= set(manifest["locked_fields"])
        assert manifest["publisher"] is manifest["series_index"] is None
        assert "only the owner sees this" not in manifest_text
        assert "session_id" not in manifest_text and "user_id" not in manifest_text


def sample_epub(with_audio=False, *, extra_metadata=""):
    from io import BytesIO
    from zipfile import ZipFile

    buffer = BytesIO()
    with ZipFile(buffer, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr(
            "META-INF/container.xml",
            '<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>',
        )
        archive.writestr(
            "OEBPS/book.opf",
            "<package><metadata><title>Portable EPUB</title><creator>Reader</creator>"
            f"{extra_metadata}</metadata>"
            '<manifest><item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>'
            '<item id="toc" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>'
            '</manifest><spine><itemref idref="one"/></spine></package>',
        )
        archive.writestr(
            "OEBPS/nav.xhtml",
            '<html xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc">'
            '<a href="one.xhtml#opening">Opening</a></nav></body></html>',
        )
        archive.writestr(
            "OEBPS/one.xhtml",
            "<html><body><h1>Chapter</h1><p>Visible text</p><script>not rendered</script>"
            '<img src="https://invalid.example/external.png"/></body></html>',
        )
        if with_audio:
            archive.writestr("OEBPS/masked.bin", b"OggS audio")
    return buffer.getvalue()


def test_epub_safety_pair_split_and_portable_share(settings, authenticated_client, tmp_path):
    import shutil

    source = tmp_path / "audio-only"
    source.mkdir()
    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    shutil.copyfile(fixture, source / "script.mp3")
    with authenticated_client(settings) as owner:
        library = create_library(owner, "Original", source_roots=[str(source)], auto_pair=False)
        lib = library["id"]
        assert (
            owner.post(f"/api/v1/book-libraries/{lib}/scan", headers=HEADERS).json()["added_books"]
            == 1
        )

        def upload(payload):
            return owner.post(
                "/api/v1/books/upload",
                headers=HEADERS,
                data={"library_id": lib},
                files={"file": ("sample.epub", payload, "application/epub+zip")},
            )

        rejected = upload(sample_epub(with_audio=True))
        assert rejected.status_code == 422 and rejected.json()["detail"] == "audio_upload_forbidden"
        accepted = upload(sample_epub())
        assert accepted.status_code == 201, accepted.text
        identity = accepted.json()["id"]
        prefix = f"/api/v1/books/{identity}"
        chapter = owner.get(prefix + "/ebook/chapters/0").json()
        assert chapter["title"] == "Opening"
        assert [block["text"] for block in chapter["blocks"]] == ["Chapter", "Visible text"]
        audio = next(
            book for book in owner.get("/api/v1/books").json()["items"] if book["has_audiobook"]
        )
        paired = owner.post(prefix + "/pair", headers=HEADERS, json={"other_book_id": audio["id"]})
        assert paired.status_code == 200, paired.text
        source_audio = source / "script.mp3"
        before = source_audio.stat()
        corrected = owner.patch(
            prefix + "/audiobook/chapters/0", headers=HEADERS, json={"title": "Corrected opening"}
        )
        assert corrected.json() == {
            "chapter_index": 0,
            "title": "Corrected opening",
            "section_title": None,
            "hidden": False,
        }
        sidecar = Path(library["managed_root"]) / identity / ".wildstring" / "manifest.json"
        assert (
            json.loads(sidecar.read_text())["audiobook"]["chapters"][0]["title"]
            == "Corrected opening"
        )
        assert source_audio.stat().st_mtime_ns == before.st_mtime_ns
        assert (
            owner.get(
                prefix + "/audiobook/files/0/stream", headers={"Range": "bytes=0-9"}
            ).status_code
            == 206
        )
        converted = owner.head(
            prefix + "/audiobook/files/0/stream", params={"format": "aac", "bitrate_kbps": 128}
        )
        assert converted.status_code == 200
        assert converted.headers["X-Wildstring-Codec"] == "aac"
        split = owner.post(prefix + "/split", headers=HEADERS, json={"carrier": "audiobook"})
        assert split.status_code == 201, split.text
        assert owner.get(f"/api/v1/books/{split.json()['id']}/audiobook").status_code == 200
        assert owner.get(prefix + "/audiobook").status_code == 404
        assert (
            owner.patch(
                prefix + "/metadata",
                headers=HEADERS,
                json={"title": "Edited EPUB", "locked_fields": ["title"]},
            ).status_code
            == 200
        )

        shared = tmp_path / "shared-edition"
        shutil.copytree(Path(library["managed_root"]) / identity, shared)
        second = create_library(owner, "Recipient", source_roots=[str(shared)])
        scan = owner.post(f"/api/v1/book-libraries/{second['id']}/scan", headers=HEADERS)
        assert scan.json()["added_books"] == 1, scan.text
        restored = owner.get("/api/v1/books", params={"library_id": second["id"]}).json()["items"][
            0
        ]
        assert restored["title"] == "Edited EPUB"
        meta = owner.get(f"/api/v1/books/{restored['id']}/metadata").json()
        assert meta["locked_fields"] == ["title"]


def test_book_metadata_providers_return_only_typed_public_fields(
    settings, authenticated_client, monkeypatch
):
    from urllib.error import HTTPError
    from urllib.parse import urlsplit

    from wildstring.books import providers
    from wildstring.podcasts import PodcastURLRejected

    answers = {
        "openlibrary.org": {
            "docs": [{"title": "Open", "author_name": ["One"], "password": "excluded"}]
        },
        "www.googleapis.com": {
            "items": [
                {
                    "id": "google",
                    "volumeInfo": {"title": "Google", "description": "<script>x</script>"},
                }
            ]
        },
        "itunes.apple.com": {
            "results": [
                {"collectionId": 17, "collectionName": "Apple", "artistName": "Three"},
                {"trackId": 29, "trackName": "Apple Ebook", "artistName": "Author"},
            ]
        },
    }
    observed_queries = []

    def fake_request_bytes(request, **kwargs):
        parts = urlsplit(request.full_url)
        observed_queries.append((parts.hostname, parts.query))
        assert parts.scheme == "https"
        if "FakeIpQuery" in parts.query:
            raise PodcastURLRejected("remote_url_fake_ip")
        if "RateLimitQuery" in parts.query:
            raise HTTPError(request.full_url, 429, "Too Many Requests", {"Retry-After": "12"}, None)
        if parts.hostname == "www.googleapis.com" and "EmptyResultQuery" in parts.query:
            payload = json.dumps({"totalItems": 0}).encode("utf-8")
        else:
            payload = json.dumps(answers[parts.hostname]).encode("utf-8")
        return 200, {}, payload

    monkeypatch.setattr(providers, "request_bytes", fake_request_bytes)
    with authenticated_client(settings) as owner:
        library = create_library(owner, "Search")
        response = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": library["id"]},
            files={"file": ("search.txt", b"Search", "text/plain")},
        )
        assert response.status_code == 201, response.text
        identity = response.json()["id"]

        # Google Books is disabled by default; Apple iTunes and Open Library are enabled.
        sources = owner.get("/api/v1/books/metadata/sources").json()
        assert [item["id"] for item in sources["items"]] == ["itunes", "openlibrary"]
        assert {item["id"]: item["enabled"] for item in sources["all_sources"]} == {
            "itunes": True,
            "openlibrary": True,
            "google_books": False,
        }
        assert (
            owner.get(
                f"/api/v1/books/{identity}/metadata/search",
                params={"sources": "google_books"},
            ).status_code
            == 422
        )

        # Multi-source search merges iTunes (including ebook trackName) and Open Library.
        multi = owner.get(
            f"/api/v1/books/{identity}/metadata/search",
            params={"sources": "itunes,openlibrary", "q": "Walden"},
        )
        assert multi.status_code == 200, multi.text
        titles = [item["fields"]["title"] for item in multi.json()["items"]]
        assert "Apple" in titles and "Apple Ebook" in titles and "Open" in titles

        # Short (<3 char) Open Library query uses `title=` instead of `q=`.
        short_ol = owner.get(
            f"/api/v1/books/{identity}/metadata/search",
            params={"sources": "openlibrary", "q": "三体"},
        )
        assert short_ol.status_code == 200
        assert any(
            host == "openlibrary.org" and "title=" in query and "&q=" not in f"&{query}"
            for host, query in observed_queries
        )

        # Enabling Google Books allows selecting it via `sources=`.
        updated = owner.put(
            "/api/v1/books/metadata/sources",
            headers=HEADERS,
            json={"google_books": True},
        )
        assert updated.status_code == 200
        assert [item["id"] for item in updated.json()["items"]] == [
            "itunes",
            "openlibrary",
            "google_books",
        ]

        # Explicit provider parameter stays backward-compatible, including Fake-IP 422 & 429.
        for provider, title in (
            ("openlibrary", "Open"),
            ("google_books", "Google"),
            ("itunes", "Apple"),
        ):
            found = owner.get(
                f"/api/v1/books/{identity}/metadata/search", params={"provider": provider}
            )
            assert found.status_code == 200, found.text
            assert found.json()["items"][0]["fields"]["title"] == title
            assert "password" not in found.text and "<script>" not in found.text
        empty_google = owner.get(
            f"/api/v1/books/{identity}/metadata/search",
            params={"provider": "google_books", "q": "EmptyResultQuery"},
        )
        assert empty_google.status_code == 200 and empty_google.json()["items"] == []
        fake_ip = owner.get(
            f"/api/v1/books/{identity}/metadata/search",
            params={"provider": "openlibrary", "q": "FakeIpQuery"},
        )
        assert fake_ip.status_code == 422 and fake_ip.json()["detail"] == "remote_url_fake_ip"
        limited = owner.get(
            f"/api/v1/books/{identity}/metadata/search",
            params={"provider": "google_books", "q": "RateLimitQuery"},
        )
        assert (
            limited.status_code == 429 and limited.json()["detail"] == "book_metadata_rate_limited"
        )


def test_ebook_upload_without_library_id_uses_or_creates_copy_library_never_hardlink(
    settings, authenticated_client, tmp_path
):
    source = tmp_path / "hardlink-source"
    source.mkdir()
    with authenticated_client(settings) as owner:
        hardlink_lib = create_library(
            owner,
            "Studio",
            source_roots=[str(source)],
            storage_mode="hardlink",
        )
        first = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            files={"file": ("DirectOne.txt", "第一章\n直接上传".encode(), "text/plain")},
        )
        assert first.status_code == 201, first.text
        first_book = owner.get(f"/api/v1/books/{first.json()['id']}").json()
        assert first_book["library_id"] != hardlink_lib["id"]
        libs = owner.get("/api/v1/book-libraries").json()["items"]
        copy_libs = [item for item in libs if item["storage_mode"] == "copy"]
        assert len(copy_libs) == 1
        assert copy_libs[0]["default_access"] == "restricted"
        assert first_book["library_id"] == copy_libs[0]["id"]

        ungranted_reader, _ = listener(owner, [])
        assert ungranted_reader.get(f"/api/v1/books/{first_book['id']}").status_code == 404

        second = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            files={"file": ("DirectTwo.txt", "第一章\n再次直传".encode(), "text/plain")},
        )
        assert second.status_code == 201, second.text
        second_book = owner.get(f"/api/v1/books/{second.json()['id']}").json()
        assert second_book["library_id"] == copy_libs[0]["id"]


def test_ebook_utf16_inline_runs_child_tail_and_zip_spine_decompression_guards(
    settings, authenticated_client, monkeypatch
):
    from io import BytesIO
    from zipfile import ZipFile

    from PIL import Image

    with authenticated_client(settings) as owner:
        library = create_library(owner, "Guards")
        lib = library["id"]

        # 1. UTF-16 LE BOM TXT upload must not trigger MPEG sync-byte false positive.
        utf16_text = "Chapter 1\n\n\ufffd Safe UTF-16 body."
        up = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib},
            files={"file": ("utf16.txt", utf16_text.encode("utf-16"), "text/plain")},
        )
        assert up.status_code == 201, up.text
        ch0 = owner.get(f"/api/v1/books/{up.json()['id']}/ebook/chapters/0").json()
        assert any("Safe UTF-16 body." in block["text"] for block in ch0["blocks"])

        # 2. XHTML preserves child.tail around stripped tags, inline runs, and nested div>span.
        buf = BytesIO()
        with ZipFile(buf, "w") as archive:
            archive.writestr("mimetype", "application/epub+zip")
            archive.writestr(
                "META-INF/container.xml",
                '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>',
            )
            archive.writestr(
                "book.opf",
                "<package><metadata><title>Runs Book</title></metadata>"
                '<manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>'
                '<spine><itemref idref="c1"/></spine></package>',
            )
            archive.writestr(
                "c1.xhtml",
                "<html><body>"
                "<p>Lead <script>bad()</script>tail <b>bold</b> <em>ital</em> <code>mono</code></p>"
                "<div><span>Inner</span> span</div>"
                "</body></html>",
            )
        runs_up = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib},
            files={"file": ("runs.epub", buf.getvalue(), "application/epub+zip")},
        )
        assert runs_up.status_code == 201, runs_up.text
        blocks = owner.get(f"/api/v1/books/{runs_up.json()['id']}/ebook/chapters/0").json()[
            "blocks"
        ]
        assert "Lead tail" in blocks[0]["text"]
        assert any(r.get("bold") and "bold" in r["text"] for r in blocks[0]["runs"])
        assert any(r.get("italic") and "ital" in r["text"] for r in blocks[0]["runs"])
        assert any(r.get("code") and "mono" in r["text"] for r in blocks[0]["runs"])
        assert blocks[1]["text"] == "Inner span"

        # 3. Excessive spine refs rejected cleanly with 422.
        spine_buf = BytesIO()
        with ZipFile(spine_buf, "w") as archive:
            archive.writestr("mimetype", "application/epub+zip")
            archive.writestr(
                "META-INF/container.xml",
                '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>',
            )
            refs = "".join('<itemref idref="c1"/>' for _ in range(1005))
            archive.writestr(
                "book.opf",
                "<package><metadata><title>Spine DoS</title></metadata>"
                '<manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>'
                f"<spine>{refs}</spine></package>",
            )
            archive.writestr("c1.xhtml", "<html><body><p>Hi</p></body></html>")
        dos_resp = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib},
            files={"file": ("spine-dos.epub", spine_buf.getvalue(), "application/epub+zip")},
        )
        assert dos_resp.status_code == 422

        # 4. DecompressionBombError on oversized cover pixel bomb returns 422 invalid_image.
        tiny_img = BytesIO()
        Image.new("RGB", (20, 20), (120, 90, 60)).save(tiny_img, format="PNG")
        monkeypatch.setattr(Image, "MAX_IMAGE_PIXELS", 10)
        bomb_cover = owner.post(
            f"/api/v1/books/{runs_up.json()['id']}/cover",
            headers=HEADERS,
            files={"file": ("bomb.png", tiny_img.getvalue(), "image/png")},
        )
        assert bomb_cover.status_code == 422


def test_audiobook_incremental_rescan_auto_pair_isolation_and_manual_pair_merge(
    settings, authenticated_client, tmp_path
):
    import shutil

    from wildstring.library.importer import import_music

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "audio-books"
    series = source / "Series One"
    series.mkdir(parents=True)
    shutil.copyfile(fixture, series / "part1.mp3")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "AudioRescan", source_roots=[str(source)], auto_pair=True)
        lib_id = lib["id"]

        # Upload an independent ebook that must NOT be overwritten when scanning same folder.
        ext = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib_id},
            files={"file": ("external.txt", b"Series One\nIndependent upload.", "text/plain")},
        )
        assert ext.status_code == 201
        ext_id = ext.json()["id"]

        scan1 = owner.post(f"/api/v1/book-libraries/{lib_id}/scan", headers=HEADERS)
        assert scan1.status_code == 200 and scan1.json()["added_books"] == 1
        scanned_audio = next(
            b
            for b in owner.get("/api/v1/books", params={"library_id": lib_id}).json()["items"]
            if b["id"] != ext_id
        )
        audio_id = scanned_audio["id"]

        # Save chapter title edit and listening checkpoint before incremental rescan.
        assert (
            owner.patch(
                f"/api/v1/books/{audio_id}/audiobook/chapters/0",
                headers=HEADERS,
                json={"title": "Edited Part 1"},
            ).status_code
            == 200
        )
        assert (
            owner.put(
                f"/api/v1/books/{audio_id}/listening-progress",
                headers=HEADERS,
                json={
                    "session_id": "audio-session-0001",
                    "device_id": "d1",
                    "base_version": 0,
                    "sequence": 1,
                    "chapter_index": 0,
                    "chapter_position_ms": 500,
                },
            ).status_code
            == 200
        )

        # Add part2.mp3 in same directory and rescan -> same book_id, preserved title & progress!
        shutil.copyfile(fixture, series / "part2.mp3")
        scan2 = owner.post(f"/api/v1/book-libraries/{lib_id}/scan", headers=HEADERS)
        assert scan2.status_code == 200 and scan2.json()["updated_books"] == 1
        chapters = owner.get(f"/api/v1/books/{audio_id}/audiobook").json()["chapters"]
        assert len(chapters) == 2 and chapters[0]["title"] == "Edited Part 1"
        assert owner.get(f"/api/v1/books/{audio_id}/listening-progress").json()["version"] == 1
        assert owner.get(f"/api/v1/books/{ext_id}/audiobook").status_code == 404

        # Manual pair merges newer reading progress & removes paired directory cleanly.
        assert (
            owner.put(
                f"/api/v1/books/{ext_id}/reading-progress",
                headers=HEADERS,
                json={
                    "session_id": "ebook-session-0001",
                    "device_id": "d1",
                    "base_version": 0,
                    "sequence": 1,
                    "spine_index": 0,
                    "block_index": 0,
                    "char_offset": 2,
                },
            ).status_code
            == 200
        )
        paired = owner.post(
            f"/api/v1/books/{audio_id}/pair",
            headers=HEADERS,
            json={"other_book_id": ext_id},
        )
        assert paired.status_code == 200
        assert not (Path(lib["managed_root"]) / ext_id).exists()
        assert owner.get(f"/api/v1/books/{audio_id}/reading-progress").json()["char_offset"] == 2
        dual = owner.get(f"/api/v1/books/{audio_id}").json()
        catalog_item = owner.get("/api/v1/books", params={"library_id": lib_id}).json()["items"][0]
        assert {key: dual[key] for key in catalog_item} == catalog_item
        assert dual["resume_kind"] == "reading"
        assert dual["progress_status"] == "in_progress"
        audio = dual["listening_progress"]
        assert audio["chapter_title"] == "Edited Part 1"
        assert audio["chapter_index"] == 0
        assert audio["chapter_position_ms"] == audio["book_position_ms"] == 500
        assert math.isclose(audio["overall_ratio"], 500 / audio["total_duration_ms"])
        assert audio["playback_rate"] == 1
        assert not audio["completed"]
        assert audio["updated_at"] < dual["reading_progress"]["updated_at"]
        assert callable(import_music)


def test_zero_block_progress_restart_intent_and_access_list(settings, authenticated_client):
    from io import BytesIO
    from zipfile import ZipFile

    buf = BytesIO()
    with ZipFile(buf, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr(
            "META-INF/container.xml",
            '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>',
        )
        archive.writestr(
            "book.opf",
            "<package><metadata><title>Blank</title></metadata>"
            '<manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>'
            '<spine><itemref idref="c1"/></spine></package>',
        )
        archive.writestr("c1.xhtml", "<html><body><div></div></body></html>")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "BlankCap")
        reader, user_id = listener(owner, [])
        assert (
            owner.put(
                f"/api/v1/book-libraries/{lib['id']}/access/{user_id}",
                headers=HEADERS,
                json={"granted": True},
            ).status_code
            == 200
        )
        access = owner.get(f"/api/v1/book-libraries/{lib['id']}/access")
        assert access.status_code == 200 and access.json()["user_ids"] == [user_id]
        assert reader.get(f"/api/v1/book-libraries/{lib['id']}/access").status_code == 403

        up = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("blank.epub", buf.getvalue(), "application/epub+zip")},
        )
        assert up.status_code == 201
        bid = up.json()["id"]
        fin = owner.put(
            f"/api/v1/books/{bid}/reading-progress",
            headers=HEADERS,
            json={
                "session_id": "reading-done-00001",
                "device_id": "d1",
                "base_version": 0,
                "sequence": 1,
                "spine_index": 0,
                "block_index": 0,
                "char_offset": 0,
                "completed": True,
            },
        )
        assert fin.status_code == 200 and fin.json()["completed"] is True
        restarted = owner.put(
            f"/api/v1/books/{bid}/reading-progress",
            headers=HEADERS,
            json={
                "session_id": "reading-restart-01",
                "device_id": "d1",
                "base_version": 1,
                "sequence": 1,
                "spine_index": 0,
                "block_index": 0,
                "char_offset": 0,
                "intent": "restart",
            },
        )
        assert restarted.status_code == 200 and restarted.json()["completed"] is False


def test_book_library_update_owner_path_privacy_and_watch_discovery(
    settings, authenticated_client, tmp_path
):
    watched_dir = tmp_path / "watched-books"
    paused_dir = tmp_path / "paused-books"
    watched_dir.mkdir()
    paused_dir.mkdir()
    paused_alias = tmp_path / "paused-books-alias"
    paused_alias.symlink_to(paused_dir, target_is_directory=True)
    with authenticated_client(settings) as owner:
        created = create_library(
            owner,
            "Governance",
            source_roots=[str(watched_dir)],
            default_access="restricted",
        )
        assert [src["root"] for src in created["sources"]] == [str(watched_dir)]
        assert created["sources"][0]["watch_enabled"] == 1

        # Owner update can attach a paused source directory, rename, and flip default_access.
        updated = owner.put(
            f"/api/v1/book-libraries/{created['id']}",
            headers=HEADERS,
            json={
                "name": "Governance v2",
                "source_roots": [str(watched_dir), str(paused_alias)],
                "paused_source_roots": [str(paused_dir)],
                "managed_root": created["managed_root"],
                "default_access": "all",
                "auto_pair": False,
                "version": created["version"],
            },
        )
        assert updated.status_code == 200, updated.text
        updated_body = updated.json()
        assert updated_body["name"] == "Governance v2"
        assert updated_body["default_access"] == "all"
        assert updated_body["auto_pair"] is False
        assert updated_body["version"] == 2
        assert {src["root"]: src["watch_enabled"] for src in updated_body["sources"]} == {
            str(watched_dir): 1,
            str(paused_dir): 0,
        }

        # Version conflict and direct storage_mode swap require migration.
        stale = owner.put(
            f"/api/v1/book-libraries/{created['id']}",
            headers=HEADERS,
            json={"name": "Stale", "version": 1},
        )
        assert stale.status_code == 409 and stale.json()["detail"] == "library_version_conflict"
        swap = owner.put(
            f"/api/v1/book-libraries/{created['id']}",
            headers=HEADERS,
            json={"name": "Governance v2", "storage_mode": "hardlink", "version": 2},
        )
        assert swap.status_code == 409 and swap.json()["detail"] == "library_migration_required"

        # Non-owner gets metadata only, never managed_root or physical source paths.
        reader, _ = listener(owner, [])
        owner_listing = next(
            item
            for item in owner.get("/api/v1/book-libraries").json()["items"]
            if item["id"] == created["id"]
        )
        assert owner_listing["managed_root"] == created["managed_root"]
        assert len(owner_listing["sources"]) == 2
        reader_listing = next(
            item
            for item in reader.get("/api/v1/book-libraries").json()["items"]
            if item["id"] == created["id"]
        )
        assert reader_listing["default_access"] == "all"
        assert "managed_root" not in reader_listing
        assert "sources" not in reader_listing

        # Daemon discover_sources() skips empty unchanged folders, imports watched files, ignores paused ones.
        manager = owner.app.state.management
        manager.stop()
        manager.discover_sources()
        assert owner.get(f"/api/v1/book-libraries/{created['id']}/scans").json()["items"] == []

        (watched_dir / "WatchedBook.txt").write_text("第一章\n自动监听入库")
        (paused_dir / "PausedBook.txt").write_text("第一章\n暂停监听目录")
        manager.discover_sources()

        books = owner.get("/api/v1/books", params={"library_id": created["id"]}).json()["items"]
        assert [b["title"] for b in books] == ["WatchedBook"]
        scans_after_first = owner.get(f"/api/v1/book-libraries/{created['id']}/scans").json()[
            "items"
        ]
        assert len(scans_after_first) == 1

        # Calling discover_sources() again with no disk changes must not enqueue duplicate scan jobs.
        manager.discover_sources()
        scans_after_idle = owner.get(f"/api/v1/book-libraries/{created['id']}/scans").json()[
            "items"
        ]
        assert len(scans_after_idle) == 1


def test_unlibrary_upload_restricted_for_non_owner_and_authorized_reuse(
    settings, authenticated_client, tmp_path
):
    source = tmp_path / "hardlink-only"
    source.mkdir()
    with authenticated_client(settings) as owner:
        create_library(owner, "Studio", source_roots=[str(source)], storage_mode="hardlink")
        librarian, lib_user_id = listener(owner, [], profile="librarian")
        denied = librarian.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            files={"file": ("NoCopyLib.txt", "第一章\n未授权建库".encode(), "text/plain")},
        )
        assert denied.status_code == 403
        assert denied.json()["detail"] == "book_upload_library_required"
        assert len(owner.get("/api/v1/book-libraries").json()["items"]) == 1

        team_copy = create_library(owner, "Team Copy", default_access="restricted")
        assert (
            owner.put(
                f"/api/v1/book-libraries/{team_copy['id']}/access/{lib_user_id}",
                headers=HEADERS,
                json={"granted": True},
            ).status_code
            == 200
        )
        ungranted_resp = owner.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "ungranted-reader",
                "password": "ungranted-test-password",
                "profile": "listener",
                "library_ids": [],
            },
        )
        assert ungranted_resp.status_code == 201
        reader = TestClient(owner.app)
        assert (
            reader.post(
                "/api/v1/auth/login",
                headers=HEADERS,
                json={"username": "ungranted-reader", "password": "ungranted-test-password"},
            ).status_code
            == 200
        )

        uploaded = librarian.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            files={"file": ("SharedTeamBook.txt", "第一章\n副本书库直传".encode(), "text/plain")},
        )
        assert uploaded.status_code == 201, uploaded.text
        book_id = uploaded.json()["id"]
        assert librarian.get(f"/api/v1/books/{book_id}").json()["library_id"] == team_copy["id"]
        assert reader.get(f"/api/v1/books/{book_id}").status_code == 404


def test_cover_save_failure_preserves_committed_ebook_and_audiobook(
    settings, authenticated_client, monkeypatch, tmp_path
):
    import shutil
    from io import BytesIO
    from zipfile import ZipFile

    from mutagen.id3 import APIC, ID3
    from mutagen.mp3 import MP3
    from PIL import Image

    from wildstring.books.service import Books

    img_buf = BytesIO()
    Image.new("RGB", (16, 16), (90, 120, 80)).save(img_buf, format="PNG")
    epub_buf = BytesIO()
    with ZipFile(epub_buf, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr(
            "META-INF/container.xml",
            '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>',
        )
        archive.writestr(
            "book.opf",
            "<package><metadata><title>Cover Fail EPUB</title></metadata>"
            '<manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>'
            '<item id="cov" href="cover.png" media-type="image/png" properties="cover-image"/></manifest>'
            '<spine><itemref idref="c1"/></spine></package>',
        )
        archive.writestr("c1.xhtml", "<html><body><p>Body keeps living.</p></body></html>")
        archive.writestr("cover.png", img_buf.getvalue())

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    audio_dir = tmp_path / "audio-cover-fail"
    audio_dir.mkdir()
    shutil.copyfile(fixture, audio_dir / "track.mp3")
    mp3 = MP3(audio_dir / "track.mp3", ID3=ID3)
    if mp3.tags is None:
        mp3.add_tags()
    mp3.tags.add(APIC(encoding=3, mime="image/png", type=3, desc="Cover", data=img_buf.getvalue()))
    mp3.save()

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "CoverFail")
        cover_attempts = 0

        def broken_cover(self, managed_root, book_id, jpeg):
            nonlocal cover_attempts
            cover_attempts += 1
            raise OSError("disk full")

        monkeypatch.setattr(Books, "_save_cover", broken_cover)

        up = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("coverfail.epub", epub_buf.getvalue(), "application/epub+zip")},
        )
        assert up.status_code == 201, up.text
        ebook_id = up.json()["id"]
        assert cover_attempts >= 1
        assert owner.get(f"/api/v1/books/{ebook_id}").json()["has_cover"] is False
        assert owner.get(f"/api/v1/books/{ebook_id}/ebook/download").status_code == 200
        with Database(settings.data_dir).connect() as db:
            ebook_row = db.execute(
                "SELECT managed_path FROM book_ebooks WHERE book_id=?", (ebook_id,)
            ).fetchone()
            assert (Path(lib["managed_root"]) / ebook_row["managed_path"]).is_file()

        with Database(settings.data_dir).connect() as db:
            lib_row = db.execute("SELECT * FROM book_libraries WHERE id=?", (lib["id"],)).fetchone()
        audio_id = Books(Database(settings.data_dir), settings).audiobook(
            lib_row, audio_dir, [Path("track.mp3")], "Cover Fail Audio", extract_cover=True
        )
        assert cover_attempts >= 2
        assert owner.get(f"/api/v1/books/{audio_id}").json()["has_cover"] is False
        assert owner.get(f"/api/v1/books/{audio_id}/audiobook/files/0/stream").status_code == 200
        with Database(settings.data_dir).connect() as db:
            audio_row = db.execute(
                "SELECT managed_path FROM book_audiobook_files WHERE book_id=?", (audio_id,)
            ).fetchone()
            assert (Path(lib["managed_root"]) / audio_row["managed_path"]).is_file()


def test_audiobook_prepend_track_remaps_progress_bookmarks_and_manual_scan_lock(
    settings, authenticated_client, tmp_path
):
    import shutil
    import time
    from threading import Event, Thread

    import pytest
    from fastapi import HTTPException
    from filelock import FileLock
    from mutagen.id3 import ID3, TIT2
    from mutagen.mp3 import MP3

    from wildstring.books.service import Books

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "prepend-audio"
    series = source / "Serial Story"
    series.mkdir(parents=True)

    def write_tagged_mp3(target: Path, title: str) -> None:
        shutil.copyfile(fixture, target)
        audio = MP3(target, ID3=ID3)
        if audio.tags is None:
            audio.add_tags()
        audio.tags.delall("TIT2")
        audio.tags.add(TIT2(encoding=3, text=title))
        audio.save()

    write_tagged_mp3(series / "02.mp3", "Part Two")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "PrependAudio", source_roots=[str(source)])
        assert (
            owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS).status_code
            == 200
        )
        book_id = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"][0][
            "id"
        ]

        assert (
            owner.patch(
                f"/api/v1/books/{book_id}/audiobook/chapters/0",
                headers=HEADERS,
                json={"title": "Chapter Two Edited"},
            ).status_code
            == 200
        )
        assert (
            owner.put(
                f"/api/v1/books/{book_id}/listening-progress",
                headers=HEADERS,
                json={
                    "session_id": "prepend-audio-session",
                    "device_id": "d1",
                    "base_version": 0,
                    "sequence": 1,
                    "chapter_index": 0,
                    "chapter_position_ms": 400,
                    "playback_rate": 1.25,
                },
            ).status_code
            == 200
        )
        mark = owner.post(
            f"/api/v1/books/{book_id}/bookmarks",
            headers=HEADERS,
            json={"kind": "audio", "chapter_index": 0, "position_ms": 300, "excerpt": "Two"},
        )
        assert mark.status_code == 201

        write_tagged_mp3(series / "01.mp3", "Part One")
        rescan = owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS)
        assert rescan.status_code == 200 and rescan.json()["updated_books"] == 1

        chapters = owner.get(f"/api/v1/books/{book_id}/audiobook").json()["chapters"]
        assert [c["title"] for c in chapters] == ["Part One", "Chapter Two Edited"]

        progress = owner.get(f"/api/v1/books/{book_id}/listening-progress").json()
        assert progress["version"] == 1
        assert progress["chapter_index"] == 1
        assert progress["chapter_position_ms"] == 400
        assert progress["book_position_ms"] == chapters[1]["start_book_ms"] + 400
        visits = owner.get(f"/api/v1/books/{book_id}/chapter-progress").json()["listening"]
        assert set(visits) == {"1"} and visits["1"]["position_ms"] == 400

        marks = owner.get(f"/api/v1/books/{book_id}/bookmarks").json()["items"]
        assert len(marks) == 1
        assert marks[0]["chapter_index"] == 1
        assert marks[0]["position_ms"] == 300

        # Background watched_only scan fails fast with 409; manual scan waits briefly for lock.
        with Database(settings.data_dir).connect() as db:
            lib_row = db.execute("SELECT * FROM book_libraries WHERE id=?", (lib["id"],)).fetchone()
        books_svc = Books(Database(settings.data_dir), settings)
        with FileLock(settings.data_dir / "library-scan.lock", timeout=0):
            with pytest.raises(HTTPException) as exc:
                books_svc.scan(lib_row, watched_only=True)
            assert exc.value.status_code == 409 and exc.value.detail == "scan_busy"

        acquired = Event()

        def hold_lock() -> None:
            with FileLock(settings.data_dir / "library-scan.lock", timeout=0):
                acquired.set()
                time.sleep(0.25)

        worker = Thread(target=hold_lock)
        worker.start()
        assert acquired.wait(timeout=2)
        manual_scan = owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS)
        worker.join(timeout=2)
        assert manual_scan.status_code == 200


def test_books_catalog_server_search_filters_and_pagination(
    settings, authenticated_client, tmp_path
):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    audio_dir = tmp_path / "catalog-audio"
    audio_dir.mkdir()
    shutil.copyfile(fixture, audio_dir / "Voice_Episode.mp3")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "ServerSearch", source_roots=[str(audio_dir)])
        assert (
            owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS).status_code
            == 200
        )
        alpha = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("alpha.txt", "第一章\n正文".encode(), "text/plain")},
        ).json()["id"]
        beta = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("beta.txt", "第一章\n正文".encode(), "text/plain")},
        ).json()["id"]
        bracket = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("bracket.txt", "第一章\n正文".encode(), "text/plain")},
        ).json()["id"]

        assert (
            owner.patch(
                f"/api/v1/books/{alpha}/metadata",
                headers=HEADERS,
                json={
                    "title": "Alpha 50% Story",
                    "subtitle": "Sub_Title",
                    "authors": ["Alice Smith"],
                },
            ).status_code
            == 200
        )
        assert (
            owner.patch(
                f"/api/v1/books/{beta}/metadata",
                headers=HEADERS,
                json={"title": "Beta_Guide", "authors": ["陈默"]},
            ).status_code
            == 200
        )
        assert (
            owner.patch(
                f"/api/v1/books/{bracket}/metadata",
                headers=HEADERS,
                json={"title": "[Bracket] Notes", "authors": []},
            ).status_code
            == 200
        )

        assert (
            owner.put(
                f"/api/v1/books/{alpha}/reading-progress",
                headers=HEADERS,
                json={
                    "session_id": "search-alpha-session",
                    "device_id": "d1",
                    "base_version": 0,
                    "sequence": 1,
                    "spine_index": 0,
                    "block_index": 0,
                    "char_offset": 1,
                },
            ).status_code
            == 200
        )
        assert (
            owner.put(
                f"/api/v1/books/{beta}/reading-progress",
                headers=HEADERS,
                json={
                    "session_id": "search-beta-session1",
                    "device_id": "d1",
                    "base_version": 0,
                    "sequence": 1,
                    "spine_index": 0,
                    "block_index": 1,
                    "char_offset": 0,
                    "completed": True,
                },
            ).status_code
            == 200
        )

        assert [
            b["id"]
            for b in owner.get(
                "/api/v1/books", params={"library_id": lib["id"], "q": "50%"}
            ).json()["items"]
        ] == [alpha]
        assert [
            b["id"]
            for b in owner.get(
                "/api/v1/books", params={"library_id": lib["id"], "q": "sub_title"}
            ).json()["items"]
        ] == [alpha]
        assert [
            b["id"]
            for b in owner.get(
                "/api/v1/books", params={"library_id": lib["id"], "q": "陈默"}
            ).json()["items"]
        ] == [beta]
        assert [
            b["id"]
            for b in owner.get("/api/v1/books", params={"library_id": lib["id"], "q": "["}).json()[
                "items"
            ]
        ] == [bracket]
        assert (
            len(
                owner.get(
                    "/api/v1/books", params={"library_id": lib["id"], "format": "ebook"}
                ).json()["items"]
            )
            == 3
        )
        audio_items = owner.get(
            "/api/v1/books", params={"library_id": lib["id"], "format": "audio"}
        ).json()["items"]
        assert len(audio_items) == 1 and audio_items[0]["has_audiobook"] is True
        assert [
            b["id"]
            for b in owner.get(
                "/api/v1/books", params={"library_id": lib["id"], "progress_status": "in_progress"}
            ).json()["items"]
        ] == [alpha]
        assert [
            b["id"]
            for b in owner.get(
                "/api/v1/books", params={"library_id": lib["id"], "progress_status": "finished"}
            ).json()["items"]
        ] == [beta]
        assert (
            len(
                owner.get(
                    "/api/v1/books", params={"library_id": lib["id"], "progress_status": "unread"}
                ).json()["items"]
            )
            == 2
        )

        page1 = owner.get(
            "/api/v1/books", params={"library_id": lib["id"], "limit": 2, "offset": 0}
        ).json()
        page2 = owner.get(
            "/api/v1/books", params={"library_id": lib["id"], "limit": 2, "offset": 2}
        ).json()
        assert len(page1["items"]) == 2 and page1["total"] == 4 and page1["has_more"] is True
        assert len(page2["items"]) == 2 and page2["total"] == 4 and page2["has_more"] is False
        assert {item["id"] for item in page1["items"]}.isdisjoint(
            {item["id"] for item in page2["items"]}
        )


def test_scan_groups_discs_and_extracts_series_roles_and_descriptions(
    settings, authenticated_client, tmp_path
):
    import shutil

    from mutagen.id3 import TALB, TIT2, TPE1, TPE2, TRCK, TXXX
    from mutagen.mp3 import MP3

    from wildstring.books.service import _audio_text

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    root = tmp_path / "series-source"
    series = root / "长篇故事"

    def audio(name, track, *, explicit=False):
        path = series / name
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(fixture, path)
        media = MP3(path)
        if media.tags is None:
            media.add_tags()
        media.tags.add(TRCK(encoding=3, text=[str(track)]))
        media.tags.add(TPE1(encoding=3, text=["只写艺人"]))
        media.tags.add(TPE2(encoding=3, text=["只写专辑艺人"]))
        if explicit:
            media.tags.add(TXXX(encoding=3, desc="AUTHOR", text=["林雨"]))
            media.tags.add(TXXX(encoding=3, desc="NARRATOR", text=["许舟"]))
            media.tags.add(TIT2(encoding=3, text=["有效章节"]))
        else:
            media.tags.add(TIT2(encoding=3, text=["\ufffd\ufffd"]))
        media.tags.add(TALB(encoding=3, text=["\ufffd\ufffd"]))
        media.save()

    audio("第一卷/DISC/第2回.mp3", 1)
    audio("第一卷/DISC/第3回.mp3", 3)
    audio("第一卷/DISC/第25回.mp3", 1)
    audio("第二卷/CD1/02.mp3", 1, explicit=True)
    audio("第二卷/CD2/01.mp3", 1)
    audio("第二卷/CD2/00.mp3", 2)
    (series / "第一卷/desc.txt").write_bytes("第一卷的简介。".encode("gb18030"))
    (series / "第二卷/desc.txt").write_text("第二卷的简介。")
    (series / "第一卷/reader.txt").write_bytes("許時".encode("utf-16"))
    (series / "desc.txt").write_bytes("繁體中文簡介。這是一本書的內容簡介。".encode("big5"))
    (series / "长篇故事.txt").write_text("第一季\n第一卷\n第一章\n正文")
    (root / "Readme.txt").write_text("目录说明")
    assert _audio_text("中文书名".encode("gb18030").decode("latin-1")) == "中文书名"
    assert _audio_text("中文书名".encode().decode("latin-1")) == "中文书名"
    assert _audio_text("Émile Zola") == "Émile Zola"
    assert _audio_text("物語") == "物語"

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "Series", source_roots=[str(root)])
        base = f"/api/v1/book-libraries/{lib['id']}"
        scan = owner.post(base + "/scan", headers=HEADERS)
        assert scan.json()["added_books"] == 3, scan.text
        params = {"series_name": "长篇故事"}
        listing = owner.get("/api/v1/books", params=params).json()["items"]
        assert [book["series_index"] for book in listing] == [None, 1, 2]
        full, first, second = listing
        assert full["ebook_summary"]["chapter_count"] == 3
        assert full["description"] == "繁體中文簡介。這是一本書的內容簡介。"
        assert first["title"] == "第一卷"
        assert first["authors"] == [] and first["narrators"] == ["許時"]
        assert second["authors"] == ["林雨"] and second["narrators"] == ["许舟"]
        assert first["description"] == "第一卷的简介。"
        assert second["description"] == "第二卷的简介。"
        assert first["audiobook_summary"]["codec_summary"] == "mp3"
        assert first["audiobook_summary"]["chapter_count"] == 3
        chapters = owner.get(f"/api/v1/books/{first['id']}/audiobook").json()["chapters"]
        assert [chapter["title"] for chapter in chapters] == ["第2回", "第3回", "第25回"]
        chapters = owner.get(f"/api/v1/books/{second['id']}/audiobook").json()["chapters"]
        assert [chapter["title"] for chapter in chapters] == ["有效章节", "01", "00"]
        for query in ("许舟", "林雨"):
            results = owner.get("/api/v1/books", params={"q": query}).json()["items"]
            assert [book["id"] for book in results] == [second["id"]]
        prefix = f"/api/v1/books/{second['id']}"
        assert (
            owner.patch(
                prefix + "/metadata",
                headers=HEADERS,
                json={"series_name": "手工系列", "series_index": 7, "narrators": ["手改演播"]},
            ).status_code
            == 200
        )
        assert (
            owner.post(base + "/scan?repair=true", headers=HEADERS).json()["status"] == "completed"
        )
        detail = owner.get(prefix).json()
        assert (detail["series_name"], detail["series_index"], detail["narrators"]) == (
            "手工系列",
            7,
            ["手改演播"],
        )


def test_scan_and_watch_share_txt_admission(settings, authenticated_client, tmp_path):
    import shutil

    from wildstring.books.service import Books

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    root = tmp_path / "mixed-books"
    series = root / "Series"
    audio = series / "Story"
    disc = audio / "DISC"
    disc.mkdir(parents=True)
    shutil.copyfile(fixture, disc / "01.mp3")
    leaf = root / "Short stories"
    (leaf / ".hidden").mkdir(parents=True)
    (leaf / "linked").symlink_to(disc, target_is_directory=True)
    (leaf / "Short.txt").write_text("A short story.")

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        lib = create_library(owner, "Mixed books", source_roots=[str(root)])
        service = Books(Database(settings.data_dir), settings)
        with service.database.connect() as db:
            library = db.execute("SELECT * FROM book_libraries WHERE id=?", (lib["id"],)).fetchone()
        base = f"/api/v1/book-libraries/{lib['id']}/scan"
        first = owner.post(base, headers=HEADERS)
        assert first.json()["added_books"] == 2, first.text

        (audio / "内容简介.txt").write_text(
            "[img]https://example.invalid/dead.jpg[/img]\n请于试听后24小时内删除"
        )
        (audio / "下载说明.txt").write_text("请查看下载说明。")
        (audio / "description.txt").write_text("Release group information.")
        (disc / "Notes.txt").write_text("Disc notes.")
        (series / "Readme.txt").write_bytes(b"x" * (16 * 1024 - 1))
        (leaf / "Visible child").mkdir()
        assert service.watch_probe(library)[0] is True  # New skipped TXT files need a scan as well.
        repair = owner.post(base, params={"repair": "true"}, headers=HEADERS)
        assert repair.json()["status"] == "completed", repair.text
        assert repair.json()["added_books"] == 0
        assert repair.json()["updated_books"] == 2
        books = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
        assert {item["title"] for item in books} == {"Story", "Short"}
        assert all(item["description"] is None for item in books)
        assert service.watch_probe(library)[0] is False

        (audio / "Story.txt").write_text("  Chapter 1\nStory body.")
        assert service.watch_probe(library)[0] is True
        paired = owner.post(base, headers=HEADERS)
        assert paired.json()["paired_books"] == 1, paired.text
        assert service.watch_probe(library)[0] is False

        (series / "Omnibus.txt").write_bytes(b"x" * (16 * 1024))
        assert service.watch_probe(library)[0] is True
        omnibus = owner.post(base, headers=HEADERS)
        assert omnibus.json()["added_books"] == 1, omnibus.text
        assert service.watch_probe(library)[0] is False
        books = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
        assert {item["title"] for item in books if item["has_ebook"]} == {
            "Story",
            "Short",
            "Omnibus",
        }

        (leaf / "Another.txt").write_text("Another short story.")
        assert service.watch_probe(library)[0] is True
        assert owner.post(base, headers=HEADERS).json()["added_books"] == 0
        pending, snapshot = service.watch_probe(library)
        assert pending is False
        (leaf / "Visible child").rmdir()
        pending, leaf_snapshot = service.watch_probe(library)
        assert pending is True and leaf_snapshot != snapshot
        assert owner.post(base, headers=HEADERS).json()["added_books"] == 1
        assert service.watch_probe(library)[0] is False


def test_audiobook_repeated_tag_titles_use_filenames_and_repair_legacy_chapters(
    settings, authenticated_client, tmp_path
):
    import shutil

    from mutagen.id3 import CHAP, TIT2
    from mutagen.mp3 import MP3

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    root = tmp_path / "audiobooks"
    folder = root / "天坑宝藏"
    folder.mkdir(parents=True)
    for name, title in (
        ("第0回", "花絮"),
        ("第1回", "天坑宝藏"),
        ("第2回", " 天坑宝藏 "),
        ("第3回", "天坑宝藏"),
        ("第4回", "天坑宝藏"),
    ):
        path = folder / f"{name}.mp3"
        shutil.copyfile(fixture, path)
        media = MP3(path)
        media.tags.add(TIT2(encoding=3, text=[title]))
        if name == "第4回":
            media.tags.add(
                CHAP(
                    element_id="embedded",
                    start_time=0,
                    end_time=100,
                    sub_frames=[TIT2(encoding=3, text=["内嵌章名"])],
                )
            )
        media.save()

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "Repeated titles", source_roots=[str(root)])
        base = f"/api/v1/book-libraries/{lib['id']}/scan"
        assert owner.post(base, headers=HEADERS).json()["added_books"] == 1
        book = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"][0]
        path = f"/api/v1/books/{book['id']}"

        def chapter_titles():
            return [
                chapter["title"] for chapter in owner.get(path + "/audiobook").json()["chapters"]
            ]

        assert chapter_titles() == ["花絮", "第1回", "第2回", "第3回", "内嵌章名"]
        edited = owner.patch(
            path + "/audiobook/chapters/3",
            headers=HEADERS,
            json={"title": "手工校对", "section_title": "卷一", "hidden": True},
        )
        assert edited.status_code == 200
        for endpoint, params, chapter_index in (
            (base, {"repair": "true"}, 1),
            (path + "/rescan", {}, 2),
        ):
            with Database(settings.data_dir).connect(write=True) as db:
                db.execute(
                    "UPDATE book_audiobook_chapters SET title=? WHERE book_id=? AND chapter_index=?",
                    ("天坑宝藏", book["id"], chapter_index),
                )
            assert chapter_titles()[chapter_index] == "天坑宝藏"
            result = owner.post(endpoint, params=params, headers=HEADERS)
            assert result.status_code == 200, result.text
            assert chapter_titles() == ["花絮", "第1回", "第2回", "手工校对", "内嵌章名"]
            chapter = owner.get(path + "/audiobook").json()["chapters"][3]
            assert (chapter["section_title"], chapter["hidden"]) == ("卷一", True)


def test_scan_folder_covers_match_names_and_accept_high_resolution_jpeg(
    settings, authenticated_client, tmp_path
):
    from io import BytesIO

    from PIL import Image

    root = tmp_path / "cover-books"
    named = root / "Named folder"
    titled = root / "Other folder"
    large = root / "Large folder"
    unmatched = root / "Unmatched folder"
    for folder, title in (
        (named, "Named Book"),
        (titled, "围城"),
        (large, "Large Book"),
        (unmatched, "Unmatched Book"),
    ):
        folder.mkdir(parents=True)
        (folder / f"{title}.txt").write_text("Short text.")
        Image.new("RGB", (20, 20), "red").save(folder / "Back.jpg")
        Image.new("RGB", (20, 20), "red").save(folder / "Inlay.jpg")
    Image.new("RGB", (20, 20), "green").save(named / "Cover.JPG")
    Image.new("RGB", (20, 20), "blue").save(named / "NAMED FOLDER.jpg")
    Image.new("RGB", (20, 20), "blue").save(titled / "围城.jpg")
    Image.new("RGB", (20, 20), "red").save(titled / "._Cover.jpg")
    (titled / "Folder.jpg").symlink_to(titled / "Back.jpg")
    exif = Image.Exif()
    exif[274] = 6
    with Image.new("L", (6464, 9758), 180) as source:
        source.save(large / "Front.jpg", exif=exif)

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "Local covers", source_roots=[str(root)])
        scan = owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS)
        assert scan.json()["status"] == "completed", scan.text
        books = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
        covers = {item["title"]: f"/api/v1/books/{item['id']}/cover" for item in books}
        for title, color, minimum in (("Named Book", 1, 120), ("围城", 2, 250)):
            response = owner.get(covers[title])
            assert response.status_code == 200, response.text
            with Image.open(BytesIO(response.content)) as cover:
                pixel = cover.getpixel((0, 0))
                assert pixel[color] >= minimum and sum(pixel) - pixel[color] <= 5
        assert owner.get(covers["Unmatched Book"]).status_code == 404

        named_book_id = next(item["id"] for item in books if item["title"] == "Named Book")
        (named / "Cover.JPG").unlink()
        assert (
            owner.post(f"/api/v1/books/{named_book_id}/rescan", headers=HEADERS).status_code == 200
        )
        with Image.open(BytesIO(owner.get(covers["Named Book"]).content)) as cover:
            assert cover.getpixel((0, 0))[2] >= 250

        response = owner.get(covers["Large Book"])
        assert response.status_code == 200, response.text
        with Image.open(BytesIO(response.content)) as cover:
            assert cover.format == "JPEG"
            assert cover.width == 1600 and abs(cover.height - 1060) <= 1
            assert cover.getexif().get(274, 1) == 1
        jpeg = (large / "Front.jpg").read_bytes()
        rejected_pixels = owner.post(
            covers["Large Book"], headers=HEADERS, files={"file": ("large.jpg", jpeg, "image/jpeg")}
        )
        assert rejected_pixels.status_code == 422
        assert rejected_pixels.json()["detail"] == "book_image_invalid"
        rejected_bytes = owner.post(
            covers["Large Book"],
            headers=HEADERS,
            files={"file": ("large.jpg", jpeg.ljust(8 * 1024 * 1024 + 1, b"\0"), "image/jpeg")},
        )
        assert rejected_bytes.status_code == 413
        assert rejected_bytes.json()["detail"] == "cover_too_large"


def test_repair_legacy_discs_and_txt_remaps_personal_anchors(
    settings, authenticated_client, tmp_path, monkeypatch
):
    import shutil

    from mutagen.id3 import TIT2
    from mutagen.mp3 import MP3

    from wildstring.books import ebooks, service

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    root = tmp_path / "legacy-books"
    volume = root / "案卷" / "第一卷"
    legacy_a = volume / "CD1"
    legacy_b = volume / "CD2"
    for folder, title in ((legacy_a, "旧盘一"), (legacy_b, "旧盘二")):
        folder.mkdir(parents=True)
        path = folder / "01.mp3"
        shutil.copyfile(fixture, path)
        media = MP3(path)
        if media.tags is None:
            media.add_tags()
        media.tags.add(TIT2(encoding=3, text=[title]))
        media.save()
    (root / "案卷" / "案卷.txt").write_text(
        "卷首\n第一季\n第一卷\n第一章\n第五个故事，重新回到西沙。\n"
        + "长" * 12001
        + "\n第二章\n锚点原文。"
    )

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "Legacy", source_roots=[str(root)])
        base = f"/api/v1/book-libraries/{lib['id']}"
        with monkeypatch.context() as legacy:
            import re

            legacy.setattr(service, "DISC_DIRECTORY", re.compile(r"(?!x)x"))
            legacy.setattr(service, "EBOOK_CACHE_REVISION", 1)
            legacy.setattr(
                ebooks, "txt_heading_level", lambda line: 3 if line in {"第一章", "第二章"} else 0
            )
            assert owner.post(base + "/scan", headers=HEADERS).json()["added_books"] == 3

        listing = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
        book = next(item for item in listing if item["has_ebook"])
        txt = f"/api/v1/books/{book['id']}"
        audio = next(item for item in listing if item["title"] == "旧盘二")
        sound = f"/api/v1/books/{audio['id']}"
        old = owner.get(txt + "/ebook/manifest").json()
        old_spine = old["chapters"][-1]["spine_index"]
        session = {
            "session_id": "legacy-repair-session",
            "device_id": "reader",
            "base_version": 0,
            "sequence": 1,
        }
        assert (
            owner.put(
                txt + "/reading-progress",
                headers=HEADERS,
                json=session | {"spine_index": old_spine, "block_index": 1, "char_offset": 2},
            ).status_code
            == 200
        )
        assert (
            owner.post(
                txt + "/bookmarks",
                headers=HEADERS,
                json={
                    "kind": "ebook",
                    "spine_index": old_spine,
                    "block_index": 1,
                    "char_offset": 2,
                },
            ).status_code
            == 201
        )
        assert (
            owner.post(
                txt + "/annotations",
                headers=HEADERS,
                json={
                    "spine_index": old_spine,
                    "start_block_index": 1,
                    "start_char_offset": 0,
                    "end_block_index": 1,
                    "end_char_offset": 2,
                    "selected_text": "锚点",
                    "color": "sage",
                },
            ).status_code
            == 201
        )
        assert (
            owner.put(
                sound + "/listening-progress",
                headers=HEADERS,
                json=session | {"chapter_index": 0, "chapter_position_ms": 200},
            ).status_code
            == 200
        )
        assert (
            owner.post(
                sound + "/bookmarks",
                headers=HEADERS,
                json={"kind": "audio", "chapter_index": 0, "position_ms": 100},
            ).status_code
            == 201
        )
        assert (
            owner.patch(
                sound + "/audiobook/chapters/0",
                headers=HEADERS,
                json={"title": "手工校对"},
            ).status_code
            == 200
        )

        for _ in range(2):
            repair = owner.post(base + "/repair", headers=HEADERS)
            assert repair.json()["status"] == "completed", repair.text
            listing = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
            assert len(listing) == 2
            sound = "/api/v1/books/" + next(item["id"] for item in listing if item["has_audiobook"])
            assert [
                chapter["title"] for chapter in owner.get(sound + "/audiobook").json()["chapters"]
            ] == ["旧盘一", "手工校对"]
            progress = owner.get(sound + "/listening-progress").json()
            assert (progress["chapter_index"], progress["chapter_position_ms"]) == (1, 200)
            assert progress["version"] == 2
            mark = owner.get(sound + "/bookmarks").json()["items"][0]
            assert (mark["chapter_index"], mark["position_ms"]) == (1, 100)

            manifest = owner.get(txt + "/ebook/manifest").json()
            assert old["content_revision"] != manifest["content_revision"]
            chapters = manifest["chapters"]
            assert [chapter["level"] for chapter in chapters] == [0, 1, 2, 3, 0, 0, 3]
            assert [chapter["title"] for chapter in chapters if chapter["level"]] == [
                "第一季",
                "第一卷",
                "第一章",
                "第二章",
            ]
            progress = owner.get(txt + "/reading-progress").json()
            assert (progress["spine_index"], progress["block_index"], progress["char_offset"]) == (
                6,
                1,
                2,
            )
            bookmark = owner.get(txt + "/bookmarks").json()["items"][0]
            assert (bookmark["spine_index"], bookmark["block_index"], bookmark["char_offset"]) == (
                6,
                1,
                2,
            )
            annotation = owner.get(txt + "/annotations").json()["items"][0]
            assert (
                annotation["spine_index"],
                annotation["selected_text"],
                annotation["end_char_offset"],
            ) == (6, "锚点", 2)
            raw = owner.get(txt + "/ebook/chapters/6").json()["blocks"][1]["text"]
            assert raw[annotation["start_char_offset"] : annotation["end_char_offset"]] == "锚点"
        stale = owner.put(
            txt + "/reading-progress",
            headers=HEADERS,
            json=session
            | {"sequence": 2, "spine_index": old_spine, "block_index": 1, "char_offset": 2},
        )
        assert stale.status_code == 409


def test_book_scan_reports_progress_and_diagnoses_cover_write_conflict(
    settings, authenticated_client, tmp_path, monkeypatch, caplog
):
    import io
    import logging
    from contextlib import contextmanager
    from threading import Event, Thread

    from PIL import Image

    from wildstring.books.service import Books

    source = tmp_path / "progress-source"
    for name in ("a", "b"):
        folder = source / name
        folder.mkdir(parents=True)
        (folder / f"{name}.txt").write_text("第一章\n正文")
    (source / "b" / "broken.epub").write_bytes(b"broken")
    entered = Event()
    resume = Event()
    original_metadata = Books.directory_metadata
    original_write = Books.write

    def pause_second(self, library, book_id, root, folder, defaults=None):
        if folder.name == "b":
            entered.set()
            assert resume.wait(10)
        return original_metadata(self, library, book_id, root, folder, defaults)

    @contextmanager
    def write(self, library_id, **kwargs):
        if kwargs.get("operation") == "cover_upload":
            kwargs["timeout"] = 0.01
        with original_write(self, library_id, **kwargs):
            yield

    monkeypatch.setattr(Books, "directory_metadata", pause_second)
    monkeypatch.setattr(Books, "write", write)
    caplog.set_level(logging.WARNING, logger="wildstring.events")
    cover = io.BytesIO()
    Image.new("RGB", (8, 8)).save(cover, "PNG")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "Scan progress", source_roots=[str(source)])
        base = f"/api/v1/book-libraries/{lib['id']}"
        results = []
        scan = Thread(target=lambda: results.append(owner.post(base + "/scan", headers=HEADERS)))
        scan.start()
        try:
            assert entered.wait(10)
            latest = owner.get(base + "/scans").json()["items"][0]
            assert latest["status"] == "running"
            assert (latest["scanned_files"], latest["added_books"]) == (1, 1)
            book = owner.get("/api/v1/books", params={"q": "a"}).json()["items"][0]
            blocked = owner.post(
                f"/api/v1/books/{book['id']}/cover",
                headers=HEADERS,
                files={"file": ("cover.png", cover.getvalue(), "image/png")},
            )
            assert (blocked.status_code, blocked.json()["detail"]) == (409, "scan_busy")
            trace_id = blocked.headers["X-Wildstring-Trace-Id"]
            assert any(
                event.get("trace_id") == trace_id
                and event.get("operation") == "cover_upload"
                and event.get("batch_id") == book["id"]
                and event.get("task_id") == lib["id"]
                and event.get("code") == "scan_busy"
                for item in caplog.records
                if (event := getattr(item, "safe_event", None))
            )
        finally:
            resume.set()
            scan.join(10)
        assert results[0].json()["status"] == "completed_with_errors"
        latest = owner.get(base + "/scans").json()["items"][0]
        assert (latest["scanned_files"], latest["added_books"]) == (3, 2)

        def fail_scan(*args):
            raise RuntimeError("test scan failure")

        monkeypatch.setattr(Books, "directory_metadata", fail_scan)
        client = TestClient(owner.app, raise_server_exceptions=False, cookies=owner.cookies)
        assert client.post(base + "/scan", headers=HEADERS).status_code == 500
        assert owner.get(base + "/scans").json()["items"][0]["status"] == "failed"


def test_book_management_permissions_and_personal_progress(
    settings, authenticated_client, tmp_path
):
    import shutil

    from filelock import FileLock

    root = tmp_path / "book-management-source"
    folder = root / "Story"
    folder.mkdir(parents=True)
    audio = folder / "02.mp3"
    shutil.copyfile(
        Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3", audio
    )
    ebook = folder / "Story.txt"
    ebook.write_text("第一章\n故事正文。")
    other = root / "Other"
    other.mkdir()
    (other / "Other.txt").write_text("另一册。")

    with authenticated_client(settings) as owner:
        lib = create_library(
            owner,
            "Manage books",
            source_roots=[str(root)],
            paused_source_roots=[str(root)],
            default_access="all",
        )
        base = f"/api/v1/book-libraries/{lib['id']}"
        assert owner.post(base + "/scan", headers=HEADERS).status_code == 200
        books = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
        record = next(book for book in books if book["has_audiobook"])
        assert record["has_ebook"]
        other_book = next(book for book in books if book["id"] != record["id"])
        book_id = record["id"]
        path = f"/api/v1/books/{book_id}"
        actors = {}
        for profile in ("librarian", "editor", "listener"):
            credentials = {"username": profile, "password": "book-test-password"}
            user = owner.post(
                "/api/v1/manage/users",
                headers=HEADERS,
                json=credentials | {"profile": profile, "library_ids": []},
            )
            assert user.status_code == 201
            actor = TestClient(owner.app)
            assert (
                actor.post("/api/v1/auth/login", headers=HEADERS, json=credentials).status_code
                == 200
            )
            deleted_library = actor.delete(base, headers=HEADERS)
            assert deleted_library.status_code == 403
            assert "managed_root" not in actor.get("/api/v1/book-libraries").json()["items"][0]
            actors[profile] = actor
            if profile != "librarian":
                assert actor.post(path + "/rescan", headers=HEADERS).status_code == 403
                deleted_book = actor.delete(path, headers=HEADERS)
                assert deleted_book.status_code == 403
        assert owner.post(path + "/rescan").status_code == 403
        librarian = actors["librarian"]
        guest = actors["listener"]
        assert guest.post(path + "/progress/complete", headers=HEADERS).status_code == 204
        assert guest.get(path).json()["progress_status"] == "finished"
        assert owner.get(path).json()["progress_status"] == "unread"
        assert (
            guest.post(
                path + "/bookmarks",
                headers=HEADERS,
                json={
                    "kind": "ebook",
                    "spine_index": 0,
                    "block_index": 1,
                    "char_offset": 1,
                },
            ).status_code
            == 201
        )
        assert (
            guest.post(
                path + "/annotations",
                headers=HEADERS,
                json={
                    "spine_index": 0,
                    "start_block_index": 1,
                    "start_char_offset": 0,
                    "end_block_index": 1,
                    "end_char_offset": 2,
                    "selected_text": "故事",
                    "color": "sage",
                },
            ).status_code
            == 201
        )
        cleared_reading = guest.delete(path + "/progress?kind=reading", headers=HEADERS)
        assert cleared_reading.status_code == 204
        assert guest.get(path).json()["listening_progress"]["completed"]
        assert guest.get(path).json()["reading_progress"] is None
        cleared_all = guest.delete(path + "/progress", headers=HEADERS)
        assert cleared_all.status_code == 204
        assert guest.get(path).json()["progress_status"] == "unread"
        assert len(guest.get(path + "/bookmarks").json()["items"]) == 1
        assert len(guest.get(path + "/annotations").json()["items"]) == 1
        assert guest.get(path).json()["metadata_version"] == record["metadata_version"]

        assert (
            librarian.patch(
                path + "/metadata",
                headers=HEADERS,
                json={"title": "Edited", "metadata_version": record["metadata_version"]},
            ).status_code
            == 200
        )
        assert owner.get(path).json()["metadata_version"] == record["metadata_version"] + 1
        stale = librarian.patch(
            path + "/metadata",
            headers=HEADERS,
            json={"title": "Stale", "metadata_version": record["metadata_version"]},
        )
        assert stale.status_code == 409
        assert stale.json()["detail"] == "book_metadata_version_conflict"
        assert (
            librarian.patch(
                path + "/metadata",
                headers=HEADERS,
                json={"metadata_version": None, "title": "Null"},
            ).status_code
            == 422
        )
        assert (
            librarian.patch(
                path + "/audiobook/chapters/0", headers=HEADERS, json={"title": "Retain this title"}
            ).status_code
            == 200
        )
        session = {
            "session_id": "rescan-book-session",
            "device_id": "reader",
            "sequence": 1,
            "base_version": 0,
        }
        assert (
            guest.put(
                path + "/listening-progress",
                headers=HEADERS,
                json=session | {"chapter_index": 0, "chapter_position_ms": 123},
            ).status_code
            == 200
        )
        assert (
            guest.put(
                path + "/reading-progress",
                headers=HEADERS,
                json=session | {"spine_index": 0, "block_index": 1, "char_offset": 2},
            ).status_code
            == 200
        )
        assert owner.get(path).json()["metadata_version"] == record["metadata_version"] + 1
        shutil.copyfile(audio, folder / "01.mp3")
        (folder / "desc.txt").write_text("新简介。")
        (other / "desc.txt").write_text("别的书不受影响。")
        result = librarian.post(path + "/rescan", headers=HEADERS)
        assert result.status_code == 200, result.text
        assert librarian.get(path).json()["title"] == "Edited"
        assert librarian.get(path).json()["description"] == "新简介。"
        assert librarian.get(path).json()["metadata_version"] == record["metadata_version"] + 2
        assert not owner.get(f"/api/v1/books/{other_book['id']}").json()["description"]
        chapters = librarian.get(path + "/audiobook").json()["chapters"]
        assert len(chapters) == 2 and chapters[1]["title"] == "Retain this title"
        progress = guest.get(path + "/listening-progress").json()
        assert (progress["chapter_index"], progress["chapter_position_ms"]) == (1, 123)
        assert guest.get(path + "/reading-progress").json()["char_offset"] == 2
        assert guest.get(path + "/annotations").json()["items"][0]["selected_text"] == "故事"

        with FileLock(settings.data_dir / "library-scan.lock", timeout=0):
            blocked = owner.delete(base, headers=HEADERS)
            assert blocked.status_code == 409 and blocked.json()["detail"] == "scan_busy"
        db = Database(settings.data_dir)
        with db.connect(write=True) as sql:
            sql.execute(
                """INSERT INTO book_library_migrations(id,library_id,source_root,target_root,
                   library_version,status,created_by,created_at,updated_at) VALUES (?,?,?,?,1,'running','admin',0,0)""",
                (
                    "test-book-migration",
                    lib["id"],
                    lib["managed_root"],
                    str(tmp_path / "unused-target"),
                ),
            )
        blocked = owner.delete(base, headers=HEADERS)
        assert blocked.status_code == 409 and blocked.json()["detail"] == "library_migration_busy"
        with db.connect(write=True) as sql:
            sql.execute(
                "UPDATE book_library_migrations SET status='completed' WHERE id='test-book-migration'"
            )
        with db.connect(scoped=False) as sql:
            cache_key = sql.execute(
                "SELECT cache_key FROM book_ebooks WHERE book_id=?", (book_id,)
            ).fetchone()[0]
        managed = Path(lib["managed_root"])
        removed_book = librarian.delete(path, headers=HEADERS)
        assert removed_book.status_code == 204
        assert owner.get(path).status_code == 404
        assert not (managed / book_id).exists()
        assert not (settings.data_dir / "book_cache" / cache_key).exists()
        assert audio.is_file() and ebook.read_text() == "第一章\n故事正文。"
        removed_lib = owner.delete(base, headers=HEADERS)
        assert removed_lib.status_code == 204
        assert not managed.exists()
        assert (other / "Other.txt").read_text() == "另一册。"
        assert audio.is_file()


def test_book_series_matches_parent_prefix_volumes_and_omnibus_txt(
    settings, authenticated_client, tmp_path
):
    import shutil

    fixture_mp3 = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "series-source"
    series_dir = source / "盗墓笔记"
    vol1 = series_dir / "盗墓笔记1七星鲁王宫"
    vol2 = series_dir / "盗墓笔记2秦岭神树"
    (vol1 / "DISC").mkdir(parents=True)
    (vol2 / "DISC").mkdir(parents=True)
    (series_dir / "盗墓笔记全集.txt").write_text("第一季\n第一卷 七星鲁王\n第一章 血尸\n正文。\n")
    (vol1 / "desc.txt").write_text("七星鲁王宫简介。", encoding="gb18030")
    shutil.copyfile(fixture_mp3, vol1 / "DISC" / "七星鲁王宫01.mp3")
    shutil.copyfile(fixture_mp3, vol2 / "DISC" / "秦岭神树01.mp3")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "系列测试库", source_roots=[str(source)], auto_pair=False)
        scan = owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS)
        assert scan.status_code == 200 and scan.json()["status"] == "completed", scan.text

        items = owner.get(
            "/api/v1/books", params={"library_id": lib["id"], "series_name": "盗墓笔记"}
        ).json()["items"]
        assert [(item["title"], item["series_name"], item["series_index"]) for item in items] == [
            ("盗墓笔记全集", "盗墓笔记", None),
            ("盗墓笔记1七星鲁王宫", "盗墓笔记", 1.0),
            ("盗墓笔记2秦岭神树", "盗墓笔记", 2.0),
        ]
        assert items[1]["description"] == "七星鲁王宫简介。"

        # Deleting a book whose ebook row has NULL cache_key must not fail.
        ebook_id = items[0]["id"]
        with Database(settings.data_dir).connect(write=True) as sql:
            sql.execute("UPDATE book_ebooks SET cache_key=NULL WHERE book_id=?", (ebook_id,))
        removed_ebook = owner.delete(f"/api/v1/books/{ebook_id}", headers=HEADERS)
        assert removed_ebook.status_code == 204
        assert (series_dir / "盗墓笔记全集.txt").is_file()


def test_book_intake_migrates_schema_64_idempotently(settings):
    from wildstring.books.schema import migrate_intake

    database = Database(settings.data_dir)
    database.initialize()
    with database.connect(write=True) as db:
        db.execute("DROP TABLE book_scan_skipped_files")
        db.execute("ALTER TABLE book_libraries DROP COLUMN external_metadata_mode")
        db.execute("ALTER TABLE book_libraries DROP COLUMN ignore_patterns_json")
        db.execute("PRAGMA user_version = 64")
        db.execute(
            """INSERT INTO book_libraries(id,name,managed_root,created_at,updated_at)
               VALUES ('legacy','Legacy','/legacy-books',1,1)"""
        )
    database.initialize()
    with database.connect(write=True) as db:
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        db.execute(
            "INSERT INTO book_scan_skipped_files VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (
                "entry",
                "legacy",
                None,
                "/source",
                "/source/file.txt",
                "file.txt",
                3,
                1,
                "txt_admission",
                "pending",
                "abc",
                "abc",
                1,
            ),
        )
    with database.connect(write=True) as db:
        migrate_intake(db)
        assert db.execute(
            "SELECT external_metadata_mode,ignore_patterns_json FROM book_libraries WHERE id='legacy'"
        ).fetchone()[:] == ("sanitized", "[]")
        assert db.execute("SELECT id FROM book_scan_skipped_files").fetchone()[0] == "entry"
        assert any(
            row["name"] == "book_scan_skipped_by_library_status"
            for row in db.execute("PRAGMA index_list(book_scan_skipped_files)")
        )
        assert db.execute("PRAGMA foreign_key_check").fetchall() == []


def test_external_book_sidecars_sanitize_and_respect_library_policy(
    settings, authenticated_client, tmp_path
):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    root = tmp_path / "external-books"
    series = root / "完整系列"
    first, second, third = (series / name for name in ("第一卷", "第二卷", "第三卷"))
    for folder in (first, second):
        folder.mkdir(parents=True)
        shutil.copyfile(fixture, folder / "01.mp3")

    payload = {
        "title": "External title",
        "authors": [series.name],
        "series": [None, "", "Renamed series #1.5", "Unused #9"],
        "publishedYear": " 1999 ",
        "description": '<p>First &amp; <a href="https://example.invalid">second</a>'
        "<br>third</p><script>hidden</script><p>Last &#x2605;</p>",
    }
    (first / "metadata.json").write_text(json.dumps(payload, ensure_ascii=False))
    (second / "metadata.json").write_text(
        json.dumps({"title": "Fallback", "description": "Bilibili VXCode Swarm Transcoder 5.1"})
    )
    (second / "desc.txt").write_text("Description from desc.txt")
    (second / "metadata.opf").write_text(
        "<package><metadata><description>Lavf59.27.100</description></metadata></package>"
    )

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        library = create_library(owner, "External sidecars", source_roots=[str(root)])
        endpoint = f"/api/v1/book-libraries/{library['id']}"
        assert owner.post(f"{endpoint}/scan", headers=HEADERS).json()["added_books"] == 2
        books = {item["title"]: item for item in owner.get("/api/v1/books").json()["items"]}
        detail_url = f"/api/v1/books/{books['External title']['id']}"
        detail = owner.get(detail_url).json()
        assert (detail["series_name"], detail["series_index"], detail["published_year"]) == (
            "Renamed series",
            1.5,
            1999,
        )
        assert series.name not in detail["authors"]
        assert detail["description"] == "First & second\nthird\n\nLast ★"
        assert books["Fallback"]["description"] == "Description from desc.txt"

        assert (
            owner.patch(
                f"{detail_url}/metadata",
                headers=HEADERS,
                json={"description": "Locked", "authors": ["Manual author"]},
            ).status_code
            == 200
        )
        (first / "metadata.json").write_text(json.dumps(payload | {"description": "Lavf60.1.1"}))
        assert owner.post(f"{endpoint}/scan", headers=HEADERS).status_code == 200
        detail = owner.get(detail_url).json()
        assert (detail["description"], detail["authors"]) == ("Locked", ["Manual author"])

        updated = owner.put(
            endpoint,
            headers=HEADERS,
            json={
                "name": library["name"],
                "version": library["version"],
                "source_roots": [str(root)],
                "external_metadata_mode": "off",
            },
        )
        assert updated.json()["external_metadata_mode"] == "off"
        third.mkdir()
        shutil.copyfile(fixture, third / "01.mp3")
        (third / "metadata.json").write_text(json.dumps(payload))
        (third / "metadata.opf").write_text("<package><title>OPF title</title></package>")
        (third / "desc.txt").write_text("Local description")
        (third / "reader.txt").write_text("Local narrator")
        assert owner.post(f"{endpoint}/scan", headers=HEADERS).json()["added_books"] == 1
        (book,) = [
            row for row in owner.get("/api/v1/books").json()["items"] if row["series_index"] == 3
        ]
        assert book["title"] == "播放测试曲"
        assert book["description"] == "Local description"
        assert book["narrators"] == ["Local narrator"]


@pytest.mark.parametrize("storage_mode", ["copy", "hardlink"])
def test_book_intake_queue_resolution_and_watch(
    settings, authenticated_client, tmp_path, storage_mode
):
    import shutil

    from wildstring.books.service import Books

    root = tmp_path / "intake-books"
    story = root / "Story"
    other = root / "Other"
    story.mkdir(parents=True)
    other.mkdir()
    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    shutil.copyfile(fixture, story / "01.mp3")
    shutil.copyfile(fixture, other / "01.mp3")
    description = "[b]A book synopsis[/b]\n\n[img]https://example.invalid/cover.jpg[/img]\n仅供试听，请在 24 小时内删除"
    (story / "Notes.txt").write_text(description)
    (story / "Read.txt").write_text("A short readable text.")
    (story / "Missing.txt").write_text("Soon gone.")
    (story / "Config.txt").write_text("Rule added by edit.")
    (story / "release.TXT").write_text("Group release.")
    (other / "RELEASE.txt").write_text("Group release in another directory.")
    (story / "Noise.dat.txt").write_text("Does not enter the queue.")
    (story / "Banner.txt").write_text("Chapter 1\nWould normally import.")
    (story / "DESC.txt").write_text("Explicit description fallback")

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        library = create_library(
            owner,
            "Intake",
            source_roots=[str(root)],
            storage_mode=storage_mode,
            ignore_patterns=[" *.DAT.txt ", "*.dat.TXT", "STORY/banner.TXT"],
        )
        assert library["ignore_patterns"] == ["*.DAT.txt", "STORY/banner.TXT"]
        lib_id = library["id"]
        base = f"/api/v1/book-libraries/{lib_id}"
        queue = f"{base}/skipped-files"
        database = Database(settings.data_dir)
        service = Books(database, settings)

        def library_row():
            with database.connect() as db:
                return db.execute("SELECT * FROM book_libraries WHERE id=?", (lib_id,)).fetchone()

        assert service.watch_probe(library_row())[0] is True
        assert owner.post(f"{base}/scan", headers=HEADERS).json()["added_books"] == 2
        first_probe = service.watch_probe(library_row())
        assert first_probe[0] is False
        (story / "Noise.dat.txt").write_text("Ignored files do not change snapshots.")
        assert service.watch_probe(library_row()) == first_probe

        assert owner.get(queue).status_code == 403
        response = owner.get(queue, headers=HEADERS)
        assert str(root) not in response.text
        assert response.json()["total"] == response.json()["pending_count"] == 6
        items = {item["relative_path"]: item for item in response.json()["items"]}
        note = items["Story/Notes.txt"]
        book_id = note["book_id"]
        assert note["preview_text"] == description
        assert note["cleaned_preview"] == "A book synopsis"
        assert {"source_root", "source_path"}.isdisjoint(note)
        filtered = owner.get(
            queue, headers=HEADERS, params={"book_id": book_id, "limit": 1, "offset": 1}
        ).json()
        assert len(filtered["items"]) == 1
        assert filtered["total"] == filtered["pending_count"] == 5

        def resolve(relative, **body):
            return owner.post(
                f"{queue}/{items[relative]['id']}/resolve", headers=HEADERS, json=body
            )

        remote_library = create_library(owner, "Remote intake")
        with database.connect(write=True) as db:
            db.execute(
                "UPDATE book_libraries SET storage_backend='gdrive' WHERE id=?",
                (remote_library["id"],),
            )
        remote = owner.post(
            f"/api/v1/book-libraries/{remote_library['id']}/skipped-files/{note['id']}/resolve",
            headers=HEADERS,
            json={"action": "import_ebook"},
        )
        assert remote.status_code == 409
        assert remote.json()["detail"] == "remote_storage_local_operation"
        assert (
            resolve("Story/Notes.txt", action="absorb_description", book_id="unknown").status_code
            == 404
        )
        saved = resolve(
            "Story/Notes.txt", action="absorb_description", description="Edited synopsis"
        )
        assert saved.json()["status"] == "absorbed_description"
        assert (story / "Notes.txt").read_text() == description

        picked = story / "Read.txt"
        picked.unlink()
        picked.symlink_to(other / "RELEASE.txt")
        blocked = resolve("Story/Read.txt", action="import_ebook", book_id=book_id)
        assert blocked.status_code == 409
        assert blocked.json()["detail"] == "book_skipped_file_source_changed"
        picked.unlink()
        picked.write_text("A short readable text.")
        current = owner.post(f"{base}/scan", headers=HEADERS)
        assert current.json()["status"] == "completed"
        added = resolve("Story/Read.txt", action="import_ebook", book_id=book_id)
        assert added.json()["book_id"] == book_id
        assert added.json()["status"] == "imported_ebook"
        assert picked.read_text() == "A short readable text."
        (published,) = (Path(library["managed_root"]) / book_id).glob("ebook-*.txt")
        assert published.samefile(picked) is (storage_mode == "hardlink")
        detail = owner.get(f"/api/v1/books/{book_id}").json()
        assert detail["description"] == "Edited synopsis"
        assert detail["has_ebook"] is True
        manifest = json.loads(
            (Path(library["managed_root"]) / book_id / ".wildstring" / "manifest.json").read_text()
        )
        assert manifest["description"] == "Edited synopsis"
        assert "description" in manifest["locked_fields"]

        before = library_row()["version"]
        assert (
            resolve("Story/release.TXT", action="ignore", add_pattern="unrelated.txt").status_code
            == 422
        )
        assert (
            resolve("Story/release.TXT", action="ignore", add_pattern="release.txt").status_code
            == 200
        )
        assert library_row()["version"] == before + 1
        assert owner.get(queue, headers=HEADERS, params={"status": "ignored"}).json()["total"] == 2
        updated = owner.put(
            base,
            headers=HEADERS,
            json={
                "name": "Intake",
                "source_roots": [str(root)],
                "version": before + 1,
                "ignore_patterns": ["*.DAT.txt", "STORY/banner.TXT", "release.txt", "config.txt"],
            },
        )
        assert updated.status_code == 200, updated.text
        assert owner.get(queue, headers=HEADERS, params={"status": "ignored"}).json()["total"] == 3
        (story / "Missing.txt").unlink()
        assert owner.post(f"{base}/scan", headers=HEADERS).status_code == 200
        all_rows = owner.get(queue, headers=HEADERS, params={"status": "all"}).json()
        assert all_rows["pending_count"] == 0
        assert {item["status"] for item in all_rows["items"]} == {
            "absorbed_description",
            "imported_ebook",
            "ignored",
        }
        assert "Story/Missing.txt" not in {item["relative_path"] for item in all_rows["items"]}
        (story / "Notes.txt").write_text("Revised source synopsis.")
        assert service.watch_probe(library_row())[0] is True
        assert owner.post(f"{base}/scan", headers=HEADERS).status_code == 200
        (changed,) = owner.get(queue, headers=HEADERS).json()["items"]
        assert changed["id"] == note["id"]
        assert changed["preview_text"] == "Revised source synopsis."
        assert service.watch_probe(library_row())[0] is False
        separate = resolve("Story/Notes.txt", action="import_ebook").json()
        assert separate["status"] == "imported_ebook"
        assert separate["book_id"] != book_id


@pytest.mark.parametrize(
    ("profile", "expected"), [("editor", 403), ("listener", 403), ("librarian", 200)]
)
def test_book_intake_queue_requires_capability_and_library_grant(
    settings, authenticated_client, profile, expected, tmp_path
):
    with authenticated_client(settings) as owner:
        source = tmp_path / "intake-source"
        source.mkdir()
        library = create_library(owner, "Intake access", source_roots=[str(source)])
        base = f"/api/v1/book-libraries/{library['id']}"
        member, identity = listener(owner, [], profile=profile)
        assert member.get(f"{base}/skipped-files", headers=HEADERS).status_code == (
            404 if profile == "librarian" else 403
        )
        assert (
            owner.put(
                f"{base}/access/{identity}", headers=HEADERS, json={"granted": True}
            ).status_code
            == 200
        )
        assert member.get(f"{base}/skipped-files", headers=HEADERS).status_code == expected
        denied = member.post(
            f"{base}/skipped-files/missing/resolve", headers=HEADERS, json={"action": "ignore"}
        )
        assert denied.status_code == (404 if profile == "librarian" else 403)
        if profile == "librarian":
            (visible,) = member.get("/api/v1/book-libraries").json()["items"]
            assert visible["source_count"] == 1
            assert visible["ignore_patterns"] == []
            assert visible["external_metadata_mode"] == "sanitized"
            assert {"managed_root", "sources"}.isdisjoint(visible)


def test_cleaned_preview_strips_long_bbcode_preamble_before_truncation(
    settings, authenticated_client, tmp_path
):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    root = tmp_path / "bbcode-preview"
    book_dir = root / "Volume 1"
    book_dir.mkdir(parents=True)
    shutil.copyfile(fixture, book_dir / "01.mp3")
    preamble = (
        "\n".join(f"[img]http://example.invalid/scan-{i}-{'a' * 110}.jpg[/img]" for i in range(6))
        + "\n\n[b][color=Red][size=3]\n"
        "作品版权归唱片公司所有，如侵犯您的权益，请通知我，我将及时删除。\n"
        "本作品仅用于试听，严禁用于任何商业用途！\n"
        "请于试听后24小时内删除，如果喜欢请自觉购买正版光碟！\n"
        "原抓作品，严禁转载，谢谢！\n\n"
        "WARNING:\n"
        "All copyrights belong to the original company.\n"
        "This work is ONLY used for listening test and ANY commercial purposes are strictly PROHIBITED.\n"
        "[b][color=Blue][size=3]DO DELETE[/b][/color][/size] this copy within 24 hours!\n"
        "[/b][/color][/size]\n\n"
        "[b][color=Green][size=3]五十年前，一群长沙土夫子挖到一部战国帛书。[/b][/color][/size]"
    )
    assert len(preamble) > 900
    (book_dir / "内容简介.txt").write_bytes(preamble.encode("gb18030"))

    with authenticated_client(settings) as owner:
        library = create_library(owner, "BBCode", source_roots=[str(root)])
        base = f"/api/v1/book-libraries/{library['id']}"
        assert owner.post(f"{base}/scan", headers=HEADERS).status_code == 200
        (item,) = owner.get(f"{base}/skipped-files", headers=HEADERS).json()["items"]
        assert len(item["preview_text"]) == 800
        assert item["cleaned_preview"] == "五十年前，一群长沙土夫子挖到一部战国帛书。"


def test_audiobook_schema_66_preserves_existing_rows(settings):
    from wildstring.books.schema import migrate_audiobook_chapters

    database = Database(settings.data_dir)
    database.initialize()
    with database.connect(write=True) as db:
        db.execute("ALTER TABLE book_audiobook_chapters DROP COLUMN section_title")
        db.execute("ALTER TABLE book_audiobook_chapters DROP COLUMN hidden")
        db.execute("PRAGMA user_version = 65")
        db.execute(
            """INSERT INTO book_libraries(id,name,managed_root,created_at,updated_at)
               VALUES ('legacy','Legacy','/legacy-books',1,1)"""
        )
        db.execute(
            """INSERT INTO books(id,library_id,title,sort_title,managed_dir,created_at,updated_at)
               VALUES ('old','legacy','Old','old','old',1,1)"""
        )
        db.execute(
            """INSERT INTO book_audiobooks(id,book_id,is_multi_file,total_duration_ms,chapter_count,total_bytes,created_at)
               VALUES ('old-audio','old',0,100,1,1,1)"""
        )
        db.execute(
            """INSERT INTO book_audiobook_files(book_id,file_index,managed_path,relative_name,
                   duration_ms,file_size,sha256,start_book_ms)
               VALUES ('old',0,'old/track.mp3','track.mp3',100,1,'hash',0)"""
        )
        db.execute("INSERT INTO book_audiobook_chapters VALUES ('old',0,0,'Original',0,100,0,100)")
    database.initialize()
    with database.connect(write=True) as db:
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        assert db.execute(
            "SELECT title,section_title,hidden FROM book_audiobook_chapters"
        ).fetchone()[:] == ("Original", None, 0)
        db.execute("UPDATE book_audiobook_chapters SET section_title='Season',hidden=1")
    with database.connect(write=True) as db:
        migrate_audiobook_chapters(db)
        assert db.execute("SELECT section_title,hidden FROM book_audiobook_chapters").fetchone()[
            :
        ] == ("Season", 1)


def test_audiobook_chapter_and_track_management(
    settings, authenticated_client, tmp_path, monkeypatch
):
    import shutil

    from mutagen.id3 import CHAP, TIT2
    from mutagen.mp3 import MP3

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "chapters"
    source.mkdir()
    for name in ("01", "02", "03"):
        track = source / f"{name}.mp3"
        shutil.copyfile(fixture, track)
        media = MP3(track)
        media.tags.add(TIT2(encoding=3, text=[f"Track {name}"]))
        if name == "01":
            for index, position in enumerate((0, 400)):
                media.tags.add(
                    CHAP(
                        element_id=str(index),
                        start_time=position,
                        end_time=position + 400,
                        sub_frames=[TIT2(encoding=3, text=[f"Chapter {index}"])],
                    )
                )
        media.save()

    database = Database(settings.data_dir)
    with authenticated_client(settings) as owner:
        library = create_library(owner, "Tracks", source_roots=[str(source)])
        scan = owner.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS)
        assert scan.status_code == 200
        (book,) = owner.get("/api/v1/books", params={"library_id": library["id"]}).json()["items"]
        path = f"/api/v1/books/{book['id']}"
        audio = path + "/audiobook"
        batch = audio + "/chapters/batch"
        reset = audio + "/chapters/reset-from-tracks"
        reorder = audio + "/files/reorder"
        before = owner.get(audio).json()
        assert len(before["chapters"]) == 4
        assert set(before["files"][0]) == {
            "file_index",
            "relative_name",
            "duration_ms",
            "codec",
            "file_size",
            "start_book_ms",
        }
        assert before["chapters"][0]["section_title"] is None
        assert before["chapters"][0]["hidden"] is False

        edited = owner.patch(
            audio + "/chapters/1",
            headers=HEADERS,
            json={"title": "Edited", "section_title": "Season", "hidden": True},
        )
        assert edited.json() == {
            "chapter_index": 1,
            "title": "Edited",
            "section_title": "Season",
            "hidden": True,
        }
        items = [
            {"chapter_index": 0, "section_title": "Volume"},
            {"chapter_index": 3, "hidden": True},
        ]
        updated = owner.patch(batch, headers=HEADERS, json={"items": items})
        assert updated.status_code == 200, updated.text
        expected = updated.json()
        assert expected["chapters"][0]["section_title"] == "Volume"
        assert expected["chapters"][3]["hidden"] is True

        for changes in (
            [],
            [items[0], items[0]],
            [{"chapter_index": 0}],
            [{"chapter_index": 0, "title": None}],
        ):
            invalid = owner.patch(batch, headers=HEADERS, json={"items": changes})
            assert invalid.status_code == 422
        missing = owner.patch(
            batch,
            headers=HEADERS,
            json={
                "items": [
                    {"chapter_index": 0, "title": "Rollback"},
                    {"chapter_index": 100, "hidden": True},
                ]
            },
        )
        assert missing.status_code == 404
        assert owner.get(audio).json() == expected
        cleared = owner.patch(
            audio + "/chapters/0",
            headers=HEADERS,
            json={"section_title": " "},
        )
        assert cleared.json()["section_title"] is None
        sidecar = Path(library["managed_root"]) / book["id"] / ".wildstring" / "manifest.json"
        saved = json.loads(sidecar.read_text())["audiobook"]["chapters"]
        assert "section_title" not in saved[0]
        assert saved[1]["section_title"] == "Season" and saved[1]["hidden"] is True

        from wildstring.library import sidecar as portable_sidecar

        previous_sidecar = sidecar.read_bytes()
        with monkeypatch.context() as patch:
            patch.setattr(portable_sidecar, "MAX_MANIFEST", len(previous_sidecar) + 64)
            too_large = owner.patch(
                batch,
                headers=HEADERS,
                json={"items": [{"chapter_index": 1, "section_title": "A" * 4096}]},
            )
        assert too_large.status_code == 422
        assert too_large.json()["detail"] == "sidecar_manifest_too_large"
        assert sidecar.read_bytes() == previous_sidecar
        assert owner.get(audio).json()["chapters"][1]["section_title"] == "Season"

        # Import the managed copy into another library and restore its portable metadata.
        portable = tmp_path / "portable-audio"
        shutil.copytree(sidecar.parent.parent, portable)
        recipient = create_library(owner, "Recipient", source_roots=[str(portable)])
        restored = owner.post(f"/api/v1/book-libraries/{recipient['id']}/scan", headers=HEADERS)
        assert restored.status_code == 200
        (copy,) = owner.get("/api/v1/books", params={"library_id": recipient["id"]}).json()["items"]
        adopted = owner.get(f"/api/v1/books/{copy['id']}/audiobook").json()["chapters"][1]
        assert (adopted["title"], adopted["section_title"], adopted["hidden"]) == (
            "Edited",
            "Season",
            True,
        )

        copied_audio = f"/api/v1/books/{copy['id']}/audiobook"
        own_edit = owner.patch(
            copied_audio + "/chapters/1",
            headers=HEADERS,
            json={"section_title": None, "hidden": False},
        )
        assert own_edit.status_code == 200
        repaired = owner.post(
            f"/api/v1/book-libraries/{recipient['id']}/scan?repair=true", headers=HEADERS
        )
        assert repaired.status_code == 200
        repaired_chapter = owner.get(copied_audio).json()["chapters"][1]
        assert (repaired_chapter["section_title"], repaired_chapter["hidden"]) == (None, False)

        member, member_id = listener(owner, [], profile="editor")
        hidden_book = member.patch(batch, headers=HEADERS, json={"items": items})
        assert hidden_book.status_code == 404
        with database.connect(write=True) as db:
            db.execute(
                "INSERT INTO book_library_access(user_id,library_id,created_at) VALUES (?,?,1)",
                (member_id, library["id"]),
            )
        forbidden = member.post(reset, headers=HEADERS)
        assert forbidden.status_code == 403
        member_edit = member.patch(batch, headers=HEADERS, json={"items": items})
        assert member_edit.status_code == 200

        checkpoint = {
            "session_id": "track-management-test",
            "device_id": "browser",
            "base_version": 0,
            "sequence": 1,
            "chapter_index": 1,
            "chapter_position_ms": 123,
        }
        for client in (owner, member):
            recorded = client.put(path + "/listening-progress", headers=HEADERS, json=checkpoint)
            assert recorded.status_code == 200
            mark = client.post(
                path + "/bookmarks",
                headers=HEADERS,
                json={
                    "kind": "audio",
                    "chapter_index": 1,
                    "position_ms": 50,
                },
            )
            assert mark.status_code == 201

        for indices in ([0, 1], [0, 0, 2], [0, 1, 3]):
            rejected = owner.post(reorder, headers=HEADERS, json={"file_indices": indices})
            assert rejected.status_code == 422

        result = owner.post(reorder, headers=HEADERS, json={"file_indices": [2, 0, 1]})
        assert result.status_code == 200, result.text
        ordered = result.json()
        assert [file["relative_name"] for file in ordered["files"]] == [
            "03.mp3",
            "01.mp3",
            "02.mp3",
        ]
        assert [chapter["file_index"] for chapter in ordered["chapters"]] == [0, 1, 1, 2]
        chapter = ordered["chapters"][2]
        assert (chapter["title"], chapter["section_title"], chapter["hidden"]) == (
            "Edited",
            "Season",
            True,
        )
        assert chapter["start_book_ms"] == ordered["files"][0]["duration_ms"] + 400
        reordered_portable = tmp_path / "reordered-portable-audio"
        shutil.copytree(sidecar.parent.parent, reordered_portable)
        reordered_recipient = create_library(
            owner, "Reordered recipient", source_roots=[str(reordered_portable)]
        )
        restored = owner.post(
            f"/api/v1/book-libraries/{reordered_recipient['id']}/scan", headers=HEADERS
        )
        assert restored.status_code == 200
        (copy,) = owner.get(
            "/api/v1/books", params={"library_id": reordered_recipient["id"]}
        ).json()["items"]
        adopted = next(
            item
            for item in owner.get(f"/api/v1/books/{copy['id']}/audiobook").json()["chapters"]
            if item["title"] == "Edited"
        )
        assert (adopted["section_title"], adopted["hidden"]) == ("Season", True)
        for client in (owner, member):
            progress = client.get(path + "/listening-progress").json()
            assert (
                progress["chapter_index"],
                progress["chapter_position_ms"],
                progress["version"],
            ) == (2, 123, 2)
            assert progress["book_position_ms"] == chapter["start_book_ms"] + 123
            (mark,) = client.get(path + "/bookmarks").json()["items"]
            assert (mark["chapter_index"], mark["position_ms"]) == (2, 50)
        stale = owner.put(
            path + "/listening-progress",
            headers=HEADERS,
            json=checkpoint | {"base_version": 1, "sequence": 2},
        )
        assert stale.status_code == 409

        result = owner.post(reset, headers=HEADERS)
        assert result.status_code == 200, result.text
        reset_manifest = result.json()
        assert reset_manifest["total_duration_ms"] == before["total_duration_ms"]
        assert [chapter["title"] for chapter in reset_manifest["chapters"]] == ["03", "01", "02"]
        assert all(
            chapter["section_title"] is None and not chapter["hidden"]
            for chapter in reset_manifest["chapters"]
        )
        for client in (owner, member):
            progress = client.get(path + "/listening-progress").json()
            assert (
                progress["chapter_index"],
                progress["chapter_position_ms"],
                progress["version"],
            ) == (1, 523, 3)
            (mark,) = client.get(path + "/bookmarks").json()["items"]
            assert (mark["chapter_index"], mark["position_ms"]) == (1, 450)
        curated = owner.patch(
            audio + "/chapters/1",
            headers=HEADERS,
            json={"section_title": "Whole track", "hidden": True},
        )
        assert curated.status_code == 200
        scanned = owner.post(path + "/rescan", headers=HEADERS)
        assert scanned.status_code == 200
        rescanned = owner.get(audio).json()["chapters"]
        chapter = next(item for item in rescanned if item["section_title"] == "Whole track")
        assert chapter["hidden"] is True
        assert chapter["start_file_ms"] == 0
        assert chapter["end_file_ms"] == reset_manifest["files"][1]["duration_ms"]
        member.close()

        with database.connect(write=True) as db:
            assert db.execute("PRAGMA foreign_key_check").fetchall() == []
            db.execute(
                "UPDATE book_libraries SET storage_backend='gdrive' WHERE id=?", (library["id"],)
            )
        drive = owner.post(reorder, headers=HEADERS, json={"file_indices": [0, 1, 2]})
        assert (
            drive.status_code == 409 and drive.json()["detail"] == "remote_storage_local_operation"
        )


def save_dual_carrier_state(client, path, block_index):
    session = {"session_id": "dual-carrier-state", "device_id": "fixture", "sequence": 1}
    for kind, position in (
        ("reading", {"spine_index": 0, "block_index": block_index, "char_offset": 1}),
        ("listening", {"chapter_index": 0, "chapter_position_ms": 120}),
    ):
        saved = client.put(
            f"{path}/{kind}-progress",
            headers=HEADERS,
            json=session | position | {"base_version": 0},
        )
        assert saved.status_code == 200, saved.text
    for bookmark in (
        {"kind": "ebook", "spine_index": 0, "block_index": block_index, "char_offset": 1},
        {"kind": "audio", "chapter_index": 0, "position_ms": 70},
    ):
        saved = client.post(path + "/bookmarks", headers=HEADERS, json=bookmark)
        assert saved.status_code == 201, saved.text
    saved = client.post(
        path + "/annotations",
        headers=HEADERS,
        json={
            "spine_index": 0,
            "start_block_index": block_index,
            "start_char_offset": 0,
            "end_block_index": block_index,
            "end_char_offset": 2,
            "selected_text": "Vi" if block_index else "这份",
            "color": "sage",
        },
    )
    assert saved.status_code == 201, saved.text


@pytest.mark.parametrize("operation", ["repair", "rescan"])
def test_repair_recomputes_unprotected_metadata_for_both_carrier_folders(
    settings, authenticated_client, tmp_path, operation
):
    from hashlib import sha256
    from shutil import copyfile

    source = tmp_path / "book-source"
    audio_dir = source / "猎魔人全八卷" / "第一卷"
    ebook_dir = source / "电子书"
    audio_dir.mkdir(parents=True)
    ebook_dir.mkdir()
    audio_path = audio_dir / "Part.mp3"
    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    copyfile(fixture, audio_path)
    sibling = audio_dir.parent / "第二卷"
    sibling.mkdir()
    copyfile(fixture, sibling / "Part.mp3")
    epub_bytes = sample_epub(
        extra_metadata="<publisher>EPUB Press</publisher><language>fr</language>"
        "<description>Valid EPUB description.</description>"
    )
    (ebook_dir / "Portable.epub").write_bytes(epub_bytes)
    (audio_dir / "metadata.json").write_text(
        json.dumps(
            {
                "authors": [audio_dir.parent.name],
                "description": "Bilibili VXCode Swarm Transcoder 5.1",
                "publisher": "External Press",
                "publishedYear": "1999",
            }
        )
    )
    portable = ebook_dir / ".wildstring" / "manifest.json"
    portable.parent.mkdir()
    portable.write_text(
        json.dumps(
            {
                "schema": "wildstring.sidecar.book.v1",
                "ebook": {"format": "epub", "sha256": sha256(epub_bytes).hexdigest()},
                "tags": ["Portable tag"],
            }
        )
    )
    database = Database(settings.data_dir)

    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        library = create_library(owner, "Metadata repair", source_roots=[str(source)])
        base = f"/api/v1/book-libraries/{library['id']}"
        scanned = owner.post(base + "/scan", headers=HEADERS)
        assert scanned.json()["added_books"] == 3, scanned.text
        books = owner.get("/api/v1/books").json()["items"]
        audio = next(book for book in books if book["series_index"] == 1)
        ebook = next(book for book in books if book["has_ebook"])
        book_id = audio["id"]
        path = f"/api/v1/books/{book_id}"
        paired = owner.post(path + "/pair", headers=HEADERS, json={"other_book_id": ebook["id"]})
        assert paired.status_code == 200, paired.text
        chapter = owner.patch(
            path + "/audiobook/chapters/0",
            headers=HEADERS,
            json={"title": "Edited chapter", "section_title": "Edited section", "hidden": True},
        )
        assert chapter.status_code == 200, chapter.text
        guest, user_id = listener(owner, [])
        grant = owner.put(base + f"/access/{user_id}", headers=HEADERS, json={"granted": True})
        assert grant.status_code == 200
        for account in (owner, guest):
            save_dual_carrier_state(account, path, block_index=1)
        manifest_path = Path(library["managed_root"]) / book_id / ".wildstring" / "manifest.json"
        endpoint = base + "/repair" if operation == "repair" else path + "/rescan"

        for mode, publisher, year in (
            ("sanitized", "External Press", 1999),
            ("off", "EPUB Press", None),
        ):
            if mode == "off":
                updated = owner.put(
                    base,
                    headers=HEADERS,
                    json={
                        "name": library["name"],
                        "version": library["version"],
                        "source_roots": [str(source)],
                        "external_metadata_mode": mode,
                    },
                )
                assert updated.status_code == 200, updated.text
            with database.connect(write=True) as db:
                db.execute(
                    """UPDATE books SET title='Old title',sort_title='old',subtitle='Locked subtitle',
                       authors_json=?,narrators_json='["Old narrator"]',publisher='Old publisher',
                       description='Bilibili VXCode Swarm Transcoder 5.1',language='old',
                       published_year=1980,isbn10='manual ISBN',isbn13='old',tags_json='["old"]',
                       series_name='old series',series_index=99,
                       locked_fields_json='["subtitle"]',overrides_json='{"isbn10":"manual ISBN"}'
                       WHERE id=?""",
                    (json.dumps([audio_dir.parent.name]), book_id),
                )
            repaired = owner.post(endpoint, headers=HEADERS)
            assert repaired.status_code == 200, repaired.text
            if operation == "repair":
                assert repaired.json()["status"] == "completed", repaired.text

            detail = owner.get(path).json()
            expected = {
                "title": "Portable EPUB",
                "subtitle": "Locked subtitle",
                "authors": ["Reader"],
                "narrators": [],
                "series_name": audio_dir.parent.name,
                "series_index": 1,
                "publisher": publisher,
                "language": "fr",
                "description": "Valid EPUB description.",
                "published_year": year,
                "isbn10": "manual ISBN",
                "isbn13": None,
                "tags": ["Portable tag"],
            }
            assert {key: detail[key] for key in expected} == expected
            with database.connect() as db:
                assert (
                    db.execute("SELECT sort_title FROM books WHERE id=?", (book_id,)).fetchone()[0]
                    == "portable epub"
                )
            chapter = owner.get(path + "/audiobook").json()["chapters"][0]
            assert (chapter["title"], chapter["section_title"], chapter["hidden"]) == (
                "Edited chapter",
                "Edited section",
                True,
            )
            for account in (owner, guest):
                assert account.get(path + "/reading-progress").json()["char_offset"] == 1
                assert (
                    account.get(path + "/listening-progress").json()["chapter_position_ms"] == 120
                )
                bookmarks = account.get(path + "/bookmarks").json()["items"]
                assert {item["kind"] for item in bookmarks} == {"ebook", "audio"}
                assert len(account.get(path + "/annotations").json()["items"]) == 1
            manifest = json.loads(manifest_path.read_text())
            assert manifest["audiobook"]["chapters"][0]["title"] == "Edited chapter"
            assert {key: manifest.get(key) for key in expected} == expected


@pytest.mark.parametrize("carrier", ["ebook", "audiobook"])
def test_remove_carrier_preserves_other_format_and_requeues_source_txt(
    settings, authenticated_client, tmp_path, carrier
):
    from hashlib import sha256
    from io import BytesIO
    from shutil import copyfile

    from PIL import Image

    source = tmp_path / "book-source"
    source.mkdir()
    audio_path = source / "01.mp3"
    copyfile(Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3", audio_path)
    text_path = source / "内容简介.txt"
    text_path.write_text("这份短文本应作为简介。\n\n请于试听后24小时内删除")
    sources = {path: sha256(path.read_bytes()).digest() for path in (audio_path, text_path)}
    with authenticated_client(settings) as owner:
        owner.app.state.management.stop()
        library = create_library(owner, "Carrier removal", source_roots=[str(source)])
        base = f"/api/v1/book-libraries/{library['id']}"
        scan = owner.post(base + "/scan", headers=HEADERS)
        assert scan.json()["added_books"] == 1, scan.text
        (book,) = owner.get("/api/v1/books").json()["items"]
        book_id = book["id"]
        path = f"/api/v1/books/{book_id}"
        (item,) = owner.get(base + "/skipped-files", headers=HEADERS).json()["items"]
        resolve = owner.post(
            f"{base}/skipped-files/{item['id']}/resolve",
            headers=HEADERS,
            json={"action": "import_ebook", "book_id": book_id},
        )
        assert resolve.status_code == 200, resolve.text
        updated = owner.patch(path + "/metadata", headers=HEADERS, json={"title": "Manual title"})
        assert updated.status_code == 200, updated.text
        image = BytesIO()
        Image.new("RGB", (24, 24), "orange").save(image, "JPEG")
        cover = owner.post(
            path + "/cover",
            headers=HEADERS,
            files={"file": ("cover.jpg", image.getvalue(), "image/jpeg")},
        )
        assert cover.status_code in {200, 201}, cover.text

        guest, user_id = listener(owner, [])
        grant = owner.put(base + f"/access/{user_id}", headers=HEADERS, json={"granted": True})
        assert grant.status_code == 200
        for account in (owner, guest):
            save_dual_carrier_state(account, path, block_index=0)
        endpoint = path + f"/carriers/{carrier}"
        credentials = {"username": "test-book-librarian", "password": "library-test-password"}
        created = owner.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json=credentials | {"profile": "librarian", "library_ids": []},
        )
        assert created.status_code == 201, created.text
        librarian = TestClient(owner.app)
        logged_in = librarian.post("/api/v1/auth/login", headers=HEADERS, json=credentials)
        assert logged_in.status_code == 200
        unauthorized = librarian.delete(endpoint, headers=HEADERS)
        forbidden = guest.delete(endpoint, headers=HEADERS)
        missing_client = owner.delete(endpoint)
        assert (unauthorized.status_code, forbidden.status_code, missing_client.status_code) == (
            404,
            403,
            403,
        )

        root = Path(library["managed_root"])
        database = Database(settings.data_dir)
        with database.connect(scoped=False) as db:
            ebook = db.execute("SELECT * FROM book_ebooks WHERE book_id=?", (book_id,)).fetchone()
            audio = db.execute(
                "SELECT * FROM book_audiobook_files WHERE book_id=?", (book_id,)
            ).fetchone()
        ebook_path = root / ebook["managed_path"]
        audio_copy = root / audio["managed_path"]
        cache = settings.data_dir / "book_cache" / ebook["cache_key"]
        assert ebook_path.is_file() and audio_copy.is_file() and cache.is_dir()

        # A source alias in a managed slot fails before any records or cache are removed.
        target = ebook_path if carrier == "ebook" else audio_copy
        saved = target.with_suffix(".saved")
        target.rename(saved)
        target.symlink_to(text_path if carrier == "ebook" else audio_path)
        rejected = owner.delete(endpoint, headers=HEADERS)
        assert rejected.status_code == 409 and rejected.json() == {
            "detail": "book_managed_path_conflict"
        }
        assert owner.get(path).json()["has_ebook"] and owner.get(path).json()["has_audiobook"]
        assert cache.is_dir()
        target.unlink()
        saved.rename(target)

        result = owner.delete(endpoint, headers=HEADERS)
        assert result.status_code == 200, result.text
        assert result.json() == {
            "id": book_id,
            "removed_carrier": carrier,
            "requeued_skipped": carrier == "ebook",
        }
        for account in (owner, guest):
            detail = account.get(path).json()
            assert (
                detail["id"] == book_id
                and detail["title"] == "Manual title"
                and detail["has_cover"]
            )
            bookmarks = account.get(path + "/bookmarks").json()["items"]
            if carrier == "ebook":
                assert detail["has_audiobook"] and not detail["has_ebook"]
                assert detail["listening_progress"]["chapter_position_ms"] == 120
                assert detail["reading_progress"] is None
                assert [(b["kind"], b["position_ms"]) for b in bookmarks] == [("audio", 70)]
            else:
                assert detail["has_ebook"] and not detail["has_audiobook"]
                assert account.get(path + "/reading-progress").json()["char_offset"] == 1
                assert detail["listening_progress"] is None
                assert [(b["kind"], b["char_offset"]) for b in bookmarks] == [("ebook", 1)]
                assert len(account.get(path + "/annotations").json()["items"]) == 1

        assert ebook_path.exists() == cache.exists() == (carrier == "audiobook")
        assert audio_copy.exists() == (carrier == "ebook")
        manifest = json.loads((root / book_id / ".wildstring" / "manifest.json").read_text())
        assert carrier not in manifest
        assert ("audiobook" if carrier == "ebook" else "ebook") in manifest
        assert manifest["title"] == "Manual title" and manifest["locked_fields"] == ["title"]
        assert {file: sha256(file.read_bytes()).digest() for file in sources} == sources
        repeated = owner.delete(endpoint, headers=HEADERS)
        assert repeated.status_code == 409
        assert repeated.json() == {"detail": "book_carrier_removal_invalid"}
        with database.connect(scoped=False) as db:
            book = db.execute("SELECT pair_key FROM books WHERE id=?", (book_id,)).fetchone()
            assert book["pair_key"] is None
            for table in (
                ("book_ebooks", "book_ebook_chapters", "book_annotations", "book_reading_progress")
                if carrier == "ebook"
                else (
                    "book_audiobooks",
                    "book_audiobook_files",
                    "book_audiobook_chapters",
                    "book_listening_progress",
                )
            ):
                assert not db.execute(
                    f"SELECT 1 FROM {table} WHERE book_id=?",
                    (book_id,),  # nosec B608
                ).fetchone()
            if carrier == "ebook":
                pending = db.execute(
                    """SELECT status,book_id,preview_text,cleaned_preview
                       FROM book_scan_skipped_files WHERE id=?""",
                    (item["id"],),
                ).fetchone()
                assert tuple(pending) == (
                    "pending",
                    book_id,
                    text_path.read_text(),
                    "这份短文本应作为简介。",
                )


def test_book_metadata_schema_67_migrates_existing_rows(settings):
    from wildstring.books.schema import migrate_book_metadata_version

    database = Database(settings.data_dir)
    database.initialize()
    with database.connect(write=True) as db:
        db.execute("DROP TRIGGER books_metadata_revision")
        db.execute("ALTER TABLE books DROP COLUMN metadata_version")
        db.execute("PRAGMA user_version = 66")
        db.execute(
            """INSERT INTO book_libraries(id,name,managed_root,created_at,updated_at)
               VALUES ('legacy','Legacy','/legacy-books',1,1)"""
        )
        db.execute(
            """INSERT INTO books(id,library_id,title,sort_title,managed_dir,created_at,updated_at)
               VALUES ('old','legacy','Old','old','old',1,1)"""
        )
    database.initialize()
    with database.connect(write=True) as db:
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        assert db.execute("SELECT title,metadata_version FROM books").fetchone()[:] == ("Old", 1)
        db.execute("UPDATE books SET locked_fields_json=? WHERE id='old'", (json.dumps(["title"]),))
        assert db.execute("SELECT metadata_version FROM books").fetchone()[0] == 2
    with database.connect(write=True) as db:
        migrate_book_metadata_version(db)
        assert db.execute("SELECT metadata_version FROM books").fetchone()[0] == 2


def test_empty_book_metadata_patch_checks_version_without_export(
    settings, authenticated_client, monkeypatch
):
    with authenticated_client(settings) as client:
        library = create_library(client, "Empty PATCH")
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                """INSERT INTO books(id,library_id,title,sort_title,managed_dir,
                   created_at,updated_at,metadata_version) VALUES ('revision',?,'Story','story','story',1,1,2)""",
                (library["id"],),
            )

        def unexpected_export(*args):
            pytest.fail("Empty PATCH exported the sidecar")

        monkeypatch.setattr("wildstring.books.metadata.export_books", unexpected_export)
        path = "/api/v1/books/revision/metadata"
        current = client.get(path).json()
        for body in ({}, {"metadata_version": 2}):
            response = client.patch(path, headers=HEADERS, json=body)
            assert response.status_code == 200
            assert response.json() == current
        stale = client.patch(path, headers=HEADERS, json={"metadata_version": 1})
        assert stale.status_code == 409
        assert stale.json()["detail"] == "book_metadata_version_conflict"
        assert client.get(path).json()["metadata_version"] == 2


@pytest.mark.parametrize("profile", ["owner", "librarian", "editor", "listener"])
def test_book_library_pending_skipped_count(settings, authenticated_client, profile):
    with authenticated_client(settings) as owner:
        public = create_library(owner, "Public books", default_access="all")
        private = create_library(owner, "Private books")
        with Database(settings.data_dir).connect(write=True) as db:
            db.executemany(
                """INSERT INTO book_scan_skipped_files
                   (id, library_id, source_root, source_path, relative_path, file_size,
                    source_mtime_ns, reason, status, preview_text, cleaned_preview, updated_at)
                   VALUES (?, ?, '', ?, ?, 1, 1, 'short_txt', ?, '', '', 1)""",
                [
                    (str(index), library["id"], str(index), str(index), status)
                    for index, (library, status) in enumerate(
                        [
                            (public, "pending"),
                            (public, "pending"),
                            (public, "ignored"),
                            (public, "absorbed_description"),
                            (public, "imported_ebook"),
                        ]
                    )
                ],
            )
        client = owner if profile == "owner" else listener(owner, [], profile)[0]
        response = client.get("/api/v1/book-libraries")
        assert response.status_code == 200
        libraries = {item["id"]: item for item in response.json()["items"]}
        assert set(libraries) == (
            {public["id"], private["id"]} if profile == "owner" else {public["id"]}
        )
        if profile in ("owner", "librarian"):
            assert libraries[public["id"]]["pending_skipped_count"] == 2
        else:
            assert "pending_skipped_count" not in libraries[public["id"]]
        if profile == "owner":
            assert libraries[private["id"]]["pending_skipped_count"] == 0


def test_audiobook_flac_disc_subdir_without_author_tags_scans_cleanly(
    settings, authenticated_client, tmp_path
):
    import shutil

    from mutagen.flac import FLAC

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/silence.flac"
    root = tmp_path / "flac-books"
    volume = root / "盗墓笔记1 七星鲁王宫"
    disc = volume / "DISC"
    disc.mkdir(parents=True)
    for idx in (1, 2):
        target = disc / f"0{idx} 七星鲁王宫0{idx}.flac"
        shutil.copyfile(fixture, target)
        media = FLAC(target)
        media["album"] = ["盗墓笔记1七星鲁王宫"]
        media["title"] = [f"七星鲁王宫0{idx}"]
        media["tracknumber"] = [f"0{idx}"]
        media["discnumber"] = ["1"]
        media.save()
    (volume / "内容简介.txt").write_text("内容简介正文。", encoding="utf-8")

    with authenticated_client(settings) as owner:
        lib = create_library(owner, "FLAC Books", source_roots=[str(root)])
        scan = owner.post(f"/api/v1/book-libraries/{lib['id']}/scan", headers=HEADERS)
        assert scan.status_code == 200, scan.text
        job = scan.json()
        assert job["status"] == "completed", job
        assert job["error_message"] is None
        assert job["added_books"] == 1

        books = owner.get("/api/v1/books", params={"library_id": lib["id"]}).json()["items"]
        assert len(books) == 1
        book = books[0]
        assert book["title"] == "盗墓笔记1 七星鲁王宫" and book["has_audiobook"] is True
        audiobook = owner.get(f"/api/v1/books/{book['id']}/audiobook").json()
        assert [chapter["title"] for chapter in audiobook["chapters"]] == [
            "七星鲁王宫01",
            "七星鲁王宫02",
        ]
        skipped = owner.get(
            f"/api/v1/book-libraries/{lib['id']}/skipped-files",
            params={"book_id": book["id"]},
            headers=HEADERS,
        ).json()["items"]
        assert [Path(item["relative_path"]).name for item in skipped] == ["内容简介.txt"]


def test_numbered_series_scan_and_grouped_catalog(settings, authenticated_client, tmp_path):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "series"
    for name in (
        "周建龙 - 盗墓笔记1 七星鲁王宫/演播版本",
        "盗墓笔记7 - 邛笼石影",
        "周建龙 - 盗墓笔记8 - 大结局/完整版",
        "1984",
        "三体1",
    ):
        folder = source / name
        folder.mkdir(parents=True)
        shutil.copyfile(fixture, folder / "01.mp3")
        if name in {"1984", "三体1"}:
            (folder / "metadata.json").write_text(json.dumps({"title": name}))
    (source / "《盗墓笔记》作者：南派三叔.txt").write_text("第一章\n正文")
    with authenticated_client(settings) as api:
        library = create_library(api, "系列", source_roots=[str(source)], auto_pair=False)
        url = f"/api/v1/book-libraries/{library['id']}/scan"
        scanned = api.post(url, headers=HEADERS).json()
        assert len(scanned["affected_book_ids"]) == 6
        assert scanned["ai_candidate_count"] > 0
        assert api.post(url, headers=HEADERS).json()["affected_book_ids"] == []
        base = "/api/v1/books"
        members = api.get(base, params={"series_name": "盗墓笔记", "group_by_series": True}).json()[
            "items"
        ]
        assert [book["series_index"] for book in members] == [None, 1, 7, 8]
        flat = api.get(base).json()["items"]
        standalone = {book["title"]: book for book in flat if not book["series_name"]}
        assert set(standalone) == {"1984", "三体1"}
        assert (
            api.patch(
                base + f"/{standalone['1984']['id']}/metadata",
                headers=HEADERS,
                json={"series_name": "Solo"},
            ).status_code
            == 200
        )
        first_page = api.get(base + "/series", params={"limit": 1}).json()
        assert first_page["total"] == 2 and first_page["has_more"]
        assert first_page["items"][0]["series_name"] == "Solo"
        series = api.get(base + "/series", params={"limit": 1, "offset": 1}).json()["items"][0]
        assert not series["has_cover"] and series["cover_book_id"] is None
        assert series["sample_titles"] == [book["title"] for book in members[:3]]
        with Database(settings.data_dir).connect(write=True) as sql:
            sql.execute(
                "UPDATE books SET cover_path='cover.png' WHERE id IN (?,?)",
                (members[1]["id"], members[3]["id"]),
            )
        grouped = api.get(base, params={"group_by_series": True}).json()
        assert grouped["total"] == 3
        summary = next(item for item in grouped["items"] if item["entry_kind"] == "series")
        assert summary["has_cover"] and summary["cover_book_id"] == members[1]["id"]
        assert api.get(base, params={"group_by_series": True, "limit": 1, "offset": 1}).json() == {
            "items": grouped["items"][1:2],
            "total": 3,
            "has_more": True,
        }
        progress = api.put(
            base + f"/{members[1]['id']}/listening-progress",
            headers=HEADERS,
            json={
                "session_id": "series-reader-001",
                "device_id": "d1",
                "base_version": 0,
                "sequence": 1,
                "chapter_index": 0,
                "chapter_position_ms": 500,
            },
        )
        assert progress.status_code == 200, progress.text
        assert [item["series_name"] for item in api.get(base + "/series").json()["items"]] == [
            "盗墓笔记",
            "Solo",
        ]

        clean = source / "Unique Clean"
        clean.mkdir()
        (clean / "Unique Clean.txt").write_text("Chapter 1\nText")
        (clean / "metadata.json").write_text('{"title":"Unique Clean","authors":["Known Author"]}')
        incremental = api.post(url, headers=HEADERS).json()
        assert len(incremental["affected_book_ids"]) == 1
        assert incremental["ai_candidate_count"] == 0

        with Database(settings.data_dir).connect(write=True) as sql:
            sql.executemany(
                "UPDATE books SET series_name=? WHERE id=?",
                [
                    ("Straße", members[2]["id"]),
                    ("STRASSE", members[3]["id"]),
                ],
            )
        casefolded = api.get(base, params={"group_by_series": True, "series_name": "straße"}).json()
        assert [item["id"] for item in casefolded["items"]] == [members[2]["id"], members[3]["id"]]


def test_local_curation_candidate_reasons_and_seed_expansion(
    settings, authenticated_client, tmp_path
):
    import shutil

    from wildstring.books.service import detect_book_curation_candidates

    source = tmp_path / "origin"
    folder = source / "Archive"
    folder.mkdir(parents=True)
    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    shutil.copyfile(fixture, folder / "01.mp3")
    (folder / "metadata.json").write_text('{"title":"Tide Archive1 [FLAC]"}')
    (folder / "Notes.txt").write_text("Short supplemental material.")
    # EPUB remains a separate carrier with pairing disabled; a short TXT is a pending file.
    (folder / "Companion.epub").write_bytes(sample_epub())
    (folder / "Extra.epub").write_bytes(sample_epub(extra_metadata="<publisher>Extra</publisher>"))
    with authenticated_client(settings) as api:
        library = create_library(
            api, "Local candidates", source_roots=[str(source)], auto_pair=False
        )
        scanned = api.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS)
        assert scanned.status_code == 200
        books = api.get("/api/v1/books").json()["items"]
        audio = next(book for book in books if book["has_audiobook"])
        ebook = next(book for book in books if book["has_ebook"])
        assert audio["id"] != ebook["id"]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE books SET series_name='Tide Archive',narrators_json='[]' WHERE id=?",
                (audio["id"],),
            )
            db.execute(
                "UPDATE book_scan_skipped_files SET book_id=? WHERE library_id=? AND status='pending'",
                (audio["id"], library["id"]),
            )
            detected = detect_book_curation_candidates(db, library["id"], [ebook["id"]])
            assert detected == detect_book_curation_candidates(
                db, library["id"], [ebook["id"], audio["id"]]
            )
            assert (
                detect_book_curation_candidates(db, library["id"], [ebook["id"]], limit=1)
                == detected[:1]
            )
        assert all(set(item) == {"book_id", "reasons"} for item in detected)
        reasons = {item["book_id"]: set(item["reasons"]) for item in detected}
        assert {
            "noisy_title",
            "missing_credits",
            "pending_skipped_files",
            "unpaired_same_dir_carrier",
        } <= reasons[audio["id"]]
        assert {"unassigned_series_sibling", "unpaired_same_dir_carrier"} <= reasons[ebook["id"]]


def test_single_explicit_volume_directory_preserves_series(
    settings, authenticated_client, tmp_path
):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "explicit-single"
    folder = source / "三体 第1卷"
    folder.mkdir(parents=True)
    shutil.copyfile(fixture, folder / "01.mp3")
    with authenticated_client(settings) as api:
        library = create_library(
            api, "Explicit Single", source_roots=[str(source)], auto_pair=False
        )
        scanned = api.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS).json()
        assert len(scanned["affected_book_ids"]) == 1
        book = api.get(f"/api/v1/books/{scanned['affected_book_ids'][0]}").json()
        assert book["series_name"] == "三体" and book["series_index"] == 1


def test_subtitled_disc_directories_fold_and_reject_false_positives(
    settings, authenticated_client, tmp_path
):
    import shutil

    from mutagen.id3 import TRCK
    from mutagen.mp3 import MP3

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "subtitled-discs"
    disc1 = source / "盗墓笔记" / "CD01 七星鲁王宫"
    disc2 = source / "盗墓笔记" / "Disc 2 - 深入"
    bonus = source / "番外集" / "DISC - Bonus"
    false_root = source / "合集外壳"
    false_dirs = [false_root / name for name in ("Disc World", "CD Player Manual", "CD2015")]
    for directory in (bonus, *false_dirs):
        directory.mkdir(parents=True)
        shutil.copyfile(fixture, directory / "01.mp3")
    for directory in false_dirs:
        shutil.copyfile(fixture, directory / "02.mp3")

    for directory, filename, track in (
        (disc1, "z_disc1.mp3", 2),
        (disc2, "a_disc2.mp3", 1),
    ):
        directory.mkdir(parents=True, exist_ok=True)
        dest = directory / filename
        shutil.copyfile(fixture, dest)
        media = MP3(dest)
        if media.tags is None:
            media.add_tags()
        media.tags.add(TRCK(encoding=3, text=[str(track)]))
        media.save()

    with authenticated_client(settings) as api:
        library = create_library(
            api, "Subtitled Discs", source_roots=[str(source)], auto_pair=False
        )
        scanned = api.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS).json()
        assert scanned["added_books"] == 5

        books = api.get("/api/v1/books", params={"library_id": library["id"], "limit": 50}).json()[
            "items"
        ]
        titles = {book["title"]: book for book in books}
        assert set(titles) == {
            "盗墓笔记",
            "番外集",
            "Disc World",
            "CD Player Manual",
            "CD2015",
        }
        tomb = titles["盗墓笔记"]
        manifest = api.get(f"/api/v1/books/{tomb['id']}/audiobook").json()
        assert len(manifest["chapters"]) == 2
        assert [file["relative_name"] for file in manifest["files"]] == [
            "z_disc1.mp3",
            "a_disc2.mp3",
        ]

        shutil.copyfile(fixture, disc2 / "02.mp3")
        rescanned = api.post(f"/api/v1/books/{tomb['id']}/rescan", headers=HEADERS)
        assert rescanned.status_code == 200
        manifest_after = api.get(f"/api/v1/books/{tomb['id']}/audiobook").json()
        assert len(manifest_after["chapters"]) == 3


def test_top_level_disc_directory_under_source_root_stays_separate(
    settings, authenticated_client, tmp_path
):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "root-discs"
    for name in ("CD1", "CD2"):
        directory = source / name
        directory.mkdir(parents=True)
        shutil.copyfile(fixture, directory / "01.mp3")
        shutil.copyfile(fixture, directory / "02.mp3")

    with authenticated_client(settings) as api:
        library = create_library(api, "Root Discs", source_roots=[str(source)], auto_pair=False)
        scanned = api.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS).json()
        assert scanned["added_books"] == 2
        books = api.get("/api/v1/books", params={"library_id": library["id"]}).json()["items"]
        assert {book["title"] for book in books} == {"CD1", "CD2"}
        for book in books:
            assert (
                api.post(f"/api/v1/books/{book['id']}/rescan", headers=HEADERS).status_code == 200
            )


@pytest.mark.parametrize("kind", ["txt", "epub"])
def test_group_targets_preserve_anchors_and_finish_before_tail(
    settings, authenticated_client, kind
):
    from io import BytesIO
    from zipfile import ZipFile

    from test_assets import image

    if kind == "txt":
        payload = "前置段\n第一季\n第一卷\n第一章\n正文\n第二卷\n卷首语\n第三季\n第三卷".encode()
        mime = "text/plain"
    else:
        pages = [
            '<img src="cover.png"/>',
            "<h1>第一季</h1>",
            "<h2>第一卷</h2>",
            "<h1>第一章</h1><p>正文</p>",
            "<h1>第二卷</h1><blockquote>卷首语</blockquote>",
            "<h1>第三季</h1>",
            "<h2>第三卷</h2>",
        ]
        buf = BytesIO()
        with ZipFile(buf, "w") as archive:
            archive.writestr("mimetype", "application/epub+zip")
            archive.writestr(
                "META-INF/container.xml",
                '<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>',
            )
            archive.writestr("cover.png", image())
            manifest = "".join(
                f'<item id="c{i}" href="{i}.xhtml" media-type="application/xhtml+xml"/>'
                for i in range(len(pages))
            )
            spine = "".join(f'<itemref idref="c{i}"/>' for i in range(len(pages)))
            archive.writestr(
                "book.opf",
                f"<package><metadata><title>Group</title></metadata><manifest>{manifest}</manifest><spine>{spine}</spine></package>",
            )
            for i, page in enumerate(pages):
                archive.writestr(f"{i}.xhtml", f"<html><body>{page}</body></html>")
        mime = "application/epub+zip"
        payload = buf.getvalue()
    with authenticated_client(settings) as api:
        lib = create_library(api, "Group")
        up = api.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": (f"group.{kind}", payload, mime)},
        )
        assert up.status_code == 201, up.text
        base = f"/api/v1/books/{up.json()['id']}"
        manifest = api.get(base + "/ebook/manifest").json()
        chapters = manifest["chapters"]
        assert [c["spine_index"] for c in chapters] == list(range(7))
        assert [c["is_group"] for c in chapters] == [False, True, True, False, False, False, False]
        assert [c["target_spine_index"] for c in chapters] == [None, 3, 3, None, None, None, None]
        assert manifest["last_readable_spine_index"] == 4
        if kind == "epub":
            assert chapters[0]["title"] == "封面"
        else:
            assert chapters[0]["level"] == 0
        assert api.get(base + "/ebook/chapters/1").json()["blocks"][0]["text"] == "第一季"
        assert (
            api.get(base + "/ebook/search", params={"q": "卷首语"}).json()["items"][0][
                "spine_index"
            ]
            == 4
        )
        for i in (0, 1):
            result = api.put(
                base + "/reading-progress",
                headers=HEADERS,
                json={
                    "session_id": "group-read-session",
                    "device_id": "reader",
                    "sequence": i + 1,
                    "base_version": i,
                    "spine_index": 4,
                    "block_index": i,
                    "char_offset": 0,
                    "completed": True,
                },
            )
            assert result.status_code == 200, result.text
            assert result.json()["completed"] == bool(i)


def test_audiobook_pause_uses_visible_checkpoint(settings, authenticated_client, tmp_path):
    import shutil

    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    source = tmp_path / "audio"
    source.mkdir()
    shutil.copyfile(fixture, source / "Story.mp3")
    with authenticated_client(settings) as client:
        library = create_library(client, "Handoff", source_roots=[str(source)])
        client.post(
            f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS
        ).raise_for_status()
        book = client.get("/api/v1/books").json()["items"][0]
        path = f"/api/v1/books/{book['id']}/listening-progress"

        def save(sequence, event):
            response = client.put(
                path,
                headers=HEADERS | {"X-Wildstring-Handoff": event},
                json={
                    "session_id": "audio-session-0001",
                    "device_id": "reader",
                    "base_version": 0,
                    "sequence": sequence,
                    "chapter_index": 0,
                    "chapter_position_ms": 500,
                    "playback_rate": 1.5,
                },
            )
            assert response.status_code == 200
            return client.get("/api/v1/playback/state").json().get("long_form")

        assert not save(1, "playing")
        pause = save(2, "paused")
        assert pause["kind"] == "audiobook" and pause["content_id"] == book["id"]
        assert pause["chapter_index"] == 0 and pause["position_ms"] == 500
        assert pause["playback_rate"] == 1.5
        assert save(3, "seek")["paused_at"] == pause["paused_at"]
        assert not save(4, "playing")
        assert save(5, "paused")
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("UPDATE book_audiobook_chapters SET hidden=1 WHERE book_id=?", (book["id"],))
        assert "long_form" not in client.get("/api/v1/playback/state").json()


def test_chapter_progress_is_personal_sparse_and_versioned(
    settings, authenticated_client, tmp_path
):
    import shutil

    root = tmp_path / "books"
    folder = root / "Chapters"
    folder.mkdir(parents=True)
    fixture = Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3"
    for n in range(3):
        shutil.copyfile(fixture, folder / f"{n + 1:02}.mp3")
    with authenticated_client(settings) as client:
        library = create_library(client, "History", source_roots=[str(root)], default_access="all")
        client.post(
            f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS
        ).raise_for_status()
        audio = client.get("/api/v1/books").json()["items"][0]
        prefix = f"/api/v1/books/{audio['id']}"
        history = prefix + "/chapter-progress"
        duration = client.get(prefix + "/audiobook").json()["chapters"][0]["duration_ms"]

        def write(chapter, position, sequence, device="phone", base=0):
            return client.put(
                prefix + "/listening-progress",
                headers=HEADERS,
                json={
                    "session_id": "chapter-session-0000-" + device,
                    "device_id": device,
                    "base_version": base,
                    "sequence": sequence,
                    "chapter_index": chapter,
                    "chapter_position_ms": position,
                },
            )

        assert client.get(history).json() == {"reading": {}, "listening": {}, "incomplete": []}
        write(0, duration, 1).raise_for_status()
        write(2, 2500, 2).raise_for_status()
        write(1, 1000, 1).raise_for_status()
        conflict = write(1, 1000, 1, "other")
        assert conflict.status_code == 409
        rows = client.get(history).json()["listening"]
        assert set(rows) == {"0", "2"} and rows["0"]["completed"]
        assert rows["2"]["position_ms"] == 2500 and not rows["2"]["completed"]
        reader, _ = listener(client, [])
        assert reader.get(history).json()["listening"] == {}
        write(2, 1100, 1, "web", 2).raise_for_status()
        assert client.get(history).json()["listening"]["2"]["position_ms"] == 1100
        client.delete(prefix + "/progress?kind=listening", headers=HEADERS).raise_for_status()
        assert not client.get(history).json()["listening"]
        upload = client.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": library["id"]},
            files={
                "file": (
                    "reader.txt",
                    "第一章\n甲乙丙丁\n第二章\n春夏秋冬\n第三章\n天南海北".encode(),
                    "text/plain",
                )
            },
        )
        upload.raise_for_status()
        book = upload.json()["id"]
        path = f"/api/v1/books/{book}"

        def read(index, offset, seq):
            client.put(
                path + "/reading-progress",
                headers=HEADERS,
                json={
                    "session_id": "chapter-session-ebook",
                    "device_id": "phone",
                    "base_version": 0,
                    "sequence": seq,
                    "spine_index": index,
                    "block_index": 1,
                    "char_offset": offset,
                },
            ).raise_for_status()

        read(0, 4, 1)
        read(2, 2, 2)
        reading = client.get(path + "/chapter-progress").json()["reading"]
        assert set(reading) == {"0", "2"} and reading["0"]["completed"]
        assert reading["2"]["char_offset"] == 2 and 0 < reading["2"]["fraction"] < 1
        assert not reading["2"]["completed"]
        read(0, 1, 3)
        assert client.get(path + "/chapter-progress").json()["reading"]["0"]["completed"]
        client.delete(path + "/progress", headers=HEADERS).raise_for_status()
        client.post(path + "/progress/complete", headers=HEADERS).raise_for_status()
        assert not client.get(path + "/chapter-progress").json()["reading"]
        write(2, 1200, 1, "legacy").raise_for_status()
    db = Database(settings.data_dir)
    with db.connect(write=True) as connection:
        connection.executescript(
            "DROP TABLE book_listening_history; DROP TABLE book_reading_history; PRAGMA user_version=78;"
        )
    db.initialize()
    with authenticated_client(settings) as client:
        migrated = client.get(history).json()
        assert migrated["incomplete"] == ["listening"]
        rows = migrated["listening"]
        assert set(rows) == {"2"} and rows["2"]["position_ms"] == 1200
        manual = client.get(path + "/chapter-progress").json()
        assert not manual["reading"] and manual["incomplete"] == ["reading"]
        write(0, 500, 2, "legacy", 1).raise_for_status()
        assert client.get(history).json()["incomplete"] == ["listening"]
        client.delete(prefix + "/progress", headers=HEADERS).raise_for_status()
        assert not client.get(history).json()["incomplete"]


def test_pdf_pages_ink_and_reading_progress(settings, authenticated_client, tmp_path):
    from io import BytesIO

    from PIL import Image

    source = tmp_path / "pdf"
    source.mkdir()
    path = source / "pages.pdf"
    sheet = Image.new("RGB", (240, 320), "white")
    sheet.paste("red", (120, 0, 240, 160))
    sheet.save(path, save_all=True, append_images=[Image.new("RGB", (400, 200), "blue")])
    with authenticated_client(settings) as owner:
        library = create_library(owner, "Pages", source_roots=[str(source)], default_access="all")
        scan = owner.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS)
        assert scan.json()["added_books"] == 1, scan.text
        book = owner.get("/api/v1/books").json()["items"][0]
        root = f"/api/v1/books/{book['id']}"
        manifest = owner.get(root + "/ebook/manifest").json()
        assert manifest["format"] == "pdf" and len(manifest["chapters"]) == 2
        pdf = root + "/ebook/pdf/" + manifest["sha256"]
        assert owner.get(pdf + "/1/page.jpg").content.startswith(b"\xff\xd8")
        assert owner.get(pdf + "/2/page.jpg").status_code == 404
        clip = pdf + "/0/detail.png?edge=6400&left=0.75&top=0.0&right=1&bottom=0.25"
        with Image.open(BytesIO(owner.get(clip).content)) as detail:
            assert detail.size == (1200, 1600)
            assert detail.getpixel((500, 500))[0] > 240
            assert detail.getpixel((500, 500))[1] < 10
        assert owner.get(clip.replace("0.75", "0")).status_code == 422
        assert owner.get(pdf + "/0/lines").json() == []
        assert owner.get(pdf + "/outline").json() == []
        assert owner.get(root + "/ebook/pdf/outdated/outline").status_code == 404
        progress = owner.put(
            root + "/reading-progress",
            headers=HEADERS,
            json={
                "session_id": "abcdefghijklmnop",
                "device_id": "tablet",
                "sequence": 1,
                "base_version": 0,
                "spine_index": 0,
                "block_index": 0,
                "char_offset": 0,
                "reading_mode": "paginated",
            },
        )
        assert progress.json()["overall_ratio"] == 0.5, progress.text
        from wildstring.books.ink_storage import encode_input_batch

        index = pdf + "/ink-pages"
        assert owner.get(index).json() == []
        assert owner.get(root + "/ebook/pdf/outdated/ink-pages").status_code == 404
        ink = pdf + "/0/ink"
        sample_inputs = encode_input_batch([(200.0, 600.0), (800.0, 0.0)], [0.4, 0.9])
        stroke = {
            "tool": "pen",
            "family": "pressure_pen",
            "color": 0x2455AB,
            "size": 2.5,
            "epsilon": 0.05,
            "opacity": 1.0,
            "inputs": sample_inputs,
        }
        body = {"version": 0, "format": "google_ink_v1", "strokes": [stroke]}
        assert owner.put(ink, json=body, headers=HEADERS).json() == {"version": 1}
        assert owner.put(ink, json=body, headers=HEADERS).status_code == 409
        assert owner.get(ink).json() == body | {"version": 1}
        with_geo = owner.get(ink + "?include_geometry=1").json()
        assert len(with_geo["strokes"][0]["points"]) == 2
        assert len(with_geo["strokes"][0]["pressures"]) == 2
        style = dict(stroke, color=0x19734A, size=1.5, opacity=0.7, family="marker")
        for invalid in [
            dict(style, size=-1),
            dict(style, color=0x1000000),
            dict(style, inputs="not-valid-base64!!!"),
            dict(style, opacity=1.1),
            dict(style, family="legacy"),
        ]:
            assert (
                owner.put(
                    ink,
                    json={"version": 1, "format": "google_ink_v1", "strokes": [invalid]},
                    headers=HEADERS,
                ).status_code
                == 422
            )
        styled = {"version": 1, "format": "google_ink_v1", "strokes": [stroke, style]}
        assert owner.put(ink, json=styled, headers=HEADERS).json() == {"version": 2}
        assert owner.get(ink).json() == styled | {"version": 2}
        reader, _ = listener(owner, [])
        assert reader.get(ink).json() == {"version": 0, "format": "google_ink_v1", "strokes": []}
        assert reader.get(index).json() == []
        assert owner.put(pdf + "/1/ink", json=body, headers=HEADERS).status_code == 200
        assert owner.get(index).json() == [
            {"page": 0, "version": 2, "count": 2},
            {"page": 1, "version": 1, "count": 1},
        ]
        # Note settings default to False and are controlled independently.
        assert owner.get("/api/v1/books/note-settings").json() == {
            "sync_recognized_notes": False,
            "allow_worker_note_processing": False,
        }
        note_url = pdf + "/0/ink-note"
        assert (
            owner.put(
                note_url,
                headers=HEADERS,
                json={"ink_version": 2, "language": "zh-Hans", "mode": "auto", "text": "赵阳初稿"},
            ).status_code
            == 403
        )
        assert owner.put(
            "/api/v1/books/note-settings",
            headers=HEADERS,
            json={"sync_recognized_notes": True, "allow_worker_note_processing": False},
        ).json() == {
            "sync_recognized_notes": True,
            "allow_worker_note_processing": False,
        }
        saved_note = owner.put(
            note_url,
            headers=HEADERS,
            json={"ink_version": 2, "language": "zh-Hans", "mode": "auto", "text": "赵阳初稿"},
        )
        assert saved_note.status_code == 200 and saved_note.json()["effective_text"] == "赵阳初稿"
        # Manual correction is preserved across subsequent auto re-recognition.
        edited = owner.put(
            note_url,
            headers=HEADERS,
            json={
                "ink_version": 2,
                "language": "zh-Hans",
                "mode": "manual",
                "text": "赵阳在水一方",
            },
        )
        assert edited.status_code == 200 and edited.json()["edited"] is True
        rerun = owner.put(
            note_url,
            headers=HEADERS,
            json={"ink_version": 2, "language": "zh-Hans", "mode": "auto", "text": "新识别结果"},
        )
        assert rerun.status_code == 200
        assert rerun.json()["recognized_text"] == "新识别结果"
        assert rerun.json()["manual_text"] == "赵阳在水一方"
        assert rerun.json()["effective_text"] == "赵阳在水一方"
        # Stale ink_version is rejected.
        assert (
            owner.put(
                note_url,
                headers=HEADERS,
                json={"ink_version": 1, "language": "zh-Hans", "mode": "auto", "text": "旧"},
            ).status_code
            == 409
        )
        # Cross-book note search is user-isolated and returns PDF ink hit.
        found = owner.get("/api/v1/books/notes/search?q=赵阳").json()
        assert len(found["items"]) == 1 and found["items"][0]["kind"] == "pdf_ink"
        assert found["items"][0]["page"] == 0 and found["semantic_available"] is False
        assert reader.get("/api/v1/books/notes/search?q=赵阳").json()["items"] == []
        # Scanned PDF has no text layer and cleanly returns empty search hits.
        assert owner.get(pdf + "/search?q=hello").json() == {"items": []}
        # Clearing ink removes its note immediately from cross-book search.
        assert (
            owner.put(
                ink,
                json={"version": 2, "format": "google_ink_v1", "strokes": []},
                headers=HEADERS,
            ).status_code
            == 200
        )
        assert owner.get(pdf + "/ink-notes").json() == {"items": []}
        assert owner.get("/api/v1/books/notes/search?q=赵阳").json()["items"] == []
        assert owner.get(index).json() == [{"page": 1, "version": 1, "count": 1}]
        assert reader.get(pdf + "/0/page.jpg").status_code == 200
        bad_inputs = encode_input_batch([(-500.0, 2000.0)])
        assert (
            owner.put(
                ink,
                json={
                    "version": 1,
                    "format": "google_ink_v1",
                    "strokes": [dict(stroke, tool="marker", inputs=bad_inputs)],
                },
                headers=HEADERS,
            ).status_code
            == 422
        )
        assert owner.get(root + "/ebook/download").content == path.read_bytes()
        for payload, expected in [(b"%PDF-broken", 422), (path.read_bytes(), 201)]:
            uploaded = owner.post(
                "/api/v1/books/upload",
                headers=HEADERS,
                files={"file": ("book.pdf", payload, "application/pdf")},
            )
            assert uploaded.status_code == expected, uploaded.text


def test_schema_87_migration_clears_legacy_ink_and_adds_note_tables():
    import sqlite3

    from wildstring.books.schema import migrate_pdf_ink_v2

    db = sqlite3.connect(":memory:", isolation_level=None)
    db.row_factory = sqlite3.Row
    db.execute("CREATE TABLE users (id TEXT PRIMARY KEY)")
    db.execute("CREATE TABLE book_ebooks (book_id TEXT PRIMARY KEY)")
    db.execute(
        "CREATE TABLE book_pdf_ink (book_id TEXT, user_id TEXT, sha256 TEXT, "
        "page INTEGER, strokes_json TEXT, version INTEGER, "
        "PRIMARY KEY(book_id, user_id, sha256, page))"
    )
    db.execute("INSERT INTO book_pdf_ink VALUES ('b1','u1','sha',0,'[{\"points\":[[0,0]]}]',1)")
    migrate_pdf_ink_v2(db)
    assert db.execute("PRAGMA user_version").fetchone()[0] == 87
    assert db.execute("SELECT COUNT(*) FROM book_pdf_ink").fetchone()[0] == 0
    cols = {r[1] for r in db.execute("PRAGMA table_info(book_pdf_ink)")}
    assert "format" in cols
    tables = {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    assert {"book_pdf_ink_notes", "user_note_settings"} <= tables


def test_cross_book_note_search_and_pdf_text_search(settings, authenticated_client, tmp_path):
    source = tmp_path / "lib"
    source.mkdir()
    (source / "novel.txt").write_text("第一章\n赵阳在书房写下笔记。", encoding="utf-8")
    with authenticated_client(settings) as owner:
        library = create_library(
            owner, "Private", source_roots=[str(source)], default_access="restricted"
        )
        owner.post(
            f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS
        ).raise_for_status()
        book = owner.get("/api/v1/books").json()["items"][0]
        owner.post(
            f"/api/v1/books/{book['id']}/annotations",
            headers=HEADERS,
            json={
                "spine_index": 0,
                "start_block_index": 0,
                "start_char_offset": 0,
                "end_block_index": 0,
                "end_char_offset": 2,
                "selected_text": "赵阳",
                "note": "关于赵阳的批注",
                "color": "amber",
            },
        ).raise_for_status()
        reader, reader_id = listener(owner, [])
        assert reader.get("/api/v1/books/notes/search?q=赵阳").json()["items"] == []
        owner.put(
            f"/api/v1/book-libraries/{library['id']}/access/{reader_id}",
            headers=HEADERS,
            json={"granted": True},
        ).raise_for_status()
        assert reader.get("/api/v1/books/notes/search?q=赵阳").json()["items"] == []
        assert len(owner.get("/api/v1/books/notes/search?q=赵阳").json()["items"]) == 1
        reader.post(
            f"/api/v1/books/{book['id']}/annotations",
            headers=HEADERS,
            json={
                "spine_index": 0,
                "start_block_index": 0,
                "start_char_offset": 0,
                "end_block_index": 0,
                "end_char_offset": 2,
                "selected_text": "赵阳",
                "note": "读者自己的笔记",
                "color": "sage",
            },
        ).raise_for_status()
        assert len(reader.get("/api/v1/books/notes/search?q=赵阳").json()["items"]) == 1
        owner.put(
            f"/api/v1/book-libraries/{library['id']}/access/{reader_id}",
            headers=HEADERS,
            json={"granted": False},
        ).raise_for_status()
        assert reader.get("/api/v1/books/notes/search?q=赵阳").json()["items"] == []

        # Minimal valid PDF containing searchable text "Hello ZhaoYang".
        stream = b"BT /F1 18 Tf 72 700 Td (Hello ZhaoYang) Tj ET"
        objs = [
            b"1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n",
            b"2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n",
            b"3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >> endobj\n",
            b"4 0 obj << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> endobj\n",
            f"5 0 obj << /Length {len(stream)} >> stream\n".encode()
            + stream
            + b"\nendstream endobj\n",
        ]
        out = bytearray(b"%PDF-1.4\n")
        offsets = [0]
        for obj in objs:
            offsets.append(len(out))
            out.extend(obj)
        xref = len(out)
        out.extend(f"xref\n0 {len(offsets)}\n0000000000 65535 f \n".encode())
        for off in offsets[1:]:
            out.extend(f"{off:010d} 00000 n \n".encode())
        out.extend(
            f"trailer << /Size {len(offsets)} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
        )
        uploaded = owner.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            files={"file": ("text.pdf", bytes(out), "application/pdf")},
        )
        assert uploaded.status_code == 201, uploaded.text
        pdf_book = uploaded.json()
        manifest = owner.get(f"/api/v1/books/{pdf_book['id']}/ebook/manifest").json()
        search_res = owner.get(
            f"/api/v1/books/{pdf_book['id']}/ebook/pdf/{manifest['sha256']}/search?q=zhaoyang"
        ).json()
        assert len(search_res["items"]) == 1
        assert search_res["items"][0]["page"] == 0
        assert search_res["items"][0]["rects"]
