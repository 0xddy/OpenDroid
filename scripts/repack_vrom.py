#!/usr/bin/env python3
"""
ROM-agnostic OpenDroid .vrom patcher / inspector.

Applies standard zero-fingerprint Android 13+ AIDL HALs (ISensors/default, IGnss/default,
IHealth/default, IVibrator/default, ICameraProvider/internal/0, gralloc.sw_ext.so, and
optional su) into an existing .vrom archive using e2fsprogs (debugfs / e2fsck / resize2fs),
recomputing manifest SHA-256 digests cleanly.

Note: OpenDroid also applies these overlays + host-mirrored/custom build.prop sanitization
automatically at container boot time via GuestOverlayProvisioner, so end users do not need
to repack .vrom files manually.
"""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent


def resolve_assets_dir() -> Path:
    candidates = [
        Path(os.environ["OPENDROID_GUEST_ASSETS_DIR"]) if os.environ.get("OPENDROID_GUEST_ASSETS_DIR") else None,
        Path.home() / "AndroidDev/builds/OpenDroid/engine/guest-hals/generated/guestAssets/guest",
        ROOT_DIR / "engine/guest-hals/build/generated/guestAssets/guest",
        Path.home() / "AndroidDev/builds/OpenDroid/app/generated/guestAssets/guest",
        ROOT_DIR / "app/build/generated/guestAssets/guest",
    ]
    for cand in candidates:
        if cand and (cand / "android.hardware.sensors-service.multihal").is_file():
            return cand
    return ROOT_DIR / "engine/guest-hals/build/generated/guestAssets/guest"


ASSETS_DIR = resolve_assets_dir()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def run(cmd: list[str], input_text: str | None = None) -> None:
    res = subprocess.run(cmd, input=input_text, text=True, capture_output=True)
    if res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(cmd)}\n{res.stderr}")


def ensure_e2fsprogs() -> tuple[str, str, str]:
    debugfs = shutil.which("debugfs")
    e2fsck = shutil.which("e2fsck")
    resize2fs = shutil.which("resize2fs")
    if not (debugfs and e2fsck and resize2fs):
        raise SystemExit(
            "Missing e2fsprogs tools (debugfs, e2fsck, resize2fs). "
            "On macOS install with: brew install e2fsprogs"
        )
    return debugfs, e2fsck, resize2fs


def expand_ext4(img: Path, extra_mb: int, e2fsck: str, resize2fs: str) -> None:
    cur_size = img.stat().st_size
    new_size = cur_size + extra_mb * 1024 * 1024
    with img.open("r+b") as f:
        f.truncate(new_size)
    subprocess.run([e2fsck, "-fy", str(img)], capture_output=True)
    run([resize2fs, str(img)])


def debugfs_inject(img: Path, debugfs: str, ops: list[tuple[Path, str, str]]) -> None:
    lines: list[str] = []
    created_dirs: set[str] = set()
    for _, guest_path, _ in ops:
        parts = [p for p in guest_path.split("/") if p][:-1]
        acc = ""
        for part in parts:
            acc += "/" + part
            if acc not in created_dirs:
                lines.append(f"mkdir {acc}")
                created_dirs.add(acc)
    for host_path, guest_path, mode in ops:
        lines.append(f"rm {guest_path}")
        lines.append(f"write {host_path} {guest_path}")
        lines.append(f"set_inode_field {guest_path} mode {mode}")
        lines.append(f"set_inode_field {guest_path} uid 0")
        lines.append(f"set_inode_field {guest_path} gid 0")
    run([debugfs, "-w", str(img)], input_text="\n".join(lines) + "\n")


