"""End-to-end speaker claims using synthetic transcripts and unit vectors."""

import json

from wildstring.database import Database
from wildstring.library.repository import now
from wildstring.podcast_people import reset_episode

API = "/api/v1/podcasts"
WEB = {"X-Wildstring-Client": "web"}


def _seed(
    settings, episode, show="show", *, vector=(1, 0), model="voice-v1", seconds=4, override=False
):
    lines = [
        {"speaker": "A", "start": 0, "end": seconds, "text": "一"},
        {"speaker": "A", "start": 5, "end": 5.5, "text": "二"},
        {"speaker": "B", "start": 10, "end": 14, "text": "三"},
    ]
    raw = json.dumps(lines)
    if override:
        lines[1]["speaker_override"] = "单段修正"
    with Database(settings.data_dir).connect(write=True) as db:
        db.execute(
            """INSERT OR IGNORE INTO podcasts (id,title,author,feed_url,created_at)
               VALUES (?,?, '主持人',?,?)""",
            (show, show, f"https://example.org/{show}", now()),
        )
        db.execute(
            """INSERT INTO podcast_episodes(id,podcast_id,guid,title,audio_url,created_at)
               VALUES (?,?,?,?,?,?)""",
            (episode, show, episode, episode, f"https://example.org/{episode}", now()),
        )
        db.execute(
            """INSERT INTO podcast_episode_transcripts(
               episode_id,status,embedding_model,embedding_dim,segment_count,speaker_count,
               raw_segments_json,polished_segments_json,cluster_embeddings_json,speaker_map_json,updated_at)
               VALUES (?,'ready',?,?,3,2,?,?,?,?,?)""",
            (
                episode,
                model,
                len(vector),
                raw,
                json.dumps(lines) if override else None,
                json.dumps({"A": {"embedding": vector}, "B": {"embedding": [0, 1]}}),
                json.dumps({"A": "嘉宾", "B": "主播"}),
                now(),
            ),
        )


def _speakers(episode):
    return f"{API}/episodes/{episode}/speakers"


def _patch(client, episode, action, version=1, **kwargs):
    return client.patch(
        _speakers(episode),
        headers=WEB,
        json={
            "transcript_version": version,
            "changes": [{"action": action, "speaker_id": "A", **kwargs}],
        },
    )


def _claim(client, episode, name="小林", remember=True):
    result = _patch(client, episode, "create", name=name, remember=remember)
    assert result.status_code == 200, result.text
    return result.json()["speakers"][0]["person_id"]


def _request(preview, **scope):
    return {
        **scope,
        "preview_digest": preview["preview_digest"],
        "matches": [
            {k: hit[k] for k in ("episode_id", "speaker_id", "transcript_version")}
            for hit in preview["matches"]
        ],
    }


def test_speaker_correction_preserves_overrides_raw_and_review(settings, authenticated_client):
    with authenticated_client(settings) as client:
        _seed(settings, "a", override=True)
        assert _patch(client, "a", "create", name="林", remember=True).status_code == 422
        renamed = _patch(client, "a", "rename", name="小林").json()
        assert not renamed["people"]
        assert renamed["speakers"][0]["reason"] == "line_override"
        assert _patch(client, "a", "rename", name="旧版本").status_code == 409
        assert _patch(client, "a", "split", 2, name="林", segment_indices=[0, 1]).status_code == 422
        assert _patch(client, "a", "split", 2, name="林", segment_indices=[2]).status_code == 422
        result = _patch(client, "a", "split", 2, name="小张", segment_indices=[0]).json()
        assert len(result["speakers"]) == 3
        assert not result["speakers"][0]["has_voice"]
        result = _patch(client, "a", "merge", 3, target_speaker_id="B").json()
        assert len(result["speakers"]) == 2
        assert result["transcript_version"] == 4
        playback = client.get(API + "/episodes/a/transcript").json()["transcript"]["segments"]
        assert [s["speaker"] for s in playback] == ["小张", "单段修正", "主播"]
        with Database(settings.data_dir).connect() as db:
            transcript = db.execute("SELECT * FROM podcast_episode_transcripts").fetchone()
            assert json.loads(transcript["raw_segments_json"])[0]["speaker"] == "A"
            assert transcript["review_scope"] == "none"
            assert db.execute("SELECT count(*) FROM podcast_people").fetchone()[0] == 0


