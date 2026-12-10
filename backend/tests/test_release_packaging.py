"""Release version and packaged artifact checks."""

import json
import plistlib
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
    for path in package_release.APPLE_CONFIGS.values():
        config = tmp_path / path
        config.parent.mkdir(parents=True)
        config.write_text('MARKETING_VERSION: "1.0.0"\nCURRENT_PROJECT_VERSION: "80"\n')

    def old_static(*args):
        if args[0] == "cat-file":
            raise subprocess.CalledProcessError(1, "git")
        return 'CURRENT_PROJECT_VERSION: "79"' if args[-1].endswith(".yml") else "versionCode = 70"

    monkeypatch.setattr(package_release, "run_git", old_static)
    package_release.check_native_builds("versionCode = 71", "1.0.0", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "")
    package_release.check_native_builds("versionCode = 71", "1.0.0", "v0.9.0")
    with pytest.raises(ValueError, match="versionCode must increase"):
        package_release.check_native_builds("versionCode = 70", "1.0.0", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "70")
    with pytest.raises(ValueError, match="WILDSTRING_BUILD_NUMBER must increase"):
        package_release.check_native_builds("versionCode = 71", "1.0.0", "v0.9.0")


def test_release_compares_dynamic_previous_tag_commit_count(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "151")
    for path in package_release.APPLE_CONFIGS.values():
        config = tmp_path / path
        config.parent.mkdir(parents=True)
        config.write_text(
            'MARKETING_VERSION: "1.0.0"\nCURRENT_PROJECT_VERSION: "$(BUILD_NUMBER)"\n'
        )

    def previous(*args):
        if args[0] == "rev-parse":
            return "false"
        return "150" if args[0] == "rev-list" else "versionCode = provider"

    monkeypatch.setattr(package_release, "run_git", previous)
    package_release.check_native_builds("versionCode = provider", "1.0.0", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")
    with pytest.raises(ValueError, match="must increase"):
        package_release.check_native_builds("versionCode = provider", "1.0.0", "v0.9.0")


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


def test_release_checks_actual_apk_and_app(monkeypatch, tmp_path):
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
    for path in package_release.APPLE_CONFIGS.values():
        config = tmp_path / path
        config.parent.mkdir(parents=True)
        config.write_text(
            'MARKETING_VERSION: "1.0.0"\nCURRENT_PROJECT_VERSION: "${WILDSTRING_BUILD_NUMBER}"\n'
        )
    app = tmp_path / "WildString.app/Contents"
    app.mkdir(parents=True)
    (app / "Info.plist").write_bytes(
        plistlib.dumps(
            {
                "CFBundleShortVersionString": "1.0.0",
                "CFBundleVersion": "150",
                "WILDSTRING_RELEASE_VERSION": "1.0.0-rc.1",
            }
        )
    )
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
            "--macos-app",
            str(app.parent),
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
    (app / "Info.plist").write_bytes(
        plistlib.dumps(
            {
                "CFBundleShortVersionString": "1.0.0",
                "CFBundleVersion": "149",
                "WILDSTRING_RELEASE_VERSION": "1.0.0-rc.1",
            }
        )
    )
    with pytest.raises(SystemExit):
        package_release.main()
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
    for path in package_release.APPLE_CONFIGS.values():
        config = tmp_path / path
        config.parent.mkdir(parents=True)
        config.write_text('MARKETING_VERSION: "1.0.0"\nCURRENT_PROJECT_VERSION: "80"\n')

    def previous(*args):
        if args[0] == "rev-parse":
            return "false"
        if args[0] == "rev-list":
            return "150"
        if args[0] == "show":
            return (
                'CURRENT_PROJECT_VERSION: "79"' if args[-1].endswith(".yml") else "versionCode = 70"
            )
        return ""

    monkeypatch.setattr(package_release, "run_git", previous)
    with pytest.raises(ValueError, match="WILDSTRING_BUILD_NUMBER must increase"):
        package_release.check_native_builds("versionCode = 71", "1.0.0", "v0.9.0")
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "151")
    package_release.check_native_builds("versionCode = 71", "1.0.0", "v0.9.0")


