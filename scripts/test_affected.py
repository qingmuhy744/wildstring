#!/usr/bin/env python3
"""Detects and runs backend and Web E2E tests affected by current git changes.

Usage:
  python scripts/test_affected.py --scan-only   # Fast (<1s) report of stale assertions & affected specs
  python scripts/test_affected.py --run         # Run the affected Go, tool pytest & Web Playwright specs
  make test-affected                            # Wrapper for --run
"""

from __future__ import annotations

import argparse
import os
import posixpath
import re
import subprocess  # nosec B404
import sys
from functools import cache
from pathlib import Path

from web_suites import SUITES

ROOT = Path(__file__).resolve().parent.parent
WEB_TESTS_DIR = ROOT / "frontend/web/tests"
BACKEND_TESTS_DIR = ROOT / "scripts/tests"

SPECIAL_WEB_ENVS = {spec: env for env, specs in SUITES.values() for spec in specs}

# Most Playwright specs navigate through the UI instead of importing a page.
# Anchor those journeys at their entry points; dependencies inherit their callers' coverage.
PAGE_SPECS = {
    "main": "login-devices settings-navigation ui-design-standards",
    "qr-login": "login-devices",
    "oauth-authorize": "mcp-oauth",
    "desktop-install": "desktop-pwa",
    "command-search": "command-search-shortcuts",
    "assistant": "assistant-playable-context agent-platform agent-real assistant-research",
    "agent-settings": "agent-platform assistant-research",
    "agent-workbench": "task-scoped-draft-review mcp-drafts workbenches",
    "library": "collections song-album browse-real catalog-sort-real",
    "library-storage": "music-libraries music-rebind",
    "music-uploader": "import-folder gdrive-storage sharing",
    "metadata-editor": "manual-edit-conflict source-selection metadata-refresh",
    "playlist-editor": "playlist-offline queue-playlist-reorder",
    "track-list": "track-list-size collections playback",
    "player": "player-focus playback player-polish cast-output",
    "book-libraries-admin": "bookshelf-rules-rsi bookshelf",
    "book-reader": "bookshelf",
    "bookshelf": "bookshelf bookshelf-series-ai bookshelf-batch",
    "podcasts": "podcast-presentation podcast-episode podcast-search",
    "podcast-remote": "podcast-player",
    "podcast-libraries": "music-libraries",
    "podcast-programmes-admin": "podcast-identity-admin podcast-opml",
    "personal-settings": "personal-settings settings-navigation about-version",
    "management": "management settings-navigation music-libraries podcast-search-settings",
    "discover": "home-recommendations recommendations-unified",
}
WEB_ROOT = Path("frontend/web")
IMPORT = re.compile(r"""(?:\bfrom\s*|\bimport\s*(?:\(\s*)?)['"](\.{1,2}/[^'"]+)['"]""")


@cache
def web_importers(root: Path) -> dict[str, set[str]]:
    """Relative imports, re-exports, literal dynamic imports and CSS @imports."""
    modules = {
        path.relative_to(root).as_posix()
        for folder in ("src", "tests")
        for path in (root / WEB_ROOT / folder).rglob("*")
        if path.suffix in {".tsx", ".ts", ".css", ".json"}
    }
    reverse: dict[str, set[str]] = {}
    for module in modules:
        for ref in IMPORT.findall((root / module).read_text(encoding="utf-8")):
            base = posixpath.normpath(posixpath.join(posixpath.dirname(module), ref.split("?")[0]))
            for suffix in ("", ".ts", ".tsx", "/index.ts", "/index.tsx"):
                if base + suffix in modules:
                    reverse.setdefault(base + suffix, set()).add(module)
                    break
    return reverse


def affected_web_modules(files: list[str]) -> set[str]:
    pending = [
        path for path in files if path.startswith(("frontend/web/src/", "frontend/web/tests/"))
    ]
    visited: set[str] = set()
    while pending:
        current = pending.pop()
        if current not in visited:
            visited.add(current)
            pending.extend(web_importers(ROOT).get(current, ()))
    return visited


def visual_targets(files: list[str]) -> list[str]:
    if any(
        p.startswith("frontend/web/src/ui/") or p == "frontend/web/src/style.css" for p in files
    ):
        return ["test-ui", "audit-ui"]
    return []


QUOTED_STR = re.compile(r"""(["'`])([^"'`\n]{0,80})\1""")
CJK_CHAR = re.compile(r"[\u4e00-\u9fff]")
IGNORE_STRINGS = {
    "true",
    "false",
    "null",
    "undefined",
    "string",
    "number",
    "boolean",
    "object",
    "button",
    "input",
    "div",
    "span",
    "section",
    "header",
    "main",
    "nav",
    "utf-8",
    "application/json",
    "zh-CN",
    "en-US",
    # Synthetic podcast title used as search data in specs, not interface copy.
    "声东击西",
}


