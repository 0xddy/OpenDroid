#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace bench3d {

enum class GraphicsApi : int {
    GLES3 = 0,
    VULKAN = 1,
};

enum class SceneId : int {
    PBR_ONSCREEN = 0,
    PBR_OFFSCREEN = 1,
    DRAW_STORM = 2,
    SHADOW_PASS = 3,
};

struct RunConfig {
    GraphicsApi api = GraphicsApi::GLES3;
    SceneId scene = SceneId::PBR_OFFSCREEN;
    int warmup_ms = 2000;
    int duration_ms = 8000;
    int offscreen_width = 0;   // 0 = scene default
    int offscreen_height = 0;  // 0 = scene default
};

struct PixelCheck {
    bool valid = false;
    float non_black_ratio = 0.0f;
    float color_stddev = 0.0f;
    uint32_t hash = 0;
};

struct BenchResult {
    bool ok = false;
    std::string error;
    std::string api_name;
    std::string scene_id;
    int width = 0;
    int height = 0;
    bool offscreen = false;

    std::string vendor;
    std::string renderer;
    std::string version;
    bool hardware_gpu = false;

    int frames = 0;
    double elapsed_s = 0.0;
    double fps = 0.0;
    double avg_ms = 0.0;
    double p50_ms = 0.0;
    double p95_ms = 0.0;
    double p99_ms = 0.0;
    double max_ms = 0.0;
    double one_pct_low_fps = 0.0;
    int draw_calls_per_frame = 0;
    int triangles_per_frame = 0;
    int score = 0;

    PixelCheck pixel_check;
};

const char* api_to_string(GraphicsApi api);
const char* scene_to_string(SceneId scene);
int scene_score_weight(SceneId scene);
void scene_default_offscreen_size(SceneId scene, int* w, int* h);
bool scene_is_offscreen(SceneId scene);
bool is_hardware_renderer_name(const std::string& renderer, const std::string& vendor);
PixelCheck analyze_rgba_readback(const uint8_t* rgba, int width, int height);
void finalize_stats(BenchResult* out, const std::vector<double>& frame_ms, double elapsed_s, SceneId scene);
std::string result_to_json(const BenchResult& r);

// Callback to push live FPS / progress updates to the Kotlin HUD.
using ProgressCallback = void (*)(void* user, double live_fps, int frame_count, float progress_01);

} // namespace bench3d
