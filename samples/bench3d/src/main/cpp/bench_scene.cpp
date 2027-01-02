#include "bench_scene.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <sstream>

namespace bench3d {

namespace {

constexpr float kPi = 3.14159265358979323846f;

void append_sphere(SceneAssets* assets, int stacks, int slices) {
    const uint32_t base_v = (uint32_t)assets->vertices.size();
    const uint32_t first_i = (uint32_t)assets->indices.size();
    for (int y = 0; y <= stacks; ++y) {
        const float v = (float)y / (float)stacks;
        const float phi = v * kPi;
        const float sp = sinf(phi), cp = cosf(phi);
        for (int x = 0; x <= slices; ++x) {
            const float u = (float)x / (float)slices;
            const float theta = u * 2.0f * kPi;
            const float nx = sp * cosf(theta);
            const float ny = cp;
            const float nz = sp * sinf(theta);
            assets->vertices.push_back({nx, ny, nz, nx, ny, nz, u * 2.0f, v * 2.0f});
        }
    }
    const uint32_t stride = (uint32_t)(slices + 1);
    for (int y = 0; y < stacks; ++y) {
        for (int x = 0; x < slices; ++x) {
            const uint32_t a = base_v + (uint32_t)y * stride + (uint32_t)x;
            const uint32_t b = a + stride;
            assets->indices.push_back(a);
            assets->indices.push_back(b);
            assets->indices.push_back(a + 1);
            assets->indices.push_back(a + 1);
            assets->indices.push_back(b);
            assets->indices.push_back(b + 1);
        }
    }
    const uint32_t count = (uint32_t)assets->indices.size() - first_i;
    assets->meshes[MESH_SPHERE] = {first_i, count, count / 3};
}

void append_torus(SceneAssets* assets, int rings, int sides, float R, float r) {
    const uint32_t base_v = (uint32_t)assets->vertices.size();
    const uint32_t first_i = (uint32_t)assets->indices.size();
    for (int i = 0; i <= rings; ++i) {
        const float u = (float)i / (float)rings;
        const float theta = u * 2.0f * kPi;
        const float ct = cosf(theta), st = sinf(theta);
        for (int j = 0; j <= sides; ++j) {
            const float v = (float)j / (float)sides;
            const float phi = v * 2.0f * kPi;
            const float cp = cosf(phi), sp = sinf(phi);
            const float px = (R + r * cp) * ct;
            const float py = r * sp;
            const float pz = (R + r * cp) * st;
            const float nx = cp * ct;
            const float ny = sp;
            const float nz = cp * st;
            assets->vertices.push_back({px, py, pz, nx, ny, nz, u * 4.0f, v * 2.0f});
        }
    }
    const uint32_t stride = (uint32_t)(sides + 1);
    for (int i = 0; i < rings; ++i) {
        for (int j = 0; j < sides; ++j) {
            const uint32_t a = base_v + (uint32_t)i * stride + (uint32_t)j;
            const uint32_t b = a + stride;
            assets->indices.push_back(a);
            assets->indices.push_back(a + 1);
            assets->indices.push_back(b);
            assets->indices.push_back(a + 1);
            assets->indices.push_back(b + 1);
            assets->indices.push_back(b);
        }
    }
    const uint32_t count = (uint32_t)assets->indices.size() - first_i;
    assets->meshes[MESH_TORUS] = {first_i, count, count / 3};
}

void append_cube(SceneAssets* assets) {
    const uint32_t base_v = (uint32_t)assets->vertices.size();
    const uint32_t first_i = (uint32_t)assets->indices.size();
    struct Face { float n[3]; float v[4][3]; };
    static const Face kFaces[6] = {
        {{0, 0, 1},  {{-0.5f,-0.5f, 0.5f}, { 0.5f,-0.5f, 0.5f}, { 0.5f, 0.5f, 0.5f}, {-0.5f, 0.5f, 0.5f}}},
        {{0, 0,-1},  {{ 0.5f,-0.5f,-0.5f}, {-0.5f,-0.5f,-0.5f}, {-0.5f, 0.5f,-0.5f}, { 0.5f, 0.5f,-0.5f}}},
        {{1, 0, 0},  {{ 0.5f,-0.5f, 0.5f}, { 0.5f,-0.5f,-0.5f}, { 0.5f, 0.5f,-0.5f}, { 0.5f, 0.5f, 0.5f}}},
        {{-1,0, 0},  {{-0.5f,-0.5f,-0.5f}, {-0.5f,-0.5f, 0.5f}, {-0.5f, 0.5f, 0.5f}, {-0.5f, 0.5f,-0.5f}}},
        {{0, 1, 0},  {{-0.5f, 0.5f, 0.5f}, { 0.5f, 0.5f, 0.5f}, { 0.5f, 0.5f,-0.5f}, {-0.5f, 0.5f,-0.5f}}},
        {{0,-1, 0},  {{-0.5f,-0.5f,-0.5f}, { 0.5f,-0.5f,-0.5f}, { 0.5f,-0.5f, 0.5f}, {-0.5f,-0.5f, 0.5f}}},
    };
    static const float kUV[4][2] = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};
    for (int f = 0; f < 6; ++f) {
        const uint32_t fv = base_v + (uint32_t)(f * 4);
        for (int k = 0; k < 4; ++k) {
            assets->vertices.push_back({
                kFaces[f].v[k][0], kFaces[f].v[k][1], kFaces[f].v[k][2],
                kFaces[f].n[0], kFaces[f].n[1], kFaces[f].n[2],
                kUV[k][0], kUV[k][1],
            });
        }
        assets->indices.push_back(fv + 0);
        assets->indices.push_back(fv + 1);
        assets->indices.push_back(fv + 2);
        assets->indices.push_back(fv + 0);
        assets->indices.push_back(fv + 2);
        assets->indices.push_back(fv + 3);
    }
    const uint32_t count = (uint32_t)assets->indices.size() - first_i;
    assets->meshes[MESH_CUBE] = {first_i, count, count / 3};
}

float terrain_height(float x, float z) {
    const float r = sqrtf(x * x + z * z);
    const float ring = sinf(r * 0.7f) * 0.35f * expf(-r * 0.06f);
    const float hills = sinf(x * 0.35f) * cosf(z * 0.35f) * 0.65f +
                        sinf((x + z) * 0.18f) * 0.35f;
    // Flatten central arena slightly for hero showcase.
    const float arena = std::min(1.0f, std::max(0.0f, (r - 2.5f) / 4.5f));
    return (ring + hills) * arena - 1.6f;
}

void append_terrain(SceneAssets* assets, int grid, float half_extent) {
    const uint32_t base_v = (uint32_t)assets->vertices.size();
    const uint32_t first_i = (uint32_t)assets->indices.size();
    const float eps = 0.08f;
    for (int z = 0; z <= grid; ++z) {
        const float v = (float)z / (float)grid;
        const float pz = (v * 2.0f - 1.0f) * half_extent;
        for (int x = 0; x <= grid; ++x) {
            const float u = (float)x / (float)grid;
            const float px = (u * 2.0f - 1.0f) * half_extent;
            const float py = terrain_height(px, pz);
            const float hx = terrain_height(px + eps, pz) - terrain_height(px - eps, pz);
            const float hz = terrain_height(px, pz + eps) - terrain_height(px, pz - eps);
            float nx = -hx, ny = 2.0f * eps, nz = -hz;
            const float inv = 1.0f / sqrtf(nx * nx + ny * ny + nz * nz);
            assets->vertices.push_back({px, py, pz, nx * inv, ny * inv, nz * inv, u * 10.0f, v * 10.0f});
        }
    }
    const uint32_t stride = (uint32_t)(grid + 1);
    for (int z = 0; z < grid; ++z) {
        for (int x = 0; x < grid; ++x) {
            const uint32_t a = base_v + (uint32_t)z * stride + (uint32_t)x;
            const uint32_t b = a + stride;
            assets->indices.push_back(a);
            assets->indices.push_back(b);
            assets->indices.push_back(a + 1);
            assets->indices.push_back(a + 1);
            assets->indices.push_back(b);
            assets->indices.push_back(b + 1);
        }
    }
    const uint32_t count = (uint32_t)assets->indices.size() - first_i;
    assets->meshes[MESH_TERRAIN] = {first_i, count, count / 3};
}

uint8_t clamp_u8(float v) {
    if (v <= 0.0f) return 0;
    if (v >= 255.0f) return 255;
    return (uint8_t)(v + 0.5f);
}

void build_procedural_texture(SceneAssets::TextureData* tex, int size, int variant) {
    tex->width = size;
    tex->height = size;
    tex->rgba.resize((size_t)size * (size_t)size * 4u);
    for (int y = 0; y < size; ++y) {
        for (int x = 0; x < size; ++x) {
            const float u = (float)x / (float)size;
            const float v = (float)y / (float)size;
            const int q = (variant == 0) ? ((x >= size / 2 ? 1 : 0) + (y >= size / 2 ? 2 : 0))
                                         : (variant % 4);
            const float lu = (variant == 0) ? fmodf(u * 2.0f, 1.0f) : u;
            const float lv = (variant == 0) ? fmodf(v * 2.0f, 1.0f) : v;
            float r = 0.5f, g = 0.5f, b = 0.5f, a = 0.5f;
            if (q == 0) {
                // Brushed anodized titanium
                const float brush = sinf(lv * 180.0f + sinf(lu * 24.0f) * 0.6f) * 0.08f;
                const float panel = (fmodf(lu * 4.0f, 1.0f) < 0.03f || fmodf(lv * 4.0f, 1.0f) < 0.03f) ? -0.18f : 0.0f;
                r = 0.72f + brush + panel;
                g = 0.76f + brush + panel;
                b = 0.84f + brush + panel;
                a = 0.30f + brush;
            } else if (q == 1) {
                // Carbon hex weave
                const float gx = sinf(lu * 60.0f) * cosf(lv * 60.0f);
                const float weave = 0.5f + 0.5f * sinf((lu + lv) * 90.0f);
                r = 0.22f + 0.14f * weave + 0.06f * gx;
                g = 0.25f + 0.16f * weave + 0.06f * gx;
                b = 0.30f + 0.20f * weave + 0.08f * gx;
                a = 0.45f + 0.20f * weave;
            } else if (q == 2) {
                // Architectural stone / basalt grid
                const float veins = sinf(lu * 18.0f + sinf(lv * 12.0f) * 2.0f) * 0.12f;
                const float checker = (((int)(lu * 8.0f) + (int)(lv * 8.0f)) & 1) ? 0.05f : -0.05f;
                r = 0.42f + veins + checker;
                g = 0.44f + veins + checker;
                b = 0.48f + veins + checker;
                a = 0.72f - veins * 0.5f;
            } else {
                // Sci-fi emissive accent grid
                const float lx = fabsf(fmodf(lu * 6.0f, 1.0f) - 0.5f);
                const float ly = fabsf(fmodf(lv * 6.0f, 1.0f) - 0.5f);
                const float line = (lx < 0.045f || ly < 0.045f) ? 1.0f : 0.0f;
                r = 0.16f + line * (0.12f + 0.08f * (float)(variant % 3));
                g = 0.22f + line * 0.65f;
                b = 0.32f + line * 0.85f;
                a = 0.25f + (1.0f - line) * 0.35f;
            }
            if (variant > 0) {
                const float shift = (float)variant * 0.09f;
                r = fmodf(r + shift, 1.0f);
                g = fmodf(g + shift * 0.6f, 1.0f);
                b = fmodf(b + shift * 1.3f, 1.0f);
            }
            const size_t idx = ((size_t)y * (size_t)size + (size_t)x) * 4u;
            tex->rgba[idx + 0] = clamp_u8(r * 255.0f);
            tex->rgba[idx + 1] = clamp_u8(g * 255.0f);
            tex->rgba[idx + 2] = clamp_u8(b * 255.0f);
            tex->rgba[idx + 3] = clamp_u8(a * 255.0f);
        }
    }
}

void push_draw(std::vector<DrawItem>* draws, int* tris, const SceneAssets& assets,
               MeshKind mesh, int tex_slot, bool blend, const Mat4& model,
               Vec4 albedo_metallic, Vec4 rough_tex_extra) {
    DrawItem item{};
    item.mesh = mesh;
    item.texture_slot = tex_slot;
    item.blend = blend;
    item.push.model = model;
    item.push.albedo_metallic = albedo_metallic;
    item.push.rough_tex_extra = rough_tex_extra;
    draws->push_back(item);
    *tris += (int)assets.meshes[mesh].triangle_count;
}

} // namespace

