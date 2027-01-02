#!/usr/bin/env python3
"""Exercise patched Mesa connection, handoff and descriptor lifetime on CPU."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

from build_guest_vulkan import prepare_gfxstream_guest, prepare_mesa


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
    native_tests = Path(__file__).with_name("native_tests")
    exe = work / "lifetime"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-I", work,
                    "-I", guest / "iostream/include",
                    native_tests / "test_guest_vulkan.cpp", "-o", exe], check=True)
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
                    native_tests / "test_kumquat_sync.cpp", "-o", exe], check=True)
    subprocess.run([exe], check=True, timeout=10)
    print("Kumquat descriptor readiness and ownership passed")


def check_guest_gles(gfx, work):
    egl = (gfx / "guest/egl/egl.cpp").read_text()
    host_conn = (gfx / "guest/OpenglSystemCommon/HostConnection.cpp").read_text()
    proc_pipe = (gfx / "guest/OpenglSystemCommon/ProcessPipe.cpp").read_text()
    if "kShareableOut" not in egl or "syncHelper->wait(acquireFenceFd, -1)" not in egl:
        raise RuntimeError("Guest EGL must export shareable sync_fd and wait on dequeued acquireFenceFd")
    if "kCapsetGfxStreamGles" not in host_conn or "static_cast<uint64_t>(-1)" not in proc_pipe:
        raise RuntimeError("Guest GLES HostConnection/ProcessPipe kumquat wiring missing")
    test_pb = work / "test_program_binary.cpp"
    test_pb.write_text(
        '#include <cassert>\n'
        '#include "ProgramBinary.pb.h"\n'
        'int main() {\n'
        '  gfxstream::guest::gles2::ProgramBinaryInfo in;\n'
        '  in.mutable_guest_program_info()->add_external_sampler_uniform_indices(3);\n'
        '  in.mutable_guest_program_info()->add_external_sampler_uniform_indices(7);\n'
        '  in.mutable_host_program_info()->set_binary_format(0x9250);\n'
        '  in.mutable_host_program_info()->set_binary(std::string("\\x01\\x00\\xfe\\xff", 4));\n'
        '  std::string bytes;\n'
        '  assert(in.SerializeToString(&bytes));\n'
        '  gfxstream::guest::gles2::ProgramBinaryInfo out;\n'
        '  assert(out.ParseFromString(bytes));\n'
        '  assert(out.guest_program_info().external_sampler_uniform_indices().size() == 2);\n'
        '  assert(out.guest_program_info().external_sampler_uniform_indices()[0] == 3);\n'
        '  assert(out.guest_program_info().external_sampler_uniform_indices()[1] == 7);\n'
        '  assert(out.host_program_info().binary_format() == 0x9250);\n'
        '  assert(out.host_program_info().binary().size() == 4);\n'
        '  assert(!out.ParseFromString("bad"));\n'
        '}\n'
    )
    exe = work / "test_program_binary"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17",
                    "-I", gfx / "guest/GLESv2_enc", test_pb, "-o", exe], check=True)
    subprocess.run([exe], check=True, timeout=10)
    print("Guest GLES kumquat sync, ASG wiring and ProgramBinary serializer passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check(prepare_mesa(args.cache.resolve(), work) / "src/gfxstream/guest", work)
        check_guest_gles(prepare_gfxstream_guest(args.cache.resolve(), work), work)
