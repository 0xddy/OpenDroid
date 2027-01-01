// Used only in a disposable diagnostic build. Files are read after disarming.
#pragma once
#include <stdint.h>
#if defined(__ANDROID__)
#include <errno.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define OD_BYTES (64u << 20)
#ifdef OD_GUEST
#define OD_PATH "/data/local/tmp/od-frame-v1.bin"
#else
#define OD_PATH "/data/user/0/io.opendroid.app/files/od-frame-v1.bin"
#endif

struct od_event {
    uint64_t t, a, b, c;
    uint32_t tid, pid, kind, committed;
};
struct od_log {
    uint32_t enabled, cursor, reserved[14];
    struct od_event events[(OD_BYTES - 64) / sizeof(struct od_event)];
};

static inline uint64_t od_clock(clockid_t clock_id) {
    struct timespec ts;
    clock_gettime(clock_id, &ts);
    return (uint64_t)ts.tv_sec * 1000000000u + ts.tv_nsec;
}

static inline struct od_log* od_map(void) {
    static struct od_log* slot;
    struct od_log* p = __atomic_load_n(&slot, __ATOMIC_ACQUIRE);
    if (!p) {
        int saved = errno;
        int flags = O_RDWR | O_CLOEXEC | O_NOFOLLOW;
        int fd = open(OD_PATH, flags | O_CREAT | O_EXCL, 0600);
        int created = fd >= 0;
        if (!created && errno == EEXIST) fd = open(OD_PATH, flags);
        void* addr = MAP_FAILED;
        if (fd >= 0) {
            struct stat s;
            if (!fstat(fd, &s) && S_ISREG(s.st_mode) && s.st_nlink == 1 &&
                (s.st_size == OD_BYTES || (created && !s.st_size && !ftruncate(fd, OD_BYTES)))) {
                addr = mmap(NULL, OD_BYTES, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            }
            close(fd);
        }
        if (__atomic_compare_exchange_n(&slot, &p, (struct od_log*)addr, 0,
                                        __ATOMIC_RELEASE, __ATOMIC_ACQUIRE)) {
            p = (struct od_log*)addr;
        } else if (addr != MAP_FAILED) {
            munmap(addr, OD_BYTES);
        }
        errno = saved;
    }
    return p == MAP_FAILED ? NULL : p;
}

static inline uint64_t od_rec(unsigned kind, uint64_t a, uint64_t b, uint64_t c) {
    struct od_log* p = od_map();
    if (!p || (kind != 1 && !__atomic_load_n(&p->enabled, __ATOMIC_RELAXED))) return 0;
    uint64_t t = od_clock(CLOCK_MONOTONIC);
    uint32_t i = __atomic_fetch_add(&p->cursor, 1u, __ATOMIC_RELAXED);
    if (i >= sizeof(p->events) / sizeof(p->events[0])) return 0;
    struct od_event* e = &p->events[i];
    e->t = t;
    e->a = a;
    e->b = b;
    e->c = c;
    e->tid = (uint32_t)gettid();
    e->pid = (uint32_t)getpid();
    e->kind = kind;
    __atomic_store_n(&e->committed, i + 1, __ATOMIC_RELEASE);
    return t;
}

#ifdef __cplusplus
struct OdSpan {
    uint64_t start;
    unsigned kind;
    uint64_t arg;
    OdSpan(unsigned k, uint64_t a) : start(od_clock(CLOCK_MONOTONIC)), kind(k), arg(a) {}
    ~OdSpan() { od_rec(kind, start, arg, 0); }
};
#endif
#else
#define od_rec(...) ((void)0)
#endif
