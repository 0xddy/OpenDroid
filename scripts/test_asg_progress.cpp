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

static uint32_t take(ring_buffer& ring, bool busy = false) {
    uint32_t data;
    while (!ring_buffer_read(&ring, &data, sizeof data, 1)) {
        if (busy) ring_buffer_yield();
        else asg_progress::wait(ring.unused0[0], [&] {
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
    const auto pid = fork();
    assert(pid >= 0);
    if (!pid) {
        for (unsigned i = 1; i <= n; ++i) {
            while (__atomic_load_n(&state, __ATOMIC_SEQ_CST) != i) sched_yield();
            if (i % 64 == 0) usleep(100);
            __atomic_store_n(&state, 0u, __ATOMIC_SEQ_CST);
            assert(asg_progress::signal(gate));
        }
        // A host stop doesn't change the graphics submission state.
        while (__atomic_load_n(&gate, __ATOMIC_SEQ_CST) != asg_progress::armed) sched_yield();
        usleep(1000);
        __atomic_store_n(&mem->stopping, 1u, __ATOMIC_SEQ_CST);
        assert(asg_progress::signal(gate));
        _exit(0);
    }
    for (unsigned i = 1; i <= n; ++i) {
        __atomic_store_n(&state, i, __ATOMIC_SEQ_CST);
        auto done = [&] { return __atomic_load_n(&state, __ATOMIC_SEQ_CST) == 0; };
        do {
            assert(asg_progress::waitForInput(gate, done));
        } while (!done());
    }
    auto stopped = [&] { return __atomic_load_n(&mem->stopping, __ATOMIC_SEQ_CST) != 0; };
    while (!stopped()) assert(asg_progress::waitForInput(gate, stopped));
    int status;
    assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    assert(munmap(mem, sizeof(Shared)) == 0);
}

enum class Workload { Slow, Burst, Mixed };

static void exercise(bool busy, Workload workload = Workload::Slow) {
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
            if (workload == Workload::Slow ||
                (workload == Workload::Mixed && (i / 25) % 2 == 0)) usleep(1000);
            put(mem->replies, ~i);
        }
        usleep(2000); // force producer backpressure
        for (uint32_t i = 0; i < burst; ++i) assert(take(mem->requests) == i);
        for (uint32_t i = 0; i < burst; ++i) put(mem->replies, ~i);
        _exit(0);
    }
    const auto start = now(CLOCK_MONOTONIC);
    const auto cpu = now(CLOCK_THREAD_CPUTIME_ID);
    for (uint32_t i = 0; i < count; ++i) {
        put(mem->requests, i);
        assert(take(mem->replies, busy) == ~i);
    }
    const auto cost = now(CLOCK_THREAD_CPUTIME_ID) - cpu;
    const auto total = now(CLOCK_MONOTONIC) - start;
    const char* mode = workload == Workload::Burst ? "burst" :
                       workload == Workload::Mixed ? "mixed" : busy ? "yield" : "progress";
    printf("%s,%.3f,%.3f\n", mode, total / 1e6, cost / 1e6);
    for (uint32_t i = 0; i < burst; ++i) put(mem->requests, i);
    usleep(2000);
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
        exercise(false, Workload::Burst);
        exercise(false, Workload::Mixed);
        exercise(false, Workload::Slow);
        return 0;
    }
    assert(argc == 1);
    testInput();
    puts("mode,elapsed_ms,receiver_cpu_ms");
    for (int i = 0; i < 6; ++i) {
        exercise(i % 2 == 0);
        exercise(i % 2 != 0);
    }
}
