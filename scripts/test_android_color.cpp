// Exercise the actual Android color allocator with a strict fake Vulkan driver.
// Stub gralloc only. Vulkan ABI types come from the pinned Khronos headers.
#include <cassert>
#include <cstdint>
#include <optional>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

enum {
    AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM = 1,
    AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM = 4,
    AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT = 22,
    AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM = 43,
    AHARDWAREBUFFER_FORMAT_R8_UNORM = 56,
    AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE = 1 << 8,
    AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER = 1 << 9,
    AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY = 1 << 11,
};
struct AHardwareBuffer_Desc { uint32_t width, height, layers, format, usage; };
struct AHardwareBuffer { int refs = 0; };
static AHardwareBuffer initial, exported;
static bool rejectOverlay = false;
static int AHardwareBuffer_allocate(const AHardwareBuffer_Desc* desc, AHardwareBuffer** out) {
    assert(desc->format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM);
    if (rejectOverlay && (desc->usage & AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY)) {
        *out = nullptr;
        return -1;
    }
    *out = &initial;
    ++initial.refs;
    return 0;
}
static void AHardwareBuffer_release(AHardwareBuffer* b) { assert(--b->refs == 0); }
using ExternalHandleType = intptr_t;
enum { STREAM_HANDLE_TYPE_PLATFORM_AHB = 1 };
struct ExternalHandleInfo { ExternalHandleType handle; int type; };
struct Memory {
    VkDeviceSize size;
    uint32_t typeIndex;
    VkDeviceMemory memory;
    bool dedicatedAllocation;
    std::optional<ExternalHandleInfo> handleInfo;
};
#include "android_color_buffer.h"

static VkDeviceSize size;
static VkFormat format;
static bool bound;
static VkImage image = reinterpret_cast<VkImage>(1);
static VkResult properties(VkDevice, const AHardwareBuffer* b, VkAndroidHardwareBufferPropertiesANDROID* p) {
    assert(b == &initial);
    static_cast<VkAndroidHardwareBufferFormatPropertiesANDROID*>(p->pNext)->format = format;
    p->allocationSize = size;
    p->memoryTypeBits = 2;
    return VK_SUCCESS;
}
static VkResult allocate(VkDevice, const VkMemoryAllocateInfo* p, const VkAllocationCallbacks*,
                         VkDeviceMemory* memory) {
    assert(p->allocationSize == size && p->memoryTypeIndex == 1);
    const void* next;
    if (size) {
        auto* in = static_cast<const VkImportAndroidHardwareBufferInfoANDROID*>(p->pNext);
        assert(in->sType == VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID);
        assert(in->buffer == &initial);
        next = in->pNext;
    } else {
        auto* out = static_cast<const VkExportMemoryAllocateInfo*>(p->pNext);
        assert(out->sType == VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO);
        assert(out->handleTypes == VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID);
        next = out->pNext;
    }
    auto* dedicated = static_cast<const VkMemoryDedicatedAllocateInfo*>(next);
    assert(dedicated->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO);
    assert(dedicated->image == image && !dedicated->buffer && !dedicated->pNext);
    *memory = reinterpret_cast<VkDeviceMemory>(2);
    return VK_SUCCESS;
}
static VkResult bind(VkDevice, VkImage i, VkDeviceMemory mem, VkDeviceSize offset) {
    assert(i == image && mem && !offset);
    bound = true;
    return VK_SUCCESS;
}
static VkResult getBuffer(VkDevice, const VkMemoryGetAndroidHardwareBufferInfoANDROID* q,
                          AHardwareBuffer** out) {
    assert(!size && bound && q->memory);
    ++exported.refs;
    *out = &exported;
    return VK_SUCCESS;
}
int main() {
    struct {
        PFN_vkGetAndroidHardwareBufferPropertiesANDROID vkGetAndroidHardwareBufferPropertiesANDROID = properties;
        PFN_vkGetMemoryAndroidHardwareBufferANDROID vkGetMemoryAndroidHardwareBufferANDROID = getBuffer;
        PFN_vkAllocateMemory vkAllocateMemory = allocate;
        PFN_vkBindImageMemory vkBindImageMemory = bind;
        PFN_vkFreeMemory vkFreeMemory = nullptr;
    } driver;
    VkPhysicalDeviceMemoryProperties memory{};
    memory.memoryTypeCount = 2;
    memory.memoryTypes[1].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
    VkImageCreateInfo ci{};
    ci.format = VK_FORMAT_R8G8B8A8_UNORM;
    ci.extent = {64, 64, 1};
    ci.mipLevels = ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT;
    auto run = [&](VkDeviceSize bytes, VkFormat actual, VkResult expected) {
        size = bytes;
        format = actual;
        bound = false;
        Memory out{};
        assert(gfxstream::host::vk::bindAndroidColor(&driver, VK_NULL_HANDLE, memory, ci, image,
                   VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, out) == expected);
        assert(bound == (expected == VK_SUCCESS));
        if (bound) {
            assert(out.dedicatedAllocation && out.size == bytes);
            auto* handle = reinterpret_cast<AHardwareBuffer*>(out.handleInfo->handle);
            assert(handle == (bytes ? &initial : &exported));
            AHardwareBuffer_release(handle);
        }
        assert(!initial.refs && !exported.refs);
    };
    run(16384, ci.format, VK_SUCCESS);
    run(0, ci.format, VK_SUCCESS);
    run(4096, VK_FORMAT_R8_UNORM, VK_ERROR_FORMAT_NOT_SUPPORTED);
    driver.vkGetMemoryAndroidHardwareBufferANDROID = nullptr;
    run(0, ci.format, VK_ERROR_EXTENSION_NOT_PRESENT);
    run(16384, ci.format, VK_SUCCESS);
    rejectOverlay = true;
    run(16384, ci.format, VK_SUCCESS);
    rejectOverlay = false;
}
