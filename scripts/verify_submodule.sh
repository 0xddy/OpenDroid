#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

ENGINE_DIR="third_party/wayondroid"

if [ ! -e "$ENGINE_DIR/.git" ]; then
    echo "ERROR: $ENGINE_DIR is not initialized. Run: git submodule update --init --recursive --checkout" >&2
    exit 1
fi

actual="$(git -C "$ENGINE_DIR" rev-parse HEAD)"
if git rev-parse --verify HEAD >/dev/null 2>&1; then
    expected="$(git rev-parse HEAD:"$ENGINE_DIR")"
    if [ "$actual" != "$expected" ]; then
        echo "ERROR: Submodule HEAD ($actual) does not match committed gitlink ($expected)" >&2
        exit 1
    fi
fi

dirty="$(git -C "$ENGINE_DIR" status --porcelain)"
if [ -n "$dirty" ]; then
    echo "ERROR: Submodule $ENGINE_DIR has uncommitted changes:" >&2
    echo "$dirty" >&2
    exit 1
fi

echo "OK: $ENGINE_DIR pinned at $actual and working tree is clean."
