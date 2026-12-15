#!/usr/bin/env python3
"""Compare compressed OCI layers in two WildString multi-platform releases."""

import argparse
import json
import subprocess  # nosec B404 - fixed Docker command without a shell

ARCHITECTURES = ("amd64", "arm64")
APP_BUDGET = 3_000_000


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
        "| 平台 | 镜像层合计 | 可复用 | 新增层数 | 预计下载 |",
        "| --- | ---: | ---: | ---: | ---: |",
    ]
    for arch, layers in after.items():
        new = layers.keys() - before[arch].keys()
        total = sum(layers.values())
        delta = sum(layers[key] for key in new)
        flag = " ⚠️" if delta > APP_BUDGET else ""
        lines.append(
            f"| linux/{arch} | {total / 1e6:.2f} MB | {(total - delta) / 1e6:.2f} MB "
            f"| {len(new)} | {delta / 1e6:.2f} MB{flag} |"
        )
    lines.extend(
        [
            "",
            "按本机已有上版同架构镜像、压缩层摘要去重估算，不含清单、配置和重试流量。",
            f"⚠️ 表示超过普通应用升级目标 {APP_BUDGET // 1_000_000} MB，请核对依赖更新或缓存命中情况。",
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