def test_confirmed_samples_model_duration_ties_rejection_and_reset(settings, authenticated_client):
    with authenticated_client(settings) as client:
        for episode in ("a", "b", "c", "d"):
            _seed(settings, episode)
        _seed(settings, "short", seconds=1)
        _seed(settings, "different", model="voice-v2")
        _seed(settings, "dimension", vector=(1, 0, 0))
        _seed(settings, "empty", vector=(0, 0))

        def first(episode):
            return client.get(_speakers(episode)).json()["speakers"][0]

        person = _claim(client, "a", remember=False)
        assert first("b")["reason"] == "no_samples"
        result = _patch(client, "a", "bind", 2, person_id=person, remember=True)
        assert "sample_json" not in result.text and "embedding" not in result.text
        assert first("b")["reason"] == "confirm"
        assert first("short")["reason"] == "short_speech"
        assert first("different")["reason"] == first("dimension")["reason"] == "incompatible_model"
        assert first("empty")["reason"] == "missing_voice"
        assert _patch(client, "short", "bind", person_id=person, remember=True).status_code == 422
        assert _patch(client, "b", "reject", person_id=person).status_code == 200
        assert first("b")["reason"] == "rejected"
        _claim(client, "c", "小周")
        assert first("d")["reason"] == "ambiguous"
        assert first("d")["person_id"] is None
        assert len(first("d")["candidates"]) == 2
        with Database(settings.data_dir).connect(write=True) as db:
            reset_episode(db, "c")
        assert first("d")["reason"] == "confirm"
        assert _patch(client, "a", "bind", 3, person_id=person, remember=False).status_code == 200
        assert first("d")["reason"] == "no_samples"


def test_preview_scope_conflict_atomic_apply_and_conditional_undo(settings, authenticated_client):
    with authenticated_client(settings) as client:
        for episode in ("a", "b", "c", "d"):
            _seed(settings, episode)
        _seed(settings, "e", "other")
        person = _claim(client, "a")
        path = API + "/people/" + person

        def post(suffix, body):
            return client.post(path + "/matches/" + suffix, headers=WEB, json=body)

        scope = {"episode_id": "a"}
        preview = post("preview", scope).json()
        assert {hit["episode_id"] for hit in preview["matches"]} == {"b", "c", "d"}
        assert not client.get(_speakers("e")).json()["people"]
        assert client.get(_speakers("e") + "?cross_podcast=true").json()["people"]
        payload = _request(preview, **scope)
        assert post("apply", payload | {"preview_digest": "0" * 64}).status_code == 409
        assert post("apply", payload | {"cross_podcast": True}).status_code == 409
        assert post("apply", payload | {"matches": payload["matches"] * 2}).status_code == 409
        _patch(client, "d", "rename", name="不改")
        assert post("apply", payload).status_code == 409
        scope["cross_podcast"] = True
        preview = post("preview", scope).json()
        assert {hit["episode_id"] for hit in preview["matches"]} == {"b", "c", "e"}
        applied = post("apply", _request(preview, **scope)).json()
        assert applied["applied"] == 3
        assert post("apply", _request(preview, **scope)).status_code == 409
        for episode in ("b", "c", "e"):
            result = client.get(_speakers(episode)).json()["speakers"][0]
            assert not result["remembered"] and result["person_id"] == person
        assert _patch(client, "b", "rename", 2, name="新名字").status_code == 200
        undo = applied["batch_id"] + "/undo"
        reverted = post(undo, {}).json()
        assert reverted["restored"] == 2 and reverted["skipped"] == 1
        assert post(undo, {}).status_code == 409
        assert client.get(_speakers("b")).json()["speakers"][0]["name"] == "新名字"
        assert client.get(_speakers("c")).json()["speakers"][0]["name"] == "嘉宾"
        assert len(client.get(path).json()["appearances"]) == 1


