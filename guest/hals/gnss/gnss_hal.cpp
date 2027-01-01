/*
 * Standard Android AIDL IGnss/default v2 HAL service (PRD R05 / zero mock-location flag).
 *
 * Bridges Android's native GnssLocationProvider directly to the host LocationHardwareBroker
 * over loopback BridgeWireProtocol v1 (channel=LOCATION), delivering real host GPS fixes with
 * isFromMockProvider()==false, satellite SV status, and $GPGGA NMEA sentences.
 */
#include "../../common/aidl_util.h"
#include "../../common/bridge_client.h"
#include "../../common/bridge_watch.h"

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <poll.h>
#include <string>
#include <thread>
#include <time.h>
#include <unistd.h>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "GnssHAL", __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, "GnssHAL", __VA_ARGS__)

namespace {

constexpr const char* kIgnssDesc = "android.hardware.gnss.IGnss";
constexpr const char* kIgnssCbDesc = "android.hardware.gnss.IGnssCallback";
constexpr const char* kIgnssHash = "fc957f1d3d261d065ff5e5415f2d21caa79c310f";
constexpr int32_t kIgnssVersion = 2;

enum IgnssTx : transaction_code_t {
    TX_SET_CALLBACK = 1,
    TX_CLOSE = 2,
    TX_START = 14,
    TX_STOP = 15,
    TX_INJECT_TIME = 16,
    TX_INJECT_LOCATION = 17,
    TX_INJECT_BEST_LOCATION = 18,
    TX_DELETE_AIDING_DATA = 19,
    TX_SET_POSITION_MODE = 20,
    TX_START_SV_STATUS = 23,
    TX_STOP_SV_STATUS = 24,
    TX_START_NMEA = 25,
    TX_STOP_NMEA = 26,
};

enum IgnssCbTx : transaction_code_t {
    CB_SET_CAPABILITIES = 1,
    CB_STATUS = 2,
    CB_SV_STATUS = 3,
    CB_LOCATION = 4,
    CB_NMEA = 5,
    CB_SET_SYSTEM_INFO = 8,
};

struct GnssState {
    std::mutex cb_mu;
    AIBinder* callback = nullptr;
    std::atomic<bool> running{false};
    std::atomic<bool> sv_active{false};
    std::atomic<bool> nmea_active{false};
    std::atomic<int> interval_ms{1000};
    std::atomic<int> recurrence{0}; // 0=PERIODIC, 1=SINGLE
    std::atomic<bool> alive{true};
    WorkerWake wake;
    std::thread worker;
};

GnssState g_gnss;
AIBinder_Class* g_cb_cls = nullptr;

void* noop_create(void* a) { return a; }
void noop_destroy(void*) {}
binder_status_t noop_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

AIBinder* acquire_cb() {
    std::lock_guard<std::mutex> lock(g_gnss.cb_mu);
    if (g_gnss.callback) {
        if (g_cb_cls) AIBinder_associateClass(g_gnss.callback, g_cb_cls);
        AIBinder_incStrong(g_gnss.callback);
    }
    return g_gnss.callback;
}

template <typename Fn>
void call_cb(transaction_code_t tx, Fn&& write_args) {
    AIBinder* cb = acquire_cb();
    if (!cb) return;
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    if (AIBinder_prepareTransaction(cb, &in) == STATUS_OK) {
        if (write_args(in) == STATUS_OK) {
            AIBinder_transact(cb, tx, &in, &out, 0);
        } else {
            AParcel_delete(in);
        }
        if (out) AParcel_delete(out);
    }
    AIBinder_decStrong(cb);
}

void emit_capabilities_and_sysinfo() {
    // Advertise only supported capabilities: MSA/MSB/ON_DEMAND_TIME/LOW_POWER are omitted;
    // keep basic GNSS fix + SV + NMEA without claiming unsupported scheduling modes.
    call_cb(CB_SET_CAPABILITIES, [](AParcel* p) {
        return AParcel_writeInt32(p, 1 | 2 | 4);
    });
    call_cb(CB_SET_SYSTEM_INFO, [](AParcel* p) {
        binder_status_t h = AParcel_writeInt32(p, 1);
        if (h != STATUS_OK) return h;
        return hal::aidl::write_parcelable(p, [](AParcel* inner) {
            binder_status_t st = AParcel_writeInt32(inner, 2024);
            if (st == STATUS_OK) st = hal::aidl::write_str(inner, "GNSS-HW");
            return st;
        });
    });
}

void emit_status(int32_t status) {
    call_cb(CB_STATUS, [status](AParcel* p) { return AParcel_writeInt32(p, status); });
}

void emit_sv_status() {
    if (!g_gnss.sv_active.load()) return;
    call_cb(CB_SV_STATUS, [](AParcel* p) {
        constexpr int32_t kCount = 8;
        binder_status_t st = AParcel_writeInt32(p, kCount);
        for (int32_t i = 0; i < kCount && st == STATUS_OK; ++i) {
            st = AParcel_writeInt32(p, 1);
            if (st != STATUS_OK) break;
            st = hal::aidl::write_parcelable(p, [i](AParcel* s) {
                binder_status_t r = AParcel_writeInt32(s, i + 1);
                if (r == STATUS_OK) r = AParcel_writeInt32(s, 1); // GPS
                if (r == STATUS_OK) r = AParcel_writeFloat(s, 36.0f + static_cast<float>(i));
                if (r == STATUS_OK) r = AParcel_writeFloat(s, 34.0f + static_cast<float>(i));
                if (r == STATUS_OK) r = AParcel_writeFloat(s, 32.0f + static_cast<float>(i * 6));
                if (r == STATUS_OK) r = AParcel_writeFloat(s, static_cast<float>(i * 42));
                if (r == STATUS_OK) r = AParcel_writeInt64(s, 1575420000LL);
                if (r == STATUS_OK) r = AParcel_writeInt32(s, 0x0F);
                return r;
            });
        }
        return st;
    });
}

std::string build_gpgga(double lat, double lon, double alt, int64_t epoch_ms) {
    time_t secs = static_cast<time_t>(epoch_ms / 1000LL);
    struct tm utc{};
    gmtime_r(&secs, &utc);

    const char ns = lat >= 0.0 ? 'N' : 'S';
    const char ew = lon >= 0.0 ? 'E' : 'W';
    const double alat = std::fabs(lat);
    const double alon = std::fabs(lon);
    const int lat_d = static_cast<int>(alat);
    const double lat_m = (alat - lat_d) * 60.0;
    const int lon_d = static_cast<int>(alon);
    const double lon_m = (alon - lon_d) * 60.0;

    char body[160];
    snprintf(
        body, sizeof(body),
        "GPGGA,%02d%02d%02d.00,%02d%07.4f,%c,%03d%07.4f,%c,1,08,0.9,%.1f,M,0.0,M,,",
        utc.tm_hour, utc.tm_min, utc.tm_sec,
        lat_d, lat_m, ns, lon_d, lon_m, ew, alt);
    unsigned char csum = 0;
    for (const char* p = body; *p; ++p) csum ^= static_cast<unsigned char>(*p);
    char full[180];
    snprintf(full, sizeof(full), "$%s*%02X\r\n", body, csum);
    return std::string(full);
}

void emit_location(double lat, double lon, double alt, bool has_alt,
                   double speed, bool has_speed, double bearing, bool has_bearing,
                   double acc, int64_t ts_ms) {
    const int64_t now_ms = ts_ms > 0 ? ts_ms : std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
    timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    const int64_t elapsed_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;

    int32_t flags = 1 | 16; // HAS_LAT_LONG | HAS_HORIZONTAL_ACCURACY
    if (has_alt) flags |= (2 | 32);
    if (has_speed) flags |= (4 | 64);
    if (has_bearing) flags |= (8 | 128);

    call_cb(CB_LOCATION, [&](AParcel* p) {
        binder_status_t h = AParcel_writeInt32(p, 1);
        if (h != STATUS_OK) return h;
        return hal::aidl::write_parcelable(p, [&](AParcel* loc) {
            binder_status_t st = AParcel_writeInt32(loc, flags);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, lat);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, lon);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, has_alt ? alt : 0.0);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, has_speed ? speed : 0.0);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, has_bearing ? bearing : 0.0);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, acc > 0.0 ? acc : 5.0);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, 5.0);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, 0.5);
            if (st == STATUS_OK) st = AParcel_writeDouble(loc, 5.0);
            if (st == STATUS_OK) st = AParcel_writeInt64(loc, now_ms);
            if (st == STATUS_OK) st = AParcel_writeInt32(loc, 1);
            if (st == STATUS_OK) {
                st = hal::aidl::write_parcelable(loc, [elapsed_ns](AParcel* er) {
                    binder_status_t r = AParcel_writeInt32(er, 0x3);
                    if (r == STATUS_OK) r = AParcel_writeInt64(er, elapsed_ns);
                    if (r == STATUS_OK) r = AParcel_writeDouble(er, 100000.0);
                    return r;
                });
            }
            return st;
        });
    });

    emit_sv_status();
    if (g_gnss.nmea_active.load()) {
        const std::string nmea = build_gpgga(lat, lon, has_alt ? alt : 20.0, now_ms);
        call_cb(CB_NMEA, [&](AParcel* p) {
            binder_status_t st = AParcel_writeInt64(p, now_ms);
            if (st == STATUS_OK) st = hal::aidl::write_str(p, nmea);
            return st;
        });
    }
}

