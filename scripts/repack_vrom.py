#!/usr/bin/env python3
"""
ROM-agnostic OpenDroid .vrom patcher / inspector.

Applies OpenDroid's standard Android 13+ guest overlay (R06 AIDL ISensors/default,
R07 AIDL ICameraProvider/internal/0, and optional R04 opendroid-su) into an existing
.vrom archive (Waydroid LineageOS 20 or any compatible Treble ARM64 .vrom) using
e2fsprogs (debugfs / e2fsck / resize2fs), recomputing manifest SHA-256 digests cleanly.

Note: OpenDroid also applies these overlays automatically at container boot time via
GuestOverlayProvisioner, so end users do not have to repack .vrom files manually.
"""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent


def resolve_assets_dir() -> Path:
    candidates = [
        Path(os.environ["OPENDROID_GUEST_ASSETS_DIR"]) if os.environ.get("OPENDROID_GUEST_ASSETS_DIR") else None,
        Path.home() / "AndroidDev/builds/OpenDroid/app/generated/guestAssets/guest",
        ROOT_DIR / "app/build/generated/guestAssets/guest",
        ROOT_DIR / "app/src/main/assets/guest",
    ]
    for cand in candidates:
        if cand and (cand / "opendroid-sensors").is_file():
            return cand
    return ROOT_DIR / "app/build/generated/guestAssets/guest"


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
        ASSETS_DIR / "opendroid-sensors",
        ASSETS_DIR / "opendroid-camera",
        ASSETS_DIR / "opendroid-gralloc-sw.so",
        ASSETS_DIR / "android.hardware.sensors@1.0-service.waydroid.rc",
        ASSETS_DIR / "opendroid-sensors.xml",
        ASSETS_DIR / "opendroid-camera.rc",
        ASSETS_DIR / "opendroid-camera.xml",
    ]
    if include_su:
        required.append(ASSETS_DIR / "opendroid-su")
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
            (ASSETS_DIR / "opendroid-camera", "/system/bin/opendroid-camera", "0100755"),
            (ASSETS_DIR / "opendroid-camera.rc", "/system/etc/init/opendroid-camera.rc", "0100644"),
        ]
        if include_su:
            sys_ops.append((ASSETS_DIR / "opendroid-su", "/system/xbin/su", "0104755"))
        debugfs_inject(system_img, debugfs, sys_ops)
        subprocess.run([e2fsck, "-fy", str(system_img)], capture_output=True)

        # Inject R06 sensors HAL + VINTF fragments into vendor.img
        expand_ext4(vendor_img, extra_mb=8, e2fsck=e2fsck, resize2fs=resize2fs)
        vendor_ops = [
            (ASSETS_DIR / "opendroid-sensors", "/bin/opendroid-sensors", "0100755"),
            (ASSETS_DIR / "android.hardware.sensors@1.0-service.waydroid.rc",
             "/etc/init/android.hardware.sensors@1.0-service.waydroid.rc", "0100644"),
            (ASSETS_DIR / "opendroid-sensors.xml", "/etc/vintf/manifest/opendroid-sensors.xml", "0100644"),
            (ASSETS_DIR / "opendroid-camera.xml", "/etc/vintf/manifest/opendroid-camera.xml", "0100644"),
            (ASSETS_DIR / "opendroid-gralloc-sw.so", "/lib64/hw/gralloc.opendroid.so", "0100644"),
        ]
        debugfs_inject(vendor_img, debugfs, vendor_ops)
        subprocess.run([e2fsck, "-fy", str(vendor_img)], capture_output=True)

        # Recompute manifest.json sizes & SHA-256 digests cleanly
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        for key, img in (("system", system_img), ("vendor", vendor_img)):
            if isinstance(manifest.get(key), dict):
                manifest[key]["size"] = img.stat().st_size
                manifest[key]["sha256"] = sha256_file(img)
        if isinstance(manifest.get("images"), dict):
            for key, img in (("system", system_img), ("vendor", vendor_img)):
                if isinstance(manifest["images"].get(key), dict):
                    manifest["images"][key]["size"] = img.stat().st_size
                    manifest["images"][key]["sha256"] = sha256_file(img)
        manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

        output_vrom.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output_vrom, "w", compression=zipfile.ZIP_STORED) as out_zf:
            for item in sorted(work.rglob("*")):
                if item.is_file():
                    out_zf.write(item, item.relative_to(work).as_posix())
        print(f"Repacked patched .vrom -> {output_vrom} ({output_vrom.stat().st_size // (1024*1024)} MB)")


def main() -> None:
    parser = argparse.ArgumentParser(description="Patch an Android 13+ .vrom with OpenDroid guest HALs.")
    parser.add_argument("input_vrom", type=Path, help="Input .vrom archive")
    parser.add_argument("output_vrom", type=Path, help="Output patched .vrom archive")
    parser.add_argument("--with-su", action="store_true", help="Also embed opendroid-su (disabled by default)")
    args = parser.parse_args()
    patch_vrom(args.input_vrom, args.output_vrom, include_su=args.with_su)


if __name__ == "__main__":
    main()
