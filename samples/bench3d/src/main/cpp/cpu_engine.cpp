#include "cpu_engine.h"

#include <android/log.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

namespace bench3d {

namespace {

constexpr const char* kTag = "OdBench3D-CPU";

double now_s() {
    using clock = std::chrono::steady_clock;
    return std::chrono::duration<double>(clock::now().time_since_epoch()).count();
}

// ---- Kernel 1: Deterministic 3D Ray-Sphere Tracer (FP32 + sqrt + branches) ----
uint32_t kernel_raytrace(int width, int height, uint32_t seed) {
    struct Sphere { float cx, cy, cz, r2; };
    static const Sphere spheres[12] = {
        { 0.0f,  0.0f, -4.5f, 1.10f}, {-1.8f,  0.4f, -5.2f, 0.72f},
        { 1.7f, -0.3f, -4.8f, 0.85f}, { 0.3f,  1.6f, -5.8f, 0.64f},
        {-0.9f, -1.3f, -4.0f, 0.56f}, { 2.4f,  1.2f, -6.5f, 1.25f},
        {-2.6f, -0.9f, -6.2f, 1.05f}, { 0.0f, -2.1f, -5.5f, 0.90f},
        { 1.1f,  0.9f, -3.7f, 0.36f}, {-1.3f,  1.5f, -4.4f, 0.42f},
        { 0.7f, -0.8f, -3.5f, 0.30f}, {-0.2f,  0.2f, -7.8f, 2.10f},
    };
    const float jitter = (float)(seed & 15u) * 0.004f;
    float accum = 0.0f;
    for (int y = 0; y < height; ++y) {
        const float dy = ((float)y / (float)height) * 2.0f - 1.0f + jitter;
        for (int x = 0; x < width; ++x) {
            const float dx = ((float)x / (float)width) * 2.0f - 1.0f - jitter;
            const float dz = -1.6f;
            const float inv = 1.0f / sqrtf(dx * dx + dy * dy + dz * dz);
            const float rx = dx * inv, ry = dy * inv, rz = dz * inv;
            float best_t = 1e9f;
            int hit = -1;
            for (int s = 0; s < 12; ++s) {
                const float ocx = -spheres[s].cx;
                const float ocy = -spheres[s].cy;
                const float ocz = -spheres[s].cz;
                const float b = ocx * rx + ocy * ry + ocz * rz;
                const float c = ocx * ocx + ocy * ocy + ocz * ocz - spheres[s].r2;
                const float disc = b * b - c;
                if (disc > 0.0f) {
                    const float t = -b - sqrtf(disc);
                    if (t > 0.05f && t < best_t) {
                        best_t = t;
                        hit = s;
                    }
                }
            }
            if (hit >= 0) {
                const float hx = rx * best_t - spheres[hit].cx;
                const float hy = ry * best_t - spheres[hit].cy;
                const float hz = rz * best_t - spheres[hit].cz;
                const float ninv = 1.0f / sqrtf(hx * hx + hy * hy + hz * hz + 1e-6f);
                const float ndl = std::max(0.0f, (hx * 0.577f + hy * 0.577f + hz * 0.577f) * ninv);
                accum += ndl * (0.5f + 0.04f * (float)hit);
            }
        }
    }
    return (uint32_t)(accum * 100.0f);
}

// ---- Kernel 2: 96x96 FP32 Dense GEMM (SIMD / NEON throughput) ----
uint32_t kernel_gemm(std::vector<float>& a, std::vector<float>& b, std::vector<float>& c, int n) {
    for (int i = 0; i < n; ++i) {
        float* ci = &c[(size_t)i * (size_t)n];
        for (int j = 0; j < n; ++j) ci[j] = 0.0f;
        for (int k = 0; k < n; ++k) {
            const float aik = a[(size_t)i * (size_t)n + (size_t)k];
            const float* bk = &b[(size_t)k * (size_t)n];
            for (int j = 0; j < n; ++j) {
                ci[j] += aik * bk[j];
            }
        }
    }
    // Perturb slightly so repeated calls remain distinct without reallocation.
    a[0] = fmodf(a[0] + 0.0013f, 2.0f);
    return (uint32_t)(fabsf(c[0] + c[(size_t)n * (size_t)n - 1]) * 1000.0f);
}

// ---- Kernel 3: SHA-256 Compression Rounds (Integer ALU & bit-ops) ----
inline uint32_t rotr32(uint32_t x, uint32_t n) { return (x >> n) | (x << (32u - n)); }

uint32_t kernel_sha256_rounds(uint32_t seed, int blocks) {
    static const uint32_t K[64] = {
        0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
        0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
        0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
        0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
        0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
        0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
        0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
        0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u,
    };
    uint32_t h[8] = {
        0x6a09e667u ^ seed, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u,
    };
    uint32_t w[64];
    for (int blk = 0; blk < blocks; ++blk) {
        for (int i = 0; i < 16; ++i) w[i] = h[i & 7] ^ (uint32_t)(blk * 2654435761u + i * 97u);
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
            const uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
            const uint32_t ch = (e & f) ^ ((~e) & g);
            const uint32_t t1 = hh + S1 + ch + K[i] + w[i];
            const uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
            const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t t2 = S0 + maj;
            hh = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }
    return h[0] ^ h[3] ^ h[7];
}

struct WorkerOut {
    uint64_t units = 0;
    uint32_t checksum = 0;
};

void compute_worker(int tid, double end_time_s, const std::atomic<bool>* cancel, WorkerOut* out) {
    constexpr int kN = 96;
    std::vector<float> a(kN * kN), b(kN * kN), c(kN * kN);
    for (int i = 0; i < kN * kN; ++i) {
        a[i] = 0.001f * (float)((i + tid * 13) % 97 + 1);
        b[i] = 0.001f * (float)((i * 7 + tid) % 89 + 1);
    }
    uint64_t units = 0;
    uint32_t chk = (uint32_t)(tid + 1) * 0x9e3779b9u;
    while (now_s() < end_time_s) {
        if (cancel && cancel->load()) break;
        chk ^= kernel_raytrace(96, 96, (uint32_t)units);
        chk ^= kernel_gemm(a, b, c, kN);
        chk ^= kernel_sha256_rounds(chk, 4096);
        ++units;
    }
    out->units = units;
    out->checksum = chk;
}

CpuResult run_compute(bool multi, int duration_ms, const std::atomic<bool>* cancel) {
    CpuResult r{};
    r.test_id = multi ? "cpu_multi" : "cpu_single";
    const int hw_threads = std::max(1, (int)std::thread::hardware_concurrency());
    r.threads = multi ? hw_threads : 1;
    const double dur_s = std::max(1.5, (double)duration_ms * 0.001);

    std::vector<WorkerOut> outs((size_t)r.threads);
    const double t0 = now_s();
    const double deadline = t0 + dur_s;
    if (r.threads == 1) {
        compute_worker(0, deadline, cancel, &outs[0]);
    } else {
        std::vector<std::thread> threads;
        threads.reserve((size_t)r.threads);
        for (int i = 0; i < r.threads; ++i) {
            threads.emplace_back(compute_worker, i, deadline, cancel, &outs[(size_t)i]);
        }
        for (auto& th : threads) th.join();
    }
    const double elapsed = std::max(0.001, now_s() - t0);
    if (cancel && cancel->load()) {
        r.error = "cancelled";
        return r;
    }

    uint64_t total_units = 0;
    uint32_t chk = 0;
    for (const auto& o : outs) {
        total_units += o.units;
        chk ^= o.checksum;
    }
    const double units_per_s = (double)total_units / elapsed;
    r.elapsed_s = elapsed;
    r.primary_value = units_per_s;
    r.primary_unit = "work/s";
    r.secondary_value = (double)total_units;
    r.secondary_unit = "units";
    r.score = (int)llround(units_per_s * (multi ? 12.0 : 50.0));
    r.checksum = chk;
    r.ok = total_units > 0;
    return r;
}

CpuResult run_mem_bandwidth(int duration_ms, const std::atomic<bool>* cancel) {
    CpuResult r{};
    r.test_id = "mem_bandwidth";
    const int threads = std::min(4, std::max(1, (int)std::thread::hardware_concurrency()));
    r.threads = threads;

    // 1. 32 MB STREAM Triad (3 arrays x 32 MB = 96 MB total -> exceeds L3 cache, measures real DRAM BW)
    constexpr size_t kElems = 8u * 1024u * 1024u; // 32 MB per float array
    std::vector<float> a(kElems, 1.0f), b(kElems, 2.0f), c(kElems, 3.0f);

    const double bw_dur = std::max(1.2, (double)duration_ms * 0.00065);
    const double t0 = now_s();
    const double deadline = t0 + bw_dur;
    std::atomic<uint64_t> total_passes{0};
    const size_t chunk = kElems / (size_t)threads;

    std::vector<std::thread> workers;
    for (int t = 0; t < threads; ++t) {
        workers.emplace_back([&, t]() {
            const size_t beg = (size_t)t * chunk;
            const size_t end = (t == threads - 1) ? kElems : beg + chunk;
            const float scalar = 3.1415926f;
            uint64_t passes = 0;
            while (now_s() < deadline) {
                if (cancel && cancel->load()) break;
                for (size_t i = beg; i < end; ++i) {
                    a[i] = b[i] + scalar * c[i];
                }
                ++passes;
            }
            total_passes.fetch_add(passes);
        });
    }
    for (auto& th : workers) th.join();
    const double bw_elapsed = std::max(0.001, now_s() - t0);
    if (cancel && cancel->load()) { r.error = "cancelled"; return r; }

    // Each thread pass touches 3 arrays (read b, read c, write a) over chunk elements = 12 bytes/elem.
    const double bytes_moved = (double)total_passes.load() * (double)chunk * 12.0;
    const double gbps = bytes_moved / (bw_elapsed * 1e9);

    // 2. 16 MB Random Pointer-Chase Latency (single-threaded L3/DRAM latency in ns)
    constexpr uint32_t kNodes = 4u * 1024u * 1024u; // 16 MB of uint32_t indices
    std::vector<uint32_t> next_idx(kNodes);
    // Stride by a coprime large prime step to defeat hardware prefetchers cleanly.
    constexpr uint32_t kStep = 104729u;
    for (uint32_t i = 0; i < kNodes; ++i) {
        next_idx[i] = (i + kStep) % kNodes;
    }
    const double lat_t0 = now_s();
    const double lat_end = lat_t0 + std::max(0.5, (double)duration_ms * 0.0003);
    uint32_t cur = 0;
    uint64_t hops = 0;
    while (now_s() < lat_end) {
        if (cancel && cancel->load()) break;
        for (int k = 0; k < 65536; ++k) {
            cur = next_idx[cur];
        }
        hops += 65536;
    }
    const double lat_elapsed = std::max(0.001, now_s() - lat_t0);
    const double lat_ns = hops > 0 ? (lat_elapsed * 1e9 / (double)hops) : 0.0;

    r.elapsed_s = bw_elapsed + lat_elapsed;
    r.primary_value = gbps;
    r.primary_unit = "GB/s";
    r.secondary_value = lat_ns;
    r.secondary_unit = "ns";
    r.checksum = cur ^ (uint32_t)(a[0] * 100.0f);
    // Score combines bandwidth (primary) and inverse latency.
    r.score = (int)llround(gbps * 120.0 + (lat_ns > 1.0 ? 8000.0 / lat_ns : 0.0));
    r.ok = (gbps > 0.1 && hops > 0);
    return r;
}

CpuResult run_container_tax(const char* cache_dir, int duration_ms, const std::atomic<bool>* cancel) {
    CpuResult r{};
    r.test_id = "container_tax";
    r.threads = 2;
    const double part_s = std::max(0.7, (double)duration_ms * 0.00033);

    // 1. Fast syscall + pipe IPC throughput (hits seccomp BPF filter + kernel pipe)
    int pfd[2]{-1, -1};
    double fast_kops = 0.0;
    uint32_t chk = 0;
    if (pipe(pfd) == 0) {
        const double t0 = now_s();
        const double dl = t0 + part_s;
        uint64_t ops = 0;
        uint8_t byte = 0x5a;
        while (now_s() < dl) {
            if (cancel && cancel->load()) break;
            for (int i = 0; i < 512; ++i) {
                (void)getpid();
                struct timespec ts{};
                clock_gettime(CLOCK_MONOTONIC, &ts);
                (void)write(pfd[1], &byte, 1);
                (void)read(pfd[0], &byte, 1);
                chk ^= (uint32_t)ts.tv_nsec;
                ops += 4;
            }
        }
        const double el = std::max(0.001, now_s() - t0);
        fast_kops = ((double)ops / el) * 0.001;
        close(pfd[0]);
        close(pfd[1]);
    }
    if (cancel && cancel->load()) { r.error = "cancelled"; return r; }

    // 2. VFS path openat + fstat + write + close + unlink (directly measures tawcroot path translation tax!)
    double vfs_kops = 0.0;
    std::string dir = (cache_dir && cache_dir[0]) ? std::string(cache_dir) : "/data/local/tmp";
    {
        const double t0 = now_s();
        const double dl = t0 + part_s;
        uint64_t cycles = 0;
        char path[512];
        const char payload[16] = "opendroid-vfs!!";
        while (now_s() < dl) {
            if (cancel && cancel->load()) break;
            snprintf(path, sizeof(path), "%s/od_vfs_%u.tmp", dir.c_str(), (unsigned)(cycles & 15u));
            int fd = open(path, O_CREAT | O_RDWR | O_TRUNC | O_CLOEXEC, 0600);
            if (fd >= 0) {
                (void)write(fd, payload, sizeof(payload));
                struct stat st{};
                if (fstat(fd, &st) == 0) chk ^= (uint32_t)st.st_size;
                close(fd);
                unlink(path);
                ++cycles;
            } else {
                break;
            }
        }
        const double el = std::max(0.001, now_s() - t0);
        vfs_kops = ((double)cycles / el) * 0.001;
    }
    if (cancel && cancel->load()) { r.error = "cancelled"; return r; }

    // 3. 2-thread Futex / pthread_cond ping-pong wakeup latency (us)
    double pingpong_us = 0.0;
    {
        pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
        pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
        int turn = 0;
        bool stop = false;
        uint64_t trips = 0;

        std::thread peer([&]() {
            pthread_mutex_lock(&mu);
            while (!stop) {
                while (turn == 0 && !stop) pthread_cond_wait(&cv, &mu);
                if (stop) break;
                turn = 0;
                pthread_cond_signal(&cv);
            }
            pthread_mutex_unlock(&mu);
        });

        const double t0 = now_s();
        const double dl = t0 + part_s;
        pthread_mutex_lock(&mu);
        while (now_s() < dl) {
            if (cancel && cancel->load()) break;
            turn = 1;
            pthread_cond_signal(&cv);
            while (turn == 1) pthread_cond_wait(&cv, &mu);
            ++trips;
        }
        stop = true;
        pthread_cond_signal(&cv);
        pthread_mutex_unlock(&mu);
        const double el = std::max(0.001, now_s() - t0);
        peer.join();
        pthread_cond_destroy(&cv);
        pthread_mutex_destroy(&mu);
        // Each trip is 2 wakeups (A->B and B->A)
        pingpong_us = trips > 0 ? (el * 1e6 / (double)(trips * 2)) : 0.0;
    }

    r.elapsed_s = part_s * 3.0;
    r.primary_value = vfs_kops;
    r.primary_unit = "kVFS/s";
    r.secondary_value = fast_kops;
    r.secondary_unit = "kSys/s";
    r.tertiary_value = pingpong_us;
    r.tertiary_unit = "us/wake";
    r.checksum = chk;
    // Composite syscall/IPC score (higher is better)
    r.score = (int)llround(vfs_kops * 120.0 + fast_kops * 1.5 + (pingpong_us > 0.2 ? 4000.0 / pingpong_us : 0.0));
    r.ok = (fast_kops > 0.0 && vfs_kops > 0.0 && pingpong_us > 0.0);
    return r;
}

} // namespace

const char* cpu_test_to_string(CpuTestId id) {
    switch (id) {
        case CpuTestId::CPU_SINGLE:    return "cpu_single";
        case CpuTestId::CPU_MULTI:     return "cpu_multi";
        case CpuTestId::MEM_BANDWIDTH: return "mem_bandwidth";
        case CpuTestId::CONTAINER_TAX: return "container_tax";
    }
    return "unknown";
}

CpuResult run_cpu_benchmark(CpuTestId id,
                            const char* cache_dir,
                            int duration_ms,
                            const std::atomic<bool>* cancel) {
    CpuResult r{};
    switch (id) {
        case CpuTestId::CPU_SINGLE:
            r = run_compute(false, duration_ms, cancel);
            break;
        case CpuTestId::CPU_MULTI:
            r = run_compute(true, duration_ms, cancel);
            break;
        case CpuTestId::MEM_BANDWIDTH:
            r = run_mem_bandwidth(duration_ms, cancel);
            break;
        case CpuTestId::CONTAINER_TAX:
            r = run_container_tax(cache_dir, duration_ms, cancel);
            break;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Done %s: %.2f %s (sec=%.2f %s, score=%d, threads=%d)",
                        r.test_id.c_str(), r.primary_value, r.primary_unit.c_str(),
                        r.secondary_value, r.secondary_unit.c_str(), r.score, r.threads);
    return r;
}

std::string cpu_result_to_json(const CpuResult& r) {
    char buf[768];
    snprintf(buf, sizeof(buf),
             "{\"ok\":%s,\"error\":\"%s\",\"api\":\"cpu\",\"scene\":\"%s\","
             "\"width\":0,\"height\":0,\"offscreen\":true,"
             "\"vendor\":\"ARM64\",\"renderer\":\"CPU (%d threads)\",\"version\":\"C++17 -O2\","
             "\"hardware_gpu\":true,\"frames\":%d,\"elapsed_s\":%.3f,"
             "\"fps\":%.2f,\"avg_ms\":%.3f,\"p50_ms\":%.3f,\"p95_ms\":0.0,\"p99_ms\":%.3f,\"max_ms\":0.0,"
             "\"one_pct_low_fps\":%.2f,\"draw_calls\":0,\"triangles\":0,\"score\":%d,"
             "\"pixel_ok\":true,\"non_black_ratio\":1.0,\"color_stddev\":0.0,\"pixel_hash\":\"%08x\","
             "\"primary_value\":%.3f,\"primary_unit\":\"%s\","
             "\"secondary_value\":%.3f,\"secondary_unit\":\"%s\","
             "\"tertiary_value\":%.3f,\"tertiary_unit\":\"%s\"}",
             r.ok ? "true" : "false",
             r.error.c_str(),
             r.test_id.c_str(),
             r.threads,
             r.threads,
             r.elapsed_s,
             r.primary_value,
             r.secondary_value,
             r.tertiary_value,
             r.tertiary_value,
             r.secondary_value,
             r.score,
             r.checksum,
             r.primary_value, r.primary_unit.c_str(),
             r.secondary_value, r.secondary_unit.c_str(),
             r.tertiary_value, r.tertiary_unit.c_str());
    return std::string(buf);
}

} // namespace bench3d
