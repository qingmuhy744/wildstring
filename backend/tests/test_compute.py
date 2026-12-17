"""Run the v1 HTTP contract against disposable music and podcast libraries."""

import json
from datetime import UTC, datetime

from test_lyrics_alignment import aligned, base, setup_song
from test_personal_library import HEADERS
from test_podcast_transcription import _basis, _seed_episode

from wildstring.database import Database
from wildstring.podcast_transcription import resolve_local_speaker_map

P = "/api/v1/podcasts"
J = P + "/transcription-jobs"
C = "/api/v1/compute"
W = P + "/transcription-workers"


def node(client, name):
    created = client.post(W, headers=HEADERS, json={"name": name}).json()
    return created["worker"]["id"], {
        "Authorization": "Bearer " + created["token"],
        "X-WildString-Worker-Protocol": "1",
    }


def claim(client, headers, types=("transcribe", "lyrics_align"), **extra):
    return client.post(
        J + "/claim", headers=headers, json={"capabilities": {"job_types": types, **extra}}
    )


def test_priority_lyrics_in_large_batch(settings, authenticated_client):
    path, manage = setup_song(settings)
    track = manage.split("/")[-1]
    lyrics = manage + "/lyrics"
    endpoint = lyrics + "/alignments"
    db = Database(settings.data_dir)
    with authenticated_client(settings) as client:
        _seed_episode(settings)
        ids = [f"episode-{i}" for i in range(619)]
        with db.connect(write=True) as conn:
            conn.executemany(
                """INSERT INTO podcast_episodes(id,podcast_id,guid,title,description,
            audio_url,duration_seconds,pub_date,created_at) SELECT ?,podcast_id,?,title,description,
            audio_url,duration_seconds,pub_date,created_at FROM podcast_episodes WHERE id='ep-1'""",
                [(i, i) for i in ids],
            )
            lib = conn.execute("SELECT library_id FROM tracks WHERE id=?", (track,)).fetchone()[0]
        worker, headers = node(client, "dual")
        for version in ("", "2"):
            assert (
                claim(client, headers | {"X-WildString-Worker-Protocol": version}).status_code
                == 426
            )
        assert claim(client, {"Authorization": headers["Authorization"]}).status_code == 426
        assert (
            client.post(J + "/claim", headers=headers, json={"protocol_version": 2}).status_code
            == 426
        )
        assert claim(client, headers).status_code == 204
        before = client.get(lyrics).json()
        body = {**base(before), "mode": "calibrate", "schedule": {"mode": "after_chunk"}}
        assert (
            client.post(endpoint, headers=HEADERS, json=body).json()["detail"]
            == "lyrics_worker_required"
        )
        grants = W + "/" + worker + "/libraries"
        assert client.put(grants, headers=HEADERS, json={"library_ids": [lib]}).is_success
        assert (
            client.post(endpoint, headers=HEADERS, json=body).json()["detail"]
            == "after_chunk_unavailable"
        )
        batch = client.post(
            P + "/pod-1/transcription-batch", headers=HEADERS, json={"episode_ids": ids}
        ).json()
        assert batch["queued"] == 619
        url = C + "/batches/" + batch["batch_id"]
        podcast = claim(client, headers, after_chunk=True).json()
        assert podcast["episode_id"] == ids[0]
        progress = J + "/" + podcast["job_id"] + "/progress"

        def heartbeat():
            return client.post(
                progress, headers=headers, json={"chunk": 1, "total_chunks": 3}
            ).json()["priority_pending"]

        assert not heartbeat()
        job_id = client.post(endpoint, headers=HEADERS, json=body).json()["job_id"]
        status = C + "/jobs/" + job_id
        assert client.get(status).json()["waiting_reason"] == "after_chunk"
        assert heartbeat()
        change = {"mode": "after_episode", "version": 1}
        assert client.patch(status + "/schedule", headers=HEADERS, json=change).is_success
        assert client.patch(status + "/schedule", headers=HEADERS, json=change).status_code == 409
        assert not heartbeat()
        assert claim(client, headers, ("lyrics_align",), priority_only=True).status_code == 204
        assert client.patch(
            status + "/schedule", headers=HEADERS, json={"mode": "after_chunk", "version": 2}
        ).is_success
        assert heartbeat()
        job = claim(client, headers, ("lyrics_align",), priority_only=True).json()
        assert client.get(status).json()["switch_chunk"] == 1
        snapshot = client.get(W).json()
        assert snapshot["queue"]["transcribe"] == 618
        assert [(j["job_type"], j["role"]) for j in snapshot["workers"][0]["jobs"]] == [
            ("lyrics_align", "active"),
            ("transcribe", "suspended"),
        ]
        assert "雨落" not in json.dumps(snapshot, ensure_ascii=False)
        assert job["track_id"] == track and job["job_id"] == job_id
        assert job["audio_fetch_mode"] == "nas_only" and job["lyrics_lead_ms"] == 0
        assert (
            not {"snapshot", "extra_options", "source_audio_url", "episode_id", "audio"}
            & job.keys()
        )
        assert job["lyrics_text"].count("雨落") == 2 and "Rain falls" not in job["lyrics_text"]
        assert not heartbeat()
        other_id, other = node(client, "untrusted")
        assert client.get(job["nas_audio_url"], headers=other).status_code == 403
        assert client.get(job["nas_audio_url"], headers=headers).content == path.read_bytes()
        assert client.put(grants, headers=HEADERS, json={"library_ids": []}).is_success
        assert client.get(job["nas_audio_url"], headers=headers).status_code == 403
        finish = J + "/" + job_id + "/complete"
        result = {
            "job_type": "lyrics_align",
            "lyrics_result": aligned(job["lyrics_line_ids"]),
            "metrics": {"stage_seconds": {"aligning": 1.1}},
        }
        assert client.post(finish, headers=headers, json=result).status_code == 403
        client.put(grants, headers=HEADERS, json={"library_ids": [lib]})
        idem = headers | {"Idempotency-Key": "done"}
        wrong_version = result | {"protocol_version": 2}
        assert client.post(finish, headers=idem, json=wrong_version).status_code == 426
        assert client.post(finish, headers=idem, json=result).is_success
        assert client.post(finish, headers=idem, json=result).json()["idempotent"]
        assert client.get(status).json()["stage_seconds"] == {"aligning": 1.1}
        assert client.get(lyrics).json() == before
        assert client.get(endpoint + "/" + job_id).is_success
        assert client.get(url).json()["running"] == 1
        assert client.get(url).json()["queued"] == 618
        assert len(client.get(url + "?offset=600").json()["jobs"]) == 19

        def action(key):
            return client.post(url + "/actions", headers=HEADERS, json={"action": key}).json()

        assert action("pause")["paused"]
        assert claim(client, headers, ("transcribe",), prefetch_only=True).status_code == 204
        assert not action("resume")["paused"]
        second = claim(client, headers, ("transcribe",), prefetch_only=True).json()
        assert second["episode_id"] == ids[1]
        fail = J + "/" + second["job_id"] + "/fail"
        assert client.post(
            fail, headers=headers, json={"error_code": "audio_download_failed"}
        ).is_success
        assert (
            client.get(C + "/jobs/" + second["job_id"]).json()["waiting_reason"] == "retry_backoff"
        )
        assert client.post(
            J + "/" + podcast["job_id"] + "/fail",
            headers=headers,
            json={"error_code": "inference_oom"},
        ).is_success
        assert client.get(url).json()["failed"] == 1
        assert action("retry_failed")["queued"] == 619
        assert action("cancel_waiting")["cancelled"] == 619
        assert claim(client, headers).status_code == 204
        body["schedule"] = {"mode": "dedicated", "worker_id": other_id}
        assert client.post(endpoint, headers=HEADERS, json=body).status_code == 409
        body["schedule"]["worker_id"] = worker
        queued = client.post(endpoint, headers=HEADERS, json=body).json()["job_id"]
        client.put(W + "/" + other_id + "/libraries", headers=HEADERS, json={"library_ids": [lib]})
        assert claim(client, other).status_code == 204
        assert (
            claim(client, headers, ("lyrics_align",), before_prefetch=True).json()["job_id"]
            == queued
        )
        detail = next(w for w in client.get(W).json()["workers"] if w["id"] == worker)
        assert detail["capabilities"]["job_types"] == ["transcribe", "lyrics_align"]
        with db.connect(write=True) as conn:
            conn.execute(
                "UPDATE compute_jobs SET lease_expires_at='2001-01-01T00:00:00+00:00' WHERE id=?",
                (queued,),
            )
        assert (
            client.post(J + "/" + queued + "/progress", headers=headers, json={}).status_code == 409
        )
        changed = client.get(C + "/jobs/" + queued).json()
        assert changed["status"] == "queued" and changed["worker_name"] is None
        assert client.patch(
            C + "/jobs/" + queued + "/schedule",
            headers=HEADERS,
            json={"mode": "after_episode", "version": changed["version"]},
        ).is_success
        assert claim(client, other).json()["job_id"] == queued
        assert (
            client.post(C + "/jobs/" + queued + "/cancel", headers=HEADERS).json()["status"]
            == "cancelled"
        )
        assert (
            client.post(J + "/" + queued + "/complete", headers=other, json=result).status_code
            == 409
        )
        assert client.get(lyrics).json() == before


