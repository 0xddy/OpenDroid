#version 450

layout(location = 0) in vec3 in_pos;
layout(location = 1) in vec3 in_normal;
layout(location = 2) in vec2 in_uv;

layout(set = 0, binding = 0, std140) uniform SceneUbo {
    mat4 view_proj;
    mat4 light_view_proj;
    vec4 camera_pos;
    vec4 sun_dir;
    vec4 point_pos[3];
    vec4 point_color[3];
} ubo;

layout(push_constant) uniform DrawPush {
    mat4 model;
    vec4 albedo_metallic;
    vec4 rough_tex_extra;
} pc;

void main() {
    gl_Position = ubo.light_view_proj * pc.model * vec4(in_pos, 1.0);
}
