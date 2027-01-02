#pragma once

#include <cmath>
#include <cstring>

namespace bench3d {

struct Vec3 {
    float x, y, z;
};

struct Vec4 {
    float x, y, z, w;
};

// Column-major 4x4 matrix (matches GLSL / Vulkan mat4 layout directly).
struct Mat4 {
    float m[16];

    static Mat4 identity() {
        Mat4 r{};
        r.m[0] = r.m[5] = r.m[10] = r.m[15] = 1.0f;
        return r;
    }

    static Mat4 translate(float tx, float ty, float tz) {
        Mat4 r = identity();
        r.m[12] = tx;
        r.m[13] = ty;
        r.m[14] = tz;
        return r;
    }

    static Mat4 scale(float sx, float sy, float sz) {
        Mat4 r{};
        r.m[0] = sx;
        r.m[5] = sy;
        r.m[10] = sz;
        r.m[15] = 1.0f;
        return r;
    }

    static Mat4 rotate_y(float rad) {
        Mat4 r = identity();
        const float c = cosf(rad), s = sinf(rad);
        r.m[0] = c;
        r.m[2] = -s;
        r.m[8] = s;
        r.m[10] = c;
        return r;
    }

    static Mat4 rotate_x(float rad) {
        Mat4 r = identity();
        const float c = cosf(rad), s = sinf(rad);
        r.m[5] = c;
        r.m[6] = s;
        r.m[9] = -s;
        r.m[10] = c;
        return r;
    }

    static Mat4 rotate_z(float rad) {
        Mat4 r = identity();
        const float c = cosf(rad), s = sinf(rad);
        r.m[0] = c;
        r.m[1] = s;
        r.m[4] = -s;
        r.m[5] = c;
        return r;
    }

    static Mat4 mul(const Mat4& a, const Mat4& b) {
        Mat4 r{};
        for (int col = 0; col < 4; ++col) {
            for (int row = 0; row < 4; ++row) {
                r.m[col * 4 + row] =
                    a.m[0 * 4 + row] * b.m[col * 4 + 0] +
                    a.m[1 * 4 + row] * b.m[col * 4 + 1] +
                    a.m[2 * 4 + row] * b.m[col * 4 + 2] +
                    a.m[3 * 4 + row] * b.m[col * 4 + 3];
            }
        }
        return r;
    }

    static Mat4 look_at(Vec3 eye, Vec3 target, Vec3 up) {
        auto sub = [](Vec3 a, Vec3 b) { return Vec3{a.x - b.x, a.y - b.y, a.z - b.z}; };
        auto norm = [](Vec3 v) {
            const float l = sqrtf(v.x * v.x + v.y * v.y + v.z * v.z);
            return l > 1e-6f ? Vec3{v.x / l, v.y / l, v.z / l} : Vec3{0, 1, 0};
        };
        auto cross = [](Vec3 a, Vec3 b) {
            return Vec3{a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
        };
        auto dot = [](Vec3 a, Vec3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; };

        const Vec3 f = norm(sub(target, eye));
        const Vec3 s = norm(cross(f, up));
        const Vec3 u = cross(s, f);

        Mat4 r = identity();
        r.m[0] = s.x;  r.m[4] = s.y;  r.m[8]  = s.z;
        r.m[1] = u.x;  r.m[5] = u.y;  r.m[9]  = u.z;
        r.m[2] = -f.x; r.m[6] = -f.y; r.m[10] = -f.z;
        r.m[12] = -dot(s, eye);
        r.m[13] = -dot(u, eye);
        r.m[14] = dot(f, eye);
        return r;
    }

    // OpenGL NDC Z in [-1, 1], Y-up; when vulkan_clip == true, flips Y and maps Z to [0, 1].
    static Mat4 perspective(float fovy_rad, float aspect, float zn, float zf, bool vulkan_clip) {
        const float f = 1.0f / tanf(fovy_rad * 0.5f);
        Mat4 r{};
        r.m[0] = f / aspect;
        r.m[5] = vulkan_clip ? -f : f;
        r.m[11] = -1.0f;
        if (vulkan_clip) {
            r.m[10] = zf / (zn - zf);
            r.m[14] = (zn * zf) / (zn - zf);
        } else {
            r.m[10] = (zf + zn) / (zn - zf);
            r.m[14] = (2.0f * zf * zn) / (zn - zf);
        }
        return r;
    }

    static Mat4 ortho(float l, float r_val, float b, float t, float zn, float zf, bool vulkan_clip) {
        Mat4 r = identity();
        r.m[0] = 2.0f / (r_val - l);
        r.m[5] = (vulkan_clip ? -2.0f : 2.0f) / (t - b);
        r.m[12] = -(r_val + l) / (r_val - l);
        r.m[13] = vulkan_clip ? (t + b) / (t - b) : -(t + b) / (t - b);
        if (vulkan_clip) {
            r.m[10] = 1.0f / (zn - zf);
            r.m[14] = zn / (zn - zf);
        } else {
            r.m[10] = -2.0f / (zf - zn);
            r.m[14] = -(zf + zn) / (zf - zn);
        }
        return r;
    }
};

} // namespace bench3d
