"""Series rules stay library-scoped from scan through reviewed application."""

import json
import shutil
import sqlite3
import time

import pytest
from fastapi import HTTPException
from test_bookshelf import create_library
from test_bookshelf_ai_curation import FIXTURE, decision, grant
from test_multiple_libraries import HEADERS, listener

from wildstring.agent_book_curation import _apply_patterns
from wildstring.books.schema import migrate_book_rules
from wildstring.books.series import BookRules, resolve_series, series_fields
from wildstring.books.service import _numbered_title


def test_schema_69_rules_backfill():
    with sqlite3.connect(":memory:") as db:
        db.executescript("""PRAGMA user_version=69;
            CREATE TABLE book_libraries(id);
            CREATE TABLE books(locked_fields_json,overrides_json);
            INSERT INTO books VALUES ('["series_index"]','{}'),('[]','{"series_name":null}'),
            ('["title"]','{"title":"series_name"}');""")
        migrate_book_rules(db)
        migrate_book_rules(db)
        assert db.execute("PRAGMA user_version").fetchone() == (70,)
        assert db.execute("SELECT series_origin FROM books ORDER BY rowid").fetchall() == [
            ("manual",),
            ("manual",),
            ("scan",),
        ]
        db.execute("INSERT INTO book_libraries(id) VALUES ('library')")
        assert db.execute("SELECT book_rules_json FROM book_libraries").fetchone() == ("{}",)


@pytest.mark.parametrize(
    ("name", "expected"),
    [
        ("HD - DUNE", "终点"),
        ("shieldHD", "shieldHD"),
        ("盗墓精校版", "盗墓精校版"),
        ("精校版_盗墓", "盗墓"),
        ("精校版", "精校版"),
        ("HD PLUS Dune [box]", "终点"),
    ],
)
def test_clean_series(name, expected):
    rules = BookRules(
        series_aliases={"Ｄune": "中间", "中间": "终点"},
        noise_words=["HD", "hd plus", "精校版", "hd"],
    )
    assert rules.series_aliases["dune"] == "终点"
    assert resolve_series(name, rules.model_dump()) == expected
    assert _numbered_title("盗墓笔记7 - 邛笼石影").groups() == ("盗墓笔记", "7")


