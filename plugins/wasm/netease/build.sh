#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET_DIR="${CARGO_TARGET_DIR:-$SCRIPT_DIR/target}"
DIST_DIR="${DIST_DIR:-$SCRIPT_DIR/dist}"

cargo build --manifest-path "$SCRIPT_DIR/Cargo.toml" \
  --target wasm32-wasip1 \
  --release \
  --target-dir "$TARGET_DIR"

WASM_SRC="$TARGET_DIR/wasm32-wasip1/release/plugin.wasm"
STAGE_DIR="$(mktemp -d)"
trap 'rm -rf "$STAGE_DIR"' EXIT

cp "$SCRIPT_DIR/manifest.json" "$STAGE_DIR/manifest.json"
cp "$WASM_SRC" "$STAGE_DIR/plugin.wasm"

mkdir -p "$DIST_DIR"
OUT_ZIP="$DIST_DIR/wildstring-netease-3.0.0.zip"
rm -f "$OUT_ZIP"
(cd "$STAGE_DIR" && zip -9 -X "$OUT_ZIP" manifest.json plugin.wasm)

echo "Built $OUT_ZIP"
