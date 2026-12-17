"""Synthetic worker snapshots through the real v1 queue."""

import json
from datetime import UTC, datetime, timedelta

from test_compute import HEADERS, J, P, W, claim, node
from test_podcast_transcription import _seed_episode

from wildstring.database import Database


def test_sample_sanitized_stale_replaced_and_revoked(settings, authenticated_client):
    db = Database(settings.data_dir)
    with authenticated_client(settings) as client:
        worker, headers = node(client, "studio")
        path = J + "/claim"
        body = {
            "capabilities": {"job_types": ["transcribe"], "device": "cuda:0", "logs": ["private"]},
            "telemetry": {
                "gpu": {
                    "name": "GPU A",
                    "utilization_pct": 0,
                    "used_mib": 100,
                    "total_mib": 8192,
                    "extra": "private",
                },
                "models_loaded": False,
                "version": "0.1.0",
                "server_url": "private",
                "tuning": {
                    "mode": "bounded",
                    "preference": "auto",
                    "strategy": "interactive",
                    "chunk_target_sec": 180,
                    "vocal_cache_enabled": False,
                    "source": "file",
                    "prefetch": True,
                    "vram_limit_mib": 6000,
                    "config_path": "private",
                },
                "history": ["private"],
            },
        }
        assert client.post(path, json=body, headers=headers).status_code == 204
        response = client.get(W)
        assert "no-store" in response.headers["Cache-Control"]
        first = response.json()["workers"][0]
        assert first["protocol_version"] == 1
        assert first["online"] and first["telemetry"]["gpu"]["utilization_pct"] == 0
        expected = body["telemetry"]["tuning"].copy()
        del expected["config_path"]
        assert first["telemetry"]["tuning"] == expected
        assert "private" not in response.text
        for key in ("preference", "strategy"):
            invalid = body | {"telemetry": {"tuning": {key: "unknown"}}}
            assert client.post(path, json=invalid, headers=headers).status_code == 422
        with db.connect(write=True) as conn:
            record = conn.execute("SELECT sample FROM worker_samples").fetchone()
            assert "private" not in record[0]
            conn.execute("UPDATE worker_samples SET received_at='2024-01-01T00:00:00+00:00'")
        stale = client.get(W).json()["workers"][0]
        assert stale["online"] and stale["telemetry"] is None
        body["telemetry"]["gpu"] = {"utilization_pct": 101}
        assert client.post(path, json=body, headers=headers).status_code == 422
        body["telemetry"] = {"gpu": None, "models_loaded": True}
        assert client.post(path, json=body, headers=headers).status_code == 204
        assert client.get(W).json()["workers"][0]["telemetry"] == {"models_loaded": True}
        with db.connect(write=True) as conn:
            assert conn.execute("SELECT COUNT(*) FROM worker_samples").fetchone()[0] == 1
            conn.execute(
                "UPDATE transcription_workers SET last_seen_at='2024-01-01T00:00:00+00:00'"
            )
        offline = client.get(W).json()["workers"][0]
        assert not offline["online"] and offline["telemetry"] is None
        revoked = client.delete(W + "/" + worker, headers=HEADERS)
        assert revoked.is_success
        with db.connect() as conn:
            assert not conn.execute("SELECT 1 FROM worker_samples").fetchone()
        client.post("/api/v1/auth/logout", headers=HEADERS)
        assert client.get(W, headers=headers).status_code == 401


def test_protocol_mismatch_stays_offline_until_v1_reconnect(settings, authenticated_client):
    with authenticated_client(settings) as client:
        worker, headers = node(client, "studio")
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE transcription_workers SET protocol_version=?,last_seen_at=? WHERE id=?",
                (2, datetime.now(UTC).isoformat(), worker),
            )
        assert not client.get(W).json()["workers"][0]["online"]
        wrong = headers | {"X-WildString-Worker-Protocol": "2"}
        assert claim(client, wrong).status_code == 426
        assert claim(client, headers).status_code == 204
        connected = client.get(W).json()["workers"][0]
        assert connected["online"] and connected["protocol_version"] == 1


