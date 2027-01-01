#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

echo "=== [1/5] Pre-build Wayondroid submodule verification ==="
bash scripts/verify_submodule.sh

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK_DIR" ] && [ -f local.properties ]; then
  SDK_DIR="$(sed -n 's/^sdk.dir=//p' local.properties)"
fi

echo "=== [2/5] Running native APEX, dual-page ROM and all 13 module unit test suites ==="
ANDROID_HOME="$SDK_DIR" python3 third_party/wayondroid/app/src/main/cpp/tests/native/test_apex.py
bash -n tools/rom-builder/build.sh
python3 -B scripts/test_vulkan_dispatch.py --cache "${OPENDROID_ADDONS_CACHE:-$HOME/AndroidDev/addons-cache}/gpu"
python3 -B scripts/test_guest_vulkan.py --cache "${OPENDROID_ADDONS_CACHE:-$HOME/AndroidDev/addons-cache}/gpu"
python3 -B scripts/test_prepare_r14_host.py -b
python3 -B scripts/test_prepare_bundled_addons.py -b
python3 -B scripts/test_benchmark_async_engine.py -b
python3 -B scripts/test_benchmark_pacing.py -b
python3 -B scripts/test_benchmark_game.py -b
ANDROID_HOME="$SDK_DIR" python3 -B tools/rom-builder/test_package.py -b
./gradlew \
  :engine:api:test \
  :engine:wayondroid:testDebugUnitTest \
  :engine:guest-hals:testDebugUnitTest \
  :engine:runtime:testDebugUnitTest \
  :core:image-manager:test \
  :core:permission-manager:test \
  :core:instance-manager:test \
  :bridge:location:test \
  :bridge:sensors:test \
  :bridge:camera:test \
  :bridge:audio:test \
  :bridge:android:testDebugUnitTest \
  :app:testDebugUnitTest

echo "=== [3/5] Building standalone OpenDroid & Probe debug APKs ==="
./gradlew :app:assembleDebug :samples:probe:assembleDebug

echo "=== [4/5] Verifying APK packaging, 16 KB ELF alignment, Manifest isolation and guest binaries ==="
find_debug_apk() {
  local module="$1" name="$2" candidate latest=""
  for candidate in \
    "$ROOT_DIR/$module/build/outputs/apk/debug/$name" \
    "${HOME}/AndroidDev/builds/OpenDroid/$module/outputs/apk/debug/$name"; do
    if [ -f "$candidate" ] && { [ -z "$latest" ] || [ "$candidate" -nt "$latest" ]; }; then
      latest="$candidate"
    fi
  done
  if [ -z "$latest" ]; then
    echo "ERROR: $name not found after assembleDebug" >&2
    return 1
  fi
  printf '%s\n' "$latest"
}

APP_APK="$(find_debug_apk app app-debug.apk)"
PROBE_APK="$(find_debug_apk samples/probe probe-debug.apk)"
PROBE_LISTING="$(unzip -Z1 "$PROBE_APK")"
if grep -Eq '^lib/|[.]so$' <<< "$PROBE_LISTING"; then
  echo "ERROR: Probe gained native libraries. Verify ELF and APK alignment before opting out of page size compatibility." >&2
  exit 1
fi

REQUIRED_LIBS=(
  "lib/arm64-v8a/libconscrypt_jni.so"
  "lib/arm64-v8a/libspake2.so"
  "lib/arm64-v8a/libvine_runtime.so"
  "lib/arm64-v8a/libopendroid_rootfs.so"
  "lib/arm64-v8a/libvine_helper.so"
  "lib/arm64-v8a/libtawcroot.so"
  "lib/arm64-v8a/libbinderd.so"
  "lib/arm64-v8a/libvine_wl.so"
  "lib/arm64-v8a/libvine_lmkd.so"
  "lib/arm64-v8a/libvine_apexd_shim.so"
  "lib/arm64-v8a/libvine_apex_service.so"
  "lib/arm64-v8a/libvine_hwc_pool.so"
  "lib/arm64-v8a/libvine_kernel_info.so"
  "lib/arm64-v8a/libvine_pulse.so"
  "lib/arm64-v8a/libvine_gralloc.so"
  "lib/arm64-v8a/libvine_kumquat.so"
  "lib/arm64-v8a/libgfxstream_backend.so"
  "lib/arm64-v8a/libvine_vk_gfxstream.so"
  "lib/arm64-v8a/libvine_egl_gfxstream.so"
  "lib/arm64-v8a/libvine_glesv1_gfxstream.so"
  "lib/arm64-v8a/libvine_glesv2_gfxstream.so"
  "lib/arm64-v8a/libc++_shared.so"
  "lib/arm64-v8a/libvine_vold_shim.so"
)

