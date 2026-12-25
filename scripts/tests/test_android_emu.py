"""Unit tests for the cross-platform Android emulator launcher."""

from __future__ import annotations

import argparse
import os
import socket
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

import pytest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import android_emu  # noqa: E402


def _make_fake_sdk(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    sdk_dir = tmp_path / "sdk"
    emu_bin = sdk_dir / "emulator" / "emulator"
    adb_bin = sdk_dir / "platform-tools" / "adb"
    emu_bin.parent.mkdir(parents=True)
    adb_bin.parent.mkdir(parents=True)
    emu_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    adb_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    emu_bin.chmod(0o755)
    adb_bin.chmod(0o755)
    # Container test /tmp mounts can be noexec, so inspect mode bits directly for fake binaries.
    monkeypatch.setattr(
        android_emu,
        "is_executable_file",
        lambda path: path.is_file() and bool(path.stat().st_mode & 0o111),
    )
    return sdk_dir


def _make_args(
    sdk_dir: Path,
    log_dir: Path,
    *,
    avd: str = "wildstring-phone",
    port: int = 5566,
    gpu: str = "auto",
    window: str = "0",
    cores: int = 4,
    timeout: int = 30,
) -> argparse.Namespace:
    return argparse.Namespace(
        probe_x11=False,
        sdk_dir=str(sdk_dir),
        avd=avd,
        port=port,
        gpu=gpu,
        window=window,
        cores=cores,
        timeout=timeout,
        log_dir=log_dir,
    )


def _create_fake_xorg(
    tmp_path: Path,
    *,
    pid: int = 3703,
    uid_dir_name: str | None = None,
    argv: list[str] | None = None,
    sockets: tuple[str, ...] = ("X1",),
) -> tuple[Path, Path, Path]:
    proc_root = tmp_path / "proc"
    pdir = proc_root / (uid_dir_name or str(pid))
    pdir.mkdir(parents=True)
    auth_file = tmp_path / "Xauthority"
    auth_file.write_text("cookie", encoding="utf-8")
    cmd_args = argv or ["/usr/lib/xorg/Xorg", "vt2", "-displayfd", "3", "-auth", str(auth_file)]
    (pdir / "cmdline").write_bytes(b"\x00".join(a.encode("utf-8") for a in cmd_args) + b"\x00")

    x11_dir = tmp_path / "x11"
    x11_dir.mkdir(parents=True)
    # macOS pytest temporary paths can exceed the Unix socket address limit.
    with pytest.MonkeyPatch.context() as monkeypatch:
        monkeypatch.chdir(x11_dir)
        for sock_name in sockets:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
                sock.bind(sock_name)
    return proc_root, x11_dir, auth_file


def test_linux_auto_caller_display_and_nvidia_respects_overrides(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: True)
    seen_probe: list[tuple[str, str | None]] = []

    def fake_probe(display: str, xauthority: str | None, timeout: float = 2.0) -> bool:
        seen_probe.append((display, xauthority))
        return True

    monkeypatch.setattr(android_emu, "probe_x11_display", fake_probe)

    plan = android_emu.resolve_gpu_plan(
        "auto",
        platform="linux",
        base_env={
            "DISPLAY": ":2",
            "XAUTHORITY": "/tmp/custom-auth",
            "VK_DRIVER_FILES": "/custom/nvidia_icd.json",
        },
    )

    assert plan.selected_gpu == "host"
    assert plan.allow_fallback is True
    assert seen_probe == [(":2", "/tmp/custom-auth")]
    assert "DISPLAY" not in plan.env_overrides
    assert "VK_DRIVER_FILES" not in plan.env_overrides
    assert plan.env_overrides["__GLX_VENDOR_LIBRARY_NAME"] == "nvidia"
    assert plan.env_overrides["__NV_PRIME_RENDER_OFFLOAD"] == "1"


def test_linux_auto_unset_display_uses_unique_same_uid_xorg_session(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    proc_root, x11_dir, auth_file = _create_fake_xorg(tmp_path)
    session = android_emu.discover_unique_xorg_session(
        os.getuid(),
        proc_root=proc_root,
        x11_dir=x11_dir,
    )
    assert session == (":1", str(auth_file))

    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: True)
    monkeypatch.setattr(android_emu, "discover_unique_xorg_session", lambda _uid: session)
    seen_probe: list[tuple[str, str | None]] = []
    monkeypatch.setattr(
        android_emu,
        "probe_x11_display",
        lambda d, a, timeout=2.0: seen_probe.append((d, a)) or True,
    )

    plan = android_emu.resolve_gpu_plan("auto", platform="linux", base_env={})

    assert plan.selected_gpu == "host"
    assert plan.allow_fallback is True
    assert seen_probe == [(":1", str(auth_file))]
    assert plan.env_overrides["DISPLAY"] == ":1"
    assert plan.env_overrides["XAUTHORITY"] == str(auth_file)
    assert plan.env_overrides["VK_DRIVER_FILES"] == str(android_emu.NVIDIA_VULKAN_ICD)


def test_discover_unique_xorg_rejects_ambiguous_or_unreadable_sessions(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    uid = os.getuid()
    # Zero Xorg processes
    empty_proc = tmp_path / "empty_proc"
    empty_proc.mkdir()
    x11_dir = tmp_path / "empty_x11"
    x11_dir.mkdir()
    assert (
        android_emu.discover_unique_xorg_session(uid, proc_root=empty_proc, x11_dir=x11_dir) is None
    )

    # Multiple sockets without explicit :N in Xorg cmdline -> rejected
    proc_root, multi_x11, _ = _create_fake_xorg(tmp_path / "multi_sock", sockets=("X0", "X1"))
    assert (
        android_emu.discover_unique_xorg_session(uid, proc_root=proc_root, x11_dir=multi_x11)
        is None
    )

    # Two Xorg processes -> rejected
    proc_root2, x11_dir2, auth2 = _create_fake_xorg(
        tmp_path / "two_xorg", pid=1001, sockets=("X1",)
    )
    second = proc_root2 / "1002"
    second.mkdir()
    (second / "cmdline").write_bytes(
        b"/usr/lib/xorg/Xorg\x00-auth\x00" + str(auth2).encode() + b"\x00"
    )
    assert (
        android_emu.discover_unique_xorg_session(uid, proc_root=proc_root2, x11_dir=x11_dir2)
        is None
    )

    # Unreadable -auth -> rejected
    proc_root3, x11_dir3, _ = _create_fake_xorg(
        tmp_path / "bad_auth",
        argv=["/usr/lib/xorg/Xorg", "-auth", str(tmp_path / "missing-auth")],
    )
    assert (
        android_emu.discover_unique_xorg_session(uid, proc_root=proc_root3, x11_dir=x11_dir3)
        is None
    )

    # auto resolves to swangle when discovery returns None
    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: True)
    monkeypatch.setattr(android_emu, "discover_unique_xorg_session", lambda _uid: None)
    plan = android_emu.resolve_gpu_plan("auto", platform="linux", base_env={})
    assert plan.selected_gpu == "swangle"
    assert plan.allow_fallback is False


def test_linux_auto_x11_probe_timeout_falls_back_to_swangle(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def raise_timeout(*_args: Any, **_kwargs: Any) -> Any:
        raise subprocess.TimeoutExpired(cmd=["python3"], timeout=2.0)

    monkeypatch.setattr(android_emu.subprocess, "run", raise_timeout)
    assert android_emu.probe_x11_display(":1", None, timeout=2.0) is False

    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: True)
    monkeypatch.setattr(android_emu, "probe_x11_display", lambda *_a, **_kw: False)
    plan = android_emu.resolve_gpu_plan("auto", platform="linux", base_env={"DISPLAY": ":1"})
    assert plan.selected_gpu == "swangle"
    assert plan.allow_fallback is False
    assert "handshake" in plan.reason


def test_linux_auto_missing_nvidia_or_non_local_display(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: False)
    no_nv = android_emu.resolve_gpu_plan("auto", platform="linux", base_env={"DISPLAY": ":1"})
    assert no_nv.selected_gpu == "swangle"
    assert no_nv.allow_fallback is False

    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: True)
    remote = android_emu.resolve_gpu_plan(
        "auto", platform="linux", base_env={"DISPLAY": "localhost:10.0"}
    )
    assert remote.selected_gpu == "swangle"
    assert remote.allow_fallback is False
    assert "non-local" in remote.reason


