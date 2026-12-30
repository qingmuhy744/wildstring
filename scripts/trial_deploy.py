"""Update an existing isolated Compose API and publish a matching Android Dev APK."""

import argparse
import hashlib
import http.client
import json
import os
import re
import shutil
import subprocess
import sys
from contextlib import contextmanager
from datetime import UTC, datetime
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.parse import urlsplit

from build_identity import ROOT, git_build, go_version


class TrialError(Exception):
    """Only messages safe to display on a shared terminal."""


def run(step, args, *, env=None, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE):
    # Compose diagnostics can include interpolated secrets. Never relay child output.
    try:
        result = subprocess.run(  # nosec B603
            args,
            cwd=ROOT,
            env=env,
            stdin=stdin,
            stdout=stdout,
            stderr=subprocess.DEVNULL,
            check=True,
        )
    except (OSError, subprocess.CalledProcessError):
        raise TrialError(f"{step}失败，请检查本机工具、权限及配置。") from None
    return result.stdout.decode().rstrip("\n") if result.stdout else ""


def request(base, path, *, size=None):
    url = urlsplit(base)
    if (
        url.scheme not in ("http", "https")
        or not url.hostname
        or url.username is not None
        or url.query
        or url.fragment
    ):
        raise TrialError("请使用不带凭据、查询参数和片段的 HTTP(S) 基础地址。")
    client = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    conn = client(url.hostname, url.port, timeout=15)
    method = "GET" if size is None else "HEAD"
    try:
        conn.request(method, url.path.rstrip("/") + path)
        response = conn.getresponse()
        if response.status != 200:
            raise TrialError(f"{method} {path} 返回 HTTP {response.status}。")
        if size is not None:
            if response.getheader("Content-Length") != str(size):
                raise TrialError("APK 下载长度不符，请检查下载服务。")
        elif path == "/api/v1/auth/status":
            data = json.load(response)
            build = data.get("build") if isinstance(data, dict) else None
            if not isinstance(build, dict) or type(build.get("build_number")) is not int:
                raise TrialError("体验服务没有返回有效的 build_number。")
            return build
        return None
    except (OSError, http.client.HTTPException, ValueError):
        raise TrialError(f"{method} {path} 失败，请检查地址与响应。") from None
    finally:
        conn.close()


def newest_apk(directory):
    builds = {}
    if directory:
        for file in directory.glob("WildString-Dev-*.apk"):
            match = re.fullmatch(r"WildString-Dev-(\d+)\.apk", file.name)
            if match and file.is_file():
                builds[int(match[1])] = file
    number = max(builds, default=0)
    return number, builds.get(number)


def build_number(explicit, revision, current, newest):
    number = explicit if explicit is not None else max(revision, current, newest) + 1
    if not 1 <= number <= 2_147_483_647 or number < max(current, newest):
        raise TrialError("构建号无效或低于已部署版本，请省略 --build-number 自动递增。")
    return number


@contextmanager
def atomic_target(target, mode):
    with NamedTemporaryFile(dir=target.parent, delete=False) as file:
        temp = Path(file.name)
    try:
        yield temp
        temp.chmod(mode)
        temp.replace(target)
    finally:
        temp.unlink(missing_ok=True)


def update_image(path, image):
    # Only line numbers reach Python. Route the rewritten file straight to a private fd.
    lines = run("定位镜像配置", ["sed", "-n", "/^WILDSTRING_GO_IMAGE=/=", path])
    if not lines.isdecimal():
        raise TrialError(".env 必须只有一行 WILDSTRING_GO_IMAGE= 配置。")
    with atomic_target(path, 0o600) as temp, temp.open("wb") as output:
        expr = f"{lines}s|^[^\r]*|WILDSTRING_GO_IMAGE={image}|"
        run("替换镜像配置", ["sed", expr, path], stdout=output)


def certificate(signer, apk, env):
    result = run("校验 APK 签名", [signer, "verify", "--print-certs", apk], env=env)
    matches = re.findall(
        r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", result, re.M
    )
    if len(matches) != 1:
        raise TrialError("未能确定唯一 APK 签名证书。")
    return matches[0].lower()


def check_package(badging, number, version):
    package = re.search(
        r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M
    )
    if not package or package.groups() != ("com.wildstring.app.dev", str(number), version):
        raise TrialError("APK 包名、versionCode 或 versionName 不符。")


