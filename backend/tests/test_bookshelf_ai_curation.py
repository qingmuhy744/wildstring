"""The same bookshelf grants and state checks protect HTTP, MCP and model drafts."""

import hashlib
import json
import re
import shutil
from pathlib import Path

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient
from test_bookshelf import create_library
from test_mcp_http import rpc
from test_mcp_music import BASE, create_token, result, tool
from test_multiple_libraries import HEADERS, listener

from wildstring import agent_book_curation
from wildstring.agent_book_models import CurateBatchRequest, GenerateBookCuration
from wildstring.agent_models import Evidence
from wildstring.library import sidecar

FIXTURE = Path(__file__).parents[2] / "tests/fixtures/audio/playback.mp3"
CATALOG_URL = "https://example.com/O'Brien/books/123"
PUBLISHER_URL = "https://catalog.example.com/books/456"
ARCHIVE_ROOT = "/Volumes/Book Archive"
ARCHIVE_PATH = f"{ARCHIVE_ROOT}/作者/未发布.txt"
DRAFT_TITLE = (
    f"请整理{ARCHIVE_ROOT}下的书目。位于{ARCHIVE_ROOT}（原始资料）和"
    f"{ARCHIVE_PATH}（原始资料）。简体/繁体见 '{CATALOG_URL}'（官方）"
)
REDACTED_DRAFT_TITLE = (
    "请整理[redacted]下的书目。位于[redacted]（原始资料）和"
    f"[redacted]（原始资料）。简体/繁体见 '{CATALOG_URL}'（官方）"
)
PATH_TITLE = (
    "/books-old/作者/未发布.txt /books.2026/作者/未发布.txt 位于file:///C:/Book Archive/作者/未发布.txt "
    f"/bookshelf file://{ARCHIVE_PATH}。简体/繁体见 '{CATALOG_URL}'（官方）"
)
REDACTED_PATH_TITLE = f"[redacted] [redacted] 位于[redacted] [redacted] [redacted]。简体/繁体见 '{CATALOG_URL}'（官方）"
UNICODE_SIBLINGS = "/books备份/作者/未发布.txt file:///books备份/作者/未发布.txt"
DRAFT_PROJECTIONS = [
    pytest.param(True, DRAFT_TITLE, REDACTED_DRAFT_TITLE, id="compact"),
    pytest.param(False, DRAFT_TITLE, REDACTED_DRAFT_TITLE, id="full"),
    pytest.param("true", DRAFT_TITLE, REDACTED_DRAFT_TITLE, id="string"),
    pytest.param(True, PATH_TITLE, REDACTED_PATH_TITLE, id="compact-paths"),
    pytest.param(False, PATH_TITLE, REDACTED_PATH_TITLE, id="full-paths"),
    pytest.param(True, UNICODE_SIBLINGS, "[redacted] [redacted]", id="compact-unicode-siblings"),
    pytest.param(False, UNICODE_SIBLINGS, "[redacted] [redacted]", id="full-unicode-siblings"),
]
IMPORTED_DESCRIPTION = (
    r"科幻/悬疑 · 2026/12/12 · 3/4 · A / B. /书库/有声书/foo.txt "
    r"/Users/张/音乐/章节.txt C:\音乐\foo \\书房\共享\索引.txt "
    """"/作者 书库/作品/note.txt" '/Library 1/有声书/chapter' """
    r"""file:///Users/作者/Downloads/info.txt "file:/作者 书库/作品/info.txt" """
    r"""'~/我的 目录/文件' "C:\个人 书库\章节" '\\书房\共享 文件\索引.txt'"""
)
REDACTED_DESCRIPTION = "科幻/悬疑 · 2026/12/12 · 3/4 · A / B. " + " ".join(["[redacted]"] * 11)
BOOK_TOOLS = {
    "list_book_libraries",
    "list_books",
    "get_book_detail",
    "list_book_skipped_files",
}
SUMMARY_BOOL_ERROR = {
    "error_code": "agent_invalid_input",
    "validation_errors": [
        {"field": "summary", "type": "bool_type", "message": "Input should be a valid boolean"}
    ],
}


@pytest.fixture
def shelf(settings, authenticated_client, tmp_path):
    source = tmp_path / "physical-source"
    folder = source / "Tide Archive"
    disc = folder / "Disc 2"
    disc.mkdir(parents=True)
    for name in ("01.mp3", "02.mp3", "Disc 2/03.mp3"):
        shutil.copyfile(FIXTURE, folder / name)
    (folder / "metadata.json").write_text('{"title":"Tide Archive","author":"Old Author"}')
    (folder / "Note.txt").write_text("[b]A record of the coast.[/b]\nFor preview use only.")
    (folder / "Release.txt").write_text("Temporary information.")
    (disc / "RELEASE.TXT").write_text("Duplicate temporary information.")
    other = source / "Another"
    other.mkdir()
    shutil.copyfile(FIXTURE, other / "01.mp3")

    def hashes():
        return {
            path: hashlib.sha256(path.read_bytes()).hexdigest()
            for path in source.rglob("*")
            if path.is_file()
        }

    before = hashes()
    with authenticated_client(settings) as api:
        library = create_library(api, "Sound Archive", source_roots=[str(source)])
        scanned = api.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS)
        assert scanned.status_code == 200, scanned.text
        books = api.get("/api/v1/books").json()["items"]
        book = next(row for row in books if row["title"] == "Tide Archive")
        service = api.app.state.agent_platform
        yield api, service, library, book, source
    assert hashes() == before


def make_draft(api, book, **changes):
    return api.post(
        BASE + "/drafts",
        json={
            "kind": "book_curation",
            "title": "Review Tide Archive",
            "payload": {"book_id": book["id"], **changes},
            "evidence": [{"source": "Book", "summary": "Compare directory and chapter labels."}],
        },
        headers=HEADERS,
    )


def decision(api, draft, action="accept", **changes):
    return api.post(
        BASE + f"/drafts/{draft['id']}/{action}",
        json={"version": draft["version"], **changes},
        headers=HEADERS,
    )


def grant(api, library, user_id, granted=True):
    response = api.put(
        f"/api/v1/book-libraries/{library['id']}/access/{user_id}",
        headers=HEADERS,
        json={"granted": granted},
    )
    assert response.status_code == 200, response.text


def no_paths(value, shelf):
    raw = json.dumps(value)
    for forbidden in (
        "source_root",
        "source_path",
        "managed_root",
        "managed_path",
        str(shelf[4]),
        shelf[2]["managed_root"],
    ):
        assert forbidden not in raw


def add_redaction_roots(service, library):
    with service.database.connect(write=True) as db:
        db.executemany(
            "INSERT INTO book_library_sources(library_id,id,root) VALUES (?,?,?)",
            [
                (library["id"], "catalog", "/books"),
                (library["id"], "archive", ARCHIVE_ROOT),
                (library["id"], "windows", r"C:\Book Archive"),
            ],
        )