REQUIRED_GUEST_BINARIES=(
  "assets/guest/su"
  "assets/guest/system_heap_probe"
  "assets/guest/android.hardware.sensors-service.multihal"
  "assets/guest/android.hardware.gnss-service"
  "assets/guest/android.hardware.health-service"
  "assets/guest/android.hardware.vibrator-service"
  "assets/guest/android.hardware.camera.provider-service"
  "assets/guest/gralloc.sw_ext.so"
  "assets/guest/libzygote_bridge.so"
)

REQUIRED_BUNDLED_ADDONS=(
  "assets/addons/manifest.json"
  "assets/addons/gapps/gapps-api33.zip"
  "assets/addons/gapps/gapps-api36.zip"
  "assets/addons/lsposed/libvector_zygisk.so"
  "assets/addons/lsposed/libdaemon.so"
  "assets/addons/lsposed/libdobby.so"
  "assets/addons/lsposed/daemon.apk"
  "assets/addons/lsposed/manager.apk"
  "assets/addons/lsposed/framework/vector.dex"
  "assets/addons/lsposed/module.prop"
  "assets/addons/apps/AuroraStore.apk"
)

REQUIRED_GUEST_ASSETS=(
  "${REQUIRED_GUEST_BINARIES[@]}"
  "assets/guest/OpenDroidServices.apk"
  "assets/guest/android.hardware.sensors@1.0-service.waydroid.rc"
  "assets/guest/android.hardware.sensors-service.xml"
  "assets/guest/android.hardware.gnss-service.rc"
  "assets/guest/android.hardware.gnss-service.xml"
  "assets/guest/android.hardware.health@2.0-service.waydroid.rc"
  "assets/guest/android.hardware.health-service.xml"
  "assets/guest/android.hardware.vibrator@1.0-service.waydroid.rc"
  "assets/guest/android.hardware.vibrator-service.xml"
  "assets/guest/android.hardware.camera.provider-service.rc"
  "assets/guest/android.hardware.camera.provider-service.xml"
)

APK_LISTING="$(unzip -Z1 "$APP_APK")"
for lib in "${REQUIRED_LIBS[@]}"; do
  if ! grep -Fxq "$lib" <<< "$APK_LISTING"; then
    echo "ERROR: Required native binary missing from APK: $lib" >&2
    exit 1
  fi
done
for asset in "${REQUIRED_GUEST_ASSETS[@]}" "${REQUIRED_BUNDLED_ADDONS[@]}"; do
  if ! grep -Fxq "$asset" <<< "$APK_LISTING"; then
    echo "ERROR: Required guest/addon asset missing from APK: $asset" >&2
    exit 1
  fi
done

python3 -B scripts/verify_bundled_roms.py "$APP_APK"

python3 scripts/verify_elf_alignment.py "$APP_APK" \
  --ndk-dir "$SDK_DIR/ndk/27.3.13750724" --required "${REQUIRED_GUEST_BINARIES[@]}"

# This string check covers the listed overlay binaries only. The ROM is separate.
AUDIT_DIR="$(mktemp -d)"
trap 'rm -rf "$AUDIT_DIR"' EXIT
unzip -q "$APP_APK" "${REQUIRED_GUEST_BINARIES[@]}" -d "$AUDIT_DIR"
for bin in "${REQUIRED_GUEST_BINARIES[@]}"; do
  if strings "$AUDIT_DIR/$bin" | grep -qiE 'opendroid|waydroid|vos-|greycode'; then
    echo "ERROR: Container/emulator fingerprint string leaked in guest binary: $bin" >&2
    strings "$AUDIT_DIR/$bin" | grep -iE 'opendroid|waydroid|vos-|greycode' | head -n 5 >&2
    exit 1
  fi
