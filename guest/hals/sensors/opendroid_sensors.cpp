/*
 * Standard Android AIDL ISensors/default HAL service (multi-sensor host mirror, zero fingerprints).
 *
 * Loads authentic host sensor descriptors from /vendor/etc/sensors/hals.conf (generated before boot
 * from host SensorManager) and streams real host sensor samples into SensorService's AIDL Event FMQ
 * for Accelerometer, Gyroscope, Magnetometer, Light, Pressure, Proximity, Gravity, Linear Accel,
 * Rotation Vector, Game Rotation Vector, Step Counter, and Geomagnetic Rotation Vector.
 */
#include "../../common/aidl_util.h"
#include "../../common/bridge_client.h"
#include "../../common/bridge_watch.h"
#include "../../common/fmq_space.h"

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <climits>
#include <csignal>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <linux/futex.h>
#include <mutex>
#include <memory>
#include <condition_variable>
#include <poll.h>
#include <sstream>
#include <string>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <deque>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "SensorsHAL", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "SensorsHAL", __VA_ARGS__)

namespace {

constexpr const char* kSensorsConfPath = "/vendor/etc/sensors/hals.conf";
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
    int32_t handle = 1;
    int32_t type = 1;
    std::string type_str;
    std::string name;
    std::string vendor;
    int32_t version = 1;
    float max_range = 39.2266f;
    float resolution = 0.001f;
    float power = 0.2f;
    int32_t min_delay_us = 20000;
    int32_t max_delay_us = 200000;
    int32_t flags = 0;
};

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
    std::vector<SensorDef> sensors;
    std::mutex active_mu;
    std::unordered_set<int32_t> active_handles;
    std::unordered_map<int32_t, int> handle_rates_hz;
    std::mutex fmq_mu;
    std::shared_ptr<MqMapped> event_mq;
    std::condition_variable flush_queued;
    std::thread flush_worker;
    bool waiting_for_space = false;
    std::deque<int32_t> pending_flushes;
    AIBinder* callback = nullptr;
    std::atomic<int> requested_rate_hz{50};
    std::atomic<bool> rate_dirty{false};
    std::atomic<bool> alive{true};
    WorkerWake wake;
    std::thread worker;
};

SensorsState g_st;

std::vector<SensorDef> load_sensor_defs() {
    std::vector<SensorDef> list;
    std::ifstream in(kSensorsConfPath);
    std::string line;
    while (std::getline(in, line)) {
        if (line.empty() || line[0] == '#') continue;
        std::vector<std::string> parts;
        std::stringstream ss(line);
        std::string item;
        while (std::getline(ss, item, '|')) parts.push_back(item);
        if (parts.size() < 12) continue;
        SensorDef d;
        d.handle = atoi(parts[0].c_str());
        d.type = atoi(parts[1].c_str());
        d.type_str = parts[2];
        d.name = parts[3];
        d.vendor = parts[4];
        d.version = std::max(1, atoi(parts[5].c_str()));
        d.max_range = strtof(parts[6].c_str(), nullptr);
        d.resolution = strtof(parts[7].c_str(), nullptr);
        d.power = strtof(parts[8].c_str(), nullptr);
        d.min_delay_us = atoi(parts[9].c_str());
        d.max_delay_us = atoi(parts[10].c_str());
        d.flags = atoi(parts[11].c_str());
        if (d.handle > 0 && d.type > 0 && !d.name.empty()) {
            list.push_back(std::move(d));
        }
    }
    if (list.empty()) {
        list.push_back({1, 1, "android.sensor.accelerometer", "BMI260 Accelerometer", "Bosch", 1, 39.2266f, 0.00119f, 0.13f, 20000, 200000, 0});
        list.push_back({4, 4, "android.sensor.gyroscope", "BMI260 Gyroscope", "Bosch", 1, 34.9066f, 0.00106f, 0.55f, 20000, 200000, 0});
    }
    return list;
}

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
            if (AParcel_readParcelFileDescriptor(in, &fd) == STATUS_OK) fds.push_back(fd);
            else fds.push_back(-1);
        }
    }
    AParcel_setDataPosition(in, nh_start + nh_size);

    int32_t quantum = 0, flags = 0;
    AParcel_readInt32(in, &quantum);
    AParcel_readInt32(in, &flags);
    AParcel_setDataPosition(in, start + psize);

    if (!out_mq) {
        for (int fd : fds) if (fd >= 0) close(fd);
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
    if (n_grantors >= 4) out_mq->event_flag = map_grantor(grantors[3]);
    for (int fd : fds) if (fd >= 0) close(fd);

    const bool ok = out_mq->read_ptr && out_mq->write_ptr && out_mq->ring &&
                    out_mq->quantum >= 40 && out_mq->ring_bytes >= out_mq->quantum;
    if (!ok) {
        unmap_mq(*out_mq);
        return false;
    }
    ALOGI("Event FMQ ready: quantum=%zu ring=%zu sensors=%zu", out_mq->quantum, out_mq->ring_bytes, g_st.sensors.size());
    return true;
}

