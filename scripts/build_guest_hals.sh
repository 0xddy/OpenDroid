#!/usr/bin/env bash
# Builds OpenDroid's standalone ARM64 guest binaries (R04 su, R06 ISensors AIDL HAL,
# R07 ICameraProvider AIDL HAL) using Android NDK + SDK build-tools (no AOSP checkout)
# and stages them + init .rc / VINTF manifest fragments into app/src/main/assets/guest/.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/AndroidDev/sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-$SDK/ndk/27.3.13750724}"
if [ ! -d "$NDK_DIR" ]; then
    NDK_DIR="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
fi
[ -d "$NDK_DIR" ] || { echo "Android NDK not found under $SDK/ndk" >&2; exit 1; }

PREBUILT_DIR=""
for cand in darwin-x86_64 linux-x86_64; do
    if [ -d "$NDK_DIR/toolchains/llvm/prebuilt/$cand/bin" ]; then
        PREBUILT_DIR="$NDK_DIR/toolchains/llvm/prebuilt/$cand"
        break
    fi
done
[ -n "$PREBUILT_DIR" ] || { echo "NDK LLVM prebuilt toolchain not found under $NDK_DIR" >&2; exit 1; }
BIN="$PREBUILT_DIR/bin"

AIDL_BIN=""
for bt in 35.0.0 36.0.0; do
    if [ -x "$SDK/build-tools/$bt/aidl" ]; then
        AIDL_BIN="$SDK/build-tools/$bt/aidl"
        break
    fi
done
if [ -z "$AIDL_BIN" ]; then
    AIDL_BIN="$(find "$SDK/build-tools" -maxdepth 2 -name aidl -perm -111 2>/dev/null | sort -V | tail -n 1 || true)"
fi
[ -x "$AIDL_BIN" ] || { echo "aidl compiler not found under $SDK/build-tools" >&2; exit 1; }

BINDER_CPP_HDR=""
for plat in android-36 android-35 android-34 android-33; do
    if [ -d "$SDK/platforms/$plat/optional/libbinder_ndk_cpp" ]; then
        BINDER_CPP_HDR="$SDK/platforms/$plat/optional/libbinder_ndk_cpp"
        break
    fi
done
[ -d "$BINDER_CPP_HDR" ] || { echo "libbinder_ndk_cpp headers not found under $SDK/platforms/*/optional" >&2; exit 1; }

WORK_BASE="${OPENDROID_GUEST_BUILD_DIR:-$HOME/AndroidDev/builds/OpenDroid/guest-build}"
CAM_WORK="$WORK_BASE/aosp-camera"
OUT_DIR="$WORK_BASE/out"
ASSETS_DIR="${OPENDROID_GUEST_ASSETS_DIR:-$ROOT_DIR/engine/guest-hals/build/generated/guestAssets/guest}"
while [ $# -gt 0 ]; do
    case "$1" in
        --out-dir)
            ASSETS_DIR="$2"
            shift 2
            ;;
        *)
            shift
            ;;
    esac
done
mkdir -p "$OUT_DIR" "$ASSETS_DIR"

echo "[guest-hals] SDK=$SDK NDK=$NDK_DIR"

# 1. R04: opendroid-su (pure C, ARM64 PIE, API 29+)
echo "[guest-hals] Building opendroid-su (R04)..."
"$BIN/aarch64-linux-android29-clang" \
    -O2 -Wall -Wextra -fPIE -pie -Wl,-z,max-page-size=16384 \
    -I"$ROOT_DIR/guest/common" -I"$ROOT_DIR/third_party/wayondroid/app/src/main/cpp/utils" \
    -o "$OUT_DIR/opendroid-su" \
    "$ROOT_DIR/guest/su/opendroid_su.c"
"$BIN/llvm-strip" "$OUT_DIR/opendroid-su"

"$BIN/aarch64-linux-android29-clang" -O2 -Wall -Wextra -fPIE -pie -Wl,-z,max-page-size=16384 \
    -o "$OUT_DIR/system_heap_probe" "$ROOT_DIR/guest/diagnostics/system_heap.c"
"$BIN/llvm-strip" "$OUT_DIR/system_heap_probe"

