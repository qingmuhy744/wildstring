"""Run a disposable WildString benchmark against one or more local images."""

import argparse
import gzip
import http.cookiejar
import json
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.request
from contextlib import ExitStack
from dataclasses import asdict, dataclass
from datetime import UTC, datetime
from pathlib import Path
from tempfile import TemporaryDirectory

if __package__:
    from .dataset import SIZES, snapshot
else:
    from dataset import SIZES, snapshot

ROOT = Path(__file__).resolve().parent
K6_IMAGE = "grafana/k6:0.54.0"
POSTGRES_IMAGE = "pgvector/pgvector:pg16"
CPU = 2
MEMORY_MIB = 1024
PG_MEMORY_MIB = 256
DOCKER = "docker"
CLIENT = {"X-Wildstring-Client": "web"}
QUERY = "SELECT id FROM tracks ORDER BY id LIMIT 50"
SQLITE_BENCH = f"""
import json, sqlite3, time
db = sqlite3.connect('file:/data/wildstring.sqlite3?mode=ro', uri=True)
statement = {QUERY!r}
for _ in range(10):
    db.execute(statement).fetchall()
samples = []
for _ in range(250):
    before = time.perf_counter_ns()
    db.execute(statement).fetchall()
    samples.append((time.perf_counter_ns() - before) / 1e6)
print(json.dumps({{'journal_mode': db.execute('PRAGMA journal_mode').fetchone()[0],
                  'samples_ms': samples}}))
"""
PG_BENCH = f"""
DO $bench$
DECLARE i integer; started timestamptz;
BEGIN
    FOR i IN 1..260 LOOP
        started := clock_timestamp();
        PERFORM * FROM ({QUERY}) AS page;
        IF i > 10 THEN
            RAISE NOTICE 'bench_ms:%', extract(epoch FROM clock_timestamp() - started) * 1000;
        END IF;
    END LOOP;
END $bench$;
"""


@dataclass(frozen=True)
class Target:
    name: str
    image: str
    backend: str
    workers: int


def targets(value):
    result = []
    for entry in value.split():
        name, separator, spec = entry.partition("=")
        fields = spec.split(",")
        if not separator or not re.fullmatch(r"[a-z][a-z0-9-]{0,31}", name) or len(fields) > 3:
            raise ValueError(
                "Use NAME=IMAGE[,sqlite|sqlite-native|postgres[,WORKERS]] for each target"
            )
        image = fields[0]
        backend = fields[1] if len(fields) >= 2 else "postgres" if name == "go-pg" else "sqlite"
        workers = fields[2] if len(fields) == 3 else "2" if name == "python-2w" else "1"
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._:/@-]*", image):
            raise ValueError(f"Invalid image reference for {name}")
        if backend not in {"sqlite", "sqlite-native", "postgres"} or not re.fullmatch(
            r"[1-9][0-9]?", workers
        ):
            raise ValueError(f"Invalid backend or worker count for {name}")
        if backend in {"postgres", "sqlite-native"} and workers != "1":
            raise ValueError(f"{name}: the {backend} adapter uses the image's native command")
        result.append(Target(name, image, backend, int(workers)))
    if not result or len({target.name for target in result}) != len(result):
        raise ValueError("Specify at least one target and use unique target names")
    return result


def command(args, *, check=True, env=None):
    return subprocess.run(  # nosec B603: explicit argv, local images and isolated resources
        args,
        capture_output=True,
        text=True,
        env=env,
        check=check,
    )


def docker(*args, check=True):
    return command([DOCKER, *args], check=check).stdout.strip()


class CompressedSize:
    def __init__(self):
        self.size = 0

    def write(self, data):
        self.size += len(data)
        return len(data)


class ArchiveReader:
    def __init__(self, source, copy):
        self.source, self.copy = source, copy

    def read(self, size):
        block = self.source.read(size)
        self.copy.write(block)
        return block


def archive_sizes(source):
    compressed = CompressedSize()
    layers = {}
    manifest = None
    with gzip.GzipFile(fileobj=compressed, mode="wb", compresslevel=6, mtime=0) as copy:
        with tarfile.open(fileobj=ArchiveReader(source, copy), mode="r|") as archive:
            for member in archive:
                if not member.isfile():
                    continue
                with archive.extractfile(member) as content:
                    if member.name == "manifest.json":
                        manifest = json.load(content)
                        continue
                    magic = content.peek(4)[:4]
                    if magic.startswith(b"\x1f\x8b"):
                        with gzip.GzipFile(fileobj=content) as layer:
                            layers[member.name] = sum(
                                len(part) for part in iter(lambda: layer.read(128 * 1024), b"")
                            )
                    elif magic != b"\x28\xb5\x2f\xfd":
                        layers[member.name] = member.size
        shutil.copyfileobj(source, copy, length=1024 * 1024)
    if not manifest or len(manifest) != 1:
        raise ValueError("Benchmark image export must describe one platform")
    paths = manifest[0]["Layers"]
    if any(path not in layers for path in paths):
        raise ValueError("Image export contains a missing or unsupported compressed layer")
    return compressed.size, sum(layers[path] for path in paths)


