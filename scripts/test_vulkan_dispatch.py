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
#include <unordered_map>
#include <vector>
#include <cstdio>
#include <unistd.h>
#include <fcntl.h>
#include "android_blob.h"
#include "fence_status_table.h"
#include "gfxstream/host/process_resources.h"
#include "gfxstream/containers/HybridEntityManager.h"
#include "cereal/common/goldfish_vk_dispatch.h"
using gfxstream::host::vk::VulkanDispatch;
#include "rwmutex.inc"
#include "selector.inc"
#include "gpu.inc"
#include "completion.inc"
using DeviceOpWaitable = std::shared_ptr<DeviceOpCompletion>;
#include "generation.inc"

static void sequenceChecks() {
    using namespace std::chrono_literals;
    using gfxstream::host::ProcessResources;
    auto process = ProcessResources::create();
    auto* done = process->getSequenceNumberPtr();
    std::atomic_bool exiting{false};
    std::atomic_uint reports{0};
    std::promise<void> warned;
    auto report = [&](uint32_t value) { assert(value == 1); ++reports; warned.set_value(); };
    assert(process->waitForSequence(1, exiting, report));
    done->store(UINT32_MAX);
    assert(process->waitForSequence(0, exiting, report));
    done->store(0);
    auto wait = [&](uint32_t seq) {
        return std::async(std::launch::async, [&, seq] {
            return process->waitForSequence(seq, exiting, report);
        });
    };
    auto pending = wait(2);
    assert(pending.wait_for(10ms) == std::future_status::timeout);
    done->store(1);
    assert(pending.get());
    auto duplicate = wait(1);
    assert(duplicate.wait_for(10ms) == std::future_status::timeout);
    exiting = true;
    done->notify();
    assert(!duplicate.get());
    exiting = false;
    auto gap = wait(3);
    assert(warned.get_future().wait_for(3s) == std::future_status::ready);
    assert(reports == 1 && gap.wait_for(20ms) == std::future_status::timeout);
    process->beginTeardown();
    assert(!gap.get() && reports == 1 && *done == 1);
    auto other = ProcessResources::create();
    assert(other->waitForSequence(1, exiting, report));
}

static void blobFdChecks() {
    using gfxstream::host::vk::duplicateBlobFd;
    const int page = getpagesize();
    auto* data = std::tmpfile();
    auto* aux = std::tmpfile();
    assert(data && aux);
    int payload = fileno(data), metadata = fileno(aux);
    int ro = open("/dev/null", O_RDONLY);
    assert(ro >= 0);
    for (int size : {page, 4 * page}) {
        assert(!ftruncate(payload, size));
        assert(!ftruncate(metadata, size * 2));
        assert(pwrite(payload, "X", 1, size - 1) == 1);
        int candidates[] = {ro, metadata, payload};
        for (int i = 0; i < 3; ++i) {
            int out = duplicateBlobFd(candidates, 3, size - 1);
            assert(out >= 0 && out != payload && fcntl(out, F_GETFD) == FD_CLOEXEC);
            char value = 0;
            assert(pread(out, &value, 1, size - 1) == 1 && value == 'X');
            close(out);
            std::rotate(candidates, candidates + 1, candidates + 3);
        }
        assert(!ftruncate(metadata, size));
        assert(duplicateBlobFd(candidates, 3, size) == -1);
        assert(duplicateBlobFd(candidates, 3, size + 1) == -1);
        assert(duplicateBlobFd(&ro, 1, size) == -1);
        assert(duplicateBlobFd(&payload, 1, SIZE_MAX) == -1);
        assert(fcntl(payload, F_GETFD) >= 0 && fcntl(metadata, F_GETFD) >= 0);
    }
    fclose(data);
    fclose(aux);
    close(ro);
}