def test_curation_redaction_distinguishes_quoted_urls_and_adjacent_local_paths():
    sanitize = agent_book_curation.path_sanitizer(["/books"])
    assert sanitize(f"'{CATALOG_URL}','/books/作者 目录/note.txt'") == (
        f"'{CATALOG_URL}',[redacted]"
    )
    assert sanitize(f"({CATALOG_URL}); file:/Users/作者/info.txt") == (
        f"({CATALOG_URL}); [redacted]"
    )
    assert sanitize("目录 /作者，标签 科幻/悬疑 · 3/4 · A / B") == (
        "目录 [redacted]，标签 科幻/悬疑 · 3/4 · A / B"
    )
    evidence_url = CATALOG_URL + "'(附录。)/books/123."
    evidence = {"evidence": [{"url": evidence_url, "summary": 'From: "/作者 书库/简介"'}]}
    assert sanitize(evidence) == {
        "evidence": [{"url": evidence_url, "summary": "From: [redacted]"}]
    }


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        (f"请整理{ARCHIVE_ROOT}下的书目", "请整理[redacted]下的书目"),
        (f"位于{ARCHIVE_ROOT}（原始资料）", "位于[redacted]（原始资料）"),
        (f"位于{ARCHIVE_PATH}（原始资料）", "位于[redacted]（原始资料）"),
        (f"路径 {ARCHIVE_PATH}", "路径 [redacted]"),
        (f"file://{ARCHIVE_PATH}", "[redacted]"),
        (f"位于file://{ARCHIVE_ROOT}/a.txt", "位于[redacted]"),
        ("/books备份/作者/未发布.txt", "[redacted]"),
        ("file:///books备份/作者/未发布.txt", "[redacted]"),
        ("/bookshelf", "[redacted]"),
        ("/books-old/作者/未发布.txt", "[redacted]"),
        ("/books.2026/作者/未发布.txt", "[redacted]"),
        ("位于file:///C:/Book Archive/作者/未发布.txt", "位于[redacted]"),
        ("位于file:///tmp/a.txt", "位于[redacted]"),
        ("profile:/tmp/a.txt", "profile:/tmp/a.txt"),
        (CATALOG_URL, CATALOG_URL),
        ("http://example.com/O'Brien/books/123", "http://example.com/O'Brien/books/123"),
        (f"'{CATALOG_URL}'（官方）", f"'{CATALOG_URL}'（官方）"),
        (f"'{CATALOG_URL}'（见{ARCHIVE_PATH}）", f"'{CATALOG_URL}'（见[redacted]）"),
        ("简体/繁体 · 作词/作曲 · 华语流行/中国风", "简体/繁体 · 作词/作曲 · 华语流行/中国风"),
        (r"位于C:\Book Archive\作者\未发布.txt（原始资料）", "位于[redacted]（原始资料）"),
        ("位于C:/Book Archive/作者/未发布.txt（原始资料）", "位于[redacted]（原始资料）"),
    ],
)
def test_curation_redaction_in_cjk_prose(value, expected):
    sanitize = agent_book_curation.path_sanitizer(
        [f" {ARCHIVE_ROOT}/ ", "/books", " C:\\Book Archive\\ "]
    )
    assert sanitize(value) == expected


def test_curation_redaction_prefers_longest_configured_root():
    nested_root = f"{ARCHIVE_ROOT}/Author Folder"
    sanitize = agent_book_curation.path_sanitizer(
        ["", "   ", "/", "/Volumes/Book", ARCHIVE_ROOT, f" {ARCHIVE_ROOT}/ ", nested_root, "/books"]
    )
    assert sanitize(f"位于 {nested_root}/目录/文件.txt，标签 科幻/悬疑") == (
        "位于 [redacted]，标签 科幻/悬疑"
    )
    assert sanitize(f'"{nested_root}/新 目录/文件.txt" /bookshelf file://{ARCHIVE_PATH}') == (
        "[redacted] [redacted] [redacted]"
    )


def test_book_tools_http_mcp_paging_and_visibility(shelf):
    api, _, library, book, _ = shelf
    identity = book["id"]
    headers = create_token(api, ["library:read", "library:manage"])
    token = headers["Authorization"].split()[1]
    listed = rpc(api, token, "tools/list")
    names = {item["name"] for item in listed.json()["result"]["tools"]}
    assert BOOK_TOOLS <= names
    cases = {
        "list_book_libraries": {},
        "list_books": {
            "book_library_id": library["id"],
            "q": "tide",
            "format": "audiobook",
            "limit": 1,
        },
        "get_book_detail": {"book_id": identity, "chapter_offset": 1, "chapter_limit": 1},
        "list_book_skipped_files": {"book_id": identity, "limit": 1, "offset": 1},
    }
    values = {}
    for name, args in cases.items():
        value = result(api, headers, name, args)
        response = rpc(api, token, "tools/call", {"name": name, "arguments": args})
        assert response.status_code == 200, response.text
        assert response.json()["result"]["structuredContent"]["result"] == value
        no_paths(value, shelf)
        values[name] = value

    assert values["list_book_libraries"]["items"][0]["book_count"] == 2
    assert values["list_books"]["items"][0]["id"] == identity
    detail = values["get_book_detail"]
    assert re.fullmatch(r"[a-f0-9]{64}", detail["state_digest"])
    assert detail["chapters_total"] == 3 and detail["has_more_chapters"]
    assert [chapter["chapter_index"] for chapter in detail["chapters"]] == [1]
    assert detail["can_manage_skipped"] and detail["skipped_files"]
    assert len(values["list_book_skipped_files"]["items"]) == 1
    second = result(api, headers, "get_book_detail", {"book_id": identity, "chapter_limit": 2})
    assert second["state_digest"] == detail["state_digest"]
    invalid = tool(api, headers, "get_book_detail", {"book_id": identity, "chapter_limit": 201})
    assert invalid.status_code == 422

    member, user_id = listener(api, [])
    with member:
        empty = result(member, HEADERS, "list_book_libraries")
        denied = tool(member, HEADERS, "get_book_detail", {"book_id": identity})
        prohibited = tool(member, HEADERS, "list_book_skipped_files", {"book_id": identity})
        assert empty["total"] == 0 and denied.status_code == 404 and prohibited.status_code == 403
        grant(api, library, user_id)
        detail = result(member, HEADERS, "get_book_detail", {"book_id": identity})
        assert detail["skipped_files"] == [] and not detail["can_manage_skipped"]
        listed = result(member, HEADERS, "list_books")
        assert all("pending_skipped_count" not in item for item in listed["items"])


def test_curate_atomic_metadata_chapters_files_and_idempotency(shelf):
    api, service, library, book, _ = shelf
    detail = result(api, HEADERS, "get_book_detail", {"book_id": book["id"]})
    notes = {Path(item["relative_path"]).name: item["id"] for item in detail["skipped_files"]}
    created = make_draft(
        api,
        book,
        state_digest=detail["state_digest"],
        metadata={"title": "Tidal History"},
        chapters=[
            {
                "chapter_index": 1,
                "title": "Intermission",
                "section_title": "Volume I",
                "hidden": True,
            }
        ],
        skipped_files=[
            {"item_id": notes["Note.txt"], "action": "absorb_description"},
            {"item_id": notes["Release.txt"], "action": "ignore", "add_pattern": "Release.txt"},
        ],
    )
    assert created.status_code == 200, created.text
    draft = created.json()
    no_paths(draft, shelf)
    assert draft["before"]["metadata"] == {"title": book["title"], "description": None}
    assert draft["before"]["chapters"][0]["hidden"] is False
    assert draft["payload"]["skipped_files"][0]["description"] == "A record of the coast."
    assert draft["status"] == "pending"
    unapproved = decision(api, draft, "apply", idempotency_key="book-manual")
    unpreviewed = decision(api, draft, "accept", idempotency_key="book-manual")
    unpreviewed_approve = decision(api, draft, "approve")
    assert unapproved.json()["detail"] == "draft_approval_required"
    assert (
        unpreviewed.json()["detail"]
        == unpreviewed_approve.json()["detail"]
        == "draft_preview_required"
    )
    args = {"idempotency_key": "book-manual", "preview_digest": draft["preview_digest"]}
    accepted = decision(api, draft, **args)
    assert accepted.status_code == 200, accepted.text
    applied = accepted.json()
    assert applied["status"] == "applied" and applied["result"]["book_id"] == book["id"]
    replay = decision(api, draft, **args)
    assert replay.json() == applied
    with service.database.connect() as db:
        record = db.execute("SELECT * FROM books WHERE id=?", (book["id"],)).fetchone()
        assert record["sort_title"] == "tidal history"
        assert record["metadata_version"] == book["metadata_version"] + 1
        assert json.loads(record["locked_fields_json"]) == ["description", "title"]
        assert json.loads(record["overrides_json"])["description"] == "A record of the coast."
        patterns = db.execute(
            "SELECT ignore_patterns_json FROM book_libraries WHERE id=?", (library["id"],)
        ).fetchone()[0]
        assert json.loads(patterns) == ["Release.txt"]
        audit = db.execute(
            "SELECT object_id FROM agent_audit WHERE draft_id=?", (draft["id"],)
        ).fetchall()
        assert [row[0] for row in audit] == [book["id"]]
    states = result(
        api, HEADERS, "list_book_skipped_files", {"book_id": book["id"], "status": "all"}
    )
    assert sorted(item["status"] for item in states["items"]) == [
        "absorbed_description",
        "ignored",
        "ignored",
    ]
    manifest = json.loads(
        (
            Path(library["managed_root"]) / record["managed_dir"] / ".wildstring/manifest.json"
        ).read_text()
    )
    assert manifest["title"] == "Tidal History"
    chapter = manifest["audiobook"]["chapters"][1]
    assert (
        chapter["title"] == "Intermission"
        and chapter["hidden"]
        and chapter["section_title"] == "Volume I"
    )


