"""Use the real message endpoint, including scope on retry and local reading."""

import json

from fastapi import HTTPException
from test_bookshelf import create_library
from test_multiple_libraries import HEADERS, listener

BASE = "/api/v1/agent/conversations"


def test_reading_context_stops_before_reveal_and_survives_retry(
    authenticated_client, settings, monkeypatch
):
    with authenticated_client(settings) as api:
        lib = create_library(api, "Books")
        lines = [
            "第一章 初见",
            "海宁第一次到车站。",
            *[f"海宁写下车票号码{i}。" for i in range(60)],
            "海宁最后把信交给苏安。",
            "第二章 故事",
            "前文😀海宁的真名是未来名字。",
            "第三章 未来标题",
            "不可读结局。",
        ]
        upload = api.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("test.txt", "\n".join(lines).encode(), "text/plain")},
        )
        book = upload.json()["id"]
        url = f"/api/v1/books/{book}/ebook"
        m = api.get(url + "/manifest").json()
        blocks = api.get(url + "/chapters/1").json()["blocks"]
        block = next(b for b in blocks if "😀" in b["text"])
        end = {"spine_index": 1, "block_index": block["block_index"], "char_offset": 5}
        scope = {
            "mode": "safe",
            "book_id": book,
            "sha256": m["sha256"],
            "revision": m["content_revision"],
            "end": end,
            "start": end | {"char_offset": 3},
            "subject": "海宁",
        }
        service = api.app.state.agent_platform
        prompts = []

        def model(actor, configuration, messages, **options):
            assert options == {"allow_native_search": False}
            prompts.append(messages)
            if len(prompts) == 1:
                raise HTTPException(502, "ai_connection_failed")
            return {"content": "回答 [1]"}

        monkeypatch.setattr(service, "model_request", model)
        monkeypatch.setattr(service, "connection_for", lambda *_: {"timeout": 30, "version": 1})

        def new(client, target_book=book):
            return (
                BASE
                + "/"
                + client.post(
                    BASE,
                    headers=HEADERS,
                    json={"title": "读书", "scope": "book", "book_id": target_book},
                ).json()["id"]
            )

        def ask(client, path, r, question="海宁是谁"):
            return client.post(
                path + "/messages",
                headers=HEADERS,
                json={"reader": r, "content": question, "connection_id": "fixture"},
            )

        private, _ = listener(api, [])
        assert (
            private.post(
                BASE,
                headers=HEADERS,
                json={"title": "读书", "scope": "book", "book_id": book},
            ).status_code
            == 404
        )
        # Global assistant conversations cannot carry reading scopes.
        assistant_conv = (
            BASE + "/" + api.post(BASE, headers=HEADERS, json={"title": "全局聊天"}).json()["id"]
        )
        assert ask(api, assistant_conv, scope).status_code == 409
        assert (
            api.post(
                BASE,
                headers=HEADERS,
                json={"title": "bad", "scope": "book"},
            ).status_code
            == 422
        )
        assert (
            api.post(
                BASE,
                headers=HEADERS,
                json={"title": "bad", "scope": "assistant", "book_id": book},
            ).status_code
            == 422
        )
        path = new(api)
        assert ask(api, path, scope | {"sha256": "stale"}).status_code == 409
        assert ask(api, path, scope | {"end": end | {"char_offset": 999}}).status_code == 422
        original = ask(api, path, scope)
        assert original.status_code == 200, original.text
        run = original.json()["runs"][0]
        assert run["status"] == "failed"
        later = scope | {"end": end | {"char_offset": len(block["text"])}}
        retry = api.post(
            path + "/runs/" + run["id"] + "/retry",
            headers=HEADERS,
            json={"reader": later, "connection_id": "fixture"},
        )
        assert retry.json()["runs"][0]["status"] == "succeeded", retry.text
        assert len(prompts) == 2 and prompts[0] == prompts[1]
        material = json.loads(prompts[0][-1]["content"])
        assert material["selection"] == "海宁"
        assert "第一次" in str(material) and "最后把信" in str(material)
        assert "未来" not in str(prompts) and "结局" not in str(material)
        assert retry.json()["messages"][-1]["passages"][0]["spine_index"] == 0
        follow = ask(api, path, later | {"start": None, "subject": ""}, "他做过什么")
        assert follow.status_code == 200 and "未来名字" not in str(prompts[-1])
        assert "海宁是谁" in str(prompts[-1])
        assert ask(api, path, scope | {"mode": "full"}).status_code == 409
        assert (
            api.post(path + "/messages", headers=HEADERS, json={"content": "继续"}).status_code
            == 409
        )
        unrestricted = ask(api, new(api), scope | {"mode": "full"})
        assert unrestricted.status_code == 200
        assert "book" in json.loads(prompts[-1][-1]["content"]) and "book" not in material
        assert ask(api, path, later).status_code == 200 and "未来名字" in str(prompts[-1])
        earlier = scope | {"start": None, "subject": "", "end": end | {"char_offset": 2}}
        assert ask(api, path, earlier, "回翻").status_code == 200
        assert "未来名字" not in str(prompts[-1]) and "海宁是谁" not in str(prompts[-1])
        count = len(prompts)
        only = ask(api, new(api), scope | {"mode": "source"})
        assert only.status_code == 422 and len(prompts) == count

        def card_model(*args, **kwargs):
            return {
                "content": json.dumps(
                    {
                        "identity": [{"text": "旅人", "source": 1}],
                        "relationships": [{"text": "越界信息", "source": 999}],
                        "events": [{"text": "抵达车站", "source": 1}],
                    }
                )
            }

        monkeypatch.setattr(service, "model_request", card_model)
        card = ask(api, new(api), scope | {"card": True}).json()["messages"][-1]
        assert card["card"]["events"][0]["source"] == 1
        assert card["passages"][0]["spine_index"] == 0
        assert "越界信息" not in str(card)
        monkeypatch.setattr(service, "model_request", lambda *a, **kw: {"content": "invalid JSON"})
        fallback = ask(api, new(api), scope | {"card": True}).json()["messages"][-1]
        assert "第一次" in fallback["content"] and "invalid JSON" not in str(fallback)

        # Book conversations are isolated from global assistant list and DELETE /conversations.
        global_list = api.get(BASE, headers=HEADERS).json()["items"]
        assert all(item["scope"] == "assistant" for item in global_list)
        assert len(global_list) == 1
        book_list = api.get(
            BASE, headers=HEADERS, params={"scope": "book", "book_id": book}
        ).json()["items"]
        assert len(book_list) >= 3
        assert all(item["scope"] == "book" and item["book_id"] == book for item in book_list)
        deleted = api.delete(BASE, headers=HEADERS)
        assert deleted.status_code == 200
        assert api.get(BASE, headers=HEADERS).json()["total"] == 0
        assert api.get(BASE, headers=HEADERS, params={"scope": "book", "book_id": book}).json()[
            "total"
        ] == len(book_list)

        # Stateless ephemeral reader ask leaves agent_conversations untouched and enforces anti-spoiler.
        before_count = api.get(
            BASE, headers=HEADERS, params={"scope": "book", "book_id": book}
        ).json()["total"]
        captured_history = []

        def record_model(actor, configuration, messages, **options):
            captured_history.append(messages)
            return {"content": "临时回答 [1]"}

        monkeypatch.setattr(service, "model_request", record_model)
        eph = api.post(
            "/api/v1/agent/reader/ask",
            headers=HEADERS,
            json={
                "content": "他刚做了什么",
                "reader": scope,
                "connection_id": "fixture",
                "locale": "zh",
                "history": [
                    {"role": "user", "content": "过去的问题", "end": end},
                    {"role": "assistant", "content": "缺少位置标记不应传入"},
                    {
                        "role": "assistant",
                        "content": "未来剧透不应传入",
                        "end": end | {"char_offset": len(block["text"])},
                    },
                ],
            },
        )
        assert eph.status_code == 200, eph.text
        eph_body = eph.json()
        assert eph_body["content"] == "临时回答 [1]"
        assert eph_body["passages"][0]["spine_index"] == 0
        assert eph_body["card"] is None
        prompt_text = str(captured_history[-1])
        assert "过去的问题" in prompt_text
        assert "缺少位置标记不应传入" not in prompt_text
        assert "未来剧透不应传入" not in prompt_text
        eph_full = api.post(
            "/api/v1/agent/reader/ask",
            headers=HEADERS,
            json={
                "content": "全文模式下继续追问",
                "reader": scope | {"mode": "full"},
                "connection_id": "fixture",
                "locale": "zh",
                "history": [
                    {"role": "assistant", "content": "缺少位置标记不应传入"},
                    {
                        "role": "assistant",
                        "content": "未来剧透不应传入",
                        "end": end | {"char_offset": len(block["text"])},
                    },
                ],
            },
        )
        assert eph_full.status_code == 200, eph_full.text
        full_prompt_text = str(captured_history[-1])
        assert "缺少位置标记不应传入" in full_prompt_text
        assert "未来剧透不应传入" in full_prompt_text
        after_count = api.get(
            BASE, headers=HEADERS, params={"scope": "book", "book_id": book}
        ).json()["total"]
        assert after_count == before_count
        assert api.get(BASE, headers=HEADERS).json()["total"] == 0


