"""Tests verifying the CI Web E2E shard partition matches Makefile and ci.yml."""

from __future__ import annotations

import re
import sys
from collections import defaultdict
from pathlib import Path
from unittest.mock import patch

import pytest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import run_web_ci_shard  # noqa: E402

from web_suites import SUITES  # noqa: E402


def test_shards_cover_every_web_target_completely() -> None:
    parts: dict[str, list[str | None]] = defaultdict(list)
    slugs: list[str] = []
    for entries in run_web_ci_shard.SHARDS.values():
        for target, slug, part in entries:
            parts[target].append(part)
            slugs.append(slug)

    assert set(parts) == {"test-web", *SUITES}
    assert len(slugs) == len(set(slugs))
    for target, shards in parts.items():
        if shards == [None]:
            continue
        parsed = sorted(tuple(int(n) for n in item.split("/")) for item in shards if item)
        assert len(parsed) == len(shards), f"{target} mixes sharded and unsharded entries"
        total = parsed[0][1]
        assert total > 1
        assert parsed == [(idx, total) for idx in range(1, total + 1)], (
            f"{target} has incomplete shards: {shards}"
        )


@pytest.mark.skipif(
    not (ROOT / ".github/workflows/ci.yml").is_file(),
    reason="the container test image omits .github; the host run covers this",
)
def test_ci_workflow_matrix_matches_shard_count() -> None:
    ci_text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
    match = re.search(r"web_shard:[\s\S]*?matrix:\s*\n\s*shard:\s*\[([^\]]+)\]", ci_text)
    assert match is not None
    indices = [int(item.strip()) for item in match.group(1).split(",")]
    assert indices == sorted(run_web_ci_shard.SHARDS)


def test_special_specs_have_one_fixture_and_cover_podcast_cases() -> None:
    specs = [spec for _, files in SUITES.values() for spec in files]
    assert len(specs) == len(set(specs))
    env, podcast = SUITES["test-podcast-web"]
    assert env["WILDSTRING_TEST_PODCAST"] == "1"
    assert {
        "podcast-player.spec.ts",
        "podcast-favorite-challenge.spec.ts",
        "cast-output.spec.ts",
    } <= set(podcast)


def test_shards_reuse_the_shared_build() -> None:
    with patch.object(run_web_ci_shard.subprocess, "run") as run:
        for index in run_web_ci_shard.SHARDS:
            run_web_ci_shard.run_shard(index)
    commands = [call.args[0] for call in run.call_args_list]
    assert {command[1] for command in commands} == {"test-web", *SUITES}
    assert all("SKIP_WEB_BUILD=1" in command for command in commands)


def test_invalid_shard_is_rejected() -> None:
    with pytest.raises(SystemExit, match="shard must be between"):
        run_web_ci_shard.run_shard(run_web_ci_shard.SHARD_COUNT)
