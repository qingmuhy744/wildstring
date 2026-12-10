"""Package actual Web build outputs for a matching versioned release."""

import argparse
import hashlib
import json
import os
import plistlib
import re
import subprocess
import tomllib
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

from release_verify_scope import run_git

ROOT = Path(__file__).resolve().parents[1]
ANDROID_CONFIG = "frontend/android/app/build.gradle.kts"
APPLE_CONFIGS = {"macOS": "frontend/macos/project.yml", "iOS": "frontend/ios/project.yml"}


def literal_build_number(config: str, setting: str) -> int | None:
    number = re.search(rf'^\s*{setting}[ =:]+"?(-?\d+)"?\s*$', config, re.MULTILINE)
    if number is None:
        return None
    if int(number[1]) < 1:
        raise ValueError(f"{setting} must be a positive integer")
    return int(number[1])


def git_build_number(ref: str) -> int:
    if run_git("rev-parse", "--is-shallow-repository").strip() != "false":
        raise ValueError("Build comparison requires a complete Git history")
    return int(run_git("rev-list", "--count", ref))


def native_build_number(config: str, setting: str, identity_number: str | None) -> int:
    literal = literal_build_number(config, setting)
    if literal is not None:
        return literal
    return int(identity_number) if identity_number is not None else git_build_number("HEAD")


