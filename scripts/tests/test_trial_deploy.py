"""Offline checks of the trial deployer's public behavior and rollback boundary."""

import hashlib
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import trial_deploy as trial  # noqa: E402


@pytest.fixture(autouse=True)
def isolated(monkeypatch):
    for key in ("TRIAL_DIR", "DOWNLOADS_DIR", "TRIAL_SERVER_URL", "TRIAL_DOWNLOADS_URL"):
        monkeypatch.delenv("WILDSTRING_" + key, raising=False)
    monkeypatch.setattr(
        trial,
        "git_build",
        lambda _: {
            "build_number": 14,
            "commit_sha": "a" * 40,
            "commit_time": "2026-01-01T00:00:00Z",
            "dirty": False,
        },
    )
    monkeypatch.setattr(trial, "go_version", lambda _: "1.2.3")


@pytest.mark.parametrize(
    ("git", "server", "apk", "expected"), [(19, 5, 9, 20), (4, 100, 9, 101), (0, 0, 8, 9)]
)
def test_number_beats_every_observed_build(git, server, apk, expected):
    assert trial.build_number(None, git, server, apk) == expected
    assert trial.build_number(expected + 9, git, server, apk) == expected + 9
    with pytest.raises(trial.TrialError):
        trial.build_number(apk - 1, git, server, apk)


def test_preview_uses_numeric_order_and_writes_nothing(tmp_path, monkeypatch, capsys):
    downloads = tmp_path / "apk"
    downloads.mkdir()
    for name in ["100", "9", "105-old"]:
        (downloads / f"WildString-Dev-{name}.apk").touch()
    assert trial.newest_apk(downloads) == (100, downloads / "WildString-Dev-100.apk")
    monkeypatch.setenv("WILDSTRING_DOWNLOADS_DIR", str(downloads))
    monkeypatch.setenv("WILDSTRING_TRIAL_DIR", str(tmp_path / "trial"))
    monkeypatch.setenv("WILDSTRING_TRIAL_SERVER_URL", "https://trial.example")
    monkeypatch.setattr(trial, "request", lambda url, path: {"build_number": 102})
    monkeypatch.setattr(
        trial, "run", lambda *_a, **_kw: pytest.fail("no build or container commands")
    )
    before = list(tmp_path.rglob("*"))
    trial.main(["--dry-run"])
    assert list(tmp_path.rglob("*")) == before
    assert "1.2.3 +103" in capsys.readouterr().out


def test_image_assignment_only_private_and_silent(tmp_path, capsys):
    path = tmp_path / ".env"
    data = (
        b"# WILDSTRING_GO_IMAGE=comment\nKEY=retain_this$#\r\nWILDSTRING_GO_IMAGE=old\r\nLAST=end"
    )
    path.write_bytes(data)
    trial.update_image(path, "wildstring-go:trial-15")
    assert path.read_bytes() == data.replace(b"=old", b"=wildstring-go:trial-15")
    assert path.stat().st_mode & 0o777 == 0o600
    for invalid in [b"KEY=retain_this\n", data + b"\nWILDSTRING_GO_IMAGE=duplicate"]:
        path.write_bytes(invalid)
        with pytest.raises(trial.TrialError):
            trial.update_image(path, "ignored")
        assert path.read_bytes() == invalid
    assert capsys.readouterr() == ("", "")


def test_signer_mismatch_aborts_before_server_or_publication(tmp_path, monkeypatch, capsys):
    previous = tmp_path / "WildString-Dev-20.apk"
    previous.touch()
    monkeypatch.setenv("ANDROID_DEV_KEYSTORE_PATH", "unused")

    def fake_run(step, cmd, *, env=None):
        if cmd[-1] == "trial-android-env":
            return "jdk\nsdk\ntools"
        assert "ANDROID_DEV_KEYSTORE_PATH" not in env
        if "android-package" in cmd:
            assert env["WILDSTRING_BUILD_NUMBER"] == "21"
            return ""
        if "badging" in cmd:
            return (
                "package: name='com.wildstring.app.dev' versionCode='21' versionName='1.2.3'\nother"
            )
        assert "verify" in cmd
        return "Signer #1 certificate SHA-256 digest: " + ("a" if cmd[-1] == previous else "b") * 64

    monkeypatch.setattr(trial, "run", fake_run)
    with pytest.raises(SystemExit) as exc:
        trial.main(["--downloads-dir", str(tmp_path), "--trial-dir", str(tmp_path)])
    assert exc.value.code == 1
    assert "证书与基线不符" in capsys.readouterr().err
    assert list(tmp_path.iterdir()) == [previous]


