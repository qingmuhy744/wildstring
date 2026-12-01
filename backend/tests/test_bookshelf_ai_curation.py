"""The same bookshelf grants and state checks protect HTTP, MCP and model drafts."""

import hashlib
import json
import re
import shutil
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from test_bookshelf import create_library
from test_mcp_http import rpc
from test_mcp_music import BASE, create_token, result, tool
from test_multiple_libraries import HEADERS, listener

from wildstring.library import sidecar

FIXTURE = Path(__file__).parents[2] / "tests/fixtures/audio/playback.mp3"
BOOK_TOOLS = {
    "list_book_libraries",
    "list_books",
    "get_book_detail",
    "list_book_skipped_files",
}


@pytest.fixture
def shelf(settings, authenticated_client, tmp_path):
    source = tmp_path / "physical-source"
    folder = source / "Tide Archive"
    folder.mkdir(parents=True)
    for name in ("01.mp3", "02.mp3", "03.mp3"):
        shutil.copyfile(FIXTURE, folder / name)
    (folder / "metadata.json").write_text('{"title":"Tide Archive","author":"Old Author"}')
    (folder / "Note.txt").write_text("[b]A record of the coast.[/b]\nFor preview use only.")
    (folder / "Release.txt").write_text("Temporary information.")
    (folder / "RELEASE.TXT").write_text("Duplicate temporary information.")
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


def test_model_tool_loop_is_single_book_session_and_manual(shelf):
    api, service, _, book, _ = shelf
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
            detail = json.loads(last["content"])
            message = model_call(
                "create_draft",
                {
                    "kind": "book_curation",
                    "title": "AI proposal",
                    "payload": {
                        "book_id": book["id"],
                        "state_digest": detail["state_digest"],
                        "metadata": {"title": "AI reviewed"},
                    },
                },
            )
        else:
            assert json.loads(last["content"])["status"] == "pending"
            message = {"content": "Draft ready for review."}
        return {"choices": [{"message": message}]}

    service.transport = transport
    response = api.post(url, json=payload, headers=HEADERS)
    assert response.status_code == 200, response.text
    run = response.json()
    assert run["draft"]["status"] == "pending" and run["tool_calls"] == 2 and run["trace_id"]
    no_paths(run, shelf)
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
