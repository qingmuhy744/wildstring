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


def test_locate_and_align_handle_homophone_typos():
    from wildstring.books.references import align_chapter_blocks, locate

    orig_blocks = [
        "夜色渐深众人围坐在破庙的篝火旁边低声商议明天的行程安排。",
        "吴邪翻开爷爷留下的战国帛书仔细辨认上面模糊不清的古老篆文。",
        "王胖子拿着手电筒照向墙角的青铜鼎发现底座刻着奇怪的云纹符号。",
        "闷油瓶默默站起身子走到庙门边侧耳倾听外面山风吹过树林的动静。",
        "远处突然传来几声沉闷的响动像是有什么重物滚下了陡峭的山坡。",
        "大家立刻熄灭篝火紧握工具小心翼翼地朝着声音传来的方向挪动。",
        "借着微弱的月光他们看见石碑后面露出了一道狭窄而漆黑的盗洞。",
        "那洞口边缘的泥土显然刚被翻动不久还留着清晰的铲痕与新鲜脚印。",
        "吴邪蹲下身子用指尖捻起一点湿润的黄土闻到一股浓重的铁锈气味。",
        "王胖子压低嗓音提醒众人先检查装备绳索与备用电池再决定是否下去。",
        "闷油瓶没有多说一句话只是解下腰间的登山绳牢牢系在旁边的古树上。",
        "山风卷着落叶掠过荒草地众人深吸一口气准备踏入未知的地下墓室。",
    ]
    # Replace roughly every 5th char with a homophone typo so no 8-char exact span survives.
    typo_segments = [
        "夜色渐身众人围作在破庙的篝火旁边滴声商议明天的行城安排",
        "无邪翻开爷爷流下的战国帛书仔细变认上面模糊不请的古老篆文",
        "王胖子拿着手电通照向墙脚的青铜鼎发现底座克着奇怪的云纹符好",
        "闷油瓶默默站起生子走到庙门边侧耳轻听外面山风吹国树林的动静",
        "远处突然传来几声沉闷的象动像是有什么重物滚下了陡峭的山泊",
        "大家立刻熄灭篝火紧握工具小心奕奕地朝着声音传来的方像挪动",
        "借着微弱的月光他们看见石碑后面露出了一道狭窄而漆黑的道洞",
        "那洞口边缘的泥土显然刚被翻动不久还留着请晰的铲痕与新鲜脚印",
        "无邪蹲下身子用指尖捻起一点湿润的黄土文到一股浓重的铁锈气位",
        "王胖子压低嗓音提醒众人先检查装备绳索与被用电池再决定是否夏去",
        "闷油瓶没有多说一句话只是解下腰间的登山绳牢牢系在旁边的古树桑",
        "山风卷着落叶掠过荒草地众人深吸一口气准备踏入未知的地下幕室",
    ]
    chapters = [
        (i, [{"block_index": 0, "text": f"无关的第{i}章开篇内容讲述江南水乡集市热闹非凡的景象。"}])
        for i in range(4)
    ]
    chapters.append((4, [{"block_index": i, "text": t} for i, t in enumerate(orig_blocks)]))
    chapters.extend(
        (i, [{"block_index": 0, "text": f"无关的第{i}章结尾描述秋日草原牧羊人归途所见的落日。"}])
        for i in range(5, 10)
    )
    segments = [
        {"start": i * 5.0, "end": (i + 1) * 5.0, "text": t} for i, t in enumerate(typo_segments)
    ]
    matched = locate(segments, chapters)
    assert matched["status"] == "matched", matched
    assert matched["range"] == [4, 4]
    anchors = align_chapter_blocks(segments, chapters[4][1])
    assert len(anchors) >= 10
    assert [a["block_index"] for a in anchors] == sorted(a["block_index"] for a in anchors)
    assert [a["start_ms"] for a in anchors] == sorted(a["start_ms"] for a in anchors)


