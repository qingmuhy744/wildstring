"""Package an already-built APK and checksum without including signing keys."""

import argparse
import hashlib
import json
import os
import re
import shutil
from pathlib import Path
from zipfile import ZipFile

SUPPORTED_ABIS = frozenset({"arm64-v8a", "armeabi-v7a", "x86_64", "x86"})


def _extract_abi(element: dict) -> str | None:
    for item in element.get("filters") or ():
        if item.get("filterType") == "ABI":
            return item.get("value")
    return None


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--variant", choices=("debug", "release"), default="debug")
    arguments = parser.parse_args()
    variant = arguments.variant
    root = Path(__file__).resolve().parents[1]
    output = root / f"frontend/android/app/build/outputs/apk/{variant}"
    metadata = json.loads((output / "output-metadata.json").read_text())
    expected_id = "com.wildstring.app" + (".dev" if variant == "debug" else "")
    if metadata["applicationId"] != expected_id or metadata["variantName"] != variant:
        raise ValueError("Unexpected WildString application or build variant")
    elements = metadata["elements"]
    if variant == "debug" and len(elements) != 1:
        raise ValueError("Expected one universal APK")
    if not elements:
        raise ValueError("No APK outputs found")
    expected_build = os.environ.get("WILDSTRING_BUILD_NUMBER") or None
    destination = root / (
        "artifacts/android" if variant == "debug" else "artifacts/android-release"
    )
    seen_abis: set[str | None] = set()
    universal_assets: list[tuple[Path, Path]] = []
    abi_assets: list[tuple[str, Path, Path]] = []
    for element in elements:
        code = element["versionCode"]
        if type(code) is not int or code < 1:
            raise ValueError("APK versionCode must be a positive integer")
        if expected_build is not None and (
            not expected_build.isdecimal() or int(expected_build) < 1 or code != int(expected_build)
        ):
            raise ValueError("APK versionCode does not match WILDSTRING_BUILD_NUMBER")
        version = element["versionName"]
        filename = element["outputFile"]
        if not re.fullmatch(r"[A-Za-z0-9._-]+", version) or Path(filename).name != filename:
            raise ValueError("Invalid APK metadata")
        abi = _extract_abi(element) if variant == "release" else None
        if abi is not None and abi not in SUPPORTED_ABIS:
            raise ValueError(f"Unsupported ABI split: {abi}")
        if abi in seen_abis:
            raise ValueError(f"Duplicate APK output for ABI: {abi or 'universal'}")
        seen_abis.add(abi)
        source = output / filename
        if not source.is_file() or source.stat().st_size == 0:
            raise ValueError("APK missing or empty")
        with ZipFile(source) as archive:
            names = archive.namelist()
            if "AndroidManifest.xml" not in names or "classes.dex" not in names:
                raise ValueError("Not an Android application package")
            if any(
                Path(name).suffix.lower() in {".mp3", ".flac", ".m4a", ".jks", ".keystore"}
                for name in names
            ):
                raise ValueError(
                    "Test audio or signing material must not be packaged in the player"
                )
            if abi is not None:
                lib_abis = {
                    parts[1]
                    for name in names
                    if name.startswith("lib/") and len(parts := name.split("/")) >= 3
                }
                if lib_abis and lib_abis != {abi}:
                    raise ValueError(
                        f"ABI split {abi} contains unexpected native libs: {sorted(lib_abis)}"
                    )
        if abi is None:
            universal_assets.append((source, destination / f"wildstring-{version}-{variant}.apk"))
        else:
            abi_assets.append(
                (abi, source, destination / f"wildstring-{version}-{abi}-{variant}.apk")
            )
    if not universal_assets:
        raise ValueError("Universal APK output is required")
    assets = universal_assets + [(src, dst) for _, src, dst in sorted(abi_assets)]
    if variant == "release":
        version = elements[0]["versionName"]
        mapping_source = root / "frontend/android/app/build/outputs/mapping/release/mapping.txt"
        if not mapping_source.is_file() or mapping_source.stat().st_size == 0:
            raise ValueError(
                "R8 mapping.txt missing; release builds must keep it for crash retrace"
            )
        assets.append((mapping_source, destination / f"wildstring-{version}-mapping.txt"))
    destination.mkdir(parents=True, exist_ok=True)
    for stale in destination.glob("wildstring-*.apk"):
        stale.unlink()
    checksums = []
    for original, path in assets:
        shutil.copyfile(original, path)
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        checksums.append(f"{digest}  {path.name}\n")
        print(f"Packaged {path.relative_to(root)} ({path.stat().st_size} bytes)")
    (destination / "SHA256SUMS").write_text("".join(checksums))


if __name__ == "__main__":
    main()
