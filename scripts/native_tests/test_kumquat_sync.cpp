// Compile with the actual Mesa helper from the patched build inputs.
#include "VirtGpuKumquatSync.h"
#include "fence_status.h"

#include <cassert>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <optional>
#include <unordered_map>
#include <unistd.h>
#include <vulkan/vulkan_core.h>
#if defined(__linux__)
#include <sys/eventfd.h>
#endif

// Exercise the production ResourceTracker methods with ordinary, non-exportable
// fences. Only the host RPC is simulated, including a failed reset.
struct VkEncoder {
    VkResult reset = VK_SUCCESS;
    VkResult statusResult = VK_NOT_READY;
    bool asyncResetEnabled = true;
    int syncResetRpcCalls = 0;
    int asyncResetRpcCalls = 0;
    int statusRpcCalls = 0;
    VkResult vkResetFences(VkDevice, uint32_t, const VkFence*, bool) {
        ++syncResetRpcCalls;
        return reset;
    }
    bool vkResetFencesAsyncVINE(VkDevice, uint32_t, const VkFence*, uint64_t, bool) {
        if (!asyncResetEnabled) return false;
        ++asyncResetRpcCalls;
        return true;
    }
    VkResult vkGetFenceStatus(VkDevice, VkFence, bool) {
        ++statusRpcCalls;
        return statusResult;
    }
};

struct ResourceTracker {
    struct FenceInfo {
        bool external = false;
        std::optional<int> syncFd;
        int32_t statusSlot = -1;
        uint64_t submitGen = 0;
        bool inFlight = false;
        bool signaledOnCreate = false;
        const gfxstream::fence_status::Page* statusPage = nullptr;
    };
    gfxstream::SyncHelper* mSyncHelper;
    std::recursive_mutex mLock;
    std::unordered_map<VkFence, FenceInfo> info_VkFence;
    VkResult on_vkImportFenceFdKHR(void*, VkResult, VkDevice, const VkImportFenceFdInfoKHR*);
    VkResult on_vkResetFences(void*, VkResult, VkDevice, uint32_t, const VkFence*);
    VkResult on_vkGetFenceStatus(void*, VkResult, VkDevice, VkFence);
    void unregister_VkFence(VkFence);
};

#define VK_USE_PLATFORM_ANDROID_KHR 1
#define mesa_loge(...) ((void)0)
#include "imports.inc"

static void checkImports(gfxstream::SyncHelper& sync) {
    VkEncoder host;
    ResourceTracker tracker{&sync};
    const VkFence fence = reinterpret_cast<VkFence>(uintptr_t{1});
    tracker.info_VkFence.emplace(fence, ResourceTracker::FenceInfo{});
    VkImportFenceFdInfoKHR info{};
    info.sType = VK_STRUCTURE_TYPE_IMPORT_FENCE_FD_INFO_KHR;
    info.fence = fence;
    info.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
    auto importFence = [&](int fd, VkFenceImportFlags flags = VK_FENCE_IMPORT_TEMPORARY_BIT) {
        info.fd = fd;
        info.flags = flags;
        return tracker.on_vkImportFenceFdKHR(&host, VK_SUCCESS, nullptr, &info);
    };
    auto status = [&] { return tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence); };
    auto reset = [&] { return tracker.on_vkResetFences(&host, VK_SUCCESS, nullptr, 1, &fence); };
    auto closed = [](int fd) { return fcntl(fd, F_GETFD) == -1 && errno == EBADF; };
    int descriptors[2];
    assert(pipe(descriptors) == 0);
    const int first = sync.dup(descriptors[0]);
    const int next = sync.dup(descriptors[0]);
    assert(first >= 0 && next >= 0);
    assert(importFence(first) == VK_SUCCESS && status() == VK_NOT_READY);
    assert(importFence(next, 0) == VK_ERROR_INVALID_EXTERNAL_HANDLE);
    assert(!closed(first) && !closed(next));
    assert(importFence(next) == VK_SUCCESS && closed(first));
    assert(write(descriptors[1], "x", 1) == 1);
    assert(status() == VK_SUCCESS);
    host.reset = VK_ERROR_DEVICE_LOST;
    assert(reset() == VK_ERROR_DEVICE_LOST && status() == VK_SUCCESS && !closed(next));
    host.reset = VK_SUCCESS;
    assert(reset() == VK_SUCCESS && status() == VK_NOT_READY && closed(next));
    assert(importFence(-1) == VK_SUCCESS && status() == VK_SUCCESS);
    assert(reset() == VK_SUCCESS && status() == VK_NOT_READY);
    assert(importFence(descriptors[0]) == VK_SUCCESS);
    tracker.unregister_VkFence(fence);
    assert(closed(descriptors[0]));
    assert(close(descriptors[1]) == 0);
}