def check_native_builds(android_config: str, apple_version: str, previous_tag: str | None) -> None:
    identity_number = os.environ.get("WILDSTRING_BUILD_NUMBER") or None
    if identity_number is not None and (
        not identity_number.isdecimal() or int(identity_number) < 1
    ):
        raise ValueError("WILDSTRING_BUILD_NUMBER must be a positive integer")

    build_configs = [
        (
            ANDROID_CONFIG,
            "versionCode",
            native_build_number(android_config, "versionCode", identity_number),
        )
    ]
    for platform, path in APPLE_CONFIGS.items():
        config = (ROOT / path).read_text()
        marketing = re.search(r'^\s*MARKETING_VERSION:\s*"?([\d.]+)"?\s*$', config, re.MULTILINE)
        if marketing is None or marketing[1] != apple_version:
            raise ValueError(f"{platform} MARKETING_VERSION must match {apple_version}")
        build_configs.append(
            (
                path,
                "CURRENT_PROJECT_VERSION",
                native_build_number(config, "CURRENT_PROJECT_VERSION", identity_number),
            )
        )
    if not previous_tag:
        return
    try:
        run_git("cat-file", "-e", f"refs/tags/{previous_tag}:scripts/build_identity.py")
    except subprocess.CalledProcessError:
        pass
    else:
        if identity_number is None:
            identity_number = str(git_build_number("HEAD"))
        previous_identity = git_build_number(f"refs/tags/{previous_tag}")
        if int(identity_number) <= previous_identity:
            raise ValueError(
                f"WILDSTRING_BUILD_NUMBER must increase from {previous_tag} "
                f"({previous_identity} → {identity_number})"
            )
    for path, setting, current in build_configs:
        previous_config = run_git("show", f"refs/tags/{previous_tag}:{path}")
        previous = literal_build_number(previous_config, setting)
        if previous is None:
            previous = git_build_number(f"refs/tags/{previous_tag}")
        if identity_number is not None and int(identity_number) <= previous:
            raise ValueError(
                f"WILDSTRING_BUILD_NUMBER must increase from {previous_tag} ({previous} → {identity_number})"
            )
        if current <= previous:
            raise ValueError(
                f"{path} {setting} must increase from {previous_tag} ({previous} → {current})"
            )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True)
    parser.add_argument("--previous-tag", help="Compare build numbers with this published tag")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "artifacts")
    parser.add_argument("--check-only", action="store_true")
    parser.add_argument("--build-number", type=int, help="Override the injected build number")
    parser.add_argument("--apk", type=Path, help="Verify the signed APK manifest using aapt")
    parser.add_argument("--macos-app", type=Path, help="Verify the app extracted from the DMG")
    arguments = parser.parse_args()
    if arguments.build_number is not None:
        os.environ["WILDSTRING_BUILD_NUMBER"] = str(arguments.build_number)
    match = re.fullmatch(r"v(\d+\.\d+\.\d+)(?:-(dev|alpha|beta|rc)\.(\d+))?", arguments.tag)
    if match is None:
        parser.error("Use vX.Y.Z or vX.Y.Z-(dev|alpha|beta|rc).N")
    base, channel, number = match.groups()
    suffixes = {"dev": ".dev", "alpha": "a", "beta": "b", "rc": "rc"}
    expected_python = base + (f"{suffixes[channel]}{number}" if channel else "")
    expected_web = arguments.tag.removeprefix("v")
    with (ROOT / "backend/pyproject.toml").open("rb") as source:
        python_version = tomllib.load(source)["project"]["version"]
    web_version = json.loads((ROOT / "frontend/web/package.json").read_text())["version"]
    if python_version != expected_python or web_version != expected_web:
        parser.error("Release tag must match backend and Web package versions; update both first")
    android_config = (ROOT / ANDROID_CONFIG).read_text()
    android_version = re.search(r'versionName = "([^"]+)"', android_config)
    if android_version is None or android_version[1] != expected_web:
        parser.error("Release tag must also match the Android versionName")
    try:
        check_native_builds(android_config, base, arguments.previous_tag)
        identity_number = os.environ.get("WILDSTRING_BUILD_NUMBER") or None
        if arguments.apk:
            expected_code = native_build_number(android_config, "versionCode", identity_number)
            tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.1.0"
            aapt = next(
                (p for p in (tools / "aapt2", tools / "aapt") if p.is_file()), tools / "aapt"
            )
            badging = subprocess.check_output(
                [str(aapt), "dump", "badging", str(arguments.apk)], text=True
            )  # nosec B603
            package = re.search(
                r"^package: .*versionCode='(\d+)' versionName='([^']*)'", badging, re.MULTILINE
            )
            if package is None or (int(package[1]), package[2]) != (expected_code, expected_web):
                raise ValueError("APK manifest version or build number does not match")
        if arguments.macos_app:
            config = (ROOT / APPLE_CONFIGS["macOS"]).read_text()
            expected_build = native_build_number(config, "CURRENT_PROJECT_VERSION", identity_number)
            with (arguments.macos_app / "Contents/Info.plist").open("rb") as source:
                info = plistlib.load(source)
            if info.get("WILDSTRING_RELEASE_VERSION") != expected_web:
                raise ValueError("macOS app release version does not match the tag")
            if (info.get("CFBundleShortVersionString"), str(info.get("CFBundleVersion"))) != (
                base,
                str(expected_build),
            ):
                raise ValueError("macOS app version or build number does not match")
    except (ValueError, subprocess.CalledProcessError) as error:
        parser.error(str(error))
    if arguments.check_only:
        print(f"Backend, Web, Android, macOS and iOS versions match {arguments.tag}")
        return
    dist = ROOT / "frontend/web/dist"
    if not (dist / "index.html").is_file():
        parser.error("Web build is missing; run make build-web")
    arguments.output_dir.mkdir(parents=True, exist_ok=True)
    archive = arguments.output_dir / f"wildstring-web-{arguments.tag}.zip"
    with ZipFile(archive, "w", compression=ZIP_DEFLATED) as output:
        for path in sorted(dist.rglob("*")):
            if path.is_file():
                output.write(path, Path("web") / path.relative_to(dist))
        output.write(ROOT / "LICENSE", "LICENSE")
        output.writestr(
            "README.txt",
            f"WildString {arguments.tag}\n"
            "Set WILDSTRING_WEB_DIR to the extracted web directory when running the backend.\n"
            "The GHCR image already includes this Web build.\n",
        )
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    (arguments.output_dir / "SHA256SUMS").write_text(f"{digest}  {archive.name}\n")
    print(f"Packaged {archive.name}")


if __name__ == "__main__":
    main()