namespace handles {
using BoxedHandle = uint64_t;
using UnboxedHandle = uint64_t;
using BoxedHandleTypeTag = int;
struct BoxedHandleInfo { uint64_t underlying; };
struct Store : std::unordered_map<uint64_t, BoxedHandleInfo> {
    BoxedHandleInfo* get(uint64_t h) { return &at(h); }
    void remove(uint64_t h) { erase(h); }
};
struct BoxedHandleManager {
    Store mStore;
    std::mutex mMutex;
    std::unordered_map<UnboxedHandle, BoxedHandle> mReverseMap;
    BoxedHandleInfo* get(uint64_t h) { return mStore.get(h); }
    void update(BoxedHandle, const BoxedHandleInfo&, BoxedHandleTypeTag);
    void remove(BoxedHandle);
};
#include "box.inc"
static void check() {
    for (bool update : {false, true}) {
        BoxedHandleManager manager;
        manager.mStore[1] = manager.mStore[2] = {42};
        manager.mReverseMap[42] = 2;
        if (update) manager.update(1, {43}, 0);
        manager.remove(1);
        assert(manager.mReverseMap.at(42) == 2);
        manager.remove(2);
        assert(manager.mReverseMap.empty());
    }
}
}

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
    assert(pending.wait(0) == VK_TIMEOUT);
    assert(pending.wait(1000000) == VK_TIMEOUT);
    auto worker = std::async(std::launch::async, [&] { return pending.wait(UINT64_MAX); });
    pending.retire();
    pending.submit();
    assert(worker.wait_for(1s) == std::future_status::ready);
    assert(worker.get() == VK_ERROR_DEVICE_LOST);

    for (bool dispatchFirst : {false, true}) {
        FenceGeneration generation;
        int calls = 0;
        auto op = std::make_shared<DeviceOpCompletion>([&](uint64_t ns) {
            ++calls;
            return ns ? VK_SUCCESS : VK_NOT_READY;
        });
        if (dispatchFirst) generation.submit();
        else generation.attach(op);
        assert(generation.wait(0) == VK_TIMEOUT && calls == 0);
        if (dispatchFirst) generation.attach(op);
        else generation.submit();
        assert(generation.wait(0) == VK_TIMEOUT && calls == 1);
        assert(generation.wait(1000000000) == VK_SUCCESS && calls == 2);
        assert(generation.wait(0) == VK_SUCCESS && calls == 2);
        generation.retire();
        assert(generation.wait(0) == VK_ERROR_DEVICE_LOST);
    }
    FenceGeneration submitted;
    std::promise<void> waiting, finish;
    auto started = waiting.get_future();
    auto release = finish.get_future();
    auto use = std::make_shared<DeviceOpCompletion>([&](uint64_t ns) {
        assert(ns > 0);
        waiting.set_value();
        release.wait();
        return VK_SUCCESS;
    });
    submitted.submit(use);
    auto blocked = std::async(std::launch::async, [&] { return submitted.wait(UINT64_MAX); });
    assert(started.wait_for(1s) == std::future_status::ready);
    assert(use->wait(0) == VK_TIMEOUT);
    submitted.retire();
    finish.set_value();
    assert(blocked.wait_for(1s) == std::future_status::ready);
    assert(blocked.get() == VK_ERROR_DEVICE_LOST);
    assert(use->wait(0) == VK_SUCCESS);
    auto lost = std::make_shared<DeviceOpCompletion>([](uint64_t) { std::abort(); return VK_SUCCESS; });
    lost->retire();
    assert(lost->wait(0) == VK_ERROR_DEVICE_LOST);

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