def test_dynamic_build_number_falls_back_to_complete_git_history(monkeypatch):
    def git(*args):
        return "false" if args[0] == "rev-parse" else "151"

    monkeypatch.setattr(package_release, "run_git", git)
    assert package_release.native_build_number("versionCode = provider", "versionCode", None) == 151
    monkeypatch.setattr(package_release, "run_git", lambda *args: "true")
    with pytest.raises(ValueError, match="complete Git history"):
        package_release.native_build_number("versionCode = provider", "versionCode", None)


@pytest.mark.skipif(
    not (ROOT / "scripts/package_macos_dmg.sh").is_file(),
    reason="the container test image omits shell CI scripts; the host run covers this",
)
@pytest.mark.parametrize(
    ("arguments", "extra_env", "expected"),
    [
        (["v1.2.3-rc.1"], {}, "wildstring-macos-1.2.3-rc.1.dmg"),
        ([], {"RELEASE_TAG": "v1.2.3"}, "wildstring-macos-1.2.3.dmg"),
        ([], {"GITHUB_REF_TYPE": "tag", "GITHUB_REF_NAME": "v1.2.3"}, "wildstring-macos-1.2.3.dmg"),
        (["bad"], {"MACOS_DMG_PATH": "custom.dmg"}, "custom.dmg"),
    ],
)
def test_dmg_version_sources_and_explicit_path(tmp_path, arguments, extra_env, expected):
    import os
    import shutil

    script = tmp_path / "scripts/package_macos_dmg.sh"
    script.parent.mkdir()
    shutil.copyfile(ROOT / "scripts/package_macos_dmg.sh", script)
    fake_bin = tmp_path / "bin"
    fake_bin.mkdir()
    hdiutil = fake_bin / "hdiutil"
    hdiutil.write_text('#!/bin/bash\nprintf "%s" "${@: -1}" > "$DMG_OUTPUT_RECORD"\n')
    hdiutil.chmod(0o755)
    derived = tmp_path / "derived/Build/Products/WildString.app"
    derived.mkdir(parents=True)
    record = tmp_path / "output"
    env = os.environ.copy()
    for name in (
        "MACOS_DMG_PATH",
        "RELEASE_TAG",
        "WILDSTRING_RELEASE_VERSION",
        "GITHUB_REF_TYPE",
        "GITHUB_REF_NAME",
        "APPLE_CERTIFICATE_P12_BASE64",
        "APPLE_CERTIFICATE_PASSWORD",
        "APPLE_SIGNING_IDENTITY",
        "APPLE_NOTARY_APPLE_ID",
        "APPLE_NOTARY_PASSWORD",
        "APPLE_TEAM_ID",
    ):
        env.pop(name, None)
    env.update(extra_env)
    env.update(
        {
            "MACOS_DERIVED_DATA": str(tmp_path / "derived"),
            "DMG_OUTPUT_RECORD": str(record),
            "PATH": f"{fake_bin}:{env['PATH']}",
        }
    )
    subprocess.run(
        ["bash", str(script), *arguments],
        cwd=tmp_path,
        env=env,
        check=True,
        capture_output=True,
    )
    assert Path(record.read_text()).name == expected


def test_historical_commit_count_rejects_shallow_checkout_even_with_injected_build(
    monkeypatch, tmp_path
):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "151")
    for path in package_release.APPLE_CONFIGS.values():
        config = tmp_path / path
        config.parent.mkdir(parents=True)
        config.write_text('MARKETING_VERSION: "1.0.0"\nCURRENT_PROJECT_VERSION: "80"\n')
    monkeypatch.setattr(
        package_release, "run_git", lambda *args: "true" if args[0] == "rev-parse" else ""
    )
    with pytest.raises(ValueError, match="complete Git history"):
        package_release.check_native_builds("versionCode = 71", "1.0.0", "v0.9.0")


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
