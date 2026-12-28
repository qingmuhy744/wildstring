"""Exercise screenshot selection and reporting without a browser or connected devices."""

import os
import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]


@pytest.fixture
def shots(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    for file in ("scripts/agent_shot.sh", "docs/screenshot-matrix.md"):
        (tmp_path / file).parent.mkdir()
        shutil.copyfile(ROOT / file, tmp_path / file)
    (tmp_path / "frontend/web").mkdir(parents=True)
    monkeypatch.setenv("PATH", f"{tmp_path}:{os.environ['PATH']}")
    monkeypatch.setenv("HOME", str(tmp_path))

    def run(*args: str, code: int = 0) -> str:
        result = subprocess.run(
            ["bash", "scripts/agent_shot.sh", *args], cwd=tmp_path, text=True, capture_output=True
        )
        assert result.returncode == code, result.stdout + result.stderr
        return result.stdout

    return run


def stub(root: Path, name: str, body: str) -> None:
    command = root / name
    command.write_text("#!/bin/sh\nset -eu\n" + body)
    command.chmod(0o755)


def test_filter_matches_listing_and_report_and_rejects_typos(shots, tmp_path: Path):
    selected = "settings-podcast-resume,empty"
    listing = shots("web", "--list", "--state", selected)
    assert "empty" in listing and "podcast-resume-error" not in listing
    assert "all-completed" not in listing
    assert not (tmp_path / "artifacts").exists()
    stub(tmp_path, "make", "exit 0")
    stub(
        tmp_path,
        "npx",
        """for width in 1360 390; do
          for theme in light dark; do
            echo image > "../../artifacts/resume-settings-$width-$theme.png"
          done
        done""",
    )
    shots("web", "--state=" + selected)
    folder = tmp_path / "artifacts/shots/web"
    index = (folder / "index.md").read_text()
    assert "empty" in index and "all-completed" not in index
    assert len(list(folder.glob("*.png"))) == 4
    shots("web", "--state", "settings,typo", code=2)
    assert (folder / "index.md").read_text() == index


def test_failed_build_or_stale_file_cannot_pass(shots, tmp_path: Path):
    stub(tmp_path, "make", "exit 1")
    stub(tmp_path, "npx", "exit 0")
    shots("web", "--state", "ask", code=1)
    folder = tmp_path / "artifacts/shots/web"
    assert "failed" in (folder / "index.md").read_text()
    stub(tmp_path, "make", "exit 0")
    stale = tmp_path / "artifacts/resume-dialog-1360-light.png"
    stale.write_text("previous run")
    os.utime(stale, (1, 1))
    shots("web", "--state", "ask", code=1)
    assert "0 of 4" in (folder / "index.md").read_text()
    assert not list(folder.glob("*.png"))


def test_one_device_counts_only_last_attempt_and_reports_other_width(
    shots, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    monkeypatch.setenv("ANDROID_SERIAL", "emulator-5592")
    monkeypatch.setenv("ANDROID_PAD_AVD", "test-pad")
    config = tmp_path / ".android/avd/test-pad.avd/config.ini"
    config.parent.mkdir(parents=True)
    config.write_text("hw.keyboard = yes\n")
    stub(
        tmp_path,
        "adb",
        """case "$*" in
          devices) printf 'List of devices attached\\nemulator-5590 device\\nemulator-5592 device\\n' ;;
          '-s emulator-5592 shell wm size') echo 'Physical size: 2560x1600' ;;
          *) exit 1 ;;
        esac""",
    )
    stub(
        tmp_path,
        "make",
        """for attempt in 1 2; do
          dir="artifacts/android-instrumented/iteration-1/attempt-$attempt/screenshots/PodcastResumeUiTest"
          mkdir -p "$dir"
          for theme in light dark; do
            echo "$attempt" > "$dir/podcast-resume-settings-pad-$theme.png"
          done
        done
        echo '[{"attempt":1},{"attempt":2}]' > artifacts/android-instrumented/summary.json""",
    )
    shots("android", "--state", "settings")
    folder = tmp_path / "artifacts/shots/android"
    index = (folder / "index.md").read_text()
    assert "phone) | not tested" in index and "2 of 2" in index
    assert [file.read_text().strip() for file in folder.glob("*.png")] == ["2", "2"]
