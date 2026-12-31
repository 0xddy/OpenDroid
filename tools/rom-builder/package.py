#!/usr/bin/env python3
"""Verify actual Waydroid partitions and atomically package a dual-page ARM64 VROM."""
import argparse
from collections import deque
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile, ZIP_DEFLATED

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
FORK = ROOT / "third_party/wayondroid"
SRC = FORK / "app/src/main/cpp/rootless"
sys.path.insert(0, str(ROOT / "scripts"))
from verify_elf_alignment import verify_load_segments

CRITICAL = (
    "system/bin/init", "system/bin/linker64", "system/bin/app_process64",
    "system/bin/surfaceflinger", "apex/com.android.runtime/lib64/bionic/libc.so",
    "apex/com.android.art/lib64/libart.so",
)


def compile_reader(work):
    obj, exe = work / "ext4.o", work / "extract"
    subprocess.run([os.getenv("CC", "cc"), "-O2", "-std=gnu11", "-D_DARWIN_C_SOURCE",
                    "-I", FORK / "tawcroot/include", "-c", SRC / "ext4_extract.c", "-o", obj], check=True)
    subprocess.run([os.getenv("CXX", "c++"), "-O2", "-std=c++17", "-I", SRC,
                    HERE / "extract.cpp", SRC / "rootless_apex.cpp", SRC / "rootless_apex_zip.cpp",
                    obj, "-lz", "-o", exe], check=True)
    return exe


def raw_image(source, work):
    with source.open("rb") as inp:
        sparse = inp.read(4) == bytes.fromhex("3aff26ed")
    if sparse:
        converter = shutil.which("simg2img")
        if not converter:
            raise ValueError(f"{source.name} is sparse, install simg2img")
        raw = work / source.name
        subprocess.run([converter, source, raw], check=True)
        source = raw
    with source.open("rb") as inp:
        inp.seek(1024)
        sb = inp.read(1024)
    if len(sb) != 1024 or sb[56:58] != b"\x53\xef":
        raise ValueError(f"{source.name} must be a raw ext4 partition")
    # ext4 block size is independent of the kernel page size and ELF alignment.
    if int.from_bytes(sb[24:28], "little") != 2:
        raise ValueError(f"{source.name} must use 4096-byte ext4 blocks")
    return source


def guest_file(root, name):
    """Resolve absolute symlinks inside the guest. Flattened APEXes have no published /apex view."""
    todo, current, hops = deque(name.split("/")), root, 0
    while todo:
        item = todo.popleft()
        if item in ("", "."):
            continue
        if item == "..":
            if current == root:
                raise ValueError(f"{name} escapes rootfs")
            current = current.parent
            continue
        path = current / item
        if path.is_symlink():
            hops += 1
            if hops > 40:
                raise ValueError(f"{name} symlink loop")
            target = os.readlink(path)
            if target.startswith("/"):
                current = root
            todo.extendleft(reversed(target.split("/")))
        elif current == root / "apex" and item.startswith("com.android.") and not path.exists():
            current = root
            todo.extendleft([item, "apex", "system"])
        else:
            current = path
    if not current.is_file():
        raise ValueError(f"missing /{name}")
    return current


def check_root(root, api, readelf):
    prop = guest_file(root, "system/build.prop")
    props = dict(line.strip().split("=", 1) for line in prop.read_text().splitlines()
                 if "=" in line and not line.lstrip().startswith("#"))
    if props.get("ro.build.version.sdk") != str(api) or props.get("ro.build.version.release") != str(api - 20):
        raise ValueError(f"system/build.prop does not match Android {api-20} API {api}")
    for name in CRITICAL:
        path = guest_file(root, name)
        with path.open("rb") as f:
            h = f.read(64)
        if (len(h) != 64 or h[:7] != b"\x7fELF\x02\x01\x01" or h[18:20] != b"\xb7\x00"
                or int.from_bytes(h[16:18], "little") not in (2, 3)):
            raise ValueError(f"/{name} must be an ARM64 ELF executable or shared library")
        verify_load_segments(readelf, path, "/" + name)
        print(f"PASS /{name} (16 KiB)")


def snapshot(image):
    st = image.stat()
    return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns


def package(images, output, api, readelf, work, reader):
    if api not in (35, 36) or output.suffix != ".vrom":
        raise ValueError("expected API 35/36 and a .vrom output")
    if output.exists() or output.is_symlink():
        raise FileExistsError(output)
    inputs = [raw_image(images / name, work) for name in ("system.img", "vendor.img")]
    before = [snapshot(path) for path in inputs]
    if sum(st[2] for st in before) > 16 * 1024**3:
        raise ValueError("partitions exceed ImageManager's 16 GiB unpacked limit")
    subprocess.run([reader, *inputs, work], check=True)
    check_root(work / "rootfs", api, readelf)
    manifest = dict(kind="waydroid", displayName=f"Android {api-20} ARM64 4K/16K",
                    androidVersion=str(api - 20), apiLevel=api, pageSizes=[4096, 16384],
                    supportedAbis=["arm64-v8a"], description="LineageOS · Waydroid arm64_only", sha256={})
    output.parent.mkdir(parents=True, exist_ok=True)
    # Digest the exact bytes fed to ZIP64. Publish only after both images and the manifest close.
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".packing-") as tmp:
        partial = Path(tmp) / "result.vrom"
        with ZipFile(partial, "x", compression=ZIP_DEFLATED, compresslevel=1, allowZip64=True) as z:
            for path in inputs:
                digest = hashlib.sha256()
                with path.open("rb") as src, z.open(path.name, "w", force_zip64=True) as dst:
                    while chunk := src.read(1024 * 1024):
                        digest.update(chunk)
                        dst.write(chunk)
                manifest["sha256"][path.name] = digest.hexdigest()
            z.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2))
        if before != [snapshot(path) for path in inputs]:
            raise ValueError("input images changed during verification or packaging")
        # Link in the same directory tree to prevent concurrent builds overwriting a result.
        os.link(partial, output)
    print(f"Created {output} ({output.stat().st_size} bytes)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("images", type=Path, help="directory containing system.img and vendor.img")
    parser.add_argument("output", type=Path)
    parser.add_argument("--api", required=True, type=int, choices=[35, 36])
    parser.add_argument("--readelf", default=shutil.which("llvm-readelf") or shutil.which("readelf"))
    args = parser.parse_args()
    if not args.readelf:
        parser.error("install llvm-readelf or readelf")
    with tempfile.TemporaryDirectory(prefix="od-rom-") as tmp:
        work = Path(tmp)
        package(args.images, args.output, args.api, args.readelf, work, compile_reader(work))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        sys.exit(f"ROM verification failed: {exc}")