def test_rules_scan_preview_apply_and_cas(settings, authenticated_client, tmp_path):
    source = tmp_path / "source"
    for index in range(1, 6):
        folder = source / "HD Dune" / f"0{index} - story"
        folder.mkdir(parents=True)
        shutil.copyfile(FIXTURE, folder / "01.mp3")
        if index == 5:
            (folder / "metadata.json").write_text('{"series_name":"external"}')
    with authenticated_client(settings) as api:
        lib = create_library(api, "Books", source_roots=[str(source)], auto_pair=False)
        base = f"/api/v1/book-libraries/{lib['id']}"
        assert api.post(base + "/scan", headers=HEADERS).status_code == 200
        dbs = api.app.state.agent_platform.database
        with dbs.connect(write=True) as db:
            ids = dict(db.execute("SELECT series_index,id FROM books"))
            title = db.execute("SELECT title FROM books WHERE id=?", (ids[1],)).fetchone()[0]
            db.execute(
                """UPDATE books SET locked_fields_json='["series_index"]' WHERE id=?""", (ids[2],)
            )
            db.execute(
                """UPDATE books SET overrides_json='{"series_name":"HD Dune"}' WHERE id=?""",
                (ids[3],),
            )
            with pytest.raises(HTTPException, match="library_version_conflict"):
                _apply_patterns(db, lib["id"], ["*.txt"], ["*.txt"], 0, 0)
        assert (
            api.patch(
                f"/api/v1/books/{ids[4]}/metadata", json={"series_index": 10}, headers=HEADERS
            ).status_code
            == 200
        )
        rule_url = base + "/rules"
        body = {
            "rules": {"noise_words": ["HD"], "series_aliases": {"dune": "desert"}},
            "apply_to_existing": True,
        }

        def preview():
            response = api.post(rule_url + "/preview", json=body, headers=HEADERS)
            assert response.status_code == 200, response.text
            return response.json()

        before = preview()
        assert before["skipped"] == {"locked_protected": 3, "sidecar_protected": 1}
        assert before["changes"] == [
            {
                "book_id": ids[1],
                "title": title,
                "before": {"series_name": "HD Dune", "series_index": 1},
                "after": {"series_name": "desert", "series_index": 1, "series_origin": "rule"},
            }
        ]
        assert api.post(base + "/scan", headers=HEADERS).status_code == 200

        def save(version, digest):
            return api.put(
                rule_url,
                headers=HEADERS,
                json={**body, "version": version, "preview_digest": digest},
            )

        assert save(1, before["preview_digest"]).json()["detail"] == "book_rule_preview_stale"
        assert save(9, preview()["preview_digest"]).json()["detail"] == "library_version_conflict"
        assert save(1, preview()["preview_digest"]).status_code == 200
        assert api.post(f"/api/v1/books/{ids[1]}/rescan", headers=HEADERS).status_code == 200
        assert api.post(base + "/scan", headers=HEADERS).status_code == 200
        assert preview()["changes"] == []
        with dbs.connect() as db:
            assert tuple(
                db.execute(
                    "SELECT series_name,series_index,series_origin FROM books WHERE id=?", (ids[1],)
                ).fetchone()
            ) == ("desert", 1, "rule")
        body["rules"] = {}
        clearing = preview()
        assert clearing["changes"][0]["after"] == {
            "series_name": "HD Dune",
            "series_index": 1,
            "series_origin": "scan",
        }
        saved = save(2, clearing["preview_digest"])
        assert saved.status_code == 200, saved.text
        assert saved.json()["applied_count"] == 1
        assert saved.json()["skipped"] == before["skipped"]
        assert preview()["changes"] == []
        with dbs.connect() as db:
            assert (
                db.execute("SELECT series_origin FROM books WHERE id=?", (ids[1],)).fetchone()[0]
                == "scan"
            )
        cycle = api.post(
            rule_url + "/preview",
            json={"rules": {"series_aliases": {"A": "B", "b": "a"}}},
            headers=HEADERS,
        )
        assert (cycle.status_code, cycle.json()["detail"]) == (422, "book_rule_alias_cycle")


