"""Run the native instrumented suite one test class per instrumentation process.

A single ``connectedDebugAndroidTest`` run shares one app process across every class, so one
crash (for example a Compose assertion while an Activity is destroyed) reports every remaining
test as "not run" and fails the whole regression. Running each class in its own
``am instrument`` invocation isolates crashes and keeps each attempt's raw output, logcat and screenshots.
Retry an isolated assertion failure by method. Incomplete runs repeat the full class.

Usage (emulator already booted, APKs built with ``:app:assembleDebug :app:assembleDebugAndroidTest``):
  python scripts/run_android_instrumented.py --arg realBackend=http://10.0.2.2:19882/
  python scripts/run_android_instrumented.py --classes RecommendationExperienceTest --repeat 5 --retries 0
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shlex
import subprocess  # nosec B404 - runs adb and an operator-provided CI hook
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from xml.etree import ElementTree  # nosec B405 - only used to write reports

ROOT = Path(__file__).resolve().parents[1]
APK_DIR = ROOT / "frontend/android/app/build/outputs/apk"
DEFAULT_APP_APK = APK_DIR / "debug/app-debug.apk"
DEFAULT_TEST_APK = APK_DIR / "androidTest/debug/app-debug-androidTest.apk"
DEFAULT_OUTPUT = ROOT / "artifacts/android-instrumented"
TEST_PACKAGE_PREFIX = "com.wildstring.app."
RUNNER = "com.wildstring.app.WildStringTestRunner"
STATUS_PREFIX = "INSTRUMENTATION_STATUS: "
STATUS_CODE_PREFIX = "INSTRUMENTATION_STATUS_CODE: "
RESULT_PREFIX = "INSTRUMENTATION_RESULT: "
CODE_PREFIX = "INSTRUMENTATION_CODE: "
FAILED_PREFIX = "INSTRUMENTATION_FAILED: "
# adb prints one of these when the emulator is gone; retrying against it only burns the step
# timeout, so the first one ends the run.
DEVICE_GONE_MARKERS = (
    "device offline",
    "no devices/emulators found",
    "device not found",
    "device unauthorized",
    "error: closed",
    "cannot connect to daemon",
)
# AndroidJUnitRunner status codes.
START, OK, ERROR, FAILURE, IGNORED, ASSUMPTION = 1, 0, -1, -2, -3, -4
ERROR_WINDOW_PATTERN = re.compile(
    r"Window\{[^\n}]*\bApplication (?:Not Responding|Error): ([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\}"
)
NODE_PATTERN = re.compile(r"<node\b[^>]*>")
BOUNDS_PATTERN = re.compile(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
PROTECTED_SYSTEM_PACKAGES = frozenset({"android", "com.android.systemui"})
ANIMATION_SCALE_KEYS = (
    "window_animation_scale",
    "transition_animation_scale",
    "animator_duration_scale",
)


@dataclass
class TestCase:
    klass: str
    name: str
    status: str = "not-run"  # passed, failed, skipped, crashed, not-run
    message: str = ""


@dataclass
class Instrumentation:
    tests: list[TestCase] = field(default_factory=list)
    result: dict[str, str] = field(default_factory=dict)
    code: int | None = None
    failed: str = ""

    @property
    def crash(self) -> str:
        """Why the run ended early, or an empty string when it finished normally."""
        if self.failed:
            return self.failed
        message = self.result.get("shortMsg", "")
        if message or self.code is None:
            return message or "Instrumentation ended without a result"
        return ""


def parse_instrumentation(output: str) -> Instrumentation:
    """Parse ``am instrument -r`` raw output into per-test outcomes."""
    parsed = Instrumentation()
    status: dict[str, str] = {}
    result_mode = False
    key = ""
    started: dict[tuple[str, str], TestCase] = {}
    for line in output.splitlines():
        if line.startswith(STATUS_PREFIX):
            key, _, value = line[len(STATUS_PREFIX) :].partition("=")
            status[key] = value
            result_mode = False
        elif line.startswith(STATUS_CODE_PREFIX):
            code = int(line[len(STATUS_CODE_PREFIX) :].strip())
            identity = (status.get("class", ""), status.get("test", ""))
            if code == START and all(identity):
                case = TestCase(*identity)
                parsed.tests.append(case)
                started[identity] = case
            elif identity in started:
                case = started.pop(identity)
                if code == OK:
                    case.status = "passed"
                elif code in (IGNORED, ASSUMPTION):
                    case.status = "skipped"
                else:
                    case.status = "failed"
                    case.message = status.get("stack", "").strip()
            status = {}
            key = ""
        elif line.startswith(RESULT_PREFIX):
            key, _, value = line[len(RESULT_PREFIX) :].partition("=")
            parsed.result[key] = value
            result_mode = True
        elif line.startswith(CODE_PREFIX):
            parsed.code = int(line[len(CODE_PREFIX) :].strip())
        elif line.startswith(FAILED_PREFIX):
            parsed.failed = line[len(FAILED_PREFIX) :].strip()
        elif key:
            # Stack traces and streams continue over several physical lines.
            target = parsed.result if result_mode else status
            target[key] = target.get(key, "") + "\n" + line
    crash = parsed.crash
    for case in started.values():
        case.status = "crashed"
        case.message = crash or "Test did not report a result"
    return parsed


class DeviceLost(Exception):
    """The emulator stopped answering; every class that has not run yet is reported as not run."""


# Set by adb() when a best-effort command times out or reports a missing device, so the caller
# can stop instead of waiting on the next command.
DEVICE_TROUBLE: list[str] = []


def device_gone(text: str) -> bool:
    lowered = text.lower()
    return any(marker in lowered for marker in DEVICE_GONE_MARKERS)


def adb(*arguments: str, timeout: float = 120, check: bool = True) -> str:
    command = f"adb {' '.join(arguments)}"
    try:
        completed = subprocess.run(  # nosec B603 B607 - fixed adb executable, no shell
            ["adb", *arguments], capture_output=True, text=True, timeout=timeout, check=False
        )
    except subprocess.TimeoutExpired:
        DEVICE_TROUBLE.append(f"{command} timed out after {timeout:.0f}s")
        if check:
            raise
        # Evidence collection (logcat, pulls) must never abort the run.
        print(f"{command} timed out after {timeout:.0f}s", flush=True)
        return ""
    if completed.returncode and device_gone(completed.stderr):
        DEVICE_TROUBLE.append(f"{command}: {completed.stderr.strip()}")
    if check and completed.returncode:
        raise RuntimeError(f"{command} failed: {completed.stderr.strip()}")
    return completed.stdout


def suppress_system_dialogs() -> None:
    """Suppress blocking OS-level crash, ANR, immersive mode, and setup dialogs."""
    settings = (
        ("global", "hide_error_dialogs", "1"),
        ("secure", "anr_show_background", "0"),
        ("secure", "immersive_mode_confirmations", "confirmed"),
        ("global", "device_provisioned", "1"),
        ("secure", "user_setup_complete", "1"),
        ("global", "setup_wizard_has_run", "1"),
        ("global", "package_verifier_enable", "0"),
        ("global", "verifier_verify_adb_installs", "0"),
    )
    for namespace, key, value in settings:
        try:
            adb("shell", "settings", "put", namespace, key, value, timeout=10, check=False)
        except Exception:  # nosec B110
            pass
    try:
        adb("shell", "wm", "dismiss-keyguard", timeout=10, check=False)
    except Exception:  # nosec B110
        pass


def read_animation_scales() -> dict[str, str]:
    """Read global animation scale settings, normalizing empty/'null' to '1.0'."""
    scales: dict[str, str] = {}
    for key in ANIMATION_SCALE_KEYS:
        raw = adb("shell", "settings", "get", "global", key, timeout=10, check=False).strip()
        scales[key] = raw if raw and raw.lower() != "null" else "1.0"
    return scales


def apply_animation_scales(scales: dict[str, str]) -> None:
    """Write global animation scale settings (best-effort)."""
    for key in ANIMATION_SCALE_KEYS:
        value = scales.get(key)
        if value is not None:
            adb("shell", "settings", "put", "global", key, value, timeout=10, check=False)


def disable_animations() -> None:
    """Match CI android-emulator-runner disable-animations: true."""
    apply_animation_scales(dict.fromkeys(ANIMATION_SCALE_KEYS, "0.0"))


def _tap_error_dialog_button(hierarchy: str) -> bool:
    for target_id in ('resource-id="android:id/aerr_wait"', 'resource-id="android:id/aerr_close"'):
        for node_match in NODE_PATTERN.finditer(hierarchy):
            attrs = node_match.group(0)
            if target_id not in attrs:
                continue
            bounds_match = BOUNDS_PATTERN.search(attrs)
            if bounds_match:
                left, top, right, bottom = (int(value) for value in bounds_match.groups())
                cx = (left + right) // 2
                cy = (top + bottom) // 2
                adb("shell", "input", "tap", str(cx), str(cy), timeout=10, check=False)
                return True
    return False


def dismiss_system_error_dialogs(protected_packages: set[str] | None = None) -> list[str]:
    """Clear already-open boot ANR/crash dialogs so they cannot steal window focus."""
    windows = adb("shell", "dumpsys", "window", "windows", timeout=15, check=False)
    packages = list(dict.fromkeys(ERROR_WINDOW_PATTERN.findall(windows)))
    if not packages:
        return []
    protected = (protected_packages or set()) | PROTECTED_SYSTEM_PACKAGES
    offenders = [pkg for pkg in packages if pkg not in protected]
    if not offenders:
        return []
    print(f"Dismissing system error dialog(s) for {', '.join(offenders)}", flush=True)
    adb(
        "shell",
        "am",
        "broadcast",
        "-a",
        "android.intent.action.CLOSE_SYSTEM_DIALOGS",
        timeout=10,
        check=False,
    )
    for pkg in offenders:
        adb("shell", "am", "force-stop", pkg, timeout=10, check=False)
    remaining_windows = adb("shell", "dumpsys", "window", "windows", timeout=15, check=False)
    remaining = [
        pkg
        for pkg in dict.fromkeys(ERROR_WINDOW_PATTERN.findall(remaining_windows))
        if pkg not in protected
    ]
    if remaining:
        adb("shell", "uiautomator", "dump", "/sdcard/wildstring-anr.xml", timeout=15, check=False)
        hierarchy = adb("shell", "cat", "/sdcard/wildstring-anr.xml", timeout=15, check=False)
        _tap_error_dialog_button(hierarchy)
    return offenders


def device_ready(timeout: float = 60) -> bool:
    """True if the emulator answers; False if it is gone (for example it crashed or hung)."""
    step_timeout = min(timeout, 30.0)
    try:
        subprocess.run(  # nosec B603 B607 - fixed adb executable, no shell
            ["adb", "wait-for-device"], capture_output=True, timeout=timeout, check=False
        )
        state = subprocess.run(  # nosec B603 B607 - fixed adb executable, no shell
            ["adb", "get-state"], capture_output=True, text=True, timeout=step_timeout, check=False
        )
        if state.stdout.strip() != "device":
            return False
        # get-state only asks adbd; a hung system server still fails a real shell command.
        echo = subprocess.run(  # nosec B603 B607 - fixed adb executable, no shell
            ["adb", "shell", "echo", "ok"],
            capture_output=True,
            text=True,
            timeout=step_timeout,
            check=False,
        )
    except subprocess.TimeoutExpired:
        return False
    return echo.stdout.strip() == "ok"


def instrument(runner: str, extras: list[tuple[str, str]], timeout: float) -> tuple[str, bool]:
    command = ["shell", "am", "instrument", "-w", "-r"]
    for key, value in extras:
        command += ["-e", key, shlex.quote(value)]
    try:
        completed = subprocess.run(  # nosec B603 B607 - fixed adb executable, no shell
            ["adb", *command, runner], capture_output=True, text=True, timeout=timeout, check=False
        )
    except subprocess.TimeoutExpired as error:
        output = error.stdout or ""
        return output.decode() if isinstance(output, bytes) else output, True
    if completed.returncode and device_gone(completed.stderr):
        DEVICE_TROUBLE.append(f"am instrument: {completed.stderr.strip()[:200]}")
    return completed.stdout, False


def discover(runner: str, extras: list[tuple[str, str]]) -> dict[str, list[str]]:
    """List every test without running it (AndroidJUnitRunner log-only mode)."""
    output, _ = instrument(runner, [*extras, ("log", "true")], timeout=300)
    parsed = parse_instrumentation(output)
    classes: dict[str, list[str]] = {}
    for case in parsed.tests:
        classes.setdefault(case.klass, []).append(case.name)
    if not classes:
        raise SystemExit(f"No instrumented tests discovered:\n{output}")
    return classes


@dataclass
class ClassRun:
    klass: str
    attempt: int
    iteration: int
    tests: list[TestCase]
    crash: str
    timed_out: bool
    seconds: float
    device_lost: bool = False
    recovered: bool = False

    @property
    def passed(self) -> bool:
        executed = [case for case in self.tests if case.status != "skipped"]
        return (
            not self.crash and bool(executed) and all(case.status == "passed" for case in executed)
        )

    def retry_method(self) -> str | None:
        if self.crash or self.timed_out or self.device_lost:
            return None
        failed = [case for case in self.tests if case.status not in ("passed", "skipped")]
        if len(failed) == 1 and failed[0].status == "failed" and failed[0].name.isidentifier():
            return failed[0].name
        return None

    @property
    def counts(self) -> dict[str, int]:
        counts = {"passed": 0, "failed": 0, "crashed": 0, "not-run": 0, "skipped": 0}
        for case in self.tests:
            counts[case.status] += 1
        return counts


def write_junit(run: ClassRun, path: Path) -> None:
    counts = run.counts
    suite = ElementTree.Element(
        "testsuite",
        name=run.klass,
        tests=str(len(run.tests)),
        failures=str(counts["failed"]),
        errors=str(counts["crashed"] + counts["not-run"]),
        skipped=str(counts["skipped"]),
        time=f"{run.seconds:.3f}",
    )
    for case in run.tests:
        element = ElementTree.SubElement(suite, "testcase", classname=case.klass, name=case.name)
        if case.status == "failed":
            ElementTree.SubElement(element, "failure", message=case.message.split("\n", 1)[0])
            element[-1].text = case.message
        elif case.status in ("crashed", "not-run"):
            reason = case.message or run.crash or "Not run"
            ElementTree.SubElement(element, "error", message=f"{case.status}: {reason}")
        elif case.status == "skipped":
            ElementTree.SubElement(element, "skipped")
    path.parent.mkdir(parents=True, exist_ok=True)
    ElementTree.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)


def run_class(
    options: argparse.Namespace,
    selector: str,
    expected: list[str],
    iteration: int,
    attempt: int,
) -> ClassRun:
    klass, _, method = selector.partition("#")
    if method:
        expected = [method]
    short = klass.removeprefix(TEST_PACKAGE_PREFIX)
    directory = options.output / f"iteration-{iteration}" / f"attempt-{attempt}"
    device_output = f"/sdcard/Android/media/{options.app_package}/additional_test_output/{short}"
    DEVICE_TROUBLE.clear()
    dismiss_system_error_dialogs({options.app_package, options.test_package})
    adb("logcat", "-c", timeout=30, check=False)
    adb("shell", "rm", "-rf", device_output, timeout=30, check=False)
    if DEVICE_TROUBLE:
        raise DeviceLost(DEVICE_TROUBLE[-1])
    began = time.monotonic()
    extras = [*options.extras, ("class", selector), ("additionalTestOutputDir", device_output)]
    output, timed_out = instrument(options.runner, extras, options.class_timeout)
    seconds = round(time.monotonic() - began, 3)
    if timed_out:
        adb("shell", "am", "force-stop", options.app_package, timeout=30, check=False)
        adb("shell", "am", "force-stop", options.test_package, timeout=30, check=False)
    parsed = parse_instrumentation(output)
    if not parsed.tests and device_gone(output):
        DEVICE_TROUBLE.append(f"am instrument: {output.strip()[:200]}")
    if (parsed.crash or timed_out) and not DEVICE_TROUBLE and not device_ready(timeout=5):
        DEVICE_TROUBLE.append("emulator stopped responding")
    crash = f"Timed out after {options.class_timeout:.0f}s" if timed_out else parsed.crash
    reported = {case.name for case in parsed.tests}
    tests = parsed.tests + [
        TestCase(klass, name, "not-run", crash or "Not reported")
        for name in expected
        if name not in reported
    ]
    run = ClassRun(klass, attempt, iteration, tests, crash, timed_out, seconds)
    (directory / "raw").mkdir(parents=True, exist_ok=True)
    (directory / "raw" / f"{short}.txt").write_text(output)
    (directory / "logcat").mkdir(parents=True, exist_ok=True)
    # Once adb has reported the device gone, logcat would only wait for its timeout.
    logcat = (
        "" if DEVICE_TROUBLE else adb("logcat", "-d", "-v", "threadtime", timeout=120, check=False)
    )
    (directory / "logcat" / f"{short}.txt").write_text(logcat)
    screenshots = directory / "screenshots"
    screenshots.mkdir(parents=True, exist_ok=True)
    if not DEVICE_TROUBLE:
        adb("pull", device_output, str(screenshots), timeout=300, check=False)
    if DEVICE_TROUBLE:
        # The class ran (or hung) and then the device stopped answering: keep what the class
        # reported and tell the caller to stop instead of waiting on the next class.
        reason = f"Device lost after this class ({DEVICE_TROUBLE[-1]})"
        for case in tests:
            if case.status == "not-run":
                case.message = reason
        run.crash = f"{run.crash}; {reason}" if run.crash else reason
        run.device_lost = True
    write_junit(run, directory / f"TEST-{short}.xml")
    counts = run.counts
    verdict = "PASS" if run.passed else "FAIL"
    detail = f" ({crash})" if crash else ""
    print(
        f"[{verdict}] iteration {iteration} attempt {attempt} {short}: "
        f"{counts['passed']} passed, {counts['failed']} failed, "
        f"{counts['crashed'] + counts['not-run']} crashed/not run, "
        f"{counts['skipped']} skipped in {seconds:.0f}s{detail}",
        flush=True,
    )
    return run


def not_run(klass: str, expected: list[str], iteration: int, attempt: int, reason: str) -> ClassRun:
    tests = [TestCase(klass, name, "not-run", reason) for name in expected]
    return ClassRun(klass, attempt, iteration, tests, reason, False, 0.0, device_lost=True)


def select(classes: dict[str, list[str]], wanted: str) -> dict[str, list[str]]:
    names = [name.strip() for name in wanted.split(",") if name.strip()]
    if not names:
        return classes
    selected: dict[str, list[str]] = {}
    for name in names:
        klass = name if "." in name else TEST_PACKAGE_PREFIX + name
        if klass not in classes:
            raise SystemExit(f"Unknown instrumented test class: {name}")
        selected[klass] = classes[klass]
    return selected


def shard(classes: dict[str, list[str]], index: int, count: int) -> dict[str, list[str]]:
    """Split discovered classes into deterministic test-balanced shards, each in exactly one.

    Greedy assignment by descending discovered test count spreads heavy UI suites across shards;
    a long single-emulator run can lose the emulator mid-suite on memory-constrained hosts.
    """
    if count < 1:
        raise SystemExit("--shard-count must be at least 1")
    if not 0 <= index < count:
        raise SystemExit(f"--shard-index must be between 0 and {count - 1}")
    if count == 1:
        return classes
    ordered = sorted(classes, key=lambda name: (-len(classes[name]), name))
    buckets: list[list[str]] = [[] for _ in range(count)]
    totals = [0] * count
    for klass in ordered:
        target = min(range(count), key=lambda idx: (totals[idx], len(buckets[idx]), idx))
        buckets[target].append(klass)
        totals[target] += len(classes[klass])
    return {klass: classes[klass] for klass in sorted(buckets[index])}


def summarize(runs: list[ClassRun], options: argparse.Namespace) -> bool:
    final: dict[tuple[int, str], ClassRun] = {}
    for run in runs:
        final[(run.iteration, run.klass)] = run
    flaky = sorted(
        {
            run.klass.removeprefix(TEST_PACKAGE_PREFIX)
            for run in runs
            if not run.passed and final[(run.iteration, run.klass)].passed
        }
    )
    failed = sorted(
        {key[1].removeprefix(TEST_PACKAGE_PREFIX) for key, run in final.items() if not run.passed}
    )
    # A method retry replaces only that outcome. Keep other methods from the full run.
    outcomes = {
        (run.iteration, run.klass, case.name): case.status for run in runs for case in run.tests
    }
    executed = sum(status == "passed" for status in outcomes.values())
    lines = [
        "## Android instrumented tests (one process per class)",
        "",
        "| Iteration | Class | Attempt | Passed | Failed | Crashed/not run | Seconds | Note |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for run in runs:
        counts = run.counts
        lines.append(
            f"| {run.iteration} | {run.klass.removeprefix(TEST_PACKAGE_PREFIX)} | {run.attempt} "
            f"| {counts['passed']} | {counts['failed']} | {counts['crashed'] + counts['not-run']} "
            f"| {run.seconds:.0f} | {run.crash.replace('|', '/')[:120]} |"
        )
    lines += ["", f"Passed tests after retries: {executed}"]
    recovered_losses = [run for run in runs if run.device_lost and run.recovered]
    if recovered_losses:
        recovered_names = ", ".join(
            run.klass.removeprefix(TEST_PACKAGE_PREFIX) for run in recovered_losses
        )
        lines.append(
            f"Recovered emulator {len(recovered_losses)} time(s) after device loss ({recovered_names})."
        )
    if lost := next((run for run in runs if run.device_lost and not run.recovered), None):
        skipped = sum(
            1 for run in runs if run.device_lost and not run.recovered and run.seconds == 0
        )
        lines.append(
            f"Device lost during iteration {lost.iteration} attempt {lost.attempt} at "
            f"{lost.klass.removeprefix(TEST_PACKAGE_PREFIX)}; {skipped} class runs were not "
            "started and no retries were attempted after that."
        )
    if flaky:
        lines.append(f"Passed only after a retry: {', '.join(flaky)}")
    if failed:
        lines.append(f"Still failing: {', '.join(failed)}")
    if options.repeat > 1:
        lines += ["", "| Class | First-attempt failures |", "| --- | --- |"]
        for klass in sorted({run.klass for run in runs}):
            firsts = [run for run in runs if run.klass == klass and run.attempt == 1]
            failures = sum(not run.passed for run in firsts)
            short = klass.removeprefix(TEST_PACKAGE_PREFIX)
            lines.append(f"| {short} | {failures}/{len(firsts)} |")
    text = "\n".join(lines) + "\n"
    (options.output / "summary.md").write_text(text)
    (options.output / "summary.json").write_text(
        json.dumps(
            [
                {
                    "iteration": run.iteration,
                    "class": run.klass,
                    "attempt": run.attempt,
                    "passed": run.passed,
                    "crash": run.crash,
                    "timed_out": run.timed_out,
                    "seconds": run.seconds,
                    "counts": run.counts,
                }
                for run in runs
            ],
            indent=2,
        )
    )
    print(text)
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(text)
    for name in flaky:
        print(f"::warning title=Flaky Android test class::{name} passed only after a retry")
    return not failed


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    parser.add_argument("--app-apk", type=Path, default=DEFAULT_APP_APK)
    parser.add_argument("--test-apk", type=Path, default=DEFAULT_TEST_APK)
    parser.add_argument("--app-package", default="com.wildstring.app.dev")
    parser.add_argument("--test-package", default="com.wildstring.app.dev.test")
    parser.add_argument("--no-install", action="store_true", help="Reuse installed APKs")
    parser.add_argument(
        "--disable-animations",
        action="store_true",
        help="Set global animation scales to 0.0 during the run (matching CI) and restore them afterward",
    )
    parser.add_argument(
        "--arg",
        action="append",
        default=[],
        help="Instrumentation argument KEY=VALUE (also read from $ANDROID_TEST_ARGUMENTS)",
    )
    parser.add_argument("--classes", default="", help="Comma-separated classes; default all")
    parser.add_argument("--repeat", type=int, default=1, help="Run the selection N times")
    parser.add_argument("--retries", type=int, default=1, help="Retries for failed classes")
    parser.add_argument(
        "--before-retry",
        default=os.environ.get("ANDROID_TEST_BEFORE_RETRY", ""),
        help="Command run before each retry round (default: $ANDROID_TEST_BEFORE_RETRY)",
    )
    parser.add_argument(
        "--recover-device",
        default=os.environ.get("ANDROID_TEST_RECOVER_DEVICE", ""),
        help="Command to restart the device after an unexpected disconnect (default: $ANDROID_TEST_RECOVER_DEVICE)",
    )
    parser.add_argument(
        "--max-device-restarts",
        type=int,
        default=int(os.environ.get("ANDROID_TEST_MAX_DEVICE_RESTARTS", "2")),
        help="Maximum automatic device restarts per shard run (default: 2)",
    )
    parser.add_argument("--class-timeout", type=float, default=900)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument(
        "--shard-index",
        type=int,
        default=0,
        help="Zero-based shard to run after discovery (default: 0)",
    )
    parser.add_argument(
        "--shard-count",
        type=int,
        default=1,
        help="Split discovered classes into this many shards (default: 1, no split)",
    )
    options = parser.parse_args()
    options.runner = f"{options.test_package}/{RUNNER}"
    options.extras = []
    # CI passes extra arguments through the environment to avoid shell quoting in the
    # emulator runner's one-line script.
    for item in [*shlex.split(os.environ.get("ANDROID_TEST_ARGUMENTS", "")), *options.arg]:
        key, separator, value = item.partition("=")
        if not separator or not key:
            raise SystemExit(f"Instrumentation arguments must be KEY=VALUE: {item}")
        options.extras.append((key, value))
    if options.repeat < 1 or options.retries < 0 or options.max_device_restarts < 0:
        raise SystemExit(
            "--repeat must be at least 1 and --retries / --max-device-restarts cannot be negative"
        )
    options.output.mkdir(parents=True, exist_ok=True)

    saved_scales: dict[str, str] | None = None
    if options.disable_animations:
        adb("wait-for-device", timeout=300)
        saved_scales = read_animation_scales()
    try:
        prepare_device(options)
        classes = select(discover(options.runner, options.extras), options.classes)
        classes = shard(classes, options.shard_index, options.shard_count)
        if not classes:
            print(
                f"No instrumented test classes in shard {options.shard_index}/{options.shard_count}",
                flush=True,
            )
            return
        total = sum(len(names) for names in classes.values())
        print(
            f"Discovered {total} tests in {len(classes)} classes"
            f" (shard {options.shard_index}/{options.shard_count})",
            flush=True,
        )

        runs: list[ClassRun] = []
        try:
            execute(options, classes, runs)
        finally:
            # Always leave a summary behind, whatever stopped the loop.
            ok = summarize(runs, options)
        if not ok:
            sys.exit(1)
    finally:
        if saved_scales is not None and not DEVICE_TROUBLE:
            apply_animation_scales(saved_scales)


def prepare_device(options: argparse.Namespace) -> None:
    """Wait for the emulator, dismiss dialogs, install APKs, and pin the Chinese app locale."""
    adb("wait-for-device", timeout=300)
    suppress_system_dialogs()
    if getattr(options, "disable_animations", False):
        disable_animations()
    if not options.no_install:
        for apk in (options.app_apk, options.test_apk):
            if not apk.is_file():
                raise SystemExit(f"Missing APK {apk}; build :app:assembleDebugAndroidTest first")
            # -g matches connectedAndroidTest, which grants runtime permissions on install.
            adb("install", "-r", "-t", "-g", str(apk), timeout=600)
    adb(
        "shell",
        "cmd",
        "locale",
        "set-app-locales",
        options.app_package,
        "--locales",
        "zh",
        timeout=30,
        check=False,
    )
    dismiss_system_error_dialogs({options.app_package, options.test_package})


def recover_device(options: argparse.Namespace, label: str, restarts: int) -> bool:
    """Restart a crashed emulator and re-prepare APKs and app locale."""
    if not options.recover_device or restarts >= options.max_device_restarts:
        return False
    print(
        f"Recovering device ({restarts + 1}/{options.max_device_restarts}) after {label}: "
        f"{options.recover_device}",
        flush=True,
    )
    try:
        completed = subprocess.run(  # nosec B603 - CI-provided hook, split without a shell
            shlex.split(options.recover_device),
            check=False,
            timeout=300,
        )
        if completed.returncode != 0 or not device_ready(timeout=60):
            return False
        prepare_device(options)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Device recovery failed after {label}: {error}", flush=True)
        return False
    DEVICE_TROUBLE.clear()
    return True


def execute(
    options: argparse.Namespace, classes: dict[str, list[str]], runs: list[ClassRun]
) -> None:
    lost = ""
    restarts = 0
    for iteration in range(1, options.repeat + 1):
        pending: dict[str, str | None] = dict.fromkeys(classes)
        for attempt in range(1, options.retries + 2):
            if attempt > 1:
                if not pending or lost:
                    break
                if options.before_retry:
                    print(f"Before retry: {options.before_retry}", flush=True)
                    subprocess.run(  # nosec B603 - CI-provided hook, split without a shell
                        shlex.split(options.before_retry), check=True, timeout=300
                    )
            results: list[ClassRun] = []
            for klass, method in pending.items():
                selector = f"{klass}#{method}" if method else klass
                short = klass.removeprefix(TEST_PACKAGE_PREFIX)
                try:
                    if not lost and not device_ready():
                        if recover_device(options, f"before {short}", restarts):
                            restarts += 1
                        else:
                            lost = f"Device lost before {short}"
                            print(f"::error::{lost}; remaining classes not run", flush=True)
                    if lost:
                        reason = f"Not run: {lost}"
                        results.append(not_run(klass, classes[klass], iteration, attempt, reason))
                        continue
                    try:
                        run = run_class(options, selector, classes[klass], iteration, attempt)
                    except DeviceLost as error:
                        if recover_device(options, f"before {short}", restarts):
                            restarts += 1
                            run = run_class(options, selector, classes[klass], iteration, attempt)
                        else:
                            lost = f"Device lost before {short} ({error})"
                            print(f"::error::{lost}; remaining classes not run", flush=True)
                            results.append(not_run(klass, classes[klass], iteration, attempt, lost))
                            continue
                except DeviceLost as error:
                    lost = f"Device lost after recovery before {short} ({error})"
                    print(f"::error::{lost}; remaining classes not run", flush=True)
                    results.append(not_run(klass, classes[klass], iteration, attempt, lost))
                    continue
                results.append(run)
                if run.device_lost:
                    if recover_device(options, f"after {short}", restarts):
                        restarts += 1
                        run.recovered = True
                    else:
                        lost = f"Device lost after {short}"
                        print(f"::error::{lost}; remaining classes not run", flush=True)
            runs += results
            pending = {run.klass: run.retry_method() for run in results if not run.passed}


if __name__ == "__main__":
    main()
