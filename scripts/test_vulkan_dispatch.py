#!/usr/bin/env python3
"""Exercise the patched C++ dispatcher offline against Khronos types."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

from build_gfxstream import prepare_source

# Use the production selector from the patched translation unit. The stubs
# are never invoked. Deliberately supply invalid non-null core candidates.
HARNESS = r"""
#include <algorithm>
#include <cassert>
#include <chrono>
#include <condition_variable>
#include <future>
#include <mutex>
#include <thread>
#include <vector>
#include <unistd.h>
#include <fcntl.h>
#include "cereal/common/goldfish_vk_dispatch.h"
using gfxstream::host::vk::VulkanDispatch;
#include "selector.inc"
#include "gpu.inc"
#include "generation.inc"

// Failed initialisation must return to the server without waiting for a
// framebuffer that cannot be created. Use the production GetRenderer path.
namespace gfxstream::host { struct FeatureSet {}; }
namespace startup {
using RendererPtr = int*;
static int framebuffer;
static bool ready = false;
static int waits = 0;
struct FrameBuffer { static void waitUntilInitialized() { ++waits; } };
static RendererPtr InitRenderer(uint32_t, uint32_t, int, const gfxstream::host::FeatureSet&) {
    return ready ? &framebuffer : nullptr;
}
#define GFXSTREAM_FATAL(...) std::abort()
#include "renderer.inc"
#undef GFXSTREAM_FATAL
static void check() {
    assert(!GetRenderer(1, 1, 0, {}, false));
    assert(waits == 0);
    ready = true;
    assert(GetRenderer(1, 1, 0, {}, false) == &framebuffer);
    assert(waits == 1);
}
}

static void gpuSelectionChecks() {
    struct Device { VkPhysicalDeviceProperties physdevProps; bool hasGraphicsQueueFamily; };
    std::vector<Device> devices;
    assert(selectAndroidGpu(devices, 0) == -1);
    Device gpu{{}, true};
    gpu.physdevProps.apiVersion = VK_API_VERSION_1_1;
    gpu.physdevProps.deviceType = VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU;
    devices.push_back(gpu);
    assert(selectAndroidGpu(devices, 0) == 0);
    devices[0].hasGraphicsQueueFamily = false;
    assert(selectAndroidGpu(devices, 0) == -1);
    devices[0].hasGraphicsQueueFamily = true;
    devices[0].physdevProps.apiVersion = VK_API_VERSION_1_0;
    assert(selectAndroidGpu(devices, 0) == -1);
    devices[0].physdevProps.apiVersion = VK_API_VERSION_1_4;
    devices[0].physdevProps.deviceType = VK_PHYSICAL_DEVICE_TYPE_CPU;
    assert(selectAndroidGpu(devices, 0) == -1);
    devices.push_back(gpu);
    assert(selectAndroidGpu(devices, 0) == 1);
    gpu.physdevProps.deviceType = VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU;
    devices.push_back(gpu);
    assert(selectAndroidGpu(devices, 2) == 2);
    assert(selectAndroidGpu(devices, -1) == 1);
}

// A borrowed AHB and an owned POSIX descriptor need different disposal.
struct AHardwareBuffer { int refs = 1; };
void AHardwareBuffer_acquire(AHardwareBuffer* b) { ++b->refs; }
void AHardwareBuffer_release(AHardwareBuffer* b) { --b->refs; }
using ExternalHandleType = int64_t;
struct ExternalHandleInfo { int64_t handle; uint32_t streamHandleType; };
#define STREAM_HANDLE_TYPE_PLATFORM_AHB 0x03000000
#include "blob.inc"

static void lifetimeChecks() {
    using namespace std::chrono_literals;
    FenceGeneration pending;
    auto never = [](uint64_t) -> VkResult { std::abort(); };
    assert(pending.wait(0, never) == VK_TIMEOUT);
    assert(pending.wait(1000000, never) == VK_TIMEOUT);
    auto worker = std::async(std::launch::async, [&] {
        return pending.wait(UINT64_MAX, never);
    });
    pending.retire();
    pending.submit();
    assert(worker.wait_for(1s) == std::future_status::ready);
    assert(worker.get() == VK_ERROR_DEVICE_LOST);

    FenceGeneration submitted;
    submitted.submit();
    assert(submitted.wait(0, [](uint64_t ns) { assert(ns == 0); return VK_SUCCESS; }) == VK_SUCCESS);
    std::promise<void> waiting;
    auto started = waiting.get_future();
    auto blocked = std::async(std::launch::async, [&] {
        bool first = true;
        return submitted.wait(UINT64_MAX, [&](uint64_t ns) {
            if (first) { waiting.set_value(); first = false; }
            assert(ns <= 2000000);
            return VK_TIMEOUT;
        });
    });
    assert(started.wait_for(1s) == std::future_status::ready);
    submitted.retire();
    assert(blocked.wait_for(1s) == std::future_status::ready);
    assert(blocked.get() == VK_ERROR_DEVICE_LOST);

    int fds[2];
    assert(pipe(fds) == 0);
    {
        BlobDescriptorType abandoned(fds[0], 4);
        BlobDescriptorType owned(fds[1], 4);
        auto moved = std::move(owned);
        assert(owned.release() == -1);
        assert(moved.release() == fds[1] && moved.release() == -1);
    }
    assert(fcntl(fds[0], F_GETFD) == -1 && fcntl(fds[1], F_GETFD) != -1);
    close(fds[1]);
    AHardwareBuffer image;
    {
        auto holder = BlobDescriptorType::retain(
            {reinterpret_cast<int64_t>(&image), STREAM_HANDLE_TYPE_PLATFORM_AHB});
        assert(image.refs == 2);
        auto next = std::move(holder);
        assert(image.refs == 2);
    }
    assert(image.refs == 1);
}