# 2. R06: android.hardware.sensors-service.multihal (AIDL ISensors/default, ARM64 PIE, API 33)
echo "[guest-hals] Building android.hardware.sensors-service.multihal (R06 all sensors)..."
"$BIN/aarch64-linux-android33-clang++" \
    -std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384 \
    -I"$ROOT_DIR/guest/common" -I"$ROOT_DIR/third_party/wayondroid/app/src/main/cpp/utils" \
    -o "$OUT_DIR/android.hardware.sensors-service.multihal" \
    "$ROOT_DIR/guest/hals/sensors/opendroid_sensors.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT_DIR/android.hardware.sensors-service.multihal"

# 2b. R05: android.hardware.gnss-service (AIDL IGnss/default v2, non-mock hardware GPS)
echo "[guest-hals] Building android.hardware.gnss-service (R05 AIDL GNSS)..."
"$BIN/aarch64-linux-android33-clang++" \
    -std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384 \
    -I"$ROOT_DIR/guest/common" -I"$ROOT_DIR/third_party/wayondroid/app/src/main/cpp/utils" \
    -o "$OUT_DIR/android.hardware.gnss-service" \
    "$ROOT_DIR/guest/hals/gnss/gnss_hal.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT_DIR/android.hardware.gnss-service"

# 2c. Battery/Health: android.hardware.health-service (AIDL IHealth/default v1)
echo "[guest-hals] Building android.hardware.health-service (Battery/Health HAL)..."
"$BIN/aarch64-linux-android33-clang++" \
    -std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384 \
    -I"$ROOT_DIR/guest/common" -I"$ROOT_DIR/third_party/wayondroid/app/src/main/cpp/utils" \
    -o "$OUT_DIR/android.hardware.health-service" \
    "$ROOT_DIR/guest/hals/health/health_hal.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT_DIR/android.hardware.health-service"

# 2d. Vibrator: android.hardware.vibrator-service (AIDL IVibrator/default v2)
echo "[guest-hals] Building android.hardware.vibrator-service (Vibrator HAL)..."
"$BIN/aarch64-linux-android33-clang++" \
    -std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384 \
    -I"$ROOT_DIR/guest/common" -I"$ROOT_DIR/third_party/wayondroid/app/src/main/cpp/utils" \
    -o "$OUT_DIR/android.hardware.vibrator-service" \
    "$ROOT_DIR/guest/hals/vibrator/vibrator_hal.cpp" \
    -lbinder_ndk -ldl -llog -pthread
"$BIN/llvm-strip" "$OUT_DIR/android.hardware.vibrator-service"

# 2e. R07 companion: gralloc.sw_ext.so (adds YCbCr_420_888 + BLOB/JPEG + lock_ycbcr for software rendering)
echo "[guest-hals] Building gralloc.sw_ext.so (R07 software gralloc)..."
"$BIN/aarch64-linux-android29-clang" \
    -O2 -Wall -Wextra -fPIC -fvisibility=hidden -shared -Wl,-z,max-page-size=16384 \
    -o "$OUT_DIR/gralloc.sw_ext.so" \
    "$ROOT_DIR/guest/hals/gralloc/opendroid_gralloc_sw.c" -ldl
"$BIN/llvm-strip" "$OUT_DIR/gralloc.sw_ext.so"

# 2f. LSPosed / Vector Zygote native bridge (ARM64 16 KB aligned, zero fingerprints, no libc++_shared dep)
echo "[guest-hals] Building libzygote_bridge.so (LSPosed/Vector Zygote bridge)..."
"$BIN/aarch64-linux-android33-clang++" \
    -std=c++17 -O2 -Wall -Wextra -fno-exceptions -fno-rtti -nostdlib++ \
    -fPIC -fvisibility=hidden -shared -Wl,-z,max-page-size=16384 \
    -o "$OUT_DIR/libzygote_bridge.so" \
    "$ROOT_DIR/guest/lsposed/zygote_bridge.cpp" -ldl -llog
"$BIN/llvm-strip" "$OUT_DIR/libzygote_bridge.so"

