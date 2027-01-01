#!/usr/bin/env python3
"""Exercise patched Mesa connection, handoff and descriptor lifetime on CPU."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

from build_guest_vulkan import prepare_mesa


def function(source, signature):
    start = source.index(signature)
    return source[start:source.index("\n}", start) + 2]


def check(guest, work):
    enc = guest / "vulkan_enc"
    manager = (guest / "connection-manager/GfxStreamConnectionManager.cpp").read_text()
    connection = (enc / "GfxStreamVulkanConnection.cpp").read_text()
    tracker = (enc / "ResourceTracker.cpp").read_text()
    impl = (enc / "VkEncoder.cpp.inl").read_text()
    # Inspect the patched build inputs. Earlier patches can still contain
    # removed implementations in their diff context.
    stream = guest / "GoldfishAddressSpace"
    for source in [stream / "AddressSpaceStream.cpp", stream / "asg_progress.h"]:
        text = source.read_text()
        for retry in ("usleep(", "sched_yield(", "ring_buffer_yield(", "backoff(", "spinUntil("):
            if retry in text:
                raise RuntimeError(f"{source.name} reintroduced active waiting via {retry}")
    if "mLock.test_and_set(" in impl:
        raise RuntimeError("VkEncoder must not spin for the encoding lock")
    code = [
        impl[impl.index("void VkEncoder::incRef()"):impl.index("std::string VkEncoder::getPacketContents")],
        function(connection, "GfxStreamVulkanConnection::~GfxStreamVulkanConnection()"),
        function(manager, "GfxStreamConnectionManager::~GfxStreamConnectionManager()"),
        function(tracker, "uint32_t ResourceTracker::syncEncodersForCommandBuffer("),
        function(tracker, "uint32_t ResourceTracker::syncEncodersForQueue("),
    ]
    (work / "lifetime.inc").write_text("\n".join(code))
    exe = work / "lifetime"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-I", work,
                    "-I", guest / "iostream/include",
                    Path(__file__).with_suffix(".cpp"), "-o", exe], check=True)
    subprocess.run([exe], check=True, timeout=10)
    print("Mesa stream release and encoder handoff passed")
    platform = guest / "platform"
    sync = platform / "kumquat"
    methods = ("VkResult ResourceTracker::on_vkImportFenceFdKHR(",
               "VkResult ResourceTracker::on_vkResetFences(",
               "VkResult ResourceTracker::on_vkGetFenceStatus(",
               "void ResourceTracker::unregister_VkFence(")
    (work / "imports.inc").write_text("\n".join(function(tracker, s) for s in methods))
    exe = work / "sync_file"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17",
                    "-I", work, "-I", enc, "-I", guest.parents[2] / "include",
                    "-I", platform / "include", "-I", sync,
                    sync / "VirtGpuKumquatSync.cpp",
                    Path(__file__).with_name("test_kumquat_sync.cpp"), "-o", exe], check=True)
    subprocess.run([exe], check=True, timeout=10)
    print("Kumquat descriptor readiness and ownership passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check(prepare_mesa(args.cache.resolve(), work) / "src/gfxstream/guest", work)
