"""Release version and packaged artifact checks."""

import json
import subprocess
import sys
from pathlib import Path
from zipfile import ZipFile

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
import package_android  # noqa: E402
import package_release  # noqa: E402


def test_release_compares_static_and_identity_baselines(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")

    def old_static(*args):
        if args[0] == "cat-file":
            raise subprocess.CalledProcessError(1, "git")
        return "versionCode = 70"

    monkeypatch.setattr(package_release, "run_git", old_static)
    package_release.check_native_builds("versionCode = 71", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "")
    package_release.check_native_builds("versionCode = 71", "v0.9.0")
    with pytest.raises(ValueError, match="versionCode must increase"):
        package_release.check_native_builds("versionCode = 70", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "70")
    with pytest.raises(ValueError, match="WILDSTRING_BUILD_NUMBER must increase"):
        package_release.check_native_builds("versionCode = 71", "v0.9.0")


def test_release_compares_dynamic_previous_tag_commit_count(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "151")

    def previous(*args):
        if args[0] == "rev-parse":
            return "false"
        return "150" if args[0] == "rev-list" else "versionCode = provider"

    monkeypatch.setattr(package_release, "run_git", previous)
    package_release.check_native_builds("versionCode = provider", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")
    with pytest.raises(ValueError, match="must increase"):
        package_release.check_native_builds("versionCode = provider", "v0.9.0")


def test_android_package_checks_build_number_and_mapping(monkeypatch, tmp_path):
    monkeypatch.setattr(package_android, "__file__", str(tmp_path / "scripts/package_android.py"))
    monkeypatch.setattr(sys, "argv", ["package_android.py", "--variant", "release"])
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "71")
    output = tmp_path / "frontend/android/app/build/outputs/apk/release"
    output.mkdir(parents=True)
    metadata = {
        "applicationId": "com.wildstring.app",
        "variantName": "release",
        "elements": [{"versionName": "1.0.0", "versionCode": 70, "outputFile": "app.apk"}],
    }
    (output / "output-metadata.json").write_text(json.dumps(metadata))
    with pytest.raises(ValueError, match="versionCode"):
        package_android.main()
    metadata["elements"][0]["versionCode"] = 71
    (output / "output-metadata.json").write_text(json.dumps(metadata))
    with ZipFile(output / "app.apk", "w") as archive:
        archive.writestr("AndroidManifest.xml", "manifest")
        archive.writestr("classes.dex", "code")
    with pytest.raises(ValueError, match="mapping.txt missing"):
        package_android.main()
    mapping = tmp_path / "frontend/android/app/build/outputs/mapping/release/mapping.txt"
    mapping.parent.mkdir(parents=True)
    mapping.write_text("mapping")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "")
    package_android.main()
    assert (
        tmp_path / "artifacts/android-release/wildstring-1.0.0-mapping.txt"
    ).read_text() == "mapping"
    assert (tmp_path / "artifacts/android-release/wildstring-1.0.0-release.apk").exists()


def test_release_checks_actual_apk(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    tools = tmp_path / "sdk/build-tools/36.1.0"
    tools.mkdir(parents=True)
    (tools / "aapt2").touch()
    monkeypatch.setenv("ANDROID_HOME", str(tmp_path / "sdk"))
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "149")
    (tmp_path / "backend").mkdir()
    (tmp_path / "backend/pyproject.toml").write_text('[project]\nversion = "1.0.0rc1"\n')
    (tmp_path / "frontend/web").mkdir(parents=True)
    (tmp_path / "frontend/web/package.json").write_text('{"version": "1.0.0-rc.1"}')
    android = tmp_path / package_release.ANDROID_CONFIG
    android.parent.mkdir(parents=True)
    android.write_text('versionName = "1.0.0-rc.1"\nversionCode = buildNumber\n')
    monkeypatch.setattr(
        sys,
        "argv",
        [
            "package_release.py",
            "--tag",
            "v1.0.0-rc.1",
            "--check-only",
            "--apk",
            "signed.apk",
            "--build-number",
            "150",
        ],
    )

    def badging(command, **kwargs):
        assert command == [str(tools / "aapt2"), "dump", "badging", "signed.apk"]
        return "package: name='com.wildstring.app' versionCode='150' versionName='1.0.0-rc.1'\n"

    monkeypatch.setattr(package_release.subprocess, "check_output", badging)
    package_release.main()
    assert package_release.os.environ["WILDSTRING_BUILD_NUMBER"] == "150"
    monkeypatch.setattr(
        package_release.subprocess,
        "check_output",
        lambda *a, **kw: (
            "package: name='com.wildstring.app' versionCode='149' versionName='1.0.0-rc.1'\n"
        ),
    )
    with pytest.raises(SystemExit):
        package_release.main()


def test_identity_commit_count_increases_when_previous_release_had_static_builds(
    monkeypatch, tmp_path
):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")

    def previous(*args):
        if args[0] == "rev-parse":
            return "false"
        if args[0] == "rev-list":
            return "150"
        if args[0] == "show":
            return "versionCode = 70"
        return ""

    monkeypatch.setattr(package_release, "run_git", previous)
    with pytest.raises(ValueError, match="WILDSTRING_BUILD_NUMBER must increase"):
        package_release.check_native_builds("versionCode = 71", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "151")
    package_release.check_native_builds("versionCode = 71", "v0.9.0")


def test_dynamic_build_number_falls_back_to_complete_git_history(monkeypatch):
    def git(*args):
        return "false" if args[0] == "rev-parse" else "151"

    monkeypatch.setattr(package_release, "run_git", git)
    assert package_release.native_build_number("versionCode = provider", "versionCode", None) == 151
    monkeypatch.setattr(package_release, "run_git", lambda *args: "true")
    with pytest.raises(ValueError, match="complete Git history"):
        package_release.native_build_number("versionCode = provider", "versionCode", None)


def test_historical_commit_count_rejects_shallow_checkout_even_with_injected_build(
    monkeypatch, tmp_path
):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "151")
    monkeypatch.setattr(
        package_release, "run_git", lambda *args: "true" if args[0] == "rev-parse" else ""
    )
    with pytest.raises(ValueError, match="complete Git history"):
        package_release.check_native_builds("versionCode = 71", "v0.9.0")


def test_android_package_rejects_invalid_build_number_without_injection(monkeypatch, tmp_path):
    monkeypatch.setattr(package_android, "__file__", str(tmp_path / "scripts/package_android.py"))
    monkeypatch.setattr(sys, "argv", ["package_android.py"])
    monkeypatch.delenv("WILDSTRING_BUILD_NUMBER", raising=False)
    output = tmp_path / "frontend/android/app/build/outputs/apk/debug"
    output.mkdir(parents=True)
    metadata = {
        "applicationId": "com.wildstring.app.dev",
        "variantName": "debug",
        "elements": [{"versionName": "1.0.0", "versionCode": 0, "outputFile": "app.apk"}],
    }
    (output / "output-metadata.json").write_text(json.dumps(metadata))
    with pytest.raises(ValueError, match="positive integer"):
        package_android.main()