def image_size(image):
    info = json.loads(docker("image", "inspect", image))[0]
    with subprocess.Popen(  # nosec B603: Docker image export from validated image reference
        [DOCKER, "image", "save", image],
        stdout=subprocess.PIPE,
    ) as process:
        with process.stdout as source:
            compressed, unpacked = archive_sizes(source)
        if process.wait():
            raise RuntimeError(f"Image export failed: {image}")
    return {
        "id": info["Id"],
        "unpacked_bytes": unpacked,
        "save_gzip_bytes": compressed,
        "user": info["Config"]["User"],
    }


def cleanup(*args):
    result = command([DOCKER, *args], check=False)
    if result.returncode and not any(
        text in result.stderr.lower()
        for text in ("no such container", "no such volume", "not found")
    ):
        raise RuntimeError(f"Docker cleanup failed for {args[-1]}: {result.stderr.strip()}")


def resource(stack, kind, name, *args):
    docker(kind, "create", *args, name)
    stack.callback(cleanup, kind, "rm", name)
    return name


def mount_volume(volume, destination):
    return f"type=volume,src={volume},dst={destination},volume-nocopy"


def mount_readonly(path, destination):
    return f"type=bind,src={path},dst={destination},readonly"


def run_container(stack, name, *args):
    stack.callback(cleanup, "rm", "-f", "-v", name)
    return docker("run", "--detach", "--name", name, *args)


