#pragma once

#include "bench_math.h"
#include "bench_types.h"

#include <cstdint>
#include <vector>

namespace bench3d {

struct Vertex {
    float px, py, pz;
    float nx, ny, nz;
    float u, v;
};
static_assert(sizeof(Vertex) == 32, "Vertex must be tightly packed 32 bytes");

enum MeshKind : int {
    MESH_SPHERE = 0,
    MESH_TORUS = 1,
    MESH_CUBE = 2,
    MESH_TERRAIN = 3,
    MESH_COUNT = 4,
};

struct MeshSlice {
    uint32_t first_index = 0;
    uint32_t index_count = 0;
    uint32_t triangle_count = 0;
};

// Frame-level UBO (std140 layout, 256 bytes) identical in GLES 3.0 and Vulkan 1.1.
struct alignas(16) SceneUbo {
    Mat4 view_proj;        // 0..63
    Mat4 light_view_proj;  // 64..127
    Vec4 camera_pos;       // 128..143 (xyz = pos, w = time_s)
    Vec4 sun_dir;          // 144..159 (xyz = normalized dir to sun, w = shadow_enabled)
    Vec4 point_pos[3];     // 160..207 (xyz = pos, w = intensity)
    Vec4 point_color[3];   // 208..255 (rgb = color, w = fog_density)
};
static_assert(sizeof(SceneUbo) == 256, "SceneUbo std140 size mismatch");

// Per-draw push constant / uniform block (96 bytes <= Vulkan 128B guaranteed minimum).
struct alignas(16) DrawPush {
    Mat4 model;            // 0..63
    Vec4 albedo_metallic;  // 64..79 (rgb = tint, a = metallic)
    Vec4 rough_tex_extra;  // 80..95 (x = roughness, y = atlas_quadrant 0..3, z = emissive, w = pbr_iters)
};
static_assert(sizeof(DrawPush) == 96, "DrawPush size mismatch");

struct DrawItem {
    MeshKind mesh = MESH_CUBE;
    int texture_slot = 0; // 0..7 distinct textures for draw_storm binding stress
    bool blend = false;
    DrawPush push{};
};

struct SceneAssets {
    std::vector<Vertex> vertices;
    std::vector<uint32_t> indices;
    MeshSlice meshes[MESH_COUNT]{};
    // 8 procedural textures (slot 0 is 512x512 4-quadrant PBR atlas; slots 1..7 are 128x128 variants).
    struct TextureData {
        int width = 0;
        int height = 0;
        std::vector<uint8_t> rgba;
    };
    TextureData textures[8];
};

SceneAssets build_scene_assets();

// Deterministically builds one frame's SceneUbo and draw list for any scene,
// time_s, aspect ratio, and clip convention (OpenGL vs Vulkan).
void build_frame(SceneId scene,
                 float time_s,
                 float aspect,
                 bool vulkan_clip,
                 SceneUbo* ubo_out,
                 std::vector<DrawItem>* draws_out,
                 int* triangles_out,
                 const SceneAssets& assets);

} // namespace bench3d
