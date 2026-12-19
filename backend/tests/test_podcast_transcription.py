"""Tests for Podcast Transcription Worker Protocol v1, job queue, and transcript API."""

from __future__ import annotations

import hashlib
import shutil
import subprocess
from datetime import UTC, datetime, timedelta
from pathlib import Path

from wildstring.database import SCHEMA_VERSION, Database


def _seed_episode(
    settings,
    *,
    episode_id: str = "ep-1",
    podcast_id: str = "pod-1",
    with_local_wav: bool = False,
) -> Path | None:
    db = Database(settings.data_dir)
    now = datetime.now(UTC).isoformat()
    local_path: Path | None = None
    if with_local_wav:
        settings.podcasts_dir.mkdir(parents=True, exist_ok=True)
        local_path = settings.podcasts_dir / f"{episode_id}.wav"
        ffmpeg = shutil.which("ffmpeg")
        if ffmpeg:
            subprocess.run(
                [
                    ffmpeg,
                    "-y",
                    "-v",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "sine=frequency=440:duration=1",
                    "-ac",
                    "1",
                    "-ar",
                    "16000",
                    str(local_path),
                ],
                check=True,
            )
        else:
            local_path.write_bytes(b"RIFF0000WAVEfmt ")

    with db.connect(write=True) as conn:
        conn.execute(
            """
            INSERT OR IGNORE INTO podcasts (id, title, author, description, feed_url, created_at)
            VALUES (?, '测试播客', '主播', '节目简介', 'https://example.com/feed.xml', ?)
            """,
            (podcast_id, now),
        )
        conn.execute(
            """
            INSERT OR REPLACE INTO podcast_episodes (
                id, podcast_id, guid, title, description, audio_url,
                duration_seconds, pub_date, created_at, local_path, download_status
            ) VALUES (?, ?, ?, '第 407 期', '00:05 开场', 'https://cdn.example.com/407.mp3',
                      180, ?, ?, ?, ?)
            """,
            (
                episode_id,
                podcast_id,
                f"guid-{episode_id}",
                now,
                now,
                str(local_path) if local_path else None,
                "downloaded" if local_path else "none",
            ),
        )
    return local_path


def _basis(idx: int, dim: int = 192) -> list[float]:
    vec = [0.0] * dim
    vec[idx] = 1.0
    return vec


