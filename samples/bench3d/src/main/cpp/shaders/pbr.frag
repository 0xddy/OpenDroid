#version 450

layout(location = 0) in vec3 in_world_pos;
layout(location = 1) in vec3 in_world_normal;
layout(location = 2) in vec2 in_uv;
layout(location = 3) in vec4 in_light_clip;

layout(set = 0, binding = 0, std140) uniform SceneUbo {
    mat4 view_proj;
    mat4 light_view_proj;
    vec4 camera_pos;
    vec4 sun_dir;
    vec4 point_pos[3];
    vec4 point_color[3];
} ubo;

layout(set = 0, binding = 1) uniform sampler2D u_albedo_tex;
layout(set = 0, binding = 2) uniform sampler2D u_shadow_tex;

layout(push_constant) uniform DrawPush {
    mat4 model;
    vec4 albedo_metallic;
    vec4 rough_tex_extra;
} pc;

layout(location = 0) out vec4 out_color;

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
    vec3 proj = light_clip.xyz / max(light_clip.w, 1e-5);
    vec2 uv = proj.xy * 0.5 + 0.5;
    float depth = proj.z;
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0 || depth > 1.0) {
        return 1.0;
    }
    float bias = max(0.0035 * (1.0 - dot(N, L)), 0.0010);
    float radius = 2.2 / 2048.0;
    float ang = fract(sin(dot(in_world_pos.xz, vec2(12.9898, 78.233))) * 43758.5453) * 6.283185;
    float ca = cos(ang), sa = sin(ang);
    mat2 rot = mat2(ca, -sa, sa, ca);
    float lit = 0.0;
    for (int i = 0; i < 16; ++i) {
        vec2 off = (rot * POISSON_16[i]) * radius;
        float d = texture(u_shadow_tex, uv + off).r;
        lit += (depth - bias <= d) ? 1.0 : 0.14;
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
    float q = floor(pc.rough_tex_extra.y + 0.5);
    vec2 q_off = vec2(mod(q, 2.0) * 0.5, floor(q * 0.5) * 0.5);
    vec2 atlas_uv = q_off + fract(in_uv) * 0.495 + 0.0025;
    vec4 tex = texture(u_albedo_tex, atlas_uv);

    vec3 N = normalize(in_world_normal + fbm_micro_normal(in_world_pos, in_uv));
    vec3 V = normalize(ubo.camera_pos.xyz - in_world_pos);
    float t = ubo.camera_pos.w;

    // Translucent holographic energy-shield overdraw branch (negative emissive flag)
    if (pc.rough_tex_extra.z < -0.05) {
        float fres = pow(1.0 - abs(dot(N, V)), 2.2);
        float hex = 0.5 + 0.5 * sin(in_world_pos.x * 16.0 + t * 3.0) * cos(in_world_pos.y * 16.0 - t * 2.4) * sin(in_world_pos.z * 16.0);
        float scan = smoothstep(0.65, 1.0, 0.5 + 0.5 * sin(in_world_pos.y * 9.0 - t * 5.0));
        vec3 shield = pc.albedo_metallic.rgb * (0.55 + 1.35 * fres + 0.45 * hex + 0.8 * scan) * (0.65 + 0.5 * tex.rgb);
        shield += volumetric_glow(ubo.camera_pos.xyz, in_world_pos, t, 4);
        shield = (shield * (2.51 * shield + 0.03)) / (shield * (2.43 * shield + 0.59) + 0.14);
        shield = pow(clamp(shield, 0.0, 1.0), vec3(1.0 / 2.2));
        float alpha = clamp((-pc.rough_tex_extra.z) * (0.28 + 0.62 * fres + 0.18 * scan), 0.12, 0.78);
        out_color = vec4(shield, alpha);
        return;
    }

    vec3 albedo = tex.rgb * pc.albedo_metallic.rgb;
    float metallic = clamp(pc.albedo_metallic.a, 0.0, 1.0);
    float roughness = clamp(pc.rough_tex_extra.x * (0.62 + 0.72 * tex.a), 0.06, 0.95);
    vec3 F0 = mix(vec3(0.04), albedo, metallic);

    vec3 sun_L = normalize(ubo.sun_dir.xyz);
    float shadow = (ubo.sun_dir.w > 0.5) ? sample_shadow_pcf16(in_light_clip, N, sun_L) : 1.0;

    int iters = int(clamp(pc.rough_tex_extra.w, 1.0, 12.0));
    vec3 Lo = vec3(0.0);
    for (int it = 0; it < iters; ++it) {
        float fi = float(it);
        float jitter = fi * 0.11;
        vec3 Ni = normalize(N + vec3(sin(jitter * 5.0), cos(jitter * 7.0), sin(jitter * 3.0)) * (0.025 * fi));
        Lo += eval_pbr(Ni, V, sun_L, vec3(3.0, 2.75, 2.45) * shadow, albedo, metallic, roughness, F0);
        for (int i = 0; i < 3; ++i) {
            vec3 to_l = ubo.point_pos[i].xyz - in_world_pos;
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

    vec3 emissive = albedo * pc.rough_tex_extra.z * (0.7 + 0.3 * sin(t * 3.0 + in_world_pos.y * 2.0));
    int vol_steps = (iters >= 6) ? 6 : ((iters >= 3) ? 4 : 2);
    vec3 vol = volumetric_glow(ubo.camera_pos.xyz, in_world_pos, t, vol_steps);
    vec3 color = ambient + Lo + emissive + vol;

    float dist = length(ubo.camera_pos.xyz - in_world_pos);
    float fog_factor = 1.0 - exp(-dist * dist * ubo.point_color[0].w * 0.12);
    vec3 fog_color = vec3(0.04, 0.07, 0.13);
    color = mix(color, fog_color, clamp(fog_factor, 0.0, 0.85));

    color = (color * (2.51 * color + 0.03)) / (color * (2.43 * color + 0.59) + 0.14);
    color = pow(clamp(color, 0.0, 1.0), vec3(1.0 / 2.2));
    out_color = vec4(color, 1.0);
}