@pytest.mark.parametrize(
    ("architecture", "requested", "selected", "fallback"),
    [
        ("arm64", "auto", "host", True),
        ("x86_64", "auto", "swangle", False),
        ("arm64", "host", "host", False),
        ("arm64", "swangle", "swangle", False),
    ],
)
def test_macos_gpu_plan(
    monkeypatch: pytest.MonkeyPatch,
    architecture: str,
    requested: str,
    selected: str,
    fallback: bool,
) -> None:
    monkeypatch.setattr(android_emu, "machine", lambda: architecture)

    plan = android_emu.resolve_gpu_plan(requested, platform="darwin", base_env={})

    assert plan.selected_gpu == selected
    assert plan.allow_fallback is fallback
    assert plan.env_overrides == {}


def test_explicit_swangle_and_linux_host(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(android_emu, "has_nvidia_stack", lambda: True)
    sw = android_emu.resolve_gpu_plan("swangle", platform="linux", base_env={"DISPLAY": ":1"})
    assert sw.selected_gpu == "swangle"
    assert sw.allow_fallback is False
    assert sw.env_overrides == {}

    host = android_emu.resolve_gpu_plan("host", platform="linux", base_env={"DISPLAY": ":1"})
    assert host.selected_gpu == "host"
    assert host.allow_fallback is False
    assert host.env_overrides["__GLX_VENDOR_LIBRARY_NAME"] == "nvidia"
    assert "DISPLAY" not in host.env_overrides


def test_is_device_boot_ready_requires_all_three_checks_and_bounds_deadline(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    calls: list[list[str]] = []

    def make_runner(responses: dict[str, tuple[int, str]]):
        def fake_run(_adb_bin: Path, args: list[str], timeout: float) -> android_emu.CommandResult:
            assert timeout > 0
            calls.append(args)
            key = " ".join(args[3:])
            rc, out = responses[key]
            return android_emu.CommandResult(returncode=rc, stdout=out, stderr="")

        return fake_run

    # Only boot_completed != 1 -> stops at first check
    calls.clear()
    monkeypatch.setattr(
        android_emu,
        "run_adb",
        make_runner({"getprop sys.boot_completed": (0, "0\n")}),
    )
    assert (
        android_emu.is_device_boot_ready(Path("adb"), "emulator-5566", time.monotonic() + 30)
        is False
    )
    assert len(calls) == 1

    # User not RUNNING_UNLOCKED -> stops at second check
    calls.clear()
    monkeypatch.setattr(
        android_emu,
        "run_adb",
        make_runner(
            {
                "getprop sys.boot_completed": (0, "1\r\n"),
                "am get-started-user-state 0": (0, "LOCKED\r\n"),
            }
        ),
    )
    assert (
        android_emu.is_device_boot_ready(Path("adb"), "emulator-5566", time.monotonic() + 30)
        is False
    )
    assert len(calls) == 2

    # pm path fails -> False
    calls.clear()
    monkeypatch.setattr(
        android_emu,
        "run_adb",
        make_runner(
            {
                "getprop sys.boot_completed": (0, "1\n"),
                "am get-started-user-state 0": (0, "RUNNING_UNLOCKED\n"),
                "pm path android": (1, ""),
            }
        ),
    )
    assert (
        android_emu.is_device_boot_ready(Path("adb"), "emulator-5566", time.monotonic() + 30)
        is False
    )
    assert len(calls) == 3

    # All three pass -> True
    calls.clear()
    monkeypatch.setattr(
        android_emu,
        "run_adb",
        make_runner(
            {
                "getprop sys.boot_completed": (0, "1\n"),
                "am get-started-user-state 0": (0, "RUNNING_UNLOCKED\n"),
                "pm path android": (0, "package:/system/framework/framework-res.apk\n"),
            }
        ),
    )
    assert (
        android_emu.is_device_boot_ready(Path("adb"), "emulator-5566", time.monotonic() + 30)
        is True
    )

    # Exhausted deadline -> does not invoke adb
    calls.clear()
    assert (
        android_emu.is_device_boot_ready(Path("adb"), "emulator-5566", time.monotonic() - 1.0)
        is False
    )
    assert calls == []


def test_renderer_fast_fail_cleans_process_group_and_falls_back_once(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    sdk_dir = _make_fake_sdk(tmp_path, monkeypatch)
    log_dir = tmp_path / "logs"

    monkeypatch.setenv("PATH", "/usr/bin")
    monkeypatch.setenv("DISPLAY", ":99")
    monkeypatch.setenv("XAUTHORITY", "/tmp/stale-auth")
    monkeypatch.delenv("__NV_PRIME_RENDER_OFFLOAD", raising=False)
    monkeypatch.setattr(android_emu.sys, "platform", "linux")

    monkeypatch.setattr(
        android_emu,
        "run_adb",
        lambda _adb, args, timeout: android_emu.CommandResult(0, "List of devices attached\n", ""),
    )
    monkeypatch.setattr(android_emu, "is_port_in_use", lambda _port: False)
    monkeypatch.setattr(android_emu, "list_avds", lambda _emu: {"wildstring-phone"})
    monkeypatch.setattr(
        android_emu,
        "resolve_gpu_plan",
        lambda req, **_kw: android_emu.GpuPlan(
            requested_gpu=req,
            selected_gpu="host",
            env_overrides={"DISPLAY": ":1", "__NV_PRIME_RENDER_OFFLOAD": "1"},
            allow_fallback=True,
            reason="NVIDIA + unique Xorg :1",
        ),
    )

    spawned: list[dict[str, Any]] = []
    ready_calls = 0

    class FakePopen:
        def __init__(self, cmd: list[str], **kwargs: Any) -> None:
            self.pid = 40000 + len(spawned)
            self.cmd = cmd
            self.env = kwargs["env"]
            stdout_fp = kwargs["stdout"]
            attempt_idx = len(spawned) + 1
            spawned.append({"cmd": cmd, "env": dict(self.env), "pid": self.pid})
            if attempt_idx == 1:
                stdout_fp.write(b"ERROR        | Could not start renderer! (Error: -2)\n")
            else:
                stdout_fp.write(b"INFO         | booted fine\n")
            stdout_fp.flush()

        def poll(self) -> int | None:
            return None

    def fake_boot_ready(_adb: Path, _serial: str, _deadline: float) -> bool:
        nonlocal ready_calls
        ready_calls += 1
        return len(spawned) == 2

    terminated_pids: list[int] = []
    monkeypatch.setattr(android_emu.subprocess, "Popen", FakePopen)
    monkeypatch.setattr(
        android_emu,
        "terminate_process_group",
        lambda proc, _port: terminated_pids.append(proc.pid) or True,
    )
    monkeypatch.setattr(android_emu, "is_device_boot_ready", fake_boot_ready)

    rc = android_emu.run_launcher(_make_args(sdk_dir, log_dir, gpu="auto"))
    assert rc == 0
    assert len(spawned) == 2
    assert spawned[0]["cmd"][spawned[0]["cmd"].index("-gpu") + 1] == "host"
    assert spawned[0]["env"].get("DISPLAY") == ":1"
    assert spawned[1]["cmd"][spawned[1]["cmd"].index("-gpu") + 1] == "swangle"
    assert "DISPLAY" not in spawned[1]["env"]
    assert "XAUTHORITY" not in spawned[1]["env"]
    assert "__NV_PRIME_RENDER_OFFLOAD" not in spawned[1]["env"]
    assert terminated_pids == [40000]
    assert len(list(log_dir.glob("*.log"))) == 2
    captured = capsys.readouterr()
    assert "retrying once with -gpu swangle" in captured.err


def test_known_gpu_warning_does_not_trigger_fast_fail() -> None:
    log_sample = (
        "INFO | Graphics backend: gfxstream\n"
        "ERROR | Your GPU cannot be used for hardware rendering. Consider using software rendering.\n"
        "INFO | Found physical GPU 'NVIDIA GeForce RTX 5060 Laptop GPU'\n"
    )
    assert android_emu.classify_log_failure(log_sample) is None
    assert android_emu.classify_log_failure("ERROR | Failed to get EGL display.\n") is None


def test_config_or_lock_error_fails_without_fallback(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    sdk_dir = _make_fake_sdk(tmp_path, monkeypatch)
    log_dir = tmp_path / "logs"

    monkeypatch.setattr(
        android_emu,
        "run_adb",
        lambda _adb, _args, timeout: android_emu.CommandResult(0, "List of devices attached\n", ""),
    )
    monkeypatch.setattr(android_emu, "is_port_in_use", lambda _port: False)
    monkeypatch.setattr(android_emu, "list_avds", lambda _emu: {"wildstring-phone"})
    monkeypatch.setattr(
        android_emu,
        "resolve_gpu_plan",
        lambda req, **_kw: android_emu.GpuPlan(
            requested_gpu=req,
            selected_gpu="host",
            env_overrides={},
            allow_fallback=True,
            reason="NVIDIA",
        ),
    )

    spawn_count = 0

    class FakeLockFailPopen:
        def __init__(self, _cmd: list[str], **kwargs: Any) -> None:
            nonlocal spawn_count
            spawn_count += 1
            self.pid = 41000
            kwargs["stdout"].write(b"ERROR | Running multiple emulators with the same AVD\n")
            kwargs["stdout"].flush()

        def poll(self) -> int:
            return 1

    monkeypatch.setattr(android_emu.subprocess, "Popen", FakeLockFailPopen)
    monkeypatch.setattr(android_emu, "terminate_process_group", lambda _p, _port: True)

    rc = android_emu.run_launcher(_make_args(sdk_dir, log_dir, gpu="auto"))
    assert rc == 1
    assert spawn_count == 1


def test_occupied_port_after_cleanup_aborts_without_retrying_swangle(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    sdk_dir = _make_fake_sdk(tmp_path, monkeypatch)
    log_dir = tmp_path / "logs"

    monkeypatch.setattr(
        android_emu,
        "run_adb",
        lambda _adb, _args, timeout: android_emu.CommandResult(0, "List of devices attached\n", ""),
    )
    monkeypatch.setattr(android_emu, "is_port_in_use", lambda _port: False)
    monkeypatch.setattr(android_emu, "list_avds", lambda _emu: {"wildstring-phone"})
    monkeypatch.setattr(
        android_emu,
        "resolve_gpu_plan",
        lambda req, **_kw: android_emu.GpuPlan(
            requested_gpu=req,
            selected_gpu="host",
            env_overrides={},
            allow_fallback=True,
            reason="NVIDIA",
        ),
    )

    spawn_count = 0

    class FakeRendererFailPopen:
        def __init__(self, _cmd: list[str], **kwargs: Any) -> None:
            nonlocal spawn_count
            spawn_count += 1
            self.pid = 42000
            kwargs["stdout"].write(b"ERROR | Could not start renderer! (Error: -2)\n")
            kwargs["stdout"].flush()

        def poll(self) -> int | None:
            return None

    monkeypatch.setattr(android_emu.subprocess, "Popen", FakeRendererFailPopen)
    monkeypatch.setattr(android_emu, "terminate_process_group", lambda _p, _port: False)

    rc = android_emu.run_launcher(_make_args(sdk_dir, log_dir, gpu="auto"))
    assert rc == 1
    assert spawn_count == 1
    assert "aborting retry" in capsys.readouterr().err


def test_existing_instance_reuse_mismatch_and_port_conflict(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    sdk_dir = _make_fake_sdk(tmp_path, monkeypatch)
    log_dir = tmp_path / "logs"

    monkeypatch.setattr(
        android_emu.subprocess,
        "Popen",
        lambda *_a, **_kw: pytest.fail(
            "Popen must not run when reusing or rejecting existing instance"
        ),
    )

    # 1. Matching AVD -> reuses and warns GPU request not applied
    monkeypatch.setattr(
        android_emu,
        "run_adb",
        lambda _adb, _args, timeout: android_emu.CommandResult(
            0, "List of devices attached\nemulator-5566\tdevice\n", ""
        ),
    )
    monkeypatch.setattr(android_emu, "get_emulator_avd_name", lambda *_a, **_kw: "wildstring-phone")
    monkeypatch.setattr(android_emu, "is_device_boot_ready", lambda *_a, **_kw: True)
    assert android_emu.run_launcher(_make_args(sdk_dir, log_dir, gpu="swangle")) == 0
    out = capsys.readouterr().out
    assert "Reusing running emulator emulator-5566" in out
    assert "was not applied" in out
    assert "emu kill" in out

    # 2. Mismatched AVD -> errors
    monkeypatch.setattr(android_emu, "get_emulator_avd_name", lambda *_a, **_kw: "wildstring-pad")
    assert android_emu.run_launcher(_make_args(sdk_dir, log_dir, avd="wildstring-phone")) == 1
    err = capsys.readouterr().err
    assert "wildstring-pad" in err

    # 3. Unverifiable AVD name -> errors
    monkeypatch.setattr(android_emu, "get_emulator_avd_name", lambda *_a, **_kw: None)
    assert android_emu.run_launcher(_make_args(sdk_dir, log_dir, avd="wildstring-phone")) == 1
    assert "Could not verify AVD name" in capsys.readouterr().err

    # 4. Port occupied without adb entry -> errors
    monkeypatch.setattr(
        android_emu,
        "run_adb",
        lambda _adb, _args, timeout: android_emu.CommandResult(0, "List of devices attached\n", ""),
    )
    monkeypatch.setattr(android_emu, "is_port_in_use", lambda p: p == 5567)
    assert android_emu.run_launcher(_make_args(sdk_dir, log_dir, port=5566)) == 1
    assert "already in use" in capsys.readouterr().err


def test_missing_avd_in_list_avds_fails_before_spawn(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    sdk_dir = _make_fake_sdk(tmp_path, monkeypatch)
    log_dir = tmp_path / "logs"

    monkeypatch.setattr(
        android_emu,
        "run_adb",
        lambda _adb, _args, timeout: android_emu.CommandResult(0, "List of devices attached\n", ""),
    )
    monkeypatch.setattr(android_emu, "is_port_in_use", lambda _port: False)
    monkeypatch.setattr(android_emu, "list_avds", lambda _emu: {"other-avd"})
    monkeypatch.setattr(
        android_emu.subprocess,
        "Popen",
        lambda *_a, **_kw: pytest.fail("Popen must not run for missing AVD"),
    )

    rc = android_emu.run_launcher(_make_args(sdk_dir, log_dir, avd="wildstring-phone"))
    assert rc == 1
    assert "AVD 'wildstring-phone' not found" in capsys.readouterr().err


def test_build_attempt_env_scrubs_display_vars_only_for_linux_headless_swangle() -> None:
    base = {
        "PATH": "/usr/bin",
        "HOME": "/home/tester",
        "DISPLAY": ":99",
        "XAUTHORITY": "/tmp/stale-auth",
        "WAYLAND_DISPLAY": "wayland-0",
    }

    headless_sw = android_emu.build_attempt_env(
        base, {}, platform="linux", selected_gpu="swangle", window=0
    )
    assert headless_sw == {"PATH": "/usr/bin", "HOME": "/home/tester"}

    windowed_sw = android_emu.build_attempt_env(
        base, {}, platform="linux", selected_gpu="swangle", window=1
    )
    assert windowed_sw["DISPLAY"] == ":99"
    assert windowed_sw["XAUTHORITY"] == "/tmp/stale-auth"
    assert windowed_sw["WAYLAND_DISPLAY"] == "wayland-0"

    headless_host = android_emu.build_attempt_env(
        base,
        {"DISPLAY": ":1", "__GLX_VENDOR_LIBRARY_NAME": "nvidia"},
        platform="linux",
        selected_gpu="host",
        window=0,
    )
    assert headless_host["DISPLAY"] == ":1"
    assert headless_host["__GLX_VENDOR_LIBRARY_NAME"] == "nvidia"

    mac_sw = android_emu.build_attempt_env(
        base, {}, platform="darwin", selected_gpu="swangle", window=0
    )
    assert mac_sw["DISPLAY"] == ":99"
    assert mac_sw["WAYLAND_DISPLAY"] == "wayland-0"
