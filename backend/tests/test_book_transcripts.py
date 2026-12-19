import asyncio
import json
import shutil
from pathlib import Path

from mcp import Client
from test_bookshelf import HEADERS, create_library
from test_mcp_bridge import backend_bridge
from test_mcp_http import credential, rpc
from test_mcp_music import BASE, create_token, result, tool
from test_multiple_libraries import listener


def test_book_transcription_grants_chapter_audio_and_following(
    settings, authenticated_client, tmp_path, monkeypatch
):
    source = tmp_path / "audio"
    folder = source / "One"
    folder.mkdir(parents=True)
    for n in (1, 2):
        shutil.copyfile(
            Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3",
            folder / f"{n}.mp3",
        )
    with authenticated_client(settings) as client:
        library = create_library(
            client, "Audio", source_roots=[str(source)], default_access="restricted"
        )["id"]
        assert client.post(f"/api/v1/book-libraries/{library}/scan", headers=HEADERS).is_success
        book = client.get("/api/v1/books", params={"library_id": library}).json()["items"][0]["id"]
        base = f"/api/v1/books/{book}/audiobook"
        jobs = "/api/v1/podcasts/transcription-jobs"
        worker = client.post(
            "/api/v1/podcasts/transcription-workers", headers=HEADERS, json={"name": "test-worker"}
        ).json()
        headers = {
            "Authorization": "Bearer " + worker["token"],
            "X-WildString-Worker-Protocol": "1",
        }
        grants = f"/api/v1/podcasts/transcription-workers/{worker['worker']['id']}/book-libraries"

        def grant(ids):
            assert client.put(grants, headers=HEADERS, json={"library_ids": ids}).is_success

        def claim(books=True, *, prefetch=False):
            return client.post(
                jobs + "/claim",
                headers=headers,
                json={
                    "capabilities": {
                        "job_types": ["audiobook" if books else "transcribe"],
                        "prefetch_only": prefetch,
                    }
                },
            )

        def enqueue(*chapters):
            return client.post(base + "/transcribe", headers=HEADERS, json={"chapters": chapters})

        assert claim().status_code == 204
        assert enqueue(0).status_code == 409
        grant([library])
        assert enqueue(0, 20).status_code == 404
        assert enqueue(0, 1, 1).json() == {"queued": 2, "skipped": 0}
        assert claim(False).status_code == 204
        job = claim().json()
        assert job["book_id"] == book and job["chapter_index"] == 0
        assert "source_audio_url" not in job and not job["extract_voiceprints"]
        assert job["audio_fetch_mode"] == "nas_only"
        assert client.get(job["nas_audio_url"], headers=headers).content.startswith(b"OggS")
        payload = {
            "job_type": "transcribe",
            "segments": [
                {"start": 0.25, "end": 2, "text": "第一章", "speaker": "A"},
                {"start": 2, "end": 3, "text": "他们曾经在港口一起看着轮船离开。", "speaker": "A"},
                {"start": 3, "end": 4, "text": "等到次日他们才知道那封信的秘密。", "speaker": "A"},
            ],
        }

        def complete():
            return client.post(
                f"{jobs}/{job['job_id']}/complete",
                headers=headers | {"Idempotency-Key": "chapter-test"},
                json=payload,
            )

        grant([])
        assert client.get(job["nas_audio_url"], headers=headers).status_code == 403
        assert complete().status_code == 403
        assert claim().status_code == 204
        assert claim(prefetch=True).status_code == 204
        grant([library])
        response = complete()
        assert response.is_success, response.text
        assert complete().json()["idempotent"]
        assert client.get(base + "/transcripts/0").json()["segments"][0]["text"] == "第一章"
        assert enqueue(0, 1).json() == {"queued": 0, "skipped": 2}
        second = client.get(base + "/transcripts/1").json()["job"]
        assert second["status"] == "queued", second
        prefetched = claim(prefetch=True).json()
        assert prefetched["job_id"] == second["id"]
        assert prefetched["book_id"] == book and prefetched["chapter_index"] == 1
        cancel = client.post(f"/api/v1/compute/jobs/{second['id']}/cancel", headers=HEADERS)
        assert cancel.is_success, cancel.text
        assert claim().status_code == 204

        service = client.app.state.agent_platform
        requests = []

        def model(actor, config, messages, **options):
            assert options == {"allow_native_search": False}
            requests.append(str(messages))
            return {"content": "船开了 [2][2][99]。" if "船呢" in str(messages) else "第一章 [1]"}

        monkeypatch.setattr(service, "connection_for", lambda *_: {})
        monkeypatch.setattr(service, "model_request", model)

        def recap(index, ms, connection="fixture", question=""):
            return client.post(
                base + "/recap",
                headers=HEADERS,
                json={
                    "chapter_index": index,
                    "position_ms": ms,
                    "connection_id": connection,
                    "question": question,
                },
            )

        assert recap(0, 1999).json()["passages"] == [] and not requests
        assert (
            client.post(
                base + "/recap", headers=HEADERS, json={"chapter_index": 0, "position_ms": 3000}
            ).status_code
            == 422
        )
        assert not requests
        lines = [
            {"chapter_index": 0, "start_ms": int(row["start"] * 1000), "text": row["text"]}
            for row in payload["segments"][:2]
        ]
        assert recap(0, 3999).json() == {"summary": "第一章", "passages": lines[:1]}
        assert recap(0, 3999, question="船呢").json() == {
            "summary": "船开了。",
            "passages": lines[1:],
        }
        assert "秘密" not in requests[-1]
        assert "轮船" in requests[0] and "秘密" not in requests[0]
        assert recap(1, 0).json()["passages"][-1]["chapter_index"] == 0
        assert recap(0, 999999).status_code == 422
        with service.database.connect() as db:
            actor = service.current_actor(db.execute("SELECT id FROM users").fetchone()[0])

        def chat(actor, config, messages, **options):
            if messages[-1]["role"] == "tool":
                assert json.loads(messages[-1]["content"])["transcript_coverage"] == {
                    "visible_chapters": 2,
                    "ready_chapters": 1,
                    "text_included": False,
                }
                assert (
                    "轮船" not in messages[-1]["content"] and "秘密" not in messages[-1]["content"]
                )
                return {"content": "已有一章逐字稿。"}
            return {
                "tool_calls": [
                    {
                        "id": "detail",
                        "type": "function",
                        "function": {
                            "name": "get_book_detail",
                            "arguments": json.dumps({"book_id": book}),
                        },
                    }
                ]
            }

        monkeypatch.setattr(service, "model_request", chat)
        response = service.model_loop(
            actor,
            {"timeout": 30},
            [{"role": "user", "content": "这本有声书有逐字稿吗？"}],
            max_calls=2,
        )
        assert response["content"] == "已有一章逐字稿。"
        book = check_review(client, book, library)
        base = f"/api/v1/books/{book}/audiobook"
        forced = {"chapters": [0], "force": True, "content_mode": "pingshu"}
        assert client.post(base + "/transcribe", headers=HEADERS, json=forced).json()["queued"] == 1
        assert (
            client.post(base + "/transcribe", headers=HEADERS, json=forced).json()["skipped"] == 1
        )
        assert claim(False).status_code == 204
        job = claim().json()
        assert job["extra_options"]["content_mode"] == "pingshu"
        assert client.get(base + "/transcripts/0").json()["segments"][0]["speaker"] == "A"
        assert complete().is_success
        assert client.get(base + "/transcripts/0").json()["segments"][0]["speaker"] == "说书人"