static void checkFenceStatusTable(gfxstream::SyncHelper& sync) {
    gfxstream::fence_status::Page page{};
    std::memset(&page, 0, sizeof(page));
    page.header.magic = gfxstream::fence_status::kMagic;
    page.header.version = gfxstream::fence_status::kVersion;
    page.header.capacity = gfxstream::fence_status::kCapacity;
    page.header.flags.store(0, std::memory_order_release);

    VkEncoder host;
    ResourceTracker tracker{&sync};
    const VkFence fence = reinterpret_cast<VkFence>(uintptr_t{7});
    ResourceTracker::FenceInfo info{};
    info.statusPage = &page;
    info.statusSlot = 3;
    info.signaledOnCreate = true;
    info.submitGen = 1;
    info.inFlight = false;
    page.slots[3].handle.store(0xABCD, std::memory_order_release);
    page.slots[3].completed_gen.store(1, std::memory_order_release);
    tracker.info_VkFence.emplace(fence, info);

    // 1. Created signaled -> VK_SUCCESS with zero host RPC.
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_SUCCESS);
    assert(host.statusRpcCalls == 0);

    // 2. Reset tracked fence -> async reset (0 sync RPC) + VK_NOT_READY with 0 status RPC.
    assert(tracker.on_vkResetFences(&host, VK_SUCCESS, nullptr, 1, &fence) == VK_SUCCESS);
    assert(host.asyncResetRpcCalls == 1 && host.syncResetRpcCalls == 0);
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_NOT_READY);
    assert(host.statusRpcCalls == 0);

    // 3. Simulated submit gen=2 -> VK_NOT_READY until host advances completed_gen to 2.
    tracker.info_VkFence[fence].submitGen = 2;
    tracker.info_VkFence[fence].inFlight = true;
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_NOT_READY);
    assert(host.statusRpcCalls == 0);
    page.slots[3].completed_gen.store(2, std::memory_order_release);
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_SUCCESS);
    assert(host.statusRpcCalls == 0);

    // 4. Temporary SYNC_FD import still takes precedence over shared slot.
    int pipeFds[2];
    assert(pipe(pipeFds) == 0);
    VkImportFenceFdInfoKHR imp{VK_STRUCTURE_TYPE_IMPORT_FENCE_FD_INFO_KHR};
    imp.fence = fence;
    imp.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
    imp.flags = VK_FENCE_IMPORT_TEMPORARY_BIT;
    imp.fd = pipeFds[0];
    assert(tracker.on_vkImportFenceFdKHR(&host, VK_SUCCESS, nullptr, &imp) == VK_SUCCESS);
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_NOT_READY);
    assert(write(pipeFds[1], "1", 1) == 1);
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_SUCCESS);
    assert(tracker.on_vkResetFences(&host, VK_SUCCESS, nullptr, 1, &fence) == VK_SUCCESS);
    assert(host.syncResetRpcCalls == 1 && host.asyncResetRpcCalls == 1);
    assert(close(pipeFds[1]) == 0);
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_NOT_READY);
    assert(host.statusRpcCalls == 0);

    // 4b. When kFlagDeviceLost or kFlagNeedsStaging is set, tracked reset falls back to sync.
    page.header.flags.store(gfxstream::fence_status::kFlagNeedsStaging, std::memory_order_release);
    assert(tracker.on_vkResetFences(&host, VK_SUCCESS, nullptr, 1, &fence) == VK_SUCCESS);
    assert(host.syncResetRpcCalls == 2 && host.asyncResetRpcCalls == 1);
    page.header.flags.store(0, std::memory_order_release);

    // 5. Slot fallback bit forces host RPC.
    tracker.info_VkFence[fence].submitGen = 3;
    tracker.info_VkFence[fence].inFlight = true;
    page.slots[3].completed_gen.store(3 | gfxstream::fence_status::kGenFallbackBit,
                                      std::memory_order_release);
    host.statusResult = VK_NOT_READY;
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_NOT_READY);
    assert(host.statusRpcCalls == 1);

    // 6. kFlagNeedsStaging and kFlagDeviceLost force host RPC.
    page.slots[3].completed_gen.store(3, std::memory_order_release);
    page.header.flags.store(gfxstream::fence_status::kFlagNeedsStaging, std::memory_order_release);
    host.statusResult = VK_SUCCESS;
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_SUCCESS);
    assert(host.statusRpcCalls == 2);

    page.header.flags.store(gfxstream::fence_status::kFlagDeviceLost, std::memory_order_release);
    host.statusResult = VK_ERROR_DEVICE_LOST;
    assert(tracker.on_vkGetFenceStatus(&host, VK_SUCCESS, nullptr, fence) == VK_ERROR_DEVICE_LOST);
    assert(host.statusRpcCalls == 3);

    tracker.unregister_VkFence(fence);
}

int main() {
    gfxstream::VirtGpuKumquatSyncHelper sync;
    checkImports(sync);
    checkFenceStatusTable(sync);
    int fds[2];
    assert(pipe(fds) == 0);
    const int copy = sync.dup(fds[0]);
    assert(copy >= 0);
    // A zero-time status request must return even when the fd is blocking.
    assert(sync.wait(fds[0], 0) == -1 && errno == ETIMEDOUT);
    assert(sync.wait(-1, 0) == -1 && errno == EBADF);
    // The reader cannot write the payload back. A second consumer must
    // observe the same signal, and the payload belongs to the receiver.
    const uint8_t byte = 42;
    assert(write(fds[1], &byte, 1) == 1);
    assert(sync.wait(copy, -1) == 0);
    assert(sync.wait(fds[0], 0) == 0);
    uint8_t result = 0;
    assert(read(fds[0], &result, 1) == 1 && result == byte);
    assert(sync.wait(copy, 0) == -1 && errno == ETIMEDOUT);
    assert(sync.close(copy) == 0);
    assert(sync.wait(copy, 0) == -1 && errno == EBADF);
    assert(close(fds[1]) == 0);
    assert(sync.wait(fds[0], 0) < 0);
    assert(sync.close(fds[0]) == 0);
#if defined(__linux__)
    const int event = eventfd(0, EFD_CLOEXEC);
    assert(event >= 0);
    assert(sync.wait(event, 0) == -1 && errno == ETIMEDOUT);
    const uint64_t count = 9;
    assert(write(event, &count, sizeof(count)) == sizeof(count));
    assert(sync.wait(event, 0) == 0 && sync.wait(event, 0) == 0);
    uint64_t observed = 0;
    assert(read(event, &observed, sizeof(observed)) == sizeof(observed));
    assert(observed == count);
    assert(sync.close(event) == 0);
#endif
}