def test_badging_rejects_release_wrong_code_and_wrong_version():
    line = "package: name='com.wildstring.app.dev' versionCode='17' versionName='1.2.3' platformBuildVersionCode='37'"
    trial.check_package(line, 17, "1.2.3")
    for wrong in [
        line.replace(".dev", ""),
        line.replace("17", "16"),
        line.replace("1.2.3", "1.2.4"),
    ]:
        with pytest.raises(trial.TrialError):
            trial.check_package(wrong, 17, "1.2.3")


@pytest.mark.parametrize("failure", ["start", "health", "commit", "none"])
def test_switch_preserves_configuration_and_rolls_back_exact_image(
    tmp_path, monkeypatch, capsys, failure
):
    source = b"KEY=retain_this\nWILDSTRING_GO_IMAGE=old\n"
    config = tmp_path / ".env"
    config.write_bytes(source)
    (tmp_path / "compose.yaml").write_text("services: {}\n")
    previous = "sha256:" + "c" * 64
    build = {"WILDSTRING_BUILD_NUMBER": "31", "WILDSTRING_COMMIT_SHA": "d" * 40}
    ups = []
    real_run = trial.run

    def fake_run(step, args, **opts):
        if args[0] == "sed":
            return real_run(step, args, **opts)
        if args[1] == "ps":
            return "cid trial"
        if args[1] == "inspect":
            return previous
        if "pg_dump" in args:
            opts["stdout"].write(b"db")
        if "pg_restore" in args:
            assert opts["stdin"].read() == b"db"
        if args[1] == "build":
            assert opts["env"]["WILDSTRING_COMMIT_SHA"] == build["WILDSTRING_COMMIT_SHA"]
        if "up" in args:
            assert "--no-deps" in args and args[-1] == "api" and "--wait" in args
            ups.append(opts["env"].get("WILDSTRING_GO_IMAGE"))
            if len(ups) == 1 and failure == "start":
                raise trial.TrialError("not running")
        return ""

    def fake_request(url, path):
        if path == "/health/ready" and failure == "health":
            raise trial.TrialError("not ready")
        return {"build_number": 31, "commit_sha": "other" if failure == "commit" else "d" * 40}

    monkeypatch.setenv("WILDSTRING_GO_IMAGE", "ambient")
    monkeypatch.setattr(trial, "run", fake_run)
    monkeypatch.setattr(trial, "request", fake_request)
    if failure == "none":
        trial.deploy_server(tmp_path, "https://trial.example", build)
        assert ups == [None]
        assert config.read_bytes() == source.replace(b"old", b"wildstring-go:trial-31")
    else:
        with pytest.raises(trial.TrialError, match="已恢复"):
            trial.deploy_server(tmp_path, "https://trial.example", build)
        assert ups == [None, previous]
        assert config.read_bytes() == source
    (backup,) = tmp_path.glob("backup-trial-31-*")
    assert backup.stat().st_mode & 0o777 == 0o700
    assert (backup / ".env").read_bytes() == source
    assert (backup / "prev-image").read_text().strip() == previous
    assert (backup / "pg.dump").read_bytes() == b"db"
    assert (backup / "compose.yaml").read_bytes() == (tmp_path / "compose.yaml").read_bytes()
    assert "retain_this" not in str(capsys.readouterr())


def test_publish_checks_head_and_exposes_only_complete_apk(tmp_path, monkeypatch, capsys):
    apk = tmp_path / "built.apk"
    apk.write_bytes(b"example")
    target = tmp_path / "public" / "WildString-Dev-23.apk"
    calls = []

    class Client:
        def __init__(self, *args, **kwargs):
            pass

        def request(self, method, path):
            assert target.read_bytes() == apk.read_bytes()
            assert target.stat().st_mode & 0o777 == 0o644
            calls.append((method, path))

        def getresponse(self):
            return self

        def close(self):
            pass

        def getheader(self, name):
            assert name == "Content-Length"
            return "7"

        status = 200

    monkeypatch.setattr(trial.http.client, "HTTPSConnection", Client)
    trial.publish(apk, target.parent, 23, "https://trial.example/files/")
    assert calls == [("HEAD", "/files/" + target.name)]
    assert hashlib.sha256(b"example").hexdigest() in capsys.readouterr().out
    with pytest.raises(trial.TrialError):
        trial.request("https://trial.example", "/" + target.name, size=1)


def test_child_diagnostics_never_reach_terminal(capsys):
    cmd = [sys.executable, "-c", "print('private-output'); raise SystemExit('private-error')"]
    with pytest.raises(trial.TrialError) as failure:
        trial.run("构建", cmd)
    assert "private-" not in str(failure.value)
    assert capsys.readouterr() == ("", "")