def git_output(args: list[str], *, check: bool = True) -> str:
    result = subprocess.run(  # nosec B603 B607
        ["git", *args],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if check and result.returncode != 0:
        detail = (
            result.stderr.strip() or result.stdout.strip() or f"exit status {result.returncode}"
        )
        raise SystemExit(f"git {' '.join(args)} failed: {detail}")
    return result.stdout


def _has_parent_commit() -> bool:
    result = subprocess.run(  # nosec B603 B607
        ["git", "rev-parse", "--verify", "--quiet", "HEAD~1"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    return result.returncode == 0


def changed_files(base: str | None) -> list[str]:
    if base:
        out = git_output(["diff", "--name-only", base])
    else:
        out = git_output(["status", "--porcelain"])
        files = []
        for line in out.splitlines():
            if len(line) > 3:
                path = line[3:].strip()
                if " -> " in path:
                    path = path.split(" -> ", 1)[1]
                files.append(path)
        if not files and _has_parent_commit():
            out = git_output(["diff", "--name-only", "HEAD~1", "HEAD"])
            files = [line.strip() for line in out.splitlines() if line.strip()]
        return sorted(set(files))
    return sorted({line.strip() for line in out.splitlines() if line.strip()})


def current_web_source_corpus() -> str:
    """Concatenate all current Web source & locale files to verify if a removed string is truly gone."""
    parts: list[str] = []
    src_dir = ROOT / "frontend/web/src"
    if src_dir.exists():
        for path in src_dir.rglob("*"):
            if path.is_file() and path.suffix in {".ts", ".tsx", ".json"}:
                parts.append(path.read_text(encoding="utf-8"))
    return "\n".join(parts)


def extract_removed_ui_strings(base: str | None) -> set[str]:
    diff_args = (
        ["diff", "-U0", base, "--", "frontend/web/src/"]
        if base
        else ["diff", "-U0", "HEAD", "--", "frontend/web/src/"]
    )
    diff_text = git_output(diff_args)
    if not diff_text and not base and _has_parent_commit():
        diff_text = git_output(["diff", "-U0", "HEAD~1", "HEAD", "--", "frontend/web/src/"])

    removed: set[str] = set()
    for line in diff_text.splitlines():
        if line.startswith(("---", "+++", "@@")):
            continue
        if line.startswith("-"):
            for _, match in QUOTED_STR.findall(line[1:]):
                candidate = match.strip()
                if candidate in IGNORE_STRINGS:
                    continue
                if (
                    candidate.startswith(("/", "./", "../", "http", "--", "#"))
                    or "{{" in candidate
                    or "${" in candidate
                ):
                    continue
                has_cjk = bool(CJK_CHAR.search(candidate))
                is_english_phrase = " " in candidate and len(candidate) >= 6
                if (has_cjk and len(candidate) >= 3) or is_english_phrase:
                    removed.add(candidate)

    if not removed:
        return set()

    corpus = current_web_source_corpus()
    # A string is truly extinct from the UI only if it no longer appears anywhere in frontend/web/src/
    return {phrase for phrase in removed if phrase not in corpus}


def scan_stale_assertions(removed_strings: set[str]) -> dict[str, list[tuple[int, str]]]:
    """Find Playwright specs that still reference UI strings removed in the current diff."""
    hits: dict[str, list[tuple[int, str]]] = {}
    if not removed_strings or not WEB_TESTS_DIR.exists():
        return hits

    for spec in sorted(WEB_TESTS_DIR.glob("*.spec.ts")):
        lines = spec.read_text(encoding="utf-8").splitlines()
        for idx, line in enumerate(lines, start=1):
            for phrase in sorted(removed_strings):
                if phrase in line:
                    hits.setdefault(spec.name, []).append((idx, phrase))
    return hits


def resolve_affected_tests(
    files: list[str],
    stale_hits: dict[str, list[tuple[int, str]]],
) -> tuple[list[str], list[str]]:
    web_specs: set[str] = set(stale_hits.keys())
    backend_tests: set[str] = set()

    all_backend_tests = (
        {p.name for p in BACKEND_TESTS_DIR.glob("test_*.py")}
        if BACKEND_TESTS_DIR.exists()
        else set()
    )

    release_tests = {
        "scripts/build_identity.py": ["test_build_identity.py", "test_release_packaging.py"],
        "backend-go/main.go": ["test_build_identity.py"],
        "scripts/package_release.py": ["test_release_packaging.py", "test_release_verify_scope.py"],
        "scripts/package_android.py": ["test_release_packaging.py"],
        "scripts/release_verify_scope.py": ["test_release_verify_scope.py"],
        "scripts/docker_delta.py": ["test_docker_delta.py"],
        "deploy/Dockerfile.go": ["test_docker_delta.py"],
        ".github/workflows/release.yml": [
            "test_docker_delta.py",
            "test_release_packaging.py",
            "test_release_verify_scope.py",
        ],
    }
    spec_files = list(WEB_TESTS_DIR.glob("*.spec.ts"))
    for path in set(files) | affected_web_modules(files):
        backend_tests.update(f"scripts/tests/{name}" for name in release_tests.get(path, []))
        if path in {
            "frontend/web/vite.config.ts",
            "scripts/build_identity.py",
            "backend-go/main.go",
        }:
            web_specs.add("about-version.spec.ts")
        if path == "frontend/web/vite.config.ts":
            web_specs.add("desktop-pwa.spec.ts")
        if path.startswith("frontend/web/tests/") and path.endswith(".spec.ts"):
            web_specs.add(Path(path).name)
        elif path.startswith("frontend/web/src/"):
            stem = Path(path).stem
            if "locales/" in path:
                web_specs.add("i18n.spec.ts")
            web_specs.update(f"{spec}.spec.ts" for spec in PAGE_SPECS.get(stem, "").split())
            web_specs.update(
                spec.name
                for spec in spec_files
                if stem == spec.name.removesuffix(".spec.ts") or spec.name.startswith(stem + "-")
            )
        elif path.startswith("scripts/tests/") and path.endswith(".py"):
            if (ROOT / path).exists() and Path(path).name.startswith("test_"):
                backend_tests.add(path)
        elif path.startswith("scripts/") and path.endswith(".py"):
            candidate = f"test_{Path(path).stem}.py"
            if candidate in all_backend_tests:
                backend_tests.add(f"scripts/tests/{candidate}")

    # Filter to existing specs
    valid_web_specs = sorted(s for s in web_specs if (WEB_TESTS_DIR / s).exists())
    return sorted(backend_tests), valid_web_specs


def run_cmd(cmd: list[str], env: dict[str, str] | None = None) -> int:
    merged_env = os.environ.copy()
    if env:
        merged_env.update(env)
    print(f"\n>>> Running: {' '.join(cmd)}", flush=True)
    proc = subprocess.run(cmd, cwd=ROOT, env=merged_env, check=False)  # nosec B603
    return proc.returncode


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--base", default=None, help="Git ref to diff against (default: working tree or HEAD~1)"
    )
    parser.add_argument(
        "--scan-only",
        action="store_true",
        help="Only scan and report stale test assertions and affected test files without running them",
    )
    parser.add_argument(
        "--fail-on-stale",
        action="store_true",
        help="Exit with non-zero code if any Playwright spec still references an extinct UI string",
    )
    parser.add_argument(
        "--run",
        action="store_true",
        help="Run the affected Go, tool pytest and Web Playwright test suites",
    )
    parser.add_argument(
        "--desktop-only",
        action="store_true",
        help="Run Playwright with --project=desktop for faster local iteration",
    )
    args = parser.parse_args()

    files = changed_files(args.base)
    removed_strings = extract_removed_ui_strings(args.base)
    stale_hits = scan_stale_assertions(removed_strings)
    backend_tests, web_specs = resolve_affected_tests(files, stale_hits)

    print("=== WildString Affected Test & Stale Assertion Report ===")
    print(f"Changed files analyzed: {len(files)}")

    if stale_hits:
        print(
            "\n[!] POTENTIAL STALE TEST ASSERTIONS (tests referencing UI strings removed in diff):"
        )
        for spec_name, occurrences in sorted(stale_hits.items()):
            for line_no, phrase in occurrences:
                print(
                    f"  - frontend/web/tests/{spec_name}:{line_no} -> still contains removed string {phrase!r}"
                )
    else:
        print("\n[OK] No Playwright specs reference removed UI strings from this diff.")

    print(f"\nAffected tool pytest files ({len(backend_tests)}):")
    for item in backend_tests:
        print(f"  - {item}")

    print(f"\nAffected Web Playwright specs ({len(web_specs)}):")
    for spec in web_specs:
        env_info = SPECIAL_WEB_ENVS.get(spec)
        suffix = f" (env: {env_info})" if env_info else ""
        print(f"  - frontend/web/tests/{spec}{suffix}")

    visual = visual_targets(files)
    if visual:
        print("Visual checks: make", *visual)

    if args.scan_only or not args.run:
        return 1 if (args.fail_on_stale and stale_hits) else 0

    if any(path.startswith("backend-go/") for path in files):
        rc = run_cmd(["make", "go-test"])
        if rc:
            return rc
    if backend_tests:
        rc = run_cmd(
            [
                "uv",
                "run",
                "--frozen",
                "--project",
                "scripts",
                "pytest",
                "-c",
                "scripts/pyproject.toml",
                *backend_tests,
            ]
        )
        if rc != 0:
            return rc

    if visual:
        rc = run_cmd(["make", *visual])
        if rc:
            return rc
    if web_specs and not visual:
        rc = run_cmd(["make", "build-web"])
        if rc != 0:
            return rc

    if web_specs:
        # Group specs by environment configuration so each group runs in one Playwright invocation
        groups: dict[tuple[tuple[str, str], ...], list[str]] = {}
        for spec in web_specs:
            env_map = SPECIAL_WEB_ENVS.get(spec, {})
            key = tuple(sorted(env_map.items()))
            groups.setdefault(key, []).append(spec)

        for env_tuple, group_specs in groups.items():
            env_dict = dict(env_tuple)
            cmd = ["npm", "--prefix", "frontend/web", "run", "test", "--", *group_specs]
            if args.desktop_only:
                cmd.append("--project=desktop")
            rc = run_cmd(cmd, env=env_dict)
            if rc != 0:
                return rc

    return 0


if __name__ == "__main__":
    sys.exit(main())
