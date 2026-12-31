#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

amd64="x86_64-unknown-linux-musl"
arm64="aarch64-unknown-linux-musl"
armv7="armv7-unknown-linux-musleabihf"
rustup target add "$amd64" "$arm64" "$armv7"
RUSTFLAGS="-C target-feature=+crt-static" cargo zigbuild --locked --release -p wildstring-cast \
  --target "$amd64" --target "$arm64" --target "$armv7"

cd "${CARGO_TARGET_DIR:-target}"
mkdir -p dist
install -m 0755 "$amd64/release/wildstring-cast" dist/wildstring-cast-linux-amd64-musl
install -m 0755 "$arm64/release/wildstring-cast" dist/wildstring-cast-linux-arm64-musl
install -m 0755 "$armv7/release/wildstring-cast" dist/wildstring-cast-linux-armv7-musleabihf
cd dist
for binary in wildstring-cast-linux-*; do
  elf=$(readelf -l -d "$binary")
  if [[ "$elf" == *INTERP* || "$elf" == *NEEDED* ]]; then
    echo "$binary requires a dynamic loader or shared libraries" >&2
    exit 1
  fi
done
sha256sum wildstring-cast-linux-* > SHA256SUMS