def test_locate_handles_multi_chapter_track_and_multi_track_chapter():
    from wildstring.books.references import align_chapter_blocks, locate

    ch1 = [
        {"block_index": 0, "text": "清晨的码头飘着咸湿海雾，旧渔船在木桩边缓缓摇晃。"},
        {"block_index": 1, "text": "老周把铁锚收进舱底，又仔细擦亮了铜制罗盘的玻璃面。"},
    ]
    ch2 = [
        {"block_index": 0, "text": "正午时分船队穿过礁石海峡，白色海鸥贴着浪尖盘旋鸣叫。"},
        {"block_index": 1, "text": "甲板上的年轻水手第一次望见远方起伏的火山岛轮廓。"},
        {"block_index": 2, "text": "傍晚暴雨骤降，帆布在强风里剧烈抖动发出低沉轰响。"},
        {"block_index": 3, "text": "众人齐心收拢主帆，靠着灯塔微光安全驶入避风港湾。"},
    ]
    ch3 = [
        {"block_index": 0, "text": "次日天色放晴，港湾集市上摆满了晒干的海带与青瓷碗。"},
        {"block_index": 1, "text": "老周在茶馆里展开泛黄海图，指着北侧的暗礁标记停顿良久。"},
    ]
    book = [
        (0, [{"block_index": 0, "text": "序言介绍群岛气候与航海季风的季节变化规律。"}]),
        (1, ch1),
        (2, ch2),
        (3, ch3),
    ]

    multi_ch_segs = [
        {"start": i * 4.0, "end": (i + 1) * 4.0, "text": t}
        for i, t in enumerate([b["text"] for b in ch1 + ch2[:2] + ch3])
    ]
    span = locate(multi_ch_segs, book)
    assert span["status"] == "matched"
    assert span["range"] == [1, 3]

    track_a = [
        {"start": i * 3.0, "end": (i + 1) * 3.0, "text": b["text"]} for i, b in enumerate(ch2[:2])
    ]
    track_b = [
        {"start": i * 3.0, "end": (i + 1) * 3.0, "text": b["text"]} for i, b in enumerate(ch2[2:])
    ]
    a_blocks = {a["block_index"] for a in align_chapter_blocks(track_a, ch2)}
    b_blocks = {a["block_index"] for a in align_chapter_blocks(track_b, ch2)}
    assert a_blocks == {0, 1}
    assert b_blocks == {2, 3}
    assert a_blocks.isdisjoint(b_blocks)


def test_align_skips_abridged_blocks_without_interpolation():
    from wildstring.books.references import align_chapter_blocks

    blocks = [
        {"block_index": 0, "text": "他推开斑驳的木门走进寂静的旧书库。"},
        {"block_index": 1, "text": "窗台上积着厚厚的灰尘，阳光照见飞舞的细屑。"},
        {"block_index": 2, "text": "被演播删节的一段关于馆长年轻时在北平求学的往事。"},
        {"block_index": 3, "text": "另一段删节内容详述书库建筑在上世纪三十年代的修缮。"},
        {"block_index": 4, "text": "最终他在最底层的橡木柜里摸到了那本蓝色硬皮日记。"},
    ]
    segments = [
        {"start": 0.0, "end": 4.0, "text": blocks[0]["text"]},
        {"start": 4.0, "end": 8.0, "text": blocks[1]["text"]},
        {"start": 8.0, "end": 12.0, "text": blocks[4]["text"]},
    ]
    aligned = align_chapter_blocks(segments, blocks)
    assert [a["block_index"] for a in aligned] == [0, 1, 4]


