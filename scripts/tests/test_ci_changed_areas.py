"""The CI skip logic must never hide tests: unknown paths and unreadable diffs run everything."""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import ci_changed_areas as areas  # noqa: E402


def decide(*files: str) -> tuple[bool, bool]:
    selected = areas.select_areas(list(files))
    return "backend" in selected, "web" in selected


@pytest.mark.parametrize(
    "files",
    [
        (),
        ("frontend/android/app/src/main/java/com/wildstring/app/ui/PodcastScreen.kt",),
        ("frontend/android/app/src/main/res/values/strings.xml", "CHANGELOG.md"),
        ("README.md", "README.en.md"),
        ("docs/releases/v0.8.16.md", "contracts/podcast-queue.md", "DESIGN.md"),
        (".github/workflows/android.yml",),
        (".github/pull_request_template.md",),
    ],
    ids=["empty", "android", "resources", "readme", "docs", "android-ci", "pr-template"],
)
def test_native_and_documentation_changes_skip_backend_and_web(files):
    assert decide(*files) == (False, False)


@pytest.mark.parametrize(
    "path",
    [
        # Web tests use the real backend.
        "backend-go/main.go",
        "backend-go/go.sum",
        "backend-go/album_history.go",
        "scripts/serve_web_tests.py",
        "Makefile",
        ".github/workflows/ci.yml",
        # Unknown paths must fail open to both suites.
        "newdir/thing.py",
        "setup.cfg",
        "tools/x.sh",
        ".github/workflows/release.yml",
    ],
)
def test_backend_shared_and_unclassified_changes_run_both_suites(path):
    assert decide(path) == (True, True)


def test_web_changes_run_web_but_not_the_backend_suite():
    assert decide("frontend/web/src/App.tsx") == (False, True)
    assert decide("frontend/web/package-lock.json") == (False, True)


def test_a_mixed_change_runs_what_any_file_needs():
    assert decide("docs/a.md", "backend-go/main.go") == (True, True)
    assert decide("frontend/android/a.kt", "frontend/web/src/App.tsx") == (False, True)


def android(*files: str) -> bool:
    return "android" in areas.select_areas(list(files))


@pytest.mark.parametrize(
    "files",
    [
        ("docs/releases/v0.8.16.md", "contracts/podcast-queue.md", "DESIGN.md", "AGENTS.md"),
        ("frontend/web/src/App.tsx", "frontend/web/tests/podcast-player.spec.ts"),
        ("scripts/check_i18n_keys.py", ".github/workflows/ci.yml", ".pre-commit-config.yaml"),
        (".github/pull_request_template.md",),
    ],
)
def test_changes_outside_android_inputs_skip_the_android_build(files):
    assert android(*files) is False


@pytest.mark.parametrize(
    "path",
    [
        "frontend/android/app/src/main/java/com/wildstring/app/ui/PlaybackVisual.kt",
        "frontend/android/gradle/libs.versions.toml",
        "tests/fixtures/audio/sample.mp3",
        "scripts/package_android.py",
        "scripts/retry_on_429.sh",
        "backend-go/main.go",
        "Makefile",
        ".github/workflows/android.yml",
        ".github/workflows/release.yml",
        "newdir/thing.py",
    ],
)
def test_android_inputs_and_unknown_paths_build_android(path):
    assert android(path) is True


def test_a_docs_and_android_change_builds_android():
    assert areas.select_areas(["docs/a.md", "frontend/android/a.kt"]) == {"android"}
    assert "android_full" not in areas.select_areas(["frontend/android/a.kt", "newdir/thing.py"])
    assert android() is False


def workflow_outputs(output):
    fields = dict(line.split("=", 1) for line in output.splitlines())
    matrix = json.loads(fields.pop("codeql"))
    selected = {name for name, enabled in fields.items() if enabled == "true"}
    return selected, {entry["language"]: entry["build-mode"] for entry in matrix}


def test_an_unreadable_diff_runs_everything(monkeypatch, capsys):
    def broken(*args, **kwargs):
        raise subprocess.CalledProcessError(128, "git")

    monkeypatch.setattr(areas.subprocess, "run", broken)
    assert areas.main(["ci_changed_areas.py", "base", "head"]) == 0
    fallback = workflow_outputs(capsys.readouterr().out)
    assert areas.main(["ci_changed_areas.py", "--all"]) == 0
    assert fallback == workflow_outputs(capsys.readouterr().out)
    assert fallback == (
        {"backend", "web", "visual", "android", "android_full", "container"},
        {
            "actions": "none",
            "javascript-typescript": "none",
            "python": "none",
            "go": "manual",
            "java-kotlin": "manual",
        },
    )


