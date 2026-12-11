"""Ensure test_affected fails explicitly on invalid Git base references."""

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def test_affected_exits_nonzero_on_invalid_git_base():
    result = subprocess.run(  # noqa: S603
        [
            sys.executable,
            str(ROOT / "scripts/test_affected.py"),
            "--base",
            "nonexistent-ref-for-test",
            "--scan-only",
        ],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    assert result.returncode != 0
    combined = result.stdout + result.stderr
    assert "failed" in combined
