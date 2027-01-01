#pragma once
#include "worker_wake.h"

#include <sys/inotify.h>

// Arm before reading the descriptor, including on first boot. The host
// publishes it by rename after listen() and whenever access changes. One
// reader owns each watch. HAL shutdown/reconfiguration shares the same port.
class BridgeWatch {
    int fd_ = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    int parent_ = -1;
public:
    explicit BridgeWatch(const char* directory = "/data/vendor", const char* parent = "/data") {
        if (fd_ < 0) return;
        if (inotify_add_watch(fd_, directory, IN_MOVED_TO | IN_DELETE) >= 0) return;
        // The guest may still be creating /data/vendor. Subscribe to its
        // parent first and recheck the child to close the creation race.
        parent_ = inotify_add_watch(fd_, parent, IN_CREATE | IN_MOVED_TO);
        if (inotify_add_watch(fd_, directory, IN_MOVED_TO | IN_DELETE) < 0 && parent_ < 0) {
            close(fd_);
            fd_ = -1;
        }
    }
    ~BridgeWatch() { if (fd_ >= 0) close(fd_); }
    BridgeWatch(const BridgeWatch&) = delete;
    BridgeWatch& operator=(const BridgeWatch&) = delete;

    void wait(WorkerWake& wake) {
        for (;;) {
            const int ready = wake.wait(fd_);
            if (ready < 0 && errno == EINTR) continue;
            if (ready <= 0) return;
            alignas(inotify_event) char events[4096];
            const auto n = read(fd_, events, sizeof events);
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            if (n <= 0) return;
            for (ssize_t off = 0; off < n;) {
                const auto* e = reinterpret_cast<const inotify_event*>(events + off);
                if (e->mask & (IN_IGNORED | IN_Q_OVERFLOW | IN_UNMOUNT)) return;
                if (e->len && !strcmp(e->name, e->wd == parent_ ? "vendor" : ".hw_bridge")) return;
                off += sizeof(*e) + e->len;
            }
        }
    }
};