def build_apk(args, previous, build):
    java, sdk, tools = run(
        "探测 Android 环境", ["make", "-s", "--no-print-directory", "trial-android-env"]
    ).splitlines()
    if not java or not sdk:
        raise TrialError("请设置 ANDROID_JAVA_HOME 指向 JDK 21，并设置 ANDROID_HOME。")
    binaries = Path(sdk) / "build-tools" / tools
    env = {**os.environ, **build, "JAVA_HOME": java, "ANDROID_HOME": sdk}
    # Inherited GNU Make command-line overrides can reinstate an unset signing key.
    for key in ("ANDROID_DEV_KEYSTORE_PATH", "MAKEFLAGS", "MAKEOVERRIDES", "MFLAGS"):
        env.pop(key, None)
    if args.dev_keystore:
        env["ANDROID_DEV_KEYSTORE_PATH"] = str(args.dev_keystore.expanduser().resolve(strict=True))
    signer = binaries / "apksigner"
    expected = args.expected_cert_sha256
    if expected is None and previous:
        expected = certificate(signer, previous, env)
    print("正在构建 Android Dev 包并校验证书…", flush=True)
    run("构建 Android Dev 包", ["make", "android-package"], env=env)
    version = build["WILDSTRING_APP_VERSION"]
    apk = ROOT / "artifacts/android" / f"wildstring-{version}-debug.apk"
    badging = run("读取 APK 版本", [binaries / "aapt2", "dump", "badging", apk], env=env)
    check_package(badging, args.build_number, version)
    actual = certificate(signer, apk, env)
    if expected and actual != expected:
        raise TrialError("APK 证书与基线不符，已停止部署。")
    print(f"com.wildstring.app.dev 证书 SHA-256 {actual}", flush=True)
    return apk


def publish(apk, directory, number, url):
    directory.mkdir(parents=True, exist_ok=True)
    target = directory / f"WildString-Dev-{number}.apk"
    with atomic_target(target, 0o644) as temp:
        shutil.copyfile(apk, temp)
        with temp.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        size = temp.stat().st_size
    print(f"{target.name}  {size} bytes  SHA-256 {digest}")
    if url:
        request(url, f"/{target.name}", size=size)
        print("下载核验通过，HTTP 200 且长度一致。")


