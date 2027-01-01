#!/usr/bin/env python3
"""Build the Android guest Vulkan driver from pinned Mesa and libdrm sources."""
import argparse
import os
from pathlib import Path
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
    for name in ("vkDestroyBuffer", "vkDestroyImage", "vkFreeMemory", "vkDestroyFence"):
        start = source.index(f"void VkEncoder::{name}(")
        body = source[start:source.index("\n}", start)]
        if not (body.index("nextSeqno()") < body.index("stream->flush()") <
                body.index("destroyMapping()")) or body.count("stream->flush()") != 1:
            raise RuntimeError(f"{name} may retain an ordered packet during handle cleanup")
    print("Verified Vulkan command publication precedes resource tracker cleanup")


def build(cache, ndk, out, work):
    mesa = work / "mesa"
    gfx = work / "gfxstream"
    for target, archive in (
        (mesa, checked(cache / "mesa-25.3.6.tar.xz", MESA)),
        (gfx, checked(cache / "gfxstream.tgz", SOURCE)),
    ):
        target.mkdir()
        subprocess.run(["tar", "-xf", archive, "--strip-components=1"], cwd=target, check=True)
    for patch in sorted((FORK / "deps/mesa-patches/mesa").glob("[0-9]*.patch")):
        subprocess.run(["patch", "-p1", "-i", patch], cwd=mesa, check=True)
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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--ndk-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="opendroid-guest-vk-") as tmp:
        build(args.cache.resolve(), args.ndk_dir.resolve(), args.out.resolve(), Path(tmp))
