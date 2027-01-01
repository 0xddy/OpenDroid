#!/usr/bin/env python3
"""Build the required ARM64 Android host renderer from verified local inputs."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

PATCHES = Path(__file__).resolve().parents[1] / "third_party/wayondroid/deps/gfxstream-patches/gfxstream"
SOURCE = "58829c6233f8df2c7301de3de674ee26ca7e60493decfc963d213cf9fcc171c2"
BRIDGE = "785ad82a1b135e7b85419c17b5098337a1f339847d8a837749d03474bda7207e"
LIBS = ("libc++_shared.so", "libvine_kumquat.so")


def checked(path, digest):
    if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise SystemExit(f"Unexpected SHA-256 for {path}")
    return path


def prepare_source(cache, work):
    src = checked(cache / "gfxstream.tgz", SOURCE)
    backend = work / "backend"
    backend.mkdir()
    subprocess.run(["tar", "-xzf", src, "--strip-components=1"], cwd=backend, check=True)
    for patch in sorted(PATCHES.glob("[0-9]*.patch")):
        subprocess.run(["patch", "-p1", "-i", patch], cwd=backend, check=True)
    return backend


def build(cache, ndk, out, work):
    # Android Studio and terminal builds can share the same local build tools.
    bindir = cache / "venv/bin"
    if bindir.is_dir():
        os.environ["PATH"] = str(bindir) + os.pathsep + os.environ["PATH"]
    for tool in ("meson", "ninja"):
        if not shutil.which(tool):
            raise SystemExit(f"{tool} is required for Vulkan rendering. See README.md for setup.")
    bridge = checked(cache / "wayondroid-a45f80b.apk", BRIDGE)
    tools = next((ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-strip")).parent
    backend = prepare_source(cache, work)
    include = work / "include/cutils"
    include.mkdir(parents=True)
    shutil.copyfile(backend / "third_party/android/include/cutils/native_handle.h", include / "native_handle.h")
    cross = work / "cross.txt"
    cross.write_text(f"""[binaries]
c = ['{tools}/aarch64-linux-android28-clang', '-I{include.parent}']
cpp = ['{tools}/aarch64-linux-android28-clang++', '-I{include.parent}']
ar = '{tools}/llvm-ar'
strip = '{tools}/llvm-strip'
[built-in options]
cpp_link_args = ['-Wl,-rpath,$ORIGIN','-Wl,-z,max-page-size=16384']
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
""")
    obj = work / "build"
    subprocess.run(["meson", "setup", obj, backend, "--cross-file", cross, "--buildtype=release",
                    "-Dgfxstream-build=host", "-Ddecoders=auto", "-Ddefault_library=shared"], check=True)
    subprocess.run(["ninja", "-C", obj, "-j6"], check=True)
    out.mkdir(parents=True, exist_ok=True)
    # Clear the old prebuilt HAL on incremental upgrades to the source build.
    (out / "libvine_vk_gfxstream.so").unlink(missing_ok=True)
    name = "libgfxstream_backend.so"
    subprocess.run([tools / "llvm-strip", "--strip-unneeded", "-o", out / name, obj / "host" / name], check=True)
    with zipfile.ZipFile(bridge) as apk:
        for lib in LIBS:
            (out / lib).write_bytes(apk.read("lib/arm64-v8a/" + lib))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--ndk-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="opendroid-gpu-") as tmp:
        build(args.cache.resolve(), args.ndk_dir.resolve(), args.out.resolve(), Path(tmp))
