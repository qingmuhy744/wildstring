"""Structural JSON fingerprinting, volatile normalization, and diffing."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any

UUID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.IGNORECASE
)
ISO_TS_RE = re.compile(r"^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})?$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$", re.IGNORECASE)
ETAG_RE = re.compile(r'^(?:W/)?"[^"]+"$')
TOKEN_RE = re.compile(r"^ws[asr]?_[A-Za-z0-9_-]{16,}$")

VOLATILE_KEY_PARTS = frozenset(
    {
        "etag",
        "trace_id",
        "request_id",
        "session_id",
        "created_at",
        "updated_at",
        "started_at",
        "finished_at",
        "added_at",
        "last_played_at",
        "loved_at",
        "last_seen_at",
        "expires_at",
        "revoked_at",
        "generated_at",
        "checked_at",
        "token",
        "token_prefix",
        "password",
        "client_secret",
    }
)


def json_type(value: Any) -> str:
    """Return the canonical JSON type name, distinguishing bool from int."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, int):
        return "int"
    if isinstance(value, float):
        return "float"
    if isinstance(value, str):
        return "string"
    if isinstance(value, list):
        return "array"
    if isinstance(value, dict):
        return "object"
    return type(value).__name__


def normalize_volatile(value: Any, *, key: str | None = None) -> Any:
    """Replace volatile values (UUIDs, timestamps, ETags, digests, tokens) with placeholders."""
    if isinstance(value, str):
        if UUID_RE.match(value):
            return "<uuid>"
        if ISO_TS_RE.match(value):
            return "<timestamp>"
        if TOKEN_RE.match(value):
            return "<token>"
        if SHA256_RE.match(value):
            return "<sha256>"
        if key and key.lower() == "etag" and ETAG_RE.match(value):
            return "<etag>"
        if key and key.lower() in VOLATILE_KEY_PARTS and value:
            return f"<{key.lower()}>"
        return value
    if isinstance(value, dict):
        return {k: normalize_volatile(v, key=k) for k, v in value.items()}
    if isinstance(value, list):
        return [normalize_volatile(item, key=key) for item in value]
    return value


def extract_fingerprint(body: Any) -> dict[str, list[str]]:
    """Build a sorted map of recursive JSON path -> sorted list of observed JSON types.

    List items are merged under `<path>[]` so schemas are compared regardless of list order.
    """
    observed: dict[str, set[str]] = {}

    def walk(node: Any, path: str) -> None:
        t = json_type(node)
        observed.setdefault(path, set()).add(t)
        if isinstance(node, dict):
            for key, child in node.items():
                child_path = f"{path}.{key}" if path else key
                walk(child, child_path)
        elif isinstance(node, list):
            for item in node:
                walk(item, f"{path}[]")

    walk(body, "$")
    return {path: sorted(types) for path, types in sorted(observed.items())}


def _normalize_type_set(types: list[str]) -> set[str]:
    """Compare JSON types while preserving nullability and bool/number separation."""
    return set(types)


def _types_compatible(expected: list[str], actual: list[str]) -> bool:
    exp = _normalize_type_set(expected)
    act = _normalize_type_set(actual)
    return exp == act


def _rule_matches(
    rule: dict[str, Any], target: str, step_id: str, kind: str, path: str = ""
) -> bool:
    if rule.get("target") not in (None, "*", target):
        return False
    if rule.get("step") not in (None, "*", step_id):
        return False
    if rule.get("kind") not in (None, "*", kind):
        return False
    pattern = rule.get("path")
    if pattern is not None and pattern != "*":
        if pattern.endswith("*"):
            return path.startswith(pattern[:-1])
        return path == pattern
    return True


def load_allowed_differences(path: Path | None) -> list[dict[str, Any]]:
    if path is None or not path.exists():
        return []
    raw = json.loads(path.read_text(encoding="utf-8"))
    entries = raw.get("differences", raw) if isinstance(raw, dict) else raw
    if not isinstance(entries, list):
        raise TypeError("allowed_differences.json must contain a list under 'differences'")
    for item in entries:
        if not isinstance(item, dict) or not item.get("reason"):
            raise ValueError(f"Each allowed difference must be an object with 'reason': {item!r}")
    return entries


