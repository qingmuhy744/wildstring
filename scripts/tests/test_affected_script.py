"""Exercise Git failure reporting and Web regression selection."""

import shutil
import subprocess
import sys
from pathlib import Path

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
    assert "failed" in combined and "nonexistent-ref-for-test" in combined


@pytest.mark.parametrize(
    ("path", "spec"),
    [
        ("src/qr-login.ts", "login-devices"),
        ("src/oauth-authorize.tsx", "mcp-oauth"),
        ("src/pdf-reader.tsx", "bookshelf"),
        ("src/podcast-remote.ts", "podcast-player"),
        ("src/podcast-catalog-settings.tsx", "music-libraries"),
        ("src/desktop-install.tsx", "desktop-pwa"),
        ("vite.config.ts", "desktop-pwa"),
    ],
)
def test_single_web_file_selects_feature_spec(path, spec, monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / "scripts"))
    from test_affected import resolve_affected_tests

    _, specs = resolve_affected_tests([f"frontend/web/{path}"], {})
    assert f"{spec}.spec.ts" in specs


def test_web_modules_and_mappings_have_existing_specs(monkeypatch):
    monkeypatch.syspath_prepend(str(ROOT / "scripts"))
    from test_affected import WEB_COMPONENT_TO_SPECS, WEB_TESTS_DIR, resolve_affected_tests

    specs = {p.name for p in WEB_TESTS_DIR.glob("*.spec.ts")}
    assert {spec for values in WEB_COMPONENT_TO_SPECS.values() for spec in values} <= specs
    modules = (ROOT / "frontend/web/src").glob("*.ts*")
    missing = [
        path.name
        for path in modules
        if path.suffix in {".ts", ".tsx"}
        and not path.name.endswith(".d.ts")
        and not resolve_affected_tests([path.relative_to(ROOT).as_posix()], {})[1]
    ]
    assert not missing, f"Web modules without an affected spec: {missing}"
