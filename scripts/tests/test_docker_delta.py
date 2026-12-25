"""Release download estimates use layer identity, independent of position and platform metadata."""

import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))

import docker_delta  # noqa: E402


def test_downloads_count_only_new_blobs_per_architecture(monkeypatch):
    def manifest(image, ref):
        if ref in ("old", "new"):
            return {
                "manifests": [
                    {"platform": {"os": "linux", "architecture": arch}, "digest": f"{ref}-{arch}"}
                    for arch in ("amd64", "arm64")
                ]
                + [{"platform": {"os": "unknown", "architecture": "unknown"}}]
            }
        version, arch = ref.split("-")
        base = {"digest": "base", "size": 170_000_000}
        app = {"digest": ref, "size": 1_500_000}
        deps = {"digest": arch, "size": 30_000_000}
        if version == "old":
            return {"layers": [base, deps, app]}
        if arch == "arm64":
            deps["digest"] = "amd64"  # Present only on the other platform.
        return {"layers": [deps, base, app, app]}

    monkeypatch.setattr(docker_delta, "manifest", manifest)
    result = docker_delta.report("repo", "old", "new")
    assert "| linux/amd64 | 201.50 MB | 200.00 MB | 1 | 1.50 MB |" in result
    assert "| linux/arm64 | 201.50 MB | 170.00 MB | 2 | 31.50 MB ⚠️ |" in result


def test_missing_platform_does_not_report_zero_download(monkeypatch):
    monkeypatch.setattr(docker_delta, "manifest", lambda *_: {"manifests": []})
    with pytest.raises(ValueError, match="linux/amd64"):
        docker_delta.release_layers("repo", "old")
