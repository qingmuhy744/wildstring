#!/usr/bin/env python3
"""Cross-platform Android emulator launcher with safe GPU selection and fallback."""

from __future__ import annotations

import argparse
import ctypes
import os
import re
import signal
import socket
import stat
import subprocess  # nosec B404 - invokes fixed Android SDK binaries and self X11 probe
import sys
import tempfile
import time
from collections.abc import Mapping
from contextlib import suppress
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from platform import machine

NVIDIA_DEVICE = Path("/dev/nvidia0")
NVIDIA_VULKAN_ICD = Path("/usr/share/vulkan/icd.d/nvidia_icd.json")
NVIDIA_EGL_VENDOR = Path("/usr/share/glvnd/egl_vendor.d/10_nvidia.json")
X11_UNIX_DIR = Path("/tmp/.X11-unix")  # nosec B108 - standard Linux X11 socket directory

NVIDIA_ENV_DEFAULTS: dict[str, str] = {
    "VK_DRIVER_FILES": str(NVIDIA_VULKAN_ICD),
    "VK_ICD_FILENAMES": str(NVIDIA_VULKAN_ICD),
    "__EGL_VENDOR_LIBRARY_FILENAMES": str(NVIDIA_EGL_VENDOR),
    "__GLX_VENDOR_LIBRARY_NAME": "nvidia",
    "__NV_PRIME_RENDER_OFFLOAD": "1",
}
HEADLESS_SWANGLE_UNSET_VARS: tuple[str, ...] = ("DISPLAY", "XAUTHORITY", "WAYLAND_DISPLAY")

# Benign upstream warnings such as "Your GPU cannot be used for hardware rendering"
# are intentionally excluded so RTX 5060 and similar drivers do not false-fail.
FATAL_RENDERER_MARKERS: tuple[str, ...] = ("Could not start renderer",)
CONFIG_OR_LOCK_MARKERS: tuple[str, ...] = (
    "PANIC: Unknown AVD name",
    "Running multiple emulators with the same AVD",
    "cannot acquire lock",
    "failed to lock",
)

LOCAL_DISPLAY_RE = re.compile(r"^:[0-9]+(?:\.[0-9]+)?$")
XORG_DISPLAY_ARG_RE = re.compile(r"^:([0-9]+)$")
X11_SOCKET_RE = re.compile(r"^X([0-9]+)$")


@dataclass(frozen=True)
class GpuPlan:
    """Resolved GPU launch plan for the first attempt."""

    requested_gpu: str
    selected_gpu: str
    env_overrides: dict[str, str]
    allow_fallback: bool
    reason: str


@dataclass(frozen=True)
class CommandResult:
    """Bounded subprocess execution result."""

    returncode: int
    stdout: str
    stderr: str
    timed_out: bool = False


@dataclass(frozen=True)
class AttemptOutcome:
    """Outcome of a single emulator launch attempt."""

    succeeded: bool
    failure_kind: str
    detail: str
    log_path: Path
    cleanup_ok: bool = True


def run_x11_probe() -> int:
    """Probe the current DISPLAY with libX11; executed inside an isolated subprocess."""
    display = os.environ.get("DISPLAY", "")
    if not display:
        return 1
    try:
        libx11 = ctypes.CDLL("libX11.so.6")
    except OSError:
        return 1
    libx11.XOpenDisplay.argtypes = [ctypes.c_char_p]
    libx11.XOpenDisplay.restype = ctypes.c_void_p
    libx11.XCloseDisplay.argtypes = [ctypes.c_void_p]
    libx11.XCloseDisplay.restype = ctypes.c_int

    dpy = libx11.XOpenDisplay(display.encode("utf-8"))
    if not dpy:
        return 1
    libx11.XCloseDisplay(dpy)
    return 0


def has_nvidia_stack() -> bool:
    """Return True when the Linux NVIDIA device and Vulkan/EGL manifests are accessible."""
    return (
        os.access(NVIDIA_DEVICE, os.R_OK | os.W_OK)
        and NVIDIA_VULKAN_ICD.is_file()
        and NVIDIA_EGL_VENDOR.is_file()
    )


