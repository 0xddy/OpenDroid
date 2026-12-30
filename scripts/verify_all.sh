#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

echo "=== [1/5] Pre-build Wayondroid submodule verification ==="
bash scripts/verify_submodule.sh

echo "=== [2/5] Running all 13 module unit test suites ==="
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

echo "=== [4/5] Verifying APK native packaging, Manifest isolation, and zero-fingerprint guest binaries ==="
APP_APK=""
for candidate in \
  "$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk" \
  "${HOME}/AndroidDev/builds/OpenDroid/app/outputs/apk/debug/app-debug.apk"; do
  if [ -f "$candidate" ]; then
    APP_APK="$candidate"
    break
  fi
done

if [ -z "$APP_APK" ]; then
  echo "ERROR: app-debug.apk not found after assembleDebug" >&2
  exit 1
fi

REQUIRED_LIBS=(
  "lib/arm64-v8a/libvine_runtime.so"
  "lib/arm64-v8a/libopendroid_rootfs.so"
  "lib/arm64-v8a/libvine_helper.so"
  "lib/arm64-v8a/libtawcroot.so"
  "lib/arm64-v8a/libbinderd.so"
  "lib/arm64-v8a/libvine_wl.so"
  "lib/arm64-v8a/libvine_lmkd.so"
  "lib/arm64-v8a/libvine_pulse.so"
  "lib/arm64-v8a/libvine_gralloc.so"
  "lib/arm64-v8a/libvine_vold_shim.so"
)

REQUIRED_GUEST_BINARIES=(
  "assets/guest/su"
  "assets/guest/android.hardware.sensors-service.multihal"
  "assets/guest/android.hardware.gnss-service"
  "assets/guest/android.hardware.health-service"
  "assets/guest/android.hardware.vibrator-service"
  "assets/guest/android.hardware.camera.provider-service"
  "assets/guest/gralloc.sw_ext.so"
)

REQUIRED_GUEST_ASSETS=(
  "${REQUIRED_GUEST_BINARIES[@]}"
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

APK_LISTING="$(unzip -l "$APP_APK")"
for lib in "${REQUIRED_LIBS[@]}"; do
  if ! printf '%s\n' "$APK_LISTING" | grep -q "$lib"; then
    echo "ERROR: Required native binary missing from APK: $lib" >&2
    exit 1
  fi
done
for asset in "${REQUIRED_GUEST_ASSETS[@]}"; do
  if ! printf '%s\n' "$APK_LISTING" | grep -q "$asset"; then
    echo "ERROR: Required guest overlay asset missing from APK: $asset" >&2
    exit 1
  fi
done

# Zero-fingerprint audit on all packaged guest ARM64 binaries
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
echo "OK: All ${#REQUIRED_LIBS[@]} ARM64 native binaries and ${#REQUIRED_GUEST_ASSETS[@]} guest overlay assets packaged cleanly (0 container fingerprints in ${#REQUIRED_GUEST_BINARIES[@]} guest binaries)."

AAPT2="${ANDROID_HOME:-}/build-tools/36.0.0/aapt2"
if [ -x "$AAPT2" ]; then
  MANIFEST_DUMP="$("$AAPT2" dump xmltree "$APP_APK" --file AndroidManifest.xml)"
  if ! printf '%s\n' "$MANIFEST_DUMP" | grep -q 'package="io.opendroid.app"'; then
    echo "ERROR: APK package is not io.opendroid.app" >&2
    exit 1
  fi
  if printf '%s\n' "$MANIFEST_DUMP" | grep -qiE 'wayondroid|vineos|hexadecinull'; then
    echo "ERROR: Upstream Wayondroid/VineOS component leaked into merged AndroidManifest.xml" >&2
    exit 1
  fi
  echo "OK: Merged AndroidManifest.xml belongs exclusively to io.opendroid.app with no upstream leaks."
else
  echo "WARN: aapt2 not found at $AAPT2; skipped manifest dump check."
fi

echo "=== [5/5] Post-build Wayondroid submodule cleanliness check ==="
bash scripts/verify_submodule.sh
echo "ALL CHECKS PASSED."