SceneAssets build_scene_assets() {
    SceneAssets assets;
    assets.vertices.reserve(16000);
    assets.indices.reserve(90000);
    append_sphere(&assets, 36, 48);               // 3,456 tris/sphere
    append_torus(&assets, 72, 36, 1.45f, 0.44f);  // 5,184 tris/torus
    append_cube(&assets);                         // 12 tris/cube
    append_terrain(&assets, 80, 16.0f);           // 12,800 tris terrain
    build_procedural_texture(&assets.textures[0], 512, 0);
    for (int i = 1; i < 8; ++i) {
        build_procedural_texture(&assets.textures[i], 128, i);
    }
    return assets;
}

void build_frame(SceneId scene,
                 float time_s,
                 float aspect,
                 bool vulkan_clip,
                 SceneUbo* ubo_out,
                 std::vector<DrawItem>* draws_out,
                 int* triangles_out,
                 const SceneAssets& assets) {
    draws_out->clear();
    *triangles_out = 0;

    // Parametric smooth orbital camera flythrough (100% deterministic for any time_s).
    const float cam_angle = time_s * 0.42f;
    const float cam_dist = (scene == SceneId::DRAW_STORM) ? 14.5f : 9.8f + sinf(time_s * 0.35f) * 1.4f;
    const float cam_y = (scene == SceneId::DRAW_STORM) ? 5.2f : 3.6f + cosf(time_s * 0.48f) * 1.1f;
    const Vec3 eye{cosf(cam_angle) * cam_dist, cam_y, sinf(cam_angle) * cam_dist};
    const Vec3 target{0.0f, 0.4f, 0.0f};
    const Mat4 view = Mat4::look_at(eye, target, {0.0f, 1.0f, 0.0f});
    const Mat4 proj = Mat4::perspective(54.0f * kPi / 180.0f, aspect > 0.1f ? aspect : 1.0f, 0.2f, 90.0f, vulkan_clip);
    ubo_out->view_proj = Mat4::mul(proj, view);

    // Directional sun + light-space orthographic matrix for real-time shadow pass.
    const float sun_az = 0.65f + time_s * 0.18f;
    const Vec3 sun_pos{cosf(sun_az) * 12.0f, 14.0f, sinf(sun_az) * 12.0f};
    const float sun_len = sqrtf(sun_pos.x * sun_pos.x + sun_pos.y * sun_pos.y + sun_pos.z * sun_pos.z);
    ubo_out->sun_dir = {
        sun_pos.x / sun_len,
        sun_pos.y / sun_len,
        sun_pos.z / sun_len,
        (scene == SceneId::SHADOW_PASS) ? 1.0f : 0.0f,
    };
    const Mat4 lview = Mat4::look_at(sun_pos, {0.0f, 0.0f, 0.0f}, {0.0f, 1.0f, 0.0f});
    const Mat4 lproj = Mat4::ortho(-13.5f, 13.5f, -13.5f, 13.5f, 1.0f, 40.0f, vulkan_clip);
    ubo_out->light_view_proj = Mat4::mul(lproj, lview);

    ubo_out->camera_pos = {eye.x, eye.y, eye.z, time_s};
    ubo_out->point_pos[0] = {cosf(time_s * 1.1f) * 4.5f, 2.6f, sinf(time_s * 1.1f) * 4.5f, 24.0f};
    ubo_out->point_pos[1] = {cosf(time_s * 0.85f + 2.1f) * 5.2f, 3.2f, sinf(time_s * 0.85f + 2.1f) * 5.2f, 22.0f};
    ubo_out->point_pos[2] = {cosf(-time_s * 0.95f + 4.2f) * 4.0f, 1.8f, sinf(-time_s * 0.95f + 4.2f) * 4.0f, 20.0f};
    ubo_out->point_color[0] = {0.25f, 0.68f, 1.00f, (scene == SceneId::SHADOW_PASS) ? 0.022f : 0.015f};
    ubo_out->point_color[1] = {1.00f, 0.42f, 0.18f, 0.0f};
    ubo_out->point_color[2] = {0.42f, 1.00f, 0.56f, 0.0f};

    if (scene == SceneId::DRAW_STORM) {
        // 2,000 individual draw calls across 4 mesh types & 8 texture slots to stress
        // CPU command encoding, uniform updates, and Gfxstream Translator / VkDecoder.
        draws_out->reserve(2005);
        push_draw(draws_out, triangles_out, assets, MESH_TERRAIN, 0, false,
                  Mat4::identity(), {0.55f, 0.60f, 0.68f, 0.15f}, {0.65f, 2.0f, 0.0f, 2.0f});
        const int rings = 20;
        const int per_ring = 100; // 20 * 100 = 2,000 draws
        for (int r = 0; r < rings; ++r) {
            const float radius = 1.8f + (float)r * 0.62f;
            const float y_base = -0.4f + sinf((float)r * 0.55f + time_s * 1.2f) * 1.6f;
            for (int k = 0; k < per_ring; ++k) {
                const int idx = r * per_ring + k;
                const float ang = ((float)k / (float)per_ring) * 2.0f * kPi + time_s * (0.22f + 0.03f * (float)(r % 4));
                const float px = cosf(ang) * radius;
                const float pz = sinf(ang) * radius;
                const float py = y_base + cosf(ang * 3.0f + time_s) * 0.65f;
                const float sc = 0.18f + 0.07f * (float)(idx % 3);
                const Mat4 m = Mat4::mul(
                    Mat4::translate(px, py, pz),
                    Mat4::mul(Mat4::rotate_y(ang + time_s), Mat4::scale(sc, sc * 1.45f, sc)));
                const MeshKind mk = (idx % 25 == 0) ? MESH_SPHERE : ((idx % 40 == 0) ? MESH_TORUS : MESH_CUBE);
                const int tex_slot = idx & 7;
                const Vec4 col{
                    0.35f + 0.60f * (float)((idx * 17) % 11) / 10.0f,
                    0.35f + 0.60f * (float)((idx * 29) % 11) / 10.0f,
                    0.45f + 0.55f * (float)((idx * 43) % 11) / 10.0f,
                    (idx & 1) ? 0.85f : 0.20f,
                };
                push_draw(draws_out, triangles_out, assets, mk, tex_slot, false, m, col,
                          {0.18f + 0.07f * (float)(idx % 8), (float)(idx & 3), (idx % 19 == 0) ? 0.45f : 0.0f, 2.0f});
            }
        }
        return;
    }

    // Heavy 3DMark Extreme-tier citadel showcase used by PBR_ONSCREEN, PBR_OFFSCREEN, and SHADOW_PASS.
    const float pbr_iters = (scene == SceneId::PBR_OFFSCREEN) ? 10.0f
                          : ((scene == SceneId::SHADOW_PASS) ? 5.0f : 6.0f);
    draws_out->reserve(160);

    // 1. High-density sculpted canyon terrain floor (12,800 tris)
    push_draw(draws_out, triangles_out, assets, MESH_TERRAIN, 0, false,
              Mat4::identity(), {0.72f, 0.76f, 0.84f, 0.24f}, {0.52f, 2.0f, 0.0f, pbr_iters});

    // 2. Central rotating twin-nested hero torus monuments (10,368 tris)
    const Mat4 hero_m1 = Mat4::mul(
        Mat4::translate(0.0f, 1.55f + sinf(time_s * 1.4f) * 0.22f, 0.0f),
        Mat4::mul(Mat4::rotate_y(time_s * 0.9f), Mat4::rotate_x(time_s * 0.55f)));
    push_draw(draws_out, triangles_out, assets, MESH_TORUS, 0, false,
              hero_m1, {0.96f, 0.78f, 0.36f, 0.95f}, {0.14f, 0.0f, 0.14f, pbr_iters});
    const Mat4 hero_m2 = Mat4::mul(
        Mat4::translate(0.0f, 1.55f + sinf(time_s * 1.4f) * 0.22f, 0.0f),
        Mat4::mul(Mat4::rotate_z(-time_s * 0.75f), Mat4::scale(0.68f, 0.68f, 0.68f)));
    push_draw(draws_out, triangles_out, assets, MESH_TORUS, 0, false,
              hero_m2, {0.28f, 0.86f, 1.00f, 0.92f}, {0.12f, 3.0f, 0.25f, pbr_iters});

    // 3. Multi-ring high-poly metallic PBR showcase spheres (~124K tris in extreme)
    const int num_spheres = (scene == SceneId::PBR_OFFSCREEN) ? 36 : 28;
    for (int i = 0; i < num_spheres; ++i) {
        const float a = ((float)i / (float)num_spheres) * 2.0f * kPi + time_s * 0.52f;
        const int tier = i % 3;
        const float ring_r = (tier == 0) ? 3.1f : ((tier == 1) ? 5.1f : 7.0f);
        const float py = 0.7f + (float)tier * 0.95f + sinf(a * 2.0f + time_s * (1.0f + 0.2f * (float)tier)) * 0.65f;
        const float sc = (tier == 0) ? 0.56f : ((tier == 1) ? 0.48f : 0.42f);
        const Mat4 m = Mat4::mul(Mat4::translate(cosf(a) * ring_r, py, sinf(a) * ring_r),
                                 Mat4::scale(sc, sc, sc));
        const float metallic = (i & 1) ? 0.95f : 0.30f;
        const float rough = 0.10f + 0.06f * (float)(i % 8);
        const Vec4 col{
            0.35f + 0.65f * (0.5f + 0.5f * sinf((float)i * 1.1f)),
            0.35f + 0.65f * (0.5f + 0.5f * cosf((float)i * 0.8f)),
            0.50f + 0.50f * (0.5f + 0.5f * sinf((float)i * 1.7f + 1.0f)),
            metallic,
        };
        push_draw(draws_out, triangles_out, assets, MESH_SPHERE, 0, false, m, col,
                  {rough, (float)(i & 3), (i % 4 == 0) ? 0.32f : 0.0f, pbr_iters});
    }

    // 4. Outer skyline monolith pillars (cast crisp 2048x2048 PCF shadows across canyon)
    const int num_pillars = (scene == SceneId::PBR_OFFSCREEN) ? 72 : 54;
    for (int i = 0; i < num_pillars; ++i) {
        const float a = ((float)i / (float)num_pillars) * 2.0f * kPi;
        const float radius = 6.0f + (float)(i % 4) * 1.55f;
        const float h = 1.8f + 2.8f * (0.5f + 0.5f * sinf((float)i * 1.3f + time_s * 0.6f));
        const float px = cosf(a) * radius;
        const float pz = sinf(a) * radius;
        const float base_y = terrain_height(px, pz);
        const Mat4 m = Mat4::mul(
            Mat4::translate(px, base_y + h * 0.5f, pz),
            Mat4::mul(Mat4::rotate_y(-a), Mat4::scale(0.62f, h, 0.62f)));
        const bool accent = (i % 4 == 0);
        push_draw(draws_out, triangles_out, assets, MESH_CUBE, 0, false, m,
                  accent ? Vec4{0.35f, 0.84f, 1.0f, 0.80f} : Vec4{0.78f, 0.82f, 0.90f, 0.58f},
                  {accent ? 0.20f : 0.38f, accent ? 3.0f : 1.0f, accent ? 0.42f : 0.0f, pbr_iters});
    }

    // 5. Orbiting high-poly torus arches (~62K tris in extreme, ~41K in shadow/onscreen)
    const int num_toruses = (scene == SceneId::PBR_OFFSCREEN) ? 12 : 8;
    for (int i = 0; i < num_toruses; ++i) {
        const float a = ((float)i / (float)num_toruses) * 2.0f * kPi - time_s * 0.34f;
        const float rad = (i & 1) ? 4.4f : 6.4f;
        const Mat4 m = Mat4::mul(
            Mat4::translate(cosf(a) * rad, 2.3f + sinf(a * 2.0f + time_s) * 0.6f, sinf(a) * rad),
            Mat4::mul(Mat4::rotate_y(a + time_s * 0.8f), Mat4::scale(0.58f, 0.58f, 0.58f)));
        push_draw(draws_out, triangles_out, assets, MESH_TORUS, 0, false, m,
                  (i & 1) ? Vec4{0.92f, 0.44f, 0.96f, 0.90f} : Vec4{0.26f, 0.92f, 0.68f, 0.88f},
                  {0.18f, 0.0f, 0.16f, pbr_iters});
    }

    // 6. Concentric alpha-blended holographic energy shields (drawn last -> true 4x GPU overdraw!)
    const int num_shields = (scene == SceneId::SHADOW_PASS || scene == SceneId::PBR_OFFSCREEN) ? 4 : 3;
    for (int s = 0; s < num_shields; ++s) {
        const float sc = 2.6f + (float)s * 1.45f;
        const Mat4 m = Mat4::mul(
            Mat4::translate(0.0f, 1.55f, 0.0f),
            Mat4::mul(Mat4::rotate_y(time_s * (0.25f - 0.12f * (float)s)), Mat4::scale(sc, sc * 0.92f, sc)));
        const Vec4 shield_col = (s & 1) ? Vec4{0.95f, 0.42f, 0.22f, 0.2f} : Vec4{0.20f, 0.78f, 1.00f, 0.2f};
        // Negative emissive (-0.75..-0.45) activates translucent holographic Fresnel shader!
        push_draw(draws_out, triangles_out, assets, MESH_SPHERE, 0, /*blend=*/true, m, shield_col,
                  {0.20f, 3.0f, -(0.72f - (float)s * 0.08f), pbr_iters});
    }
}

