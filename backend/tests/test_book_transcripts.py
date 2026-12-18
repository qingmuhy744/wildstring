import asyncio
import shutil
from pathlib import Path

from mcp import Client
from test_bookshelf import HEADERS, create_library
from test_mcp_bridge import backend_bridge
from test_mcp_http import credential, rpc
from test_mcp_music import BASE, create_token, result, tool
from test_multiple_libraries import listener


def test_book_transcription_grants_chapter_audio_and_following(
    settings, authenticated_client, tmp_path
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
            "segments": [{"start": 0.25, "end": 2, "text": "第一章", "speaker": "A"}],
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

        check_review(client, book)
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


def check_review(client, book):
    scopes = ["library:read", "books:review", "drafts:write", "drafts:apply"]
    bearer = create_token(client, scopes)
    entry = {"book_id": book, "transcript_chapter": 0}
    other, _ = listener(client, [])
    assert other.get(f"/api/v1/books/{book}/audiobook/transcripts/0").status_code == 404
    plain = create_token(client, ["library:read", "drafts:write"])
    assert tool(client, plain, "get_book_detail", entry).status_code == 403
    page = result(client, bearer, "get_book_detail", entry)
    assert page["items"][0]["text"] == "第一章"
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
    token = credential(client, scopes)["token"]

    async def verify(bridge=None):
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
        await call("get_book_detail", entry | {"transcript_offset": 1}, "agent_invalid_input")
        await call("get_book_detail", entry | {"book_id": "missing"}, "book_not_found")
        await call(
            "get_book_detail", entry | {"transcript_version": 999}, "book_transcript_conflict"
        )
        return await call("create_draft", proposal | {"idempotency_key": "chapter-read-review"})

    async def run_bridge(params):
        async with Client(params) as bridge:
            return await verify(bridge)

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
    applied = result(client, bearer, "create_draft", proposal)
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
    undo = client.post(BASE + "/drafts/revert-batch", headers=HEADERS, json={"draft_ids": ids})
    assert undo.json()["reverted_ids"] == ids[::-1]
    assert result(client, bearer, "get_book_detail", entry)["items"] == page["items"]
