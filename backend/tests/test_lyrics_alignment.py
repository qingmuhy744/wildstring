"""Review and apply the exact timed snapshot without writing to the source files."""

import json
from copy import deepcopy

import pytest
from fastapi import HTTPException
from test_assets import audio, url
from test_personal_library import HEADERS

from wildstring.database import Database
from wildstring.library.lyric_edits import lyrics_snapshot
from wildstring.library.lyrics import lyric_text
from wildstring.lyrics_alignment import validate_result


def source():
    return {
        "kind": "synced",
        "source": "user",
        "lines": [
            {"text": "作词：甲", "time_ms": 0},
            {
                "text": "雨落\nRain falls",
                "time_ms": 1000,
                "words": [{"text": "雨落", "start_ms": 1010, "end_ms": 1440}],
            },
            {"text": "雨落", "time_ms": 2000},
        ],
        "layers": {
            "translation": [{"text": "Rain falls", "time_ms": 1010}],
            "romanization": [{"text": "yu luo", "time_ms": 2000}],
        },
    }


def aligned(ids):
    return {
        "bundle": {
            "kind": "synced",
            "lines": [
                {
                    "time_ms": 1200,
                    "end_ms": 1500,
                    "text": "雨落",
                    "words": [
                        {"text": "雨", "start_ms": 1200, "end_ms": 1300},
                        {"text": "落", "start_ms": 1300, "end_ms": 1500},
                    ],
                },
                {"time_ms": 2470, "end_ms": 2800, "text": "雨落"},
            ],
        },
        "line_diagnostics": [
            {"line_id": ids[0], "confidence": 0.95, "low_confidence": False},
            {"line_id": ids[1], "confidence": 0.10, "low_confidence": True},
        ],
    }


def test_section_markers_and_sung_lines_with_whitespace():
    lines = ["[ Verse 2 ]:", "Hook", "【Chorus 】", "intro 12：", "hook" + " " * 8000 + "me"]
    _, rows = lyrics_snapshot({"lines": [{"text": s, "time_ms": 0} for s in lines]})
    assert [row["sung"] for row in rows] == [False, False, False, False, True]


def test_alignment_rejects_wrong_ids_lyrics_words_and_bounds():
    _, rows = lyrics_snapshot(source())
    assert [r["sung"] for r in rows] == [False, True, True]
    ids = [row["line_id"] for row in rows if row["sung"]]
    assert len(set(ids)) == 2
    payload = {"snapshot": {"lines": rows, "duration_ms": 3000}}
    result = aligned(ids)
    validate_result(payload, result)
    for change in [
        lambda d: d["line_diagnostics"].reverse(),
        lambda d: d["line_diagnostics"][0].pop("line_id"),
        lambda d: d["line_diagnostics"][0].update(confidence=5),
        lambda d: d["bundle"]["lines"].pop(),
        lambda d: d["bundle"]["lines"][1].update(text="改字"),
        lambda d: d["bundle"]["lines"][1].update(end_ms=3200),
        lambda d: d["bundle"]["lines"][1].update(time_ms=900),
        lambda d: d["bundle"]["lines"][0]["words"][0].update(text="改字"),
        lambda d: d["bundle"]["lines"][0]["words"][1].update(start_ms=1290),
    ]:
        invalid = deepcopy(result)
        change(invalid)
        with pytest.raises(HTTPException) as exc:
            validate_result(payload, invalid)
        assert exc.value.status_code == 422


def setup_song(settings):
    path = audio(settings)
    public = url(settings)
    track = public.split("/")[-1]
    with Database(settings.data_dir).connect(write=True) as db:
        db.execute("UPDATE tracks SET duration_ms=3000 WHERE id=?", (track,))
        db.execute(
            "INSERT INTO track_lyrics(track_id,text,version,portable_bundle) VALUES(?,?,1,?)",
            (track, lyric_text(source()), json.dumps(source())),
        )
    return path, public.replace("/tracks/", "/manage/tracks/")


def base(record):
    return {key: record[key] for key in ("version", "file_version", "source_digest")}


def apply_payload(preview):
    return {
        **base(preview),
        "strategy": preview["strategy"],
        "offset_ms": preview["offset_ms"],
        "preview_digest": preview["preview_digest"],
        "idempotency_key": "apply-1",
    }