@pytest.mark.parametrize("profile", ["owner", "librarian", "editor", "listener"])
def test_rule_permissions_and_review(
    settings, authenticated_client, profile, monkeypatch, tmp_path
):
    with authenticated_client(settings) as owner:
        source = tmp_path / "physical-source"
        source.mkdir()
        lib = create_library(owner, "Archive", source_roots=[str(source)])
        base = f"/api/v1/book-libraries/{lib['id']}/rules"
        actor = owner
        if profile != "owner":
            actor, user_id = listener(owner, [], profile=profile)
            if profile == "librarian":
                assert actor.get(base).status_code == 404
            grant(owner, lib, user_id)
        allowed = profile in {"owner", "librarian"}
        expected = 200 if allowed else 403
        service = owner.app.state.agent_platform
        assert actor.get(base).status_code == expected
        body = {"rules": {"noise_words": ["old"]}}
        assert actor.post(base + "/preview", headers=HEADERS, json=body).status_code == expected
        assert actor.put(base, headers=HEADERS, json={**body, "version": 1}).status_code == expected
        if profile == "librarian":
            assert (
                actor.put(
                    base.removesuffix("/rules"), headers=HEADERS, json={"name": "No", "version": 2}
                ).status_code
                == 403
            )
        payload = {"library_id": lib["id"], "proposed_rules": {"noise_words": ["new"]}}
        endpoint = "/api/v1/agent/drafts"

        def create():
            return actor.post(
                endpoint,
                headers=HEADERS,
                json={"title": "Rules", "kind": "book_rule", "payload": payload},
            )

        if allowed:
            policy = actor.get("/api/v1/agent/application-policy").json()
            assert (
                actor.put(
                    "/api/v1/agent/application-policy",
                    headers=HEADERS,
                    json={
                        "version": policy["version"],
                        "mode": "automatic",
                        "kinds": policy["allowed_kinds"],
                    },
                ).status_code
                == 200
            )
        created = create()
        assert created.status_code == expected, created.text
        generation = f"/api/v1/agent/book-libraries/{lib['id']}/rule-draft"
        request = {"connection_id": "model", "instructions": f"Review {source}/example/notes.txt"}
        monkeypatch.setattr(service, "connection_for", lambda *_: {})
        answer = {}

        def model(_actor, _config, messages, **kwargs):
            assert str(source) not in str(messages)
            assert 120 < kwargs["deadline"] - time.monotonic() <= 150
            return {"content": json.dumps(answer)}

        monkeypatch.setattr(service, "model_loop", model)
        response = actor.post(generation, json=request, headers=HEADERS)
        assert response.status_code == expected, response.text
        if not allowed:
            draft = owner.post(
                endpoint,
                headers=HEADERS,
                json={"title": "Rules", "kind": "book_rule", "payload": payload},
            ).json()
            # Simulate an earlier creator after demotion. Ownership must not authorize any mutation.
            with service.database.connect(write=True) as db:
                db.execute("UPDATE agent_drafts SET user_id=? WHERE id=?", (user_id, draft["id"]))
            url = endpoint + "/" + draft["id"]
            assert (
                actor.patch(
                    url, headers=HEADERS, json={"version": 1, "title": "Changed"}
                ).status_code
                == 403
            )
            assert (
                decision(
                    actor, draft, "approve", preview_digest=draft["preview_digest"]
                ).status_code
                == 403
            )
            assert (
                decision(actor, draft, "apply", idempotency_key="cannot-apply").status_code == 403
            )
            return
        assert response.json()["status"] == "skipped_clean"
        assert (
            "book_rule" not in actor.get("/api/v1/agent/application-policy").json()["allowed_kinds"]
        )
        old = created.json()
        assert old["status"] == "pending"
        patched = actor.patch(
            endpoint + "/" + old["id"],
            headers=HEADERS,
            json={"version": old["version"], "title": "Review"},
        )
        assert patched.status_code == 200, patched.text
        old = patched.json()
        assert (
            decision(actor, old, "approve", preview_digest=old["preview_digest"]).status_code == 200
        )
        assert (
            actor.put(
                base, json={"rules": {"noise_words": ["temporary"]}, "version": 2}, headers=HEADERS
            ).status_code
            == 200
        )
        stale = decision(
            actor, old, preview_digest=old["preview_digest"], idempotency_key="stale-rule"
        )
        assert (stale.status_code, stale.json()["detail"]) == (409, "book_rule_preview_stale")
        answer.update(proposed_rules=payload["proposed_rules"], book_ids=[])
        generated = actor.post(generation, json=request, headers=HEADERS)
        assert generated.status_code == 200, generated.text
        draft = generated.json()["draft"]
        assert draft["payload"]["base_rules"]["noise_words"] == ["temporary"]
        assert draft["payload"]["preview"]["scope"] == "series_only"
        applied = decision(
            actor, draft, preview_digest=draft["preview_digest"], idempotency_key="apply-rule"
        )
        assert applied.status_code == 200, applied.text
        assert actor.get(base).json()["rules"]["noise_words"] == ["new"]
        if profile == "librarian":

            def notices(client):
                return {
                    n["draft_id"] for n in client.get("/api/v1/agent/notifications").json()["items"]
                }

            assert draft["id"] in notices(actor) and draft["id"] not in notices(owner)
            grant(owner, lib, user_id, False)
            assert draft["id"] not in notices(actor)
            assert draft["id"] not in {d["id"] for d in actor.get(endpoint).json()["items"]}


