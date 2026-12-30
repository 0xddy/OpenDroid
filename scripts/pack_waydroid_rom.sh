#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
IMAGES_DIR="${1:-$ROOT_DIR/images}"
OUT_VROM="${2:-$IMAGES_DIR/od13.vrom}"

python3 "$ROOT_DIR/third_party/wayondroid/rom/package_vrom.py" \
    --kind waydroid \
    "$IMAGES_DIR" \
    "$OUT_VROM" \
    --name OpenDroid13 \
    --android-version 13 \
    --api-level 33