const char* api_to_string(GraphicsApi api) {
    return api == GraphicsApi::VULKAN ? "vulkan" : "gles3";
}

const char* scene_to_string(SceneId scene) {
    switch (scene) {
        case SceneId::PBR_ONSCREEN:  return "pbr_onscreen";
        case SceneId::PBR_OFFSCREEN: return "pbr_offscreen";
        case SceneId::DRAW_STORM:    return "draw_storm";
        case SceneId::SHADOW_PASS:   return "shadow_pass";
    }
    return "unknown";
}

int scene_score_weight(SceneId scene) {
    switch (scene) {
        case SceneId::PBR_ONSCREEN:  return 80;
        case SceneId::PBR_OFFSCREEN: return 220;
        case SceneId::DRAW_STORM:    return 100;
        case SceneId::SHADOW_PASS:   return 160;
    }
    return 100;
}

void scene_default_offscreen_size(SceneId scene, int* w, int* h) {
    switch (scene) {
        case SceneId::PBR_OFFSCREEN: *w = 2560; *h = 1440; return;
        case SceneId::DRAW_STORM:    *w = 1280; *h = 720;  return;
        case SceneId::SHADOW_PASS:   *w = 1920; *h = 1080; return;
        case SceneId::PBR_ONSCREEN:  *w = 0;    *h = 0;    return;
    }
}