def test_readers_only_see_permitted_appearances(settings, authenticated_client):
    with authenticated_client(settings) as client:
        _seed(settings, "a")
        _seed(settings, "b", "private")
        _seed(settings, "c", "private")
        person = _claim(client, "a")
        hidden = _claim(client, "c", "小周")
        _patch(client, "b", "bind", person_id=person)
        login = {"username": "reader", "password": "reader-password-123"}
        uid = client.post(
            "/api/v1/manage/users", json=login | {"profile": "listener"}, headers=WEB
        ).json()["id"]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "INSERT INTO podcast_user_catalog(user_id,podcast_id) VALUES (?,?)", (uid, "show")
            )
        client.post("/api/v1/auth/logout", headers=WEB)
        client.post("/api/v1/auth/login", json=login, headers=WEB)
        assert client.get(_speakers("b")).status_code == 404
        assert client.get(_speakers("a")).status_code == 403
        for suffix in ("/people", "/people/discovery"):
            assert client.get(API + "/show" + suffix).status_code == 403
            assert client.get(API + "/private" + suffix).status_code == 404
        assert _patch(client, "a", "rename", 2, name="越权").status_code == 403
        assert client.get(API + "/people/" + hidden).status_code == 404
        path = API + "/people/" + person
        profile = client.get(path).json()
        assert [a["episode_id"] for a in profile["appearances"]] == ["a"]
        assert profile["batches"] == []
        assert (
            client.post(
                path + "/matches/preview", json={"episode_id": "a"}, headers=WEB
            ).status_code
            == 403
        )


def test_worker_reuses_polished_groups_and_full_replacement_invalidates_claims(
    settings, authenticated_client
):
    with authenticated_client(settings) as client:
        _seed(settings, "a", override=True)
        _seed(settings, "b")
        split = _patch(client, "a", "split", name="小林", segment_indices=[0]).json()
        speaker = split["speakers"][0]["speaker_id"]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE podcast_episode_transcripts SET review_scope='complete' WHERE episode_id='a'"
            )
        token = client.post(
            API + "/transcription-workers", json={"name": "voice-test"}, headers=WEB
        ).json()["token"]
        headers = {"Authorization": "Bearer " + token, "X-WildString-Worker-Protocol": "1"}

        def worker(job_type):
            queued = client.post(
                API + "/episodes/a/transcribe",
                json={"job_type": job_type, "force": True},
                headers=WEB,
            )
            assert queued.status_code == 200
            claim = client.post(
                API + "/transcription-jobs/claim",
                json={
                    "worker_name": "voice-test",
                    "protocol_version": 1,
                    "capabilities": {"job_types": [job_type]},
                },
                headers=headers,
            ).json()
            if job_type == "voiceprint_only":
                assert claim["input_segments"][0]["cluster_id"] == speaker
            body = {
                "protocol_version": 1,
                "job_type": job_type,
                "worker_name": "voice-test",
                "embedding_model": "voice-v1",
                "cluster_embeddings": {speaker: {"embedding": [1, 0]}},
                "segments": [
                    {"start": 0, "end": 4, "speaker": "A", "text": "新内容", "cluster_id": speaker}
                ],
            }
            job_id = claim["job_id"]
            complete = client.post(
                f"{API}/transcription-jobs/{job_id}/complete",
                json=body,
                headers=headers | {"Idempotency-Key": job_id},
            )
            assert complete.status_code == 200, complete.text

        worker("voiceprint_only")
        after = client.get(_speakers("a")).json()
        assert after["speakers"][0]["can_remember"]
        assert after["speakers"][0]["reason"] == "confirmed"
        with Database(settings.data_dir).connect() as db:
            assert (
                db.execute(
                    "SELECT review_scope FROM podcast_episode_transcripts WHERE episode_id='a'"
                ).fetchone()[0]
                == "complete"
            )
        rendered = client.get(API + "/episodes/a/transcript").json()["transcript"]["segments"]
        assert [s["speaker"] for s in rendered][:2] == ["小林", "单段修正"]
        claim = client.patch(
            _speakers("a"),
            headers=WEB,
            json={
                "transcript_version": after["transcript_version"],
                "changes": [
                    {"speaker_id": speaker, "action": "create", "name": "小林", "remember": True}
                ],
            },
        )
        assert claim.status_code == 200, claim.text
        assert client.get(_speakers("b")).json()["speakers"][0]["reason"] == "confirm"
        worker("transcribe")
        assert client.get(_speakers("b")).json()["speakers"][0]["reason"] == "no_samples"
        assert client.get(_speakers("a")).json()["speakers"][0]["person_id"] is None


