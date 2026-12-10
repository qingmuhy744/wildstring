import json
import os
import shutil
import subprocess
import sys
import tomllib
from pathlib import Path

import pytest

import wildstring
from wildstring.build_info import FIELDS, resolve_build

ROOT = Path(__file__).resolve().parents[2]
SHA = "ab" * 20
BUILD = {
    "build_number": 75,
    "commit_sha": SHA,
    "commit_time": "2026-05-03T10:00:00Z",
    "dirty": False,
}


@pytest.fixture(autouse=True)
def clean_env(monkeypatch):
    for field in FIELDS:
        monkeypatch.delenv(f"WILDSTRING_{field.upper()}", raising=False)
    wildstring.get_build_info.cache_clear()
    yield
    wildstring.get_build_info.cache_clear()


@pytest.mark.skipif(
    not (ROOT / "frontend/web/package.json").is_file(),
    reason="the container test image omits frontend/web; the host run covers this",
)
def test_cli_strict_outputs(tmp_path, monkeypatch):
    path = tmp_path / "build-info.json"
    path.write_text(json.dumps(BUILD))
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "81")
    args = [
        sys.executable,
        str(ROOT / "scripts/build_identity.py"),
        "--strict",
        "--info-file",
        str(path),
    ]
    result = json.loads(subprocess.check_output(args))
    assert result == {
        **BUILD,
        "version": json.loads((ROOT / "frontend/web/package.json").read_text())["version"],
        "build_number": 81,
    }
    github_output = subprocess.check_output([*args, "--github-output"], text=True)
    assert "dirty=false" in github_output
    monkeypatch.setenv("WILDSTRING_DIRTY", "typo")
    invalid = subprocess.run(args, capture_output=True, text=True)
    assert invalid.returncode != 0 and "dirty" in invalid.stderr


@pytest.mark.skipif(
    shutil.which("git") is None, reason="the test image has no git; the host run covers this"
)
def test_git_and_shallow_checkout(tmp_path):
    repo = tmp_path / "repo"
    repo.mkdir()

    def git(*args):
        return subprocess.check_output(["git", *args], cwd=repo, text=True).strip()

    git("init")
    subprocess.run(
        [
            "git",
            "-c",
            "user.name=Tests",
            "-c",
            "user.email=tests@example.com",
            "commit",
            "--allow-empty",
            "-m",
            "fixture",
        ],
        cwd=repo,
        env={**os.environ, "GIT_COMMITTER_DATE": "2026-05-03T18:00:00+08:00"},
        check=True,
    )
    path = tmp_path / "absent.json"
    head_sha = git("rev-parse", "HEAD")
    resolved = resolve_build(repo, path, strict=True)
    assert resolved == {
        **BUILD,
        "build_number": 1,
        "commit_sha": head_sha,
    }
    (repo / "changed").touch()
    dirty_resolved = resolve_build(repo, path)
    assert dirty_resolved["dirty"]
    clone = tmp_path / "shallow"
    git("clone", "--depth=1", repo.as_uri(), str(clone))
    unknown = dict.fromkeys(FIELDS) | {"dirty": False}
    for root in (clone, tmp_path):
        resolved = resolve_build(root, path)
        assert resolved == unknown
        with pytest.raises(ValueError, match="complete Git history"):
            resolve_build(root, path, strict=True)


def test_installed_package_info_precedes_environment(tmp_path, monkeypatch):
    package = tmp_path / "site-packages" / "wildstring"
    package.mkdir(parents=True)
    monkeypatch.setattr(wildstring, "PACKAGE", package)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "99")
    monkeypatch.setenv("WILDSTRING_DIRTY", "1")
    (package / "_build_info.json").write_text(
        json.dumps({k: v for k, v in BUILD.items() if k != "dirty"})
    )
    assert wildstring.get_build_info() == {**BUILD, "dirty": True}
    (package / "_build_info.json").write_text("bad json")
    wildstring.get_build_info.cache_clear()
    assert wildstring.get_build_info() == {
        "build_number": 99,
        "commit_sha": None,
        "commit_time": None,
        "dirty": True,
    }


def test_source_and_last_resort_versions(monkeypatch, tmp_path):
    def missing(_):
        raise wildstring.PackageNotFoundError

    monkeypatch.setattr(wildstring, "version", missing)
    current = tomllib.loads((ROOT / "backend/pyproject.toml").read_text())["project"]["version"]
    assert wildstring.get_app_version() == current
    monkeypatch.setattr(wildstring, "PACKAGE", tmp_path / "site-packages/wildstring")
    assert wildstring.get_app_version() == "0.0.0.dev0"


@pytest.mark.skipif(
    not (ROOT / "frontend/web/package.json").is_file(),
    reason="the container test image omits frontend/web; the host run covers this",
)
def test_apple_command_receives_resolved_xcodegen_settings(tmp_path, monkeypatch):
    path = tmp_path / "build-info.json"
    path.write_text(json.dumps(BUILD))
    monkeypatch.setenv("WILDSTRING_COMMIT_TIME", "2026-05-03T18:00:00+08:00")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "180")
    monkeypatch.setenv("WILDSTRING_RELEASE_VERSION", "1.0.0-rc.1")
    keys = [
        "WILDSTRING_RELEASE_VERSION",
        "WILDSTRING_BUILD_NUMBER",
        "WILDSTRING_GIT_SHA",
        "WILDSTRING_COMMIT_TIME",
        "WILDSTRING_DIRTY",
    ]
    output = subprocess.check_output(
        [
            sys.executable,
            str(ROOT / "scripts/build_identity.py"),
            "--info-file",
            str(path),
            "--apple-command",
            sys.executable,
            "-c",
            "import os, sys, json; print(json.dumps([os.environ[key] for key in sys.argv[1:]]))",
            *keys,
        ]
    )
    assert json.loads(output) == ["1.0.0-rc.1", "180", SHA, BUILD["commit_time"], "false"]
