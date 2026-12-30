"""Print the release build identity, or emit outputs for a GitHub Actions step."""

import argparse
import json
import os
import re
import subprocess
from datetime import UTC, datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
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


def git_build(root: Path):
    """Read local HEAD without any release or environment overrides."""

    def git(*args):
        return subprocess.check_output(
            ["git", *args], cwd=root, stderr=subprocess.DEVNULL, text=True
        ).strip()  # nosec B603 B607

    if not (root / ".git").exists():
        return {}
    try:
        if git("rev-parse", "--is-shallow-repository") != "false":
            return {}
        return {
            "build_number": int(git("rev-list", "--count", "HEAD")),
            "commit_sha": git("rev-parse", "HEAD"),
            "commit_time": git("show", "-s", "--format=%cI", "HEAD"),
            "dirty": bool(git("status", "--porcelain", "--", ".", ":(exclude,glob)**/.env*")),
        }
    except (OSError, subprocess.CalledProcessError):
        return {}


def resolve_build(root: Path, info_file: Path, *, strict=False):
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

    result = {}
    for load in (environment, embedded, lambda: git_build(root)):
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


def go_version(root: Path) -> str:
    source = (root / "backend-go/main.go").read_text()
    version = re.search(r'^const defaultAppVersion = "([^"]+)"$', source, re.MULTILINE)
    if version is None:
        raise ValueError("Missing defaultAppVersion in backend-go/main.go")
    return version[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--github-output", action="store_true")
    parser.add_argument("--info-file", type=Path, default=ROOT / "build-info.json")
    args = parser.parse_args()
    try:
        version = go_version(ROOT)
        build = resolve_build(ROOT, args.info_file, strict=args.strict)
    except ValueError as error:
        parser.error(str(error))
        return
    identity = {"version": version, **build}
    if args.github_output:
        for field, value in identity.items():
            print(f"{field}={str(value).lower() if isinstance(value, bool) else value}")
    else:
        print(json.dumps(identity))


if __name__ == "__main__":
    main()