def test_full_transcription_recognizes_only_clear_same_show_matches(settings, authenticated_client):
    with authenticated_client(settings) as client:
        for episode in ("trusted", "new", "later", "tie"):
            _seed(settings, episode)
        _seed(settings, "other", "private")
        _claim(client, "other", "其他节目")
        person = _claim(client, "trusted")
        token = client.post(
            API + "/transcription-workers", json={"name": "recognizer"}, headers=WEB
        ).json()["token"]
        headers = {"Authorization": "Bearer " + token, "X-WildString-Worker-Protocol": "1"}

        def replace(episode):
            client.post(
                API + f"/episodes/{episode}/transcribe", json={"force": True}, headers=WEB
            ).raise_for_status()
            claim = client.post(
                API + "/transcription-jobs/claim",
                json={
                    "worker_name": "recognizer",
                    "protocol_version": 1,
                    "capabilities": {"job_types": ["transcribe"]},
                },
                headers=headers,
            ).json()
            vectors = {"clear": [4, 3], "maybe": [1, 1], "unknown": [0, 1], "short": [1, 0]}
            body = {
                "protocol_version": 1,
                "worker_name": "recognizer",
                "job_type": "transcribe",
                "embedding_model": "voice-v1",
                "cluster_embeddings": {
                    cid: {"embedding": v, "duration": 1 if cid == "short" else 4}
                    for cid, v in vectors.items()
                },
                "segments": [
                    {"start": i * 5, "end": i * 5 + 4, "speaker": cid, "text": cid}
                    for i, cid in enumerate(vectors)
                ],
            }
            job = claim["job_id"]
            for _ in range(2):
                client.post(
                    f"{API}/transcription-jobs/{job}/complete",
                    json=body,
                    headers=headers | {"Idempotency-Key": job},
                ).raise_for_status()
            return client.get(_speakers(episode)).json()

        result = replace("new")
        clear, maybe, unknown, short = result["speakers"]
        assert result["transcript_version"] == 2
        assert clear["person_id"] == person and clear["auto_score"] == 0.8
        assert not clear["remembered"]
        assert maybe["person_id"] is None and maybe["candidates"][0]["name"] == "小林"
        assert unknown["reason"] == "low_similarity" and short["reason"] == "short_speech"
        playback = client.get(API + "/episodes/new/transcript").json()["transcript"]["segments"]
        assert [s["speaker"] == "小林" for s in playback] == [True, False, False, False]
        directory = client.get(API + "/show/people").json()
        assert directory["people"][0]["episodes"] == 2 and directory["people"][0]["samples"] == 1
        assert [a["speaker_id"] for a in directory["automatic"]] == ["clear"]
        # Removing the only trusted sample leaves no sample for another episode.
        _patch(client, "trusted", "bind", 2, person_id=person, remember=False).raise_for_status()
        assert replace("later")["speakers"][0]["reason"] == "no_samples"
        _patch(client, "trusted", "bind", 3, person_id=person, remember=True).raise_for_status()
        undo = client.patch(
            _speakers("new"),
            headers=WEB,
            json={
                "transcript_version": 2,
                "changes": [{"action": "reject", "person_id": person, "speaker_id": "clear"}],
            },
        )
        restored = undo.json()["speakers"][0]
        assert restored["name"].startswith("说话人 ") and restored["reason"] == "rejected"
        assert not client.get(API + "/show/people").json()["automatic"]
        _seed(settings, "second")
        _claim(client, "second", "另一位")
        tied = replace("tie")["speakers"][0]
        assert tied["reason"] == "ambiguous" and tied["person_id"] is None


def test_discovery_counts_distinct_episodes_and_only_suggests(settings, authenticated_client):
    with authenticated_client(settings) as client:
        for episode in ("a", "b", "c"):
            _seed(settings, episode, vector=(0, 1))
        _seed(settings, "incompatible", model="voice-v2", vector=(0, 1))
        _seed(settings, "elsewhere", "private", vector=(0, 1))
        url = API + "/show/people"
        report = client.get(url + "/discovery")
        assert "embedding" not in report.text and "https:" not in report.text
        assert [v["episodes"] for v in report.json()["recurring"]] == [3]
        assert client.get(url).json() == {"people": [], "automatic": []}
        person = _claim(client, "a")
        report = client.get(url + "/discovery").json()
        assert not report["recurring"]
        assert {s["episode_id"] for s in report["pending"]} == {"a", "b", "c"}
        assert all(s["candidate"] == "小林" for s in report["pending"])
        assert _patch(client, "b", "reject", person_id=person).is_success
        assert _patch(client, "c", "rename", name="人工修正").is_success
        report = client.get(url + "/discovery").json()
        assert not any(s["speaker_id"] == "A" for s in report["pending"])
        assert client.get(url).json()["people"][0]["episodes"] == 1
