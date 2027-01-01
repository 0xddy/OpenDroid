/*
 * Standard Android AIDL IHealth/default v1 HAL service (live host BatteryManager mirror).
 *
 * Replaces Waydroid's static 85%/AC-charging stub with live host battery state (or user custom
 * battery profile) pushed over loopback BridgeWireProtocol v1 (TYPE_BATTERY_GET -> TYPE_BATTERY).
 */
#include "../../common/aidl_util.h"
#include "../../common/bridge_client.h"
#include "../../common/bridge_watch.h"

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "HealthHAL", __VA_ARGS__)

namespace {

constexpr const char* kIhealthDesc = "android.hardware.health.IHealth";
constexpr const char* kIhealthCbDesc = "android.hardware.health.IHealthInfoCallback";
constexpr const char* kIhealthHash = "94e77215594f8ad98ab33a769263d48fdabed92e";
constexpr int32_t kIhealthVersion = 1;

enum IhealthTx : transaction_code_t {
    TX_REGISTER_CALLBACK = 1,
    TX_UNREGISTER_CALLBACK = 2,
    TX_UPDATE = 3,
    TX_GET_CHARGE_COUNTER = 4,
    TX_GET_CURRENT_NOW = 5,
    TX_GET_CURRENT_AVG = 6,
    TX_GET_CAPACITY = 7,
    TX_GET_ENERGY_COUNTER = 8,
    TX_GET_CHARGE_STATUS = 9,
    TX_GET_STORAGE_INFO = 10,
    TX_GET_DISK_STATS = 11,
    TX_GET_HEALTH_INFO = 12,
};

struct BatteryData {
    bool ac_online = false;
    bool usb_online = false;
    bool wireless_online = false;
    int32_t status = 3; // DISCHARGING
    int32_t health = 2; // GOOD
    bool present = true;
    int32_t level = 82;
    int32_t voltage_mv = 4080;
    int32_t temp_tenths_c = 310;
    int32_t charge_counter_uah = 3800000;
    int32_t current_now_ua = -220000;
    std::string technology = "Li-poly";
};

struct HealthState {
    std::mutex mu;
    BatteryData info;
    std::vector<AIBinder*> callbacks;
    std::atomic<bool> alive{true};
    WorkerWake wake;
    std::atomic<bool> snapshot_requested{false};

    void request_snapshot() {
        snapshot_requested.store(true);
        wake.notify();
    }

    std::thread worker;
};

HealthState g_health;
AIBinder_Class* g_cb_cls = nullptr;

void* noop_create(void* a) { return a; }
void noop_destroy(void*) {}
binder_status_t noop_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

int32_t capacity_level_for(int32_t pct) {
    if (pct <= 5) return 1;  // CRITICAL
    if (pct <= 15) return 2; // LOW
    if (pct >= 98) return 5; // FULL
    if (pct >= 80) return 4; // HIGH
    return 3;                // NORMAL
}

binder_status_t write_health_info_parcel(AParcel* p, const BatteryData& b) {
    binder_status_t st = AParcel_writeInt32(p, 1); // non-null parcelable
    if (st != STATUS_OK) return st;
    return hal::aidl::write_parcelable(p, [&b](AParcel* hi) {
        binder_status_t r = AParcel_writeBool(hi, b.ac_online);
        if (r == STATUS_OK) r = AParcel_writeBool(hi, b.usb_online);
        if (r == STATUS_OK) r = AParcel_writeBool(hi, b.wireless_online);
        if (r == STATUS_OK) r = AParcel_writeBool(hi, false); // dock
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, (b.ac_online || b.usb_online) ? 2000000 : 0);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, (b.ac_online || b.usb_online) ? 5000000 : 0);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.status);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.health);
        if (r == STATUS_OK) r = AParcel_writeBool(hi, b.present);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.level);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.voltage_mv);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.temp_tenths_c);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.current_now_ua);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, 12); // cycleCount
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, 4800000); // fullChargeUah
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.charge_counter_uah);
        if (r == STATUS_OK) r = hal::aidl::write_str(hi, b.technology);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, b.current_now_ua);
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, 0); // diskStats[] empty
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, 0); // storageInfos[] empty
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, capacity_level_for(b.level));
        if (r == STATUS_OK) r = AParcel_writeInt64(hi, -1); // chargeTimeToFull unsupported
        if (r == STATUS_OK) r = AParcel_writeInt32(hi, 5000000); // fullChargeDesignCapacityUah
        return r;
    });
}