static void fenceStatusManagerChecks() {
    using namespace gfxstream::fence_status;
    using gfxstream::host::vk::FenceStatusSlotManager;
    assert(isSetupId(makeSetupId(42)) && setupBlobId(makeSetupId(42)) == 42);
    assert(!isSetupId(makeSetupId(0)));
    assert(!isSetupId(UINT64_MAX));
    assert(!isSetupId(12345));

    Page page{};
    FenceStatusSlotManager mgr(&page);
    assert(page.header.magic == kMagic && page.header.version == kVersion &&
           page.header.capacity == kCapacity && page.header.flags.load() == 0);

    // Unsignaled & signaled slot allocation + monotonic submit/complete.
    const int32_t s0 = mgr.allocSlot(0x1001, false);
    const int32_t s1 = mgr.allocSlot(0x1002, true);
    assert(s0 >= 0 && s1 >= 0 && s0 != s1);
    assert(page.slots[s0].handle.load() == 0x1001 && page.slots[s0].completed_gen.load() == 0);
    assert(page.slots[s1].handle.load() == 0x1002 && page.slots[s1].completed_gen.load() == 1);

    const uint64_t g1 = mgr.beginSubmit(s0);
    assert(g1 == 1);
    mgr.addPendingFd(s0);
    const uint64_t g2 = mgr.beginSubmit(s0);
    assert(g2 == 2);
    // Out-of-order completion of g2 before g1 must stay at 2 (monotonic).
    mgr.advanceCompleted(s0, g2);
    assert(page.slots[s0].completed_gen.load() == 2);
    mgr.finishPendingFd(s0, g1, false);
    assert(page.slots[s0].completed_gen.load() == 2);

    // ABA guard: released slot with a pending fd must not be reused until finished.
    mgr.addPendingFd(s0);
    mgr.releaseSlot(s0);
    assert(page.slots[s0].handle.load() == 0);
    std::vector<int32_t> allocated;
    for (uint32_t i = 0; i < kCapacity; ++i) {
        int32_t slot = mgr.allocSlot(0x2000 + i, false);
        assert(slot != s0);
        if (slot >= 0) allocated.push_back(slot);
    }
    // Capacity - 2 slots available (s1 used + s0 has pending fd).
    assert(allocated.size() == kCapacity - 2);
    mgr.finishPendingFd(s0, g2, false);
    const int32_t reused = mgr.allocSlot(0x9999, false);
    assert(reused == s0 && page.slots[s0].handle.load() == 0x9999 &&
           page.slots[s0].completed_gen.load() == 0);

    // Fallback bit preserved across subsequent advances; error sets DeviceLost flag.
    mgr.markSlotFallback(s1);
    mgr.advanceCompleted(s1, 5);
    assert(page.slots[s1].completed_gen.load() == (5 | kGenFallbackBit));
    mgr.addPendingFd(s1);
    mgr.finishPendingFd(s1, 6, true);
    assert((page.header.flags.load() & kFlagDeviceLost) != 0);

    // Async buffer prefix & sequence counters + handle uniqueness.
    mgr.setHandlePrefix(7);
    assert(page.header.handle_prefix == 7);
    mgr.advanceAsyncResetSeq(10);
    mgr.advanceAsyncResetSeq(5);
    assert(page.header.completed_async_reset_seq.load() == 10);
    mgr.advanceAsyncBufferSeq(42);
    mgr.advanceAsyncBufferSeq(3);
    assert(page.header.completed_async_buffer_seq.load() == 42);
    const uint64_t bh1 = makeAsyncBufferBoxedHandle(7, 1);
    const uint64_t bh2 = makeAsyncBufferBoxedHandle(7, 2);
    const uint64_t bhOther = makeAsyncBufferBoxedHandle(8, 1);
    assert(bh1 != bh2 && bh1 != bhOther && (bh1 >> 48) == kTagVkBuffer);
    assert((static_cast<uint32_t>(bh1) & kAsyncBufferIndexBit) != 0);
}

static void lockAndShardChecks() {
    // Verify DecoderRwMutex allows concurrent readers and exclusive writers.
    DecoderRwMutex rw;
    std::atomic<int> activeReaders{0};
    std::atomic<int> maxConcurrentReaders{0};
    std::atomic<int> sharedValue{0};
    std::vector<std::thread> threads;
    for (int t = 0; t < 4; ++t) {
        threads.emplace_back([&] {
            for (int i = 0; i < 400; ++i) {
                DecoderReadLock rd(rw);
                int cur = activeReaders.fetch_add(1, std::memory_order_acq_rel) + 1;
                int prev = maxConcurrentReaders.load(std::memory_order_relaxed);
                while (cur > prev && !maxConcurrentReaders.compare_exchange_weak(prev, cur)) {}
                volatile int v = sharedValue.load(std::memory_order_relaxed);
                (void)v;
                activeReaders.fetch_sub(1, std::memory_order_acq_rel);
            }
        });
    }
    threads.emplace_back([&] {
        for (int i = 0; i < 200; ++i) {
            DecoderWriteLock wr(rw);
            assert(activeReaders.load(std::memory_order_acquire) == 0);
            sharedValue.fetch_add(1, std::memory_order_relaxed);
        }
    });
    for (auto& th : threads) th.join();
    assert(sharedValue.load() == 200);
    assert(maxConcurrentReaders.load() >= 1);

    // Verify sharded HybridEntityManager handles concurrent addFixedNoBump + get_const + remove.
    gfxstream::base::HybridEntityManager<64, uint64_t, uint64_t> store;
    const uint64_t hLow = store.add(111, 1);
    assert(store.get_const(hLow) && *store.get_const(hLow) == 111);
    // Reject low index in addFixedNoBump.
    assert(!store.addFixedNoBump(10, 999));
    // Populate across all 16 shards using high-range handles (same pattern as async VkBuffers).
    std::vector<uint64_t> highHandles;
    for (uint32_t i = 0; i < 256; ++i) {
        const uint64_t h = (1ULL << 48) | (1ULL << 32) | (0x10000000u + i);
        assert(store.addFixedNoBump(h, 1000 + i));
        assert(!store.addFixedNoBump(h, 2000 + i));
        highHandles.push_back(h);
    }
    std::atomic<bool> stop{false};
    std::vector<std::thread> readers;
    for (int t = 0; t < 4; ++t) {
        readers.emplace_back([&, t] {
            while (!stop.load(std::memory_order_relaxed)) {
                for (size_t i = t; i < 128; i += 4) {
                    const uint64_t* p = store.get_const(highHandles[i]);
                    assert(p && *p == 1000 + i);
                }
            }
        });
    }
    // Concurrently add/remove in the upper half while readers read the lower half.
    for (int round = 0; round < 20; ++round) {
        for (size_t i = 128; i < 256; ++i) store.remove(highHandles[i]);
        for (size_t i = 128; i < 256; ++i) {
            assert(store.addFixedNoBump(highHandles[i], 1000 + i));
        }
    }
    stop.store(true, std::memory_order_relaxed);
    for (auto& th : readers) th.join();
    store.clear();
    assert(store.get_const(highHandles[0]) == nullptr);
}

