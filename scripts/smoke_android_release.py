"""Verify the real optimized release APK can install and render its connection UI."""

import subprocess
import time
import xml.etree.ElementTree as ElementTree
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CONNECTION_COPY = (
    ("连接自己的音乐收藏", "连接并登录"),
    ("Connect to your music collection", "Connect & sign in"),
)


def adb(*arguments: str, check: bool = True) -> bytes:
    return subprocess.run(["adb", *arguments], check=check, capture_output=True, timeout=120).stdout


ABI_SUFFIXES = (
    "-arm64-v8a-release.apk",
    "-armeabi-v7a-release.apk",
    "-x86_64-release.apk",
    "-x86-release.apk",
)


def verify_apk(apk_path: Path, label: str, output: Path) -> None:
    adb("install", "-r", str(apk_path))
    adb("shell", "settings", "put", "global", "hide_error_dialogs", "1", check=False)
    adb("shell", "settings", "put", "secure", "anr_show_background", "0", check=False)
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "am", "broadcast", "-a", "android.intent.action.CLOSE_SYSTEM_DIALOGS", check=False)
    windows = adb("shell", "dumpsys", "window", "windows", check=False).decode(
        "utf-8", errors="replace"
    )
    if (
        "Application Not Responding: com.android.launcher3" in windows
        or "Application Error: com.android.launcher3" in windows
    ):
        adb("shell", "am", "force-stop", "com.android.launcher3", check=False)
    adb("logcat", "-c", check=False)
    response = adb("shell", "am", "start", "-W", "-n", "com.wildstring.app/.MainActivity")
    if b"Error" in response:
        raise RuntimeError(response.decode())
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        adb("shell", "uiautomator", "dump", "/sdcard/wildstring-release-smoke.xml")
        xml = adb("exec-out", "cat", "/sdcard/wildstring-release-smoke.xml")
        (output / f"connection-{label}.xml").write_bytes(xml)
        if label == "universal":
            (output / "connection.xml").write_bytes(xml)
        # The hierarchy is produced locally by adb, not received from the app or network.
        root = ElementTree.fromstring(xml)  # nosec B314
        texts = {node.get("text") for node in root.iter() if node.get("text")}
        if any(set(labels).issubset(texts) for labels in CONNECTION_COPY):
            if {"允许本机调试 HTTP", "Allow local debug HTTP"} & texts:
                raise RuntimeError("Debug-only HTTP control leaked into the release")
            shot = adb("exec-out", "screencap", "-p")
            (output / f"connection-{label}.png").write_bytes(shot)
            if label == "universal":
                (output / "connection.png").write_bytes(shot)
            logcat = adb("logcat", "-d", check=False).decode("utf-8", errors="replace")
            (output / f"logcat-{label}.txt").write_text(logcat, encoding="utf-8")
            bad_lines = [
                line
                for line in logcat.splitlines()
                if (
                    "ComponentDiscovery" in line
                    and ("Invalid component registrar" in line or "Could not instantiate" in line)
                )
                or "NoSuchMethodException: com.google.mlkit." in line
            ]
            if bad_lines:
                raise RuntimeError(
                    f"ML Kit / R8 registrar error in release logcat ({label}):\n"
                    + "\n".join(bad_lines[:10])
                )
            if "FATAL EXCEPTION" in logcat and "com.wildstring.app" in logcat:
                raise RuntimeError(
                    f"Fatal exception for com.wildstring.app in release logcat ({label})"
                )
            print(f"Signed release ({label}) installed and rendered the real connection UI")
            return
        time.sleep(1)
    raise RuntimeError(
        f"Release connection UI did not appear for {label}; inspect the captured hierarchy"
    )


def main() -> None:
    release_dir = ROOT / "artifacts/android-release"
    universal = [
        path
        for path in release_dir.glob("wildstring-*-release.apk")
        if not path.name.endswith(ABI_SUFFIXES)
    ]
    if len(universal) != 1:
        raise ValueError("Expected exactly one universal signed release APK")
    output = ROOT / "artifacts/android-release-smoke"
    output.mkdir(parents=True, exist_ok=True)
    targets = [("universal", universal[0])]
    device_abi = adb("shell", "getprop", "ro.product.cpu.abi", check=False).decode().strip()
    if device_abi:
        abi_matches = list(release_dir.glob(f"wildstring-*-{device_abi}-release.apk"))
        if len(abi_matches) == 1:
            targets.append((device_abi, abi_matches[0]))
    for label, apk_path in targets:
        verify_apk(apk_path, label, output)


if __name__ == "__main__":
    main()
