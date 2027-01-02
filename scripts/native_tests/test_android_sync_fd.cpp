// Submit a reusable binary semaphore, then inspect the actual descriptor
// exported by Android's Vulkan loader. Run in a disposable guest.
#include <vulkan/vulkan.h>
#include <linux/sync_file.h>
#include <dirent.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>
#include <vector>

#define CHECK(expr) do { const VkResult rc = (expr); if (rc != VK_SUCCESS) { \
    std::fprintf(stderr, "%s returned %d\n", #expr, rc); return 1; } } while (0)

static int syncFiles() {
    DIR* dir = opendir("/proc/self/fd");
    if (!dir) return -1;
    int count = 0;
    while (const dirent* entry = readdir(dir)) {
        char target[64];
        ssize_t n = readlinkat(dirfd(dir), entry->d_name, target, sizeof(target) - 1);
        if (n < 0) continue;
        target[n] = 0;
        if (std::strcmp(target, "anon_inode:sync_file") == 0) ++count;
    }
    closedir(dir);
    return count;
}

int main() {
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo inst{};
    inst.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    inst.pApplicationInfo = &app;
    VkInstance instance{};
    CHECK(vkCreateInstance(&inst, nullptr, &instance));
    uint32_t count = 1;
    VkPhysicalDevice physical{};
    CHECK(vkEnumeratePhysicalDevices(instance, &count, &physical));
    if (!count) return 2;
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(physical, &props);
    std::printf("GPU %s\n", props.deviceName);
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, nullptr);
    std::vector<VkQueueFamilyProperties> families(count);
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, families.data());
    uint32_t index = 0;
    while (index < count && !(families[index].queueFlags & VK_QUEUE_GRAPHICS_BIT)) ++index;
    if (index == count) return 3;
    float priority = 1.f;
    VkDeviceQueueCreateInfo q{};
    q.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    q.queueCount = 1;
    q.queueFamilyIndex = index;
    q.pQueuePriorities = &priority;
    const char* ext[] = {VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME,
                         VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME};
    VkDeviceCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    info.queueCreateInfoCount = 1;
    info.pQueueCreateInfos = &q;
    info.enabledExtensionCount = 2;
    info.ppEnabledExtensionNames = ext;
    VkDevice device{};
    CHECK(vkCreateDevice(physical, &info, nullptr, &device));
    VkQueue queue{};
    vkGetDeviceQueue(device, index, 0, &queue);
    auto getFd = reinterpret_cast<PFN_vkGetSemaphoreFdKHR>(
        vkGetDeviceProcAddr(device, "vkGetSemaphoreFdKHR"));
    auto importFd = reinterpret_cast<PFN_vkImportFenceFdKHR>(
        vkGetDeviceProcAddr(device, "vkImportFenceFdKHR"));
    auto exportFd = reinterpret_cast<PFN_vkGetFenceFdKHR>(
        vkGetDeviceProcAddr(device, "vkGetFenceFdKHR"));
    if (!getFd || !importFd || !exportFd) return 4;
    // Android can import a temporary presentation fence into an ordinary
    // VkFence, even when it was not created for external export.
    VkFenceCreateInfo fc{};
    fc.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    VkFence fence{};
    CHECK(vkCreateFence(device, &fc, nullptr, &fence));
    VkExportFenceCreateInfo external{};
    external.sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO;
    external.handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
    fc.pNext = &external;
    VkFence transferable{};
    CHECK(vkCreateFence(device, &fc, nullptr, &transferable));
    const VkFence both[]{fence, transferable};
    VkImportFenceFdInfoKHR fi{};
    fi.sType = VK_STRUCTURE_TYPE_IMPORT_FENCE_FD_INFO_KHR;
    fi.fence = fence;
    fi.flags = VK_FENCE_IMPORT_TEMPORARY_BIT;
    fi.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
    VkExportSemaphoreCreateInfo ex{};
    ex.sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO;
    ex.handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
    VkSemaphoreCreateInfo sc{};
    sc.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    sc.pNext = &ex;
    VkSemaphore sem{};
    CHECK(vkCreateSemaphore(device, &sc, nullptr, &sem));
    int native = 0, stale = 0;
    const int before = syncFiles();
    if (before < 0) return 10;
    for (int n = 0; n < 32; ++n) {
        VkSubmitInfo submit{};
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.signalSemaphoreCount = 1;
        submit.pSignalSemaphores = &sem;
        CHECK(vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE));
        VkSemaphoreGetFdInfoKHR fdInfo{};
        fdInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR;
        fdInfo.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
        fdInfo.semaphore = sem;
        int fd = -2;
        CHECK(getFd(device, &fdInfo, &fd));
        if (fd == -1) continue;
        if (fd < 0) return 5;
        pollfd p{fd, POLLIN, 0};
        sync_file_info file{};
        if (poll(&p, 1, 3000) != 1 || p.revents != POLLIN) return 6;
        if (ioctl(fd, SYNC_IOC_FILE_INFO, &file) < 0) {
            std::perror("SYNC_IOC_FILE_INFO");
            return 7;
        }
        if (file.status != 1) return 8;
        ++native;
        // Cover replacement without reset, then explicit reset. After a
        // successful import only the driver may access the transferred fd.
        fi.fd = dup(fd);
        if (fi.fd < 0) return 11;
        CHECK(importFd(device, &fi));
        VkImportFenceFdInfoKHR copy = fi;
        copy.fence = transferable;
        copy.fd = dup(fd);
        if (copy.fd < 0) return 12;
        CHECK(importFd(device, &copy));
        CHECK(vkWaitForFences(device, 2, both, VK_FALSE, 0));
        CHECK(vkWaitForFences(device, 2, both, VK_TRUE, 0));
        VkFenceGetFdInfoKHR out{};
        out.sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR;
        out.fence = transferable;
        out.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
        int returned = -2;
        CHECK(exportFd(device, &out, &returned));
        if (returned < -1) return 13;
        if (returned >= 0) {
            sync_file_info exported{};
            if (ioctl(returned, SYNC_IOC_FILE_INFO, &exported) < 0 || exported.status != 1)
                return 14;
            close(returned);
        }
        if (vkGetFenceStatus(device, transferable) != VK_NOT_READY) ++stale;
        CHECK(vkWaitForFences(device, 2, both, VK_FALSE, 0));
        fi.fd = fd;
        CHECK(importFd(device, &fi));
        CHECK(vkWaitForFences(device, 1, &fence, VK_TRUE, 0));
        CHECK(vkGetFenceStatus(device, fence));
        CHECK(vkResetFences(device, 1, &fence));
        if (vkGetFenceStatus(device, fence) != VK_NOT_READY) ++stale;
    }
    fi.fd = -1;
    CHECK(importFd(device, &fi));
    CHECK(vkGetFenceStatus(device, fence));
    CHECK(vkResetFences(device, 1, &fence));
    if (vkGetFenceStatus(device, fence) != VK_NOT_READY) ++stale;
    CHECK(vkDeviceWaitIdle(device));
    vkDestroyFence(device, fence, nullptr);
    vkDestroyFence(device, transferable, nullptr);
    vkDestroySemaphore(device, sem, nullptr);
    const int after = syncFiles();
    std::printf("sync_file=%d signaled_without_fd=%d stale_resets=%d sync_files=%d->%d\n",
                native, 32 - native, stale, before, after);
    vkDestroyDevice(device, nullptr);
    vkDestroyInstance(instance, nullptr);
    return native > 0 && stale == 0 && before == after ? 0 : 9;
}
