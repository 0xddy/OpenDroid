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

layout(location = 0) out vec3 out_world_pos;
layout(location = 1) out vec3 out_world_normal;
layout(location = 2) out vec2 out_uv;
layout(location = 3) out vec4 out_light_clip;

void main() {
    vec4 world_pos = pc.model * vec4(in_pos, 1.0);
    out_world_pos = world_pos.xyz;
    // Uniform/non-uniform safe normal transform via cofactor-free inverse-transpose of 3x3
    mat3 normal_mat = transpose(inverse(mat3(pc.model)));
    out_world_normal = normalize(normal_mat * in_normal);
    out_uv = in_uv;
    out_light_clip = ubo.light_view_proj * world_pos;
    gl_Position = ubo.view_proj * world_pos;
}