# 3. R07: opendroid-camera (AIDL ICameraProvider/internal/0, ARM64 PIE, API 33)
echo "[guest-hals] Preparing Android 13 Apache-2.0 Camera AIDL interfaces..."
if [ ! -f "$CAM_WORK/done" ]; then
    rm -rf "$CAM_WORK"
    mkdir -p "$CAM_WORK/api" "$CAM_WORK/cpp" "$CAM_WORK/h"
    fetch_sparse() {
        local repo="$1"
        local dest="$2"
        shift 2
        git clone -q --depth 1 --filter=blob:none --sparse -b lineage-20.0 "https://github.com/LineageOS/$repo" "$CAM_WORK/$dest"
        git -C "$CAM_WORK/$dest" sparse-checkout set "$@"
    }
    fetch_sparse android_hardware_interfaces hardware camera graphics/common/aidl common
    fetch_sparse android_system_media media camera/include

    roots=(
        camera/common/aidl/aidl_api/android.hardware.camera.common/1
        camera/device/aidl/aidl_api/android.hardware.camera.device/1
        camera/metadata/aidl/aidl_api/android.hardware.camera.metadata/1
        camera/provider/aidl/aidl_api/android.hardware.camera.provider/1
        common/aidl/aidl_api/android.hardware.common/2
        common/fmq/aidl/aidl_api/android.hardware.common.fmq/1
        graphics/common/aidl/aidl_api/android.hardware.graphics.common/3
    )
    for r in "${roots[@]}"; do
        cp -R "$CAM_WORK/hardware/$r/android" "$CAM_WORK/api/"
    done
    (
        cd "$CAM_WORK/api"
        for r in "${roots[@]}"; do
            ver="${r##*/}"
            hash="$(tail -n 1 "$CAM_WORK/hardware/$r/.hash" | tr -d '\r\n')"
            aidl_files=()
            while IFS= read -r f; do
                aidl_files+=("$f")
            done < <(cd "$CAM_WORK/hardware/$r" && find ./android -name '*.aidl' | sort)
            "$AIDL_BIN" --lang=ndk --structured --stability vintf --min_sdk_version 33 \
                --version "$ver" --hash "$hash" -I. -o ../cpp -h ../h "${aidl_files[@]}"
        done
    )
    touch "$CAM_WORK/done"
fi

echo "[guest-hals] Building opendroid-camera (R07)..."
mkdir -p "$CAM_WORK/aarch64/lib"
SYS_LIB="$PREBUILT_DIR/sysroot/usr/lib/aarch64-linux-android/33"

make_stub() {
    local lib="$1"
    shift
    {
        if [ -f "$SYS_LIB/$lib.so" ]; then
            "$BIN/llvm-nm" -D --defined-only --format=just-symbols "$SYS_LIB/$lib.so" | tr -d '\r' | sed 's/@.*//'
        fi
        printf '%s\n' "$@"
    } | sort -u | sed 's/.*/void &(void) {}/' > "$CAM_WORK/aarch64/$lib.c"
    "$BIN/clang" --target=aarch64-linux-android33 -w -fno-builtin -shared -nostdlib \
        -Wl,-soname,"$lib.so" -o "$CAM_WORK/aarch64/lib/$lib.so" "$CAM_WORK/aarch64/$lib.c"
}

make_stub libbinder_ndk \
    AIBinder_markVintfStability AServiceManager_addService \
    ABinderProcess_setThreadPoolMaxThreadCount ABinderProcess_startThreadPool ABinderProcess_joinThreadPool
make_stub libnativewindow AHardwareBuffer_createFromHandle
make_stub libcamera_metadata \
    allocate_camera_metadata free_camera_metadata add_camera_metadata_entry sort_camera_metadata \
    get_camera_metadata_size get_camera_metadata_entry_count get_camera_metadata_ro_entry \
    validate_camera_metadata_structure

CAM_CXX=(
    "$BIN/clang++" --target=aarch64-linux-android33 -std=c++20 -O2 -fPIC
    -fvisibility=hidden -ffunction-sections -fno-rtti -Wall -Werror=return-type
    -I"$ROOT_DIR/guest/hals/camera/include"
    -I"$ROOT_DIR/guest/common"
    -I"$CAM_WORK/h"
    -I"$CAM_WORK/media/camera/include"
    -I"$BINDER_CPP_HDR"
)

