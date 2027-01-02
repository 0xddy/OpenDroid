#!/usr/bin/env bash
# Run standalone ARM64 tests. Does not install or alter an APK.
set -euo pipefail
if [[ $# -ne 2 ]]; then
    echo "Usage: ANDROID_NDK_HOME=/path/to/ndk $0 DEVICE_SERIAL OUTPUT_DIR" >&2
    exit 1
fi
serial="$1"
mkdir -p "$2"
out="$(cd "$2" && pwd)"
cd "$(dirname "$0")/../.."
wayondroid=third_party/wayondroid
cache="${OPENDROID_ADDONS_CACHE:-$HOME/AndroidDev/addons-cache}/gpu"
ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_NDK_HOME}/ndk/27.3.13750724}"
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Unsupported host" >&2; exit 1 ;;
esac
tools="$ndk/toolchains/llvm/prebuilt/$host/bin"
cxx=("$tools/aarch64-linux-android29-clang++" -O2 -std=c++17 -static-libstdc++)
device=(adb -s "$serial")
[[ "$("${device[@]}" shell -T getprop ro.product.cpu.abi)" == arm64-v8a ]]
work="$(mktemp -d)"
remote=
cleanup() {
    if [[ -n "$remote" ]]; then
        "${device[@]}" shell "cd $remote && rm -f completion cursor fixed-sweep notified-sweep && rmdir $remote" || true
    fi
    rm -rf "$work"
}
trap cleanup EXIT
python3 -B - "$cache" "$work" <<'PY'
from pathlib import Path
import sys
sys.path.insert(0, "scripts")
from build_guest_vulkan import prepare_mesa
prepare_mesa(*map(Path, sys.argv[1:]))
PY
mesa="$work/mesa/src/gfxstream/aemu"
mkdir "$work/fixed"
git -C "$wayondroid" show 40be2a8e2f8d80ac93f75e3843abdde26f3c5050:gpu/asg_progress.h >"$work/fixed/asg_progress.h"
"${cxx[@]}" -I"$wayondroid/gpu" scripts/native_tests/test_asg_completion.cpp -o "$work/completion"
for policy in fixed notified; do
    headers="$work/fixed"
    if [[ "$policy" == notified ]]; then headers="$wayondroid/gpu"; fi
    "${cxx[@]}" -I"$headers" -I"$mesa/include" scripts/native_tests/test_asg_progress.cpp "$mesa/ring_buffer.cpp" -o "$work/$policy-sweep"
done
"${cxx[@]}" -I"$mesa/include" scripts/bench/benchmark_asg_cursor.cpp "$mesa/ring_buffer.cpp" -o "$work/cursor"
"$tools/llvm-objdump" -d --no-show-raw-insn "$work/cursor" |
    sed -n '/<cursor_cpp>:/,/^$/p; /<cursor_asm>:/,/^$/p' >"$out/cursor-asm.txt"
remote="$("${device[@]}" shell -T 'mktemp -d /data/local/tmp/od-asg-XXXXXXXX')"
[[ "$remote" =~ ^/data/local/tmp/od-asg-[a-zA-Z0-9]+$ ]] || { remote=; exit 1; }
"${device[@]}" push "$work"/{completion,cursor,fixed-sweep,notified-sweep} "$remote/"
"${device[@]}" shell -T "cd $remote && chmod 700 cursor completion fixed-sweep notified-sweep && ./completion && ./cursor" >"$out/cursor.csv"
"${device[@]}" shell -T "cd $remote && ./notified-sweep" >"$out/progress.csv"
"${device[@]}" shell -T "cd $remote && ./notified-sweep --windows" >"$out/windows.csv"
[[ $(wc -l < "$out/windows.csv") -eq 37 ]]
"${device[@]}" shell -T "cd $remote && sh -s" >"$out/sweep.csv" <<'SH'
set -e
echo policy,trial,workload,elapsed_ms,receiver_cpu_ms
for i in 1 2 3 4 5 6 7 8 9 10 11 12; do
    if [ $((i%2)) -eq 0 ]; then order="notified fixed"; else order="fixed notified"; fi
    for policy in $order; do
        raw=$(./$policy-sweep --sweep) || exit 1
        echo "$raw" | sed "s/^/$policy,$i,/"
    done
done
SH
[[ $(wc -l < "$out/sweep.csv") -eq 73 && $(wc -l < "$out/cursor.csv") -eq 73 ]]