def test_voiceprint_only_keeps_edited_content(settings, authenticated_client):
    with authenticated_client(settings) as client:
        _seed_episode(settings)
        episode = P + "/episodes/ep-1/transcribe"
        _, headers = node(client, "voices")
        body = {"job_type": "voiceprint_only"}
        assert client.post(episode, headers=HEADERS, json=body).status_code == 409
        original = [{"start": 1, "end": 2, "text": "原稿", "cluster_id": "a"}]
        polished = [original[0] | {"text": "已校正", "cluster_id": "b"}]
        db = Database(settings.data_dir)
        with db.connect(write=True) as conn:
            conn.execute(
                """INSERT INTO podcast_episode_transcripts(episode_id,status,raw_segments_json,
             polished_segments_json,speaker_map_json,updated_at,transcript_version)
             VALUES('ep-1','ready',?,?,?,?,4)""",
                (
                    json.dumps(original),
                    json.dumps(polished),
                    json.dumps({"b": "阿青"}),
                    datetime.now(UTC).isoformat(),
                ),
            )
        assert client.post(episode, headers=HEADERS, json=body).is_success
        job = claim(client, headers, ("voiceprint_only",)).json()
        assert job["input_segments"] == polished
        complete = J + "/" + job["job_id"] + "/complete"
        content = body | {
            "embedding_model": "m1",
            "cluster_embeddings": {"b": {"embedding": _basis(0), "embedding_model": "m2"}},
            "segments": original,
        }
        assert client.post(complete, headers=headers, json=content).status_code == 422
        content["embedding_model"] = "m2"
        assert client.post(complete, headers=headers, json=content).is_success
        with db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM podcast_episode_transcripts WHERE episode_id='ep-1'"
            ).fetchone()
            assert json.loads(row["raw_segments_json"]) == original
            assert json.loads(row["polished_segments_json"]) == polished
            assert json.loads(row["speaker_map_json"]) == {"b": "阿青"}
            assert row["transcript_version"] == 4 and row["embedding_dim"] == 192


