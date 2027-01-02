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
RUTABAGA = "b71a9a598437fe5108b11023cc26db4fa865ed48bc42839688cc54641f7b3daa"
LIBS = ("libc++_shared.so",)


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
    shutil.copyfile(PATCHES.parents[2] / "gpu/asg_progress.h", backend / "host/asg_progress.h")
    shutil.copyfile(PATCHES.parents[2] / "gpu/fence_status.h", backend / "host/vulkan/fence_status.h")
    return backend


def build_kumquat(cache, tools, out, work):
    fork = PATCHES.parents[2]
    dep = work / "deps/rutabaga_gfx"
    dep.mkdir(parents=True)
    archive = checked(cache / "rutabaga_gfx.tgz", RUTABAGA)
    subprocess.run(["tar", "-xzf", archive, "--strip-components=1"], cwd=dep, check=True)
    for patch in sorted((fork / "deps/rutabaga-patches/rutabaga_gfx").glob("[0-9]*.patch")):
        subprocess.run(["git", "apply", patch], cwd=dep, check=True)
    project = work / "gpu/kumquat"
    src = fork / "gpu/kumquat"
    shutil.copytree(src / "src", project / "src")
    header = Path("app/src/main/cpp/utils/completion_port.h")
    (work / header).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(fork / header, work / header)
    for name in ("Cargo.toml", "Cargo.lock", "build.rs"):
        shutil.copyfile(src / name, project / name)
    env = os.environ.copy()
    local = cache / "guest-tools"
    if (local / "cargo/bin/cargo").exists():
        env.update(CARGO_HOME=str(local / "cargo"), RUSTUP_HOME=str(local / "rustup"))
        env["PATH"] = str(local / "cargo/bin") + os.pathsep + env["PATH"]
    cc = str(tools / "aarch64-linux-android29-clang")
    env.update(GFXSTREAM_PATH=str(out), CARGO_TARGET_DIR=str(work / "target"),
               CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=cc, CC_aarch64_linux_android=cc,
               CXX_aarch64_linux_android=cc + "++", AR_aarch64_linux_android=str(tools / "llvm-ar"),
               RUSTFLAGS="-C link-arg=-Wl,-rpath,$ORIGIN -C link-arg=-Wl,-z,max-page-size=16384 --cfg gfxstream_unstable")
    subprocess.run(["cargo", "build", "--locked", "--release", "--target", "aarch64-linux-android"],
                   env=env, cwd=project, check=True)
    subprocess.run([tools / "llvm-strip", "-o", out / "libvine_kumquat.so",
                    work / "target/aarch64-linux-android/release/vine_kumquat"], check=True)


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
c = ['{tools}/aarch64-linux-android29-clang', '-I{include.parent}']
cpp = ['{tools}/aarch64-linux-android29-clang++', '-I{include.parent}']
ar = '{tools}/llvm-ar'
strip = '{tools}/llvm-strip'
[built-in options]
cpp_link_args = ['-Wl,-rpath,$ORIGIN','-Wl,-z,max-page-size=16384','-Wl,-Bsymbolic-functions']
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
    build_kumquat(cache, tools, out, work)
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