def test_migration_v87_backfills_legacy_reader_conversations_and_creates_reader_fonts(
    authenticated_client, settings
):
    from wildstring.database import SCHEMA_VERSION, Database

    with authenticated_client(settings) as api:
        lib = create_library(api, "MigrateBooks")
        upload = api.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib["id"]},
            files={"file": ("legacy.txt", "第一章\n内容".encode(), "text/plain")},
        )
        book = upload.json()["id"]
        db = Database(settings.data_dir)
        with db.connect(write=True) as conn:
            conn.execute(
                "INSERT INTO agent_conversations(id,user_id,title,connection_id,created_at,updated_at,scope,book_id) "
                "VALUES ('legacy-book','admin','旧伴读',NULL,'2026-01-01','2026-01-01','assistant',NULL)"
            )
            conn.execute(
                "INSERT INTO agent_messages(id,conversation_id,role,content,created_at,run_id) "
                "VALUES ('legacy-msg','legacy-book','user','问一句','2026-01-01','legacy-run')"
            )
            conn.execute(
                "INSERT INTO agent_message_sources(message_id,sources) VALUES ('legacy-msg',?)",
                (json.dumps([{"kind": "reader", "scope": {"book_id": book}}]),),
            )
            conn.execute(
                "INSERT INTO agent_conversations(id,user_id,title,connection_id,created_at,updated_at,scope,book_id) "
                "VALUES ('legacy-global','admin','普通聊',NULL,'2026-01-01','2026-01-01','assistant',NULL)"
            )
            conn.execute("DROP TABLE reader_fonts")
            conn.execute("DROP INDEX agent_conversations_user_scope")
            conn.execute("PRAGMA user_version = 87")
        db.initialize()
        with db.connect(scoped=False) as conn:
            assert conn.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
            row_book = conn.execute(
                "SELECT scope, book_id FROM agent_conversations WHERE id='legacy-book'"
            ).fetchone()
            assert tuple(row_book) == ("book", book)
            row_global = conn.execute(
                "SELECT scope, book_id FROM agent_conversations WHERE id='legacy-global'"
            ).fetchone()
            assert tuple(row_global) == ("assistant", None)
            conn.execute("SELECT id FROM reader_fonts LIMIT 0")