if [ ! -f "$CAM_WORK/aarch64/api.a" ]; then
    (
        cd "$CAM_WORK"
        pids=()
        wait_batch() {
            local rc=0
            for pid in "${pids[@]}"; do
                if ! wait "$pid"; then
                    rc=1
                fi
            done
            pids=()
            return "$rc"
        }
        while IFS= read -r f; do
            obj="aarch64/$(echo "${f#cpp/}" | tr / _).o"
            "${CAM_CXX[@]}" -w -c "$f" -o "$obj" &
            pids+=("$!")
            if [ "${#pids[@]}" -ge 8 ]; then
                wait_batch || exit 1
            fi
        done < <(find cpp -name '*.cpp' | sort)
        wait_batch || exit 1
        rm -f aarch64/api.a.tmp
        "$BIN/llvm-ar" rcs aarch64/api.a.tmp aarch64/*.o
        mv -f aarch64/api.a.tmp aarch64/api.a
    )
fi

"${CAM_CXX[@]}" -fno-exceptions -c "$ROOT_DIR/guest/hals/camera/opendroid_camera.cpp" -o "$CAM_WORK/aarch64/opendroid_camera.o"
"$BIN/clang++" --target=aarch64-linux-android33 -static-libstdc++ -pie -Wl,--gc-sections -Wl,-z,max-page-size=16384 \
    -o "$CAM_WORK/aarch64/opendroid-camera" \
    "$CAM_WORK/aarch64/opendroid_camera.o" "$CAM_WORK/aarch64/api.a" \
    "$CAM_WORK/aarch64/lib/libbinder_ndk.so" \
    "$CAM_WORK/aarch64/lib/libnativewindow.so" \
    "$CAM_WORK/aarch64/lib/libcamera_metadata.so" \
    -llog
"$BIN/llvm-strip" -o "$OUT_DIR/android.hardware.camera.provider-service" "$CAM_WORK/aarch64/opendroid-camera"

# 4. Stage neutral-named binaries + init rc + VINTF XML fragments into APK assets
rm -f "$ASSETS_DIR"/*
cp "$OUT_DIR/opendroid-su" "$ASSETS_DIR/su"
cp "$OUT_DIR/system_heap_probe" "$ASSETS_DIR/"
cp "$OUT_DIR/android.hardware.sensors-service.multihal" "$ASSETS_DIR/"
cp "$OUT_DIR/android.hardware.gnss-service" "$ASSETS_DIR/"
cp "$OUT_DIR/android.hardware.health-service" "$ASSETS_DIR/"
cp "$OUT_DIR/android.hardware.vibrator-service" "$ASSETS_DIR/"
cp "$OUT_DIR/android.hardware.camera.provider-service" "$ASSETS_DIR/"
cp "$OUT_DIR/gralloc.sw_ext.so" "$ASSETS_DIR/"
cp "$OUT_DIR/libzygote_bridge.so" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/sensors/android.hardware.sensors@1.0-service.waydroid.rc" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/sensors/opendroid-sensors.xml" "$ASSETS_DIR/android.hardware.sensors-service.xml"
cp "$ROOT_DIR/guest/hals/gnss/android.hardware.gnss-service.rc" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/gnss/android.hardware.gnss-service.xml" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/health/android.hardware.health@2.0-service.waydroid.rc" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/health/android.hardware.health-service.xml" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/vibrator/android.hardware.vibrator@1.0-service.waydroid.rc" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/vibrator/android.hardware.vibrator-service.xml" "$ASSETS_DIR/"
cp "$ROOT_DIR/guest/hals/camera/opendroid-camera.rc" "$ASSETS_DIR/android.hardware.camera.provider-service.rc"
cp "$ROOT_DIR/guest/hals/camera/opendroid-camera.xml" "$ASSETS_DIR/android.hardware.camera.provider-service.xml"

# The Android 16 container uses its own app installer instead of the Linux
# desktop bridge. Keep the original signed Lineage framework intact.
RRO="$ROOT_DIR/guest/lineage-services"
BT="$(dirname "$AIDL_BIN")"
WORK="$WORK_BASE/lineage-services"
mkdir -p "$WORK"
"$BT/aapt2" compile --dir "$RRO/res" -o "$WORK/res.zip"
"$BT/aapt2" link --manifest "$RRO/AndroidManifest.xml" --no-resource-removal --no-resource-deduping \
    -I "$SDK/platforms/android-36/android.jar" -o "$WORK/unsigned.apk" "$WORK/res.zip"
"$BT/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
# Local build identity only. No platform signature, shared UID, code or permissions.
if [ ! -f "$WORK/overlay.p12" ]; then
    keytool -genkeypair -keystore "$WORK/overlay.p12" -storetype PKCS12 -alias overlay \
        -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=OpenDroid Resource Overlay"
fi
"$BT/apksigner" sign --ks "$WORK/overlay.p12" --ks-pass pass:android --v4-signing-enabled false \
    --out "$ASSETS_DIR/OpenDroidServices.apk" "$WORK/aligned.apk"

ls -lh "$ASSETS_DIR"
echo "[guest-hals] Done!"