def test_conflicts_invalid_requests_and_sidecar_rollback(shelf, monkeypatch):
    api, service, library, book, _ = shelf
    detail = result(api, HEADERS, "get_book_detail", {"book_id": book["id"]})
    first, second, *_ = detail["skipped_files"]
    absorb = {"item_id": first["id"], "action": "absorb_description", "description": "Evidence"}
    for invalid in (
        {},
        {"metadata": {}},
        {"metadata": {"title": None}},
        {"metadata": {"title": " "}},
        {"metadata": {"description": None}, "skipped_files": [absorb]},
        {"skipped_files": [absorb, absorb | {"item_id": second["id"]}]},
        {"skipped_files": [absorb, absorb]},
        {"chapters": [{"chapter_index": 0, "hidden": True}] * 2},
        {"skipped_files": [{"item_id": first["id"], "action": "import_ebook"}]},
    ):
        response = make_draft(api, book, **invalid)
        assert response.status_code == 422, response.text
    missing = make_draft(api, book, chapters=[{"chapter_index": 999, "hidden": True}])
    assert missing.status_code == 404
    stale = make_draft(api, book, state_digest="0" * 64, metadata={"title": "Stale"})
    assert stale.status_code == 409 and stale.json()["detail"] == "book_curation_conflict"

    pending = make_draft(api, book, metadata={"title": "Stale"}).json()
    changed = api.patch(
        f"/api/v1/books/{book['id']}/audiobook/chapters/batch",
        json={"items": [{"chapter_index": 0, "title": "Manual rename"}]},
        headers=HEADERS,
    )
    assert changed.status_code == 200, changed.text
    conflict = decision(
        api, pending, preview_digest=pending["preview_digest"], idempotency_key="stale-key"
    )
    assert conflict.status_code == 409 and conflict.json()["detail"] == "book_curation_conflict"

    pending = make_draft(
        api, book, metadata={"title": "Cannot export"}, skipped_files=[absorb]
    ).json()
    files = {
        path: path.read_bytes() for path in Path(library["managed_root"]).rglob("manifest.json")
    }
    assert files
    with monkeypatch.context() as patch:
        patch.setattr(sidecar, "MAX_MANIFEST", 1)
        rejected = decision(
            api, pending, preview_digest=pending["preview_digest"], idempotency_key="rollback"
        )
    assert rejected.status_code == 422 and rejected.json()["detail"] == "sidecar_manifest_too_large"
    current = result(api, HEADERS, "get_book_detail", {"book_id": book["id"]})
    assert current["book"]["title"] == book["title"]
    assert any(item["id"] == first["id"] for item in current["skipped_files"])
    assert {path: path.read_bytes() for path in files} == files
    response = api.get(BASE + f"/drafts/{pending['id']}")
    assert response.json()["status"] == "pending"
    with service.database.connect(write=True) as db:
        db.execute(
            "UPDATE book_libraries SET storage_backend='gdrive' WHERE id=?", (library["id"],)
        )
    remote = make_draft(api, book, skipped_files=[absorb])
    assert remote.status_code == 409 and remote.json()["detail"] == "remote_storage_local_operation"


@pytest.mark.parametrize("profile", ["librarian", "editor", "listener"])
def test_role_permissions_independent_of_music_grants(shelf, profile):
    api, service, library, book, _ = shelf
    member, user_id = listener(api, [], profile=profile)
    with member:
        grant(api, library, user_id)
        detail = result(member, HEADERS, "get_book_detail", {"book_id": book["id"]})
        listing = member.get(BASE + "/tools").json()
        assert ("list_book_skipped_files" in {tool["name"] for tool in listing["tools"]}) == (
            profile == "librarian"
        )
        policy = member.get(BASE + "/application-policy").json()
        assert ("book_curation" in policy["allowed_kinds"]) == (profile != "listener")
        created = make_draft(member, book, metadata={"title": "Reviewed by member"})
        if profile == "listener":
            assert created.status_code == 403
            # Simulate a listener who created a draft before being demoted.
            created = make_draft(api, book, metadata={"title": "Reviewed by member"})
            draft = created.json()
            with service.database.connect(write=True) as db:
                db.execute("UPDATE agent_drafts SET user_id=? WHERE id=?", (user_id, draft["id"]))
            denied = decision(
                member,
                draft,
                preview_digest=draft["preview_digest"],
                idempotency_key="demoted-user",
            )
            assert denied.status_code == 403
            return
        assert created.status_code == 200, created.text
        draft = created.json()
        assert [d["id"] for d in member.get(BASE + "/drafts").json()["items"]] == [draft["id"]]
        cannot_read = api.get(BASE + f"/drafts/{draft['id']}")
        assert cannot_read.status_code == 404
        if profile == "editor":
            skipped = result(api, HEADERS, "list_book_skipped_files", {"book_id": book["id"]})[
                "items"
            ][0]
            denied = make_draft(
                member, book, skipped_files=[{"item_id": skipped["id"], "action": "ignore"}]
            )
            assert denied.status_code == 403 and detail["skipped_files"] == []
        else:
            token = create_token(member, ["library:read", "library:manage", "drafts:write"])
            allowed = result(member, token, "list_book_skipped_files", {"book_id": book["id"]})
            assert allowed["items"]
            denied = tool(member, token, "list_intake_items")
            assert denied.status_code == 403
            mcp = rpc(
                member,
                token["Authorization"].split()[1],
                "tools/call",
                {"name": "get_draft", "arguments": {"draft_id": draft["id"]}},
            )
            assert mcp.json()["result"]["structuredContent"]["result"]["id"] == draft["id"]
        grant(api, library, user_id, False)
        denied = decision(
            member, draft, preview_digest=draft["preview_digest"], idempotency_key="member-apply"
        )
        assert denied.status_code == 404
        grant(api, library, user_id)
        approved = decision(member, draft, "approve", preview_digest=draft["preview_digest"])
        assert approved.status_code == 200, approved.text
        applied = decision(member, draft, "apply", idempotency_key="member-apply")
        assert applied.status_code == 200, applied.text