def test_locate_rejects_heavily_rewritten_pingshu_and_unrelated_book():
    from wildstring.books.references import locate

    ebook = [
        (
            i,
            [
                {"block_index": 0, "text": f"朝廷下旨征调粮草，大军连夜拔营奔赴边关要塞第{i}回。"},
                {"block_index": 1, "text": f"将军在帐中审视兵书与舆图，思考破敌之策第{i}段。"},
            ],
        )
        for i in range(5)
    ]
    pingshu = [
        {"start": i * 5.0, "end": (i + 1) * 5.0, "text": text}
        for i, text in enumerate(
            [
                "各位听众朋友大家好欢迎继续收听今天的原创脱口秀节目。",
                "说到吃饭这件事呀咱们南方人和北方人的口味差别可真不小。",
                "昨天我去菜市场买了几斤西红柿回来顺手炖了一锅土豆牛腩。",
                "吃完饭下楼散步正好遇见隔壁老李牵着他的金毛犬在遛弯呢。",
                "大家如果喜欢这段闲聊记得点赞收藏我们下周同一时间再见。",
            ]
        )
    ]
    res = locate(pingshu, ebook)
    assert res["status"] == "insufficient"
    assert res["range"] is None
    assert res["anchors"] == []


def test_locate_541_chapter_omnibus_performance():
    import time

    from wildstring.books.references import locate

    # Build 541 chapters with distinct lexical fingerprints so IDF behaves realistically.
    chapters = []
    for sp in range(541):
        blocks = [
            {
                "block_index": bi,
                "text": (
                    f"第{sp}卷第{bi}节记录了学者在序号{sp}号观测站观察气象变化的过程，"
                    f"风速指标为{sp * 7 + bi}，气压读数波动并配合云层记录。"
                ),
            }
            for bi in range(15)
        ]
        chapters.append((sp, blocks))
    target = 317
    segments = [
        {
            "start": bi * 4.0,
            "end": (bi + 1) * 4.0,
            "text": (
                f"第{target}卷第{bi}节纪录了学者在序好{target}号观测站观查气象变化的过成，"
                f"风速指票为{target * 7 + bi}，气压度数波动并配和云层纪录。"
            ),
        }
        for bi in range(15)
    ]
    started = time.perf_counter()
    res = locate(segments, chapters)
    elapsed = time.perf_counter() - started
    assert res["status"] == "matched", res
    assert res["range"] == [target, target]
    assert elapsed < 1.5, f"541-chapter locate took {elapsed:.3f}s"


