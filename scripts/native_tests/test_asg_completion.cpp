// Deterministic tests for the ASG arm / recheck / notify protocol.
#include "asg_progress.h"

#include <cassert>
#include <sys/mman.h>
#include <sys/wait.h>

struct Ring {
    uint32_t unused0[1], unused1[1];
};
struct Shared {
    uint32_t error;
    Ring normal, uploads, replies;
};

int main() {
    using namespace asg_progress;
    alarm(10);
    uint32_t word = 0;
    assert(!wait(word, [] { return true; }));
    enable(word);
    unsigned checks = 0;
    assert(wait(word, [&] {
        assert(word == armed);
        ++checks;
        // Simulate the publication after the final check but before
        // entering the kernel. FUTEX_WAIT must return EAGAIN.
        assert(signal(word));
        return false;
    }));
    assert(checks == 1 && word == ready);
    assert(waitForInput(word, [&] { ++checks; return true; }));
    assert(checks == 2 && word == ready);
    auto* mem = static_cast<Shared*>(mmap(nullptr, sizeof(Shared), PROT_READ | PROT_WRITE,
                                         MAP_SHARED | MAP_ANONYMOUS, -1, 0));
    assert(mem != MAP_FAILED);
    int armedPipe[2];
    assert(pipe(armedPipe) == 0);
    for (auto* ring : {&mem->normal, &mem->uploads, &mem->replies}) {
        for (auto* gate : {&ring->unused0[0], &ring->unused1[0]}) {
            enable(*gate);
            const auto pid = fork();
            assert(pid >= 0);
            if (!pid) {
                assert(wait(*gate, [&] {
                    assert(write(armedPipe[1], "a", 1) == 1);
                    return __atomic_load_n(&mem->error, __ATOMIC_SEQ_CST) != 0;
                }));
                assert(__atomic_load_n(&mem->error, __ATOMIC_SEQ_CST));
                _exit(0);
            }
        }
    }
    for (int i = 0; i < 6; ++i) {
        char byte;
        assert(read(armedPipe[0], &byte, 1) == 1);
    }
    fail(mem->error, mem->normal, mem->uploads, mem->replies);
    for (int i = 0; i < 6; ++i) {
        int status;
        assert(wait(&status) > 0 && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    }
    close(armedPipe[0]);
    close(armedPipe[1]);
    assert(munmap(mem, sizeof(Shared)) == 0);
}
