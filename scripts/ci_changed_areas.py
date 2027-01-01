#!/usr/bin/env python3
"""Report which CI areas a change touches, for GitHub Actions job outputs.

Filtering out an entire workflow can leave a required check pending. Workflows that report
required checks start for every PR and decide which suites to run after inspecting the diff.
Unknown inputs run the backend, Web and Android checks until classified here.

Usage: ci_changed_areas.py BASE HEAD | --all
"""

from __future__ import annotations

import json
import subprocess  # nosec B404
import sys

from run_codeql_local import BUILD_MODES

# Changes that can never affect backend or Web behaviour.
ANDROID_DEPENDENCIES = (".gitmodules", "third_party/")
INERT = (
    *ANDROID_DEPENDENCIES,
    "paseo.json",
    ".github/dependabot.yml",
    ".gitignore",
    ".editorconfig",
    "cast-bridge/",
    "desktop/tauri/",
    ".github/workflows/desktop-tauri.yml",
    "deploy/Dockerfile.cast",
    "deploy/compose.cast.yaml",
    ".github/workflows/cast.yml",
    "frontend/android/",
    "docs/",
    "contracts/",
    "assets/",
    ".agents/",
    ".github/workflows/android.yml",
    ".github/workflows/codeql.yml",
    ".github/workflows/dependency-review.yml",
    ".github/workflows/dependency-submission.yml",
    ".github/pull_request_template.md",
    "CHANGELOG.md",
    "DESIGN.md",
    "AGENTS.md",
    "README.md",
    "README.en.md",
    "LICENSE",
)

# Backend tests, including the containerized suite, use the shared scripts.
BACKEND = (
    "backend-go/",
    "scripts/",
    "tests/",
    "deploy/",
    "Makefile",
    ".python-version",
    ".github/actions/ci-container/",
    ".github/workflows/ci.yml",
    ".pre-commit-config.yaml",
)

# The Web build, its Playwright suites, and the synthetic API they run against.
WEB = (
    "frontend/web/",
    "backend-go/",
    "scripts/",
    "tests/",
    "Makefile",
    ".nvmrc",
    ".github/actions/setup-web-tests/",
    ".github/workflows/ci.yml",
)

# What the Android job builds and tests: the Gradle project, the audio fixtures packed into
# instrumented tests, the packaging script, and what the emulator and release runs reuse.
ANDROID = (
    *ANDROID_DEPENDENCIES,
    "frontend/android/",
    "tests/fixtures/audio/",
    "backend-go/",
    "scripts/package_android.py",
    "scripts/retry_on_429.sh",
    "scripts/serve_web_tests.py",
    "scripts/ci_synthetic_api.sh",
    "scripts/install_audio_deps.sh",
    "scripts/smoke_android_release.py",
    "Makefile",
    ".github/workflows/android.yml",
    ".github/workflows/release.yml",
)

ANDROID_RELEASE_INPUTS = {
    "proguard-rules.pro",
    "CMakeLists.txt",
    "rust-toolchain.toml",
    "build.gradle.kts",
    "libs.versions.toml",
    "gradle.properties",
}
UI_TOKEN_FILES = {"scripts/ui_tokens_baseline.json", "scripts/check_ui_tokens.py"}
PR_AREAS = ("backend", "web", "visual", "android", "container")
AREAS = (*PR_AREAS, "android_full")


def changed_files(base: str, head: str) -> list[str]:
    result = subprocess.run(  # nosec B603 B607
        ["git", "diff", "--no-renames", "--name-only", "-z", f"{base}...{head}"],
        check=True,
        capture_output=True,
        text=True,
    )
    return [path for path in result.stdout.split("\0") if path]


def select_areas(files: list[str]) -> set[str]:
    selected = set()
    for name in files:
        if name in UI_TOKEN_FILES:
            selected.update(("backend", "visual"))
            continue
        if name.startswith("backend-go/") and name.endswith(("_test.go", ".md")):
            selected.update(("backend", "container"))
            continue
        # Android sources and workflows are inert for the other areas.
        if name.startswith(ANDROID):
            selected.add("android")
            if name.startswith(ANDROID_DEPENDENCIES) or (
                name.startswith("frontend/android/")
                and (
                    name.rsplit("/", 1)[-1] in ANDROID_RELEASE_INPUTS
                    or name.endswith((".cpp", ".h", ".patch"))
                )
            ):
                selected.add("android_full")
        if name.startswith(INERT):
            continue
        if not name.startswith(BACKEND + WEB):
            selected.update(PR_AREAS)
            continue
        if name.startswith(BACKEND):
            selected.update(("backend", "container"))
        if name.startswith(WEB):
            selected.update(("web", "visual"))
        if name.startswith("frontend/web/"):
            selected.add("container")
    return selected


def main(argv: list[str]) -> int:
    selected = set(AREAS)
    if len(argv) == 3:
        try:
            files = changed_files(argv[1], argv[2])
        except subprocess.CalledProcessError as error:
            print(f"git diff failed ({error.returncode}); running everything", file=sys.stderr)
        else:
            selected = select_areas(files)
            print(f"{len(files)} changed files", file=sys.stderr)
    elif argv[1:] != ["--all"]:
        print(__doc__, file=sys.stderr)
        return 2
    for area in AREAS:
        print(f"{area}={str(area in selected).lower()}")
    matrix = [{"language": name, "build-mode": mode} for name, mode in BUILD_MODES.items()]
    print("codeql=" + json.dumps(matrix, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
