/*
 * opendroid-sensors: Standalone NDK AIDL ISensors/default HAL service (PRD R06 / DEV §5-6)
 *
 * Registers "android.hardware.sensors.ISensors/default" via libbinder_ndk.so and forwards real
 * host Gyroscope & Accelerometer events from OpenDroid's HardwareBridgeServer (BridgeWireProtocol v1)
 * directly into Android SensorService's SynchronizedReadWrite Event FMQ.
 *
 * - Opens a MOTION_SENSORS host bridge session ONLY when at least one guest sensor is active.
 * - Immediately closes the host bridge session when all sensors are deactivated (zero idle drain).
 * - Never fabricates fake sensor values when host sharing is OFF, denied, or background-paused.
 */
#include "../../common/bridge_client.h"

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <climits>
#include <csignal>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <linux/futex.h>
#include <mutex>
#include <poll.h>
#include <string>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "opendroid-sensors", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "opendroid-sensors", __VA_ARGS__)

namespace {

constexpr const char* kIsensorsDesc = "android.hardware.sensors.ISensors";
constexpr const char* kIsensorsHash = "c38c6b75e592ba5a6400b6348ad7f27db3064410";
constexpr int32_t kIsensorsVersion = 1;

enum IsensorsTx : transaction_code_t {
    TX_ACTIVATE = 1,
    TX_BATCH = 2,
    TX_CONFIG_DIRECT = 3,
    TX_FLUSH = 4,
    TX_GET_SENSORS_LIST = 5,
    TX_INITIALIZE = 6,
    TX_INJECT_SENSOR_DATA = 7,
    TX_REGISTER_DIRECT = 8,
    TX_SET_OP_MODE = 9,
    TX_UNREGISTER_DIRECT = 10,
};

struct SensorDef {
    int32_t handle;
    const char* name;
    int32_t type;
    const char* type_str;
    float max_range;
    float resolution;
    float power;
    int32_t min_delay_us;
    int32_t max_delay_us;
};

constexpr SensorDef kSensors[] = {
    {1, "OpenDroid Accelerometer", 1, "android.sensor.accelerometer", 39.2266f, 0.00957f, 0.2f, 20000, 200000},
    {4, "OpenDroid Gyroscope", 4, "android.sensor.gyroscope", 34.9066f, 0.00106f, 0.5f, 20000, 200000},
};

void* binder_ndk_handle() {
    static void* h = dlopen("libbinder_ndk.so", RTLD_NOW | RTLD_GLOBAL);
    return h;
}

binder_status_t add_service(AIBinder* binder, const char* instance) {
    using Fn = binder_status_t (*)(AIBinder*, const char*);
    static auto fn = reinterpret_cast<Fn>(dlsym(binder_ndk_handle(), "AServiceManager_addService"));
    return fn ? fn(binder, instance) : STATUS_UNKNOWN_ERROR;
}

void mark_vintf_stability(AIBinder* binder) {
    using Fn = void (*)(AIBinder*);
    static auto fn = reinterpret_cast<Fn>(dlsym(binder_ndk_handle(), "AIBinder_markVintfStability"));
    if (fn) fn(binder);
}

void start_thread_pool(uint32_t max_threads = 4) {
    using SetFn = void (*)(uint32_t);
    using StartFn = void (*)(void);
    auto set_fn = reinterpret_cast<SetFn>(dlsym(binder_ndk_handle(), "ABinderProcess_setThreadPoolMaxThreadCount"));
    auto start_fn = reinterpret_cast<StartFn>(dlsym(binder_ndk_handle(), "ABinderProcess_startThreadPool"));
    if (set_fn) set_fn(max_threads);
    if (start_fn) start_fn();
}

void join_thread_pool() {
    using JoinFn = void (*)(void);
    auto join_fn = reinterpret_cast<JoinFn>(dlsym(binder_ndk_handle(), "ABinderProcess_joinThreadPool"));
    if (join_fn) join_fn();
}

binder_status_t write_ok(AParcel* out) {
    return AParcel_writeInt32(out, 0);
}

binder_status_t write_unsupported(AParcel* out) {
    binder_status_t st = AParcel_writeInt32(out, -7);
    if (st != STATUS_OK) return st;
    return AParcel_writeString(out, "unsupported", 11);
}

binder_status_t write_str(AParcel* out, const std::string& s) {
    return AParcel_writeString(out, s.c_str(), static_cast<int32_t>(s.size()));
}

template <typename Fn>
binder_status_t write_parcelable(AParcel* p, Fn&& fn) {
    const int32_t start = AParcel_getDataPosition(p);
    binder_status_t st = AParcel_writeInt32(p, 0);
    if (st != STATUS_OK) return st;
    st = fn(p);
    if (st != STATUS_OK) return st;
    const int32_t end = AParcel_getDataPosition(p);
    st = AParcel_setDataPosition(p, start);
    if (st != STATUS_OK) return st;
    st = AParcel_writeInt32(p, end - start);
    if (st != STATUS_OK) return st;
    return AParcel_setDataPosition(p, end);
}

struct Grantor {
    int32_t fd_index = 0;
    int32_t offset = 0;
    int64_t extent = 0;
};

struct MqMapped {
    uint8_t* read_ptr = nullptr;
    uint8_t* write_ptr = nullptr;
    uint8_t* ring = nullptr;
    uint8_t* event_flag = nullptr;
    size_t ring_bytes = 0;
    size_t quantum = 0;
    struct MapRegion {
        void* base;
        size_t len;
    };
    std::vector<MapRegion> regions;
};

struct SensorsState {
    std::mutex fmq_mu;
    MqMapped event_mq;
    AIBinder* callback = nullptr;
    std::atomic<bool> accel_on{false};
    std::atomic<bool> gyro_on{false};
    std::atomic<int> requested_rate_hz{50};
    std::atomic<bool> rate_dirty{false};
    std::atomic<bool> alive{true};
    std::thread worker;
};

SensorsState g_st;

int64_t guest_boottime_ns() {
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

void unmap_mq(MqMapped& mq) {
    for (const auto& r : mq.regions) {
        if (r.base && r.base != MAP_FAILED) munmap(r.base, r.len);
    }
    mq.regions.clear();
    mq.read_ptr = mq.write_ptr = mq.ring = mq.event_flag = nullptr;
    mq.ring_bytes = 0;
    mq.quantum = 0;
}

bool read_mq_descriptor(const AParcel* in, MqMapped* out_mq) {
    int32_t mq_nn = 0;
    if (AParcel_readInt32(in, &mq_nn) != STATUS_OK || !mq_nn) return false;
    const int32_t start = AParcel_getDataPosition(in);
    int32_t psize = 0;
    if (AParcel_readInt32(in, &psize) != STATUS_OK || psize < 4) return false;

    int32_t n_grantors = 0;
    if (AParcel_readInt32(in, &n_grantors) != STATUS_OK || n_grantors < 3 || n_grantors > 16) {
        AParcel_setDataPosition(in, start + psize);
        return false;
    }
    std::vector<Grantor> grantors(static_cast<size_t>(n_grantors));
    for (int32_t i = 0; i < n_grantors; ++i) {
        int32_t g_nn = 0;
        if (AParcel_readInt32(in, &g_nn) != STATUS_OK || !g_nn) {
            AParcel_setDataPosition(in, start + psize);
            return false;
        }
        const int32_t gstart = AParcel_getDataPosition(in);
        int32_t gs = 0;
        if (AParcel_readInt32(in, &gs) != STATUS_OK || gs < 16) {
            AParcel_setDataPosition(in, start + psize);
            return false;
        }
        AParcel_readInt32(in, &grantors[i].fd_index);
        AParcel_readInt32(in, &grantors[i].offset);
        AParcel_readInt64(in, &grantors[i].extent);
        AParcel_setDataPosition(in, gstart + gs);
    }

    int32_t nh_nn = 0;
    if (AParcel_readInt32(in, &nh_nn) != STATUS_OK || !nh_nn) {
        AParcel_setDataPosition(in, start + psize);
        return false;
    }
    const int32_t nh_start = AParcel_getDataPosition(in);
    int32_t nh_size = 0;
    if (AParcel_readInt32(in, &nh_size) != STATUS_OK || nh_size < 8) {
        AParcel_setDataPosition(in, start + psize);
        return false;
    }
    int32_t n_fds = 0;
    std::vector<int> fds;
    if (AParcel_readInt32(in, &n_fds) == STATUS_OK && n_fds > 0 && n_fds <= 16) {
        for (int32_t i = 0; i < n_fds; ++i) {
            int fd = -1;
            if (AParcel_readParcelFileDescriptor(in, &fd) == STATUS_OK) {
                fds.push_back(fd);
            } else {
                fds.push_back(-1);
            }
        }
    }
    AParcel_setDataPosition(in, nh_start + nh_size);

    int32_t quantum = 0;
    int32_t flags = 0;
    AParcel_readInt32(in, &quantum);
    AParcel_readInt32(in, &flags);
    AParcel_setDataPosition(in, start + psize);

    if (!out_mq) {
        for (int fd : fds) {
            if (fd >= 0) close(fd);
        }
        return true;
    }

    unmap_mq(*out_mq);
    out_mq->quantum = static_cast<size_t>(quantum);

    auto map_grantor = [&](const Grantor& g) -> uint8_t* {
        if (g.fd_index < 0 || static_cast<size_t>(g.fd_index) >= fds.size()) return nullptr;
        const int fd = fds[static_cast<size_t>(g.fd_index)];
        if (fd < 0 || g.extent <= 0) return nullptr;
        const long page = sysconf(_SC_PAGESIZE);
        const off_t pgoff = static_cast<off_t>(g.offset) & ~(page - 1);
        const size_t delta = static_cast<size_t>(g.offset - pgoff);
        const size_t len = delta + static_cast<size_t>(g.extent);
        void* p = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, pgoff);
        if (p == MAP_FAILED) return nullptr;
        out_mq->regions.push_back({p, len});
        return static_cast<uint8_t*>(p) + delta;
    };

    out_mq->read_ptr = map_grantor(grantors[0]);
    out_mq->write_ptr = map_grantor(grantors[1]);
    out_mq->ring = map_grantor(grantors[2]);
    out_mq->ring_bytes = static_cast<size_t>(grantors[2].extent);
    if (n_grantors >= 4) {
        out_mq->event_flag = map_grantor(grantors[3]);
    }
    for (int fd : fds) {
        if (fd >= 0) close(fd);
    }

    const bool ok = out_mq->read_ptr && out_mq->write_ptr && out_mq->ring &&
                    out_mq->quantum >= 40 && out_mq->ring_bytes >= out_mq->quantum;
    if (!ok) {
        unmap_mq(*out_mq);
        return false;
    }
    ALOGI("Initialized Event FMQ: quantum=%zu ring_bytes=%zu has_ef=%d",
          out_mq->quantum, out_mq->ring_bytes, out_mq->event_flag != nullptr);
    return true;
}

void push_event_locked(int64_t ts_ns, int32_t handle, int32_t type, float x, float y, float z,
                       uint8_t accuracy, uint8_t tag, uint32_t meta_what) {
    MqMapped& mq = g_st.event_mq;
    if (!mq.ring || !mq.read_ptr || !mq.write_ptr || mq.quantum == 0) return;

    const uint64_t rd = __atomic_load_n(reinterpret_cast<uint64_t*>(mq.read_ptr), __ATOMIC_ACQUIRE);
    const uint64_t wr = __atomic_load_n(reinterpret_cast<uint64_t*>(mq.write_ptr), __ATOMIC_RELAXED);
    const size_t slots = mq.ring_bytes / mq.quantum;
    if (slots == 0) return;
    if (wr >= rd && (wr - rd) / mq.quantum >= slots) return; // bounded drop-new when full

    const size_t byte_off = static_cast<size_t>(wr % mq.ring_bytes);
    uint8_t* dst = mq.ring + byte_off;
    std::memset(dst, 0, mq.quantum);

    // aidl::android::hardware::sensors::Event layout (Android 13+):
    // +0x00 int64 timestamp, +0x08 int32 sensorHandle, +0x0c int32 type, +0x10 EventPayload (tag +0x00, data +0x08)
    std::memcpy(dst + 0x00, &ts_ns, sizeof(ts_ns));
    std::memcpy(dst + 0x08, &handle, sizeof(handle));
    std::memcpy(dst + 0x0c, &type, sizeof(type));
    dst[0x10] = tag;
    if (tag == 0) {
        std::memcpy(dst + 0x18, &x, 4);
        std::memcpy(dst + 0x1c, &y, 4);
        std::memcpy(dst + 0x20, &z, 4);
        dst[0x24] = accuracy;
    } else if (tag == 3) {
        std::memcpy(dst + 0x18, &meta_what, 4);
    }

    __atomic_store_n(reinterpret_cast<uint64_t*>(mq.write_ptr), wr + mq.quantum, __ATOMIC_RELEASE);
    if (mq.event_flag) {
        __atomic_fetch_or(reinterpret_cast<uint32_t*>(mq.event_flag), 1u, __ATOMIC_RELEASE);
        syscall(__NR_futex, mq.event_flag, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
    }
}

void send_close_and_close_fd(int& fd, const std::string& run_id, const std::string& session_id) {
    if (fd >= 0) {
        if (!run_id.empty() && !session_id.empty()) {
            char msg[512];
            int n = snprintf(
                msg, sizeof(msg),
                "{\"version\":1,\"type\":\"CLOSE\",\"runId\":\"%s\",\"sessionId\":\"%s\",\"channel\":\"MOTION_SENSORS\"}\n",
                run_id.c_str(), session_id.c_str());
            if (n > 0 && static_cast<size_t>(n) < sizeof(msg)) {
                (void)od_write_all(fd, msg, static_cast<size_t>(n));
            }
        }
        close(fd);
        fd = -1;
    }
}

void sensors_worker_loop() {
    int fd = -1;
    std::string active_run_id;
    std::string active_session_id;
    std::string rx_buf;
    rx_buf.reserve(4096);
    int64_t host_ts_offset_ns = 0;
    bool has_ts_offset = false;
    int64_t last_pushed_ts_ns = 0;

    while (g_st.alive.load()) {
        const bool any_on = g_st.accel_on.load() || g_st.gyro_on.load();
        if (!any_on) {
            if (fd >= 0) {
                ALOGI("All sensors deactivated; closing host MOTION_SENSORS session %s", active_session_id.c_str());
                send_close_and_close_fd(fd, active_run_id, active_session_id);
                active_run_id.clear();
                active_session_id.clear();
                rx_buf.clear();
                has_ts_offset = false;
            }
            usleep(50000);
            continue;
        }

        if (fd < 0) {
            opendroid_bridge_desc_t desc;
            if (!od_read_bridge_descriptor(&desc)) {
                usleep(400000);
                continue;
            }
            int s = od_connect_loopback(desc.port, 5, 3);
            if (s < 0) {
                usleep(400000);
                continue;
            }
            const int rate_hz = std::max(5, std::min(50, g_st.requested_rate_hz.load()));
            g_st.rate_dirty = false;
            char open_msg[512];
            int n = snprintf(
                open_msg, sizeof(open_msg),
                "{\"version\":1,\"type\":\"OPEN\",\"runId\":\"%s\",\"channel\":\"MOTION_SENSORS\",\"requestedRateHz\":%d}\n",
                desc.run_id, rate_hz);
            if (n <= 0 || static_cast<size_t>(n) >= sizeof(open_msg) || !od_write_all(s, open_msg, static_cast<size_t>(n))) {
                close(s);
                usleep(400000);
                continue;
            }
            char ack[2048];
            ssize_t an = od_read_line(s, ack, sizeof(ack));
            bool ok = false;
            char sess[128] = {0};
            if (an <= 0 || !od_json_extract_bool(ack, "ok", &ok) || !ok ||
                !od_json_extract_string(ack, "sessionId", sess, sizeof(sess)) || sess[0] == '\0') {
                close(s);
                // Host toggle may be OFF or paused; back off quietly without fabricating data.
                usleep(500000);
                continue;
            }
            fd = s;
            active_run_id = desc.run_id;
            active_session_id = sess;
            rx_buf.clear();
            has_ts_offset = false;
            ALOGI("Opened host MOTION_SENSORS session=%s rateHz=%d", active_session_id.c_str(), rate_hz);
        }

        if (g_st.rate_dirty.exchange(false)) {
            // Re-open cleanly on next iteration if guest changed sampling rate significantly.
            send_close_and_close_fd(fd, active_run_id, active_session_id);
            active_run_id.clear();
            active_session_id.clear();
            rx_buf.clear();
            continue;
        }

        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, 100);
        if (pr < 0) {
            if (errno == EINTR) continue;
            send_close_and_close_fd(fd, active_run_id, active_session_id);
            active_run_id.clear();
            active_session_id.clear();
            continue;
        }
        if (pr == 0) continue;

        char chunk[2048];
        ssize_t r = recv(fd, chunk, sizeof(chunk), 0);
        if (r <= 0) {
            ALOGI("Host MOTION_SENSORS bridge closed (revoked or stopped)");
            close(fd);
            fd = -1;
            active_run_id.clear();
            active_session_id.clear();
            rx_buf.clear();
            usleep(300000);
            continue;
        }
        rx_buf.append(chunk, static_cast<size_t>(r));
        if (rx_buf.size() > 65536) {
            rx_buf.clear();
            continue;
        }

        size_t nl = 0;
        while ((nl = rx_buf.find('\n')) != std::string::npos) {
            std::string line = rx_buf.substr(0, nl);
            rx_buf.erase(0, nl + 1);
            if (line.empty()) continue;

            char type[32] = {0};
            if (!od_json_extract_string(line.c_str(), "type", type, sizeof(type))) continue;
            if (strcmp(type, "MOTION") != 0) continue;

            char sensor_kind[32] = {0};
            if (!od_json_extract_string(line.c_str(), "sensor", sensor_kind, sizeof(sensor_kind))) continue;

            const bool is_accel = strcmp(sensor_kind, "ACCELEROMETER") == 0;
            const bool is_gyro = strcmp(sensor_kind, "GYROSCOPE") == 0;
            if ((is_accel && !g_st.accel_on.load()) || (is_gyro && !g_st.gyro_on.load()) || (!is_accel && !is_gyro)) {
                continue;
            }

            double dx = 0.0, dy = 0.0, dz = 0.0;
            int64_t acc = 3;
            int64_t host_ts = 0;
            if (!od_json_extract_double(line.c_str(), "x", &dx) ||
                !od_json_extract_double(line.c_str(), "y", &dy) ||
                !od_json_extract_double(line.c_str(), "z", &dz)) {
                continue;
            }
            (void)od_json_extract_int64(line.c_str(), "accuracy", &acc);
            (void)od_json_extract_int64(line.c_str(), "timestampNs", &host_ts);

            const int64_t now_ns = guest_boottime_ns();
            int64_t mapped_ts = now_ns;
            if (host_ts > 0) {
                if (!has_ts_offset) {
                    host_ts_offset_ns = now_ns - host_ts;
                    has_ts_offset = true;
                }
                mapped_ts = host_ts + host_ts_offset_ns;
                if (mapped_ts < now_ns - 2000000000LL || mapped_ts > now_ns + 2000000000LL) {
                    host_ts_offset_ns = now_ns - host_ts;
                    mapped_ts = now_ns;
                }
            }
            if (mapped_ts <= last_pushed_ts_ns) {
                mapped_ts = last_pushed_ts_ns + 1;
            }
            last_pushed_ts_ns = mapped_ts;

            const uint8_t acc_u8 = static_cast<uint8_t>(std::max<int64_t>(0, std::min<int64_t>(3, acc)));
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            if (is_accel) {
                push_event_locked(mapped_ts, 1, 1, static_cast<float>(dx), static_cast<float>(dy), static_cast<float>(dz), acc_u8, 0, 0);
            } else {
                push_event_locked(mapped_ts, 4, 4, static_cast<float>(dx), static_cast<float>(dy), static_cast<float>(dz), acc_u8, 0, 0);
            }
        }
    }

    send_close_and_close_fd(fd, active_run_id, active_session_id);
}

void* sensors_on_create(void* args) { return args; }
void sensors_on_destroy(void*) {}

binder_status_t sensors_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    if (code == FIRST_CALL_TRANSACTION + 16777214) { // getInterfaceVersion
        binder_status_t st = write_ok(out);
        if (st == STATUS_OK) st = AParcel_writeInt32(out, kIsensorsVersion);
        return st;
    }
    if (code == FIRST_CALL_TRANSACTION + 16777213) { // getInterfaceHash
        binder_status_t st = write_ok(out);
        if (st == STATUS_OK) st = write_str(out, kIsensorsHash);
        return st;
    }