bool scene_is_offscreen(SceneId scene) {
    return scene != SceneId::PBR_ONSCREEN;
}

bool is_hardware_renderer_name(const std::string& renderer, const std::string& vendor) {
    std::string combined = renderer + " " + vendor;
    for (char& c : combined) {
        if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
    }
    if (combined.find("swiftshader") != std::string::npos) return false;
    if (combined.find("llvmpipe") != std::string::npos) return false;
    if (combined.find("softpipe") != std::string::npos) return false;
    if (combined.find("lavapipe") != std::string::npos) return false;
    if (combined.find("software") != std::string::npos) return false;
    return !renderer.empty();
}

PixelCheck analyze_rgba_readback(const uint8_t* rgba, int width, int height) {
    PixelCheck pc{};
    if (!rgba || width <= 0 || height <= 0) return pc;
    const int total = width * height;
    int non_black = 0;
    double sum_luma = 0.0;
    double sum_luma_sq = 0.0;
    uint32_t hash = 2166136261u;
    for (int i = 0; i < total; ++i) {
        const uint8_t r = rgba[i * 4 + 0];
        const uint8_t g = rgba[i * 4 + 1];
        const uint8_t b = rgba[i * 4 + 2];
        if ((int)r + (int)g + (int)b > 18) ++non_black;
        const double luma = 0.299 * r + 0.587 * g + 0.114 * b;
        sum_luma += luma;
        sum_luma_sq += luma * luma;
        // Quantized 4-bit hash so tiny 1-LSB driver rounding differences don't thrash.
        const uint8_t q = (uint8_t)(((r >> 5) << 5) | ((g >> 5) << 2) | (b >> 6));
        hash ^= q;
        hash *= 16777619u;
    }
    const double mean = sum_luma / (double)total;
    const double var = std::max(0.0, sum_luma_sq / (double)total - mean * mean);
    pc.non_black_ratio = (float)non_black / (float)total;
    pc.color_stddev = (float)sqrt(var);
    pc.hash = hash;
    pc.valid = (pc.non_black_ratio >= 0.25f) && (pc.color_stddev >= 4.0f);
    return pc;
}