def check_review(client, book, library):
    scopes = ["library:read", "books:review", "drafts:write", "drafts:apply"]
    bearer = create_token(client, scopes)
    entry = {"book_id": book, "transcript_chapter": 0}
    other, editor_id = listener(client, [], profile="editor")
    assert other.get(f"/api/v1/books/{book}/audiobook/transcripts/0").status_code == 404
    plain = create_token(client, ["library:read", "drafts:write"])
    assert tool(client, plain, "get_book_detail", entry).status_code == 403
    page = result(client, bearer, "get_book_detail", entry)
    assert page["items"][0]["text"] == "第一章"
    assert (
        other.post(
            f"/api/v1/books/{book}/audiobook/recap",
            headers=HEADERS,
            json={"chapter_index": 0, "position_ms": 3000, "connection_id": "fixture"},
        ).status_code
        == 404
    )
    collection = create_library(client, "Collection", default_access="restricted")["id"]
    ref = client.post(
        "/api/v1/books/upload",
        headers=HEADERS,
        data={"library_id": collection},
        files={
            "file": (
                "collection.txt",
                (
                    "第一章 远行\n他们曾经在港口一起看着轮船离开。\n"
                    + "正文" * 1800
                    + "\n第二章 归来\n等到次日他们才知道那封信的秘密。"
                ).encode(),
                "text/plain",
            )
        },
    ).json()["id"]
    match = entry | {"reference_book_id": ref}
    assert tool(client, bearer, "get_book_detail", match).status_code == 403
    scopes.append("books:text")
    bearer = create_token(client, scopes)
    found = result(client, bearer, "get_book_detail", match)["reference"]
    assert found["range"] == [0, 1] and found["hits"] == 2 and "正文" not in str(found)
    revision = found["reference_revision"]
    read = match | {
        "reference_spine": 0,
        "reference_revision": revision,
        "transcript_version": page["transcript_version"],
        "job_id": page["job_id"],
    }
    assert (
        tool(client, bearer, "get_book_detail", read | {"reference_revision": "stale"}).status_code
        == 409
    )
    review = {
        "book_id": book,
        "chapter_index": 0,
        "transcript_version": page["transcript_version"],
        "job_id": page["job_id"],
        "patches": [{"index": 0, "text": "第一章，重逢。"}],
    }
    proposal = {
        "kind": "book_transcript_review",
        "title": "章节审校",
        "payload": review,
        "summary": False,
        "evidence": [{"source": "录音", "summary": "对照校正"}],
    }
    assert (
        tool(
            client,
            bearer,
            "create_draft",
            proposal
            | {"payload": review | {"patches": [{"index": 0, "text": "动时间", "start": 2}]}},
        ).status_code
        == 422
    )
    with_reference = review | {"reference_book_id": ref, "reference_revision": revision}
    assert (
        tool(
            client,
            bearer,
            "create_draft",
            proposal | {"payload": with_reference | {"reference_revision": "stale"}},
        ).status_code
        == 409
    )
    assert client.put(
        f"/api/v1/book-libraries/{library}/access/{editor_id}",
        headers=HEADERS,
        json={"granted": True},
    ).is_success
    token = credential(other, scopes)["token"]

    async def verify(bridge=None, *, restricted=False):
        async def call(name, params, error=None):
            if bridge:
                reply = await bridge.call_tool(name, params)
                failed, text, value = (
                    reply.is_error,
                    reply.content[0].text,
                    reply.structured_content,
                )
            else:
                reply = rpc(
                    client, token, "tools/call", {"name": name, "arguments": params}
                ).json()["result"]
                failed, text, value = (
                    reply.get("isError"),
                    reply["content"][0]["text"],
                    reply.get("structuredContent"),
                )
            if error:
                assert failed and error in text, text
                return None
            assert not failed, text
            return value["result"]

        assert await call("get_book_detail", entry) == page
        if restricted:
            await call("get_book_detail", match, "book_not_found")
            return None
        assert (await call("get_book_detail", match))["reference"] == found
        first = (await call("get_book_detail", read))["reference"]
        assert first["next_offset"] == 3000 and "秘密" not in first["text"]
        last = (await call("get_book_detail", read | {"reference_offset": first["next_offset"]}))[
            "reference"
        ]
        assert last["next_offset"] is None and len(last["text"]) + 3000 == first["total"]
        await call("get_book_detail", match | {"reference_book_id": "missing"}, "book_not_found")
        await call(
            "get_book_detail", read | {"reference_revision": "stale"}, "reader_edition_changed"
        )
        await call("get_book_detail", entry | {"transcript_offset": 1}, "agent_invalid_input")
        await call("get_book_detail", entry | {"book_id": "missing"}, "book_not_found")
        await call(
            "get_book_detail", entry | {"transcript_version": 999}, "book_transcript_conflict"
        )
        return await call("create_draft", proposal | {"idempotency_key": "chapter-read-review"})

    async def run_bridge(params, *, restricted=False):
        async with Client(params) as bridge:
            return await verify(bridge, restricted=restricted)

    asyncio.run(verify(restricted=True))
    with backend_bridge(client, token) as params:
        asyncio.run(run_bridge(params, restricted=True))
    token = credential(client, scopes)["token"]
    pending = asyncio.run(verify())
    with backend_bridge(client, token) as params:
        assert asyncio.run(run_bridge(params))["id"] == pending["id"]
    assert pending["status"] == "pending"
    assert tool(client, plain, "get_draft", {"draft_id": pending["id"]}).status_code == 403
    assert result(client, plain, "list_drafts")["items"] == []
    assert client.put(
        BASE + "/application-policy",
        headers=HEADERS,
        json={"version": 1, "mode": "automatic", "kinds": ["book_transcript_review"]},
    ).is_success
    write_only = create_token(client, ["library:read", "books:review", "drafts:write"])
    assert result(client, write_only, "create_draft", proposal)["status"] == "pending"
    applied = result(client, bearer, "create_draft", proposal | {"payload": with_reference})
    assert applied["status"] == "applied", applied
    assert applied["result"]["application_mode"] == "automatic"
    assert result(client, bearer, "get_book_detail", entry)["items"][0]["text"] == "第一章，重逢。"
    assert tool(client, bearer, "create_draft", proposal).status_code == 409
    # A correction can deliberately restore the ASR wording before a later review.
    ids = [applied["id"]]
    for text in ("第一章", "第一章，归来。"):
        current = result(client, bearer, "get_book_detail", entry)
        change = review | {
            "transcript_version": current["transcript_version"],
            "patches": [{"index": 0, "text": text}],
        }
        ids.append(result(client, bearer, "create_draft", proposal | {"payload": change})["id"])
    ebook = client.post(
        "/api/v1/books/upload",
        headers=HEADERS,
        data={"library_id": library},
        files={"file": ("paired.txt", "第一章 重逢。".encode(), "text/plain")},
    ).json()["id"]
    url = f"/api/v1/books/{ebook}"
    paired = client.post(url + "/pair", headers=HEADERS, json={"other_book_id": book})
    assert paired.is_success, paired.text
    assert (
        client.get(url + "/audiobook/transcripts/0").json()["segments"][0]["text"]
        == "第一章，归来。"
    )
    split = client.post(url + "/split", headers=HEADERS, json={"carrier": "audiobook"})
    assert split.is_success, split.text
    entry["book_id"] = split.json()["id"]
    moved = result(client, bearer, "get_book_detail", entry)
    assert moved["job_id"] == page["job_id"] and moved["items"][0]["text"] == "第一章，归来。"
    undo = client.post(BASE + "/drafts/revert-batch", headers=HEADERS, json={"draft_ids": ids})
    assert undo.json()["reverted_ids"] == ids[::-1]
    assert result(client, bearer, "get_book_detail", entry)["items"] == page["items"]
    return entry["book_id"]


