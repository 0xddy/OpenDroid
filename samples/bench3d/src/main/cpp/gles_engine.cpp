#include "gles_engine.h"
#include "bench_scene.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <string>
#include <vector>

namespace bench3d {

namespace {

constexpr const char* kTag = "OdBench3D-GL";
constexpr int kShadowSize = 2048;
constexpr int kMaxInFlight = 3;

const char* kPbrVertGlsl = R"(#version 300 es
precision highp float;

layout(location = 0) in vec3 in_pos;
layout(location = 1) in vec3 in_normal;
layout(location = 2) in vec2 in_uv;

layout(std140) uniform SceneUbo {
    mat4 view_proj;
    mat4 light_view_proj;
    vec4 camera_pos;
    vec4 sun_dir;
    vec4 point_pos[3];
    vec4 point_color[3];
} ubo;

uniform mat4 u_model;

out vec3 v_world_pos;
out vec3 v_world_normal;
out vec2 v_uv;
out vec4 v_light_clip;

void main() {
    vec4 world_pos = u_model * vec4(in_pos, 1.0);
    v_world_pos = world_pos.xyz;
    mat3 normal_mat = transpose(inverse(mat3(u_model)));
    v_world_normal = normalize(normal_mat * in_normal);
    v_uv = in_uv;
    v_light_clip = ubo.light_view_proj * world_pos;
    gl_Position = ubo.view_proj * world_pos;
}
)";

const char* kPbrFragGlsl = R"(#version 300 es
precision highp float;

in vec3 v_world_pos;
in vec3 v_world_normal;
in vec2 v_uv;
in vec4 v_light_clip;

layout(std140) uniform SceneUbo {
    mat4 view_proj;
    mat4 light_view_proj;
    vec4 camera_pos;
    vec4 sun_dir;
    vec4 point_pos[3];
    vec4 point_color[3];
} ubo;

uniform sampler2D u_albedo_tex;
uniform sampler2D u_shadow_tex;
uniform vec4 u_albedo_metallic;
uniform vec4 u_rough_tex_extra;

out vec4 out_color;

const float PI = 3.14159265359;

const vec2 POISSON_16[16] = vec2[16](
    vec2(-0.94201624, -0.39906216), vec2( 0.94558609, -0.76890725),
    vec2(-0.09418410, -0.92938870), vec2( 0.34495938,  0.29387760),
    vec2(-0.91588581,  0.45771432), vec2(-0.81544232, -0.87912464),
    vec2(-0.38277543,  0.27676845), vec2( 0.97484398,  0.75648379),
    vec2( 0.44323325, -0.97511554), vec2( 0.53742981, -0.47373420),
    vec2(-0.26496911, -0.41893023), vec2( 0.79197514,  0.19090188),
    vec2(-0.24188840,  0.99706507), vec2(-0.81409955,  0.91437590),
    vec2( 0.19984126,  0.78641367), vec2( 0.14383161, -0.14100790)
);

float dist_ggx(vec3 N, vec3 H, float roughness) {
    float a = roughness * roughness;
    float a2 = a * a;
    float ndh = max(dot(N, H), 0.0);
    float denom = (ndh * ndh * (a2 - 1.0) + 1.0);
    return a2 / max(PI * denom * denom, 1e-5);
}

float geom_schlick(float ndv, float roughness) {
    float r = roughness + 1.0;
    float k = (r * r) * 0.125;
    return ndv / max(ndv * (1.0 - k) + k, 1e-5);
}

float geom_smith(vec3 N, vec3 V, vec3 L, float roughness) {
    return geom_schlick(max(dot(N, V), 0.0), roughness) *
           geom_schlick(max(dot(N, L), 0.0), roughness);
}

vec3 fresnel_schlick(float cos_theta, vec3 F0) {
    return F0 + (1.0 - F0) * pow(clamp(1.0 - cos_theta, 0.0, 1.0), 5.0);
}

vec3 eval_pbr(vec3 N, vec3 V, vec3 L, vec3 radiance, vec3 albedo, float metallic, float roughness, vec3 F0) {
    vec3 H = normalize(V + L);
    float NDF = dist_ggx(N, H, roughness);
    float G = geom_smith(N, V, L, roughness);
    vec3 F = fresnel_schlick(max(dot(H, V), 0.0), F0);
    vec3 spec = (NDF * G * F) / max(4.0 * max(dot(N, V), 0.0) * max(dot(N, L), 0.0), 0.001);
    vec3 kD = (vec3(1.0) - F) * (1.0 - metallic);
    float ndl = max(dot(N, L), 0.0);
    return (kD * albedo / PI + spec) * radiance * ndl;
}

float sample_shadow_pcf16(vec4 light_clip, vec3 N, vec3 L) {
    vec3 proj = (light_clip.xyz / max(light_clip.w, 1e-5)) * 0.5 + 0.5;
    if (proj.x < 0.0 || proj.x > 1.0 || proj.y < 0.0 || proj.y > 1.0 || proj.z > 1.0) {
        return 1.0;
    }
    float bias = max(0.0035 * (1.0 - dot(N, L)), 0.0010);
    float radius = 2.2 / 2048.0;
    float ang = fract(sin(dot(v_world_pos.xz, vec2(12.9898, 78.233))) * 43758.5453) * 6.283185;
    float ca = cos(ang), sa = sin(ang);
    mat2 rot = mat2(ca, -sa, sa, ca);
    float lit = 0.0;
    for (int i = 0; i < 16; ++i) {
        vec2 off = (rot * POISSON_16[i]) * radius;
        float d = texture(u_shadow_tex, proj.xy + off).r;
        lit += (proj.z - bias <= d) ? 1.0 : 0.14;
    }
    return lit * 0.0625;
}

vec3 fbm_micro_normal(vec3 p, vec2 uv) {
    vec3 n = vec3(0.0);
    float amp = 0.042;
    float freq = 8.0;
    for (int o = 0; o < 3; ++o) {
        n += vec3(
            sin(p.x * freq + uv.x * 11.0 + p.z * 3.1),
            cos(p.y * freq + uv.y * 11.0 - p.x * 2.7),
            sin(p.z * freq - uv.x * 9.5 + p.y * 2.3)
        ) * amp;
        freq *= 2.07;
        amp *= 0.52;
    }
    return n;
}

vec3 volumetric_glow(vec3 cam_pos, vec3 world_pos, float t, int steps) {
    vec3 seg = world_pos - cam_pos;
    float seg_len = length(seg);
    vec3 accum = vec3(0.0);
    float inv_steps = 1.0 / float(steps);
    for (int s = 1; s <= 6; ++s) {
        if (s > steps) break;
        float f = (float(s) - 0.35) * inv_steps;
        vec3 sp = cam_pos + seg * f;
        float swirl = 0.55 + 0.45 * sin(sp.x * 0.9 + t * 1.4) * cos(sp.z * 0.9 - t * 1.1);
        for (int i = 0; i < 3; ++i) {
            vec3 d = ubo.point_pos[i].xyz - sp;
            float d2 = dot(d, d) + 0.9;
            accum += ubo.point_color[i].rgb * (swirl / (d2 * d2));
        }
    }
    return accum * (min(seg_len, 22.0) * 0.022 * inv_steps);
}

void main() {
    float q = floor(u_rough_tex_extra.y + 0.5);
    vec2 q_off = vec2(mod(q, 2.0) * 0.5, floor(q * 0.5) * 0.5);
    vec2 atlas_uv = q_off + fract(v_uv) * 0.495 + 0.0025;
    vec4 tex = texture(u_albedo_tex, atlas_uv);

    vec3 N = normalize(v_world_normal + fbm_micro_normal(v_world_pos, v_uv));
    vec3 V = normalize(ubo.camera_pos.xyz - v_world_pos);
    float t = ubo.camera_pos.w;

    if (u_rough_tex_extra.z < -0.05) {
        float fres = pow(1.0 - abs(dot(N, V)), 2.2);
        float hex = 0.5 + 0.5 * sin(v_world_pos.x * 16.0 + t * 3.0) * cos(v_world_pos.y * 16.0 - t * 2.4) * sin(v_world_pos.z * 16.0);
        float scan = smoothstep(0.65, 1.0, 0.5 + 0.5 * sin(v_world_pos.y * 9.0 - t * 5.0));
        vec3 shield = u_albedo_metallic.rgb * (0.55 + 1.35 * fres + 0.45 * hex + 0.8 * scan) * (0.65 + 0.5 * tex.rgb);
        shield += volumetric_glow(ubo.camera_pos.xyz, v_world_pos, t, 4);
        shield = (shield * (2.51 * shield + 0.03)) / (shield * (2.43 * shield + 0.59) + 0.14);
        shield = pow(clamp(shield, 0.0, 1.0), vec3(1.0 / 2.2));
        float alpha = clamp((-u_rough_tex_extra.z) * (0.28 + 0.62 * fres + 0.18 * scan), 0.12, 0.78);
        out_color = vec4(shield, alpha);
        return;
    }

    vec3 albedo = tex.rgb * u_albedo_metallic.rgb;
    float metallic = clamp(u_albedo_metallic.a, 0.0, 1.0);
    float roughness = clamp(u_rough_tex_extra.x * (0.62 + 0.72 * tex.a), 0.06, 0.95);
    vec3 F0 = mix(vec3(0.04), albedo, metallic);

    vec3 sun_L = normalize(ubo.sun_dir.xyz);
    float shadow = (ubo.sun_dir.w > 0.5) ? sample_shadow_pcf16(v_light_clip, N, sun_L) : 1.0;

    int iters = int(clamp(u_rough_tex_extra.w, 1.0, 12.0));
    vec3 Lo = vec3(0.0);
    for (int it = 0; it < iters; ++it) {
        float fi = float(it);
        float jitter = fi * 0.11;
        vec3 Ni = normalize(N + vec3(sin(jitter * 5.0), cos(jitter * 7.0), sin(jitter * 3.0)) * (0.025 * fi));
        Lo += eval_pbr(Ni, V, sun_L, vec3(3.0, 2.75, 2.45) * shadow, albedo, metallic, roughness, F0);
        for (int i = 0; i < 3; ++i) {
            vec3 to_l = ubo.point_pos[i].xyz - v_world_pos;
            float dist2 = max(dot(to_l, to_l), 0.25);
            vec3 L = to_l * inversesqrt(dist2);
            vec3 rad = ubo.point_color[i].rgb * (ubo.point_pos[i].w / dist2);
            Lo += eval_pbr(Ni, V, L, rad, albedo, metallic, roughness, F0);
        }
    }
    Lo /= float(iters);

    vec3 R = reflect(-V, N);
    vec3 sky_env = mix(vec3(0.05, 0.08, 0.14), vec3(0.26, 0.48, 0.82), clamp(R.y * 0.5 + 0.5, 0.0, 1.0));
    vec3 F_ibl = fresnel_schlick(max(dot(N, V), 0.0), F0);
    vec3 ambient = (1.0 - metallic) * albedo * vec3(0.11, 0.13, 0.19) + F_ibl * sky_env * (1.0 - roughness * 0.65);

    vec3 emissive = albedo * u_rough_tex_extra.z * (0.7 + 0.3 * sin(t * 3.0 + v_world_pos.y * 2.0));
    int vol_steps = (iters >= 6) ? 6 : ((iters >= 3) ? 4 : 2);
    vec3 vol = volumetric_glow(ubo.camera_pos.xyz, v_world_pos, t, vol_steps);
    vec3 color = ambient + Lo + emissive + vol;

    float dist = length(ubo.camera_pos.xyz - v_world_pos);
    float fog_factor = 1.0 - exp(-dist * dist * ubo.point_color[0].w * 0.12);
    vec3 fog_color = vec3(0.04, 0.07, 0.13);
    color = mix(color, fog_color, clamp(fog_factor, 0.0, 0.85));

    color = (color * (2.51 * color + 0.03)) / (color * (2.43 * color + 0.59) + 0.14);
    color = pow(clamp(color, 0.0, 1.0), vec3(1.0 / 2.2));
    out_color = vec4(color, 1.0);
}
)";