def test_ambiguous_cues_are_not_names():
    cluster = {"embedding": [1, 0], "embedding_model": "m1"}
    first = cluster | {"name": "甲"}
    second = cluster | {"name": "乙"}
    for seeds in ([first, second], [second, first], [first | {"embedding_model": "m2"}]):
        assert resolve_local_speaker_map([], {"a": cluster}, seeds) == {"a": "说话人 1"}


def test_upgrade_81_preserves_review_and_requeues_inflight():
    import sqlite3

    from wildstring import compute_schema, podcast_transcription_schema

    db = sqlite3.connect(":memory:")
    db.executescript("""
    CREATE TABLE users(id TEXT PRIMARY KEY);
    CREATE TABLE podcasts(id TEXT PRIMARY KEY);
    CREATE TABLE podcast_episodes(id TEXT PRIMARY KEY);
    CREATE TABLE tracks(id TEXT PRIMARY KEY);
    CREATE TABLE libraries(id TEXT PRIMARY KEY);
    INSERT INTO podcast_episodes VALUES ('first'),('next');
    """)
    podcast_transcription_schema.migrate(db)
    db.executescript("""
    ALTER TABLE podcast_episode_transcripts ADD COLUMN transcript_version INTEGER NOT NULL DEFAULT 1;
    ALTER TABLE podcast_episode_transcripts ADD COLUMN review_scope TEXT NOT NULL DEFAULT 'none';
    INSERT INTO podcast_transcription_jobs(id,episode_id,status,created_at,updated_at)
        VALUES ('old','first','completed','a','b'),('live','next','running','b','c');
    INSERT INTO podcast_episode_transcripts(episode_id,job_id,raw_segments_json,polished_segments_json,
        transcript_version,review_scope,updated_at) VALUES ('first','old','[1]','[2]',5,'complete','c');
    PRAGMA user_version=81;
    """)
    compute_schema.migrate(db)
    assert db.execute("PRAGMA foreign_keys").fetchone() == (1,)
    assert not db.execute("PRAGMA foreign_key_check").fetchall()
    assert db.execute("SELECT id,status FROM compute_jobs ORDER BY created_at").fetchall() == [
        ("old", "completed"),
        ("live", "queued"),
    ]
    assert db.execute("""SELECT job_id,raw_segments_json,polished_segments_json,transcript_version,review_scope
                         FROM podcast_episode_transcripts""").fetchone() == (
        "old",
        "[1]",
        "[2]",
        5,
        "complete",
    )
    db.execute("DELETE FROM compute_jobs WHERE id='old'")
    assert db.execute("SELECT job_id FROM podcast_episode_transcripts").fetchone() == (None,)
    db.close()