int main() {
    startup::check();
    gpuSelectionChecks();
    lifetimeChecks();
    blobFdChecks();
    sequenceChecks();
    handles::check();
    fenceStatusManagerChecks();
    lockAndShardChecks();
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
    handles = (vulkan / "vulkan_boxed_handles.cpp").read_text()
    (work / "box.inc").write_text(handles[handles.index("void BoxedHandleManager::update("):
                                          handles.index("void BoxedHandleManager::removeDelayed(")])
    start = decoder.index("class CAPABILITY(\"mutex\") DecoderRwMutex {")
    end = decoder.index("\nclass VkDecoderGlobalState::Impl {", start)
    (work / "rwmutex.inc").write_text(decoder[start:end])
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
    tracker = (vulkan / "device_op_tracker.h").read_text()
    ring = (backend / "host/ring_stream.cpp").read_text()
    sequence = (backend / "host/common/include/gfxstream/host/process_resources.h").read_text()
    for retry in ("maxSpins", "spinUntil(", "ring_buffer_yield(", "kMaxUnavailableReads", "sleepUs("):
        if retry in ring:
            raise RuntimeError(f"ASG input reintroduced active waiting via {retry}")
    if "changed.wait_for(" in sequence or "use.wait_for(" in decoder:
        raise RuntimeError("Vulkan ordering and operation completion must use notifications")
    # Host GLES + zero-copy Android AHB + native sync export invariants.
    cb = (backend / "host/color_buffer.cpp").read_text()
    frontend = (backend / "host/virtio_gpu_frontend.cpp").read_text()
    egl_api = (backend / "host/gl/glestranslator/egl/egl_os_api_egl.cpp").read_text()
    anb_ops = (vulkan / "vk_android_native_buffer_operations.cpp").read_text()
    if "ensureColorBufferGl()" not in cb or "AHardwareBuffer" not in cb:
        raise RuntimeError("ColorBuffer must lazily import Android AHB zero-copy into ColorBufferGl")
    if "takeEmulatedEglFenceSyncFd" not in frontend or "AcquireSync(syncId)" not in frontend:
        raise RuntimeError("VirtioGpuFrontend must export native GLES sync_fd via AcquireSync")
    if "eglExportNativeFenceFDANDROID" not in (backend / "host/gl/emulated_egl_fence_sync.cpp").read_text() or \
            "exportNativeFenceSyncFD" not in egl_api:
        raise RuntimeError("Host GLES translator must export Android native sync_file fences")
    if "ExternalMemory::Mode::AndroidAHB" not in decoder or "ExternalMemory::Mode::AndroidAHB" not in anb_ops:
        raise RuntimeError("Android AHB Vulkan fast paths must stay active when gfxstream-gles is enabled")
    for source, marker, name in [(tracker, "class DeviceOpCompletion {", "completion"),
                                 (structs, "class FenceGeneration {", "generation"),
                                 (blobs, "struct BlobDescriptorType {", "blob")]:
        start = source.index(marker)
        (work / f"{name}.inc").write_text(source[start:source.index("\n};", start) + 3])
    (work / "test.cpp").write_text(HARNESS)
    # test_android_color.cpp supplies a ref-counted fake gralloc on desktop.
    (work / "android").mkdir()
    (work / "android/hardware_buffer.h").touch()
    for source in (work / "test.cpp", Path(__file__).with_name("native_tests") / "test_android_color.cpp"):
        exe = work / source.stem
        subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-pthread", "-I", vulkan,
                        "-I", backend / "host/common/include", "-I", backend / "common/base/include",
                        "-I", backend / "third_party/vulkan/include", "-I", work,
                        source, "-o", exe], check=True)
        subprocess.run([exe], check=True, timeout=10)
    print("Vulkan 1.1–1.4: startup, GPU selection, 128 dispatch cases, fences, BLOB fds, "
          "handle reuse, sequence waits and AHB import/export passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check(prepare_source(args.cache.resolve(), work), work)
