// Compile with the actual Mesa helper from the patched build inputs.
#include "VirtGpuKumquatSync.h"

#include <cassert>
#include <cerrno>
#include <cstdint>
#include <unistd.h>
#if defined(__linux__)
#include <sys/eventfd.h>
#endif

int main() {
    gfxstream::VirtGpuKumquatSyncHelper sync;
    int fds[2];
    assert(pipe(fds) == 0);
    const int copy = sync.dup(fds[0]);
    assert(copy >= 0);
    // A zero-time status request must return even when the fd is blocking.
    assert(sync.wait(fds[0], 0) == -1 && errno == ETIMEDOUT);
    assert(sync.wait(-1, 0) == -1 && errno == EBADF);
    // The reader cannot write the payload back. A second consumer must
    // observe the same signal, and the payload belongs to the receiver.
    const uint8_t byte = 42;
    assert(write(fds[1], &byte, 1) == 1);
    assert(sync.wait(copy, -1) == 0);
    assert(sync.wait(fds[0], 0) == 0);
    uint8_t result = 0;
    assert(read(fds[0], &result, 1) == 1 && result == byte);
    assert(sync.wait(copy, 0) == -1 && errno == ETIMEDOUT);
    assert(sync.close(copy) == 0);
    assert(sync.wait(copy, 0) == -1 && errno == EBADF);
    assert(close(fds[1]) == 0);
    assert(sync.wait(fds[0], 0) < 0);
    assert(sync.close(fds[0]) == 0);
#if defined(__linux__)
    const int event = eventfd(0, EFD_CLOEXEC);
    assert(event >= 0);
    assert(sync.wait(event, 0) == -1 && errno == ETIMEDOUT);
    const uint64_t count = 9;
    assert(write(event, &count, sizeof(count)) == sizeof(count));
    assert(sync.wait(event, 0) == 0 && sync.wait(event, 0) == 0);
    uint64_t observed = 0;
    assert(read(event, &observed, sizeof(observed)) == sizeof(observed));
    assert(observed == count);
    assert(sync.close(event) == 0);
#endif
}
