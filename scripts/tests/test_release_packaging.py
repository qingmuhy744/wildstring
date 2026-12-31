"""Release version and packaged artifact checks."""

import hashlib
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


def write_release_versions(root, version):
    files = {
        "backend-go/main.go": f'const defaultAppVersion = "{version}"\n',
        "deploy/compose.go.yaml": (
            f"    image: ${{WILDSTRING_GO_IMAGE:-ghcr.io/qingmuhy744/wildstring-go:v{version}}}\n"
        ),
        "frontend/web/package.json": json.dumps({"version": version}),
        package_release.ANDROID_CONFIG: f'versionName = "{version}"\nversionCode = buildNumber\n',
        "desktop/tauri/src-tauri/Cargo.toml": f'[package]\nversion = "{version}"\n',
        "desktop/tauri/crates/desktop-core/Cargo.toml": f'[package]\nversion = "{version}"\n',
        "desktop/tauri/src-tauri/tauri.conf.json": "{}",
    }
    for name, content in files.items():
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)


def test_web_archive_targets_go_image_and_matches_checksum(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")
    write_release_versions(tmp_path, "0.10.0")
    (tmp_path / "LICENSE").write_text("license")
    dist = tmp_path / "frontend/web/dist"
    dist.mkdir()
    (dist / "index.html").write_text("<html/>")
    monkeypatch.setattr(sys, "argv", ["package_release.py", "--tag", "v0.10.0"])
    package_release.main()
    archive = tmp_path / "artifacts/wildstring-web-v0.10.0.zip"
    with ZipFile(archive) as output:
        assert output.read("web/index.html") == b"<html/>"
        assert b"ghcr.io/qingmuhy744/wildstring-go:v0.10.0" in output.read("README.txt")
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    assert (archive.parent / "SHA256SUMS").read_text() == f"{digest}  {archive.name}\n"


@pytest.mark.parametrize(
    ("file", "old", "new", "error"),
    [
        ("backend-go/main.go", "0.10.0", "0.9.2", "Go server"),
        ("deploy/compose.go.yaml", "wildstring-go:", "wildstring:", "Compose"),
        ("deploy/compose.go.yaml", "v0.10.0", "latest", "Compose"),
        ("desktop/tauri/src-tauri/Cargo.toml", "0.10.0", "0.9.2", "src-tauri/Cargo.toml"),
        (
            "desktop/tauri/crates/desktop-core/Cargo.toml",
            "0.10.0",
            "0.9.2",
            "desktop-core/Cargo.toml",
        ),
        ("desktop/tauri/src-tauri/tauri.conf.json", "{}", '{"version":"0.9.2"}', "tauri.conf.json"),
    ],
)
def test_release_rejects_mismatched_versions(monkeypatch, tmp_path, capsys, file, old, new, error):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")
    write_release_versions(tmp_path, "0.10.0")
    path = tmp_path / file
    path.write_text(path.read_text().replace(old, new))
    monkeypatch.setattr(sys, "argv", ["package_release.py", "--tag", "v0.10.0", "--check-only"])
    with pytest.raises(SystemExit):
        package_release.main()
    assert error in capsys.readouterr().err


def test_release_accepts_matching_tauri_version_override(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")
    write_release_versions(tmp_path, "1.0.0-rc.1")
    (tmp_path / "desktop/tauri/src-tauri/tauri.conf.json").write_text('{"version":"1.0.0-rc.1"}')
    monkeypatch.setattr(sys, "argv", ["package_release.py", "--tag", "v1.0.0-rc.1", "--check-only"])
    package_release.main()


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
    write_release_versions(tmp_path, "1.0.0-rc.1")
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


def test_android_package_supports_universal_and_abi_splits(monkeypatch, tmp_path):
    monkeypatch.setattr(package_android, "__file__", str(tmp_path / "scripts/package_android.py"))
    monkeypatch.setattr(sys, "argv", ["package_android.py", "--variant", "release"])
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "88")
    output = tmp_path / "frontend/android/app/build/outputs/apk/release"
    output.mkdir(parents=True)
    mapping = tmp_path / "frontend/android/app/build/outputs/mapping/release/mapping.txt"
    mapping.parent.mkdir(parents=True)
    mapping.write_text("mapping")

    abis = ("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    elements = [
        {
            "versionName": "0.9.2",
            "versionCode": 88,
            "outputFile": "app-universal-release.apk",
            "filters": [],
        }
    ]
    with ZipFile(output / "app-universal-release.apk", "w") as archive:
        archive.writestr("AndroidManifest.xml", "manifest")
        archive.writestr("classes.dex", "code")
        for abi in abis:
            archive.writestr(f"lib/{abi}/libink.so", abi)

    for abi in abis:
        fname = f"app-{abi}-release.apk"
        elements.append(
            {
                "versionName": "0.9.2",
                "versionCode": 88,
                "outputFile": fname,
                "filters": [{"filterType": "ABI", "value": abi}],
            }
        )
        with ZipFile(output / fname, "w") as archive:
            archive.writestr("AndroidManifest.xml", "manifest")
            archive.writestr("classes.dex", "code")
            archive.writestr(f"lib/{abi}/libink.so", abi)

    (output / "output-metadata.json").write_text(
        json.dumps(
            {
                "applicationId": "com.wildstring.app",
                "variantName": "release",
                "elements": elements,
            }
        )
    )
    package_android.main()
    dest = tmp_path / "artifacts/android-release"
    expected_apks = [
        "wildstring-0.9.2-release.apk",
        *(f"wildstring-0.9.2-{abi}-release.apk" for abi in sorted(abis)),
    ]
    for name in expected_apks:
        assert (dest / name).is_file()
    sums = (dest / "SHA256SUMS").read_text()
    assert [line.split()[-1] for line in sums.splitlines()] == [
        *expected_apks,
        "wildstring-0.9.2-mapping.txt",
    ]

    # Cross-ABI native library leakage must be rejected.
    with ZipFile(output / "app-arm64-v8a-release.apk", "a") as archive:
        archive.writestr("lib/x86_64/libink.so", "wrong")
    with pytest.raises(ValueError, match="unexpected native libs"):
        package_android.main()

    # Missing universal APK must be rejected.
    (output / "output-metadata.json").write_text(
        json.dumps(
            {
                "applicationId": "com.wildstring.app",
                "variantName": "release",
                "elements": elements[1:],
            }
        )
    )
    with ZipFile(output / "app-arm64-v8a-release.apk", "w") as archive:
        archive.writestr("AndroidManifest.xml", "manifest")
        archive.writestr("classes.dex", "code")
        archive.writestr("lib/arm64-v8a/libink.so", "ok")
    with pytest.raises(ValueError, match="Universal APK output is required"):
        package_android.main()


def test_release_checks_multiple_apks(monkeypatch, tmp_path):
    monkeypatch.setattr(package_release, "ROOT", tmp_path)
    tools = tmp_path / "sdk/build-tools/36.1.0"
    tools.mkdir(parents=True)
    (tools / "aapt2").touch()
    monkeypatch.setenv("ANDROID_HOME", str(tmp_path / "sdk"))
    monkeypatch.setenv("WILDSTRING_BUILD_NUMBER", "150")
    write_release_versions(tmp_path, "0.10.0")
    monkeypatch.setattr(
        sys,
        "argv",
        ["package_release.py", "--tag", "v0.10.0", "--check-only", "--apk", "u.apk", "arm64.apk"],
    )
    seen: list[str] = []

    def badging(command, **kwargs):
        seen.append(command[-1])
        return "package: name='com.wildstring.app' versionCode='150' versionName='0.10.0'\n"

    monkeypatch.setattr(package_release.subprocess, "check_output", badging)
    package_release.main()
    assert seen == ["u.apk", "arm64.apk"]
