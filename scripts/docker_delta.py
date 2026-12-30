#!/usr/bin/env python3
"""Compare compressed OCI layers in two WildString multi-platform releases."""

import argparse
import json
import subprocess  # nosec B404 - fixed Docker command without a shell

ARCHITECTURES = ("amd64", "arm64")
WEB_BUDGET = 3_000_000
GO_BUDGET = 12_000_000


def manifest(image: str, ref: str) -> dict:
    target = f"{image}@{ref}" if ref.startswith("sha256:") else f"{image}:{ref}"
    result = subprocess.run(  # nosec B603 B607 - fixed Docker command without a shell
        ["docker", "buildx", "imagetools", "inspect", "--raw", target],
        stdout=subprocess.PIPE,
        check=True,
        timeout=30,
    )
    return json.loads(result.stdout)


def release_layers(image: str, ref: str) -> dict[str, dict[str, int]]:
    index = manifest(image, ref)
    digests = {
        entry["platform"]["architecture"]: entry["digest"]
        for entry in index["manifests"]
        if entry.get("platform", {}).get("os") == "linux"
    }
    layers = {}
    for arch in ARCHITECTURES:
        if arch not in digests:
            raise ValueError(f"{ref} 缺少 linux/{arch} 清单")
        items = manifest(image, digests[arch])["layers"]
        layers[arch] = {layer["digest"]: layer["size"] for layer in items}
    return layers


def report(image: str, previous: str, current: str) -> str:
    before = release_layers(image, previous)
    after = release_layers(image, current)
    lines = [
        f"### Docker 增量下载估算（相对 `{previous}`）",
        "",
        "| 平台 | 镜像层合计 | 可复用 | 新增层数 | 预计下载 | 本次变化 |",
        "| --- | ---: | ---: | ---: | ---: | --- |",
    ]
    for arch, layers in after.items():
        new = layers.keys() - before[arch].keys()
        total = sum(layers.values())
        delta = sum(layers[key] for key in new)
        # The runtime ends with two COPY --link layers, Go then Web.
        # Compare digests, so moving a shared layer does not charge for it twice.
        binary, web = list(layers)[-2:]
        if binary in new:
            kind, budget = "含 Go", GO_BUDGET
        elif new - {web}:
            kind, budget = "基础或媒体工具", GO_BUDGET
        else:
            kind, budget = "仅 Web" if new else "无变化", WEB_BUDGET
        flag = " ⚠️" if delta > budget else ""
        lines.append(
            f"| linux/{arch} | {total / 1e6:.2f} MB | {(total - delta) / 1e6:.2f} MB "
            f"| {len(new)} | {delta / 1e6:.2f} MB{flag} | {kind} |"
        )
    lines.extend(
        [
            "",
            "按本机已有上版同架构镜像、压缩层摘要去重估算，不含清单、配置和重试流量。",
            f"仅 Web 层目标 ≤ {WEB_BUDGET // 1_000_000} MB，含 Go 二进制目标 ≤ {GO_BUDGET // 1_000_000} MB。",
            "⚠️ 表示超过对应目标。基础或媒体工具变更按较高阈值提示，需另核对系统层。",
        ]
    )
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image")
    parser.add_argument("previous")
    parser.add_argument("current")
    args = parser.parse_args()
    print(report(args.image, args.previous, args.current))