def is_local_display(display: str) -> bool:
    """Return True for local X11 DISPLAY values like :0, :1, or :1.0."""
    return bool(LOCAL_DISPLAY_RE.match(display.strip()))


def discover_unique_xorg_session(
    uid: int,
    *,
    proc_root: Path = Path("/proc"),
    x11_dir: Path = X11_UNIX_DIR,
) -> tuple[str, str | None] | None:
    """Find a unique active Xorg session owned by uid without cross-session guessing."""
    if not proc_root.is_dir() or not x11_dir.is_dir():
        return None

    xorg_processes: list[list[str]] = []
    for entry in proc_root.iterdir():
        if not entry.name.isdigit():
            continue
        try:
            if entry.stat().st_uid != uid:
                continue
            raw_cmdline = (entry / "cmdline").read_bytes()
        except OSError:
            continue
        if not raw_cmdline:
            continue
        argv = [part.decode("utf-8", "ignore") for part in raw_cmdline.split(b"\x00") if part]
        if not argv:
            continue
        if os.path.basename(argv[0]) in {"Xorg", "Xorg.wrap"}:
            xorg_processes.append(argv)

    if len(xorg_processes) != 1:
        return None

    argv = xorg_processes[0]
    auth_path: str | None = None
    explicit_display_nums: list[str] = []
    for idx, arg in enumerate(argv):
        if arg == "-auth" and idx + 1 < len(argv):
            auth_path = argv[idx + 1]
        match = XORG_DISPLAY_ARG_RE.match(arg)
        if match:
            explicit_display_nums.append(match.group(1))

    if auth_path is not None and not os.access(auth_path, os.R_OK):
        return None

    if len(explicit_display_nums) == 1:
        sock = x11_dir / f"X{explicit_display_nums[0]}"
        try:
            if stat.S_ISSOCK(sock.stat().st_mode):
                return f":{explicit_display_nums[0]}", auth_path
        except OSError:
            return None
        return None
    if len(explicit_display_nums) > 1:
        return None

    same_uid_displays: list[str] = []
    try:
        entries = sorted(x11_dir.iterdir(), key=lambda p: p.name)
    except OSError:
        return None
    for sock in entries:
        sock_match = X11_SOCKET_RE.match(sock.name)
        if not sock_match:
            continue
        try:
            st = sock.stat()
        except OSError:
            continue
        if stat.S_ISSOCK(st.st_mode) and st.st_uid == uid:
            same_uid_displays.append(sock_match.group(1))

    if len(same_uid_displays) != 1:
        return None

    return f":{same_uid_displays[0]}", auth_path