void notify_callbacks(const BatteryData& snapshot) {
    std::vector<AIBinder*> cbs;
    {
        std::lock_guard<std::mutex> lock(g_health.mu);
        for (AIBinder* cb : g_health.callbacks) {
            if (cb) {
                if (g_cb_cls) AIBinder_associateClass(cb, g_cb_cls);
                AIBinder_incStrong(cb);
                cbs.push_back(cb);
            }
        }
    }
    std::vector<AIBinder*> dead_cbs;
    for (AIBinder* cb : cbs) {
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        if (AIBinder_prepareTransaction(cb, &in) == STATUS_OK) {
            if (write_health_info_parcel(in, snapshot) == STATUS_OK) {
                const binder_status_t tr = AIBinder_transact(cb, 1 /* healthInfoChanged */, &in, &out, FLAG_ONEWAY);
                if (tr == STATUS_DEAD_OBJECT) {
                    dead_cbs.push_back(cb);
                }
            } else {
                AParcel_delete(in);
            }
            if (out) AParcel_delete(out);
        }
        AIBinder_decStrong(cb);
    }
    if (!dead_cbs.empty()) {
        std::lock_guard<std::mutex> lock(g_health.mu);
        for (AIBinder* dead : dead_cbs) {
            for (auto it = g_health.callbacks.begin(); it != g_health.callbacks.end();) {
                if (*it == dead) {
                    AIBinder_decStrong(*it);
                    it = g_health.callbacks.erase(it);
                } else {
                    ++it;
                }
            }
        }
    }
}

bool apply_snapshot(const char* resp, const char* run_id) {
    char type[32]{}, run[128]{};
    if (!hw_json_extract_string(resp, "type", type, sizeof(type)) || strcmp(type, "BATTERY") ||
        !hw_json_extract_string(resp, "runId", run, sizeof(run)) || strcmp(run_id, run)) return false;
    BatteryData next;
    bool bval = false;
    int64_t ival = 0;
    char tech[64] = {0};
    if (hw_json_extract_bool(resp, "acOnline", &bval)) next.ac_online = bval;
    if (hw_json_extract_bool(resp, "usbOnline", &bval)) next.usb_online = bval;
    if (hw_json_extract_bool(resp, "wirelessOnline", &bval)) next.wireless_online = bval;
    if (hw_json_extract_int64(resp, "status", &ival)) next.status = static_cast<int32_t>(ival);
    if (hw_json_extract_int64(resp, "health", &ival)) next.health = static_cast<int32_t>(ival);
    if (hw_json_extract_bool(resp, "present", &bval)) next.present = bval;
    if (hw_json_extract_int64(resp, "level", &ival)) next.level = std::max(1, std::min(100, static_cast<int>(ival)));
    if (hw_json_extract_int64(resp, "voltageMv", &ival)) next.voltage_mv = static_cast<int32_t>(ival);
    if (hw_json_extract_int64(resp, "temperatureTenthsC", &ival)) next.temp_tenths_c = static_cast<int32_t>(ival);
    if (hw_json_extract_int64(resp, "chargeCounterUah", &ival)) next.charge_counter_uah = static_cast<int32_t>(ival);
    if (hw_json_extract_int64(resp, "currentNowUa", &ival)) next.current_now_ua = static_cast<int32_t>(ival);
    if (hw_json_extract_string(resp, "technology", tech, sizeof(tech)) && tech[0]) next.technology = tech;

    {
        std::lock_guard<std::mutex> lock(g_health.mu);
        g_health.info = next;
    }
    notify_callbacks(next);
    return true;
}

BatteryData snapshot() {
    std::lock_guard<std::mutex> lock(g_health.mu);
    return g_health.info;
}

void health_worker_loop() {
    auto& wake = g_health.wake;
    int fd = -1;
    hw_bridge_desc_t desc{};
    while (g_health.alive.load()) {
        // Android's BatteryService waits for an initial callback during
        // boot. The host publishes its descriptor only after boot completes.
        if (g_health.snapshot_requested.exchange(false)) notify_callbacks(snapshot());
        if (fd < 0) {
            BridgeWatch bridge;
            if (hw_read_bridge_descriptor(&desc)) fd = wake.connect_loopback(desc.port);
            if (fd >= 0) {
                char req[256];
                int n = snprintf(req, sizeof(req), "{\"version\":1,\"type\":\"BATTERY_GET\","
                                 "\"runId\":\"%s\",\"params\":{\"subscribe\":\"1\"}}\n", desc.run_id);
                if (n <= 0 || static_cast<size_t>(n) >= sizeof(req) || !wake.send_request(fd, req, n)) {
                    close(fd);
                    fd = -1;
                }
            }
            if (fd < 0) {
                bridge.wait(wake);
                continue;
            }
            char initial[2048];
            if (wake.read_reply(fd, initial, sizeof(initial)) <= 0 || !apply_snapshot(initial, desc.run_id)) {
                close(fd);
                fd = -1;
                bridge.wait(wake);
            }
            continue;
        }
        const int ready = wake.wait(fd);
        if (ready == 0 || (ready < 0 && errno == EINTR)) continue;
        char response[2048];
        if (wake.read_reply(fd, response, sizeof(response)) <= 0 || !apply_snapshot(response, desc.run_id)) {
            close(fd);
            fd = -1;
        }
    }
    if (fd >= 0) close(fd);
}

