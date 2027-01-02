#include "vk_loader.h"

#include <dlfcn.h>

namespace bench3d {

bool VkFuncs::load_global(std::string* err) {
    lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        if (err) *err = std::string("dlopen(libvulkan.so) failed: ") + (dlerror() ? dlerror() : "");
        return false;
    }
    GetInstanceProcAddr = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(lib, "vkGetInstanceProcAddr"));
    if (!GetInstanceProcAddr) {
        if (err) *err = "vkGetInstanceProcAddr missing";
        unload();
        return false;
    }
    CreateInstance = reinterpret_cast<PFN_vkCreateInstance>(GetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!CreateInstance) {
        if (err) *err = "vkCreateInstance missing";
        unload();
        return false;
    }
    return true;
}

#define LOAD_INST(name) do { \
    name = reinterpret_cast<PFN_vk##name>(GetInstanceProcAddr(inst, "vk" #name)); \
    if (!name) { if (err) *err = "Missing instance proc vk" #name; return false; } \
} while (0)

bool VkFuncs::load_instance(VkInstance inst, std::string* err) {
    LOAD_INST(GetDeviceProcAddr);
    LOAD_INST(DestroyInstance);
    LOAD_INST(EnumeratePhysicalDevices);
    LOAD_INST(GetPhysicalDeviceProperties);
    LOAD_INST(GetPhysicalDeviceMemoryProperties);
    LOAD_INST(GetPhysicalDeviceQueueFamilyProperties);
    LOAD_INST(GetPhysicalDeviceFormatProperties);
    LOAD_INST(CreateAndroidSurfaceKHR);
    LOAD_INST(DestroySurfaceKHR);
    LOAD_INST(GetPhysicalDeviceSurfaceSupportKHR);
    LOAD_INST(GetPhysicalDeviceSurfaceCapabilitiesKHR);
    LOAD_INST(GetPhysicalDeviceSurfaceFormatsKHR);
    LOAD_INST(CreateDevice);
    return true;
}

#define LOAD_DEV(name) do { \
    name = reinterpret_cast<PFN_vk##name>(GetDeviceProcAddr(dev, "vk" #name)); \
    if (!name) { if (err) *err = "Missing device proc vk" #name; return false; } \
} while (0)

bool VkFuncs::load_device(VkDevice dev, std::string* err) {
    LOAD_DEV(DestroyDevice);
    LOAD_DEV(GetDeviceQueue);
    LOAD_DEV(DeviceWaitIdle);
    LOAD_DEV(QueueSubmit);
    LOAD_DEV(QueueWaitIdle);
    LOAD_DEV(CreateSwapchainKHR);
    LOAD_DEV(DestroySwapchainKHR);
    LOAD_DEV(GetSwapchainImagesKHR);
    LOAD_DEV(AcquireNextImageKHR);
    LOAD_DEV(QueuePresentKHR);
    LOAD_DEV(CreateImage);
    LOAD_DEV(DestroyImage);
    LOAD_DEV(GetImageMemoryRequirements);
    LOAD_DEV(BindImageMemory);
    LOAD_DEV(CreateImageView);
    LOAD_DEV(DestroyImageView);
    LOAD_DEV(CreateSampler);
    LOAD_DEV(DestroySampler);
    LOAD_DEV(CreateBuffer);
    LOAD_DEV(DestroyBuffer);
    LOAD_DEV(GetBufferMemoryRequirements);
    LOAD_DEV(BindBufferMemory);
    LOAD_DEV(AllocateMemory);
    LOAD_DEV(FreeMemory);
    LOAD_DEV(MapMemory);
    LOAD_DEV(UnmapMemory);
    LOAD_DEV(CreateShaderModule);
    LOAD_DEV(DestroyShaderModule);
    LOAD_DEV(CreateDescriptorSetLayout);
    LOAD_DEV(DestroyDescriptorSetLayout);
    LOAD_DEV(CreateDescriptorPool);
    LOAD_DEV(DestroyDescriptorPool);
    LOAD_DEV(AllocateDescriptorSets);
    LOAD_DEV(UpdateDescriptorSets);
    LOAD_DEV(CreatePipelineLayout);
    LOAD_DEV(DestroyPipelineLayout);
    LOAD_DEV(CreateRenderPass);
    LOAD_DEV(DestroyRenderPass);
    LOAD_DEV(CreateGraphicsPipelines);
    LOAD_DEV(DestroyPipeline);
    LOAD_DEV(CreateFramebuffer);
    LOAD_DEV(DestroyFramebuffer);
    LOAD_DEV(CreateCommandPool);
    LOAD_DEV(DestroyCommandPool);
    LOAD_DEV(AllocateCommandBuffers);
    LOAD_DEV(ResetCommandBuffer);
    LOAD_DEV(BeginCommandBuffer);
    LOAD_DEV(EndCommandBuffer);
    LOAD_DEV(CreateSemaphore);
    LOAD_DEV(DestroySemaphore);
    LOAD_DEV(CreateFence);
    LOAD_DEV(DestroyFence);
    LOAD_DEV(WaitForFences);
    LOAD_DEV(ResetFences);
    LOAD_DEV(CmdBeginRenderPass);
    LOAD_DEV(CmdEndRenderPass);
    LOAD_DEV(CmdBindPipeline);
    LOAD_DEV(CmdSetViewport);
    LOAD_DEV(CmdSetScissor);
    LOAD_DEV(CmdBindVertexBuffers);
    LOAD_DEV(CmdBindIndexBuffer);
    LOAD_DEV(CmdBindDescriptorSets);
    LOAD_DEV(CmdPushConstants);
    LOAD_DEV(CmdDrawIndexed);
    LOAD_DEV(CmdPipelineBarrier);
    LOAD_DEV(CmdCopyBuffer);
    LOAD_DEV(CmdCopyBufferToImage);
    LOAD_DEV(CmdCopyImageToBuffer);
    LOAD_DEV(CmdBlitImage);
    return true;
}

void VkFuncs::unload() {
    if (lib) {
        dlclose(lib);
        lib = nullptr;
    }
}

} // namespace bench3d