def test_worker_tokens_and_full_transcription_flow(settings, authenticated_client) -> None:
    with authenticated_client(settings) as client:
        local_wav = _seed_episode(settings, episode_id="ep-407", with_local_wav=True)
        assert local_wav is not None
        expected_sha = hashlib.sha256(local_wav.read_bytes()).hexdigest()

        # 1. Create worker token (owner-only)
        created = client.post(
            "/api/v1/podcasts/transcription-workers",
            json={"name": "rtx5060-home"},
            headers={"X-Wildstring-Client": "web"},
        )
        assert created.status_code == 200
        assert "no-store" in (created.headers.get("cache-control") or "")
        worker_token = created.json()["token"]
        worker_id = created.json()["worker"]["id"]
        assert worker_token.startswith("wstw_")

        listed = client.get("/api/v1/podcasts/transcription-workers")
        assert listed.status_code == 200
        assert len(listed.json()["workers"]) == 1

        # 2. Empty queue returns 204
        worker_headers = {
            "Authorization": f"Bearer {worker_token}",
            "X-WildString-Worker-Protocol": "1",
        }
        empty_claim = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "rtx5060-home", "capabilities": {"job_types": ["transcribe"]}},
            headers=worker_headers,
        )
        assert empty_claim.status_code == 204

        # 3. Client checks empty transcript state, then enqueues transcription
        initial = client.get("/api/v1/podcasts/episodes/ep-407/transcript")
        assert initial.status_code == 200
        assert initial.json()["status"] == "none"
        assert initial.json()["can_transcribe"] is True
        assert initial.json()["configured_workers"] == 1
        assert initial.json()["online_workers"] == 1

        enqueued = client.post(
            "/api/v1/podcasts/episodes/ep-407/transcribe",
            json={"hotwords": ["徐涛", "光遗传学"]},
            headers={"X-Wildstring-Client": "web"},
        )
        assert enqueued.status_code == 200
        assert enqueued.json()["status"] == "queued"
        job_id = enqueued.json()["job"]["id"]

        # 4. A voiceprint_only worker must NOT claim a transcribe job
        vp_claim = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={
                "worker_name": "nas-vp",
                "capabilities": {"job_types": ["voiceprint_only"]},
            },
            headers=worker_headers,
        )
        assert vp_claim.status_code == 204

        # 5. Full worker claims the job and receives canonical audio_sha256 + nas_audio_url
        claim = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={
                "worker_name": "rtx5060-home",
                "capabilities": {
                    "job_types": ["transcribe", "voiceprint_only"],
                    "engines": ["moss-hf"],
                    "voiceprint_backends": ["campplus-onnx"],
                    "prefer_compact_nas_audio": True,
                },
            },
            headers=worker_headers,
        )
        assert claim.status_code == 200
        claimed = claim.json()
        assert claimed["job_id"] == job_id
        assert claimed["episode_id"] == "ep-407"
        assert claimed["audio_sha256"] == expected_sha
        assert claimed["hotwords"] == ["徐涛", "光遗传学"]
        assert claimed["nas_audio_url"].endswith(f"/transcription-jobs/{job_id}/audio?compact=1")

        # 6. Worker fetches original & compact audio from NAS
        orig_audio = client.get(
            f"/api/v1/podcasts/transcription-jobs/{job_id}/audio?compact=0",
            headers=worker_headers,
        )
        assert orig_audio.status_code == 200
        assert orig_audio.headers.get("x-wildstring-audio-mode") == "original"
        assert hashlib.sha256(orig_audio.content).hexdigest() == expected_sha

        if shutil.which("ffmpeg"):
            compact_audio = client.get(claimed["nas_audio_url"], headers=worker_headers)
            assert compact_audio.status_code == 200
            assert compact_audio.headers.get("x-wildstring-audio-mode") == "compact"
            assert compact_audio.headers.get("content-type", "").startswith("audio/ogg")
            assert len(compact_audio.content) > 0

        # 7. Progress heartbeat updates chunk progress
        prog = client.post(
            f"/api/v1/podcasts/transcription-jobs/{job_id}/progress",
            json={"stage": "transcribing", "chunk": 2, "total_chunks": 5, "elapsed_sec": 12.5},
            headers=worker_headers,
        )
        assert prog.status_code == 200
        assert prog.json()["cancelled"] is False

        running = client.get("/api/v1/podcasts/episodes/ep-407/transcript").json()
        assert running["status"] == "running"
        assert running["job"]["stage"] == "transcribing"
        assert running["job"]["progress_chunk"] == 2
        assert running["job"]["total_chunks"] == 5

        # 8. Complete with Idempotency-Key & voiceprint embeddings -> resolves local names
        complete_payload = {
            "protocol_version": 1,
            "job_type": "transcribe",
            "worker_name": "rtx5060-home",
            "transcription_model": "OpenMOSS-Team/MOSS-Transcribe-Diarize",
            "embedding_model": "campplus-zh-cn-192",
            "segments": [
                {
                    "start": 1.0,
                    "end": 5.0,
                    "speaker": "S03",
                    "text": "嗨大家好，我是徐涛。",
                    "chunk": 0,
                    "cluster_id": "0:S03",
                },
                {
                    "start": 6.0,
                    "end": 10.0,
                    "speaker": "S01",
                    "text": "今天很高兴来到这里。",
                    "chunk": 0,
                    "cluster_id": "0:S01",
                },
            ],
            "cluster_embeddings": {
                "0:S03": {
                    "cluster_id": "0:S03",
                    "chunk": 0,
                    "speaker": "S03",
                    "n": 4,
                    "duration": 30.0,
                    "embedding": _basis(0),
                    "embedding_model": "campplus-zh-cn-192",
                },
                "0:S01": {
                    "cluster_id": "0:S01",
                    "chunk": 0,
                    "speaker": "S01",
                    "n": 3,
                    "duration": 20.0,
                    "embedding": _basis(1),
                    "embedding_model": "campplus-zh-cn-192",
                },
            },
            "cue_seeds": [
                {
                    "name": "徐涛",
                    "kind": "self",
                    "start": 1.0,
                    "end": 5.0,
                    "chunk": 0,
                    "speaker": "S03",
                    "cluster_id": "0:S03",
                    "text": "嗨大家好，我是徐涛。",
                    "embedding": _basis(0),
                    "embedding_model": "campplus-zh-cn-192",
                }
            ],
            "metrics": {
                "audio_duration_sec": 180.0,
                "total_chunks": 5,
                "elapsed_sec": 20.0,
                "embedding_dim": 192,
                "audio_source": "rss_direct",
                "audio_sha256": expected_sha,
            },
        }
        idem_headers = {**worker_headers, "Idempotency-Key": f"{job_id}:complete:rtx5060-home"}
        done = client.post(
            f"/api/v1/podcasts/transcription-jobs/{job_id}/complete",
            json=complete_payload,
            headers=idem_headers,
        )
        assert done.status_code == 200
        assert done.json()["segment_count"] == 2
        assert done.json()["speaker_count"] == 2

        # Duplicate replay with same Idempotency-Key succeeds idempotently
        replay = client.post(
            f"/api/v1/podcasts/transcription-jobs/{job_id}/complete",
            json=complete_payload,
            headers=idem_headers,
        )
        assert replay.status_code == 200
        assert replay.json()["idempotent"] is True

        # 9. Client reads final transcript with resolved speaker names
        ready = client.get("/api/v1/podcasts/episodes/ep-407/transcript").json()
        assert ready["status"] == "ready"
        batch = "/api/v1/podcasts/pod-1/transcription-batch"
        assert (
            client.post(
                batch + "/preview",
                json={"episode_ids": ["ep-407"]},
                headers={"X-Wildstring-Client": "web"},
            ).json()["ready"]
            == 1
        )
        assert client.post(
            batch, json={"episode_ids": ["ep-407"]}, headers={"X-Wildstring-Client": "web"}
        ).json() == {"queued": 0, "skipped": 1, "batch_id": None}
        segs = ready["transcript"]["segments"]
        assert len(segs) == 2
        assert segs[0]["speaker"] == "徐涛"
        assert segs[1]["speaker"] == "说话人 1"
        assert set(segs[0].keys()) == {"start", "end", "speaker", "text"}

        # 10. Revoking worker token blocks further worker requests
        rev = client.delete(
            f"/api/v1/podcasts/transcription-workers/{worker_id}",
            headers={"X-Wildstring-Client": "web"},
        )
        assert rev.status_code == 200
        denied = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "rtx5060-home", "capabilities": {"job_types": ["transcribe"]}},
            headers=worker_headers,
        )
        assert denied.status_code == 401


