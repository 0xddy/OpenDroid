#include "vk_engine.h"
#include "bench_scene.h"
#include "shaders/spirv_shaders.h"
#include "vk_loader.h"

#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace bench3d {

namespace {

constexpr const char* kTag = "OdBench3D-VK";
constexpr int kShadowSize = 2048;
constexpr int kMaxInFlight = 3;

double now_ms() {
    using clock = std::chrono::steady_clock;
    return std::chrono::duration<double, std::milli>(clock::now().time_since_epoch()).count();
}

struct VkBuf {
    VkBuffer buf = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    void* mapped = nullptr;
};

struct VkImg {
    VkImage img = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
};

struct VkCtx {
    VkFuncs vk;
    VkInstance instance = VK_NULL_HANDLE;
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props{};
    VkPhysicalDeviceMemoryProperties mem_props{};
    uint32_t queue_family = UINT32_MAX;
    VkDevice dev = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;

    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkFormat swap_fmt = VK_FORMAT_R8G8B8A8_UNORM;
    VkExtent2D swap_extent{};
    bool swap_can_transfer_src = false;
    bool swap_can_transfer_dst = false;
    std::vector<VkImage> swap_images;
    std::vector<VkImageView> swap_views;
    std::vector<VkFramebuffer> swap_fbs;
    std::vector<VkFence> swap_in_flight;

    VkFormat depth_fmt = VK_FORMAT_D32_SFLOAT;
    VkImageAspectFlags depth_barrier_aspect = VK_IMAGE_ASPECT_DEPTH_BIT;

    VkCommandPool cmd_pool = VK_NULL_HANDLE;
    VkCommandBuffer upload_cmd = VK_NULL_HANDLE;

    VkRenderPass main_pass = VK_NULL_HANDLE;
    VkRenderPass shadow_pass = VK_NULL_HANDLE;
    VkRenderPass readback_pass = VK_NULL_HANDLE; // onscreen final verification pass (-> TRANSFER_SRC_OPTIMAL)

    VkDescriptorSetLayout desc_layout = VK_NULL_HANDLE;
    VkPipelineLayout pipe_layout = VK_NULL_HANDLE;
    VkPipeline pbr_pipe = VK_NULL_HANDLE;
    VkPipeline pbr_blend_pipe = VK_NULL_HANDLE;
    VkPipeline shadow_pipe = VK_NULL_HANDLE;
    VkDescriptorPool desc_pool = VK_NULL_HANDLE;

    VkBuf vbo{};
    VkBuf ibo{};
    VkImg textures[8]{};
    VkSampler albedo_sampler = VK_NULL_HANDLE;
    VkSampler shadow_sampler = VK_NULL_HANDLE;

    // Shared onscreen depth image (resized to swap_extent)
    VkImg onscreen_depth{};

    // Per-frame-in-flight resources
    VkCommandBuffer cmds[kMaxInFlight]{};
    VkBuf ubo[kMaxInFlight]{};
    VkFence fences[kMaxInFlight]{};
    VkSemaphore avail_sems[kMaxInFlight]{};
    VkSemaphore done_sems[kMaxInFlight]{};
    VkImg off_color[kMaxInFlight]{};
    VkImg off_depth[kMaxInFlight]{};
    VkFramebuffer off_fbs[kMaxInFlight]{};
    VkImg shadow_imgs[kMaxInFlight]{};
    VkFramebuffer shadow_fbs[kMaxInFlight]{};
    VkDescriptorSet desc_sets[kMaxInFlight][8]{};

    uint32_t find_mem_type(uint32_t bits, VkMemoryPropertyFlags want) const {
        for (uint32_t i = 0; i < mem_props.memoryTypeCount; ++i) {
            if ((bits & (1u << i)) && (mem_props.memoryTypes[i].propertyFlags & want) == want) {
                return i;
            }
        }
        return UINT32_MAX;
    }

    bool create_buffer(VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags mem_flags,
                       VkBuf* out, bool persist_map = false) {
        VkBufferCreateInfo bci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
        bci.size = size;
        bci.usage = usage;
        bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (vk.CreateBuffer(dev, &bci, nullptr, &out->buf) != VK_SUCCESS) return false;
        VkMemoryRequirements req{};
        vk.GetBufferMemoryRequirements(dev, out->buf, &req);
        uint32_t mt = find_mem_type(req.memoryTypeBits, mem_flags);
        if (mt == UINT32_MAX) return false;
        VkMemoryAllocateInfo mai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = mt;
        if (vk.AllocateMemory(dev, &mai, nullptr, &out->mem) != VK_SUCCESS) return false;
        if (vk.BindBufferMemory(dev, out->buf, out->mem, 0) != VK_SUCCESS) return false;
        if (persist_map) {
            if (vk.MapMemory(dev, out->mem, 0, size, 0, &out->mapped) != VK_SUCCESS) return false;
        }
        return true;
    }

    void destroy_buffer(VkBuf* b) {
        if (!dev) return;
        if (b->mapped && b->mem) { vk.UnmapMemory(dev, b->mem); b->mapped = nullptr; }
        if (b->buf) { vk.DestroyBuffer(dev, b->buf, nullptr); b->buf = VK_NULL_HANDLE; }
        if (b->mem) { vk.FreeMemory(dev, b->mem, nullptr); b->mem = VK_NULL_HANDLE; }
    }