done
echo "OK: Found ${#REQUIRED_LIBS[@]} required ARM64 libraries and ${#REQUIRED_GUEST_ASSETS[@]} guest overlay assets."
echo "OK: Checked ${#REQUIRED_GUEST_BINARIES[@]} overlay binaries for selected strings. Guest ROM and runtime notifications are outside this check."

AAPT2="$SDK_DIR/build-tools/36.0.0/aapt2"
if [ -x "$AAPT2" ]; then
  OVERLAY="$AUDIT_DIR/OpenDroidServices.apk"
  unzip -p "$APP_APK" assets/guest/OpenDroidServices.apk > "$OVERLAY"
  "$(dirname "$AAPT2")/apksigner" verify "$OVERLAY"
  OVERLAY_MANIFEST="$("$AAPT2" dump xmltree "$OVERLAY" --file AndroidManifest.xml)"
  OVERLAY_RES="$("$AAPT2" dump resources "$OVERLAY")"
  if grep -Eq '(^classes.*[.]dex$|^lib/)' <<< "$(unzip -Z1 "$OVERLAY")" ||
     grep -Eq 'uses-permission|sharedUserId' <<< "$OVERLAY_MANIFEST" ||
     ! grep -Eq 'targetPackage.*="lineageos[.]platform"' <<< "$OVERLAY_MANIFEST" ||
     ! grep -Eq 'hasCode.*=false' <<< "$OVERLAY_MANIFEST" ||
     ! grep -Fq 'array/config_externalLineageServices' <<< "$OVERLAY_RES" ||
     ! grep -Fq '(array) size=7' <<< "$OVERLAY_RES" ||
     grep -Fq 'WayDroidService' <<< "$OVERLAY_RES"; then
    echo "ERROR: Unexpected LineageOS service overlay contents" >&2
    exit 1
  fi
  echo "OK: Signed resource-only LineageOS overlay with seven services."
  PROBE_MANIFEST="$("$AAPT2" dump xmltree "$PROBE_APK" --file AndroidManifest.xml)"
  # Android 16 encodes pageSizeCompat="disabled" as MANIFEST_OVERRIDE_DISABLED (64).
  if ! grep -Fq 'package="io.opendroid.probe"' <<< "$PROBE_MANIFEST" ||
     ! grep -Eq 'android:pageSizeCompat(\(0x[[:xdigit:]]+\))?=(64|0x40)$' <<< "$PROBE_MANIFEST"; then
    echo "ERROR: Expected io.opendroid.probe with android:pageSizeCompat=disabled" >&2
    exit 1
  fi
  echo "OK: Probe contains no native libraries and uses the device page size."
  MANIFEST_DUMP="$("$AAPT2" dump xmltree "$APP_APK" --file AndroidManifest.xml)"
  if ! grep -Fq 'package="io.opendroid.app"' <<< "$MANIFEST_DUMP"; then
    echo "ERROR: APK package is not io.opendroid.app" >&2
    exit 1
  fi
  if grep -Eq 'android[.]permission[.](READ_PHONE_STATE|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|WRITE_SECURE_SETTINGS)' <<< "$MANIFEST_DUMP"; then
    echo "ERROR: Unexpected phone, storage or privileged settings permission in the merged manifest" >&2
    exit 1
  fi
  if grep -qiE 'wayondroid|vineos|hexadecinull' <<< "$MANIFEST_DUMP"; then
    echo "ERROR: Upstream Wayondroid/VineOS component leaked into merged AndroidManifest.xml" >&2
    exit 1
  fi
  echo "OK: Host manifest passed package, permission and component name checks."
else
  echo "WARN: aapt2 not found at $AAPT2; skipped manifest dump check."
fi

echo "=== [5/5] Post-build Wayondroid submodule cleanliness check ==="
bash scripts/verify_submodule.sh
echo "ALL CHECKS PASSED."
