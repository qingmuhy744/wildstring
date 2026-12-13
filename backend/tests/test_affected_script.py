"""Ensure test_affected fails explicitly on invalid Git base references."""

import importlib.util
import shutil
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[2]


@pytest.mark.skipif(
    shutil.which("git") is None,
    reason="the test image has no git; the host run covers this",
)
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


def test_git_output_raises_system_exit_on_nonzero(monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / "scripts"))
    spec = importlib.util.spec_from_file_location(
        "test_affected_script_module", ROOT / "scripts/test_affected.py"
    )
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)

    monkeypatch.setattr(
        module.subprocess,
        "run",
        lambda *args, **kwargs: SimpleNamespace(
            returncode=128,
            stdout="",
            stderr="fatal: ambiguous argument 'bad-ref'",
        ),
    )

    with pytest.raises(SystemExit) as error:
        module.git_output(["diff", "--name-only", "bad-ref"])
    message = str(error.value)
    assert "failed" in message and "ambiguous argument" in message