def deploy_server(directory, url, build):
    number = build["WILDSTRING_BUILD_NUMBER"]
    image = f"wildstring-go:trial-{number}"
    env_path = directory / ".env"
    compose_file = directory / "compose.yaml"
    # Bind updates to the live project at this path, including projects started with -p.
    instance = run(
        "定位体验容器",
        [
            "docker",
            "ps",
            "--filter",
            "label=com.docker.compose.service=api",
            "--filter",
            f"label=com.docker.compose.project.working_dir={directory}",
            "--format",
            '{{.ID}} {{.Label "com.docker.compose.project"}}',
        ],
    ).split()
    if len(instance) != 2:
        raise TrialError("--trial-dir 必须对应唯一正在运行的体验 API 容器。")
    api, project = instance
    compose = [
        "docker",
        "compose",
        "-p",
        project,
        "--project-directory",
        directory,
        "--env-file",
        env_path,
        "-f",
        compose_file,
    ]
    env = os.environ.copy()
    env.pop("WILDSTRING_GO_IMAGE", None)
    previous = run("读取运行镜像", ["docker", "inspect", "-f", "{{.Image}}", api])
    backup = directory / f"backup-trial-{number}-{datetime.now(UTC):%Y%m%d-%H%M%S-%f}"
    backup.mkdir(mode=0o700)
    print(f"正在备份至 {backup.name}…", flush=True)
    (backup / "prev-image").write_text(previous + "\n")
    shutil.copyfile(compose_file, backup / "compose.yaml")
    shutil.copyfile(env_path, backup / ".env")
    (backup / ".env").chmod(0o600)
    db = [*compose, "exec", "-T", "postgres"]
    with (backup / "pg.dump").open("xb") as dump:
        os.fchmod(dump.fileno(), 0o600)
        run(
            "备份数据库",
            [*db, "pg_dump", "-U", "wildstring", "-Fc", "wildstring"],
            env=env,
            stdout=dump,
        )
    with (backup / "pg.dump").open("rb") as dump:
        run("校验数据库备份", [*db, "pg_restore", "-f", "/dev/null"], env=env, stdin=dump)

    print(f"正在构建 {image}…", flush=True)
    command = ["docker", "build", "-f", "deploy/Dockerfile.go", "-t", image]
    for key in (*build, "HTTPS_PROXY", "HTTP_PROXY", "NO_PROXY"):
        command.extend(["--build-arg", key])
    run("构建体验镜像", [*command, "."], env={**env, **build})
    up = [
        *compose,
        "up",
        "-d",
        "--no-deps",
        "--pull",
        "never",
        "--no-build",
        "--wait",
        "--wait-timeout",
        "90",
        "api",
    ]
    update_image(env_path, image)
    try:
        run("启动体验 API", up, env=env)
        if url:
            request(url, "/health/ready")
            current = request(url, "/api/v1/auth/status")
            if (
                current["build_number"] != int(number)
                or current.get("commit_sha") != build["WILDSTRING_COMMIT_SHA"]
            ):
                raise TrialError("体验服务构建号或提交哈希不符。")
    except (TrialError, KeyboardInterrupt) as error:
        print("升级未通过核验，正在恢复原配置与运行镜像。", file=sys.stderr)
        with atomic_target(env_path, 0o600) as temp:
            shutil.copyfile(backup / ".env", temp)
        run("回滚体验 API", up, env={**env, "WILDSTRING_GO_IMAGE": previous})
        raise TrialError(f"{error} 已恢复上一镜像。") from None
    print(f"体验 API 已就绪，构建号 {number}。")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trial-dir", type=Path, default=os.getenv("WILDSTRING_TRIAL_DIR") or None)
    parser.add_argument(
        "--downloads-dir", type=Path, default=os.getenv("WILDSTRING_DOWNLOADS_DIR") or None
    )
    parser.add_argument("--server-url", default=os.getenv("WILDSTRING_TRIAL_SERVER_URL"))
    parser.add_argument("--downloads-url", default=os.getenv("WILDSTRING_TRIAL_DOWNLOADS_URL"))
    parser.add_argument("--build-number", type=int)
    parser.add_argument("--expected-cert-sha256", type=lambda s: s.lower().replace(":", ""))
    parser.add_argument("--dev-keystore", type=Path)
    parser.add_argument("--skip-server", action="store_true")
    parser.add_argument("--skip-apk", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args(argv)
    if args.skip_server and args.skip_apk:
        parser.error("--skip-server 和 --skip-apk 不能同时使用。")
    if not args.skip_server and not args.trial_dir:
        parser.error("请传 --trial-dir 或设置 WILDSTRING_TRIAL_DIR，也可以用 --skip-server。")
    if not args.skip_apk and not args.downloads_dir:
        parser.error("请传 --downloads-dir 或设置 WILDSTRING_DOWNLOADS_DIR，也可以用 --skip-apk。")
    if args.expected_cert_sha256 is not None and not re.fullmatch(
        r"[0-9a-f]{64}", args.expected_cert_sha256
    ):
        parser.error("请提供有效的 SHA-256 证书指纹。")
    try:
        head = git_build(ROOT)
        if not head:
            raise TrialError("需要完整的本地 Git 历史。")
        directory = args.downloads_dir.expanduser().resolve() if args.downloads_dir else None
        newest, previous = newest_apk(directory)
        current = (
            request(args.server_url, "/api/v1/auth/status")["build_number"]
            if args.server_url
            else 0
        )
        args.build_number = build_number(args.build_number, head["build_number"], current, newest)
        head["build_number"] = args.build_number
        build = {"WILDSTRING_APP_VERSION": go_version(ROOT)}
        build.update(
            {
                f"WILDSTRING_{k.upper()}": str(v).lower() if isinstance(v, bool) else str(v)
                for k, v in head.items()
            }
        )
        print(
            f"WildString {build['WILDSTRING_APP_VERSION']} +{args.build_number}  "
            f"HEAD {head['commit_sha']}  dirty={build['WILDSTRING_DIRTY']}",
            flush=True,
        )
        if args.dry_run:
            print(
                f"预演未写入。当前服务 {current or '未指定'}，下载目录最大包号 {newest or '无'}。"
            )
            if not args.skip_server:
                print(f"将备份并更新 API 至 wildstring-go:trial-{args.build_number}。")
            if not args.skip_apk:
                print(f"将校验并发布 WildString-Dev-{args.build_number}.apk。")
            return
        apk = None
        if not args.skip_apk:
            apk = build_apk(args, previous, build)
        if not args.skip_server:
            deploy_server(args.trial_dir.expanduser().resolve(strict=True), args.server_url, build)
        if apk is not None:
            publish(apk, directory, args.build_number, args.downloads_url)
    except TrialError as error:
        parser.exit(1, f"{error}\n")
    except (ValueError, OSError):
        parser.exit(1, "无法读取构建信息或处理文件，请检查版本、目录与权限。\n")


if __name__ == "__main__":
    main()