def test_cancellation_fail_and_lease_requeue(settings, authenticated_client) -> None:
    with authenticated_client(settings) as client:
        _seed_episode(settings, episode_id="ep-cancel")
        token = client.post(
            "/api/v1/podcasts/transcription-workers",
            json={"name": "mac-m1"},
            headers={"X-Wildstring-Client": "web"},
        ).json()["token"]
        headers = {"Authorization": f"Bearer {token}", "X-WildString-Worker-Protocol": "1"}

        # Enqueue -> claim -> client cancels -> progress sees cancelled=True -> complete gets 409
        client.post(
            "/api/v1/podcasts/episodes/ep-cancel/transcribe",
            json={},
            headers={"X-Wildstring-Client": "web"},
        )
        job_id = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "mac-m1", "capabilities": {"job_types": ["transcribe"]}},
            headers=headers,
        ).json()["job_id"]

        client.delete(
            "/api/v1/podcasts/episodes/ep-cancel/transcribe",
            headers={"X-Wildstring-Client": "web"},
        )
        prog = client.post(
            f"/api/v1/podcasts/transcription-jobs/{job_id}/progress",
            json={"stage": "transcribing", "chunk": 1, "total_chunks": 3},
            headers=headers,
        )
        assert prog.status_code == 200
        assert prog.json()["cancelled"] is True

        rejected = client.post(
            f"/api/v1/podcasts/transcription-jobs/{job_id}/complete",
            json={"segments": []},
            headers=headers,
        )
        assert rejected.status_code == 409

        # Re-enqueue -> claim -> fail with structured error_code -> status=failed
        client.post(
            "/api/v1/podcasts/episodes/ep-cancel/transcribe",
            json={},
            headers={"X-Wildstring-Client": "web"},
        )
        job2 = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "mac-m1", "capabilities": {"job_types": ["transcribe"]}},
            headers=headers,
        ).json()["job_id"]

        fail_resp = client.post(
            f"/api/v1/podcasts/transcription-jobs/{job2}/fail",
            json={"error_code": "inference_oom", "error": "CUDA out of memory", "retryable": True},
            headers={**headers, "Idempotency-Key": f"{job2}:fail:mac-m1"},
        )
        assert fail_resp.status_code == 200
        state = client.get("/api/v1/podcasts/episodes/ep-cancel/transcript").json()
        assert state["status"] == "failed"
        assert state["job"]["error_code"] == "inference_oom"

        # Re-enqueue -> claim -> expire lease -> next claim re-queues & hands out again
        client.post(
            "/api/v1/podcasts/episodes/ep-cancel/transcribe",
            json={},
            headers={"X-Wildstring-Client": "web"},
        )
        job3 = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "mac-m1", "capabilities": {"job_types": ["transcribe"]}},
            headers=headers,
        ).json()["job_id"]
        expired_iso = (datetime.now(UTC) - timedelta(minutes=20)).isoformat()
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE compute_jobs SET lease_expires_at = ? WHERE id = ?",
                (expired_iso, job3),
            )
            assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        reclaimed = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "mac-m1", "capabilities": {"job_types": ["transcribe"]}},
            headers=headers,
        )
        assert reclaimed.status_code == 200
        assert reclaimed.json()["job_id"] == job3