static VkResult coreSubmit(VkQueue, uint32_t, const VkSubmitInfo2*, VkFence) { return VK_SUCCESS; }
static VkResult extSubmit(VkQueue, uint32_t, const VkSubmitInfo2*, VkFence) { return VK_ERROR_UNKNOWN; }
static VkResult corePass(VkDevice, const VkRenderPassCreateInfo2*, const VkAllocationCallbacks*,
                         VkRenderPass*) { return VK_SUCCESS; }
static VkResult extPass(VkDevice, const VkRenderPassCreateInfo2*, const VkAllocationCallbacks*,
                        VkRenderPass*) { return VK_ERROR_UNKNOWN; }

int main() {
    startup::check();
    gpuSelectionChecks();
    lifetimeChecks();
    for (auto api : {VK_API_VERSION_1_1, VK_API_VERSION_1_2, VK_API_VERSION_1_3, VK_API_VERSION_1_4}) {
        for (int mask = 0; mask < 32; ++mask) {
            const bool render = mask & 1, sync = mask & 2, feature = mask & 4;
            const bool core = mask & 8, ext = mask & 16;
            VulkanDispatch d{};
            d.vkCreateRenderPass2 = core ? corePass : nullptr;
            d.vkCreateRenderPass2KHR = ext ? extPass : nullptr;
            d.vkQueueSubmit2 = core ? coreSubmit : nullptr;
            d.vkQueueSubmit2KHR = ext ? extSubmit : nullptr;
            configureAndroidDispatch(d, api, render, sync, feature);
            const bool usePassCore = core && api >= VK_API_VERSION_1_2;
            const bool useSyncCore = core && api >= VK_API_VERSION_1_3;
            assert(d.vkCreateRenderPass2 ==
                   (usePassCore ? corePass : render && ext ? extPass : nullptr));
            assert(d.vkQueueSubmit2 ==
                   (!feature ? nullptr : useSyncCore ? coreSubmit : sync && ext ? extSubmit : nullptr));
        }
    }
}
"""


def check(backend, work):
    vulkan = backend / "host/vulkan"
    decoder = (vulkan / "vk_decoder_global_state.cpp").read_text()
    start = decoder.index("static void configureAndroidDispatch(")
    end = decoder.index("\n}", start) + 2
    (work / "selector.inc").write_text(decoder[start:end])
    common = (vulkan / "vk_common_operations.cpp").read_text()
    start = common.index("template <typename Devices>\nstatic int selectAndroidGpu(")
    (work / "gpu.inc").write_text(common[start:common.index("\n}", start) + 2])
    renderer = (backend / "host/virtio_gpu_gfxstream_renderer.cpp").read_text()
    start = renderer.index("RendererPtr GetRenderer(")
    (work / "renderer.inc").write_text(renderer[start:renderer.index("\n}", start) + 2])
    structs = (vulkan / "vk_decoder_internal_structs.h").read_text()
    blobs = (backend / "host/common/include/gfxstream/host/external_object_manager.h").read_text()
    for source, marker, name in [(structs, "class FenceGeneration {", "generation"),
                                 (blobs, "struct BlobDescriptorType {", "blob")]:
        start = source.index(marker)
        (work / f"{name}.inc").write_text(source[start:source.index("\n};", start) + 3])
    (work / "test.cpp").write_text(HARNESS)
    exe = work / "test"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-pthread", "-I", vulkan, "-I",
                    backend / "third_party/vulkan/include", work / "test.cpp", "-o", exe], check=True)
    subprocess.run([exe], check=True, timeout=10)
    print("Vulkan 1.1–1.4: renderer startup, GPU selection, 128 dispatch cases, fence generations and descriptor ownership passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check(prepare_source(args.cache.resolve(), work), work)