const char* kShadowVertGlsl = R"(#version 300 es
precision highp float;
layout(location = 0) in vec3 in_pos;
layout(std140) uniform SceneUbo {
    mat4 view_proj;
    mat4 light_view_proj;
    vec4 camera_pos;
    vec4 sun_dir;
    vec4 point_pos[3];
    vec4 point_color[3];
} ubo;
uniform mat4 u_model;
void main() {
    gl_Position = ubo.light_view_proj * u_model * vec4(in_pos, 1.0);
}
)";

const char* kShadowFragGlsl = R"(#version 300 es
precision mediump float;
void main() {
}
)";

GLuint compile_shader(GLenum type, const char* src, std::string* err) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024]{};
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        if (err) *err = std::string("GL shader compile error: ") + log;
        glDeleteShader(s);
        return 0;
    }
    return s;
}

GLuint link_program(const char* vs_src, const char* fs_src, std::string* err) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src, err);
    if (!vs) return 0;
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src, err);
    if (!fs) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024]{};
        glGetProgramInfoLog(p, sizeof(log), nullptr, log);
        if (err) *err = std::string("GL program link error: ") + log;
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

double now_ms() {
    using clock = std::chrono::steady_clock;
    return std::chrono::duration<double, std::milli>(clock::now().time_since_epoch()).count();
}

} // namespace

