import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))

from build_identity import FIELDS, resolve_build  # noqa: E402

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
