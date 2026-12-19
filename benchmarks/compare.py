"""Render one or more versioned benchmark reports as Markdown."""

import argparse
import json
import os
import shlex
from pathlib import Path

SCENARIOS = (
    "tracks_page_c1",
    "tracks_page_c16",
    "chinese_search_c16",
    "browse_index_c16",
    "range_stream_c16",
    "cover_grid_24",
    "mixed_realistic",
    "open_loop_arrival",
)


def get(data, *keys):
    for key in keys:
        if not isinstance(data, dict):
            return None
        data = data.get(key)
    return data


def number(value, *, divisor=1, digits=2):
    return "—" if value is None else f"{value / divisor:.{digits}f}"


def cell(value):
    return (
        str(value).replace("\\", "\\\\").replace("|", "\\|").replace("\n", " ").replace("\r", " ")
    )


def table(headers, rows):
    return "\n".join(
        [
            "| " + " | ".join(map(cell, headers)) + " |",
            "| " + " | ".join("---" for _ in headers) + " |",
            *("| " + " | ".join(map(cell, row)) + " |" for row in rows),
        ]
    )


def metric(row, name, key):
    return get(row, "k6", "metrics", name, "values", key)


def render(reports):
    inventory, workloads, covers = [], [], []
    for label, report in reports:
        if report.get("version") != 1:
            raise ValueError(f"Unsupported benchmark report version: {label}")
        for row in report["targets"]:
            target = row["target"]
            name = f"{label} / {target['name']}"
            duration = get(report, "workload", "seconds")
            parity = (
                "failed"
                if row.get("error") or row.get("k6_exit_code")
                else "passed"
                if row.get("k6")
                else "—"
            )
            inventory.append(
                [
                    name,
                    target["image"],
                    report["dataset"]["tracks"],
                    parity,
                    number(get(row, "image", "save_gzip_bytes"), divisor=2**20),
                    number(get(row, "image", "unpacked_bytes"), divisor=2**20),
                    number(row.get("startup_first_seconds")),
                    number(row.get("startup_restart_seconds")),
                    number(get(row, "idle", "net_bytes"), divisor=2**20),
                    number(get(row, "loaded", "net_bytes"), divisor=2**20),
                    number(get(row, "after_workload", "net_bytes"), divisor=2**20),
                    number(row.get("cpu_ms_per_req")),
                    number(get(row, "import", "seconds")),
                    number(get(row, "import", "tracks_per_second")),
                    get(row, "database", "engine") or "—",
                    number(get(row, "database", "p95_ms"), digits=3),
                ]
            )
            for scenario in SCENARIOS:
                count = metric(row, f"{scenario}_requests", "count")
                if count is None:
                    continue
                elapsed = duration
                if scenario == "cover_grid_24":
                    batches = [
                        metric(row, f"cover_grid_24_{phase}_ms", "avg")
                        for phase in ("cold", "warm", "304")
                    ]
                    covers.append([name, *(number(value) for value in batches)])
                    elapsed = sum(value or 0 for value in batches) / 1000
                workloads.append(
                    [
                        name,
                        scenario,
                        int(count),
                        number(count / elapsed if elapsed else None),
                        *(
                            number(metric(row, f"{scenario}_http_ms", stat))
                            for stat in ("med", "p(95)", "p(99)")
                        ),
                        *(
                            number(metric(row, f"{scenario}_{phase}_ms", "p(95)"))
                            for phase in ("db", "app", "total")
                        ),
                        number(metric(row, "dropped_iterations", "count"), digits=0)
                        if scenario == "open_loop_arrival"
                        else "—",
                    ]
                )
    return (
        "\n\n".join(
            [
                "# WildString benchmark comparison",
                "## Containers and database",
                table(
                    [
                        "Run / target",
                        "Image",
                        "Tracks",
                        "Result",
                        "Image gzip MiB",
                        "Unpacked MiB",
                        "First ready s",
                        "Restart ready s",
                        "Idle MiB",
                        "Imported MiB",
                        "After load MiB",
                        "CPU ms / HTTP request",
                        "Import s",
                        "Import tracks/s",
                        "Database",
                        "DB page p95 ms",
                    ],
                    inventory,
                ),
                "## HTTP workloads",
                table(
                    [
                        "Run / target",
                        "Scenario",
                        "Requests",
                        "Requests/s",
                        "p50 ms",
                        "p95 ms",
                        "p99 ms",
                        "DB p95 ms",
                        "App p95 ms",
                        "Total p95 ms",
                        "Dropped arrivals",
                    ],
                    workloads,
                ),
                "## Cover batches",
                table(["Run / target", "Cold batch ms", "Warm batch ms", "304 batch ms"], covers),
            ]
        )
        + "\n"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", nargs="*", type=Path)
    args = parser.parse_args()
    paths = args.reports or [Path(value) for value in shlex.split(os.getenv("BENCH_COMPARE", ""))]
    if not paths:
        parser.error("Specify one or more JSON reports")
    print(render([(str(path), json.loads(path.read_text())) for path in paths]), end="")


if __name__ == "__main__":
    main()