    switch (code) {
        case TX_GET_SENSORS_LIST: {
            binder_status_t st = write_ok(out);
            constexpr int32_t kN = static_cast<int32_t>(sizeof(kSensors) / sizeof(kSensors[0]));
            if (st == STATUS_OK) st = AParcel_writeInt32(out, kN);
            for (int32_t i = 0; i < kN && st == STATUS_OK; ++i) {
                const auto& s = kSensors[i];
                st = AParcel_writeInt32(out, 1);
                if (st != STATUS_OK) break;
                st = write_parcelable(out, [&s](AParcel* p) {
                    binder_status_t r = AParcel_writeInt32(p, s.handle);
                    if (r == STATUS_OK) r = write_str(p, s.name);
                    if (r == STATUS_OK) r = write_str(p, "OpenDroid");
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 1);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.type);
                    if (r == STATUS_OK) r = write_str(p, s.type_str);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.max_range);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.resolution);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.power);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.min_delay_us);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                    if (r == STATUS_OK) r = write_str(p, "");
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.max_delay_us);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0); // CONTINUOUS_MODE
                    return r;
                });
            }
            return st;
        }
        case TX_INITIALIZE: {
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            if (!read_mq_descriptor(in, &g_st.event_mq)) {
                return write_unsupported(out);
            }
            (void)read_mq_descriptor(in, nullptr); // wakeLockDesc
            AIBinder* cb = nullptr;
            if (AParcel_readStrongBinder(in, &cb) == STATUS_OK && cb) {
                if (g_st.callback) AIBinder_decStrong(g_st.callback);
                g_st.callback = cb;
            }
            return write_ok(out);
        }
        case TX_ACTIVATE: {
            int32_t handle = 0;
            bool enabled = false;
            AParcel_readInt32(in, &handle);
            AParcel_readBool(in, &enabled);
            if (handle == 1) g_st.accel_on = enabled;
            else if (handle == 4) g_st.gyro_on = enabled;
            return write_ok(out);
        }
        case TX_BATCH: {
            int32_t handle = 0;
            int64_t period_ns = 20000000;
            AParcel_readInt32(in, &handle);
            AParcel_readInt64(in, &period_ns);
            if (period_ns > 0) {
                const int hz = std::max(5, std::min(50, static_cast<int>(1000000000LL / period_ns)));
                if (hz != g_st.requested_rate_hz.exchange(hz)) {
                    g_st.rate_dirty = true;
                }
            }
            return write_ok(out);
        }
        case TX_FLUSH: {
            int32_t handle = 0;
            AParcel_readInt32(in, &handle);
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            push_event_locked(guest_boottime_ns(), handle, 0 /* SENSOR_TYPE_META_DATA */, 0, 0, 0, 0, 3, 1 /* META_DATA_FLUSH_COMPLETE */);
            return write_ok(out);
        }
        case TX_CONFIG_DIRECT:
        case TX_REGISTER_DIRECT: {
            binder_status_t st = write_ok(out);
            if (st == STATUS_OK) st = AParcel_writeInt32(out, -1);
            return st;
        }
        case TX_SET_OP_MODE:
        case TX_INJECT_SENSOR_DATA:
        case TX_UNREGISTER_DIRECT:
            return write_ok(out);
        default:
            return write_unsupported(out);
    }
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    start_thread_pool(4);

    AIBinder_Class* cls = AIBinder_Class_define(kIsensorsDesc, sensors_on_create, sensors_on_destroy, sensors_on_transact);
    if (!cls) return 1;
    AIBinder* binder = AIBinder_new(cls, &g_st);
    mark_vintf_stability(binder);
    binder_status_t st = add_service(binder, "android.hardware.sensors.ISensors/default");
    ALOGI("AServiceManager_addService(android.hardware.sensors.ISensors/default) -> %d", st);
    AIBinder_decStrong(binder);

    g_st.worker = std::thread(sensors_worker_loop);
    join_thread_pool();
    g_st.alive = false;
    if (g_st.worker.joinable()) g_st.worker.join();
    return 0;
}