    bool create_image(uint32_t w, uint32_t h, VkFormat fmt, VkImageUsageFlags usage,
                      VkImageAspectFlags view_aspect, VkImg* out) {
        VkImageCreateInfo ici{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        ici.imageType = VK_IMAGE_TYPE_2D;
        ici.format = fmt;
        ici.extent = {w, h, 1};
        ici.mipLevels = 1;
        ici.arrayLayers = 1;
        ici.samples = VK_SAMPLE_COUNT_1_BIT;
        ici.tiling = VK_IMAGE_TILING_OPTIMAL;
        ici.usage = usage;
        ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (vk.CreateImage(dev, &ici, nullptr, &out->img) != VK_SUCCESS) return false;
        VkMemoryRequirements req{};
        vk.GetImageMemoryRequirements(dev, out->img, &req);
        uint32_t mt = find_mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (mt == UINT32_MAX) mt = find_mem_type(req.memoryTypeBits, 0);
        if (mt == UINT32_MAX) return false;
        VkMemoryAllocateInfo mai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = mt;
        if (vk.AllocateMemory(dev, &mai, nullptr, &out->mem) != VK_SUCCESS) return false;
        if (vk.BindImageMemory(dev, out->img, out->mem, 0) != VK_SUCCESS) return false;
        VkImageViewCreateInfo ivci{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        ivci.image = out->img;
        ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
        ivci.format = fmt;
        ivci.subresourceRange = {view_aspect, 0, 1, 0, 1};
        return vk.CreateImageView(dev, &ivci, nullptr, &out->view) == VK_SUCCESS;
    }

    void destroy_image(VkImg* img) {
        if (!dev) return;
        if (img->view) { vk.DestroyImageView(dev, img->view, nullptr); img->view = VK_NULL_HANDLE; }
        if (img->img) { vk.DestroyImage(dev, img->img, nullptr); img->img = VK_NULL_HANDLE; }
        if (img->mem) { vk.FreeMemory(dev, img->mem, nullptr); img->mem = VK_NULL_HANDLE; }
    }

    void barrier(VkCommandBuffer cmd, VkImage img, VkImageAspectFlags aspect,
                 VkImageLayout old_l, VkImageLayout new_l,
                 VkAccessFlags src_a, VkAccessFlags dst_a,
                 VkPipelineStageFlags src_s, VkPipelineStageFlags dst_s) {
        VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b.srcAccessMask = src_a;
        b.dstAccessMask = dst_a;
        b.oldLayout = old_l;
        b.newLayout = new_l;
        b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.image = img;
        b.subresourceRange = {aspect, 0, 1, 0, 1};
        vk.CmdPipelineBarrier(cmd, src_s, dst_s, 0, 0, nullptr, 0, nullptr, 1, &b);
    }

    bool submit_oneshot(VkCommandBuffer cmd) {
        if (vk.EndCommandBuffer(cmd) != VK_SUCCESS) return false;
        VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        si.commandBufferCount = 1;
        si.pCommandBuffers = &cmd;
        if (vk.QueueSubmit(queue, 1, &si, VK_NULL_HANDLE) != VK_SUCCESS) return false;
        return vk.QueueWaitIdle(queue) == VK_SUCCESS;
    }

    void destroy_all() {
        if (dev && vk.DeviceWaitIdle) vk.DeviceWaitIdle(dev);
        for (int i = 0; i < kMaxInFlight; ++i) {
            if (off_fbs[i]) vk.DestroyFramebuffer(dev, off_fbs[i], nullptr);
            if (shadow_fbs[i]) vk.DestroyFramebuffer(dev, shadow_fbs[i], nullptr);
            destroy_image(&off_color[i]);
            destroy_image(&off_depth[i]);
            destroy_image(&shadow_imgs[i]);
            destroy_buffer(&ubo[i]);
            if (fences[i]) vk.DestroyFence(dev, fences[i], nullptr);
            if (avail_sems[i]) vk.DestroySemaphore(dev, avail_sems[i], nullptr);
            if (done_sems[i]) vk.DestroySemaphore(dev, done_sems[i], nullptr);
        }
        destroy_image(&onscreen_depth);
        for (auto& t : textures) destroy_image(&t);
        if (albedo_sampler) vk.DestroySampler(dev, albedo_sampler, nullptr);
        if (shadow_sampler) vk.DestroySampler(dev, shadow_sampler, nullptr);
        destroy_buffer(&vbo);
        destroy_buffer(&ibo);
        if (desc_pool) vk.DestroyDescriptorPool(dev, desc_pool, nullptr);
        if (pbr_pipe) vk.DestroyPipeline(dev, pbr_pipe, nullptr);
        if (pbr_blend_pipe) vk.DestroyPipeline(dev, pbr_blend_pipe, nullptr);
        if (shadow_pipe) vk.DestroyPipeline(dev, shadow_pipe, nullptr);
        if (pipe_layout) vk.DestroyPipelineLayout(dev, pipe_layout, nullptr);
        if (desc_layout) vk.DestroyDescriptorSetLayout(dev, desc_layout, nullptr);
        if (main_pass) vk.DestroyRenderPass(dev, main_pass, nullptr);
        if (shadow_pass) vk.DestroyRenderPass(dev, shadow_pass, nullptr);
        if (readback_pass) vk.DestroyRenderPass(dev, readback_pass, nullptr);
        for (VkFramebuffer fb : swap_fbs) if (fb) vk.DestroyFramebuffer(dev, fb, nullptr);
        for (VkImageView iv : swap_views) if (iv) vk.DestroyImageView(dev, iv, nullptr);
        if (swapchain) vk.DestroySwapchainKHR(dev, swapchain, nullptr);
        if (cmd_pool) vk.DestroyCommandPool(dev, cmd_pool, nullptr);
        if (dev) vk.DestroyDevice(dev, nullptr);
        if (surface) vk.DestroySurfaceKHR(instance, surface, nullptr);
        if (instance) vk.DestroyInstance(instance, nullptr);
        vk.unload();
    }
};

std::string vendor_name_from_id(uint32_t id) {
    switch (id) {
        case 0x5143: return "Qualcomm";
        case 0x13B5: return "ARM";
        case 0x1010: return "Imagination";
        case 0x10DE: return "NVIDIA";
        case 0x1002: return "AMD";
        case 0x8086: return "Intel";
        case 0x1AE0: return "Google";
        default: {
            char buf[24];
            snprintf(buf, sizeof(buf), "0x%04x", id);
            return buf;
        }
    }
}

} // namespace

BenchResult run_vulkan_benchmark(ANativeWindow* window,
                                 const RunConfig& config,
                                 const std::atomic<bool>* cancel,
                                 ProgressCallback progress_cb,
                                 void* progress_user) {
    BenchResult res{};
    res.api_name = api_to_string(GraphicsApi::VULKAN);
    res.scene_id = scene_to_string(config.scene);
    res.offscreen = scene_is_offscreen(config.scene);

    if (!window) {
        res.error = "ANativeWindow is null";
        return res;
    }

    VkCtx ctx{};
    auto fail = [&](const std::string& msg) -> BenchResult {
        res.error = msg;
        ctx.destroy_all();
        return res;
    };

    if (!ctx.vk.load_global(&res.error)) return fail(res.error);

    // 1. Instance
    VkApplicationInfo app_info{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app_info.pApplicationName = "OpenDroid Bench3D";
    app_info.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    app_info.apiVersion = VK_API_VERSION_1_1;
    const char* inst_exts[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = &app_info;
    ici.enabledExtensionCount = 2;
    ici.ppEnabledExtensionNames = inst_exts;
    if (ctx.vk.CreateInstance(&ici, nullptr, &ctx.instance) != VK_SUCCESS) {
        return fail("vkCreateInstance failed");
    }
    if (!ctx.vk.load_instance(ctx.instance, &res.error)) return fail(res.error);

    // 2. Android Surface
    VkAndroidSurfaceCreateInfoKHR asci{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    asci.window = window;
    if (ctx.vk.CreateAndroidSurfaceKHR(ctx.instance, &asci, nullptr, &ctx.surface) != VK_SUCCESS) {
        return fail("vkCreateAndroidSurfaceKHR failed");
    }

    // 3. Pick PhysicalDevice (prefer hardware GPU over CPU)
    uint32_t dev_count = 0;
    ctx.vk.EnumeratePhysicalDevices(ctx.instance, &dev_count, nullptr);
    if (dev_count == 0) return fail("No Vulkan physical devices found");
    std::vector<VkPhysicalDevice> phys_devs(dev_count);
    ctx.vk.EnumeratePhysicalDevices(ctx.instance, &dev_count, phys_devs.data());

    int best_score = -1;
    for (VkPhysicalDevice pd : phys_devs) {
        VkPhysicalDeviceProperties p{};
        ctx.vk.GetPhysicalDeviceProperties(pd, &p);
        uint32_t qf_count = 0;
        ctx.vk.GetPhysicalDeviceQueueFamilyProperties(pd, &qf_count, nullptr);
        std::vector<VkQueueFamilyProperties> qfs(qf_count);
        ctx.vk.GetPhysicalDeviceQueueFamilyProperties(pd, &qf_count, qfs.data());
        uint32_t chosen_qf = UINT32_MAX;
        for (uint32_t i = 0; i < qf_count; ++i) {
            VkBool32 sup = VK_FALSE;
            ctx.vk.GetPhysicalDeviceSurfaceSupportKHR(pd, i, ctx.surface, &sup);
            if ((qfs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && sup == VK_TRUE) {
                chosen_qf = i;
                break;
            }
        }
        if (chosen_qf == UINT32_MAX) continue;
        int sc = 10;
        if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) sc = 100;
        else if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) sc = 90;
        else if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU) sc = 70;
        else if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) sc = 1;
        if (sc > best_score) {
            best_score = sc;
            ctx.phys = pd;
            ctx.props = p;
            ctx.queue_family = chosen_qf;
        }
    }
    if (!ctx.phys) return fail("No Vulkan graphics+present queue found");

    ctx.vk.GetPhysicalDeviceMemoryProperties(ctx.phys, &ctx.mem_props);
    res.vendor = vendor_name_from_id(ctx.props.vendorID);
    res.renderer = ctx.props.deviceName;
    char ver_buf[64];
    snprintf(ver_buf, sizeof(ver_buf), "Vulkan %u.%u.%u (drv 0x%x)",
             VK_VERSION_MAJOR(ctx.props.apiVersion),
             VK_VERSION_MINOR(ctx.props.apiVersion),
             VK_VERSION_PATCH(ctx.props.apiVersion),
             ctx.props.driverVersion);
    res.version = ver_buf;
    res.hardware_gpu = (ctx.props.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU) &&
                       is_hardware_renderer_name(res.renderer, res.vendor);

    // Pick sampleable depth format (prefer pure depth D32F / D16 for clean single-aspect barriers).
    const VkFormat depth_candidates[] = {
        VK_FORMAT_D32_SFLOAT,
        VK_FORMAT_D16_UNORM,
        VK_FORMAT_D24_UNORM_S8_UINT,
    };
    bool found_depth = false;
    for (VkFormat df : depth_candidates) {
        VkFormatProperties fp{};
        ctx.vk.GetPhysicalDeviceFormatProperties(ctx.phys, df, &fp);
        const VkFormatFeatureFlags need =
            VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
        if ((fp.optimalTilingFeatures & need) == need) {
            ctx.depth_fmt = df;
            ctx.depth_barrier_aspect = (df == VK_FORMAT_D24_UNORM_S8_UINT)
                                           ? (VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT)
                                           : VK_IMAGE_ASPECT_DEPTH_BIT;
            found_depth = true;
            break;
        }
    }
    if (!found_depth) return fail("No sampleable Vulkan depth format found");

    // 4. Device
    const float q_prio = 1.0f;
    VkDeviceQueueCreateInfo dqci{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    dqci.queueFamilyIndex = ctx.queue_family;
    dqci.queueCount = 1;
    dqci.pQueuePriorities = &q_prio;
    const char* dev_exts[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    VkDeviceCreateInfo dci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &dqci;
    dci.enabledExtensionCount = 1;
    dci.ppEnabledExtensionNames = dev_exts;
    if (ctx.vk.CreateDevice(ctx.phys, &dci, nullptr, &ctx.dev) != VK_SUCCESS) {
        return fail("vkCreateDevice failed");
    }
    if (!ctx.vk.load_device(ctx.dev, &res.error)) return fail(res.error);
    ctx.vk.GetDeviceQueue(ctx.dev, ctx.queue_family, 0, &ctx.queue);

    // 5. Swapchain
    VkSurfaceCapabilitiesKHR caps{};
    if (ctx.vk.GetPhysicalDeviceSurfaceCapabilitiesKHR(ctx.phys, ctx.surface, &caps) != VK_SUCCESS) {
        return fail("vkGetPhysicalDeviceSurfaceCapabilitiesKHR failed");
    }
    uint32_t fmt_count = 0;
    ctx.vk.GetPhysicalDeviceSurfaceFormatsKHR(ctx.phys, ctx.surface, &fmt_count, nullptr);
    std::vector<VkSurfaceFormatKHR> sfmts(fmt_count);
    if (fmt_count > 0) ctx.vk.GetPhysicalDeviceSurfaceFormatsKHR(ctx.phys, ctx.surface, &fmt_count, sfmts.data());

    VkSurfaceFormatKHR chosen_sfmt{VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR};
    if (!sfmts.empty()) {
        chosen_sfmt = sfmts[0];
        for (const auto& sf : sfmts) {
            if (sf.format == VK_FORMAT_R8G8B8A8_UNORM) { chosen_sfmt = sf; break; }
        }
    }
    ctx.swap_fmt = chosen_sfmt.format;
    if (caps.currentExtent.width != UINT32_MAX && caps.currentExtent.width > 0) {
        ctx.swap_extent = caps.currentExtent;
    } else {
        ctx.swap_extent.width = (uint32_t)std::max(1, ANativeWindow_getWidth(window));
        ctx.swap_extent.height = (uint32_t)std::max(1, ANativeWindow_getHeight(window));
    }

    int render_w = (int)ctx.swap_extent.width;
    int render_h = (int)ctx.swap_extent.height;
    if (res.offscreen) {
        if (config.offscreen_width > 0 && config.offscreen_height > 0) {
            render_w = config.offscreen_width;
            render_h = config.offscreen_height;
        } else {
            scene_default_offscreen_size(config.scene, &render_w, &render_h);
        }
    }
    res.width = render_w;
    res.height = render_h;

    uint32_t min_imgs = std::max<uint32_t>(3, caps.minImageCount);
    if (caps.maxImageCount > 0 && min_imgs > caps.maxImageCount) min_imgs = caps.maxImageCount;

    VkCompositeAlphaFlagBitsKHR comp_alpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    const VkCompositeAlphaFlagBitsKHR alpha_order[] = {
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
        VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
    };
    for (auto a : alpha_order) {
        if (caps.supportedCompositeAlpha & a) { comp_alpha = a; break; }
    }

    VkSurfaceTransformFlagBitsKHR pre_xform =
        (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR
            : caps.currentTransform;

    ctx.swap_can_transfer_src = (caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_SRC_BIT) != 0;
    ctx.swap_can_transfer_dst = (caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT) != 0;
    VkImageUsageFlags swap_usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    if (ctx.swap_can_transfer_src) swap_usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    if (ctx.swap_can_transfer_dst) swap_usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;

    VkSwapchainCreateInfoKHR sci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    sci.surface = ctx.surface;
    sci.minImageCount = min_imgs;
    sci.imageFormat = chosen_sfmt.format;
    sci.imageColorSpace = chosen_sfmt.colorSpace;
    sci.imageExtent = ctx.swap_extent;
    sci.imageArrayLayers = 1;
    sci.imageUsage = swap_usage;
    sci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    sci.preTransform = pre_xform;
    sci.compositeAlpha = comp_alpha;
    sci.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    sci.clipped = VK_TRUE;
    if (ctx.vk.CreateSwapchainKHR(ctx.dev, &sci, nullptr, &ctx.swapchain) != VK_SUCCESS) {
        return fail("vkCreateSwapchainKHR failed");
    }

    uint32_t sc_count = 0;
    ctx.vk.GetSwapchainImagesKHR(ctx.dev, ctx.swapchain, &sc_count, nullptr);
    ctx.swap_images.resize(sc_count);
    ctx.vk.GetSwapchainImagesKHR(ctx.dev, ctx.swapchain, &sc_count, ctx.swap_images.data());
    ctx.swap_views.resize(sc_count, VK_NULL_HANDLE);
    ctx.swap_in_flight.assign(sc_count, VK_NULL_HANDLE);
    for (uint32_t i = 0; i < sc_count; ++i) {
        VkImageViewCreateInfo ivci{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        ivci.image = ctx.swap_images[i];
        ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
        ivci.format = ctx.swap_fmt;
        ivci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        if (ctx.vk.CreateImageView(ctx.dev, &ivci, nullptr, &ctx.swap_views[i]) != VK_SUCCESS) {
            return fail("vkCreateImageView(swapchain) failed");
        }
    }

    // 6. Command Pool + Buffers
    VkCommandPoolCreateInfo cpci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    cpci.queueFamilyIndex = ctx.queue_family;
    if (ctx.vk.CreateCommandPool(ctx.dev, &cpci, nullptr, &ctx.cmd_pool) != VK_SUCCESS) {
        return fail("vkCreateCommandPool failed");
    }
    VkCommandBuffer alloc_cmds[kMaxInFlight + 1]{};
    VkCommandBufferAllocateInfo cbai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cbai.commandPool = ctx.cmd_pool;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = kMaxInFlight + 1;
    if (ctx.vk.AllocateCommandBuffers(ctx.dev, &cbai, alloc_cmds) != VK_SUCCESS) {
        return fail("vkAllocateCommandBuffers failed");
    }
    for (int i = 0; i < kMaxInFlight; ++i) ctx.cmds[i] = alloc_cmds[i];
    ctx.upload_cmd = alloc_cmds[kMaxInFlight];

    // 7. RenderPasses
    auto create_color_rp = [&](VkFormat col_fmt, VkImageLayout final_l, VkRenderPass* out) -> bool {
        VkAttachmentDescription atts[2]{};
        atts[0].format = col_fmt;
        atts[0].samples = VK_SAMPLE_COUNT_1_BIT;
        atts[0].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        atts[0].storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        atts[0].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        atts[0].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        atts[0].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        atts[0].finalLayout = final_l;

        atts[1].format = ctx.depth_fmt;
        atts[1].samples = VK_SAMPLE_COUNT_1_BIT;
        atts[1].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        atts[1].storeOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        atts[1].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        atts[1].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        atts[1].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        atts[1].finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;

        VkAttachmentReference col_ref{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
        VkAttachmentReference dep_ref{1, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};
        VkSubpassDescription sub{};
        sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        sub.colorAttachmentCount = 1;
        sub.pColorAttachments = &col_ref;
        sub.pDepthStencilAttachment = &dep_ref;

        VkSubpassDependency dep{};
        dep.srcSubpass = VK_SUBPASS_EXTERNAL;
        dep.dstSubpass = 0;
        dep.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
        dep.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
        dep.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

        VkRenderPassCreateInfo rpci{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
        rpci.attachmentCount = 2;
        rpci.pAttachments = atts;
        rpci.subpassCount = 1;
        rpci.pSubpasses = &sub;
        rpci.dependencyCount = 1;
        rpci.pDependencies = &dep;
        return ctx.vk.CreateRenderPass(ctx.dev, &rpci, nullptr, out) == VK_SUCCESS;
    };

    const VkFormat main_color_fmt = res.offscreen ? VK_FORMAT_R8G8B8A8_UNORM : ctx.swap_fmt;
    const VkImageLayout main_final_layout =
        res.offscreen ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    if (!create_color_rp(main_color_fmt, main_final_layout, &ctx.main_pass)) {
        return fail("vkCreateRenderPass(main) failed");
    }
    if (!res.offscreen) {
        if (!create_color_rp(ctx.swap_fmt, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, &ctx.readback_pass)) {
            return fail("vkCreateRenderPass(readback) failed");
        }
    }

    // Shadow depth-only render pass
    {
        VkAttachmentDescription att{};
        att.format = ctx.depth_fmt;
        att.samples = VK_SAMPLE_COUNT_1_BIT;
        att.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        att.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        att.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        att.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        att.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        att.finalLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

        VkAttachmentReference dep_ref{0, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};
        VkSubpassDescription sub{};
        sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        sub.pDepthStencilAttachment = &dep_ref;

        VkSubpassDependency deps[2]{};
        deps[0].srcSubpass = VK_SUBPASS_EXTERNAL;
        deps[0].dstSubpass = 0;
        deps[0].srcStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
        deps[0].dstStageMask = VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
        deps[0].srcAccessMask = VK_ACCESS_SHADER_READ_BIT;
        deps[0].dstAccessMask = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

        deps[1].srcSubpass = 0;
        deps[1].dstSubpass = VK_SUBPASS_EXTERNAL;
        deps[1].srcStageMask = VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
        deps[1].dstStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
        deps[1].srcAccessMask = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
        deps[1].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;

        VkRenderPassCreateInfo rpci{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
        rpci.attachmentCount = 1;
        rpci.pAttachments = &att;
        rpci.subpassCount = 1;
        rpci.pSubpasses = &sub;
        rpci.dependencyCount = 2;
        rpci.pDependencies = deps;
        if (ctx.vk.CreateRenderPass(ctx.dev, &rpci, nullptr, &ctx.shadow_pass) != VK_SUCCESS) {
            return fail("vkCreateRenderPass(shadow) failed");
        }
    }

    // 8. Descriptor Set Layout & Pipeline Layout
    {
        VkDescriptorSetLayoutBinding bindings[3]{};
        bindings[0] = {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, nullptr};
        bindings[1] = {1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_FRAGMENT_BIT, nullptr};
        bindings[2] = {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_FRAGMENT_BIT, nullptr};
        VkDescriptorSetLayoutCreateInfo dslci{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        dslci.bindingCount = 3;
        dslci.pBindings = bindings;
        if (ctx.vk.CreateDescriptorSetLayout(ctx.dev, &dslci, nullptr, &ctx.desc_layout) != VK_SUCCESS) {
            return fail("vkCreateDescriptorSetLayout failed");
        }

        VkPushConstantRange pcr{};
        pcr.stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
        pcr.offset = 0;
        pcr.size = sizeof(DrawPush);

        VkPipelineLayoutCreateInfo plci{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        plci.setLayoutCount = 1;
        plci.pSetLayouts = &ctx.desc_layout;
        plci.pushConstantRangeCount = 1;
        plci.pPushConstantRanges = &pcr;
        if (ctx.vk.CreatePipelineLayout(ctx.dev, &plci, nullptr, &ctx.pipe_layout) != VK_SUCCESS) {
            return fail("vkCreatePipelineLayout failed");
        }
    }

    // 9. Graphics Pipelines (PBR + Shadow)
    auto make_shader = [&](const uint32_t* code, size_t bytes) -> VkShaderModule {
        VkShaderModuleCreateInfo smci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        smci.codeSize = bytes;
        smci.pCode = code;
        VkShaderModule sm = VK_NULL_HANDLE;
        ctx.vk.CreateShaderModule(ctx.dev, &smci, nullptr, &sm);
        return sm;
    };

    {
        VkShaderModule pbr_vs = make_shader(spv::kPbrVertSpv, spv::kPbrVertSpvSize);
        VkShaderModule pbr_fs = make_shader(spv::kPbrFragSpv, spv::kPbrFragSpvSize);
        VkShaderModule sh_vs = make_shader(spv::kShadowVertSpv, spv::kShadowVertSpvSize);
        VkShaderModule sh_fs = make_shader(spv::kShadowFragSpv, spv::kShadowFragSpvSize);
        if (!pbr_vs || !pbr_fs || !sh_vs || !sh_fs) {
            if (pbr_vs) ctx.vk.DestroyShaderModule(ctx.dev, pbr_vs, nullptr);
            if (pbr_fs) ctx.vk.DestroyShaderModule(ctx.dev, pbr_fs, nullptr);
            if (sh_vs) ctx.vk.DestroyShaderModule(ctx.dev, sh_vs, nullptr);
            if (sh_fs) ctx.vk.DestroyShaderModule(ctx.dev, sh_fs, nullptr);
            return fail("vkCreateShaderModule failed");
        }

        VkVertexInputBindingDescription vbind{0, sizeof(Vertex), VK_VERTEX_INPUT_RATE_VERTEX};
        VkVertexInputAttributeDescription vattrs[3] = {
            {0, 0, VK_FORMAT_R32G32B32_SFLOAT, (uint32_t)offsetof(Vertex, px)},
            {1, 0, VK_FORMAT_R32G32B32_SFLOAT, (uint32_t)offsetof(Vertex, nx)},
            {2, 0, VK_FORMAT_R32G32_SFLOAT,    (uint32_t)offsetof(Vertex, u)},
        };
        VkPipelineVertexInputStateCreateInfo vi{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
        vi.vertexBindingDescriptionCount = 1;
        vi.pVertexBindingDescriptions = &vbind;
        vi.vertexAttributeDescriptionCount = 3;
        vi.pVertexAttributeDescriptions = vattrs;

        VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
        ia.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

        VkPipelineViewportStateCreateInfo vp{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
        vp.viewportCount = 1;
        vp.scissorCount = 1;

        VkDynamicState dyn_states[2] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
        VkPipelineDynamicStateCreateInfo dyn{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
        dyn.dynamicStateCount = 2;
        dyn.pDynamicStates = dyn_states;

        VkPipelineRasterizationStateCreateInfo rs{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
        rs.polygonMode = VK_POLYGON_MODE_FILL;
        rs.cullMode = VK_CULL_MODE_BACK_BIT;
        rs.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
        rs.lineWidth = 1.0f;

        VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
        ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

        VkPipelineDepthStencilStateCreateInfo ds{VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO};
        ds.depthTestEnable = VK_TRUE;
        ds.depthWriteEnable = VK_TRUE;
        ds.depthCompareOp = VK_COMPARE_OP_LESS_OR_EQUAL;

        VkPipelineColorBlendAttachmentState cba{};
        cba.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                             VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
        VkPipelineColorBlendStateCreateInfo cb{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
        cb.attachmentCount = 1;
        cb.pAttachments = &cba;

        VkPipelineShaderStageCreateInfo pbr_stages[2]{};
        pbr_stages[0] = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_VERTEX_BIT, pbr_vs, "main", nullptr};
        pbr_stages[1] = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_FRAGMENT_BIT, pbr_fs, "main", nullptr};

        VkGraphicsPipelineCreateInfo gpci{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
        gpci.stageCount = 2;
        gpci.pStages = pbr_stages;
        gpci.pVertexInputState = &vi;
        gpci.pInputAssemblyState = &ia;
        gpci.pViewportState = &vp;
        gpci.pRasterizationState = &rs;
        gpci.pMultisampleState = &ms;
        gpci.pDepthStencilState = &ds;
        gpci.pColorBlendState = &cb;
        gpci.pDynamicState = &dyn;
        gpci.layout = ctx.pipe_layout;
        gpci.renderPass = ctx.main_pass;
        gpci.subpass = 0;
        const VkResult r1 = ctx.vk.CreateGraphicsPipelines(ctx.dev, VK_NULL_HANDLE, 1, &gpci, nullptr, &ctx.pbr_pipe);

        // Translucent energy-shield pipeline (alpha blend + no depth write + double-sided)
        cba.blendEnable = VK_TRUE;
        cba.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
        cba.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        cba.colorBlendOp = VK_BLEND_OP_ADD;
        cba.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
        cba.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        cba.alphaBlendOp = VK_BLEND_OP_ADD;
        ds.depthWriteEnable = VK_FALSE;
        rs.cullMode = VK_CULL_MODE_NONE;
        const VkResult r_blend = ctx.vk.CreateGraphicsPipelines(ctx.dev, VK_NULL_HANDLE, 1, &gpci, nullptr, &ctx.pbr_blend_pipe);

        // Shadow pipeline (front-face cull + depth-only)
        VkPipelineShaderStageCreateInfo sh_stages[2]{};
        sh_stages[0] = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_VERTEX_BIT, sh_vs, "main", nullptr};
        sh_stages[1] = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_FRAGMENT_BIT, sh_fs, "main", nullptr};
        ds.depthWriteEnable = VK_TRUE;
        rs.cullMode = VK_CULL_MODE_FRONT_BIT;
        cb.attachmentCount = 0;
        cb.pAttachments = nullptr;
        gpci.pStages = sh_stages;
        gpci.renderPass = ctx.shadow_pass;
        const VkResult r2 = ctx.vk.CreateGraphicsPipelines(ctx.dev, VK_NULL_HANDLE, 1, &gpci, nullptr, &ctx.shadow_pipe);

        ctx.vk.DestroyShaderModule(ctx.dev, pbr_vs, nullptr);
        ctx.vk.DestroyShaderModule(ctx.dev, pbr_fs, nullptr);
        ctx.vk.DestroyShaderModule(ctx.dev, sh_vs, nullptr);
        ctx.vk.DestroyShaderModule(ctx.dev, sh_fs, nullptr);
        if (r1 != VK_SUCCESS || r_blend != VK_SUCCESS || r2 != VK_SUCCESS) return fail("vkCreateGraphicsPipelines failed");
    }

    // 10. Upload procedural meshes + 8 textures
    const SceneAssets assets = build_scene_assets();
    {
        const VkDeviceSize vb_size = assets.vertices.size() * sizeof(Vertex);
        const VkDeviceSize ib_size = assets.indices.size() * sizeof(uint32_t);
        if (!ctx.create_buffer(vb_size, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                               VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, &ctx.vbo) ||
            !ctx.create_buffer(ib_size, VK_BUFFER_USAGE_INDEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                               VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, &ctx.ibo)) {
            return fail("Failed to create GPU vertex/index buffers");
        }

        // Single staging buffer large enough for VBO + IBO + all 8 textures
        VkDeviceSize total_stage = vb_size + ib_size;
        VkDeviceSize tex_offsets[8]{};
        for (int i = 0; i < 8; ++i) {
            total_stage = (total_stage + 255u) & ~255u;
            tex_offsets[i] = total_stage;
            total_stage += assets.textures[i].rgba.size();
        }
        VkBuf stage{};
        if (!ctx.create_buffer(total_stage, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                               VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                               &stage, /*persist_map=*/true)) {
            return fail("Failed to create upload staging buffer");
        }
        uint8_t* sp = static_cast<uint8_t*>(stage.mapped);
        memcpy(sp, assets.vertices.data(), vb_size);
        memcpy(sp + vb_size, assets.indices.data(), ib_size);
        for (int i = 0; i < 8; ++i) {
            memcpy(sp + tex_offsets[i], assets.textures[i].rgba.data(), assets.textures[i].rgba.size());
            if (!ctx.create_image((uint32_t)assets.textures[i].width, (uint32_t)assets.textures[i].height,
                                  VK_FORMAT_R8G8B8A8_UNORM,
                                  VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                                  VK_IMAGE_ASPECT_COLOR_BIT, &ctx.textures[i])) {
                ctx.destroy_buffer(&stage);
                return fail("Failed to create procedural Vulkan texture");
            }
        }

        // Create shadow images so we can initialize their layouts in the same upload command buffer
        for (int i = 0; i < kMaxInFlight; ++i) {
            if (!ctx.create_image(kShadowSize, kShadowSize, ctx.depth_fmt,
                                  VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                                  VK_IMAGE_ASPECT_DEPTH_BIT, &ctx.shadow_imgs[i])) {
                ctx.destroy_buffer(&stage);
                return fail("Failed to create shadow depth image");
            }
            VkFramebufferCreateInfo fbci{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
            fbci.renderPass = ctx.shadow_pass;
            fbci.attachmentCount = 1;
            fbci.pAttachments = &ctx.shadow_imgs[i].view;
            fbci.width = kShadowSize;
            fbci.height = kShadowSize;
            fbci.layers = 1;
            if (ctx.vk.CreateFramebuffer(ctx.dev, &fbci, nullptr, &ctx.shadow_fbs[i]) != VK_SUCCESS) {
                ctx.destroy_buffer(&stage);
                return fail("Failed to create shadow framebuffer");
            }
        }

        VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        ctx.vk.BeginCommandBuffer(ctx.upload_cmd, &bi);

        VkBufferCopy vc{0, 0, vb_size};
        ctx.vk.CmdCopyBuffer(ctx.upload_cmd, stage.buf, ctx.vbo.buf, 1, &vc);
        VkBufferCopy ic{vb_size, 0, ib_size};
        ctx.vk.CmdCopyBuffer(ctx.upload_cmd, stage.buf, ctx.ibo.buf, 1, &ic);

        for (int i = 0; i < 8; ++i) {
            ctx.barrier(ctx.upload_cmd, ctx.textures[i].img, VK_IMAGE_ASPECT_COLOR_BIT,
                        VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        0, VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkBufferImageCopy region{};
            region.bufferOffset = tex_offsets[i];
            region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            region.imageExtent = {(uint32_t)assets.textures[i].width, (uint32_t)assets.textures[i].height, 1};
            ctx.vk.CmdCopyBufferToImage(ctx.upload_cmd, stage.buf, ctx.textures[i].img,
                                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
            ctx.barrier(ctx.upload_cmd, ctx.textures[i].img, VK_IMAGE_ASPECT_COLOR_BIT,
                        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
        }
        for (int i = 0; i < kMaxInFlight; ++i) {
            ctx.barrier(ctx.upload_cmd, ctx.shadow_imgs[i].img, ctx.depth_barrier_aspect,
                        VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        0, VK_ACCESS_SHADER_READ_BIT,
                        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
        }

        const bool ok_up = ctx.submit_oneshot(ctx.upload_cmd);
        ctx.destroy_buffer(&stage);
        if (!ok_up) return fail("Initial GPU asset upload failed");
    }

    // 11. Samplers
    {
        VkSamplerCreateInfo sci_a{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
        sci_a.magFilter = VK_FILTER_LINEAR;
        sci_a.minFilter = VK_FILTER_LINEAR;
        sci_a.mipmapMode = VK_SAMPLER_MIPMAP_MODE_LINEAR;
        sci_a.addressModeU = VK_SAMPLER_ADDRESS_MODE_REPEAT;
        sci_a.addressModeV = VK_SAMPLER_ADDRESS_MODE_REPEAT;
        sci_a.addressModeW = VK_SAMPLER_ADDRESS_MODE_REPEAT;
        if (ctx.vk.CreateSampler(ctx.dev, &sci_a, nullptr, &ctx.albedo_sampler) != VK_SUCCESS) {
            return fail("vkCreateSampler(albedo) failed");
        }
        VkSamplerCreateInfo sci_s{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
        sci_s.magFilter = VK_FILTER_NEAREST;
        sci_s.minFilter = VK_FILTER_NEAREST;
        sci_s.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci_s.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci_s.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        if (ctx.vk.CreateSampler(ctx.dev, &sci_s, nullptr, &ctx.shadow_sampler) != VK_SUCCESS) {
            return fail("vkCreateSampler(shadow) failed");
        }
    }

    // 12. Framebuffers (offscreen ring OR swapchain) + per-frame UBOs, fences, semaphores, descriptors
    if (res.offscreen) {
        for (int i = 0; i < kMaxInFlight; ++i) {
            if (!ctx.create_image((uint32_t)render_w, (uint32_t)render_h, VK_FORMAT_R8G8B8A8_UNORM,
                                  VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                                  VK_IMAGE_ASPECT_COLOR_BIT, &ctx.off_color[i]) ||
                !ctx.create_image((uint32_t)render_w, (uint32_t)render_h, ctx.depth_fmt,
                                  VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                                  VK_IMAGE_ASPECT_DEPTH_BIT, &ctx.off_depth[i])) {
                return fail("Failed to create offscreen color/depth images");
            }
            VkImageView atts[2] = {ctx.off_color[i].view, ctx.off_depth[i].view};
            VkFramebufferCreateInfo fbci{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
            fbci.renderPass = ctx.main_pass;
            fbci.attachmentCount = 2;
            fbci.pAttachments = atts;
            fbci.width = (uint32_t)render_w;
            fbci.height = (uint32_t)render_h;
            fbci.layers = 1;
            if (ctx.vk.CreateFramebuffer(ctx.dev, &fbci, nullptr, &ctx.off_fbs[i]) != VK_SUCCESS) {
                return fail("vkCreateFramebuffer(offscreen) failed");
            }
        }
    } else {
        if (!ctx.create_image(ctx.swap_extent.width, ctx.swap_extent.height, ctx.depth_fmt,
                              VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                              VK_IMAGE_ASPECT_DEPTH_BIT, &ctx.onscreen_depth)) {
            return fail("Failed to create onscreen depth image");
        }
        ctx.swap_fbs.resize(ctx.swap_views.size(), VK_NULL_HANDLE);
        for (size_t i = 0; i < ctx.swap_views.size(); ++i) {
            VkImageView atts[2] = {ctx.swap_views[i], ctx.onscreen_depth.view};
            VkFramebufferCreateInfo fbci{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
            fbci.renderPass = ctx.main_pass;
            fbci.attachmentCount = 2;
            fbci.pAttachments = atts;
            fbci.width = ctx.swap_extent.width;
            fbci.height = ctx.swap_extent.height;
            fbci.layers = 1;
            if (ctx.vk.CreateFramebuffer(ctx.dev, &fbci, nullptr, &ctx.swap_fbs[i]) != VK_SUCCESS) {
                return fail("vkCreateFramebuffer(swapchain) failed");
            }
        }
    }

    VkDescriptorPoolSize pool_sizes[2] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, (uint32_t)(kMaxInFlight * 8)},
        {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, (uint32_t)(kMaxInFlight * 16)},
    };
    VkDescriptorPoolCreateInfo dpci{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dpci.maxSets = (uint32_t)(kMaxInFlight * 8);
    dpci.poolSizeCount = 2;
    dpci.pPoolSizes = pool_sizes;
    if (ctx.vk.CreateDescriptorPool(ctx.dev, &dpci, nullptr, &ctx.desc_pool) != VK_SUCCESS) {
        return fail("vkCreateDescriptorPool failed");
    }

    for (int f = 0; f < kMaxInFlight; ++f) {
        if (!ctx.create_buffer(sizeof(SceneUbo), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                               VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                               &ctx.ubo[f], /*persist_map=*/true)) {
            return fail("Failed to create frame UBO");
        }
        VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        fci.flags = VK_FENCE_CREATE_SIGNALED_BIT;
        VkSemaphoreCreateInfo smci{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        if (ctx.vk.CreateFence(ctx.dev, &fci, nullptr, &ctx.fences[f]) != VK_SUCCESS ||
            ctx.vk.CreateSemaphore(ctx.dev, &smci, nullptr, &ctx.avail_sems[f]) != VK_SUCCESS ||
            ctx.vk.CreateSemaphore(ctx.dev, &smci, nullptr, &ctx.done_sems[f]) != VK_SUCCESS) {
            return fail("Failed to create sync primitives");
        }

        VkDescriptorSetLayout layouts[8];
        for (int t = 0; t < 8; ++t) layouts[t] = ctx.desc_layout;
        VkDescriptorSetAllocateInfo dsai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
        dsai.descriptorPool = ctx.desc_pool;
        dsai.descriptorSetCount = 8;
        dsai.pSetLayouts = layouts;
        if (ctx.vk.AllocateDescriptorSets(ctx.dev, &dsai, ctx.desc_sets[f]) != VK_SUCCESS) {
            return fail("vkAllocateDescriptorSets failed");
        }

        for (int t = 0; t < 8; ++t) {
            VkDescriptorBufferInfo bi{ctx.ubo[f].buf, 0, sizeof(SceneUbo)};
            VkDescriptorImageInfo ii_albedo{ctx.albedo_sampler, ctx.textures[t].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            VkDescriptorImageInfo ii_shadow{ctx.shadow_sampler, ctx.shadow_imgs[f].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            VkWriteDescriptorSet w[3]{};
            w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, ctx.desc_sets[f][t], 0, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &bi, nullptr};
            w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, ctx.desc_sets[f][t], 1, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &ii_albedo, nullptr, nullptr};
            w[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, ctx.desc_sets[f][t], 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &ii_shadow, nullptr, nullptr};
            ctx.vk.UpdateDescriptorSets(ctx.dev, 3, w, 0, nullptr);
        }
    }

    SceneUbo frame_ubo{};
    std::vector<DrawItem> draws;
    int tris_per_frame = 0;

    auto record_scene = [&](VkCommandBuffer cmd, int slot, VkRenderPass color_rp, VkFramebuffer color_fb,
                            uint32_t fb_w, uint32_t fb_h) {
        const VkDeviceSize zero_off = 0;
        ctx.vk.CmdBindVertexBuffers(cmd, 0, 1, &ctx.vbo.buf, &zero_off);
        ctx.vk.CmdBindIndexBuffer(cmd, ctx.ibo.buf, 0, VK_INDEX_TYPE_UINT32);

        if (config.scene == SceneId::SHADOW_PASS) {
            VkClearValue clear_d{};
            clear_d.depthStencil = {1.0f, 0};
            VkRenderPassBeginInfo rpbi{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
            rpbi.renderPass = ctx.shadow_pass;
            rpbi.framebuffer = ctx.shadow_fbs[slot];
            rpbi.renderArea = {{0, 0}, {kShadowSize, kShadowSize}};
            rpbi.clearValueCount = 1;
            rpbi.pClearValues = &clear_d;
            ctx.vk.CmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
            ctx.vk.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ctx.shadow_pipe);
            VkViewport svp{0, 0, (float)kShadowSize, (float)kShadowSize, 0.0f, 1.0f};
            VkRect2D ssc{{0, 0}, {kShadowSize, kShadowSize}};
            ctx.vk.CmdSetViewport(cmd, 0, 1, &svp);
            ctx.vk.CmdSetScissor(cmd, 0, 1, &ssc);
            ctx.vk.CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ctx.pipe_layout,
                                         0, 1, &ctx.desc_sets[slot][0], 0, nullptr);
            for (const DrawItem& d : draws) {
                if (d.blend) continue;
                ctx.vk.CmdPushConstants(cmd, ctx.pipe_layout,
                                        VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
                                        0, sizeof(DrawPush), &d.push);
                const MeshSlice& ms = assets.meshes[d.mesh];
                ctx.vk.CmdDrawIndexed(cmd, ms.index_count, 1, ms.first_index, 0, 0);
            }
            ctx.vk.CmdEndRenderPass(cmd);
        }

        VkClearValue clears[2]{};
        clears[0].color = {{0.04f, 0.06f, 0.11f, 1.0f}};
        clears[1].depthStencil = {1.0f, 0};
        VkRenderPassBeginInfo rpbi{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
        rpbi.renderPass = color_rp;
        rpbi.framebuffer = color_fb;
        rpbi.renderArea = {{0, 0}, {fb_w, fb_h}};
        rpbi.clearValueCount = 2;
        rpbi.pClearValues = clears;
        ctx.vk.CmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
        ctx.vk.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ctx.pbr_pipe);
        VkViewport vp{0, 0, (float)fb_w, (float)fb_h, 0.0f, 1.0f};
        VkRect2D sc{{0, 0}, {fb_w, fb_h}};
        ctx.vk.CmdSetViewport(cmd, 0, 1, &vp);
        ctx.vk.CmdSetScissor(cmd, 0, 1, &sc);

        int last_tex = -1;
        bool blend_bound = false;
        for (const DrawItem& d : draws) {
            if (d.blend != blend_bound) {
                blend_bound = d.blend;
                ctx.vk.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS,
                                       blend_bound ? ctx.pbr_blend_pipe : ctx.pbr_pipe);
            }
            if (d.texture_slot != last_tex) {
                ctx.vk.CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ctx.pipe_layout,
                                             0, 1, &ctx.desc_sets[slot][d.texture_slot], 0, nullptr);
                last_tex = d.texture_slot;
            }
            ctx.vk.CmdPushConstants(cmd, ctx.pipe_layout,
                                    VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
                                    0, sizeof(DrawPush), &d.push);
            const MeshSlice& ms = assets.meshes[d.mesh];
            ctx.vk.CmdDrawIndexed(cmd, ms.index_count, 1, ms.first_index, 0, 0);
        }
        ctx.vk.CmdEndRenderPass(cmd);
    };

    auto blit_offscreen_preview = [&](int slot) {
        if (!res.offscreen || !ctx.swap_can_transfer_dst) return;
        ctx.vk.WaitForFences(ctx.dev, 1, &ctx.fences[slot], VK_TRUE, UINT64_MAX);
        uint32_t img_idx = 0;
        VkResult ar = ctx.vk.AcquireNextImageKHR(ctx.dev, ctx.swapchain, 50000000ULL,
                                                 ctx.avail_sems[slot], VK_NULL_HANDLE, &img_idx);
        if (ar != VK_SUCCESS && ar != VK_SUBOPTIMAL_KHR) return;

        ctx.vk.ResetCommandBuffer(ctx.upload_cmd, 0);
        VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        ctx.vk.BeginCommandBuffer(ctx.upload_cmd, &bi);

        VkImage dst = ctx.swap_images[img_idx];
        ctx.barrier(ctx.upload_cmd, dst, VK_IMAGE_ASPECT_COLOR_BIT,
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    0, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);

        // Aspect-fit blit into swapchain image.
        const float src_ar = (float)render_w / (float)render_h;
        const float dst_ar = (float)ctx.swap_extent.width / (float)ctx.swap_extent.height;
        int32_t dx0 = 0, dy0 = 0, dx1 = (int32_t)ctx.swap_extent.width, dy1 = (int32_t)ctx.swap_extent.height;
        if (src_ar > dst_ar) {
            const int32_t h = (int32_t)((float)ctx.swap_extent.width / src_ar);
            dy0 = ((int32_t)ctx.swap_extent.height - h) / 2;
            dy1 = dy0 + h;
        } else {
            const int32_t w = (int32_t)((float)ctx.swap_extent.height * src_ar);
            dx0 = ((int32_t)ctx.swap_extent.width - w) / 2;
            dx1 = dx0 + w;
        }
        VkImageBlit blit{};
        blit.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        blit.srcOffsets[0] = {0, 0, 0};
        blit.srcOffsets[1] = {render_w, render_h, 1};
        blit.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        blit.dstOffsets[0] = {dx0, dy0, 0};
        blit.dstOffsets[1] = {dx1, dy1, 1};
        ctx.vk.CmdBlitImage(ctx.upload_cmd,
                            ctx.off_color[slot].img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            1, &blit, VK_FILTER_LINEAR);

        ctx.barrier(ctx.upload_cmd, dst, VK_IMAGE_ASPECT_COLOR_BIT,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK_ACCESS_TRANSFER_WRITE_BIT, 0,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
        ctx.vk.EndCommandBuffer(ctx.upload_cmd);

        VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
        VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        si.waitSemaphoreCount = 1;
        si.pWaitSemaphores = &ctx.avail_sems[slot];
        si.pWaitDstStageMask = &wait_stage;
        si.commandBufferCount = 1;
        si.pCommandBuffers = &ctx.upload_cmd;
        si.signalSemaphoreCount = 1;
        si.pSignalSemaphores = &ctx.done_sems[slot];
        if (ctx.vk.QueueSubmit(ctx.queue, 1, &si, VK_NULL_HANDLE) == VK_SUCCESS) {
            VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
            pi.waitSemaphoreCount = 1;
            pi.pWaitSemaphores = &ctx.done_sems[slot];
            pi.swapchainCount = 1;
            pi.pSwapchains = &ctx.swapchain;
            pi.pImageIndices = &img_idx;
            ctx.vk.QueuePresentKHR(ctx.queue, &pi);
            ctx.vk.QueueWaitIdle(ctx.queue);
        }
    };

    auto submit_one_frame = [&](int slot, float sim_t) -> bool {
        ctx.vk.WaitForFences(ctx.dev, 1, &ctx.fences[slot], VK_TRUE, UINT64_MAX);
        build_frame(config.scene, sim_t, (float)render_w / (float)render_h,
                    /*vulkan_clip=*/true, &frame_ubo, &draws, &tris_per_frame, assets);
        memcpy(ctx.ubo[slot].mapped, &frame_ubo, sizeof(SceneUbo));

        if (res.offscreen) {
            ctx.vk.ResetFences(ctx.dev, 1, &ctx.fences[slot]);
            ctx.vk.ResetCommandBuffer(ctx.cmds[slot], 0);
            VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
            bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            ctx.vk.BeginCommandBuffer(ctx.cmds[slot], &bi);
            record_scene(ctx.cmds[slot], slot, ctx.main_pass, ctx.off_fbs[slot],
                         (uint32_t)render_w, (uint32_t)render_h);
            ctx.vk.EndCommandBuffer(ctx.cmds[slot]);

            VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
            si.commandBufferCount = 1;
            si.pCommandBuffers = &ctx.cmds[slot];
            return ctx.vk.QueueSubmit(ctx.queue, 1, &si, ctx.fences[slot]) == VK_SUCCESS;
        } else {
            uint32_t img_idx = 0;
            VkResult ar = ctx.vk.AcquireNextImageKHR(ctx.dev, ctx.swapchain, UINT64_MAX,
                                                     ctx.avail_sems[slot], VK_NULL_HANDLE, &img_idx);
            if (ar != VK_SUCCESS && ar != VK_SUBOPTIMAL_KHR) return false;
            if (ctx.swap_in_flight[img_idx] != VK_NULL_HANDLE) {
                ctx.vk.WaitForFences(ctx.dev, 1, &ctx.swap_in_flight[img_idx], VK_TRUE, UINT64_MAX);
            }
            ctx.swap_in_flight[img_idx] = ctx.fences[slot];

            ctx.vk.ResetFences(ctx.dev, 1, &ctx.fences[slot]);
            ctx.vk.ResetCommandBuffer(ctx.cmds[slot], 0);
            VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
            bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            ctx.vk.BeginCommandBuffer(ctx.cmds[slot], &bi);
            record_scene(ctx.cmds[slot], slot, ctx.main_pass, ctx.swap_fbs[img_idx],
                         ctx.swap_extent.width, ctx.swap_extent.height);
            ctx.vk.EndCommandBuffer(ctx.cmds[slot]);

            VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
            si.waitSemaphoreCount = 1;
            si.pWaitSemaphores = &ctx.avail_sems[slot];
            si.pWaitDstStageMask = &wait_stage;
            si.commandBufferCount = 1;
            si.pCommandBuffers = &ctx.cmds[slot];
            si.signalSemaphoreCount = 1;
            si.pSignalSemaphores = &ctx.done_sems[slot];
            if (ctx.vk.QueueSubmit(ctx.queue, 1, &si, ctx.fences[slot]) != VK_SUCCESS) return false;

            VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
            pi.waitSemaphoreCount = 1;
            pi.pWaitSemaphores = &ctx.done_sems[slot];
            pi.swapchainCount = 1;
            pi.pSwapchains = &ctx.swapchain;
            pi.pImageIndices = &img_idx;
            VkResult pr = ctx.vk.QueuePresentKHR(ctx.queue, &pi);
            return pr == VK_SUCCESS || pr == VK_SUBOPTIMAL_KHR;
        }
    };

    // Warmup
    const double warm_start = now_ms();
    int slot = 0;
    int warm_frames = 0;
    while (now_ms() - warm_start < (double)config.warmup_ms) {
        if (cancel && cancel->load()) return fail("cancelled");
        if (!submit_one_frame(slot, (float)((now_ms() - warm_start) * 0.001))) {
            return fail("Vulkan submit/present failed during warmup");
        }
        if (res.offscreen && warm_frames == 0) blit_offscreen_preview(slot);
        slot = (slot + 1) % kMaxInFlight;
        ++warm_frames;
    }
    ctx.vk.DeviceWaitIdle(ctx.dev);

    // Measured loop
    std::vector<double> frame_ms;
    frame_ms.reserve(2048);
    const double bench_start = now_ms();
    double prev_t = bench_start;
    double last_preview = bench_start;
    double last_hud = bench_start;
    double preview_paused_ms = 0.0;
    int last_slot = 0;

    while (true) {
        if (cancel && cancel->load()) return fail("cancelled");
        const double iter_start = now_ms();
        const double elapsed_ms = (iter_start - bench_start) - preview_paused_ms;
        if (elapsed_ms >= (double)config.duration_ms && !frame_ms.empty()) break;

        const float sim_t = (float)((elapsed_ms + (double)config.warmup_ms) * 0.001);
        if (!submit_one_frame(slot, sim_t)) {
            return fail("Vulkan submit/present failed during run");
        }
        last_slot = slot;
        slot = (slot + 1) % kMaxInFlight;

        const double frame_end = now_ms();
        frame_ms.push_back(frame_end - prev_t);
        prev_t = frame_end;

        if (res.offscreen && frame_end - last_preview >= 450.0) {
            const double p0 = now_ms();
            blit_offscreen_preview(last_slot);
            const double p1 = now_ms();
            preview_paused_ms += (p1 - p0);
            prev_t = p1;
            last_preview = p1;
        }
        if (progress_cb && frame_end - last_hud >= 250.0) {
            const double active_ms = std::max(1.0, (frame_end - bench_start) - preview_paused_ms);
            const double live_fps = (double)frame_ms.size() / (active_ms * 0.001);
            const float prog = (float)std::min(1.0, active_ms / std::max(1.0, (double)config.duration_ms));
            progress_cb(progress_user, live_fps, (int)frame_ms.size(), prog);
            last_hud = frame_end;
        }
    }

    ctx.vk.DeviceWaitIdle(ctx.dev);
    const double bench_end = now_ms();

    // Deterministic 64x64 pixel readback verification
    {
        constexpr int kPatch = 64;
        const int rw = std::min(kPatch, render_w);
        const int rh = std::min(kPatch, render_h);
        const int rx = std::max(0, (render_w - rw) / 2);
        const int ry = std::max(0, (render_h - rh) / 2);
        const VkDeviceSize read_bytes = (VkDeviceSize)rw * (VkDeviceSize)rh * 4u;

        VkBuf read_buf{};
        if (ctx.create_buffer(read_bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                              VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                              &read_buf, /*persist_map=*/true)) {
            VkImage src_img = VK_NULL_HANDLE;
            VkImg tmp_col{}, tmp_dep{};
            VkFramebuffer tmp_fb = VK_NULL_HANDLE;

            if (res.offscreen) {
                src_img = ctx.off_color[last_slot].img;
                ctx.vk.ResetCommandBuffer(ctx.upload_cmd, 0);
                VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
                bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
                ctx.vk.BeginCommandBuffer(ctx.upload_cmd, &bi);
                VkBufferImageCopy bic{};
                bic.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
                bic.imageOffset = {rx, ry, 0};
                bic.imageExtent = {(uint32_t)rw, (uint32_t)rh, 1};
                ctx.vk.CmdCopyImageToBuffer(ctx.upload_cmd, src_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                            read_buf.buf, 1, &bic);
                if (ctx.submit_oneshot(ctx.upload_cmd)) {
                    res.pixel_check = analyze_rgba_readback(static_cast<const uint8_t*>(read_buf.mapped), rw, rh);
                }
                blit_offscreen_preview(last_slot);
            } else {
                // Render one deterministic verification frame into a small RGBA8 target with identical PBR pipeline.
                const int vw = 256, vh = 256;
                if (ctx.create_image(vw, vh, ctx.swap_fmt,
                                     VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                                     VK_IMAGE_ASPECT_COLOR_BIT, &tmp_col) &&
                    ctx.create_image(vw, vh, ctx.depth_fmt,
                                     VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                                     VK_IMAGE_ASPECT_DEPTH_BIT, &tmp_dep)) {
                    VkImageView atts[2] = {tmp_col.view, tmp_dep.view};
                    VkFramebufferCreateInfo fbci{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
                    fbci.renderPass = ctx.readback_pass;
                    fbci.attachmentCount = 2;
                    fbci.pAttachments = atts;
                    fbci.width = vw;
                    fbci.height = vh;
                    fbci.layers = 1;
                    if (ctx.vk.CreateFramebuffer(ctx.dev, &fbci, nullptr, &tmp_fb) == VK_SUCCESS) {
                        build_frame(config.scene, 2.5f, 1.0f, /*vulkan_clip=*/true,
                                    &frame_ubo, &draws, &tris_per_frame, assets);
                        memcpy(ctx.ubo[0].mapped, &frame_ubo, sizeof(SceneUbo));
                        ctx.vk.ResetCommandBuffer(ctx.upload_cmd, 0);
                        VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
                        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
                        ctx.vk.BeginCommandBuffer(ctx.upload_cmd, &bi);
                        record_scene(ctx.upload_cmd, 0, ctx.readback_pass, tmp_fb, vw, vh);
                        VkBufferImageCopy bic{};
                        bic.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
                        bic.imageOffset = {(vw - rw) / 2, (vh - rh) / 2, 0};
                        bic.imageExtent = {(uint32_t)rw, (uint32_t)rh, 1};
                        ctx.vk.CmdCopyImageToBuffer(ctx.upload_cmd, tmp_col.img,
                                                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                                    read_buf.buf, 1, &bic);
                        if (ctx.submit_oneshot(ctx.upload_cmd)) {
                            res.pixel_check = analyze_rgba_readback(
                                static_cast<const uint8_t*>(read_buf.mapped), rw, rh);
                        }
                        ctx.vk.DestroyFramebuffer(ctx.dev, tmp_fb, nullptr);
                    }
                }
                ctx.destroy_image(&tmp_col);
                ctx.destroy_image(&tmp_dep);
            }
            ctx.destroy_buffer(&read_buf);
        }
    }

    res.draw_calls_per_frame = (int)draws.size();
    res.triangles_per_frame = tris_per_frame;
    finalize_stats(&res, frame_ms, std::max(0.001, ((bench_end - bench_start) - preview_paused_ms) * 0.001), config.scene);
    res.ok = (res.frames > 0);

    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Done %s: %.2f FPS (p99=%.2fms, score=%d, pixel_ok=%d, hw=%d)",
                        res.scene_id.c_str(), res.fps, res.p99_ms, res.score,
                        res.pixel_check.valid ? 1 : 0, res.hardware_gpu ? 1 : 0);

    ctx.destroy_all();
    return res;
}

} // namespace bench3d
