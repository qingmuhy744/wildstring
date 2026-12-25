"""Run the fair-comparison field-level parity harness against Python, Go, and Rust images."""

from __future__ import annotations

import argparse
import json
import secrets
import signal
import sys
from contextlib import ExitStack
from datetime import UTC, datetime
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parent
BENCH_ROOT = ROOT.parent
if str(BENCH_ROOT.parent) not in sys.path:
    sys.path.insert(0, str(BENCH_ROOT.parent))

from benchmarks.dataset import snapshot  # noqa: E402
from benchmarks.parity.fingerprint import (  # noqa: E402
    compute_diffs,
    load_allowed_differences,
    render_markdown,
)
from benchmarks.parity.scenario import run_scenario  # noqa: E402
from benchmarks.run import (  # noqa: E402
    POSTGRES_IMAGE,
    docker,
    local_url,
    mount_readonly,
    mount_volume,
    ready,
    resource,
    run_container,
    start_postgres,
)

DEFAULT_CACHE = Path(
    "/home/yangzhao/.gemini/antigravity-cli/brain/055b5548-c6fc-4de0-942e-9e5917502b9b/scratch/bench-cache"
)
DEFAULT_OUT_DIR = DEFAULT_CACHE.parent
DEFAULT_ALLOWED = ROOT / "allowed_differences.json"


def _image_user(image: str) -> str:
    info = json.loads(docker("image", "inspect", image))[0]
    return info.get("Config", {}).get("User") or ""


def _image_id(image: str) -> str:
    info = json.loads(docker("image", "inspect", image))[0]
    return info.get("Id", "")


def run_target(
    name: str,
    image: str,
    backend: str,
    source: Path,
    expected: dict,
    password: str,
    *,
    postgres_image: str,
    timeout: int,
) -> list[dict]:
    """Start one isolated container (plus Postgres for Go), run the scenario, and clean up."""
    prefix = f"ws-parity-{name}-{secrets.token_hex(4)}"
    user = _image_user(image)
    with ExitStack() as stack:
        network = resource(stack, "network", prefix)
        volume = resource(stack, "volume", prefix + "-data")
        mount = mount_volume(volume, "/data")
        if user:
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
                image,
                user,
                "/data",
            )
        pg = (
            start_postgres(stack, network, prefix, password, postgres_image)
            if backend == "postgres"
            else None
        )
        api = prefix + "-api"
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
        env_args = [value for key, val in env.items() for value in ("-e", f"{key}={val}")]
        runtime = (
            []
            if backend in {"postgres", "sqlite-native"}
            else [
                "uvicorn",
                "wildstring.main:create_app",
                "--factory",
                "--no-proxy-headers",
                "--host",
                "0.0.0.0",  # nosec B104: container interface published on loopback only
                "--port",
                "8000",
                "--workers",
                "1",
                "--timeout-keep-alive",
                "75",
                "--no-access-log",
            ]
        )
        run_container(
            stack,
            api,
            "--network",
            network,
            "-p",
            "127.0.0.1::8000",
            "--init",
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
            *env_args,
            image,
            *runtime,
        )
        url = local_url(api)
        ready(api, url, timeout)
        return run_scenario(url, password, expected, timeout=15.0)


def _terminate(*_):
    raise KeyboardInterrupt


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--python-image", default="wildstring:py-ref")
    parser.add_argument("--go-image", default="wildstring:go-complete")
    parser.add_argument("--rust-image", default="wildstring:rust-complete")
    parser.add_argument("--postgres-image", default=POSTGRES_IMAGE)
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE)
    parser.add_argument("--tracks", type=int, default=36)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--allowed", type=Path, default=DEFAULT_ALLOWED)
    parser.add_argument("--timeout", type=int, default=120)
    args = parser.parse_args(argv)

    signal.signal(signal.SIGTERM, _terminate)
    allowed = load_allowed_differences(args.allowed)
    password = f"Parity-{secrets.token_urlsafe(18)}"
    targets = [
        ("python", args.python_image, "sqlite"),
        ("go", args.go_image, "postgres"),
        ("rust", args.rust_image, "sqlite-native"),
    ]
    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    images_meta = {}
    results = {}
    with TemporaryDirectory(prefix="parity-fixture-", dir=BENCH_ROOT) as temporary:
        folder = Path(temporary)
        folder.chmod(0o755)
        source = folder / "music"
        expected = snapshot(source, args.tracks, args.cache.resolve() if args.cache else None)
        for name, image, backend in targets:
            print(f"=== PARITY: {name} ({image}) ===", file=sys.stderr, flush=True)
            images_meta[name] = {
                "image": image,
                "id": _image_id(image),
                "backend": backend,
            }
            results[name] = run_target(
                name,
                image,
                backend,
                source,
                expected,
                password,
                postgres_image=args.postgres_image,
                timeout=args.timeout,
            )
            statuses = {}
            for step in results[name]:
                s = step["status"]
                statuses[s] = statuses.get(s, 0) + 1
            print(
                f"  {name}: {len(results[name])} steps, statuses={statuses}",
                file=sys.stderr,
                flush=True,
            )

    comparison = compute_diffs(results, allowed=allowed)
    report = {
        "version": 1,
        "utc": datetime.now(UTC).isoformat(),
        "dataset": expected,
        "images": images_meta,
        "allowed_differences": allowed,
        "results": results,
        "comparison": comparison,
    }
    json_path = out_dir / "parity-report.json"
    md_path = out_dir / "parity-report.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(render_markdown(report), encoding="utf-8")
    print(f"Wrote {json_path}", file=sys.stderr)
    print(f"Wrote {md_path}", file=sys.stderr)
    for target, counts in comparison["summary"].items():
        print(
            f"{target}: status_mismatches={counts['status_mismatches']} "
            f"missing_keys={counts['missing_keys']} (steps={counts['steps_with_missing_keys']}) "
            f"extra_keys={counts['extra_keys']} type_mismatches={counts['type_mismatches']} "
            f"value_mismatches={counts['value_mismatches']} failed_steps={counts['failed_steps']}",
            file=sys.stderr,
        )
    return 1 if comparison["failed"] else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
