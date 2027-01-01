// One metadata snapshot two exports later. No waits, retries or consumption
// of production descriptors. Keep missing or unsignaled timestamps as zero.
#pragma once
#include "od_trace.h"
#include <linux/sync_file.h>
#include <sys/ioctl.h>

static inline uint64_t od_signal(int fd) {
    sync_fence_info points[4]{};
    sync_file_info info{};
    info.num_fences = 4;
    info.sync_fence_info = (uintptr_t)points;
    uint64_t ns = 0;
    int saved = errno;
    if (!ioctl(fd, SYNC_IOC_FILE_INFO, &info) && info.status == 1 && info.num_fences <= 4) {
        for (unsigned i = 0; i < info.num_fences; ++i)
            if (points[i].timestamp_ns > ns) ns = points[i].timestamp_ns;
    }
    errno = saved;
    return ns;
}

struct OdFences {
    struct Sample {
        int fd = -1;
        uint64_t exported = 0;
        ~Sample() { if (fd >= 0) close(fd); }
    } slots[2];
    unsigned next = 0;
    void observe(int fd) {
        int saved = errno;
        Sample& s = slots[next++ % 2];
        if (s.fd >= 0) {
            od_rec(8, s.exported, od_signal(s.fd), 0);
            close(s.fd);
        }
        s.exported = od_rec(7, fd, od_clock(CLOCK_BOOTTIME), 0);
        s.fd = s.exported && fd >= 0 ? fcntl(fd, F_DUPFD_CLOEXEC, 0) : -1;
        errno = saved;
    }
};

static inline void od_observe(int fd) {
    static thread_local OdFences samples;
    samples.observe(fd);
}