def test_listener_cannot_enqueue_or_manage_workers(settings, authenticated_client) -> None:
    with authenticated_client(settings) as owner_client:
        _seed_episode(settings, episode_id="ep-rbac", podcast_id="pod-rbac")
        created_user = owner_client.post(
            "/api/v1/manage/users",
            json={
                "username": "listener1",
                "password": "listener-password-123",
                "profile": "listener",
            },
            headers={"X-Wildstring-Client": "web"},
        )
        assert created_user.status_code in (200, 201)
        listener_id = created_user.json()["id"]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "INSERT OR IGNORE INTO podcast_user_catalog(user_id, podcast_id) VALUES (?, ?)",
                (listener_id, "pod-rbac"),
            )

        # Log in as listener
        owner_client.post("/api/v1/auth/logout", headers={"X-Wildstring-Client": "web"})
        login = owner_client.post(
            "/api/v1/auth/login",
            json={"username": "listener1", "password": "listener-password-123"},
            headers={"X-Wildstring-Client": "web"},
        )
        assert login.status_code == 200

        state = owner_client.get("/api/v1/podcasts/episodes/ep-rbac/transcript")
        assert state.status_code == 200
        assert state.json()["can_transcribe"] is False

        denied_enqueue = owner_client.post(
            "/api/v1/podcasts/episodes/ep-rbac/transcribe",
            json={},
            headers={"X-Wildstring-Client": "web"},
        )
        assert denied_enqueue.status_code == 403

        batch = "/api/v1/podcasts/pod-rbac/transcription-batch"
        assert (
            owner_client.post(
                batch + "/preview",
                json={"episode_ids": ["ep-rbac"]},
                headers={"X-Wildstring-Client": "web"},
            ).status_code
            == 403
        )
        assert (
            owner_client.post(
                batch, json={"episode_ids": ["ep-rbac"]}, headers={"X-Wildstring-Client": "web"}
            ).status_code
            == 403
        )

        denied_workers = owner_client.get("/api/v1/podcasts/transcription-workers")
        assert denied_workers.status_code == 403