def test_builtin_chat_inherits_account_review_scopes(
    settings, authenticated_client, tmp_path, monkeypatch
):

    source = tmp_path / "audio_chat"
    folder = source / "ChatBook"
    folder.mkdir(parents=True)
    shutil.copyfile(
        Path(__file__).resolve().parents[2] / "tests/fixtures/audio/playback.mp3",
        folder / "1.mp3",
    )
    with authenticated_client(settings) as client:
        library = create_library(
            client, "ChatAudio", source_roots=[str(source)], default_access="all"
        )["id"]
        assert client.post(f"/api/v1/book-libraries/{library}/scan", headers=HEADERS).is_success
        book = client.get(
            "/api/v1/books", params={"library_id": library, "format": "audiobook"}
        ).json()["items"][0]["id"]
        ebook = client.post(
            "/api/v1/books/upload",
            headers=HEADERS,
            data={"library_id": library},
            files={
                "file": (
                    "ref.txt",
                    "第一章\n他们曾经在港口看着轮船缓缓离开。".encode(),
                    "text/plain",
                )
            },
        ).json()["id"]
        worker = client.post(
            "/api/v1/podcasts/transcription-workers", headers=HEADERS, json={"name": "chat-worker"}
        ).json()
        w_headers = {
            "Authorization": "Bearer " + worker["token"],
            "X-WildString-Worker-Protocol": "1",
        }
        assert client.put(
            f"/api/v1/podcasts/transcription-workers/{worker['worker']['id']}/book-libraries",
            headers=HEADERS,
            json={"library_ids": [library]},
        ).is_success
        # Announce audiobook capability before enqueueing.
        assert (
            client.post(
                "/api/v1/podcasts/transcription-jobs/claim",
                headers=w_headers,
                json={"capabilities": {"job_types": ["audiobook"]}},
            ).status_code
            == 204
        )
        enq = client.post(
            f"/api/v1/books/{book}/audiobook/transcribe", headers=HEADERS, json={"chapters": [0]}
        )
        assert enq.is_success, enq.text
        job = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            headers=w_headers,
            json={"capabilities": {"job_types": ["audiobook"]}},
        ).json()
        assert client.post(
            f"/api/v1/podcasts/transcription-jobs/{job['job_id']}/complete",
            headers=w_headers | {"Idempotency-Key": "chat-complete"},
            json={
                "job_type": "transcribe",
                "segments": [
                    {"start": 0.0, "end": 3.0, "text": "第一章", "speaker": "A"},
                    {
                        "start": 3.0,
                        "end": 6.0,
                        "text": "他们曾经在港口看着轮船缓缓离开。",
                        "speaker": "A",
                    },
                ],
            },
        ).is_success

        service = client.app.state.agent_platform
        with service.database.connect() as db:
            owner_id = db.execute("SELECT id FROM users WHERE profile='owner'").fetchone()[0]
            owner_actor = service.current_actor(owner_id)
        seen = {}

        def owner_model(actor, config, messages, **options):
            if len(seen) == 0:
                seen["step"] = 1
                return {
                    "tool_calls": [
                        {
                            "id": "read_t",
                            "type": "function",
                            "function": {
                                "name": "get_book_detail",
                                "arguments": json.dumps(
                                    {
                                        "book_id": book,
                                        "transcript_chapter": 0,
                                        "reference_book_id": ebook,
                                    }
                                ),
                            },
                        }
                    ]
                }
            payload = json.loads(messages[-1]["content"])
            seen["page"] = payload
            if seen.get("step") == 1:
                seen["step"] = 2
                return {
                    "tool_calls": [
                        {
                            "id": "draft_t",
                            "type": "function",
                            "function": {
                                "name": "create_draft",
                                "arguments": json.dumps(
                                    {
                                        "kind": "book_transcript_review",
                                        "title": "聊天校订",
                                        "payload": {
                                            "book_id": book,
                                            "chapter_index": 0,
                                            "job_id": payload["job_id"],
                                            "transcript_version": payload["transcript_version"],
                                            "patches": [{"index": 0, "text": "第一章 启程"}],
                                        },
                                        "evidence": [{"source": "原文对照", "summary": "补全章名"}],
                                    }
                                ),
                            },
                        }
                    ]
                }
            return {"content": "已提交校订草案。"}

        monkeypatch.setattr(service, "model_request", owner_model)
        ans = service.model_loop(
            owner_actor, {"timeout": 30}, [{"role": "user", "content": "校订第 0 章"}], max_calls=3
        )
        assert ans["content"] == "已提交校订草案。"
        assert (
            seen["page"].get("kind") == "book_transcript_review"
            or len(ans.get("draft_ids", [])) == 1
        )

        # Listener cannot invoke transcript review via built-in chat.
        listener(client, [])
        with service.database.connect() as db:
            listener_id = db.execute("SELECT id FROM users WHERE profile='listener'").fetchone()[0]
        listener_actor = service.current_actor(listener_id)
        denied = {}

        def listener_model(actor, config, messages, **options):
            if "error" not in denied and messages[-1]["role"] != "tool":
                return {
                    "tool_calls": [
                        {
                            "id": "try_t",
                            "type": "function",
                            "function": {
                                "name": "get_book_detail",
                                "arguments": json.dumps({"book_id": book, "transcript_chapter": 0}),
                            },
                        }
                    ]
                }
            denied["result"] = json.loads(messages[-1]["content"])
            return {"content": "无权限。"}

        monkeypatch.setattr(service, "model_request", listener_model)
        service.model_loop(
            listener_actor, {"timeout": 30}, [{"role": "user", "content": "看逐字稿"}], max_calls=2
        )
        assert denied["result"]["error_code"] == "agent_scope_required"