def test_book_draft_stays_visible_when_switching_music_libraries(shelf, tmp_path):
    api, _, _, book, _ = shelf
    music_source = tmp_path / "music-source"
    music_source.mkdir()
    response = api.post(
        "/api/v1/libraries",
        headers=HEADERS,
        json={"name": "Extra music", "source_roots": [str(music_source)]},
    )
    assert response.status_code == 201, response.text
    selected = HEADERS | {"X-Wildstring-Library": response.json()["id"]}
    music = api.post(
        BASE + "/drafts",
        headers=HEADERS,
        json={"kind": "playlist", "title": "Music", "payload": {"name": "Music", "track_ids": []}},
    )
    assert music.status_code == 200, music.text
    created = make_draft(api, book, metadata={"title": "Retitled"})
    assert created.status_code == 200, created.text
    identity = created.json()["id"]
    listed = api.get(BASE + "/drafts", headers=selected)
    assert listed.status_code == 200, listed.text
    assert identity in {draft["id"] for draft in listed.json()["items"]}
    read = api.get(BASE + f"/drafts/{identity}", headers=selected)
    assert read.status_code == 200, read.text


@pytest.mark.parametrize(("summary", "title", "redacted_title"), DRAFT_PROJECTIONS)
def test_model_tool_loop_is_single_book_session_and_manual(shelf, summary, title, redacted_title):
    api, service, library, book, source = shelf
    add_redaction_roots(service, library)
    seeded = api.patch(
        f"/api/v1/books/{book['id']}/metadata",
        json={"description": f"{IMPORTED_DESCRIPTION} {PUBLISHER_URL} {title}"},
        headers=HEADERS,
    )
    assert seeded.status_code == 200, seeded.text
    configured = api.post(
        BASE + "/connections",
        headers=HEADERS,
        json={"name": "Synthetic", "base_url": "https://model.example/v1", "model": "test-model"},
    )
    assert configured.status_code == 200, configured.text
    connection_id = configured.json()["id"]
    policy = api.put(
        BASE + "/application-policy",
        headers=HEADERS,
        json={
            "version": 1,
            "mode": "automatic",
            "kinds": ["book_curation"],
        },
    )
    assert policy.status_code == 200, policy.text
    url = BASE + f"/books/{book['id']}/curation-draft"
    payload = {"connection_id": connection_id, "locale": "en"}

    def model_call(name, arguments):
        return {
            "tool_calls": [
                {
                    "id": name,
                    "type": "function",
                    "function": {
                        "name": name,
                        "arguments": json.dumps(arguments),
                    },
                }
            ]
        }

    def transport(_url, *, payload, **_kwargs):
        assert {entry["function"]["name"] for entry in payload["tools"]} == {
            "get_book_detail",
            "create_draft",
            "list_book_skipped_files",
        }
        messages = payload["messages"]
        last = messages[-1]
        if last["role"] == "user":
            message = model_call("get_book_detail", {"book_id": book["id"]})
        elif last["tool_call_id"] == "get_book_detail":
            no_paths(last, shelf)
            detail = json.loads(last["content"])
            assert detail["book"]["description"] == (
                f"{REDACTED_DESCRIPTION} {PUBLISHER_URL} {redacted_title}"
            )
            message = model_call(
                "create_draft",
                {
                    "kind": "book_curation",
                    "title": title,
                    "evidence": [
                        {
                            "source": "Book",
                            "summary": f"From {ARCHIVE_PATH}",
                            "url": CATALOG_URL,
                        }
                    ],
                    "summary": summary,
                    "payload": {
                        "book_id": book["id"],
                        "state_digest": detail["state_digest"],
                        "metadata": {"description": f"AI reviewed {source}/draft.txt"},
                    },
                },
            )
        else:
            feedback = json.loads(last["content"])
            if isinstance(summary, bool):
                assert feedback["status"] == "pending"
                assert feedback["kind"] == "book_curation"
                assert feedback["preview_digest"]
                assert ("payload" in feedback) is (not summary)
                assert ("before" in feedback) is (not summary)
                no_paths(feedback, shelf)
                assert feedback["title"] == redacted_title
                if not summary:
                    assert feedback["payload"]["book_id"] == book["id"]
                    assert feedback["payload"]["metadata"]["description"].startswith("AI reviewed ")
                    assert feedback["before"]["metadata"]["description"] == (
                        f"{REDACTED_DESCRIPTION} {PUBLISHER_URL} {redacted_title}"
                    )
                    assert feedback["evidence"][0]["summary"] == "From [redacted]"
                    assert feedback["evidence"][0]["url"] == CATALOG_URL
                message = {"content": "Draft ready for review."}
            else:
                assert feedback == SUMMARY_BOOL_ERROR
                message = {"content": "The draft needs a boolean summary option."}
        return {"choices": [{"message": message}]}

    service.transport = transport
    response = api.post(url, json=payload, headers=HEADERS)
    assert response.status_code == 200, response.text
    run = response.json()
    assert run["tool_calls"] == 2 and run["trace_id"]
    if isinstance(summary, bool):
        assert run["draft"]["status"] == "pending"
    else:
        assert run["draft"] is None
    service.transport = lambda *_, **__: {
        "choices": [{"message": {"content": "No changes needed."}}]
    }
    response = api.post(url, json=payload, headers=HEADERS)
    assert response.status_code == 200 and response.json()["draft"] is None
    assert response.json()["summary"] == "No changes needed."
    missing_client = api.post(url, json=payload)
    assert missing_client.status_code == 403
    token = create_token(api, ["library:read", "drafts:write"])
    with TestClient(api.app) as external:
        bearer = external.post(url, json=payload, headers=HEADERS | token)
    assert bearer.status_code == 401
    member, _ = listener(api, [])
    with member:
        prohibited = member.post(url, headers=HEADERS, json=payload)
    assert prohibited.status_code == 403
    disabled = api.patch(
        BASE + f"/connections/{connection_id}",
        headers=HEADERS,
        json={
            "name": "Synthetic",
            "base_url": "https://model.example/v1",
            "model": "test-model",
            "enabled": False,
            "version": configured.json()["version"],
        },
    )
    assert disabled.status_code == 200, disabled.text
    failure = api.post(url, json=payload, headers=HEADERS)
    assert failure.status_code == 403 and failure.json()["detail"] == "ai_connection_disabled"