def wait_for(check, timeout, condition):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        try:
            value = check()
            if value:
                return value
        except urllib.error.HTTPError:
            raise
        except (OSError, urllib.error.URLError):
            # Container port may not be accepting connections yet; retry until deadline.
            time.sleep(0.1)
            continue
        time.sleep(0.1)
    raise RuntimeError(f"Timed out waiting for {condition}")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def client(url, cookies=False):
    handlers = [urllib.request.ProxyHandler({}), NoRedirect()]
    if cookies:
        handlers.append(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    opener = urllib.request.build_opener(*handlers)

    def request(path, body=None, headers=None):
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(  # nosec B310: fixed loopback HTTP URL
            url + path,
            data,
            headers=CLIENT | {"Content-Type": "application/json"} | (headers or {}),
        )
        with opener.open(request, timeout=5) as response:  # nosec B310
            return json.load(response)

    return request


def import_fixture(url, password, timeout):
    request = client(url, cookies=True)
    request("/api/v1/auth/login", {"username": "admin", "password": password})
    library = request("/api/v1/libraries", {"name": "Benchmark", "source_roots": ["/music"]})
    headers = {"X-Wildstring-Library": library["id"]}
    sources = request("/api/v1/manage/library/sources", headers=headers)["items"]
    if len(sources) != 1:
        raise RuntimeError("Expected exactly one synthetic import source")
    before = time.perf_counter()
    job = request(
        "/api/v1/manage/jobs",
        {"kind": "import", "source_id": sources[0]["id"], "path": "."},
        headers,
    )

    def finished():
        current = request(f"/api/v1/manage/jobs/{job['id']}", headers=headers)
        return current if current["finished_at"] else None

    result = wait_for(finished, timeout, "fixture import")
    duration = time.perf_counter() - before
    if result["status"] != "completed":
        raise RuntimeError(f"Synthetic fixture import ended in {result['status']}")
    return duration


def local_url(name):
    port = docker("port", name, "8000/tcp").rsplit(":", 1)[-1]
    return f"http://127.0.0.1:{int(port)}"


def ready(name, url, timeout):
    request = client(url)

    def probe():
        if docker("inspect", "--format", "{{.State.Running}}", name, check=False) != "true":
            raise RuntimeError(f"{name} exited before readiness")
        try:
            request("/health/ready")
            return True
        except urllib.error.HTTPError as error:
            if error.code != 503:
                raise RuntimeError(f"Readiness returned HTTP {error.code}") from error
            return False

    wait_for(probe, timeout, f"{name} readiness")


def cgroup(names):
    memory = {}
    cpu = 0
    for name in names:
        raw = docker(
            "exec",
            name,
            "cat",
            "/sys/fs/cgroup/memory.current",
            "/sys/fs/cgroup/memory.stat",
            "/sys/fs/cgroup/cpu.stat",
        )
        current, *rows = raw.splitlines()
        stats = dict(row.split() for row in rows)
        memory[name.rsplit("-", 1)[-1]] = max(0, int(current) - int(stats["inactive_file"]))
        cpu += int(stats["usage_usec"])
    return {
        "net_bytes": sum(memory.values()),
        "by_service_bytes": memory,
        "cpu_usec": cpu,
    }


def start_postgres(stack, network, prefix, password, image):
    name = prefix + "-pg"
    volume = resource(stack, "volume", name)
    run_container(
        stack,
        name,
        "--network",
        network,
        "--network-alias",
        "db",
        "--cpus",
        "1",
        "--memory",
        f"{PG_MEMORY_MIB}m",
        "--memory-swap",
        f"{PG_MEMORY_MIB}m",
        "--mount",
        mount_volume(volume, "/var/lib/postgresql/data"),
        "-e",
        "POSTGRES_USER=bench",
        "-e",
        f"POSTGRES_PASSWORD={password}",
        "-e",
        "POSTGRES_DB=wildstring",
        image,
        "-c",
        "shared_buffers=64MB",
        "-c",
        "max_connections=60",
    )
    wait_for(
        lambda: (
            command(
                [
                    DOCKER,
                    "exec",
                    name,
                    "pg_isready",
                    "-h",
                    "127.0.0.1",
                    "-U",
                    "bench",
                    "-d",
                    "wildstring",
                ],
                check=False,
            ).returncode
            == 0
        ),
        90,
        "PostgreSQL readiness",
    )
    return name


def db_microbenchmark(api, pg, backend="sqlite"):
    if pg:
        run = command(
            [
                DOCKER,
                "exec",
                pg,
                "psql",
                "-X",
                "-v",
                "ON_ERROR_STOP=1",
                "-U",
                "bench",
                "-d",
                "wildstring",
                "-c",
                PG_BENCH,
            ]
        )
        samples = [float(v) for v in re.findall(r"bench_ms:([\d.]+)", run.stderr)]
        engine = "postgresql"
    elif backend == "sqlite-native":
        result = json.loads(docker("exec", api, "wildstring-rs", "bench-db"))
        if result["journal_mode"] != "wal":
            raise RuntimeError("SQLite benchmark requires WAL")
        samples, engine = result["samples_ms"], "sqlite-wal"
    else:
        result = json.loads(docker("exec", api, "python", "-c", SQLITE_BENCH))
        if result["journal_mode"] != "wal":
            raise RuntimeError("SQLite benchmark requires WAL")
        samples, engine = result["samples_ms"], "sqlite-wal"
    if len(samples) != 250:
        raise RuntimeError("Incomplete bare database sample")
    ordered = sorted(samples)
    return {
        "engine": engine,
        "query": QUERY,
        "samples": len(samples),
        "p50_ms": ordered[124],
        "p95_ms": ordered[237],
        "samples_ms": samples,
    }


def run_k6(stack, args, prefix, target, network, local_url, password, expected, *, capture=None):
    runner = args.k6_bin or shutil.which("k6")
    variables = {
        "BENCH_URL": local_url if runner else f"http://{prefix}-api:8000",
        "BENCH_EXPECTED": json.dumps(expected, ensure_ascii=False),
        "BENCH_PASSWORD": password,
        "BENCH_SECONDS": str(args.seconds),
        "BENCH_RATE": str(args.rate),
        "BENCH_PARITY_ONLY": str(int(args.parity_only)),
    }
    if os.getenv("BENCH_TRACK_KEYS"):
        variables["BENCH_TRACK_KEYS"] = os.environ["BENCH_TRACK_KEYS"]
    # Avoid inheriting k6 overrides, outputs or cloud settings from a shell.
    env = {
        key: val
        for key, val in os.environ.items()
        if not key.startswith("K6_")
        and key.upper() not in {"HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY"}
    }
    env.update(variables)
    if runner:
        argv = [runner, "run", "--quiet", "--no-color", str(ROOT / "k6" / "suite.js")]
    else:
        name = prefix + "-k6"
        stack.callback(cleanup, "rm", "-f", "-v", name)
        argv = [
            DOCKER,
            "run",
            "--rm",
            "--name",
            name,
            "--network",
            network,
            "--mount",
            mount_readonly(ROOT / "k6", "/suite"),
        ]
        for key in variables:
            argv.extend(["-e", key])
        argv.extend([args.k6_image, "run", "--quiet", "--no-color", "/suite/suite.js"])
    run = command(argv, check=False, env=env)
    if run.returncode:
        print(
            f"{target.name}: k6 exited {run.returncode}\n{run.stderr[-4000:]}",
            file=sys.stderr,
        )
    try:
        summary = json.loads(run.stdout)
    except json.JSONDecodeError:
        if not run.returncode:
            raise RuntimeError("k6 output was not a JSON summary") from None
        summary = None
    if capture is not None:
        capture.update(
            {
                "k6": summary,
                "k6_exit_code": run.returncode,
                "runner": "local" if runner else args.k6_image,
            }
        )
    return run.returncode


def benchmark(args, target, source, expected, sizes, report):
    prefix = f"wildstring-bench-{secrets.token_hex(6)}"
    password = secrets.token_urlsafe(24)
    print(f"{target.name}: {target.image}", file=sys.stderr, flush=True)
    info = sizes[target.image]
    report.update({"target": asdict(target), "image": info})
    with ExitStack() as stack:
        network = resource(stack, "network", prefix)
        volume = resource(stack, "volume", prefix + "-data")
        mount = mount_volume(volume, "/data")
        if info["user"]:
            docker(
                "run",
                "--rm",
                "--network",
                "none",
                "--user",
                "0",
                "--entrypoint",
                "chown",
                "--mount",
                mount,
                target.image,
                info["user"],
                "/data",
            )
        api = prefix + "-api"
        pg = (
            start_postgres(stack, network, prefix, password, args.postgres_image)
            if target.backend == "postgres"
            else None
        )
        names = [api, pg] if pg else [api]
        env = {
            "WILDSTRING_DATA_DIR": "/data",
            "WILDSTRING_MUSIC_DIR": "/music",
            "WILDSTRING_PODCASTS_DIR": "/data/podcasts",
            "WILDSTRING_SERVER_TIMING": "1",
            "WILDSTRING_ADMIN_PASSWORD": password,
            "WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL": "false",
        }
        if pg:
            env["WILDSTRING_POSTGRES_DSN"] = (
                f"postgres://bench:{password}@db:5432/wildstring?sslmode=disable"
            )
        options = [value for key, val in env.items() for value in ("-e", f"{key}={val}")]
        runtime = (
            []
            if target.backend in {"postgres", "sqlite-native"}
            else [
                "uvicorn",
                "wildstring.main:create_app",
                "--factory",
                "--no-proxy-headers",
                "--host",
                "0.0.0.0",  # nosec B104: container interface, published on host loopback only
                "--port",
                "8000",
                "--workers",
                str(target.workers),
                "--timeout-keep-alive",
                "75",
                "--no-access-log",
            ]
        )
        memory = f"{MEMORY_MIB - PG_MEMORY_MIB if pg else MEMORY_MIB}m"
        started = time.perf_counter()
        run_container(
            stack,
            api,
            "--network",
            network,
            "-p",
            "127.0.0.1::8000",
            "--init",
            "--cpus",
            "1" if pg else str(CPU),
            "--memory",
            memory,
            "--memory-swap",
            memory,
            "--mount",
            mount,
            "--mount",
            mount_readonly(source, "/music"),
            "--tmpfs",
            "/tmp:size=64m,mode=1777",  # nosec B108: container-private tmpfs
            "--read-only",
            "--cap-drop",
            "ALL",
            "--security-opt",
            "no-new-privileges",
            "--log-driver",
            "local",
            *options,
            target.image,
            *runtime,
        )
        url = local_url(api)
        ready(api, url, args.timeout)
        report["startup_first_seconds"] = time.perf_counter() - started
        docker("stop", api)
        started = time.perf_counter()
        docker("start", api)
        url = local_url(api)
        ready(api, url, args.timeout)
        report["startup_restart_seconds"] = time.perf_counter() - started
        report["idle"] = cgroup(names)
        duration = import_fixture(url, password, args.timeout)
        report["import"] = {
            "seconds": duration,
            "tracks_per_second": expected["tracks"] / duration,
        }
        report["loaded"] = cgroup(names)
        report["database"] = db_microbenchmark(api, pg, target.backend)
        before = cgroup(names)
        code = run_k6(
            stack,
            args,
            prefix,
            target,
            network,
            url,
            password,
            expected,
            capture=report,
        )
        after = cgroup(names)
        report["after_workload"] = after
        summary = report["k6"] or {}
        requests = summary.get("metrics", {}).get("http_reqs", {}).get("values", {}).get("count", 0)
        report["cpu_ms_per_req"] = (
            (after["cpu_usec"] - before["cpu_usec"]) / (1000 * requests) if requests else None
        )
        return code


def terminate(*_):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--targets", default=os.getenv("BENCH_TARGETS") or "go-pg=wildstring-go:dev"
    )
    parser.add_argument("--size", choices=SIZES, default=os.getenv("BENCH_SIZE") or "small")
    parser.add_argument("--tracks", type=int, default=os.getenv("BENCH_TRACKS") or None)
    parser.add_argument("--cache", type=Path, default=os.getenv("BENCH_CACHE") or None)
    parser.add_argument("--out", type=Path, default=os.getenv("BENCH_OUT") or None)
    parser.add_argument("--seconds", type=int, default=os.getenv("BENCH_SECONDS") or 20)
    parser.add_argument("--rate", type=int, default=os.getenv("BENCH_RATE") or 100)
    parser.add_argument("--timeout", type=int, default=900)
    parser.add_argument("--parity-only", action="store_true")
    parser.add_argument("--k6-bin", default=os.getenv("K6_BIN") or None)
    parser.add_argument("--k6-image", default=os.getenv("K6_IMAGE") or K6_IMAGE)
    parser.add_argument(
        "--postgres-image", default=os.getenv("BENCH_POSTGRES_IMAGE") or POSTGRES_IMAGE
    )
    args = parser.parse_args()
    if args.size not in SIZES:
        parser.error("BENCH_SIZE must be small or large")
    tracks = args.tracks if args.tracks is not None else SIZES[args.size]
    if tracks < (1 if args.parity_only else 25) or min(args.seconds, args.rate, args.timeout) < 1:
        parser.error(
            "A workload requires at least 25 tracks and positive duration, rate and timeout"
        )
    selected = []
    try:
        selected = targets(args.targets)
    except ValueError as error:
        parser.error(str(error))
        return 2
    if args.k6_bin:
        args.k6_bin = shutil.which(args.k6_bin)
        if args.k6_bin is None:
            parser.error("K6_BIN is not executable")
    signal.signal(signal.SIGTERM, terminate)
    out = (
        args.out
        or ROOT
        / "results"
        / f"benchmark-{datetime.now(UTC):%Y%m%d-%H%M%S}-{secrets.token_hex(3)}.json"
    )
    out = out.resolve()
    if out.exists():
        parser.error("Choose a new report filename")
    if docker("info", "--format", "{{.CgroupVersion}}") != "2":
        parser.error("Docker with cgroup v2 is required for comparable memory and CPU measurements")
    report = {
        "version": 1,
        "utc": datetime.now(UTC).isoformat(),
        "dataset": None,
        "budget": {
            "cpus": CPU,
            "memory_mib": MEMORY_MIB,
            "pg_memory_mib": PG_MEMORY_MIB,
        },
        "workload": {
            "seconds": args.seconds,
            "arrival_rate": args.rate,
            "parity_only": args.parity_only,
        },
        "targets": [],
    }
    failed = False
    with TemporaryDirectory(prefix="fixture-", dir=ROOT) as temporary:
        folder = Path(temporary)
        folder.chmod(0o755)
        source = folder / "music"
        cache = args.cache.resolve() if args.cache else None
        expected = report["dataset"] = snapshot(source, tracks, cache)
        sizes = {}
        for target in selected:
            row = {"target": asdict(target)}
            report["targets"].append(row)
            try:
                if target.image not in sizes:
                    sizes[target.image] = image_size(target.image)
                failed |= bool(benchmark(args, target, source, expected, sizes, row))
            except (
                RuntimeError,
                ValueError,
                KeyError,
                OSError,
                subprocess.CalledProcessError,
            ) as error:
                # Avoid embedding Docker argv (which may contain throwaway credentials) in the report.
                if isinstance(error, urllib.error.HTTPError):
                    with error:
                        detail = error.read(1024).decode(errors="replace")
                    row["error"] = f"{error.url}: HTTP {error.code} {detail}"
                elif isinstance(error, subprocess.CalledProcessError):
                    row["error"] = (error.stderr or "").strip()[-2000:]
                else:
                    row["error"] = str(error)
                print(f"{target.name}: {row['error']}", file=sys.stderr)
                failed = True
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("x") as stream:
        json.dump(report, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    print(out)
    return int(failed)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