void finalize_stats(BenchResult* out, const std::vector<double>& frame_ms, double elapsed_s, SceneId scene) {
    out->frames = (int)frame_ms.size();
    out->elapsed_s = elapsed_s;
    if (frame_ms.empty() || elapsed_s <= 0.0) return;

    std::vector<double> sorted = frame_ms;
    std::sort(sorted.begin(), sorted.end());
    double sum = 0.0;
    for (double v : sorted) sum += v;

    auto pct = [&](double p) -> double {
        const size_t idx = std::min(sorted.size() - 1, (size_t)ceil(p * (double)sorted.size()) - 1);
        return sorted[idx];
    };

    out->fps = (double)out->frames / elapsed_s;
    out->avg_ms = sum / (double)out->frames;
    out->p50_ms = pct(0.50);
    out->p95_ms = pct(0.95);
    out->p99_ms = pct(0.99);
    out->max_ms = sorted.back();

    // 1% low FPS = 1000 / mean of slowest 1% frames (at least 1 frame).
    const size_t tail_count = std::max<size_t>(1, sorted.size() / 100);
    double tail_sum = 0.0;
    for (size_t i = sorted.size() - tail_count; i < sorted.size(); ++i) {
        tail_sum += sorted[i];
    }
    const double tail_avg = tail_sum / (double)tail_count;
    out->one_pct_low_fps = tail_avg > 0.0 ? (1000.0 / tail_avg) : 0.0;
    out->score = (int)llround(out->fps * (double)scene_score_weight(scene));
}

