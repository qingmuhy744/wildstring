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

        def new(client):
            return (
                BASE + "/" + client.post(BASE, headers=HEADERS, json={"title": "读书"}).json()["id"]
            )

        def ask(client, path, r, question="海宁是谁"):
            return client.post(
                path + "/messages",
                headers=HEADERS,
                json={"reader": r, "content": question, "connection_id": "fixture"},
            )

        private, _ = listener(api, [])
        assert ask(private, new(private), scope).status_code == 404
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
        assert "最后把信" in only.json()["messages"][-1]["content"]
        assert "未来名字" not in only.text and len(prompts) == count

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