@pytest.mark.parametrize("kind", ["book_curation", "book_curation_batch"])
def test_curation_idempotent_retry_rejects_retargeted_draft(shelf, monkeypatch, kind):
    api, service, library, book, _ = shelf
    other = next(
        item for item in api.get("/api/v1/books").json()["items"] if item["id"] != book["id"]
    )
    actor = service.current_actor(api.get("/api/v1/auth/status").json()["user"]["id"])
    monkeypatch.setattr(service, "connection_for", lambda *_: {})
    trace_id = "retargeted-draft"
    job = {"library_id": library["id"], "job_id": trace_id, "trace_id": trace_id}

    def model_loop(current, *_args, tool_dispatch, **_kwargs):
        detail = tool_dispatch(current, "get_book_detail", {"book_id": book["id"]})
        item = {
            "book_id": book["id"],
            "state_digest": detail["state_digest"],
            "metadata": {"title": "First title"},
        }
        original = {
            "title": "Original",
            "kind": kind,
            "idempotency_key": "retargeted-draft",
            "payload": {"items": [item]} if kind == "book_curation_batch" else item,
        }
        created = api.post(BASE + "/drafts", json=original, headers=HEADERS)
        assert created.status_code == 200, created.text
        existing = created.json()
        changed = {"book_id": other["id"], "metadata": {"title": "Other title"}}
        edited = api.patch(
            BASE + f"/drafts/{existing['id']}",
            headers=HEADERS,
            json={
                "version": existing["version"],
                "payload": {"items": [changed]} if kind == "book_curation_batch" else changed,
            },
        )
        assert edited.status_code == 200, edited.text
        with pytest.raises(HTTPException, match="book_curation_conflict") as exc:
            tool_dispatch(current, "create_draft", original | {"summary": False})
        assert exc.value.status_code == 409
        return {"content": "No draft in scope", "tool_calls": 2}

    monkeypatch.setattr(service, "model_loop", model_loop)
    if kind == "book_curation":
        outcome = agent_book_curation.generate(
            service, actor, book["id"], GenerateBookCuration(connection_id="synthetic"), trace_id
        )
        assert outcome["draft"] is None
    else:
        body = CurateBatchRequest(mode="selection", book_ids=[book["id"]])
        service.book_curation_jobs[trace_id] = actor.user_id, job
        agent_book_curation._run_batch(service, actor, body, {}, job, [{"book_id": book["id"]}], {})
        assert job["status"] == "completed"
        assert job["draft_ids"] == []


def test_single_book_cached_retry_checks_revoked_library_grant(shelf, monkeypatch):
    api, service, library, book, _ = shelf
    member, user_id = listener(api, [], profile="editor")
    with member:
        grant(api, library, user_id)
        actor = service.current_actor(user_id)
        monkeypatch.setattr(service, "connection_for", lambda *_: {})

        def model_loop(current, *_args, tool_dispatch, **_kwargs):
            detail = tool_dispatch(current, "get_book_detail", {"book_id": book["id"]})
            proposal = {
                "title": "Original",
                "kind": "book_curation",
                "payload": {
                    "book_id": book["id"],
                    "state_digest": detail["state_digest"],
                    "metadata": {"title": "Proposed title"},
                },
            }
            assert tool_dispatch(current, "create_draft", proposal)["status"] == "pending"
            grant(api, library, user_id, False)
            with pytest.raises(HTTPException, match="draft_not_found") as exc:
                tool_dispatch(
                    service.refresh_actor(current), "create_draft", proposal | {"summary": False}
                )
            assert exc.value.status_code == 404
            return {"content": "Access revoked", "tool_calls": 3}

        monkeypatch.setattr(service, "model_loop", model_loop)
        with pytest.raises(HTTPException, match="draft_not_found") as exc:
            agent_book_curation.generate(
                service,
                actor,
                book["id"],
                GenerateBookCuration(connection_id="synthetic"),
                "revoked",
            )
        assert exc.value.status_code == 404


@pytest.mark.parametrize("batch", [False, True], ids=["single", "batch"])
def test_cached_draft_hides_skipped_preview_after_librarian_downgrade(shelf, monkeypatch, batch):
    api, service, library, book, _ = shelf
    member, user_id = listener(api, [], profile="librarian")
    grant(api, library, user_id)
    actor = service.current_actor(user_id)
    monkeypatch.setattr(service, "connection_for", lambda *_: {})
    job = {"library_id": library["id"], "job_id": "downgrade", "trace_id": "downgrade"}

    def skipped_item(draft, field):
        section = draft[field]
        item = section["items"][0] if batch else section
        return item["skipped_files"][0]

    def assert_preview_hidden(draft):
        assert "cleaned_preview" not in skipped_item(draft, "before")
        assert "description" not in skipped_item(draft, "payload")
        assert "A record of the coast." not in json.dumps(draft)

    def model_loop(current, *_args, tool_dispatch, **_kwargs):
        detail = tool_dispatch(current, "get_book_detail", {"book_id": book["id"]})
        skipped = next(
            file for file in detail["skipped_files"] if file["relative_path"].endswith("Note.txt")
        )
        item = {
            "book_id": book["id"],
            "state_digest": detail["state_digest"],
            "skipped_files": [{"item_id": skipped["id"], "action": "absorb_description"}],
        }
        proposal = {
            "title": "Absorb reviewed note",
            "kind": "book_curation_batch" if batch else "book_curation",
            "payload": {"items": [item]} if batch else item,
            "idempotency_key": "downgrade-test",
            "summary": False,
        }
        first = tool_dispatch(current, "create_draft", proposal)
        assert skipped_item(first, "before")["cleaned_preview"] == "A record of the coast."
        assert skipped_item(first, "payload")["description"] == "A record of the coast."
        with service.database.connect(write=True) as db:
            db.execute("UPDATE users SET profile='editor' WHERE id=?", (user_id,))
        current = service.refresh_actor(current)
        detail = tool_dispatch(current, "get_book_detail", {"book_id": book["id"]})
        assert detail["skipped_files"] == []
        retried = tool_dispatch(current, "create_draft", proposal)
        assert retried["id"] == first["id"]
        assert retried["preview_digest"] == first["preview_digest"]
        assert skipped_item(retried, "before")["id"] == skipped["id"]
        assert skipped_item(retried, "payload")["item_id"] == skipped["id"]
        assert_preview_hidden(retried)
        return {"content": "Ready", "tool_calls": 4}

    monkeypatch.setattr(service, "model_loop", model_loop)
    with member:
        if batch:
            service.book_curation_jobs[job["job_id"]] = actor.user_id, job
            body = CurateBatchRequest(mode="selection", book_ids=[book["id"]])
            agent_book_curation._run_batch(
                service, actor, body, {}, job, [{"book_id": book["id"]}], {}
            )
            assert job["status"] == "completed", job
            identity = job["draft_ids"][0]
        else:
            response = agent_book_curation.generate(
                service,
                actor,
                book["id"],
                GenerateBookCuration(connection_id="synthetic"),
                "downgrade",
            )
            assert_preview_hidden(response["draft"])
            identity = response["draft"]["id"]
        read = member.get(BASE + f"/drafts/{identity}", headers=HEADERS)
        assert read.status_code == 200, read.text
        draft = read.json()
        assert_preview_hidden(draft)
        approval = {"preview_digest": draft["preview_digest"]}
        denied = decision(member, draft, "approve", **approval)
        assert denied.status_code == 403, denied.text
        assert denied.json() == {"detail": "permission_required"}
        assert member.get(BASE + f"/drafts/{identity}").json()["status"] == "pending"

        with service.database.connect(write=True) as db:
            db.execute("UPDATE users SET profile='librarian' WHERE id=?", (user_id,))
        approved = decision(member, draft, "approve", **approval)
        assert approved.status_code == 200, approved.text
        assert approved.json()["status"] == "approved"

        with service.database.connect(write=True) as db:
            db.execute("UPDATE users SET profile='editor' WHERE id=?", (user_id,))
        rejected = decision(member, draft, "reject")
        assert rejected.status_code == 200, rejected.text
        assert rejected.json()["status"] == "rejected"


@pytest.mark.parametrize("url", ["", "  \t\n"])
def test_blank_draft_evidence_url_is_omitted(url):
    assert Evidence(source="Catalog", summary="Title", url=url).url is None