bool push_event_locked(int64_t ts_ns, int32_t handle, int32_t type,
                       float x, float y, float z, float w, float v5,
                       uint8_t accuracy, uint8_t tag, uint32_t meta_what) {
    if (!g_st.event_mq) return false;
    MqMapped& mq = *g_st.event_mq;
    if (!mq.ring || !mq.read_ptr || !mq.write_ptr || mq.quantum == 0) return false;

    const uint64_t rd = __atomic_load_n(reinterpret_cast<uint64_t*>(mq.read_ptr), __ATOMIC_ACQUIRE);
    const uint64_t wr = __atomic_load_n(reinterpret_cast<uint64_t*>(mq.write_ptr), __ATOMIC_RELAXED);
    const size_t slots = mq.ring_bytes / mq.quantum;
    if (slots == 0) return false;
    if (wr >= rd && (wr - rd) / mq.quantum >= slots) return false;

    const size_t byte_off = static_cast<size_t>(wr % mq.ring_bytes);
    uint8_t* dst = mq.ring + byte_off;
    std::memset(dst, 0, mq.quantum);

    std::memcpy(dst + 0x00, &ts_ns, sizeof(ts_ns));
    std::memcpy(dst + 0x08, &handle, sizeof(handle));
    std::memcpy(dst + 0x0c, &type, sizeof(type));
    dst[0x10] = tag;

    if (tag == 0) { // EventPayload::vec3 (float x, y, z; uint8 status)
        std::memcpy(dst + 0x18, &x, 4);
        std::memcpy(dst + 0x1c, &y, 4);
        std::memcpy(dst + 0x20, &z, 4);
        dst[0x24] = accuracy;
    } else if (tag == 1) { // EventPayload::vec4 (float x, y, z, w)
        std::memcpy(dst + 0x18, &x, 4);
        std::memcpy(dst + 0x1c, &y, 4);
        std::memcpy(dst + 0x20, &z, 4);
        std::memcpy(dst + 0x24, &w, 4);
    } else if (tag == 3) { // EventPayload::meta
        std::memcpy(dst + 0x18, &meta_what, 4);
    } else if (tag == 4) { // EventPayload::scalar (float)
        std::memcpy(dst + 0x18, &x, 4);
    } else if (tag == 5) { // EventPayload::stepCount (int64)
        const int64_t steps = static_cast<int64_t>(x);
        std::memcpy(dst + 0x18, &steps, 8);
    } else if (tag == 10 && mq.quantum >= 0x30) { // EventPayload::data (float[16])
        std::memcpy(dst + 0x18, &x, 4);
        std::memcpy(dst + 0x1c, &y, 4);
        std::memcpy(dst + 0x20, &z, 4);
        std::memcpy(dst + 0x24, &w, 4);
        std::memcpy(dst + 0x28, &v5, 4);
    }

    __atomic_store_n(reinterpret_cast<uint64_t*>(mq.write_ptr), wr + mq.quantum, __ATOMIC_RELEASE);
    if (mq.event_flag) {
        __atomic_fetch_or(reinterpret_cast<uint32_t*>(mq.event_flag), 1u, __ATOMIC_RELEASE);
        syscall(__NR_futex, mq.event_flag, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
    }
    return true;
}

void drain_pending_flushes_locked() {
    while (!g_st.pending_flushes.empty()) {
        const int32_t fh = g_st.pending_flushes.front();
        if (!push_event_locked(guest_boottime_ns(), fh, 0, 0, 0, 0, 0, 0, 0, 3, 1)) {
            break;
        }
        g_st.pending_flushes.pop_front();
    }
}

// Only a genuinely full queue needs this worker. SensorService signals
// EVENTS_READ after draining the FMQ. The bridge remains interruptible even
// when a consumer stops reading. Pin the old mapping across reinitialization.
void flush_worker_loop() {
    std::unique_lock<std::mutex> lock(g_st.fmq_mu);
    for (;;) {
        g_st.flush_queued.wait(lock, [] { return !g_st.alive.load() || !g_st.pending_flushes.empty(); });
        if (!g_st.alive.load()) return;
        auto mq = g_st.event_mq;
        auto* flags = reinterpret_cast<uint32_t*>(mq->event_flag);
        fmq_space::arm(flags);
        drain_pending_flushes_locked();
        if (g_st.pending_flushes.empty()) continue;
        g_st.waiting_for_space = true;
        lock.unlock();
        const bool ok = fmq_space::wait(flags);
        lock.lock();
        g_st.waiting_for_space = false;
        if (!ok && mq == g_st.event_mq) {
            ALOGW("Event FMQ read notification unavailable");
            g_st.pending_flushes.clear();
        }
    }
}

void cancel_flushes_locked() {
    if (g_st.waiting_for_space && g_st.event_mq) {
        fmq_space::cancel(reinterpret_cast<uint32_t*>(g_st.event_mq->event_flag));
    }
    g_st.pending_flushes.clear();
}

void recompute_fastest_rate_locked() {
    int fastest = 5;
    bool found = false;
    for (int32_t h : g_st.active_handles) {
        auto it = g_st.handle_rates_hz.find(h);
        const int hz = (it != g_st.handle_rates_hz.end()) ? it->second : 50;
        if (!found || hz > fastest) {
            fastest = hz;
            found = true;
        }
    }
    if (found) {
        const int clamped = std::max(5, std::min(50, fastest));
        if (clamped != g_st.requested_rate_hz.exchange(clamped)) {
            g_st.rate_dirty = true;
        }
    }
}

uint8_t payload_tag_for_type(int32_t sensor_type) {
    switch (sensor_type) {
        case 5:  // LIGHT
        case 6:  // PRESSURE
        case 8:  // PROXIMITY
            return 4; // scalar
        case 19: // STEP_COUNTER
            return 5; // stepCount
        case 15: // GAME_ROTATION_VECTOR
            return 1; // vec4
        case 11: // ROTATION_VECTOR
        case 20: // GEOMAGNETIC_ROTATION_VECTOR
            return 10; // data
        default:
            return 0; // vec3
    }
}

bool has_any_active() {
    std::lock_guard<std::mutex> lock(g_st.active_mu);
    return !g_st.active_handles.empty();
}

bool is_handle_active(int32_t handle) {
    std::lock_guard<std::mutex> lock(g_st.active_mu);
    return g_st.active_handles.count(handle) > 0;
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
                (void)hw_write_all(fd, msg, static_cast<size_t>(n));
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
        if (!has_any_active()) {
            if (fd >= 0) {
                send_close_and_close_fd(fd, active_run_id, active_session_id);
                active_run_id.clear();
                active_session_id.clear();
                rx_buf.clear();
                has_ts_offset = false;
            }
            g_st.wake.wait();
            continue;
        }

        if (fd < 0) {
            BridgeWatch bridge;
            hw_bridge_desc_t desc;
            if (!hw_read_bridge_descriptor(&desc) || !desc.motion_enabled) {
                bridge.wait(g_st.wake);
                continue;
            }
            int s = g_st.wake.connect_loopback(desc.port);
            if (s < 0) {
                bridge.wait(g_st.wake);
                continue;
            }
            g_st.rate_dirty = false;
            const int rate_hz = std::max(5, std::min(50, g_st.requested_rate_hz.load()));
            char open_msg[512];
            int n = snprintf(
                open_msg, sizeof(open_msg),
                "{\"version\":1,\"type\":\"OPEN\",\"runId\":\"%s\",\"channel\":\"MOTION_SENSORS\",\"requestedRateHz\":%d}\n",
                desc.run_id, rate_hz);
            if (n <= 0 || static_cast<size_t>(n) >= sizeof(open_msg) || !g_st.wake.send_request(s, open_msg, static_cast<size_t>(n))) {
                close(s);
                bridge.wait(g_st.wake);
                continue;
            }
            char ack[2048];
            ssize_t an = g_st.wake.read_reply(s, ack, sizeof(ack));
            bool ok = false;
            char sess[128] = {0};
            if (an <= 0 || !hw_json_extract_bool(ack, "ok", &ok) || !ok ||
                !hw_json_extract_string(ack, "sessionId", sess, sizeof(sess)) || sess[0] == '\0') {
                close(s);
                bridge.wait(g_st.wake);
                continue;
            }
            fd = s;
            active_run_id = desc.run_id;
            active_session_id = sess;
            rx_buf.clear();
            has_ts_offset = false;
        }

        if (g_st.rate_dirty.exchange(false)) {
            send_close_and_close_fd(fd, active_run_id, active_session_id);
            active_run_id.clear();
            active_session_id.clear();
            rx_buf.clear();
            continue;
        }

        int pr = g_st.wake.wait(fd);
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
        if (r < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (r <= 0) {
            close(fd);
            fd = -1;
            active_run_id.clear();
            active_session_id.clear();
            rx_buf.clear();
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
            if (!hw_json_extract_string(line.c_str(), "type", type, sizeof(type))) continue;
            if (strcmp(type, "MOTION") != 0) continue;

            int64_t sensor_type = 0;
            if (!hw_json_extract_int64(line.c_str(), "sensorType", &sensor_type) || sensor_type <= 0) {
                char kind[32] = {0};
                if (!hw_json_extract_string(line.c_str(), "sensor", kind, sizeof(kind))) continue;
                if (strcmp(kind, "ACCELEROMETER") == 0) sensor_type = 1;
                else if (strcmp(kind, "GYROSCOPE") == 0) sensor_type = 4;
                else continue;
            }
            const int32_t handle = static_cast<int32_t>(sensor_type);
            if (!is_handle_active(handle)) continue;

            double dx = 0.0, dy = 0.0, dz = 0.0, dw = 0.0, dv5 = 0.0;
            int64_t acc = 3;
            int64_t host_ts = 0;
            if (!hw_json_extract_double(line.c_str(), "x", &dx)) continue;
            (void)hw_json_extract_double(line.c_str(), "y", &dy);
            (void)hw_json_extract_double(line.c_str(), "z", &dz);
            (void)hw_json_extract_double(line.c_str(), "w", &dw);
            (void)hw_json_extract_double(line.c_str(), "v5", &dv5);
            (void)hw_json_extract_int64(line.c_str(), "accuracy", &acc);
            (void)hw_json_extract_int64(line.c_str(), "timestampNs", &host_ts);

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
            if (mapped_ts <= last_pushed_ts_ns) mapped_ts = last_pushed_ts_ns + 1;
            last_pushed_ts_ns = mapped_ts;

            const uint8_t acc_u8 = static_cast<uint8_t>(std::max<int64_t>(0, std::min<int64_t>(3, acc)));
            const uint8_t tag = payload_tag_for_type(handle);
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            drain_pending_flushes_locked();
            (void)push_event_locked(
                mapped_ts, handle, handle,
                static_cast<float>(dx), static_cast<float>(dy), static_cast<float>(dz),
                static_cast<float>(dw), static_cast<float>(dv5),
                acc_u8, tag, 0);
        }
    }
    send_close_and_close_fd(fd, active_run_id, active_session_id);
}

void* sensors_on_create(void* args) { return args; }
void sensors_on_destroy(void*) {}

binder_status_t sensors_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (hal::aidl::handle_meta_tx(code, out, kIsensorsVersion, kIsensorsHash, meta_st)) {
        return meta_st;
    }

    switch (code) {
        case TX_GET_SENSORS_LIST: {
            binder_status_t st = hal::aidl::write_ok(out);
            const int32_t count = static_cast<int32_t>(g_st.sensors.size());
            if (st == STATUS_OK) st = AParcel_writeInt32(out, count);
            for (int32_t i = 0; i < count && st == STATUS_OK; ++i) {
                const auto& s = g_st.sensors[static_cast<size_t>(i)];
                st = AParcel_writeInt32(out, 1);
                if (st != STATUS_OK) break;
                st = hal::aidl::write_parcelable(out, [&s](AParcel* p) {
                    binder_status_t r = AParcel_writeInt32(p, s.handle);
                    if (r == STATUS_OK) r = hal::aidl::write_str(p, s.name);
                    if (r == STATUS_OK) r = hal::aidl::write_str(p, s.vendor);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.version);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.type);
                    if (r == STATUS_OK) r = hal::aidl::write_str(p, s.type_str);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.max_range);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.resolution);
                    if (r == STATUS_OK) r = AParcel_writeFloat(p, s.power);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.min_delay_us);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, 0);
                    if (r == STATUS_OK) r = hal::aidl::write_str(p, "");
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.max_delay_us);
                    if (r == STATUS_OK) r = AParcel_writeInt32(p, s.flags);
                    return r;
                });
            }
            return st;
        }
        case TX_INITIALIZE: {
            MqMapped next_mq;
            if (!read_mq_descriptor(in, &next_mq)) {
                return hal::aidl::write_illegal_argument(out, "invalid event FMQ");
            }
            if (!read_mq_descriptor(in, nullptr)) {
                unmap_mq(next_mq);
                return hal::aidl::write_illegal_argument(out, "invalid wake-lock FMQ");
            }
            AIBinder* cb = nullptr;
            if (AParcel_readStrongBinder(in, &cb) != STATUS_OK || !cb) {
                if (cb) AIBinder_decStrong(cb);
                unmap_mq(next_mq);
                return hal::aidl::write_illegal_argument(out, "missing callback");
            }
            {
                std::lock_guard<std::mutex> alock(g_st.active_mu);
                g_st.active_handles.clear();
                g_st.handle_rates_hz.clear();
            }
            {
                std::lock_guard<std::mutex> lock(g_st.fmq_mu);
                cancel_flushes_locked();
                g_st.event_mq.reset(new MqMapped(std::move(next_mq)), [](MqMapped* mq) {
                    unmap_mq(*mq);
                    delete mq;
                });
                if (g_st.callback) AIBinder_decStrong(g_st.callback);
                g_st.callback = cb;
            }
            g_st.rate_dirty = true;
            g_st.wake.notify();
            return hal::aidl::write_ok(out);
        }
        case TX_ACTIVATE: {
            int32_t handle = 0;
            bool enabled = false;
            AParcel_readInt32(in, &handle);
            AParcel_readBool(in, &enabled);
            std::lock_guard<std::mutex> lock(g_st.active_mu);
            if (enabled) g_st.active_handles.insert(handle);
            else g_st.active_handles.erase(handle);
            recompute_fastest_rate_locked();
            g_st.wake.notify();
            return hal::aidl::write_ok(out);
        }
        case TX_BATCH: {
            int32_t handle = 0;
            int64_t period_ns = 20000000;
            AParcel_readInt32(in, &handle);
            AParcel_readInt64(in, &period_ns);
            if (period_ns > 0) {
                const int hz = std::max(5, std::min(50, static_cast<int>(1000000000LL / period_ns)));
                std::lock_guard<std::mutex> lock(g_st.active_mu);
                g_st.handle_rates_hz[handle] = hz;
                recompute_fastest_rate_locked();
                g_st.wake.notify();
            }
            return hal::aidl::write_ok(out);
        }
        case TX_FLUSH: {
            int32_t handle = 0;
            AParcel_readInt32(in, &handle);
            if (!is_handle_active(handle)) {
                return hal::aidl::write_illegal_argument(out, "sensor handle not active");
            }
            std::lock_guard<std::mutex> lock(g_st.fmq_mu);
            drain_pending_flushes_locked();
            if (!push_event_locked(guest_boottime_ns(), handle, 0, 0, 0, 0, 0, 0, 0, 3, 1)) {
                if (!g_st.event_mq || !g_st.event_mq->event_flag || g_st.pending_flushes.size() >= 64) {
                    return STATUS_NO_MEMORY;
                }
                g_st.pending_flushes.push_back(handle);
                if (!g_st.flush_worker.joinable()) g_st.flush_worker = std::thread(flush_worker_loop);
                g_st.flush_queued.notify_one();
            }
            return hal::aidl::write_ok(out);
        }
        case TX_CONFIG_DIRECT:
        case TX_REGISTER_DIRECT: {
            binder_status_t st = hal::aidl::write_ok(out);
            if (st == STATUS_OK) st = AParcel_writeInt32(out, -1);
            return st;
        }
        case TX_SET_OP_MODE:
        case TX_INJECT_SENSOR_DATA:
        case TX_UNREGISTER_DIRECT:
            return hal::aidl::write_ok(out);
        default:
            return STATUS_UNKNOWN_TRANSACTION;
    }
}

} // namespace

int main() {
    if (!g_st.wake.valid()) return 1;
    signal(SIGPIPE, SIG_IGN);
    g_st.sensors = load_sensor_defs();
    hal::aidl::start_thread_pool(4);

    AIBinder_Class* cls = AIBinder_Class_define(kIsensorsDesc, sensors_on_create, sensors_on_destroy, sensors_on_transact);
    if (!cls) return 1;
    AIBinder* binder = AIBinder_new(cls, &g_st);
    hal::aidl::mark_vintf_stability(binder);
    binder_status_t st = hal::aidl::add_service(binder, "android.hardware.sensors.ISensors/default");
    ALOGI("Registered android.hardware.sensors.ISensors/default -> %d (%zu sensors)", st, g_st.sensors.size());
    AIBinder_decStrong(binder);

    g_st.worker = std::thread(sensors_worker_loop);
    hal::aidl::join_thread_pool();
    {
        std::lock_guard<std::mutex> lock(g_st.fmq_mu);
        g_st.alive = false;
        cancel_flushes_locked();
    }
    g_st.flush_queued.notify_all();
    if (g_st.flush_worker.joinable()) g_st.flush_worker.join();
    g_st.wake.notify();
    if (g_st.worker.joinable()) g_st.worker.join();
    return 0;
}
