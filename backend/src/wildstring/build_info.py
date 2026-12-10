"""Resolve deterministic build metadata for source trees and packaged installations."""

import json
import os
import re
import subprocess
from datetime import UTC, datetime
from pathlib import Path

FIELDS = ("build_number", "commit_sha", "commit_time", "dirty")


def _normalize(field, value):
    if field == "build_number" and re.fullmatch(r"[1-9][0-9]*", str(value)):
        return int(value)
    if field == "commit_sha" and isinstance(value, str) and re.fullmatch(r"[a-fA-F0-9]{40}", value):
        return value.lower()
    if field == "commit_time":
        stamp = datetime.fromisoformat(str(value))
        if stamp.tzinfo:
            return stamp.astimezone(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")
    if field == "dirty" and str(value).lower() in {"0", "false", "1", "true"}:
        return str(value).lower() in {"1", "true"}
    raise ValueError(f"Invalid {field}")


def _git_fields(root):
    def git(*args):
        return subprocess.check_output(
            ["git", *args], cwd=root, stderr=subprocess.DEVNULL, text=True
        ).strip()  # nosec B603 B607

    if root is None or not (root / ".git").exists():
        return {}
    try:
        if git("rev-parse", "--is-shallow-repository") != "false":
            return {}
        return {
            "build_number": git("rev-list", "--count", "HEAD"),
            "commit_sha": git("rev-parse", "HEAD"),
            "commit_time": git("show", "-s", "--format=%cI", "HEAD"),
            "dirty": bool(git("status", "--porcelain", "--", ".", ":(exclude,glob)**/.env*")),
        }
    except (OSError, subprocess.CalledProcessError):
        return {}


def resolve_build(root: Path | None, info_file: Path, *, packaged_first=False, strict=False):
    def embedded():
        if info_file.is_file():
            try:
                data = json.loads(info_file.read_text())
                if not isinstance(data, dict):
                    raise ValueError("Expected a build metadata object")
                return data
            except (OSError, ValueError) as error:
                if strict:
                    raise ValueError(f"Invalid build metadata in {info_file}") from error
        return {}

    def environment():
        return {field: os.getenv(f"WILDSTRING_{field.upper()}") for field in FIELDS}

    sources = (embedded, environment) if packaged_first else (environment, embedded)
    result = {}
    for load in (*sources, lambda: _git_fields(root)):
        if len(result) == len(FIELDS):
            break
        source = load()
        for field in FIELDS:
            if field in result or source.get(field) in (None, ""):
                continue
            try:
                result[field] = _normalize(field, source[field])
            except (ValueError, OverflowError) as error:
                if strict:
                    raise ValueError(f"Invalid build field: {field}") from error
    missing = [field for field in FIELDS if field not in result]
    if strict and missing:
        raise ValueError(
            f"Missing {', '.join(missing)}: supply build metadata or a complete Git history"
        )
    return {field: result.get(field, False if field == "dirty" else None) for field in FIELDS}