def test_rule_evidence_and_atomic_review(settings, authenticated_client, monkeypatch):
    from test_bookshelf_ai_curation import batch_draft
    from test_bookshelf_batch import upload_book

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        library = create_library(api, "Archive")
        reviewed = upload_book(api, library, "Reviewed")
        other = upload_book(api, library, "Other")
        second = create_library(api, "Second library")
        outside = upload_book(api, second, "Other library evidence")
        change = batch_draft(api, {"id": reviewed}, {"id": outside})
        assert (
            decision(
                api, change, preview_digest=change["preview_digest"], idempotency_key="set-series"
            ).status_code
            == 200
        )
        with service.database.connect(write=True) as db:
            db.execute("UPDATE books SET series_name='HD Dune' WHERE id=?", (other,))
            db.execute(
                "INSERT INTO book_library_sources(library_id,id,root) VALUES(?,?,?)",
                (second["id"], "empty", ""),
            )
        endpoint = f"/api/v1/agent/book-libraries/{library['id']}/rule-draft"
        monkeypatch.setattr(service, "connection_for", lambda *_: {})

        def model(_actor, _config, messages, **kwargs):
            assert "[redacted]" not in messages[-1]["content"]
            assert outside not in messages[-1]["content"]
            context = json.loads(messages[-1]["content"])
            assert context["accepted"] == [{"book_id": reviewed, "series_name": "Coastal Series"}]
            assert {"series_name": "HD Dune", "book_count": 1} in context["series_groups"]
            reply = {
                "proposed_rules": {"noise_words": ["HD"]},
                "book_ids": [reviewed, other],
                "reason": "Matched HD",
            }
            return {"content": "```json\n" + json.dumps(reply) + "\n```"}

        monkeypatch.setattr(service, "model_loop", model)
        request = {
            "connection_id": "stub",
            "locale": "en",
            "source_draft_id": change["id"],
            "apply_to_existing": True,
        }
        assert (
            api.post(
                endpoint, json={**request, "source_draft_id": "missing"}, headers=HEADERS
            ).status_code
            == 404
        )
        draft = api.post(endpoint, json=request, headers=HEADERS).json()["draft"]
        assert draft["title"] == "Series recognition rules"
        preview = draft["payload"]["preview"]
        assert preview["skipped"]["locked_protected"] == 1
        assert [row["book_id"] for row in preview["changes"]] == [other]
        assert (
            api.post(f"/api/v1/book-libraries/{library['id']}/scan", headers=HEADERS).status_code
            == 200
        )
        args = {"preview_digest": draft["preview_digest"], "idempotency_key": "rule-evidence"}
        assert decision(api, draft, **args).json()["detail"] == "book_rule_preview_stale"
        draft = api.post(endpoint, json=request, headers=HEADERS).json()["draft"]
        assert (
            decision(api, draft, **(args | {"preview_digest": draft["preview_digest"]})).status_code
            == 200
        )
        with service.database.connect() as db:
            assert tuple(
                db.execute(
                    "SELECT series_name,series_origin FROM books WHERE id=?", (other,)
                ).fetchone()
            ) == ("Dune", "rule")


def test_alias_display_and_noise_boundaries():
    rules = BookRules(
        series_aliases={"HP Full": "Harry Potter Full", "harry potter full": "Ｈarry   Potter"},
        noise_words=["VIP演播版"],
    ).model_dump()
    assert rules["series_aliases"] == {
        "hp full": "Harry Potter",
        "harry potter full": "Harry Potter",
    }
    assert resolve_series("HP Full", rules) == "Harry Potter"
    assert resolve_series("三体 (vIp演播版)", rules) == "三体"
    for name in ("Blade Runner 2049", "Star Trek (2009)"):
        assert series_fields(name, 1, rules) == {
            "series_name": name,
            "series_index": 1,
            "series_origin": "scan",
        }
    for aliases in ({"Ａ": "first", "a": "second"}, {" HP ": "a", "HP": "b"}, {"alias": "　"}):
        with pytest.raises(HTTPException) as failure:
            BookRules(series_aliases=aliases)
        assert failure.value.status_code == 422


