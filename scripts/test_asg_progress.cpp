// Cross-process test using the same Mesa ring implementation as the guest.
// One synthetic consumer delays each reply. Measure sender CPU separately
// from elapsed time. These numbers describe queue waits, not rendered frames.
#include "asg_progress.h"
#include "ring_buffer.h"

#include <cassert>
#include <initializer_list>
#include <cstdio>
#include <cstring>
#include <sys/mman.h>
#include <sys/wait.h>

struct Shared {
    ring_buffer requests;
    ring_buffer replies;
    uint32_t probe;
    uint32_t stopping;
};

static int64_t now(clockid_t clock) {
    timespec ts{};
    assert(clock_gettime(clock, &ts) == 0);
    return int64_t(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

static void put(ring_buffer& ring, uint32_t data) {
    while (!ring_buffer_write(&ring, &data, sizeof data, 1)) {
        asg_progress::wait(ring.unused1[0], [&] {
            return ring_buffer_available_write(&ring, nullptr) >= sizeof data;
        });
    }
    asg_progress::signal(ring.unused0[0]);
}

static uint32_t take(ring_buffer& ring) {
    uint32_t data;
    while (!ring_buffer_read(&ring, &data, sizeof data, 1)) {
        asg_progress::wait(ring.unused0[0], [&] {
            return ring_buffer_available_read(&ring, nullptr) >= sizeof data;
        });
    }
    asg_progress::signal(ring.unused1[0]);
    return data;
}

static void testInput() {
    auto* mem = static_cast<Shared*>(mmap(nullptr, sizeof(Shared), PROT_READ | PROT_WRITE,
                                         MAP_SHARED | MAP_ANONYMOUS, -1, 0));
    assert(mem != MAP_FAILED);
    constexpr unsigned n = 8192;
    auto& gate = mem->probe;
    auto& state = mem->requests.state;
    asg_progress::enable(gate);
    int request[2];
    assert(pipe(request) == 0);
    const auto pid = fork();
    assert(pid >= 0);
    if (!pid) {
        for (unsigned i = 1; i <= n; ++i) {
            char byte;
            assert(read(request[0], &byte, 1) == 1);
            assert(__atomic_load_n(&state, __ATOMIC_SEQ_CST) == i);
            __atomic_store_n(&state, 0u, __ATOMIC_SEQ_CST);
            assert(asg_progress::signal(gate));
        }
        // A host stop doesn't change the graphics submission state.
        char byte;
        assert(read(request[0], &byte, 1) == 1);
        __atomic_store_n(&mem->stopping, 1u, __ATOMIC_SEQ_CST);
        assert(asg_progress::signal(gate));
        _exit(0);
    }
    for (unsigned i = 1; i <= n; ++i) {
        __atomic_store_n(&state, i, __ATOMIC_SEQ_CST);
        assert(write(request[1], "r", 1) == 1);
        auto done = [&] { return __atomic_load_n(&state, __ATOMIC_SEQ_CST) == 0; };
        do {
            assert(asg_progress::waitForInput(gate, done));
        } while (!done());
    }
    auto stopped = [&] { return __atomic_load_n(&mem->stopping, __ATOMIC_SEQ_CST) != 0; };
    assert(asg_progress::waitForInput(gate, [&] {
        assert(write(request[1], "x", 1) == 1);
        return stopped();
    }));
    while (!stopped()) assert(asg_progress::waitForInput(gate, stopped));
    close(request[0]);
    close(request[1]);
    int status;
    assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    assert(munmap(mem, sizeof(Shared)) == 0);
}

enum class Workload { Slow, Burst, Mixed };

static void exercise(Workload workload, uint32_t window = 1) {
    auto* mem = static_cast<Shared*>(mmap(nullptr, sizeof(Shared), PROT_READ | PROT_WRITE,
                                         MAP_SHARED | MAP_ANONYMOUS, -1, 0));
    assert(mem != MAP_FAILED);
    for (auto* ring : {&mem->requests, &mem->replies}) {
        ring_buffer_init(ring);
        asg_progress::enable(ring->unused0[0]);
        asg_progress::enable(ring->unused1[0]);
    }
    const uint32_t count = workload == Workload::Burst ? 8192 : 200;
    constexpr uint32_t burst = 32768;
    auto child = fork();
    assert(child >= 0);
    if (!child) {
        for (uint32_t i = 0; i < count; ++i) {
            assert(take(mem->requests) == i);
            // Only --sweep injects a slow responder. No queue code uses this delay.
            if (workload == Workload::Slow ||
                (workload == Workload::Mixed && (i / 25) % 2 == 0)) usleep(1000);
            put(mem->replies, ~i);
        }
        for (uint32_t i = 0; i < burst; ++i) assert(take(mem->requests) == i);
        for (uint32_t i = 0; i < burst; ++i) put(mem->replies, ~i);
        _exit(0);
    }
    const auto start = now(CLOCK_MONOTONIC);
    const auto cpu = now(CLOCK_THREAD_CPUTIME_ID);
    // Independent requests can be outstanding together. Always check
    // the replies in order. No extra wait is introduced to fill a batch.
    assert(count % window == 0);
    for (uint32_t base = 0; base < count; base += window) {
        for (uint32_t j = 0; j < window; ++j) put(mem->requests, base + j);
        for (uint32_t j = 0; j < window; ++j) assert(take(mem->replies) == ~(base + j));
    }
    const auto cost = now(CLOCK_THREAD_CPUTIME_ID) - cpu;
    const auto total = now(CLOCK_MONOTONIC) - start;
    const char* mode = workload == Workload::Burst ? "burst" :
                       workload == Workload::Mixed ? "mixed" : "progress";
    printf("%s,%.3f,%.3f\n", mode, total / 1e6, cost / 1e6);
    for (uint32_t i = 0; i < burst; ++i) put(mem->requests, i);
    for (uint32_t i = 0; i < burst; ++i) assert(take(mem->replies) == ~i);
    int status;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    // A producer can complete between the waiter registration and its last check.
    asg_progress::enable(mem->probe);
    asg_progress::wait(mem->probe, [&] {
        if (__atomic_load_n(&mem->probe, __ATOMIC_SEQ_CST) != asg_progress::armed) return false;
        asg_progress::signal(mem->probe);
        return true;
    });
    assert(mem->probe == asg_progress::ready);
    assert(munmap(mem, sizeof(Shared)) == 0);
}

int main(int argc, char** argv) {
    alarm(30);
    if (argc == 2 && !std::strcmp(argv[1], "--sweep")) {
        // Build this same file against both headers. Each process starts
        // cold, then alternates between immediate and delayed replies.
        exercise(Workload::Burst);
        exercise(Workload::Mixed);
        exercise(Workload::Slow);
        return 0;
    }
    if (argc == 2 && !std::strcmp(argv[1], "--windows")) {
        puts("trial,window,workload,elapsed_ms,receiver_cpu_ms");
        for (int round = 0; round < 12; ++round) {
            for (int slot = 0; slot < 3; ++slot) {
                const uint32_t windows[] = {1, 8, 32};
                const auto width = windows[(round + slot * ((round % 2) + 1)) % 3];
                printf("%d,%u,", round + 1, width);
                exercise(Workload::Burst, width);
            }
        }
        return 0;
    }
    assert(argc == 1);
    testInput();
    puts("mode,elapsed_ms,receiver_cpu_ms");
    exercise(Workload::Burst);
}
