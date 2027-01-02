#include "bench_types.h"
#include "cpu_engine.h"
#include "gles_engine.h"
#include "vk_engine.h"

#include <android/native_window_jni.h>
#include <jni.h>

#include <atomic>

namespace {

std::atomic<bool> g_cancel{false};

struct JniProgressBridge {
    JNIEnv* env = nullptr;
    jobject listener = nullptr;
    jmethodID on_progress = nullptr;
};

void forward_progress(void* user, double live_fps, int frame_count, float progress_01) {
    auto* bridge = static_cast<JniProgressBridge*>(user);
    if (!bridge || !bridge->env || !bridge->listener || !bridge->on_progress) return;
    bridge->env->CallVoidMethod(bridge->listener, bridge->on_progress, live_fps, frame_count, progress_01);
    if (bridge->env->ExceptionCheck()) bridge->env->ExceptionClear();
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_io_opendroid_bench3d_BenchNative_nativeCancel(JNIEnv*, jobject) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_opendroid_bench3d_BenchNative_nativeRunScene(JNIEnv* env,
                                                     jobject,
                                                     jobject surface,
                                                     jint api_int,
                                                     jint scene_int,
                                                     jint warmup_ms,
                                                     jint duration_ms,
                                                     jobject listener) {
    g_cancel.store(false);
    ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;

    bench3d::RunConfig cfg{};
    cfg.api = (api_int == 1) ? bench3d::GraphicsApi::VULKAN : bench3d::GraphicsApi::GLES3;
    switch (scene_int) {
        case 0: cfg.scene = bench3d::SceneId::PBR_ONSCREEN; break;
        case 1: cfg.scene = bench3d::SceneId::PBR_OFFSCREEN; break;
        case 2: cfg.scene = bench3d::SceneId::DRAW_STORM; break;
        case 3: cfg.scene = bench3d::SceneId::SHADOW_PASS; break;
        default: cfg.scene = bench3d::SceneId::PBR_OFFSCREEN; break;
    }
    cfg.warmup_ms = warmup_ms > 0 ? warmup_ms : 1500;
    cfg.duration_ms = duration_ms > 0 ? duration_ms : 6000;

    JniProgressBridge bridge{};
    bench3d::ProgressCallback cb = nullptr;
    if (listener) {
        jclass cls = env->GetObjectClass(listener);
        jmethodID mid = cls ? env->GetMethodID(cls, "onProgress", "(DIF)V") : nullptr;
        if (mid) {
            bridge.env = env;
            bridge.listener = listener;
            bridge.on_progress = mid;
            cb = forward_progress;
        }
        if (cls) env->DeleteLocalRef(cls);
    }

    bench3d::BenchResult res = (cfg.api == bench3d::GraphicsApi::VULKAN)
                                   ? bench3d::run_vulkan_benchmark(window, cfg, &g_cancel, cb, &bridge)
                                   : bench3d::run_gles_benchmark(window, cfg, &g_cancel, cb, &bridge);

    if (window) ANativeWindow_release(window);
    const std::string json = bench3d::result_to_json(res);
    return env->NewStringUTF(json.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_opendroid_bench3d_BenchNative_nativeRunCpuTest(JNIEnv* env,
                                                       jobject,
                                                       jint test_id,
                                                       jstring cache_dir_j,
                                                       jint duration_ms) {
    g_cancel.store(false);
    bench3d::CpuTestId id = bench3d::CpuTestId::CPU_SINGLE;
    switch (test_id) {
        case 0: id = bench3d::CpuTestId::CPU_SINGLE; break;
        case 1: id = bench3d::CpuTestId::CPU_MULTI; break;
        case 2: id = bench3d::CpuTestId::MEM_BANDWIDTH; break;
        case 3: id = bench3d::CpuTestId::CONTAINER_TAX; break;
        default: break;
    }
    const char* cache_dir = cache_dir_j ? env->GetStringUTFChars(cache_dir_j, nullptr) : nullptr;
    bench3d::CpuResult res = bench3d::run_cpu_benchmark(id, cache_dir, duration_ms > 0 ? duration_ms : 2500, &g_cancel);
    if (cache_dir_j && cache_dir) env->ReleaseStringUTFChars(cache_dir_j, cache_dir);
    const std::string json = bench3d::cpu_result_to_json(res);
    return env->NewStringUTF(json.c_str());
}