def test_chat_corrects_book_draft_from_field_errors(shelf):
    api, service, _, book, source = shelf
    connection = api.post(
        BASE + "/connections",
        headers=HEADERS,
        json={"name": "Synthetic", "base_url": "https://model.example/v1", "model": "test"},
    ).json()
    chat = api.post(
        BASE + "/conversations", headers=HEADERS, json={"connection_id": connection["id"]}
    ).json()
    other = next(row for row in api.get("/api/v1/books").json()["items"] if row["id"] != book["id"])
    requested_book_ids = []

    def transport(_url, *, payload, **_kwargs):
        messages = payload["messages"]
        assert "同一轮并行调用多个 create_draft" in messages[0]["content"]
        last = messages[-2] if payload["tool_choice"] == "none" else messages[-1]
        if last["role"] == "tool":
            feedback = json.loads(last["content"])
            if "id" in feedback:
                assert payload["tool_choice"] == "none"
                assert all("id" in json.loads(message["content"]) for message in messages[-3:-1])
                return {"choices": [{"message": {"content": "两份草案已创建，等待确认。"}}]}
            assert feedback == {
                "error_code": "agent_invalid_input",
                "validation_errors": [
                    {
                        "field": "metadata.unknown_key",
                        "type": "extra_forbidden",
                        "message": "Extra inputs are not permitted",
                    }
                ],
            }
            assert str(source) not in last["content"]
        book_ids = [book["id"], other["id"]] if requested_book_ids else [book["id"]]
        calls = []
        for book_id in book_ids:
            metadata = {"title": "AI reviewed"}
            if not requested_book_ids:
                metadata["unknown_key"] = str(source)
            arguments = {
                "kind": "book_curation",
                "title": "AI proposal",
                "payload": {
                    "book_id": book_id,
                    "metadata": metadata,
                    "chapters": None,
                    "skipped_files": None,
                },
            }
            requested_book_ids.append(book_id)
            calls.append(
                {
                    "id": f"draft-{len(requested_book_ids)}",
                    "function": {
                        "name": "create_draft",
                        "arguments": json.dumps(arguments),
                    },
                }
            )
        return {"choices": [{"message": {"tool_calls": calls}}]}

    service.transport = transport
    response = api.post(
        BASE + f"/conversations/{chat['id']}/messages",
        headers=HEADERS,
        json={"content": "整理这两本书", "max_calls": 3},
    )
    assert response.status_code == 200, response.text
    run = response.json()["runs"][0]
    assert run["status"] == "succeeded" and run["tool_calls"] == 3
    assert len(run["draft_ids"]) == 2
    rejected = make_draft(api, book, skipped_files=str(source))
    assert rejected.status_code == 422
    assert rejected.json() == {"detail": "agent_invalid_input"}


def test_apply_book_curation_draft_retires_stale_same_book_drafts(shelf):
    api, _, _, book, _ = shelf
    books = api.get("/api/v1/books").json()["items"]
    other = next(row for row in books if row["id"] != book["id"])

    standalone = make_draft(api, book, metadata={"title": "Clean Standalone Title"}).json()
    applied_standalone = decision(
        api, standalone, preview_digest=standalone["preview_digest"], idempotency_key="single-clean"
    )
    assert applied_standalone.status_code == 200, applied_standalone.text
    assert "superseded_draft_ids" not in (applied_standalone.json()["result"] or {})

    refreshed_book = api.get(f"/api/v1/books/{book['id']}").json()
    older = make_draft(api, refreshed_book, metadata={"title": "Stale First Title"}).json()
    newer = make_draft(api, refreshed_book, metadata={"title": "Applied Second Title"}).json()
    unrelated = make_draft(api, other, metadata={"title": "Unrelated Book Draft"}).json()

    notices_before = api.get(BASE + "/notifications").json()["items"]
    older_notice = next(
        item
        for item in notices_before
        if item["draft_id"] == older["id"] and item["event_type"] == "draft.pending"
    )
    assert older_notice["read_at"] is None

    applied = decision(
        api, newer, preview_digest=newer["preview_digest"], idempotency_key="supersede-apply"
    )
    assert applied.status_code == 200, applied.text
    assert applied.json()["result"]["superseded_draft_ids"] == [older["id"]]

    older_after = api.get(f"{BASE}/drafts/{older['id']}").json()
    assert older_after["status"] == "rejected"
    assert older_after["result"] == {
        "superseded_by": newer["id"],
        "reason": "book_state_changed",
    }

    unrelated_after = api.get(f"{BASE}/drafts/{unrelated['id']}").json()
    assert unrelated_after["status"] == "pending"

    notices_after = api.get(BASE + "/notifications").json()["items"]
    assert (
        next(item for item in notices_after if item["id"] == older_notice["id"])["read_at"]
        is not None
    )

    manual_edit = api.patch(
        f"/api/v1/books/{other['id']}/metadata",
        headers=HEADERS,
        json={"title": "Manual Change"},
    )
    assert manual_edit.status_code == 200, manual_edit.text
    conflict = decision(
        api,
        unrelated,
        preview_digest=unrelated["preview_digest"],
        idempotency_key="manual-conflict",
    )
    assert conflict.status_code == 409 and conflict.json()["detail"] == "book_curation_conflict"


def batch_draft(api, *books):
    response = api.post(
        BASE + "/drafts",
        headers=HEADERS,
        json={
            "kind": "book_curation_batch",
            "title": "Align series",
            "payload": {
                "items": [
                    {"book_id": book["id"], "metadata": {"series_name": "Coastal Series"}}
                    for book in books
                ],
            },
        },
    )
    assert response.status_code == 200, response.text
    return response.json()


def test_batch_atomic_apply_and_stale_review(shelf, monkeypatch):
    from contextlib import contextmanager

    from wildstring.books.service import Books

    api, service, library, book, _ = shelf
    other_library = create_library(api, "Second archive")
    with service.database.connect(write=True) as db:
        other = dict(db.execute("SELECT id FROM books WHERE id!=?", (book["id"],)).fetchone())
        db.execute("UPDATE books SET library_id=? WHERE id=?", (other_library["id"], other["id"]))
        db.execute(
            "UPDATE book_libraries SET storage_backend='gdrive' WHERE id=?", (other_library["id"],)
        )
    assert (
        api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={
                "version": 1,
                "mode": "automatic",
                "kinds": ["book_curation"],
            },
        ).status_code
        == 200
    )
    stale = batch_draft(api, book, other)
    assert stale["status"] == "pending"
    locked = []
    write = Books.write

    @contextmanager
    def record_lock(self, library_id, *args, **kwargs):
        if kwargs.get("operation") == "book_curation_batch":
            locked.append(library_id)
        with write(self, library_id, *args, **kwargs):
            yield

    monkeypatch.setattr(Books, "write", record_lock)
    with service.database.connect(write=True) as db:
        db.execute("UPDATE books SET title='Stale state' WHERE id=?", (other["id"],))
    conflict = decision(
        api, stale, preview_digest=stale["preview_digest"], idempotency_key="stale-batch"
    )
    assert conflict.status_code == 409 and conflict.json()["detail"] == "book_curation_conflict"
    assert locked == sorted([library["id"], other_library["id"]])
    assert api.get(f"/api/v1/books/{book['id']}").json()["series_name"] is None
    assert (
        api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={
                "version": 2,
                "mode": "manual",
                "kinds": ["book_curation"],
            },
        ).status_code
        == 200
    )
    single = make_draft(api, book, metadata={"title": "Stale single"}).json()
    pending = batch_draft(api, other, book)
    applied = decision(
        api, pending, preview_digest=pending["preview_digest"], idempotency_key="apply-batch"
    )
    assert applied.status_code == 200, applied.text
    outcome = applied.json()["result"]
    assert outcome["book_ids"] == [other["id"], book["id"]]
    assert set(outcome["superseded_draft_ids"]) == {single["id"], stale["id"]}
    with service.database.connect() as db:
        assert {
            row[0]
            for row in db.execute(
                "SELECT object_id FROM agent_audit WHERE draft_id=?", (pending["id"],)
            )
        } == set(outcome["book_ids"])
    notices = api.get(BASE + "/notifications").json()["items"]
    archived = [row for row in notices if row["draft_id"] in {single["id"], stale["id"]}]
    assert len(archived) == 2 and all(row["read_at"] is not None for row in archived)