def test_invalid_model_proposals_and_direct_input(settings, authenticated_client, monkeypatch):
    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        library = create_library(api, "Archive")
        url = f"/api/v1/agent/book-libraries/{library['id']}/rule-draft"
        monkeypatch.setattr(service, "connection_for", lambda *_: {})
        for proposal in (
            {"proposed_rules": []},
            {"proposed_rules": {}, "book_ids": ["missing"]},
            {"proposed_rules": {"series_aliases": {"A": "Ｂ", "b": "a"}}},
            {"proposed_rules": {"noise_words": ["HD"]}, "book_ids": ["missing"]},
        ):
            monkeypatch.setattr(
                service,
                "model_loop",
                lambda *args, reply=proposal, **kwargs: {"content": json.dumps(reply)},
            )
            response = api.post(
                url, json={"connection_id": "stub", "locale": "zh-CN"}, headers=HEADERS
            )
            assert (response.status_code, response.json()["detail"]) == (
                502,
                "book_rule_model_response_invalid",
            )
            direct = api.post(
                "/api/v1/agent/drafts",
                headers=HEADERS,
                json={
                    "kind": "book_rule",
                    "title": "Rules",
                    "payload": {"library_id": library["id"], **proposal},
                },
            )
            assert direct.status_code == 422
        assert api.get("/api/v1/agent/drafts").json()["total"] == 0


def test_rule_patch_version_race_and_optional_platform(settings, authenticated_client, monkeypatch):
    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        library = create_library(api, "Archive")
        drafts = "/api/v1/agent/drafts"
        payload = {"library_id": library["id"], "proposed_rules": {"noise_words": ["HD"]}}
        draft = api.post(
            drafts,
            headers=HEADERS,
            json={"kind": "book_rule", "title": "Original", "payload": payload},
        ).json()
        check = service.check_draft_payload

        def concurrent_save(*args):
            checked = check(*args)
            with service.database.connect(write=True) as db:
                db.execute(
                    "UPDATE book_libraries SET version=version+1 WHERE id=? AND version=1",
                    (library["id"],),
                )
            return checked

        monkeypatch.setattr(service, "check_draft_payload", concurrent_save)
        endpoint = drafts + "/" + draft["id"]
        response = api.patch(
            endpoint, headers=HEADERS, json={"version": 1, "title": "Racing patch"}
        )
        assert (response.status_code, response.json()["detail"]) == (409, "book_rule_preview_stale")
        assert api.get(endpoint).json() == draft
        monkeypatch.delattr(api.app.state, "agent_platform")
        saved = api.put(
            f"/api/v1/book-libraries/{library['id']}/rules",
            headers=HEADERS,
            json={"version": 2, "rules": {}},
        )
        assert saved.status_code == 200, saved.text
        assert saved.json()["applied_count"] == 0


def test_rule_and_book_retirement_reasons(settings, authenticated_client):
    from test_bookshelf_ai_curation import make_draft
    from test_bookshelf_batch import upload_book

    from wildstring.agent_book_curation import retire_stale_drafts

    with authenticated_client(settings) as api:
        service = api.app.state.agent_platform
        library = create_library(api, "Archive")
        book = {"id": upload_book(api, library, "Original")}
        edit = make_draft(api, book, metadata={"series_name": "Proposed"}).json()
        draft = api.post(
            "/api/v1/agent/drafts",
            headers=HEADERS,
            json={
                "kind": "book_rule",
                "title": "Review",
                "payload": {"library_id": library["id"], "proposed_rules": {"noise_words": ["HD"]}},
            },
        ).json()
        with service.database.connect(write=True) as db:
            db.execute("UPDATE books SET series_name='Edited' WHERE id=?", (book["id"],))
            user_id = db.execute(
                "SELECT user_id FROM agent_drafts WHERE id=?", (edit["id"],)
            ).fetchone()[0]
            retired = retire_stale_drafts(
                service, db, user_id, "replacement", books=[book], rule_library_id=library["id"]
            )
        assert set(retired) == {edit["id"], draft["id"]}
        for result, reason in ((edit, "book_state_changed"), (draft, "book_rule_preview_stale")):
            archived = api.get("/api/v1/agent/drafts/" + result["id"]).json()
            assert archived["status"] == "rejected" and archived["result"]["reason"] == reason