static std::string escape_json(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (char c : s) {
        if (c == '\\') out += "\\\\";
        else if (c == '"') out += "\\\"";
        else if (c == '\n') out += "\\n";
        else if (c == '\r') out += "\\r";
        else if ((unsigned char)c >= 0x20) out += c;
    }
    return out;
}

std::string result_to_json(const BenchResult& r) {
    char buf[1024];
    std::string s = "{";
    s += "\"ok\":" + std::string(r.ok ? "true" : "false");
    s += ",\"error\":\"" + escape_json(r.error) + "\"";
    s += ",\"api\":\"" + escape_json(r.api_name) + "\"";
    s += ",\"scene\":\"" + escape_json(r.scene_id) + "\"";
    snprintf(buf, sizeof(buf),
             ",\"width\":%d,\"height\":%d,\"offscreen\":%s",
             r.width, r.height, r.offscreen ? "true" : "false");
    s += buf;
    s += ",\"vendor\":\"" + escape_json(r.vendor) + "\"";
    s += ",\"renderer\":\"" + escape_json(r.renderer) + "\"";
    s += ",\"version\":\"" + escape_json(r.version) + "\"";
    s += ",\"hardware_gpu\":" + std::string(r.hardware_gpu ? "true" : "false");
    snprintf(buf, sizeof(buf),
             ",\"frames\":%d,\"elapsed_s\":%.3f,\"fps\":%.2f,\"avg_ms\":%.3f,"
             "\"p50_ms\":%.3f,\"p95_ms\":%.3f,\"p99_ms\":%.3f,\"max_ms\":%.3f,"
             "\"one_pct_low_fps\":%.2f,\"draw_calls\":%d,\"triangles\":%d,\"score\":%d,"
             "\"pixel_ok\":%s,\"non_black_ratio\":%.3f,\"color_stddev\":%.2f,\"pixel_hash\":\"%08x\"}",
             r.frames, r.elapsed_s, r.fps, r.avg_ms,
             r.p50_ms, r.p95_ms, r.p99_ms, r.max_ms,
             r.one_pct_low_fps, r.draw_calls_per_frame, r.triangles_per_frame, r.score,
             r.pixel_check.valid ? "true" : "false",
             r.pixel_check.non_black_ratio, r.pixel_check.color_stddev, r.pixel_check.hash);
    s += buf;
    return s;
}

} // namespace bench3d