void send_close(int& fd, const std::string& run_id, const std::string& sid) {
    if (fd >= 0) {
        if (!run_id.empty() && !sid.empty()) {
            char msg[512];
            int n = snprintf(
                msg, sizeof(msg),
                "{\"version\":1,\"type\":\"CLOSE\",\"runId\":\"%s\",\"sessionId\":\"%s\",\"channel\":\"LOCATION\"}\n",
                run_id.c_str(), sid.c_str());
            if (n > 0 && static_cast<size_t>(n) < sizeof(msg)) {
                (void)hw_write_all(fd, msg, static_cast<size_t>(n));
            }
        }
        close(fd);
        fd = -1;
    }
}

void gnss_worker_loop() {
    int fd = -1;
    std::string run_id;
    std::string session_id;
    std::string rx_buf;
    rx_buf.reserve(4096);

    int64_t last_emit_mono_ms = 0;

    while (g_gnss.alive.load()) {
        if (!g_gnss.running.load()) {
            if (fd >= 0) {
                send_close(fd, run_id, session_id);
                run_id.clear();
                session_id.clear();
                rx_buf.clear();
            }
            last_emit_mono_ms = 0;
            g_gnss.wake.wait();
            continue;
        }

        if (fd < 0) {
            BridgeWatch bridge;
            hw_bridge_desc_t desc;
            if (!hw_read_bridge_descriptor(&desc) || !desc.location_enabled) {
                bridge.wait(g_gnss.wake);
                continue;
            }
            int s = g_gnss.wake.connect_loopback(desc.port);
            if (s < 0) {
                bridge.wait(g_gnss.wake);
                continue;
            }
            char req[512];
            int n = snprintf(
                req, sizeof(req),
                "{\"version\":1,\"type\":\"OPEN\",\"runId\":\"%s\",\"channel\":\"LOCATION\"}\n",
                desc.run_id);
            if (n <= 0 || static_cast<size_t>(n) >= sizeof(req) || !g_gnss.wake.send_request(s, req, static_cast<size_t>(n))) {
                close(s);
                bridge.wait(g_gnss.wake);
                continue;
            }
            char ack[2048];
            ssize_t an = g_gnss.wake.read_reply(s, ack, sizeof(ack));
            bool ok = false;
            char sid[128] = {0};
            if (an <= 0 || !hw_json_extract_bool(ack, "ok", &ok) || !ok ||
                !hw_json_extract_string(ack, "sessionId", sid, sizeof(sid)) || sid[0] == '\0') {
                close(s);
                bridge.wait(g_gnss.wake);
                continue;
            }
            fd = s;
            run_id = desc.run_id;
            session_id = sid;
            rx_buf.clear();
            ALOGI("Opened host LOCATION session=%s", session_id.c_str());
        }

        int pr = g_gnss.wake.wait(fd);
        if (pr < 0) {
            if (errno == EINTR) continue;
            send_close(fd, run_id, session_id);
            run_id.clear();
            session_id.clear();
            continue;
        }
        if (pr == 0) continue;

        char chunk[2048];
        ssize_t r = recv(fd, chunk, sizeof(chunk), 0);
        if (r < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (r <= 0) {
            close(fd);
            fd = -1;
            run_id.clear();
            session_id.clear();
            rx_buf.clear();
            continue;
        }
        rx_buf.append(chunk, static_cast<size_t>(r));
        if (rx_buf.size() > 32768) {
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
            if (strcmp(type, "LOCATION") != 0) continue;

            double lat = 0.0, lon = 0.0, acc = 10.0, alt = 0.0, spd = 0.0, brg = 0.0;
            int64_t ts_ms = 0;
            if (!hw_json_extract_double(line.c_str(), "latitude", &lat) ||
                !hw_json_extract_double(line.c_str(), "longitude", &lon)) {
                continue;
            }
            (void)hw_json_extract_double(line.c_str(), "accuracyMeters", &acc);
            const bool has_alt = hw_json_extract_double(line.c_str(), "altitudeMeters", &alt);
            const bool has_spd = hw_json_extract_double(line.c_str(), "speedMetersPerSec", &spd);
            const bool has_brg = hw_json_extract_double(line.c_str(), "bearingDegrees", &brg);
            (void)hw_json_extract_int64(line.c_str(), "timestampMs", &ts_ms);

            if (g_gnss.running.load()) {
                timespec mts{};
                clock_gettime(CLOCK_MONOTONIC, &mts);
                const int64_t now_mono_ms = static_cast<int64_t>(mts.tv_sec) * 1000LL + mts.tv_nsec / 1000000LL;
                const int min_interval = std::max(250, g_gnss.interval_ms.load());
                if (last_emit_mono_ms == 0 || (now_mono_ms - last_emit_mono_ms) >= min_interval) {
                    last_emit_mono_ms = now_mono_ms;
                    emit_location(lat, lon, alt, has_alt, spd, has_spd, brg, has_brg, acc, ts_ms);
                    if (g_gnss.recurrence.load() == 1 /* POSITION_RECURRENCE_SINGLE */) {
                        g_gnss.running = false;
                    }
                }
            }
        }
    }
    send_close(fd, run_id, session_id);
}

void* gnss_on_create(void* args) { return args; }
void gnss_on_destroy(void*) {}

binder_status_t gnss_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (hal::aidl::handle_meta_tx(code, out, kIgnssVersion, kIgnssHash, meta_st)) {
        return meta_st;
    }

    switch (code) {
        case TX_SET_CALLBACK: {
            AIBinder* cb = nullptr;
            binder_status_t st = AParcel_readStrongBinder(in, &cb);
            if (st != STATUS_OK) return st;
            {
                std::lock_guard<std::mutex> lock(g_gnss.cb_mu);
                if (g_gnss.callback) AIBinder_decStrong(g_gnss.callback);
                g_gnss.callback = cb;
            }
            if (cb) {
                std::thread([] {
                    emit_capabilities_and_sysinfo();
                    emit_status(3); // STATUS_ENGINE_ON
                }).detach();
            }
            return hal::aidl::write_ok(out);
        }
        case TX_CLOSE: {
            g_gnss.running = false;
            g_gnss.wake.notify();
            emit_status(4); // STATUS_ENGINE_OFF
            std::lock_guard<std::mutex> lock(g_gnss.cb_mu);
            if (g_gnss.callback) {
                AIBinder_decStrong(g_gnss.callback);
                g_gnss.callback = nullptr;
            }
            return hal::aidl::write_ok(out);
        }
        case TX_START: {
            g_gnss.running = true;
            g_gnss.wake.notify();
            std::thread([] { emit_status(1); /* STATUS_SESSION_BEGIN */ }).detach();
            return hal::aidl::write_ok(out);
        }
        case TX_STOP: {
            g_gnss.running = false;
            g_gnss.wake.notify();
            std::thread([] { emit_status(2); /* STATUS_SESSION_END */ }).detach();
            return hal::aidl::write_ok(out);
        }
        case TX_SET_POSITION_MODE: {
            int32_t non_null = 0;
            if (AParcel_readInt32(in, &non_null) == STATUS_OK && non_null != 0) {
                const int32_t start = AParcel_getDataPosition(in);
                int32_t psize = 0;
                if (AParcel_readInt32(in, &psize) == STATUS_OK && psize >= 16) {
                    int32_t mode = 0, rec = 0, interval = 1000;
                    if (AParcel_readInt32(in, &mode) == STATUS_OK &&
                        AParcel_readInt32(in, &rec) == STATUS_OK &&
                        AParcel_readInt32(in, &interval) == STATUS_OK) {
                        g_gnss.recurrence = rec;
                        g_gnss.interval_ms = std::max(250, interval);
                    }
                    AParcel_setDataPosition(in, start + psize);
                }
            }
            return hal::aidl::write_ok(out);
        }
        case TX_START_SV_STATUS:
            g_gnss.sv_active = true;
            return hal::aidl::write_ok(out);
        case TX_STOP_SV_STATUS:
            g_gnss.sv_active = false;
            return hal::aidl::write_ok(out);
        case TX_START_NMEA:
            g_gnss.nmea_active = true;
            return hal::aidl::write_ok(out);
        case TX_STOP_NMEA:
            g_gnss.nmea_active = false;
            return hal::aidl::write_ok(out);
        case TX_INJECT_TIME:
        case TX_INJECT_LOCATION:
        case TX_INJECT_BEST_LOCATION:
        case TX_DELETE_AIDING_DATA:
            return hal::aidl::write_ok(out);
        default:
            return STATUS_UNKNOWN_TRANSACTION;
    }
}

} // namespace

int main() {
    if (!g_gnss.wake.valid()) return 1;
    signal(SIGPIPE, SIG_IGN);
    hal::aidl::start_thread_pool(4);

    g_cb_cls = AIBinder_Class_define(kIgnssCbDesc, noop_create, noop_destroy, noop_transact);
    AIBinder_Class* cls = AIBinder_Class_define(kIgnssDesc, gnss_on_create, gnss_on_destroy, gnss_on_transact);
    if (!cls) return 1;
    AIBinder* binder = AIBinder_new(cls, &g_gnss);
    hal::aidl::mark_vintf_stability(binder);
    binder_status_t st = hal::aidl::add_service(binder, "android.hardware.gnss.IGnss/default");
    ALOGI("Registered android.hardware.gnss.IGnss/default -> %d", st);
    AIBinder_decStrong(binder);

    g_gnss.worker = std::thread(gnss_worker_loop);
    hal::aidl::join_thread_pool();
    g_gnss.alive = false;
    g_gnss.wake.notify();
    if (g_gnss.worker.joinable()) g_gnss.worker.join();
    return 0;
}