BenchResult run_gles_benchmark(ANativeWindow* window,
                               const RunConfig& config,
                               const std::atomic<bool>* cancel,
                               ProgressCallback progress_cb,
                               void* progress_user) {
    BenchResult res{};
    res.api_name = api_to_string(GraphicsApi::GLES3);
    res.scene_id = scene_to_string(config.scene);
    res.offscreen = scene_is_offscreen(config.scene);

    if (!window) {
        res.error = "ANativeWindow is null";
        return res;
    }

    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (dpy == EGL_NO_DISPLAY || !eglInitialize(dpy, nullptr, nullptr)) {
        res.error = "eglInitialize failed";
        return res;
    }

    EGLConfig egl_cfg = nullptr;
    EGLint num_cfg = 0;
    const EGLint cfg_attrs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 24,
        EGL_NONE,
    };
    if (!eglChooseConfig(dpy, cfg_attrs, &egl_cfg, 1, &num_cfg) || num_cfg < 1) {
        // Fallback to ES2 bit with ES3 context version (some Android drivers).
        const EGLint fallback_attrs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, 16,
            EGL_NONE,
        };
        if (!eglChooseConfig(dpy, fallback_attrs, &egl_cfg, 1, &num_cfg) || num_cfg < 1) {
            eglTerminate(dpy);
            res.error = "eglChooseConfig failed";
            return res;
        }
    }

    const EGLint ctx_attrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext ctx = eglCreateContext(dpy, egl_cfg, EGL_NO_CONTEXT, ctx_attrs);
    if (ctx == EGL_NO_CONTEXT) {
        eglTerminate(dpy);
        res.error = "eglCreateContext (GLES 3.0) failed";
        return res;
    }

    EGLSurface surf = eglCreateWindowSurface(dpy, egl_cfg, window, nullptr);
    if (surf == EGL_NO_SURFACE) {
        eglDestroyContext(dpy, ctx);
        eglTerminate(dpy);
        res.error = "eglCreateWindowSurface failed";
        return res;
    }

    if (!eglMakeCurrent(dpy, surf, surf, ctx)) {
        eglDestroySurface(dpy, surf);
        eglDestroyContext(dpy, ctx);
        eglTerminate(dpy);
        res.error = "eglMakeCurrent failed";
        return res;
    }

    EGLint surf_w = 0, surf_h = 0;
    eglQuerySurface(dpy, surf, EGL_WIDTH, &surf_w);
    eglQuerySurface(dpy, surf, EGL_HEIGHT, &surf_h);
    if (surf_w <= 0) surf_w = ANativeWindow_getWidth(window);
    if (surf_h <= 0) surf_h = ANativeWindow_getHeight(window);
    if (surf_w <= 0) surf_w = 720;
    if (surf_h <= 0) surf_h = 1280;

    int render_w = surf_w;
    int render_h = surf_h;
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

    auto gl_str = [](GLenum name) -> std::string {
        const char* p = reinterpret_cast<const char*>(glGetString(name));
        return p ? std::string(p) : std::string();
    };
    res.vendor = gl_str(GL_VENDOR);
    res.renderer = gl_str(GL_RENDERER);
    res.version = gl_str(GL_VERSION);
    res.hardware_gpu = is_hardware_renderer_name(res.renderer, res.vendor);

    // Build resources
    GLuint pbr_prog = link_program(kPbrVertGlsl, kPbrFragGlsl, &res.error);
    GLuint shadow_prog = pbr_prog ? link_program(kShadowVertGlsl, kShadowFragGlsl, &res.error) : 0;

    GLuint vao = 0, vbo = 0, ebo = 0, ubo = 0;
    GLuint textures[8]{};
    GLuint off_fbo = 0, off_color = 0, off_depth = 0;
    GLuint shadow_fbo = 0, shadow_depth_tex = 0;
    GLsync ring_sync[kMaxInFlight]{};

    auto cleanup = [&]() {
        glFinish();
        for (GLsync& s : ring_sync) {
            if (s) {
                glDeleteSync(s);
                s = nullptr;
            }
        }
        if (shadow_fbo) glDeleteFramebuffers(1, &shadow_fbo);
        if (shadow_depth_tex) glDeleteTextures(1, &shadow_depth_tex);
        if (off_fbo) glDeleteFramebuffers(1, &off_fbo);
        if (off_color) glDeleteTextures(1, &off_color);
        if (off_depth) glDeleteRenderbuffers(1, &off_depth);
        glDeleteTextures(8, textures);
        if (ubo) glDeleteBuffers(1, &ubo);
        if (ebo) glDeleteBuffers(1, &ebo);
        if (vbo) glDeleteBuffers(1, &vbo);
        if (vao) glDeleteVertexArrays(1, &vao);
        if (shadow_prog) glDeleteProgram(shadow_prog);
        if (pbr_prog) glDeleteProgram(pbr_prog);
        eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(dpy, surf);
        eglDestroyContext(dpy, ctx);
        eglTerminate(dpy);
    };

    if (!pbr_prog || !shadow_prog) {
        cleanup();
        return res;
    }

    const SceneAssets assets = build_scene_assets();

    glGenVertexArrays(1, &vao);
    glGenBuffers(1, &vbo);
    glGenBuffers(1, &ebo);
    glGenBuffers(1, &ubo);

    glBindVertexArray(vao);
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER,
                 (GLsizeiptr)(assets.vertices.size() * sizeof(Vertex)),
                 assets.vertices.data(), GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER,
                 (GLsizeiptr)(assets.indices.size() * sizeof(uint32_t)),
                 assets.indices.data(), GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, sizeof(Vertex), (void*)offsetof(Vertex, px));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, sizeof(Vertex), (void*)offsetof(Vertex, nx));
    glEnableVertexAttribArray(2);
    glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, sizeof(Vertex), (void*)offsetof(Vertex, u));
    glBindVertexArray(0);

    glBindBuffer(GL_UNIFORM_BUFFER, ubo);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(SceneUbo), nullptr, GL_DYNAMIC_DRAW);
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, ubo);

    const GLuint pbr_ubo_idx = glGetUniformBlockIndex(pbr_prog, "SceneUbo");
    if (pbr_ubo_idx != GL_INVALID_INDEX) glUniformBlockBinding(pbr_prog, pbr_ubo_idx, 0);
    const GLuint sh_ubo_idx = glGetUniformBlockIndex(shadow_prog, "SceneUbo");
    if (sh_ubo_idx != GL_INVALID_INDEX) glUniformBlockBinding(shadow_prog, sh_ubo_idx, 0);

    const GLint loc_model = glGetUniformLocation(pbr_prog, "u_model");
    const GLint loc_albedo_metal = glGetUniformLocation(pbr_prog, "u_albedo_metallic");
    const GLint loc_rough_extra = glGetUniformLocation(pbr_prog, "u_rough_tex_extra");
    const GLint loc_albedo_tex = glGetUniformLocation(pbr_prog, "u_albedo_tex");
    const GLint loc_shadow_tex = glGetUniformLocation(pbr_prog, "u_shadow_tex");
    const GLint loc_sh_model = glGetUniformLocation(shadow_prog, "u_model");

    glUseProgram(pbr_prog);
    glUniform1i(loc_albedo_tex, 0);
    glUniform1i(loc_shadow_tex, 1);

    glGenTextures(8, textures);
    for (int i = 0; i < 8; ++i) {
        glBindTexture(GL_TEXTURE_2D, textures[i]);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8,
                     assets.textures[i].width, assets.textures[i].height, 0,
                     GL_RGBA, GL_UNSIGNED_BYTE, assets.textures[i].rgba.data());
        glGenerateMipmap(GL_TEXTURE_2D);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
    }

    // Shadow depth texture (always created so sampler unit 1 is valid across all scenes).
    glGenTextures(1, &shadow_depth_tex);
    glBindTexture(GL_TEXTURE_2D, shadow_depth_tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT24,
                 kShadowSize, kShadowSize, 0, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, nullptr);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_COMPARE_MODE, GL_NONE);

    glGenFramebuffers(1, &shadow_fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, shadow_fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, shadow_depth_tex, 0);
    const GLenum none_buf = GL_NONE;
    glDrawBuffers(1, &none_buf);
    glReadBuffer(GL_NONE);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        res.error = "Shadow FBO incomplete";
        cleanup();
        return res;
    }

    if (res.offscreen) {
        glGenTextures(1, &off_color);
        glBindTexture(GL_TEXTURE_2D, off_color);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, render_w, render_h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);

        glGenRenderbuffers(1, &off_depth);
        glBindRenderbuffer(GL_RENDERBUFFER, off_depth);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, render_w, render_h);

        glGenFramebuffers(1, &off_fbo);
        glBindFramebuffer(GL_FRAMEBUFFER, off_fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, off_color, 0);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, off_depth);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            res.error = "Offscreen FBO incomplete";
            cleanup();
            return res;
        }
        eglSwapInterval(dpy, 0);
    } else {
        eglSwapInterval(dpy, 1);
    }

    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glEnable(GL_DEPTH_TEST);
    glDepthFunc(GL_LEQUAL);
    glEnable(GL_CULL_FACE);
    glCullFace(GL_BACK);

    SceneUbo frame_ubo{};
    std::vector<DrawItem> draws;
    int tris_per_frame = 0;

    auto render_one_frame = [&](float time_s) {
        build_frame(config.scene, time_s, (float)render_w / (float)render_h,
                    /*vulkan_clip=*/false, &frame_ubo, &draws, &tris_per_frame, assets);

        glBindBuffer(GL_UNIFORM_BUFFER, ubo);
        glBufferSubData(GL_UNIFORM_BUFFER, 0, sizeof(SceneUbo), &frame_ubo);
        glBindVertexArray(vao);

        if (config.scene == SceneId::SHADOW_PASS) {
            glBindFramebuffer(GL_FRAMEBUFFER, shadow_fbo);
            glViewport(0, 0, kShadowSize, kShadowSize);
            glDepthMask(GL_TRUE);
            glDisable(GL_BLEND);
            glClear(GL_DEPTH_BUFFER_BIT);
            glUseProgram(shadow_prog);
            glCullFace(GL_FRONT);
            for (const DrawItem& d : draws) {
                if (d.blend) continue;
                glUniformMatrix4fv(loc_sh_model, 1, GL_FALSE, d.push.model.m);
                const MeshSlice& ms = assets.meshes[d.mesh];
                glDrawElements(GL_TRIANGLES, (GLsizei)ms.index_count, GL_UNSIGNED_INT,
                               (const void*)((uintptr_t)ms.first_index * sizeof(uint32_t)));
            }
            glCullFace(GL_BACK);
        }

        glBindFramebuffer(GL_FRAMEBUFFER, res.offscreen ? off_fbo : 0);
        glViewport(0, 0, render_w, render_h);
        glDepthMask(GL_TRUE);
        glDisable(GL_BLEND);
        glClearColor(0.04f, 0.06f, 0.11f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

        glUseProgram(pbr_prog);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, shadow_depth_tex);
        glActiveTexture(GL_TEXTURE0);
        int last_tex = -1;
        bool blend_on = false;
        for (const DrawItem& d : draws) {
            if (d.blend != blend_on) {
                blend_on = d.blend;
                if (blend_on) {
                    glEnable(GL_BLEND);
                    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                    glDepthMask(GL_FALSE);
                    glDisable(GL_CULL_FACE);
                } else {
                    glDisable(GL_BLEND);
                    glDepthMask(GL_TRUE);
                    glEnable(GL_CULL_FACE);
                }
            }
            if (d.texture_slot != last_tex) {
                glBindTexture(GL_TEXTURE_2D, textures[d.texture_slot]);
                last_tex = d.texture_slot;
            }
            glUniformMatrix4fv(loc_model, 1, GL_FALSE, d.push.model.m);
            glUniform4fv(loc_albedo_metal, 1, &d.push.albedo_metallic.x);
            glUniform4fv(loc_rough_extra, 1, &d.push.rough_tex_extra.x);
            const MeshSlice& ms = assets.meshes[d.mesh];
            glDrawElements(GL_TRIANGLES, (GLsizei)ms.index_count, GL_UNSIGNED_INT,
                           (const void*)((uintptr_t)ms.first_index * sizeof(uint32_t)));
        }
        if (blend_on) {
            glDisable(GL_BLEND);
            glDepthMask(GL_TRUE);
            glEnable(GL_CULL_FACE);
        }
    };

    auto blit_preview = [&]() {
        if (!res.offscreen) return;
        glBindFramebuffer(GL_READ_FRAMEBUFFER, off_fbo);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        glClearColor(0.02f, 0.03f, 0.06f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
        // Aspect-fit offscreen preview centered on host/guest viewport.
        const float src_ar = (float)render_w / (float)render_h;
        const float dst_ar = (float)surf_w / (float)surf_h;
        int dx0 = 0, dy0 = 0, dx1 = surf_w, dy1 = surf_h;
        if (src_ar > dst_ar) {
            const int h = (int)((float)surf_w / src_ar);
            dy0 = (surf_h - h) / 2;
            dy1 = dy0 + h;
        } else {
            const int w = (int)((float)surf_h * src_ar);
            dx0 = (surf_w - w) / 2;
            dx1 = dx0 + w;
        }
        glBlitFramebuffer(0, 0, render_w, render_h, dx0, dy0, dx1, dy1, GL_COLOR_BUFFER_BIT, GL_LINEAR);
        eglSwapBuffers(dpy, surf);
    };

    // Warmup phase (compiles pipeline caches & brings GPU clocks to steady state).
    const double warm_start = now_ms();
    int warm_frames = 0;
    int ring_idx = 0;
    while (now_ms() - warm_start < (double)config.warmup_ms) {
        if (cancel && cancel->load()) {
            res.error = "cancelled";
            cleanup();
            return res;
        }
        const float t = (float)((now_ms() - warm_start) * 0.001);
        render_one_frame(t);
        if (res.offscreen) {
            if (warm_frames == 0) blit_preview();
            if (ring_sync[ring_idx]) {
                glClientWaitSync(ring_sync[ring_idx], GL_SYNC_FLUSH_COMMANDS_BIT, 2000000000ULL);
                glDeleteSync(ring_sync[ring_idx]);
            }
            ring_sync[ring_idx] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            glFlush();
            ring_idx = (ring_idx + 1) % kMaxInFlight;
        } else {
            eglSwapBuffers(dpy, surf);
        }
        ++warm_frames;
    }
    glFinish();
    for (GLsync& s : ring_sync) {
        if (s) { glDeleteSync(s); s = nullptr; }
    }

    // Measured benchmark window.
    std::vector<double> frame_ms;
    frame_ms.reserve(2048);
    const double bench_start = now_ms();
    double prev_t = bench_start;
    double last_preview = bench_start;
    double last_hud = bench_start;
    double preview_paused_ms = 0.0;
    ring_idx = 0;

    while (true) {
        if (cancel && cancel->load()) {
            res.error = "cancelled";
            cleanup();
            return res;
        }
        const double iter_start = now_ms();
        const double elapsed_ms = (iter_start - bench_start) - preview_paused_ms;
        if (elapsed_ms >= (double)config.duration_ms && !frame_ms.empty()) break;

        if (res.offscreen && ring_sync[ring_idx]) {
            glClientWaitSync(ring_sync[ring_idx], GL_SYNC_FLUSH_COMMANDS_BIT, 2000000000ULL);
            glDeleteSync(ring_sync[ring_idx]);
            ring_sync[ring_idx] = nullptr;
        }

        const float sim_t = (float)((elapsed_ms + (double)config.warmup_ms) * 0.001);
        render_one_frame(sim_t);

        if (res.offscreen) {
            ring_sync[ring_idx] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            glFlush();
            ring_idx = (ring_idx + 1) % kMaxInFlight;
        } else {
            eglSwapBuffers(dpy, surf);
        }

        const double frame_end = now_ms();
        frame_ms.push_back(frame_end - prev_t);
        prev_t = frame_end;

        if (res.offscreen && frame_end - last_preview >= 450.0) {
            const double p0 = now_ms();
            blit_preview();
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

    glFinish();
    const double bench_end = now_ms();

    // Deterministic pixel readback verification (64x64 center patch on freshly rendered frame).
    constexpr int kPatch = 64;
    std::vector<uint8_t> patch((size_t)kPatch * (size_t)kPatch * 4u, 0);
    if (!res.offscreen) {
        // Render one fresh frame into current backbuffer before reading back.
        render_one_frame(2.5f);
        glFinish();
    }
    glBindFramebuffer(GL_READ_FRAMEBUFFER, res.offscreen ? off_fbo : 0);
    const int rx = std::max(0, (render_w - kPatch) / 2);
    const int ry = std::max(0, (render_h - kPatch) / 2);
    const int rw = std::min(kPatch, render_w);
    const int rh = std::min(kPatch, render_h);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glReadPixels(rx, ry, rw, rh, GL_RGBA, GL_UNSIGNED_BYTE, patch.data());
    res.pixel_check = analyze_rgba_readback(patch.data(), rw, rh);

    if (res.offscreen) {
        blit_preview();
    } else {
        eglSwapBuffers(dpy, surf);
    }

    res.draw_calls_per_frame = (int)draws.size();
    res.triangles_per_frame = tris_per_frame;
    finalize_stats(&res, frame_ms, std::max(0.001, ((bench_end - bench_start) - preview_paused_ms) * 0.001), config.scene);
    res.ok = (res.frames > 0);

    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Done %s: %.2f FPS (p99=%.2fms, score=%d, pixel_ok=%d, hw=%d)",
                        res.scene_id.c_str(), res.fps, res.p99_ms, res.score,
                        res.pixel_check.valid ? 1 : 0, res.hardware_gpu ? 1 : 0);

    cleanup();
    return res;
}

} // namespace bench3d
