"""Unit tests for the field-level parity fingerprinting and diff logic."""

from __future__ import annotations

import json

import pytest

from benchmarks.parity.fingerprint import (
    compute_diffs,
    diff_step,
    extract_fingerprint,
    load_allowed_differences,
    normalize_volatile,
    render_markdown,
)


def test_normalize_volatile_replaces_ids_timestamps_tokens_and_digests():
    payload = {
        "id": "123e4567-e89b-12d3-a456-426614174000",
        "created_at": "2026-12-20T01:02:03.456Z",
        "digest": "a" * 64,
        "token": "ws_abcdefghijklmnopqrstuvwxyz123456",
        "etag": '"abc123"',
        "trace_id": "trace-xyz",
        "title": "北京 000000",
        "count": 36,
        "ok": True,
        "nested": [{"updated_at": "2026-12-20 01:02:03"}],
    }
    normalized = normalize_volatile(payload)
    assert normalized["id"] == "<uuid>"
    assert normalized["created_at"] == "<timestamp>"
    assert normalized["digest"] == "<sha256>"
    assert normalized["token"] == "<token>"
    assert normalized["etag"] == "<etag>"
    assert normalized["trace_id"] == "<trace_id>"
    assert normalized["title"] == "北京 000000"
    assert normalized["count"] == 36
    assert normalized["ok"] is True
    assert normalized["nested"] == [{"updated_at": "<timestamp>"}]


def test_extract_fingerprint_merges_list_items_and_distinguishes_bool_from_int():
    body = {
        "total": 2,
        "loved": False,
        "score": 1.5,
        "items": [
            {"id": "1", "note": "hi"},
            {"id": "2", "note": None},
        ],
        "empty": [],
    }
    fp = extract_fingerprint(body)
    assert fp == {
        "$": ["object"],
        "$.empty": ["array"],
        "$.items": ["array"],
        "$.items[]": ["object"],
        "$.items[].id": ["string"],
        "$.items[].note": ["null", "string"],
        "$.loved": ["bool"],
        "$.score": ["float"],
        "$.total": ["int"],
    }


def test_diff_step_reports_missing_extra_type_and_value_mismatches():
    py_step = {
        "id": "tracks_list",
        "owner": "rs-3/go-2",
        "method": "GET",
        "path": "/api/v1/tracks",
        "status": 200,
        "fingerprint": {
            "$": ["object"],
            "$.total": ["int"],
            "$.items": ["array"],
            "$.items[].id": ["string"],
            "$.items[].loved": ["bool"],
        },
        "checks": {"total": 36, "total_matches": True},
    }
    tgt_step = {
        "id": "tracks_list",
        "status": 200,
        "fingerprint": {
            "$": ["object"],
            "$.total": ["float"],
            "$.items": ["array"],
            "$.items[].id": ["string"],
            "$.items[].extra_field": ["string"],
        },
        "checks": {"total": 35, "total_matches": False},
    }
    diff = diff_step("rust", py_step, tgt_step)
    assert diff["failed"] is True
    assert diff["status_mismatch"] is None
    assert diff["missing_keys"] == ["$.items[].loved"]
    assert diff["extra_keys"] == ["$.items[].extra_field"]
    assert diff["type_mismatches"] == [
        {"path": "$.total", "expected": ["int"], "actual": ["float"]}
    ]
    assert diff["value_mismatches"] == [
        {"check": "total", "expected": 36, "actual": 35},
        {"check": "total_matches", "expected": True, "actual": False},
    ]


def test_diff_step_respects_allowed_differences_and_passes_when_only_extra_or_allowed():
    py_step = {
        "id": "books_notes_search",
        "owner": "rs-6/go-2",
        "method": "GET",
        "path": "/api/v1/books/notes/search",
        "status": 200,
        "fingerprint": {"$": ["object"], "$.items": ["array"], "$.query": ["string"]},
        "checks": {},
    }
    tgt_step = {
        "id": "books_notes_search",
        "status": 404,
        "fingerprint": {"$": ["object"], "$.detail": ["string"]},
        "checks": {},
    }
    allowed = [
        {
            "target": "rust",
            "step": "books_notes_search",
            "kind": "status",
            "reason": "Pending rs-6 implementation",
        },
        {
            "target": "rust",
            "step": "books_notes_search",
            "kind": "missing_key",
            "path": "$.*",
            "reason": "Pending rs-6 implementation",
        },
    ]
    diff = diff_step("rust", py_step, tgt_step, allowed=allowed)
    assert diff["status_mismatch"] == {"expected": 200, "actual": 404}
    assert diff["missing_keys"] == ["$.items", "$.query"]
    assert diff["unallowed_missing_keys"] == []
    assert diff["failed"] is False
    assert len(diff["allowed_applied"]) == 3


def test_diff_step_flags_empty_body_when_python_returned_json_with_same_status():
    py_step = {
        "id": "health",
        "owner": "rs-1/go-2",
        "method": "GET",
        "path": "/health",
        "status": 200,
        "fingerprint": {"$": ["object"], "$.status": ["string"]},
        "checks": {},
    }
    tgt_step = {"id": "health", "status": 200, "fingerprint": {}, "checks": {}}
    diff = diff_step("go", py_step, tgt_step)
    assert diff["failed"] is True
    assert diff["missing_keys"] == ["$"]


def test_compute_diffs_and_render_markdown():
    results = {
        "python": [
            {
                "id": "s1",
                "owner": "rs-3/go-2",
                "method": "GET",
                "path": "/a",
                "status": 200,
                "fingerprint": {"$": ["object"], "$.a": ["int"]},
                "checks": {"a": 1},
            }
        ],
        "go": [
            {
                "id": "s1",
                "status": 200,
                "fingerprint": {"$": ["object"], "$.a": ["int"]},
                "checks": {"a": 1},
            }
        ],
        "rust": [
            {
                "id": "s1",
                "status": 200,
                "fingerprint": {"$": ["object"], "$.b": ["int"]},
                "checks": {"a": None},
            }
        ],
    }
    comp = compute_diffs(results)
    assert comp["failed"] is True
    assert comp["summary"]["go"]["failed_steps"] == 0
    assert comp["summary"]["rust"]["failed_steps"] == 1
    assert comp["summary"]["rust"]["missing_keys"] == 1
    md = render_markdown(
        {
            "dataset": {"tracks": 36},
            "images": {
                "python": {"image": "py"},
                "go": {"image": "go"},
                "rust": {"image": "rs"},
            },
            "results": results,
            "comparison": comp,
        }
    )
    assert "| `s1` | `GET /a` | rs-3/go-2 | 200 |" in md
    assert "$.a" in md
    assert "$.b" in md


def test_load_allowed_differences_requires_reason(tmp_path):
    bad = tmp_path / "bad.json"
    bad.write_text(json.dumps({"differences": [{"target": "go", "step": "s1"}]}))
    with pytest.raises(ValueError, match="reason"):
        load_allowed_differences(bad)

    good = tmp_path / "good.json"
    good.write_text(
        json.dumps(
            {"differences": [{"target": "go", "step": "s1", "kind": "status", "reason": "ok"}]}
        )
    )
    assert len(load_allowed_differences(good)) == 1