def probe_x11_display(display: str, xauthority: str | None, timeout: float = 2.0) -> bool:
    """Test X11 handshake in an isolated child process with a strict timeout."""
    env = os.environ.copy()
    env["DISPLAY"] = display
    if xauthority:
        env["XAUTHORITY"] = xauthority
    try:
        completed = subprocess.run(  # nosec B603 - fixed self-invocation without shell
            [sys.executable, str(Path(__file__).resolve()), "--probe-x11"],
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return False
    return completed.returncode == 0


def _merge_missing_env(base_env: Mapping[str, str], additions: Mapping[str, str]) -> dict[str, str]:
    """Return overrides only for keys unset or empty in base_env."""
    return {key: value for key, value in additions.items() if not base_env.get(key)}


def resolve_gpu_plan(
    requested_gpu: str,
    *,
    platform: str,
    base_env: Mapping[str, str],
) -> GpuPlan:
    """Determine which -gpu mode and child-process env overrides to use."""
    if requested_gpu == "swangle":
        return GpuPlan(
            requested_gpu="swangle",
            selected_gpu="swangle",
            env_overrides={},
            allow_fallback=False,
            reason="explicit swangle",
        )

    if requested_gpu == "host":
        overrides: dict[str, str] = {}
        reason = "explicit host"
        if platform.startswith("linux") and has_nvidia_stack():
            overrides.update(_merge_missing_env(base_env, NVIDIA_ENV_DEFAULTS))
            if not base_env.get("DISPLAY"):
                session = discover_unique_xorg_session(os.getuid())
                if session is not None:
                    display, auth_path = session
                    overrides["DISPLAY"] = display
                    if auth_path and not base_env.get("XAUTHORITY"):
                        overrides["XAUTHORITY"] = auth_path
                    reason = f"explicit host (NVIDIA + unique Xorg {display})"
                else:
                    reason = "explicit host (NVIDIA)"
            else:
                reason = f"explicit host (NVIDIA + DISPLAY={base_env['DISPLAY']})"
        return GpuPlan(
            requested_gpu="host",
            selected_gpu="host",
            env_overrides=overrides,
            allow_fallback=False,
            reason=reason,
        )

    # requested_gpu == "auto"
    if platform == "darwin":
        if machine() == "arm64":
            return GpuPlan(
                requested_gpu="auto",
                selected_gpu="host",
                env_overrides={},
                allow_fallback=True,
                reason="Apple Silicon Metal",
            )
        return GpuPlan(
            requested_gpu="auto",
            selected_gpu="swangle",
            env_overrides={},
            allow_fallback=False,
            reason="non-arm64 macOS defaults to swangle",
        )

    if not platform.startswith("linux"):
        return GpuPlan(
            requested_gpu="auto",
            selected_gpu="swangle",
            env_overrides={},
            allow_fallback=False,
            reason=f"unsupported platform {platform} for auto host GPU",
        )

    if not has_nvidia_stack():
        return GpuPlan(
            requested_gpu="auto",
            selected_gpu="swangle",
            env_overrides={},
            allow_fallback=False,
            reason="NVIDIA device or Vulkan/EGL manifest not accessible",
        )

    caller_display = base_env.get("DISPLAY", "")
    session_overrides: dict[str, str] = {}
    if caller_display:
        if not is_local_display(caller_display):
            return GpuPlan(
                requested_gpu="auto",
                selected_gpu="swangle",
                env_overrides={},
                allow_fallback=False,
                reason=f"non-local DISPLAY={caller_display!r}",
            )
        display = caller_display
        xauthority = base_env.get("XAUTHORITY") or None
        source = f"DISPLAY={display}"
    else:
        session = discover_unique_xorg_session(os.getuid())
        if session is None:
            return GpuPlan(
                requested_gpu="auto",
                selected_gpu="swangle",
                env_overrides={},
                allow_fallback=False,
                reason="DISPLAY unset and no unique same-UID Xorg session found",
            )
        display, discovered_auth = session
        xauthority = base_env.get("XAUTHORITY") or discovered_auth
        session_overrides["DISPLAY"] = display
        if discovered_auth and not base_env.get("XAUTHORITY"):
            session_overrides["XAUTHORITY"] = discovered_auth
        source = f"unique Xorg {display}"

    if not probe_x11_display(display, xauthority, timeout=2.0):
        return GpuPlan(
            requested_gpu="auto",
            selected_gpu="swangle",
            env_overrides={},
            allow_fallback=False,
            reason=f"X11 handshake failed or timed out for {display}",
        )

    overrides = dict(session_overrides)
    overrides.update(_merge_missing_env(base_env, NVIDIA_ENV_DEFAULTS))
    return GpuPlan(
        requested_gpu="auto",
        selected_gpu="host",
        env_overrides=overrides,
        allow_fallback=True,
        reason=f"NVIDIA + {source}",
    )


def build_attempt_env(
    base_env: Mapping[str, str],
    overrides: Mapping[str, str],
    *,
    platform: str,
    selected_gpu: str,
    window: int,
) -> dict[str, str]:
    """Build the child process env; scrub X11/Wayland display vars for Linux headless swangle."""
    env = dict(base_env)
    env.update(overrides)
    if platform.startswith("linux") and selected_gpu == "swangle" and window != 1:
        for key in HEADLESS_SWANGLE_UNSET_VARS:
            env.pop(key, None)
    return env


def is_port_in_use(port: int) -> bool:
    """Return True when 127.0.0.1:<port> accepts a TCP connection."""
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            return True
    except OSError:
        return False


def run_adb(adb_bin: Path, args: list[str], timeout: float) -> CommandResult:
    """Run adb with a strict timeout."""
    if timeout <= 0:
        return CommandResult(
            returncode=-1, stdout="", stderr="timeout budget exhausted", timed_out=True
        )
    try:
        completed = subprocess.run(  # nosec B603 - fixed adb binary without shell
            [str(adb_bin), *args],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        return CommandResult(
            returncode=completed.returncode,
            stdout=completed.stdout,
            stderr=completed.stderr,
        )
    except subprocess.TimeoutExpired as exc:
        stdout = (
            exc.stdout.decode("utf-8", "replace")
            if isinstance(exc.stdout, bytes)
            else (exc.stdout or "")
        )
        stderr = (
            exc.stderr.decode("utf-8", "replace")
            if isinstance(exc.stderr, bytes)
            else (exc.stderr or "")
        )
        return CommandResult(returncode=-1, stdout=stdout, stderr=stderr, timed_out=True)
    except OSError as exc:
        return CommandResult(returncode=-1, stdout="", stderr=str(exc))


def adb_device_states(adb_bin: Path, timeout: float) -> dict[str, str]:
    """Parse `adb devices` into {serial: state}."""
    res = run_adb(adb_bin, ["devices"], timeout=timeout)
    if res.returncode != 0:
        return {}
    states: dict[str, str] = {}
    for line in res.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2:
            states[parts[0]] = parts[1]
    return states


def get_emulator_avd_name(adb_bin: Path, serial: str, timeout: float) -> str | None:
    """Query the AVD name via `adb -s <serial> emu avd name`."""
    res = run_adb(adb_bin, ["-s", serial, "emu", "avd", "name"], timeout=timeout)
    if res.returncode != 0:
        return None
    for raw_line in res.stdout.splitlines():
        line = raw_line.replace("\r", "").strip()
        if not line or line == "OK":
            continue
        if line.startswith("KO:"):
            return None
        return line
    return None


def is_device_boot_ready(adb_bin: Path, serial: str, deadline: float) -> bool:
    """Verify boot_completed, unlocked user 0, and PackageManager responsiveness."""
    checks: list[tuple[list[str], str]] = [
        (["-s", serial, "shell", "getprop", "sys.boot_completed"], "exact_1"),
        (["-s", serial, "shell", "am", "get-started-user-state", "0"], "exact_unlocked"),
        (["-s", serial, "shell", "pm", "path", "android"], "has_package"),
    ]
    for args, mode in checks:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        res = run_adb(adb_bin, args, timeout=min(10.0, remaining))
        if res.returncode != 0:
            return False
        out = res.stdout.replace("\r", "").strip()
        if mode == "exact_1" and out != "1":
            return False
        if mode == "exact_unlocked" and out != "RUNNING_UNLOCKED":
            return False
        if mode == "has_package" and "package:" not in out:
            return False
    return True


def list_avds(emulator_bin: Path, timeout: float = 15.0) -> set[str] | None:
    """List configured AVD names using `emulator -list-avds`."""
    try:
        completed = subprocess.run(  # nosec B603 - fixed emulator binary without shell
            [str(emulator_bin), "-list-avds"],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if completed.returncode != 0:
        return None
    return {line.strip() for line in completed.stdout.splitlines() if line.strip()}


def classify_log_failure(log_text: str) -> tuple[str, str] | None:
    """Inspect emulator log text for immediate config/lock or fatal renderer errors."""
    for marker in CONFIG_OR_LOCK_MARKERS:
        if marker in log_text:
            return ("config_or_lock", f"emulator reported '{marker}'")
    for marker in FATAL_RENDERER_MARKERS:
        if marker in log_text:
            return ("renderer", f"emulator reported '{marker}'")
    return None


def is_process_group_alive(pgid: int) -> bool:
    """Return True if any process remains in the given POSIX process group."""
    if os.name != "posix":
        return False
    try:
        os.killpg(pgid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def terminate_process_group(proc: subprocess.Popen[bytes], port: int) -> bool:
    """Terminate the launched emulator process group and verify ports are released."""
    pgid = proc.pid
    if proc.poll() is None:
        with suppress(OSError):
            if os.name == "posix":
                os.killpg(pgid, signal.SIGTERM)
            else:
                proc.terminate()
        term_deadline = time.monotonic() + 5.0
        while time.monotonic() < term_deadline:
            if proc.poll() is not None and not is_process_group_alive(pgid):
                break
            time.sleep(0.2)

    if proc.poll() is None or is_process_group_alive(pgid):
        with suppress(OSError):
            if os.name == "posix":
                os.killpg(pgid, signal.SIGKILL)
            else:
                proc.kill()

    if proc.poll() is None:
        with suppress(subprocess.TimeoutExpired):
            proc.wait(timeout=3.0)
    else:
        with suppress(subprocess.SubprocessError):
            proc.wait(timeout=1.0)

    release_deadline = time.monotonic() + 5.0
    while time.monotonic() < release_deadline:
        if (
            not is_process_group_alive(pgid)
            and not is_port_in_use(port)
            and not is_port_in_use(port + 1)
        ):
            return True
        time.sleep(0.2)

    return (
        not is_process_group_alive(pgid)
        and not is_port_in_use(port)
        and not is_port_in_use(port + 1)
    )


def _read_text_lossy(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def _dismiss_keyguard_best_effort(adb_bin: Path, serial: str) -> None:
    run_adb(adb_bin, ["-s", serial, "shell", "wm", "dismiss-keyguard"], timeout=10.0)
    run_adb(adb_bin, ["-s", serial, "shell", "input", "keyevent", "82"], timeout=10.0)


def launch_and_wait_attempt(
    *,
    emulator_bin: Path,
    adb_bin: Path,
    avd: str,
    port: int,
    cores: int,
    window: int,
    selected_gpu: str,
    requested_gpu: str,
    reason: str,
    attempt_env: Mapping[str, str],
    timeout: float,
    log_path: Path,
) -> AttemptOutcome:
    """Spawn one emulator attempt in its own process group and wait with monotonic deadline."""
    serial = f"emulator-{port}"
    cmd = [
        str(emulator_bin),
        "-avd",
        avd,
        "-port",
        str(port),
        "-cores",
        str(cores),
        "-gpu",
        selected_gpu,
        "-no-snapshot",
        "-no-boot-anim",
        "-no-metrics",
    ]
    if window != 1:
        cmd.append("-no-window")

    print(
        f"Starting AVD {avd} on {serial} "
        f"(requested_gpu={requested_gpu}, gpu={selected_gpu}, window={window}, "
        f"reason={reason}, log={log_path})...",
        flush=True,
    )

    log_path.parent.mkdir(parents=True, exist_ok=True)
    with log_path.open("wb") as log_fp:
        proc = subprocess.Popen(  # nosec B603 - fixed emulator binary without shell
            cmd,
            stdin=subprocess.DEVNULL,
            stdout=log_fp,
            stderr=subprocess.STDOUT,
            close_fds=True,
            start_new_session=True,
            env=dict(attempt_env),
        )

    deadline = time.monotonic() + timeout
    while True:
        log_text = _read_text_lossy(log_path)
        classified = classify_log_failure(log_text)
        if classified is not None:
            kind, detail = classified
            cleanup_ok = terminate_process_group(proc, port)
            return AttemptOutcome(
                succeeded=False,
                failure_kind=kind,
                detail=detail,
                log_path=log_path,
                cleanup_ok=cleanup_ok,
            )

        rc = proc.poll()
        if rc is not None:
            final_text = _read_text_lossy(log_path)
            classified_final = classify_log_failure(final_text)
            if classified_final is not None:
                kind, detail = classified_final
            else:
                kind = "process_exited"
                detail = f"emulator exited with code {rc}"
            cleanup_ok = terminate_process_group(proc, port)
            return AttemptOutcome(
                succeeded=False,
                failure_kind=kind,
                detail=detail,
                log_path=log_path,
                cleanup_ok=cleanup_ok,
            )

        if is_device_boot_ready(adb_bin, serial, deadline):
            _dismiss_keyguard_best_effort(adb_bin, serial)
            print(
                f"Emulator ready: {serial} (avd={avd}, gpu={selected_gpu}, log={log_path})",
                flush=True,
            )
            return AttemptOutcome(
                succeeded=True,
                failure_kind="",
                detail="ready",
                log_path=log_path,
            )

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            final_text = _read_text_lossy(log_path)
            classified_timeout = classify_log_failure(final_text)
            detail = (
                classified_timeout[1]
                if classified_timeout is not None
                else f"timed out after {int(timeout)}s waiting for boot readiness"
            )
            cleanup_ok = terminate_process_group(proc, port)
            return AttemptOutcome(
                succeeded=False,
                failure_kind="timeout",
                detail=detail,
                log_path=log_path,
                cleanup_ok=cleanup_ok,
            )

        time.sleep(min(1.5, remaining))


def handle_existing_instance(
    *,
    adb_bin: Path,
    serial: str,
    avd: str,
    requested_gpu: str,
    timeout: float,
) -> int | None:
    """Reuse an already-registered emulator on <serial> if it matches <avd> and becomes ready."""
    states = adb_device_states(adb_bin, timeout=min(10.0, timeout))
    if serial not in states:
        return None

    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            print(
                f"Existing emulator {serial} did not become ready within {int(timeout)}s.",
                file=sys.stderr,
            )
            return 1

        states = adb_device_states(adb_bin, timeout=min(10.0, remaining))
        state = states.get(serial)
        if state is None:
            print(f"Existing emulator {serial} disappeared before becoming ready.", file=sys.stderr)
            return 1

        if state == "device":
            actual_avd = get_emulator_avd_name(adb_bin, serial, timeout=min(10.0, remaining))
            if actual_avd is None:
                print(
                    f"Could not verify AVD name of running emulator {serial}; "
                    f"stop it first with: {adb_bin} -s {serial} emu kill",
                    file=sys.stderr,
                )
                return 1
            if actual_avd != avd:
                print(
                    f"{serial} is already running AVD '{actual_avd}', expected '{avd}'. "
                    f"Stop it first with: {adb_bin} -s {serial} emu kill",
                    file=sys.stderr,
                )
                return 1

            if is_device_boot_ready(adb_bin, serial, deadline):
                _dismiss_keyguard_best_effort(adb_bin, serial)
                print(
                    f"Reusing running emulator {serial} (avd={avd}); "
                    f"requested gpu={requested_gpu} was not applied (current GPU mode unverified). "
                    f"To stop only this instance: {adb_bin} -s {serial} emu kill",
                    flush=True,
                )
                return 0

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            print(
                f"Existing emulator {serial} did not finish booting within {int(timeout)}s.",
                file=sys.stderr,
            )
            return 1
        time.sleep(min(1.5, remaining))


def _make_log_path(log_dir: Path, avd: str, gpu: str, attempt: int) -> Path:
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    pid = os.getpid()
    return log_dir / f"wildstring-emu-{avd}-{stamp}-{pid}-try{attempt}-{gpu}.log"


def is_executable_file(path: Path) -> bool:
    """Return True when path is an existing executable file."""
    return path.is_file() and os.access(path, os.X_OK)


def run_launcher(args: argparse.Namespace) -> int:
    """Validate inputs, reuse or launch emulator, and handle bounded fallback."""
    if not args.sdk_dir or not args.avd or args.port is None:
        print("--sdk-dir, --avd, and --port are required", file=sys.stderr)
        return 2

    if args.port < 1024 or args.port > 65534 or args.port % 2 != 0:
        print(f"--port must be an even port in [1024, 65534], got {args.port}", file=sys.stderr)
        return 2

    if args.cores < 1 or args.timeout < 1:
        print("--cores and --timeout must be >= 1", file=sys.stderr)
        return 2

    sdk_dir = Path(args.sdk_dir)
    emulator_bin = sdk_dir / "emulator" / "emulator"
    adb_bin = sdk_dir / "platform-tools" / "adb"
    if not is_executable_file(emulator_bin):
        print(
            f"Android emulator not found under ANDROID_SDK_DIR (got '{sdk_dir}')", file=sys.stderr
        )
        return 1
    if not is_executable_file(adb_bin):
        print(f"adb not found under ANDROID_SDK_DIR (got '{sdk_dir}')", file=sys.stderr)
        return 1

    start_res = run_adb(adb_bin, ["start-server"], timeout=15.0)
    if start_res.returncode != 0:
        print(f"adb start-server failed: {start_res.stderr.strip()}", file=sys.stderr)
        return 1

    serial = f"emulator-{args.port}"
    reuse_rc = handle_existing_instance(
        adb_bin=adb_bin,
        serial=serial,
        avd=args.avd,
        requested_gpu=args.gpu,
        timeout=float(args.timeout),
    )
    if reuse_rc is not None:
        return reuse_rc

    if is_port_in_use(args.port) or is_port_in_use(args.port + 1):
        print(
            f"Port {args.port} or {args.port + 1} is already in use, cannot start {serial}.",
            file=sys.stderr,
        )
        return 1

    available_avds = list_avds(emulator_bin)
    if available_avds is not None and args.avd not in available_avds:
        listed = ", ".join(sorted(available_avds)) or "<none>"
        print(f"AVD '{args.avd}' not found (available: {listed}).", file=sys.stderr)
        return 1

    base_env = os.environ.copy()
    plan = resolve_gpu_plan(args.gpu, platform=sys.platform, base_env=base_env)
    attempt1_env = build_attempt_env(
        base_env,
        plan.env_overrides,
        platform=sys.platform,
        selected_gpu=plan.selected_gpu,
        window=int(args.window),
    )

    log1 = _make_log_path(args.log_dir, args.avd, plan.selected_gpu, attempt=1)
    outcome1 = launch_and_wait_attempt(
        emulator_bin=emulator_bin,
        adb_bin=adb_bin,
        avd=args.avd,
        port=args.port,
        cores=args.cores,
        window=int(args.window),
        selected_gpu=plan.selected_gpu,
        requested_gpu=args.gpu,
        reason=plan.reason,
        attempt_env=attempt1_env,
        timeout=float(args.timeout),
        log_path=log1,
    )
    if outcome1.succeeded:
        return 0

    if not outcome1.cleanup_ok:
        print(
            f"Emulator attempt ({plan.selected_gpu}) failed ({outcome1.detail}) and failed to release "
            f"process group or ports {args.port}/{args.port + 1}; aborting retry. Log: {outcome1.log_path}",
            file=sys.stderr,
        )
        return 1

    if not plan.allow_fallback or outcome1.failure_kind == "config_or_lock":
        print(
            f"AVD {args.avd} failed to start with -gpu {plan.selected_gpu} ({outcome1.detail}). "
            f"See log: {outcome1.log_path}",
            file=sys.stderr,
        )
        return 1

    print(
        f"Warning: {plan.selected_gpu} attempt failed ({outcome1.detail}); "
        f"retrying once with -gpu swangle. First attempt log: {outcome1.log_path}",
        file=sys.stderr,
        flush=True,
    )
    log2 = _make_log_path(args.log_dir, args.avd, "swangle", attempt=2)
    attempt2_env = build_attempt_env(
        base_env,
        {},
        platform=sys.platform,
        selected_gpu="swangle",
        window=int(args.window),
    )
    outcome2 = launch_and_wait_attempt(
        emulator_bin=emulator_bin,
        adb_bin=adb_bin,
        avd=args.avd,
        port=args.port,
        cores=args.cores,
        window=int(args.window),
        selected_gpu="swangle",
        requested_gpu=args.gpu,
        reason=f"fallback after {plan.selected_gpu} failure ({outcome1.detail})",
        attempt_env=attempt2_env,
        timeout=float(args.timeout),
        log_path=log2,
    )
    if outcome2.succeeded:
        return 0

    print(
        f"AVD {args.avd} failed even after fallback to -gpu swangle ({outcome2.detail}). "
        f"Logs: first={outcome1.log_path}, fallback={outcome2.log_path}",
        file=sys.stderr,
    )
    return 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--probe-x11", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--sdk-dir", help="Android SDK root directory")
    parser.add_argument("--avd", help="Target AVD name")
    parser.add_argument("--port", type=int, help="Emulator console port (even, >=1024)")
    parser.add_argument("--gpu", choices=("auto", "host", "swangle"), default="auto")
    parser.add_argument("--window", choices=("0", "1"), default="0")
    parser.add_argument("--cores", type=int, default=4)
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--log-dir", type=Path, default=Path(tempfile.gettempdir()))
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.probe_x11:
        return run_x11_probe()
    return run_launcher(args)


if __name__ == "__main__":
    raise SystemExit(main())
