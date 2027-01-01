#!/usr/bin/env python3
"""Build the Android guest Vulkan driver from pinned Mesa and libdrm sources."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

from build_gfxstream import SOURCE, checked

FORK = Path(__file__).resolve().parents[1] / "third_party/wayondroid"
MESA = "59217efeac3b64e7ced958324b9db7494f1e0741aeb22d780276514cc1b8f206"
DRM = "a2b98567a149a74b0f50e91e825f9c0315d86e7be9b74394dae8b298caadb79e"


def verify_encoder(path):
    # This must hold in the generated driver, not just in the Python generator.
    source = path.read_text()
    cleanup = "sResourceTracker->destroyMapping()"
    checked_calls = set()
    for match in re.finditer(r"^(\w+) VkEncoder::(vk\w+)\(.*?^\}", source, re.M | re.S):
        body = match[0]
        if cleanup not in body:
            continue
        result, name = match.groups()
        # A read publishes the complete request for synchronous calls. Adding
        # another flush there would change the transport's batching behavior.
        send = "stream->flush()" if result == "void" else "stream->read("
        seq = body.find("nextSeqno()")
        if not (0 <= seq < body.rfind("streamPtrPtr") < body.find(send) < body.index(cleanup)
                and body.count("stream->flush()") == (1 if result == "void" else 0)):
            raise RuntimeError(f"{name} may retain an ordered packet during handle cleanup")
        checked_calls.add(name)
    required = {"vkDestroyBuffer", "vkDestroyImage", "vkFreeMemory", "vkDestroyFence"}
    if not required <= checked_calls or len(checked_calls) != source.count(cleanup):
        raise RuntimeError("Unrecognized Vulkan encoder cleanup code")
    print(f"Verified publication before tracker cleanup for {len(checked_calls)} Vulkan commands")


def unpack(archive, target):
    target.mkdir()
    subprocess.run(["tar", "-xf", archive, "--strip-components=1"], cwd=target, check=True)


def prepare_mesa(cache, work):
    mesa = work / "mesa"
    unpack(checked(cache / "mesa-25.3.6.tar.xz", MESA), mesa)
    for patch in sorted((FORK / "deps/mesa-patches/mesa").glob("[0-9]*.patch")):
        subprocess.run(["patch", "-p1", "-i", patch], cwd=mesa, check=True)
    shutil.copyfile(FORK / "gpu/asg_progress.h", mesa / "src/gfxstream/guest/GoldfishAddressSpace/asg_progress.h")
    shutil.copyfile(FORK / "gpu/fence_status.h", mesa / "src/gfxstream/guest/vulkan_enc/fence_status.h")
    return mesa


def prepare_gfxstream_guest(cache, work):
    gfx = work / "gfxstream"
    unpack(checked(cache / "gfxstream.tgz", SOURCE), gfx)
    patch_dir = FORK / "deps/gfxstream-patches/guest-gles"
    if patch_dir.is_dir():
        for patch in sorted(patch_dir.glob("[0-9]*.patch")):
            subprocess.run(["patch", "-p1", "-i", patch], cwd=gfx, check=True)
    return gfx


def build(cache, ndk, out, work):
    mesa = prepare_mesa(cache, work)
    gfx = prepare_gfxstream_guest(cache, work)
    drm = checked(cache / "libdrm-2.4.123.tar.xz", DRM)
    packages = mesa / "subprojects/packagecache"
    packages.mkdir(exist_ok=True)
    shutil.copyfile(drm, packages / drm.name)

    env = os.environ.copy()
    local = cache / "guest-tools"
    # Allow an isolated Rust installation shared by terminal and Android Studio.
    if (local / "cargo/bin/cargo").exists():
        env.update(CARGO_HOME=str(local / "cargo"), RUSTUP_HOME=str(local / "rustup"))
    env["PATH"] = os.pathsep.join([str(cache / "venv/bin"), str(local / "bin"),
                                  str(local / "cargo/bin"), env["PATH"]])
    obj = work / "obj"
    subprocess.run(["bash", FORK / "scripts/gpu/build-mesa-gfxstream-android.sh",
                    "--prepared", mesa, gfx, obj, ndk], check=True, env=env)
    verify_encoder(obj / "build/src/gfxstream/guest/vulkan_enc/VkEncoder.cpp")
    out.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(obj / "vulkan.gfxstream.so", out / "libvine_vk_gfxstream.so")
    shutil.copyfile(obj / "libEGL_emulation.so", out / "libvine_egl_gfxstream.so")
    shutil.copyfile(obj / "libGLESv1_CM_emulation.so", out / "libvine_glesv1_gfxstream.so")
    shutil.copyfile(obj / "libGLESv2_emulation.so", out / "libvine_glesv2_gfxstream.so")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--ndk-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="opendroid-guest-vk-") as tmp:
        build(args.cache.resolve(), args.ndk_dir.resolve(), args.out.resolve(), Path(tmp))
