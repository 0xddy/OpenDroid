#!/usr/bin/env bash
# Usage: bash build.sh all|sync|build 15|16 SOURCE_DIR [OUTPUT.vrom]
set -eo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
mode=$1
case "$2" in
    15) branch=lineage-22.2; sdk=35 ;;
    16) branch=lineage-23.2; sdk=36 ;;
    *) echo "Choose Android 15 or 16." >&2; exit 2 ;;
esac
case "$mode" in
    all|build) [[ "$4" == *.vrom && ! -e "$4" && ! -L "$4" ]] || {
        echo "Choose an unused .vrom output path." >&2; exit 2; } ;;
    sync) ;;
    *) echo "Use all, sync or build." >&2; exit 2 ;;
esac
[[ -n "$3" ]] || { echo "Missing source directory." >&2; exit 2; }
tree=$(realpath -m -- "$3")
output=$(realpath -m -- "${4:-out.vrom}")
jobs=${JOBS:-$(nproc)}
[[ "$jobs" =~ ^[1-9][0-9]*$ ]] || { echo "Invalid JOBS." >&2; exit 2; }
[[ "$tree" != *[[:space:]]* ]] || { echo "Use a source path without spaces." >&2; exit 2; }
check=()
if [[ $mode == build ]]; then check+=(--synced); fi
python3 "$here/preflight.py" "$tree" "${check[@]}"
if [[ $mode != build ]]; then
    mkdir -p "$tree"
    if [[ -n $(find "$tree" -mindepth 1 -maxdepth 1 -print -quit) ]]; then
        echo "sync needs an empty directory. Use build for an already patched tree." >&2
        exit 1
    fi
fi
cd "$tree"
exec 9>>.opendroid-build.lock
flock -n 9 || { echo "A build is already active here." >&2; exit 1; }
export WAYDROID_PATCH_SDK=$sdk
if [[ $mode != build ]]; then
    repo init -u https://github.com/LineageOS/android.git -b "$branch" --git-lfs --no-clone-bundle
    repo sync -c build/make
    # Use a local checkout so the manifest script finds this revision's XML files.
    git clone --depth=1 --branch "$branch" https://github.com/WayDroid-ATV/android_vendor_waydroid.git .repo/od-vendor
    bash .repo/od-vendor/manifest_scripts/generate-manifest.sh
    test -s .repo/local_manifests/02-waydroid.xml
    repo sync -c -j"$jobs" --fail-fast
    (
        source build/envsetup.sh
        if ! declare -F apply-waydroid-patches >/dev/null; then source vendor/extra/vendorsetup.sh; fi
        apply-waydroid-patches
    )
    repo manifest -r -o "$tree/opendroid-sources.xml"
    if [[ $mode == sync ]]; then exit 0; fi
fi
device=device/waydroid/waydroid/waydroid_arm64_only
product="$device/lineage_waydroid_arm64_only.mk"
board="$device/BoardConfig.mk"
for file in "$product" "$board" build/envsetup.sh vendor/lineage/vars/aosp_target_release; do
    [[ -f "$file" && ! -L "$file" ]] || { echo "Missing source file $file" >&2; exit 1; }
done
# Keep the upstream checkout reusable even if lunch or Ninja fails.
backup=$(mktemp -d "$tree/.od-config.XXXXXXXX")
cp -p "$product" "$backup/product"
cp -p "$board" "$backup/board"
restore_config() {
    cp -p "$backup/product" "$tree/$product"
    cp -p "$backup/board" "$tree/$board"
    rm -f "$backup/product" "$backup/board"
    rmdir "$backup"
}
trap restore_config EXIT
trap 'exit 130' INT TERM
python3 "$here/configure.py" "$product" "$board"
export ANDROID_USE_GAPPS=false
(
    source build/envsetup.sh
    source vendor/lineage/vars/aosp_target_release
    lunch "lineage_waydroid_arm64_only-${aosp_target_release:?}-userdebug"
    require_var() {
        local value
        value=$(build/soong/soong_ui.bash --dumpvar-mode "$1")
        if [[ $value != "$2" ]]; then echo "Expected $1=$2, got $value." >&2; exit 1; fi
    }
    require_var PLATFORM_SDK_VERSION "$sdk"
    require_var TARGET_ARCH arm64
    require_var TARGET_DEVICE waydroid_arm64_only
    require_var BOARD_SYSTEMIMAGE_FILE_SYSTEM_TYPE ext4
    require_var BOARD_VENDORIMAGE_FILE_SYSTEM_TYPE ext4
    require_var PRODUCT_MAX_PAGE_SIZE_SUPPORTED 16384
    require_var PRODUCT_NO_BIONIC_PAGE_SIZE_MACRO true
    build/soong/soong_ui.bash --make-mode -j"$jobs" systemimage vendorimage
    images=$(build/soong/soong_ui.bash --dumpvar-mode --abs PRODUCT_OUT)
    [[ -n "$images" && -s "$images/system.img" && -s "$images/vendor.img" ]] || exit 1
    python3 -B "$here/package.py" "$images" "$output" --api "$sdk"
)
