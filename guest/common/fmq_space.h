#pragma once

#include <cerrno>
#include <climits>
#include <cstdint>
#include <linux/futex.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace fmq_space {
// ISensors.EVENT_QUEUE_FLAG_BITS_EVENTS_READ. Leave the consumer's
// READ_AND_PROCESS bit and the framework's internal wake bits intact.
constexpr uint32_t events_read = 1u << 1;

inline void arm(uint32_t* flags) {
    __atomic_fetch_and(flags, ~events_read, __ATOMIC_ACQ_REL);
}

// Call only after arming and rechecking the queue under the producer lock.
// Changes between the final check and FUTEX_WAIT result in EAGAIN.
inline bool wait(uint32_t* flags) {
    const auto observed = __atomic_load_n(flags, __ATOMIC_ACQUIRE);
    if (observed & events_read) return true;
    return syscall(SYS_futex, flags, FUTEX_WAIT, observed, nullptr, nullptr, 0) == 0 ||
           errno == EINTR || errno == EAGAIN;
}

inline void cancel(uint32_t* flags) {
    __atomic_fetch_or(flags, events_read, __ATOMIC_RELEASE);
    syscall(SYS_futex, flags, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
}
} // namespace fmq_space
