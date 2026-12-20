"""Benchmark contracts checked without Docker or external network access."""

import gzip
import io
import json
import shutil
import subprocess
import tarfile

import pytest

from benchmarks import compare, dataset, run


def test_layout_mixed_catalog_is_reproducible():
    rows = list(dataset.layout(600))
    assert rows == list(dataset.layout(600))
    assert len({dataset.track_path(row) for row in rows}) == 600
    assert {row["format"] for row in rows} == {"mp3", "flac", "m4a"}
    expected = dataset.expectations(600)
    assert (expected["tracks"], expected["albums"], expected["artists"]) == (
        600,
        30,
        20,
    )
    assert expected["buckets"] == {"A": 300, "B": 300}
    assert expected["search_tracks"] == 20
    assert sum("林声" in row["title"] for row in rows) == 1
    assert dataset.expectations(5000)["search_tracks"] == 167


@pytest.mark.skipif(shutil.which("ffmpeg") is None, reason="FFmpeg is required for audio encoding")
def test_encoded_fixture_and_cache_are_deterministic(tmp_path):
    first, second, third = (tmp_path / name for name in ("first", "second", "third"))
    cache = tmp_path / "cache"
    assert dataset.snapshot(first, 3) == dataset.snapshot(second, 3, cache)
    dataset.snapshot(third, 3, cache)
    for row in dataset.layout(3):
        path = dataset.track_path(row)
        assert (
            (first / path).read_bytes()
            == (second / path).read_bytes()
            == (third / path).read_bytes()
        )
        assert (first / path).stat().st_size > 65536
    path = dataset.track_path(next(dataset.layout(3)))
    stored = cache / f"music-v{dataset.VERSION}-3" / "music" / path
    stored.write_bytes(b"changed")
    with pytest.raises(ValueError, match="Changed synthetic cache file"):
        dataset.snapshot(tmp_path / "invalid", 3, cache)


def test_targets_and_default_adapters():
    result = run.targets(
        "python-1w=wildstring:dev python-2w=wildstring:py-opt go-pg=example/go:1 rust=example/rs:1,sqlite-native"
    )
    assert [entry.backend for entry in result] == [
        "sqlite",
        "sqlite",
        "postgres",
        "sqlite-native",
    ]
    assert [entry.workers for entry in result] == [1, 2, 1, 1]
    assert run.targets("other=demo,sqlite,3")[0].workers == 3


@pytest.mark.parametrize(
    "value",
    [
        "",
        "missing",
        "dup=a dup=b",
        "x=--privileged",
        "x=image,redis,1",
        "x=image,sqlite,0",
        "x=image,postgres,2",
        "x=image,sqlite-native,2",
        "x=image,sqlite,1,extra",
    ],
)
def test_bad_targets(value):
    with pytest.raises(ValueError):
        run.targets(value)


@pytest.mark.skipif(
    shutil.which("node") is None, reason="Node is required for the shared JS module"
)
def test_server_timing_parser():
    path = (run.ROOT / "k6" / "timing.mjs").as_uri()
    script = f"""
import {{ parseServerTiming }} from {json.dumps(path)};
const clean = parseServerTiming('db;dur=0, app; desc="route"; dur="12.25", total;dur=14.5');
const noisy = parseServerTiming('edge; dur=1, db;dur=-2, app;dur=Infinity, total;dur=3');
console.log(JSON.stringify([clean, noisy, parseServerTiming(undefined)]));
"""
    result = subprocess.run(  # nosec B603 B607: fixed local test runtime and script
        ["node", "--input-type=module", "-e", script],
        capture_output=True,
        text=True,
        check=True,
    )
    assert json.loads(result.stdout) == [
        {"db": 0, "app": 12.25, "total": 14.5},
        {"total": 3},
        {},
    ]


def test_report_markdown_for_multiple_targets_and_missing_timing():
    report = {
        "version": 1,
        "workload": {"seconds": 10},
        "dataset": {"tracks": 600},
        "targets": [
            {
                "target": {"name": "sample", "image": "test:1"},
                "idle": {"net_bytes": 30 * 2**20},
                "k6_exit_code": 0,
                "k6": {
                    "metrics": {
                        "open_loop_arrival_requests": {"values": {"count": 100}},
                        "open_loop_arrival_http_ms": {"values": {"p(95)": 5.31}},
                        "dropped_iterations": {"values": {"count": 3}},
                        "cover_grid_24_requests": {"values": {"count": 72}},
                        "cover_grid_24_cold_ms": {"values": {"avg": 60}},
                        "cover_grid_24_warm_ms": {"values": {"avg": 30}},
                        "cover_grid_24_304_ms": {"values": {"avg": 10}},
                    }
                },
            }
        ],
    }
    result = compare.render([("before|a", report), ("after", report)])
    assert "before\\|a / sample" in result and "after / sample" in result
    assert "| open_loop_arrival | 100 | 10.00 | — | 5.31 | — | — | — | — | 3 |" in result
    assert "| after / sample | 60.00 | 30.00 | 10.00 |" in result
    assert "30.00" in result
    with pytest.raises(ValueError, match="Unsupported"):
        compare.render([("wrong", {"version": 9})])


def test_archive_sizes_are_independent_of_docker_storage_driver():
    source = io.BytesIO()
    layer = b"compressed layer" * 100
    raw = b"legacy layer"
    manifest = json.dumps([{"Layers": ["blobs/gzip", "legacy/layer.tar"]}]).encode()
    with tarfile.open(fileobj=source, mode="w") as archive:
        for name, data in [
            ("blobs/gzip", gzip.compress(layer)),
            ("legacy/layer.tar", raw),
            ("manifest.json", manifest),
        ]:
            member = tarfile.TarInfo(name)
            member.size = len(data)
            archive.addfile(member, io.BytesIO(data))
    compressed, unpacked = run.archive_sizes(io.BytesIO(source.getvalue()))
    assert unpacked == len(layer) + len(raw)
    assert compressed == len(gzip.compress(source.getvalue(), compresslevel=6, mtime=0))