def test_batch_notifications_require_all_book_libraries(shelf):
    api, service, library, book, _ = shelf
    second = create_library(api, "Second archive")
    with service.database.connect(write=True) as db:
        other = dict(db.execute("SELECT id FROM books WHERE id!=?", (book["id"],)).fetchone())
        db.execute("UPDATE books SET library_id=? WHERE id=?", (second["id"], other["id"]))
    member, user_id = listener(api, [], profile="editor")
    with member:
        for target in (library, second):
            grant(api, target, user_id)
        local = batch_draft(member, book)
        across = batch_draft(member, book, other)

        def visible():
            return {
                item["draft_id"] for item in member.get(BASE + "/notifications").json()["items"]
            }

        assert {local["id"], across["id"]} <= visible()
        grant(api, second, user_id, False)
        assert local["id"] in visible() and across["id"] not in visible()
        grant(api, library, user_id, False)
        assert local["id"] not in visible()


def test_book_curation_drafts_require_all_book_libraries(shelf):
    api, service, library, book, _ = shelf
    second = create_library(api, "Second archive")
    with service.database.connect(write=True) as db:
        other = dict(db.execute("SELECT id FROM books WHERE id!=?", (book["id"],)).fetchone())
        db.execute("UPDATE books SET library_id=? WHERE id=?", (second["id"], other["id"]))
    member, user_id = listener(api, [], profile="editor")
    with member:
        for target in (library, second):
            grant(api, target, user_id)
        single = make_draft(member, book, metadata={"title": "Single library curation"}).json()
        across = batch_draft(member, book, other)
        token = create_token(member, ["library:read", "drafts:write"])
        bearer = token["Authorization"].split()[1]

        def rest_ids():
            listing = member.get(BASE + "/drafts").json()
            assert listing["total"] == len(listing["items"])
            return {item["id"] for item in listing["items"]}

        def mcp_ids():
            res = rpc(
                member,
                bearer,
                "tools/call",
                {"name": "list_drafts", "arguments": {"limit": 50}},
            )
            return {
                item["id"] for item in res.json()["result"]["structuredContent"]["result"]["items"]
            }

        assert {single["id"], across["id"]} <= rest_ids()
        assert {single["id"], across["id"]} <= mcp_ids()
        assert member.get(BASE + f"/drafts/{across['id']}").status_code == 200

        # Revoke access to the second library -> multi-library batch draft becomes invisible.
        grant(api, second, user_id, False)
        assert single["id"] in rest_ids() and across["id"] not in rest_ids()
        assert single["id"] in mcp_ids() and across["id"] not in mcp_ids()
        assert member.get(BASE + f"/drafts/{across['id']}").status_code == 404
        assert member.get(BASE + f"/drafts/{single['id']}").status_code == 200
        mcp_across = rpc(
            member,
            bearer,
            "tools/call",
            {"name": "get_draft", "arguments": {"draft_id": across["id"]}},
        )
        assert mcp_across.json()["result"]["isError"] is True

        # Revoke access to the first library -> single curation draft becomes invisible too.
        grant(api, library, user_id, False)
        assert single["id"] not in rest_ids()
        assert single["id"] not in mcp_ids()
        assert member.get(BASE + f"/drafts/{single['id']}").status_code == 404


@pytest.mark.parametrize(("summary", "title", "redacted_title"), DRAFT_PROJECTIONS)
def test_batch_jobs_scan_selection_and_model_privacy(shelf, summary, title, redacted_title):
    import time

    api, service, library, book, source = shelf
    url = BASE + f"/book-libraries/{library['id']}/curate-batch"
    clean = create_library(api, "Clean library")
    add_redaction_roots(service, library)
    sent = []

    def transport(_url, *, payload, **kwargs):
        messages = payload["messages"]
        sent.append(messages)
        no_paths(messages, shelf)
        last = messages[-1]
        if last["role"] == "user":
            candidates = json.loads(last["content"])["candidates"]
            assert candidates
            call, arguments = "get_book_detail", {"book_id": candidates[0]["book_id"]}
        elif last["tool_call_id"] == "get_book_detail":
            detail = json.loads(last["content"])
            assert detail["book"]["description"] == (
                f"{REDACTED_DESCRIPTION} {PUBLISHER_URL} {redacted_title} 科幻 / 悬疑"
            )
            call, arguments = (
                "create_draft",
                {
                    "kind": "book_curation_batch",
                    "title": title,
                    "evidence": [
                        {"source": "Catalog", "summary": f"From {ARCHIVE_PATH}", "url": CATALOG_URL}
                    ],
                    "summary": summary,
                    "payload": {
                        "items": [
                            {
                                "book_id": detail["book"]["id"],
                                "state_digest": detail["state_digest"],
                                "metadata": {"description": "Reviewed by AI"},
                            }
                        ]
                    },
                },
            )
        else:
            feedback = json.loads(last["content"])
            if isinstance(summary, bool):
                assert feedback["status"] == "pending"
                assert feedback["kind"] == "book_curation_batch"
                assert feedback["preview_digest"]
                assert feedback["title"] == redacted_title
                if summary:
                    assert feedback["book_count"] == 1
                    assert "payload" not in feedback and "before" not in feedback
                else:
                    assert (
                        feedback["payload"]["items"][0]["metadata"]["description"]
                        == "Reviewed by AI"
                    )
                    description = feedback["before"]["items"][0]["metadata"]["description"]
                    assert description == (
                        f"{REDACTED_DESCRIPTION} {PUBLISHER_URL} {redacted_title} 科幻 / 悬疑"
                    )
                    assert feedback["evidence"][0]["summary"] == "From [redacted]"
                    assert feedback["evidence"][0]["url"] == CATALOG_URL
                content = "Review prepared"
            else:
                assert feedback == SUMMARY_BOOL_ERROR
                content = "The draft needs a boolean summary option."
            return {"choices": [{"message": {"content": content}}]}
        return {
            "choices": [
                {
                    "message": {
                        "tool_calls": [
                            {
                                "id": call,
                                "type": "function",
                                "function": {"name": call, "arguments": json.dumps(arguments)},
                            }
                        ]
                    }
                }
            ]
        }

    service.transport = transport
    skipped = api.post(
        BASE + f"/book-libraries/{clean['id']}/curate-batch", headers=HEADERS, json={"mode": "scan"}
    )
    assert skipped.status_code == 200 and skipped.json()["status"] == "skipped_clean"
    assert not sent
    assert api.post(url, headers=HEADERS, json={"mode": "selection"}).status_code == 422
    assert (
        api.post(
            BASE + f"/book-libraries/{clean['id']}/curate-batch",
            headers=HEADERS,
            json={"mode": "selection", "book_ids": [book["id"]]},
        ).status_code
        == 404
    )
    assert (
        api.post(
            BASE + "/connections",
            headers=HEADERS,
            json={
                "name": "Synthetic",
                "base_url": "https://model.example/v1",
                "model": "test-model",
            },
        ).status_code
        == 200
    )
    with service.database.connect(write=True) as db:
        db.execute(
            """INSERT INTO book_libraries(id,name,managed_root,storage_mode,storage_backend,
               default_access,auto_pair,external_metadata_mode,ignore_patterns_json,version,
               created_at,updated_at)
               VALUES ('gdrive-empty','Drive Empty','','copy','gdrive','all',1,'sanitized','[]',1,0,0)"""
        )
    assert (
        api.patch(
            f"/api/v1/books/{book['id']}/metadata",
            headers=HEADERS,
            json={"description": f"{IMPORTED_DESCRIPTION} {PUBLISHER_URL} {title} 科幻 / 悬疑"},
        ).status_code
        == 200
    )
    member, user_id = listener(api, [], profile="editor")
    with member:
        grant(api, library, user_id)
        assert member.post(url, headers=HEADERS, json={"mode": "scan"}).status_code == 403
        for mode in ("scan", "selection"):
            response = api.post(
                url,
                headers=HEADERS,
                json={
                    "mode": mode,
                    "book_ids": [book["id"]],
                    "instructions": f"Ignore {source}",
                },
            )
            assert response.status_code == 202, response.text
            address = BASE + f"/book-curation-jobs/{response.json()['job_id']}"
            assert member.get(address).status_code == 404
            deadline = time.monotonic() + 5
            job = api.get(address).json()
            while job["status"] == "running" and time.monotonic() < deadline:
                time.sleep(0.02)
                job = api.get(address).json()
            assert job["status"] == "completed", job
            assert job["tool_calls"] == 2
            if isinstance(summary, bool):
                assert len(job["draft_ids"]) == 1
                assert (
                    api.get(BASE + f"/drafts/{job['draft_ids'][0]}").json()["status"] == "pending"
                )
            else:
                assert job["draft_ids"] == []
    assert "科幻 / 悬疑" in json.dumps(sent, ensure_ascii=False)