def test_p0_sse_isolation_empty_rejection_polished_reset_and_libopus_fallback(
    settings, authenticated_client, monkeypatch
) -> None:
    import asyncio

    from wildstring import podcast_transcription as pt
    from wildstring.cast_hub import _AccountEventSubscription

    with authenticated_client(settings) as client:
        _seed_episode(settings, episode_id="ep-sec", podcast_id="pod-sec", with_local_wav=True)
        # Create two listeners: one with access to pod-sec, one without
        u_ok = client.post(
            "/api/v1/manage/users",
            json={
                "username": "allowed1",
                "password": "listener-password-123",
                "profile": "listener",
            },
            headers={"X-Wildstring-Client": "web"},
        ).json()["id"]
        u_no = client.post(
            "/api/v1/manage/users",
            json={
                "username": "denied1",
                "password": "listener-password-123",
                "profile": "listener",
            },
            headers={"X-Wildstring-Client": "web"},
        ).json()["id"]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "INSERT OR IGNORE INTO podcast_user_catalog(user_id, podcast_id) VALUES (?, ?)",
                (u_ok, "pod-sec"),
            )

        # Attach fake SSE queues to AccountEventBroker for allowed vs unauthorized listener
        events = client.app.state.cast_hub.events
        loop = asyncio.new_event_loop()
        q_ok: asyncio.Queue = asyncio.Queue(maxsize=16)
        q_no: asyncio.Queue = asyncio.Queue(maxsize=16)
        sub_ok = _AccountEventSubscription(q_ok, loop)
        sub_no = _AccountEventSubscription(q_no, loop)
        events._subscribers.setdefault(u_ok, set()).add(sub_ok)
        events._subscribers.setdefault(u_no, set()).add(sub_no)

        try:
            token = client.post(
                "/api/v1/podcasts/transcription-workers",
                json={"name": "sec-worker"},
                headers={"X-Wildstring-Client": "web"},
            ).json()["token"]
            w_hdr = {"Authorization": f"Bearer {token}", "X-WildString-Worker-Protocol": "1"}

            # Protocol version gate -> 426
            bad_proto = client.post(
                "/api/v1/podcasts/transcription-jobs/claim",
                json={"worker_name": "sec-worker", "protocol_version": 99},
                headers=w_hdr,
            )
            assert bad_proto.status_code == 426

            client.post(
                "/api/v1/podcasts/episodes/ep-sec/transcribe",
                json={},
                headers={"X-Wildstring-Client": "web"},
            )
            job_id = client.post(
                "/api/v1/podcasts/transcription-jobs/claim",
                json={"worker_name": "sec-worker", "capabilities": {"job_types": ["transcribe"]}},
                headers=w_hdr,
            ).json()["job_id"]

            # Drain loop callbacks and verify unauthorized user got ZERO events
            loop.run_until_complete(asyncio.sleep(0))
            assert not q_ok.empty()
            assert q_no.empty()
            evt_name, evt_data = q_ok.get_nowait()
            assert evt_name == "podcast.transcription"
            assert "error_detail" not in evt_data

            # P0-3: libopus unavailable falls back to original audio
            monkeypatch.setattr(pt, "_ffmpeg_supports_libopus", lambda _bin: False)
            fb = client.get(
                f"/api/v1/podcasts/transcription-jobs/{job_id}/audio?compact=1",
                headers=w_hdr,
            )
            assert fb.status_code == 200
            assert fb.headers.get("x-wildstring-audio-mode") == "original"

            # P0-2: mismatched job_type & empty segments both rejected with 422
            bad_type = client.post(
                f"/api/v1/podcasts/transcription-jobs/{job_id}/complete",
                json={"job_type": "voiceprint_only", "segments": []},
                headers=w_hdr,
            )
            assert bad_type.status_code == 422
            empty_seg = client.post(
                f"/api/v1/podcasts/transcription-jobs/{job_id}/complete",
                json={"job_type": "transcribe", "segments": [{"start": 5, "end": 3, "text": ""}]},
                headers=w_hdr,
            )
            assert empty_seg.status_code == 422

            # Complete validly, inject polished_segments_json, then force re-transcribe -> polished reset
            ok_done = client.post(
                f"/api/v1/podcasts/transcription-jobs/{job_id}/complete",
                json={
                    "job_type": "transcribe",
                    "segments": [{"start": 0.5, "end": 2.0, "speaker": "S01", "text": "第一版"}],
                },
                headers=w_hdr,
            )
            assert ok_done.status_code == 200
            with Database(settings.data_dir).connect(write=True) as db:
                db.execute(
                    """
                    UPDATE podcast_episode_transcripts
                    SET polished_segments_json = '[{"start":0.5,"end":2.0,"speaker":"S01","text":"旧校对版"}]'
                    WHERE episode_id = 'ep-sec'
                    """
                )
            client.post(
                "/api/v1/podcasts/episodes/ep-sec/transcribe",
                json={"force": True},
                headers={"X-Wildstring-Client": "web"},
            )
            job2 = client.post(
                "/api/v1/podcasts/transcription-jobs/claim",
                json={"worker_name": "sec-worker", "capabilities": {"job_types": ["transcribe"]}},
                headers=w_hdr,
            ).json()["job_id"]
            ok_done2 = client.post(
                f"/api/v1/podcasts/transcription-jobs/{job2}/complete",
                json={
                    "job_type": "transcribe",
                    "segments": [{"start": 0.5, "end": 2.0, "speaker": "S01", "text": "重转新版"}],
                },
                headers=w_hdr,
            )
            assert ok_done2.status_code == 200
            refreshed = client.get("/api/v1/podcasts/episodes/ep-sec/transcript").json()
            assert refreshed["transcript"]["segments"][0]["text"] == "重转新版"

            # P1-1 & P1-3: opportunistic lease expiry on GET transcript -> failed after max attempts,
            # and listener does NOT receive raw error_detail
            client.post(
                "/api/v1/podcasts/episodes/ep-sec/transcribe",
                json={"force": True},
                headers={"X-Wildstring-Client": "web"},
            )
            job3 = client.post(
                "/api/v1/podcasts/transcription-jobs/claim",
                json={"worker_name": "sec-worker", "capabilities": {"job_types": ["transcribe"]}},
                headers=w_hdr,
            ).json()["job_id"]
            expired_iso = (datetime.now(UTC) - timedelta(minutes=20)).isoformat()
            with Database(settings.data_dir).connect(write=True) as db:
                db.execute(
                    "UPDATE compute_jobs SET attempt_count = 3, lease_expires_at = ? WHERE id = ?",
                    (expired_iso, job3),
                )
            after_read = client.get("/api/v1/podcasts/episodes/ep-sec/transcript").json()
            assert after_read["job"]["status"] == "failed"
            assert after_read["job"]["error_code"] == "lease_expired"
            assert after_read["job"]["error_detail"] is not None

            # Switch to allowed listener -> error_detail must be redacted
            client.post("/api/v1/auth/logout", headers={"X-Wildstring-Client": "web"})
            client.post(
                "/api/v1/auth/login",
                json={"username": "allowed1", "password": "listener-password-123"},
                headers={"X-Wildstring-Client": "web"},
            )
            listener_view = client.get("/api/v1/podcasts/episodes/ep-sec/transcript").json()
            assert listener_view["job"]["error_code"] == "lease_expired"
            assert listener_view["job"]["error_detail"] is None
        finally:
            events._subscribers.get(u_ok, set()).discard(sub_ok)
            events._subscribers.get(u_no, set()).discard(sub_no)
            loop.close()