def test_deleting_book_or_library_removes_scoped_book_conversations(authenticated_client, settings):
    with authenticated_client(settings) as api:
        lib1 = create_library(api, "DelBookLib")
        lib2 = create_library(api, "DelLib")
        b1 = api.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib1["id"]},
            files={"file": ("b1.txt", "第一章\n内容一。".encode(), "text/plain")},
        ).json()["id"]
        b2 = api.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": lib2["id"]},
            files={"file": ("b2.txt", "第一章\n内容二。".encode(), "text/plain")},
        ).json()["id"]
        global_conv = api.post(
            BASE, headers=HEADERS, json={"title": "全局对话", "scope": "assistant"}
        ).json()["id"]
        c1 = api.post(
            BASE, headers=HEADERS, json={"title": "书一对话", "scope": "book", "book_id": b1}
        ).json()["id"]
        c2 = api.post(
            BASE, headers=HEADERS, json={"title": "书二对话", "scope": "book", "book_id": b2}
        ).json()["id"]
        deleted_book = api.delete(f"/api/v1/books/{b1}", headers=HEADERS)
        assert deleted_book.status_code == 204
        assert api.get(f"{BASE}/{c1}", headers=HEADERS).status_code == 404
        assert api.get(f"{BASE}/{c2}", headers=HEADERS).status_code == 200
        assert api.get(f"{BASE}/{global_conv}", headers=HEADERS).status_code == 200
        deleted_lib = api.delete(f"/api/v1/book-libraries/{lib2['id']}", headers=HEADERS)
        assert deleted_lib.status_code in (200, 204)
        assert api.get(f"{BASE}/{c2}", headers=HEADERS).status_code == 404
        assert api.get(f"{BASE}/{global_conv}", headers=HEADERS).status_code == 200