@pytest.mark.parametrize(
    ("path", "expected"),
    [
        ("frontend/web/package-lock.json", {"web", "visual", "container"}),
        ("frontend/web/package.json", {"web", "visual", "container"}),
        ("docs/releasing.md", set()),
        ("paseo.json", set()),
        (".github/dependabot.yml", set()),
        (".gitignore", set()),
        (".editorconfig", set()),
        ("backend-go/agent_test.go", {"backend", "container"}),
        ("backend-go/README.md", {"backend", "container"}),
        ("scripts/ui_tokens_baseline.json", {"backend", "visual"}),
        ("scripts/check_ui_tokens.py", {"backend", "visual"}),
        (".github/actions/setup-web-tests/action.yml", {"web", "visual"}),
        (".github/actions/ci-container/action.yml", {"backend", "container"}),
    ],
)
def test_selected_checks(path, expected):
    assert areas.select_areas([path]) == expected


@pytest.mark.parametrize(
    "path",
    [
        "frontend/android/app/proguard-rules.pro",
        "frontend/android/app/build.gradle.kts",
        "frontend/android/build.gradle.kts",
        "frontend/android/gradle/libs.versions.toml",
        "frontend/android/gradle.properties",
    ],
)
def test_android_build_inputs_require_release_checks(path):
    assert areas.select_areas(["frontend/android/app/src/main/Main.kt", path]) == {
        "android",
        "android_full",
    }


@pytest.mark.parametrize(
    ("files", "expected"),
    [
        (["docs/releasing.md", "paseo.json", ".github/dependabot.yml"], set()),
        (["backend-go/main.go", "backend-go/go.mod"], {"go"}),
        (
            ["frontend/android/app/src/main/Main.kt", "frontend/android/app/build.gradle.kts"],
            {"java-kotlin"},
        ),
        (["scripts/check_ui_tokens.py", "scripts/uv.lock"], {"python"}),
        (["frontend/web/src/App.tsx", "frontend/web/package-lock.json"], {"javascript-typescript"}),
        ([".github/workflows/ci.yml", ".github/actions/ci-container/action.yml"], {"actions"}),
        ([".github/codeql/config.yml"], set(areas.BUILD_MODES)),
        (
            ["scripts/serve_web_tests.py", "benchmarks/k6/suite.js"],
            {"python", "javascript-typescript"},
        ),
    ],
)
def test_codeql_scans_the_changed_languages(files, expected):
    assert areas.codeql_languages(files) == expected


@pytest.mark.skipif(
    shutil.which("git") is None, reason="the test image has no git; the host run covers this"
)
def test_the_script_reads_a_real_diff(tmp_path):
    def git(*args: str) -> str:
        return subprocess.run(  # noqa: S603
            ["git", "-C", str(tmp_path), *args],  # noqa: S607
            check=True,
            capture_output=True,
            text=True,
        ).stdout

    git("init", "-q", "-b", "main")
    git("config", "user.email", "ci@example.invalid")
    git("config", "user.name", "ci")
    (tmp_path / "frontend/android").mkdir(parents=True)
    (tmp_path / "frontend/android/a.kt").write_text("a\n")
    git("add", "-A")
    git("commit", "-q", "-m", "base")
    git("checkout", "-q", "-b", "topic")
    (tmp_path / "frontend/android/a.kt").write_text("b\n")
    git("commit", "-q", "-am", "android only")
    script = ROOT / "scripts/ci_changed_areas.py"
    out = subprocess.run(  # noqa: S603
        [sys.executable, str(script), "main", "topic"],
        cwd=tmp_path,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    assert workflow_outputs(out) == ({"android"}, {"java-kotlin": "manual"})
    (tmp_path / "backend-go").mkdir()
    (tmp_path / "backend-go/x.go").write_text("x\n")
    git("add", "-A")
    git("commit", "-q", "-m", "backend")
    out = subprocess.run(  # noqa: S603
        [sys.executable, str(script), "main", "topic"],
        cwd=tmp_path,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    assert workflow_outputs(out) == (
        {"backend", "web", "visual", "android", "container"},
        {"go": "manual", "java-kotlin": "manual"},
    )