def test_queue_leases_samples_and_realtime_factor(settings, authenticated_client):
    with authenticated_client(settings) as client:
        worker, headers = node(client, "studio")
        for i in range(4):
            _seed_episode(settings, episode_id=f"e{i}")
        response = client.post(
            P + "/pod-1/transcription-batch",
            headers=HEADERS,
            json={"episode_ids": [f"e{i}" for i in range(4)]},
        )
        assert response.json()["queued"] == 4
        gpu = {"name": "card A", "total_mib": 8192}
        body = {"capabilities": {"job_types": ["transcribe"]}, "telemetry": {"gpu": gpu}}
        active = client.post(J + "/claim", headers=headers, json=body).json()
        progress = J + "/" + active["job_id"] + "/progress"
        assert client.post(
            progress,
            headers=headers,
            json={
                "stage": "transcribing",
                "chunk": 2,
                "total_chunks": 8,
                "telemetry": {
                    "active_job_id": active["job_id"],
                    "tuning": {"preference": "batch", "strategy": "batch", "chunk_target_sec": 360},
                    "gpu": gpu | {"used_mib": 5000, "utilization_pct": 72},
                },
            },
        ).is_success
        prefetched = claim(client, headers, ("transcribe",), prefetch_only=True).json()
        current = client.get(W).json()
        assert current["queue"]["transcribe"] == 2 and current["queue"]["prefetched"] == 1
        load = current["workers"][0]
        assert [job["role"] for job in load["jobs"]] == ["active", "prefetched"]
        assert load["jobs"][0]["progress_chunk"] == 2
        assert load["telemetry"]["gpu"]["used_mib"] == 5000
        assert load["telemetry"]["tuning"]["strategy"] == "batch"
        assert "active_job_id" not in load["telemetry"]
        # A ready prefetch keeps sending chunking heartbeats while another episode runs.
        prepare = J + "/" + prefetched["job_id"] + "/progress"
        beat = {
            "stage": "chunking",
            "chunk": 0,
            "total_chunks": 0,
            "telemetry": {"active_job_id": active["job_id"]},
        }
        client.post(prepare, headers=headers, json=beat).raise_for_status()
        assert client.get(W).json()["queue"]["prefetched"] == 1
        beat["telemetry"]["active_job_id"] = prefetched["job_id"]
        client.post(prepare, headers=headers, json=beat).raise_for_status()
        assert client.get(W).json()["queue"]["prefetched"] == 0
        db = Database(settings.data_dir)
        now = datetime.now(UTC)

        def ago(seconds):
            return (now - timedelta(seconds=seconds)).isoformat()

        with db.connect(write=True) as conn:
            conn.execute("UPDATE worker_samples SET hardware_since=?", (ago(100),))
            for job, start, end in ((active, 60, 20), (prefetched, 40, 0)):
                conn.execute(
                    """UPDATE compute_jobs SET started_at=?,completed_at=?,status='completed',
                        metrics_json=? WHERE id=?""",
                    (
                        ago(start),
                        ago(end),
                        json.dumps(
                            {
                                "audio_duration_sec": 180,
                                "stage_seconds": {"download": 10, "inference": 20, "unknown": 9},
                            }
                        ),
                        job["job_id"],
                    ),
                )
        recent = client.get(W).json()["workers"][0]["recent"]
        assert recent["speed"] == 6 and recent["count"] == 2
        assert recent["stages"] == {"download": 10, "inference": 20}
        # NVML total vs CUDA-visible memory for the same 8 GiB card.
        for sensor in (None, gpu | {"total_mib": 8151}, gpu | {"total_mib": 7708}, gpu):
            body["telemetry"]["gpu"] = sensor
            body["capabilities"]["job_types"] = ["voiceprint_only"]
            assert client.post(J + "/claim", headers=headers, json=body).status_code == 204
            assert client.get(W).json()["workers"][0]["recent"]["speed"] == 6
        body["capabilities"]["job_types"] = ["transcribe"]
        body["telemetry"]["gpu"] = {"name": "card A", "total_mib": 16384}
        assert client.post(J + "/claim", headers=headers, json=body).is_success
        assert client.get(W).json()["workers"][0]["recent"]["speed"] is None
        with db.connect(write=True) as conn:
            conn.execute(
                "UPDATE compute_jobs SET lease_expires_at=? WHERE status='running'", (ago(1),)
            )
        after = client.get(W).json()
        assert after["queue"]["expired"] == 1 and not after["workers"][0]["jobs"]