void* health_on_create(void* a) { return a; }
void health_on_destroy(void*) {}

binder_status_t health_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (hal::aidl::handle_meta_tx(code, out, kIhealthVersion, kIhealthHash, meta_st)) {
        return meta_st;
    }

    switch (code) {
        case TX_REGISTER_CALLBACK: {
            AIBinder* cb = nullptr;
            if (AParcel_readStrongBinder(in, &cb) == STATUS_OK && cb) {
                {
                    std::lock_guard<std::mutex> lock(g_health.mu);
                    const bool exists = std::find(g_health.callbacks.begin(), g_health.callbacks.end(), cb) != g_health.callbacks.end();
                    if (exists) {
                        AIBinder_decStrong(cb);
                    } else {
                        g_health.callbacks.push_back(cb);
                    }
                }
                g_health.request_snapshot();
            }
            return hal::aidl::write_ok(out);
        }
        case TX_UNREGISTER_CALLBACK: {
            AIBinder* cb = nullptr;
            if (AParcel_readStrongBinder(in, &cb) == STATUS_OK && cb) {
                std::lock_guard<std::mutex> lock(g_health.mu);
                for (auto it = g_health.callbacks.begin(); it != g_health.callbacks.end();) {
                    if (*it == cb) {
                        AIBinder_decStrong(*it);
                        it = g_health.callbacks.erase(it);
                    } else {
                        ++it;
                    }
                }
                AIBinder_decStrong(cb);
            }
            return hal::aidl::write_ok(out);
        }
        case TX_UPDATE: {
            g_health.request_snapshot();
            return hal::aidl::write_ok(out);
        }
        case TX_GET_CHARGE_COUNTER: {
            std::lock_guard<std::mutex> lock(g_health.mu);
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, g_health.info.charge_counter_uah) : st;
        }
        case TX_GET_CURRENT_NOW:
        case TX_GET_CURRENT_AVG: {
            std::lock_guard<std::mutex> lock(g_health.mu);
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, g_health.info.current_now_ua) : st;
        }
        case TX_GET_CAPACITY: {
            std::lock_guard<std::mutex> lock(g_health.mu);
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, g_health.info.level) : st;
        }
        case TX_GET_ENERGY_COUNTER: {
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt64(out, 14000000000LL) : st;
        }
        case TX_GET_CHARGE_STATUS: {
            std::lock_guard<std::mutex> lock(g_health.mu);
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, g_health.info.status) : st;
        }
        case TX_GET_STORAGE_INFO:
        case TX_GET_DISK_STATS: {
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, 0) : st;
        }
        case TX_GET_HEALTH_INFO: {
            const auto snap = snapshot();
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? write_health_info_parcel(out, snap) : st;
        }
        default:
            return STATUS_UNKNOWN_TRANSACTION;
    }
}

} // namespace

int main() {
    if (!g_health.wake.valid()) return 1;
    signal(SIGPIPE, SIG_IGN);
    hal::aidl::start_thread_pool(2);

    g_cb_cls = AIBinder_Class_define(kIhealthCbDesc, noop_create, noop_destroy, noop_transact);
    AIBinder_Class* cls = AIBinder_Class_define(kIhealthDesc, health_on_create, health_on_destroy, health_on_transact);
    if (!cls) return 1;
    AIBinder* binder = AIBinder_new(cls, &g_health);
    hal::aidl::mark_vintf_stability(binder);
    binder_status_t st = hal::aidl::add_service(binder, "android.hardware.health.IHealth/default");
    ALOGI("Registered android.hardware.health.IHealth/default -> %d", st);
    AIBinder_decStrong(binder);

    g_health.worker = std::thread(health_worker_loop);
    hal::aidl::join_thread_pool();
    g_health.alive = false;
    g_health.wake.notify();
    if (g_health.worker.joinable()) g_health.worker.join();
    return 0;
}
