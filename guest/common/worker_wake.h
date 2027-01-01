#pragma once

#include <cerrno>
#include <cstdint>
#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

// One reader. Configuration is published before notify(), so a change
// between the worker's predicate check and poll remains readable.
class WorkerWake {
    int event_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
public:
    WorkerWake() = default;
    WorkerWake(const WorkerWake&) = delete;
    WorkerWake& operator=(const WorkerWake&) = delete;
    ~WorkerWake() { if (event_ >= 0) close(event_); }

    void notify() const {
        const uint64_t one = 1;
        while (write(event_, &one, sizeof one) < 0 && errno == EINTR) {}
    }

    // Returns >0 for data, 0 for control/deadline, <0 for an error.
    int wait(int data = -1, int timeout = -1) const {
        pollfd fds[] = {{event_, POLLIN, 0}, {data, POLLIN, 0}};
        if (event_ < 0 && (timeout < 0 || timeout > 200)) timeout = 200;
        const int n = poll(fds, 2, timeout);
        if (n <= 0) return n;
        if (!fds[0].revents) return 1;
        uint64_t count;
        while (read(event_, &count, sizeof count) < 0 && errno == EINTR) {}
        return 0;
    }
};
