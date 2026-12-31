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
#include <cassert>
#include "cereal/common/goldfish_vk_dispatch.h"
using gfxstream::host::vk::VulkanDispatch;
#include "selector.inc"

static VkResult coreSubmit(VkQueue, uint32_t, const VkSubmitInfo2*, VkFence) { return VK_SUCCESS; }
static VkResult extSubmit(VkQueue, uint32_t, const VkSubmitInfo2*, VkFence) { return VK_ERROR_UNKNOWN; }
static VkResult corePass(VkDevice, const VkRenderPassCreateInfo2*, const VkAllocationCallbacks*,
                         VkRenderPass*) { return VK_SUCCESS; }
static VkResult extPass(VkDevice, const VkRenderPassCreateInfo2*, const VkAllocationCallbacks*,
                        VkRenderPass*) { return VK_ERROR_UNKNOWN; }

int main() {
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
    (work / "test.cpp").write_text(HARNESS)
    exe = work / "test"
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-I", vulkan, "-I",
                    backend / "third_party/vulkan/include", work / "test.cpp", "-o", exe], check=True)
    subprocess.run([exe], check=True)
    print("Vulkan 1.1–1.4: 128 dispatch selection cases passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check(prepare_source(args.cache.resolve(), work), work)