def patch_vrom(input_vrom: Path, output_vrom: Path, include_su: bool) -> None:
    debugfs, e2fsck, resize2fs = ensure_e2fsprogs()
    required = [
        ASSETS_DIR / "android.hardware.sensors-service.multihal",
        ASSETS_DIR / "android.hardware.sensors@1.0-service.waydroid.rc",
        ASSETS_DIR / "android.hardware.sensors-service.xml",
        ASSETS_DIR / "android.hardware.gnss-service",
        ASSETS_DIR / "android.hardware.gnss-service.rc",
        ASSETS_DIR / "android.hardware.gnss-service.xml",
        ASSETS_DIR / "android.hardware.health-service",
        ASSETS_DIR / "android.hardware.health@2.0-service.waydroid.rc",
        ASSETS_DIR / "android.hardware.health-service.xml",
        ASSETS_DIR / "android.hardware.vibrator-service",
        ASSETS_DIR / "android.hardware.vibrator@1.0-service.waydroid.rc",
        ASSETS_DIR / "android.hardware.vibrator-service.xml",
        ASSETS_DIR / "android.hardware.camera.provider-service",
        ASSETS_DIR / "android.hardware.camera.provider-service.rc",
        ASSETS_DIR / "android.hardware.camera.provider-service.xml",
        ASSETS_DIR / "gralloc.sw_ext.so",
    ]
    if include_su:
        required.append(ASSETS_DIR / "su")
    missing = [str(p) for p in required if not p.is_file()]
    if missing:
        raise SystemExit(
            "Guest binaries not staged yet. Run `bash scripts/build_guest_hals.sh` first.\nMissing: "
            + ", ".join(missing)
        )

    with tempfile.TemporaryDirectory(prefix="opendroid-repack-") as tmp:
        work = Path(tmp)
        with zipfile.ZipFile(input_vrom, "r") as zf:
            zf.extractall(work)

        manifest_path = work / "manifest.json"
        system_img = work / "system.img"
        vendor_img = work / "vendor.img"
        if not (manifest_path.is_file() and system_img.is_file() and vendor_img.is_file()):
            raise SystemExit("Invalid .vrom: expected manifest.json, system.img, vendor.img")

        # Inject R07 camera HAL (and optional R04 su) into system.img
        expand_ext4(system_img, extra_mb=16, e2fsck=e2fsck, resize2fs=resize2fs)
        sys_ops = [
            (ASSETS_DIR / "android.hardware.camera.provider-service",
             "/system/bin/hw/android.hardware.camera.provider-service", "0100755"),
            (ASSETS_DIR / "android.hardware.camera.provider-service.rc",
             "/system/etc/init/android.hardware.camera.provider-service.rc", "0100644"),
        ]
        if include_su:
            sys_ops.append((ASSETS_DIR / "su", "/system/xbin/su", "0104755"))
        debugfs_inject(system_img, debugfs, sys_ops)
        subprocess.run([e2fsck, "-fy", str(system_img)], capture_output=True)

        # Inject AIDL sensors/gnss/health/vibrator HALs + VINTF fragments + gralloc sw ext into vendor.img
        expand_ext4(vendor_img, extra_mb=16, e2fsck=e2fsck, resize2fs=resize2fs)
        vendor_ops = [
            (ASSETS_DIR / "android.hardware.sensors-service.multihal",
             "/bin/hw/android.hardware.sensors-service.multihal", "0100755"),
            (ASSETS_DIR / "android.hardware.sensors@1.0-service.waydroid.rc",
             "/etc/init/android.hardware.sensors@1.0-service.waydroid.rc", "0100644"),
            (ASSETS_DIR / "android.hardware.sensors-service.xml",
             "/etc/vintf/manifest/android.hardware.sensors-service.xml", "0100644"),
            (ASSETS_DIR / "android.hardware.gnss-service",
             "/bin/hw/android.hardware.gnss-service", "0100755"),
            (ASSETS_DIR / "android.hardware.gnss-service.rc",
             "/etc/init/android.hardware.gnss-service.rc", "0100644"),
            (ASSETS_DIR / "android.hardware.gnss-service.xml",
             "/etc/vintf/manifest/android.hardware.gnss-service.xml", "0100644"),
            (ASSETS_DIR / "android.hardware.health-service",
             "/bin/hw/android.hardware.health-service", "0100755"),
            (ASSETS_DIR / "android.hardware.health@2.0-service.waydroid.rc",
             "/etc/init/android.hardware.health@2.0-service.waydroid.rc", "0100644"),
            (ASSETS_DIR / "android.hardware.health-service.xml",
             "/etc/vintf/manifest/android.hardware.health-service.xml", "0100644"),
            (ASSETS_DIR / "android.hardware.vibrator-service",
             "/bin/hw/android.hardware.vibrator-service", "0100755"),
            (ASSETS_DIR / "android.hardware.vibrator@1.0-service.waydroid.rc",
             "/etc/init/android.hardware.vibrator@1.0-service.waydroid.rc", "0100644"),
            (ASSETS_DIR / "android.hardware.vibrator-service.xml",
             "/etc/vintf/manifest/android.hardware.vibrator-service.xml", "0100644"),
            (ASSETS_DIR / "android.hardware.camera.provider-service.xml",
             "/etc/vintf/manifest/android.hardware.camera.provider-service.xml", "0100644"),
            (ASSETS_DIR / "gralloc.sw_ext.so", "/lib64/hw/gralloc.sw_ext.so", "0100644"),
        ]
        debugfs_inject(vendor_img, debugfs, vendor_ops)
        subprocess.run([e2fsck, "-fy", str(vendor_img)], capture_output=True)

        # Recompute manifest.json sizes & SHA-256 digests cleanly (OpenDroid schema + legacy fallback)
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        sys_sha = sha256_file(system_img)
        ven_sha = sha256_file(vendor_img)
        if isinstance(manifest.get("sha256"), dict):
            manifest["sha256"]["system.img"] = sys_sha
            manifest["sha256"]["vendor.img"] = ven_sha
        if "uncompressed_bytes" in manifest:
            manifest["uncompressed_bytes"] = system_img.stat().st_size + vendor_img.stat().st_size
        for key, img, digest in (("system", system_img, sys_sha), ("vendor", vendor_img, ven_sha)):
            if isinstance(manifest.get(key), dict):
                manifest[key]["size"] = img.stat().st_size
                manifest[key]["sha256"] = digest
            if isinstance(manifest.get("images"), dict) and isinstance(manifest["images"].get(key), dict):
                manifest["images"][key]["size"] = img.stat().st_size
                manifest["images"][key]["sha256"] = digest
        manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

        output_vrom.parent.mkdir(parents=True, exist_ok=True)
        tmp_out = output_vrom.parent / f".{output_vrom.name}.{os.getpid()}.tmp"
        try:
            with zipfile.ZipFile(tmp_out, "w", compression=zipfile.ZIP_STORED) as out_zf:
                for item in sorted(work.rglob("*")):
                    if item.is_file():
                        out_zf.write(item, item.relative_to(work).as_posix())
            os.replace(tmp_out, output_vrom)
        finally:
            if tmp_out.exists():
                tmp_out.unlink()
        print(f"Repacked patched .vrom -> {output_vrom} ({output_vrom.stat().st_size // (1024*1024)} MB)")


def main() -> None:
    parser = argparse.ArgumentParser(description="Patch an Android 13+ .vrom with zero-fingerprint AIDL HALs.")
    parser.add_argument("input_vrom", type=Path, help="Input .vrom archive")
    parser.add_argument("output_vrom", type=Path, help="Output patched .vrom archive")
    parser.add_argument("--with-su", action="store_true", help="Also embed su (disabled by default)")
    args = parser.parse_args()
    patch_vrom(args.input_vrom, args.output_vrom, include_su=args.with_su)


if __name__ == "__main__":
    main()