def diff_step(
    target: str,
    py_step: dict[str, Any],
    tgt_step: dict[str, Any],
    allowed: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Compare one step's status, JSON structural fingerprint, and value checks."""
    rules = allowed or []
    step_id = py_step["id"]
    py_status = py_step.get("status")
    tgt_status = tgt_step.get("status")
    allowed_applied: list[dict[str, str]] = []

    def is_allowed(kind: str, path: str = "") -> bool:
        for rule in rules:
            if _rule_matches(rule, target, step_id, kind, path):
                allowed_applied.append({"kind": kind, "path": path, "reason": rule["reason"]})
                return True
        return False

    status_mismatch = None
    unallowed_status = False
    if py_status != tgt_status:
        status_mismatch = {"expected": py_status, "actual": tgt_status}
        if not is_allowed("status"):
            unallowed_status = True

    py_fp: dict[str, list[str]] = py_step.get("fingerprint") or {}
    tgt_fp: dict[str, list[str]] = tgt_step.get("fingerprint") or {}

    missing_keys: list[str] = []
    unallowed_missing: list[str] = []
    extra_keys: list[str] = []
    type_mismatches: list[dict[str, Any]] = []

    # If the target returned a completely different HTTP status (e.g. 404/405/500),
    # still record key diffs when both returned JSON objects so the gap is transparent,
    # unless target returned no JSON fingerprint.
    if py_fp and tgt_fp:
        for path, exp_types in py_fp.items():
            if path not in tgt_fp:
                # If this path is inside an array (`foo[].bar`) and target's `foo` array was empty
                # in this step while Python's was non-empty, still flag it unless empty-list rule applies;
                # Wait: when BOTH are non-empty or Python has keys, missing key is a real signal!
                missing_keys.append(path)
                if not is_allowed("missing_key", path):
                    unallowed_missing.append(path)
            elif not _types_compatible(exp_types, tgt_fp[path]) and not is_allowed(
                "type_mismatch", path
            ):
                type_mismatches.append(
                    {"path": path, "expected": exp_types, "actual": tgt_fp[path]}
                )
        for path in tgt_fp:
            if path not in py_fp and not is_allowed("extra_key", path):
                extra_keys.append(path)
    elif py_fp and not tgt_fp and py_status == tgt_status:
        # Target returned non-JSON or empty body when Python returned JSON with same status.
        missing_keys.append("$")
        if not is_allowed("missing_key", "$"):
            unallowed_missing.append("$")

    py_checks: dict[str, Any] = py_step.get("checks") or {}
    tgt_checks: dict[str, Any] = tgt_step.get("checks") or {}
    value_mismatches: list[dict[str, Any]] = []
    for check_name, exp_val in py_checks.items():
        act_val = tgt_checks.get(check_name)
        if act_val != exp_val and not is_allowed("value_mismatch", check_name):
            value_mismatches.append({"check": check_name, "expected": exp_val, "actual": act_val})

    failed = bool(unallowed_status or unallowed_missing)
    return {
        "id": step_id,
        "owner": py_step.get("owner", "shared"),
        "method": py_step.get("method"),
        "path": py_step.get("path"),
        "python_status": py_status,
        "target_status": tgt_status,
        "status_mismatch": status_mismatch,
        "missing_keys": missing_keys,
        "unallowed_missing_keys": unallowed_missing,
        "extra_keys": extra_keys,
        "type_mismatches": type_mismatches,
        "value_mismatches": value_mismatches,
        "allowed_applied": allowed_applied,
        "failed": failed,
    }


def compute_diffs(
    results_by_target: dict[str, list[dict[str, Any]]],
    allowed: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Compare Go and Rust (or any non-python target) against Python step-by-step."""
    py_steps = results_by_target.get("python", [])
    py_by_id = {step["id"]: step for step in py_steps}
    targets = [name for name in results_by_target if name != "python"]
    diffs: dict[str, list[dict[str, Any]]] = {}
    summary: dict[str, dict[str, int]] = {}
    failed = False

    for target in targets:
        tgt_by_id = {step["id"]: step for step in results_by_target[target]}
        target_diffs: list[dict[str, Any]] = []
        counts = {
            "steps": len(py_steps),
            "status_mismatches": 0,
            "steps_with_missing_keys": 0,
            "missing_keys": 0,
            "extra_keys": 0,
            "type_mismatches": 0,
            "value_mismatches": 0,
            "failed_steps": 0,
        }
        for py_step in py_steps:
            tgt_step = tgt_by_id.get(
                py_step["id"],
                {"id": py_step["id"], "status": None, "fingerprint": {}, "checks": {}},
            )
            entry = diff_step(target, py_step, tgt_step, allowed=allowed)
            target_diffs.append(entry)
            if entry["status_mismatch"]:
                counts["status_mismatches"] += 1
            if entry["missing_keys"]:
                counts["steps_with_missing_keys"] += 1
                counts["missing_keys"] += len(entry["missing_keys"])
            counts["extra_keys"] += len(entry["extra_keys"])
            counts["type_mismatches"] += len(entry["type_mismatches"])
            counts["value_mismatches"] += len(entry["value_mismatches"])
            if entry["failed"]:
                counts["failed_steps"] += 1
                failed = True
        diffs[target] = target_diffs
        summary[target] = counts

    return {
        "steps_order": [s["id"] for s in py_steps],
        "python_step_count": len(py_by_id),
        "diffs": diffs,
        "summary": summary,
        "failed": failed,
    }


def _short_list(items: list[str], limit: int = 4) -> str:
    if not items:
        return "—"
    shown = [x.replace("|", "\\|") for x in items[:limit]]
    suffix = f" (+{len(items) - limit})" if len(items) > limit else ""
    return ", ".join(shown) + suffix


def render_markdown(report: dict[str, Any]) -> str:
    """Render a compact Markdown comparison table across Python, Go, and Rust."""
    targets = [t for t in report.get("results", {}) if t != "python"]
    diffs = report.get("comparison", {}).get("diffs", {})
    summary = report.get("comparison", {}).get("summary", {})
    steps_order = report.get("comparison", {}).get("steps_order", [])
    py_by_id = {s["id"]: s for s in report.get("results", {}).get("python", [])}

    lines = [
        "# Field-Level Backend Parity Report",
        "",
        f"- Fixture: `{report.get('dataset', {}).get('tracks', '?')}` tracks",
        "- Images: "
        + ", ".join(
            f"`{name}`=`{meta.get('image', '?')}`"
            for name, meta in report.get("images", {}).items()
        ),
        "",
        "## Summary",
        "",
        "| Target | Steps | Status Mismatches | Steps w/ Missing Keys | Missing Keys | Extra Keys | Type Mismatches | Value Mismatches | Failed Steps |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for target in targets:
        c = summary.get(target, {})
        lines.append(
            f"| {target} | {c.get('steps', 0)} | {c.get('status_mismatches', 0)} "
            f"| {c.get('steps_with_missing_keys', 0)} | {c.get('missing_keys', 0)} "
            f"| {c.get('extra_keys', 0)} | {c.get('type_mismatches', 0)} "
            f"| {c.get('value_mismatches', 0)} | {c.get('failed_steps', 0)} |"
        )

    lines.extend(["", "## Per-Step Comparison", ""])
    header = (
        "| Step | Endpoint | Owner | Py | "
        + " | ".join(f"{t} | {t} missing | {t} extra | {t} type | {t} val" for t in targets)
        + " |"
    )
    sep = (
        "| --- | --- | --- | ---: | "
        + " | ".join("---: | --- | --- | --- | ---" for _ in targets)
        + " |"
    )
    lines.extend([header, sep])

    diff_maps = {t: {d["id"]: d for d in diffs.get(t, [])} for t in targets}
    for step_id in steps_order:
        py_step = py_by_id.get(step_id, {})
        endpoint = f"`{py_step.get('method', '?')} {py_step.get('path', '?')}`"
        owner = py_step.get("owner", "shared")
        py_status = str(py_step.get("status", "—"))
        cols = [f"| `{step_id}` | {endpoint} | {owner} | {py_status}"]
        for target in targets:
            d = diff_maps[target].get(step_id, {})
            t_status = str(d.get("target_status", "—"))
            if d.get("status_mismatch"):
                t_status = f"**{t_status}**"
            missing = _short_list(d.get("missing_keys", []))
            extra = _short_list(d.get("extra_keys", []))
            types = _short_list(
                [
                    f"{m['path']}({'/'.join(m['expected'])}→{'/'.join(m['actual'])})"
                    for m in d.get("type_mismatches", [])
                ]
            )
            vals = _short_list(
                [
                    f"{m['check']}({m['expected']}→{m['actual']})"
                    for m in d.get("value_mismatches", [])
                ]
            )
            cols.append(f" {t_status} | {missing} | {extra} | {types} | {vals}")
        lines.append(" |".join(cols) + " |")

    return "\n".join(lines) + "\n"