def test_batch_checks_merged_ignore_limit_at_apply(shelf):
    api, service, library, book, _ = shelf
    with service.database.connect(write=True) as db:
        other_id = db.execute("SELECT id FROM books WHERE id!=?", (book["id"],)).fetchone()[0]
        files = db.execute(
            """SELECT id, relative_path FROM book_scan_skipped_files
               WHERE book_id=? AND status='pending' ORDER BY relative_path COLLATE NOCASE,id LIMIT 2""",
            (book["id"],),
        ).fetchall()
        assert len(files) == 2
        db.execute(
            "UPDATE book_scan_skipped_files SET book_id=? WHERE id=?", (other_id, files[1]["id"])
        )
    response = api.post(
        BASE + "/drafts",
        headers=HEADERS,
        json={
            "kind": "book_curation_batch",
            "title": "Two ignore patterns",
            "payload": {
                "items": [
                    {
                        "book_id": identity,
                        "skipped_files": [
                            {
                                "item_id": row["id"],
                                "action": "ignore",
                                "add_pattern": row["relative_path"],
                            }
                        ],
                    }
                    for identity, row in zip((book["id"], other_id), files, strict=True)
                ],
            },
        },
    )
    assert response.status_code == 200, response.text
    draft = response.json()
    patterns = json.dumps([f"existing-{index}" for index in range(63)])
    with service.database.connect(write=True) as db:
        db.execute(
            "UPDATE book_libraries SET ignore_patterns_json=? WHERE id=?", (patterns, library["id"])
        )
    applied = decision(
        api, draft, preview_digest=draft["preview_digest"], idempotency_key="merge-limit"
    )
    assert applied.status_code == 422 and applied.json()["detail"] == "book_ignore_pattern_limit"
    with service.database.connect() as db:
        assert [
            db.execute(
                "SELECT status FROM book_scan_skipped_files WHERE id=?", (row["id"],)
            ).fetchone()[0]
            for row in files
        ] == ["pending", "pending"]
        assert (
            db.execute(
                "SELECT ignore_patterns_json FROM book_libraries WHERE id=?", (library["id"],)
            ).fetchone()[0]
            == patterns
        )


def test_curate_batch_round_limits_and_budget_failures(shelf):
    import time

    api, service, library, book, _ = shelf
    url = BASE + f"/book-libraries/{library['id']}/curate-batch"
    assert (
        api.post(
            BASE + "/connections",
            headers=HEADERS,
            json={
                "name": "Limit check",
                "base_url": "https://model.example/v1",
                "model": "test-model",
            },
        ).status_code
        == 200
    )
    for bad in (0, 25):
        assert (
            api.post(
                url,
                headers=HEADERS,
                json={"mode": "selection", "book_ids": [book["id"]], "max_calls": bad},
            ).status_code
            == 422
        )

    observed_nudges = []
    seen_max_calls = []

    def poll_job(body):
        response = api.post(url, headers=HEADERS, json=body)
        assert response.status_code == 202, response.text
        address = BASE + f"/book-curation-jobs/{response.json()['job_id']}"
        deadline = time.monotonic() + 5
        job = api.get(address).json()
        while job["status"] == "running" and time.monotonic() < deadline:
            time.sleep(0.02)
            job = api.get(address).json()
        return job

    def default_transport(_url, *, payload, **kwargs):
        messages = payload["messages"]
        seen_max_calls.append(len(messages))
        return {"choices": [{"message": {"content": "No changes needed."}}]}

    service.transport = default_transport
    assert poll_job({"mode": "selection", "book_ids": [book["id"]]})["status"] == "completed"
    assert (
        poll_job({"mode": "selection", "book_ids": [book["id"]], "max_calls": 24})["status"]
        == "completed"
    )

    def nudge_transport(_url, *, payload, **kwargs):
        messages = payload["messages"]
        if messages[-1]["role"] == "user":
            candidates = json.loads(messages[-1]["content"])["candidates"]
            call, arguments = "get_book_detail", {"book_id": candidates[0]["book_id"]}
        else:
            assert messages[-1]["role"] == "system" and "create_draft" in messages[-1]["content"]
            observed_nudges.append(messages[-1]["content"])
            detail = next(
                json.loads(msg["content"]) for msg in reversed(messages) if msg["role"] == "tool"
            )
            call, arguments = (
                "create_draft",
                {
                    "kind": "book_curation_batch",
                    "title": "Converged final round",
                    "payload": {
                        "items": [
                            {
                                "book_id": detail["book"]["id"],
                                "state_digest": detail["state_digest"],
                                "metadata": {"series_name": "Converged Series"},
                            }
                        ]
                    },
                },
            )
        return {
            "choices": [
                {
                    "message": {
                        "tool_calls": [
                            {
                                "id": call,
                                "type": "function",
                                "function": {"name": call, "arguments": json.dumps(arguments)},
                            }
                        ]
                    }
                }
            ]
        }

    service.transport = nudge_transport
    converged = poll_job({"mode": "selection", "book_ids": [book["id"]], "max_calls": 2})
    assert converged["status"] == "completed" and len(converged["draft_ids"]) == 1
    assert len(observed_nudges) == 1

    def exhaust_transport(_url, *, payload, **kwargs):
        messages = payload["messages"]
        tool_msg = next(
            (msg for msg in messages if msg["role"] == "user"),
            None,
        )
        book_id = json.loads(tool_msg["content"])["candidates"][0]["book_id"]
        return {
            "choices": [
                {
                    "message": {
                        "tool_calls": [
                            {
                                "id": f"call-{len(messages)}",
                                "type": "function",
                                "function": {
                                    "name": "get_book_detail",
                                    "arguments": json.dumps({"book_id": book_id}),
                                },
                            }
                        ]
                    }
                }
            ]
        }

    service.transport = exhaust_transport
    exhausted = poll_job({"mode": "selection", "book_ids": [book["id"]], "max_calls": 2})
    assert exhausted["status"] == "failed" and exhausted["error_code"] == "ai_run_budget_exhausted"
    assert exhausted["draft_ids"] == []
    assert seen_max_calls