def test_collection_match_drops_ambiguous_and_reversed_phrases():
    from wildstring.books.references import locate

    a, b, c = "不是每一种声音都能抵达岸边", "他们抬头看着天空中的一颗星", "回程的第一班火车刚刚出发"
    segments = [{"text": t} for t in [a, b, c]]
    chapters = [(0, [{"text": t, "block_index": i} for i, t in enumerate([a, c, b, a])])]
    assert locate(segments, chapters)["range"] is None


def test_listening_window_stops_at_cutoff_and_uses_only_needed_chapter_tail(monkeypatch):
    from wildstring.books import transcripts

    class Chapters:
        def execute(self, *args):
            return self

        def fetchall(self):
            return [{"chapter_index": i, "duration_ms": 600_000} for i in (1, 0)]

    def lines(db, book_id, chapter):
        return [{"start": t, "end": t + 5, "text": str(t)} for t in range(0, 600, 10)]

    monkeypatch.setattr(transcripts, "completed_segments", lines)
    body = transcripts.RecapRequest(chapter_index=1, position_ms=122_000, connection_id="fixture")
    passages = transcripts.listening_evidence(Chapters(), "book", body)
    assert [p["text"] for p in passages] == [
        str(i) for i in (*range(430, 600, 10), *range(0, 120, 10))
    ]
    body.position_ms = 420_000
    current = transcripts.listening_evidence(Chapters(), "book", body)
    assert all(p["chapter_index"] == 1 for p in current)
    assert current[0]["start_ms"] == 120_000
    assert transcripts.listening_answer("臆测 [94]", current)["summary"] is None
