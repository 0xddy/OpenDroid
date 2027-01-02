// Standalone ARM64 diagnostic. No assembly from this file is built into
// OpenDroid. Compare a non-view ASG ring read with the same memory ordering.
#include "ring_buffer.h"

#include <cassert>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <ctime>

#if !defined(__aarch64__)
#error "Use the Android ARM64 compiler for this diagnostic"
#endif

using Read = decltype(&ring_buffer_available_read);

extern "C" __attribute__((noinline)) uint32_t cursor_cpp(
        const ring_buffer* ring, const ring_buffer_view*) {
    const auto write = __atomic_load_n(&ring->write_pos, __ATOMIC_SEQ_CST);
    return (write - ring->read_pos) & (RING_BUFFER_SIZE - 1);
}

extern "C" __attribute__((noinline)) uint32_t cursor_asm(
        const ring_buffer* ring, const ring_buffer_view*) {
    uint32_t write, read, result;
    asm volatile(
        "ldar %w0, [%3]\n"
        "ldr %w1, [%4, #%c5]\n"
        "sub %w0, %w0, %w1\n"
        "and %w2, %w0, #%c6\n"
        : "=&r"(write), "=&r"(read), "=r"(result)
        : "r"(&ring->write_pos), "r"(ring), "i"(offsetof(ring_buffer, read_pos)),
          "i"(RING_BUFFER_SIZE - 1)
        : "memory");
    return result;
}

static int64_t cpuTime() {
    timespec ts{};
    assert(clock_gettime(CLOCK_THREAD_CPUTIME_ID, &ts) == 0);
    return int64_t(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

static constexpr uint32_t iterations = 1024 * 1024;

__attribute__((noinline)) static double measure(Read fn, const ring_buffer* rings, uint32_t expected) {
    uint64_t sum = 0;
    const auto before = cpuTime();
    for (uint32_t i = 0; i < iterations; ++i) sum += fn(&rings[i & 7], nullptr);
    const auto elapsed = cpuTime() - before;
    assert(sum == uint64_t(iterations / 8) * expected);
    return double(elapsed) / iterations;
}

int main() {
    const Read impls[] = {ring_buffer_available_read, cursor_cpp, cursor_asm};
    const char* names[] = {"mesa", "cpp", "asm"};
    alignas(64) ring_buffer rings[8]{};
    uint32_t expected = 0;
    for (uint32_t i = 0; i < 8; ++i) {
        auto& r = rings[i];
        ring_buffer_init(&r);
        r.read_pos = UINT32_MAX - i * 13;
        for (uint32_t distance = 0; distance < 2 * RING_BUFFER_SIZE; ++distance) {
            r.write_pos = r.read_pos + distance;
            for (auto fn : impls) assert(fn(&r, nullptr) == distance % RING_BUFFER_SIZE);
        }
        r.write_pos = r.read_pos + i * 291;
        expected += ring_buffer_available_read(&r, nullptr);
    }
    puts("trial,method,cpu_ns_per_call");
    // All six orders, once for warm-up and four times measured. Hot data,
    // one thread, no producer writes and no kernel waits in the timed loop.
    for (int round = 0; round < 30; ++round) {
        for (int j = 0; j < 3; ++j) {
            const int idx = (round + j * (round % 2 + 1)) % 3;
            const auto cost = measure(impls[idx], rings, expected);
            if (round >= 6) printf("%d,%s,%.4f\n", round - 5, names[idx], cost);
        }
    }
}