def test_calibrate_timing_review_apply_and_restore(settings, authenticated_client):
    path, manage = setup_song(settings)
    original_audio = path.read_bytes()
    lyrics = manage + "/lyrics"
    endpoint = lyrics + "/alignments"
    database = Database(settings.data_dir)
    with authenticated_client(settings) as client:
        before = client.get(lyrics).json()
        body = {**base(before), "mode": "calibrate", "schedule": {"mode": "after_chunk"}}
        assert client.post(endpoint, json=body).status_code == 403
        assert client.post(endpoint, headers=HEADERS, json=body).status_code == 409
        worker = client.post(
            "/api/v1/podcasts/transcription-workers", headers=HEADERS, json={"name": "lyrics-node"}
        ).json()["worker"]["id"]
        with database.connect(write=True) as db:
            db.execute(
                """UPDATE transcription_workers SET capabilities_json=? WHERE id=?""",
                (json.dumps({"job_types": ["lyrics_align"], "after_chunk": True}), worker),
            )
            db.execute("INSERT INTO worker_libraries SELECT ?,library_id FROM tracks", (worker,))
        queued = client.post(endpoint, headers=HEADERS, json=body)
        assert queued.status_code == 202, queued.text
        job_id = queued.json()["job_id"]
        assert client.get(endpoint).json()["job_id"] == job_id
        job = f"{endpoint}/{job_id}"
        assert client.get(job).status_code == 409
        with database.connect(write=True) as db:
            payload = json.loads(
                db.execute(
                    "SELECT extra_options_json FROM compute_jobs WHERE id=?", (job_id,)
                ).fetchone()[0]
            )
            assert payload["lyrics_text"] == "[00:01.000]雨落\n[00:02.000]雨落"
            result = aligned(payload["lyrics_line_ids"])
            validate_result(payload, result)
            db.execute(
                "UPDATE compute_jobs SET status='completed',result_json=? WHERE id=?",
                (json.dumps(result), job_id),
            )
        preview = client.get(job).json()
        assert preview["suggested_offset_ms"] == 200
        assert preview["lines"][1]["new_time_ms"] == 1200
        assert preview["lines"][2]["low_confidence"]
        assert preview["median_absolute_error_ms"] == 200 and preview["corrected_error_ms"] == 0
        shift = client.get(job + "?strategy=shift").json()
        assert shift["lines"][1]["words"][0]["start_ms"] == 1210
        assert shift["lines"][2]["new_time_ms"] == 2200
        assert client.get(lyrics).json() == before
        apply = job + "/apply"
        body = apply_payload(preview)
        assert (
            client.post(
                apply, headers=HEADERS, json=body | {"preview_digest": shift["preview_digest"]}
            ).status_code
            == 409
        )
        for _ in range(2):
            accepted = client.post(apply, headers=HEADERS, json=body)
            assert accepted.json() == {"applied_version": 2}, accepted.text
        assert client.get(endpoint).json()["job_id"] is None
        assert client.post(apply, headers=HEADERS, json=apply_payload(shift)).status_code == 409
        updated = client.get(lyrics).json()
        effective = updated["effective"]
        assert effective["lines"][0]["text"] == "作词：甲"
        assert effective["lines"][1]["text"] == "雨落\nRain falls"
        assert effective["lines"][1]["words"][1]["start_ms"] == 1300
        assert effective["layers"]["translation"][0]["time_ms"] == 1210
        assert effective["layers"]["romanization"][0]["time_ms"] == 2470
        assert effective["lines"][2]["romanization"] == "yu luo"
        assert path.read_bytes() == original_audio and not path.with_suffix(".lrc").exists()
        entries = client.get(manage + "/history?kind=track_lyrics").json()["items"]
        assert len(entries) == 1 and entries[0]["source"] == "alignment"
        restored = client.post(
            f"{manage}/history/{entries[0]['id']}/restore",
            headers=HEADERS,
            json={"version": 2, "file_version": updated["file_version"]},
        )
        assert restored.json()["record"]["effective"] == before["effective"]


def test_manual_shift_without_worker_and_stale_audio(settings, authenticated_client):
    path, manage = setup_song(settings)
    root = manage + "/lyrics/alignments/manual"
    with authenticated_client(settings) as client:
        assert client.get(root + "?strategy=shift&offset_ms=-50").status_code == 422
        preview = client.get(root + "?strategy=shift&offset_ms=50").json()
        assert preview["lines"][1]["words"][0]["start_ms"] == 1060
        path.with_suffix(".lrc").write_text("[00:00.200]外部更新")
        assert (
            client.post(root + "/apply", headers=HEADERS, json=apply_payload(preview)).status_code
            == 409
        )
        preview = client.get(root + "?strategy=shift&offset_ms=50").json()
        for _ in range(2):
            assert (
                client.post(
                    root + "/apply", headers=HEADERS, json=apply_payload(preview)
                ).status_code
                == 200
            )
        current = client.get(manage + "/lyrics").json()
        assert current["version"] == 2
        assert current["effective"]["layers"]["translation"][0]["time_ms"] == 1060
        assert current["effective"]["layers"]["romanization"][0]["time_ms"] == 2050
