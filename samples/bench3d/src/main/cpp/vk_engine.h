#pragma once

#include "bench_types.h"

#include <android/native_window.h>
#include <atomic>

namespace bench3d {

BenchResult run_vulkan_benchmark(ANativeWindow* window,
                                 const RunConfig& config,
                                 const std::atomic<bool>* cancel,
                                 ProgressCallback progress_cb,
                                 void* progress_user);

} // namespace bench3d