def test_validate_protocol_segments_confidence_handling() -> None:
    from wildstring.podcast_transcription import validate_protocol_segments

    segments = validate_protocol_segments(
        [
            {"start": 0.0, "end": 1.0, "text": "rounded", "confidence": 0.91234},
            {"start": 1.0, "end": 2.0, "text": "string-num", "confidence": "0.5"},
            {"start": 2.0, "end": 3.0, "text": "bad-str", "confidence": "bad"},
            {"start": 3.0, "end": 4.0, "text": "bad-dict", "confidence": {}},
            {"start": 4.0, "end": 5.0, "text": "nan-val", "confidence": float("nan")},
            {"start": 5.0, "end": 6.0, "text": "inf-val", "confidence": float("inf")},
            {"start": 6.0, "end": 7.0, "text": "none-val", "confidence": None},
        ]
    )

    by_text = {seg["text"]: seg for seg in segments}
    assert by_text["rounded"]["confidence"] == 0.9123
    assert by_text["string-num"]["confidence"] == 0.5
    for key in ("bad-str", "bad-dict", "nan-val", "inf-val", "none-val"):
        assert key in by_text
        assert "confidence" not in by_text[key]


def test_batch_preview_and_atomic_enqueue(settings, authenticated_client, monkeypatch):
    headers = {"X-Wildstring-Client": "web"}
    path = "/api/v1/podcasts/pod-1/transcription-batch"
    with authenticated_client(settings) as client:
        db = Database(settings.data_dir)
        _seed_episode(settings)
        _seed_episode(settings, episode_id="ep-2")
        _seed_episode(settings, episode_id="ep-3")
        with db.connect(write=True) as conn:
            conn.execute(
                "UPDATE podcast_episodes SET title='第二集', download_status='downloaded' WHERE id='ep-2'"
            )
            conn.execute(
                "INSERT INTO podcasts (id,title,author,feed_url,created_at) SELECT 'other',title,author,'https://example.com/other',created_at FROM podcasts WHERE id='pod-1'"
            )
            conn.execute("UPDATE podcast_episodes SET podcast_id='other' WHERE id='ep-3'")
        selection = "/api/v1/podcasts/pod-1/episode-selection"
        assert [
            ep["id"]
            for ep in client.get(selection, params={"scope": "downloaded", "q": "开场"}).json()
        ] == ["ep-2"]
        preview = client.post(
            path + "/preview", json={"episode_ids": ["ep-2"]}, headers=headers
        ).json()
        assert preview == {
            "episode_ids": ["ep-2"],
            "duration_seconds": 180,
            "unknown": 0,
            "configured_workers": 0,
            "online_workers": 0,
            "ready": 0,
            "busy": 0,
        }
        assert client.get(selection, params={"filter": "favorited"}).json() == []
        assert client.get(selection, params={"q": "不存在"}).json() == []

        def submit(*ids):
            return client.post(path, json={"episode_ids": ids}, headers=headers)

        assert submit().status_code == 422
        assert submit("ep-2").status_code == 409
        created = client.post(
            "/api/v1/podcasts/transcription-workers", json={"name": "batch"}, headers=headers
        )
        assert created.status_code == 200
        assert submit("ep-1", "ep-3").status_code == 404
        assert submit("ep-1", "missing").status_code == 404
        with db.connect() as conn:
            assert conn.execute("SELECT COUNT(*) FROM compute_jobs").fetchone()[0] == 0
        events = []
        monkeypatch.setattr(
            client.app.state.cast_hub.events,
            "publish_many",
            lambda users, name, data: events.append((name, data)),
        )
        batch = submit("ep-2", "ep-1", "ep-2").json()
        batch_id = batch.pop("batch_id")
        assert batch_id and batch == {"queued": 2, "skipped": 0}
        assert events == [
            ("podcast.transcription", {"episode_ids": ["ep-2", "ep-1"], "status": "queued"})
        ]
        claimed = client.post(
            "/api/v1/podcasts/transcription-jobs/claim",
            json={"worker_name": "batch", "capabilities": {"job_types": ["transcribe"]}},
            headers={
                "Authorization": "Bearer " + created.json()["token"],
                "X-WildString-Worker-Protocol": "1",
            },
        )
        assert claimed.json()["episode_id"] == "ep-2"
        assert submit("ep-2", "ep-1").json() == {"queued": 0, "skipped": 2, "batch_id": None}
        preview = client.post(
            path + "/preview", json={"episode_ids": ["ep-2", "ep-1"]}, headers=headers
        ).json()
        assert preview["episode_ids"] == [] and preview["busy"] == 2
        client.delete("/api/v1/podcasts/episodes/ep-1/transcribe", headers=headers)
        batch = submit("ep-1", "ep-2").json()
        batch_id = batch.pop("batch_id")
        assert batch_id and batch == {"queued": 1, "skipped": 1}
