/*
 * Standard Android AIDL IVibrator/default v2 HAL service (host VibratorManager bridge).
 *
 * Replaces Waydroid's no-op vibrator stub, forwarding vibration durations, amplitudes, and
 * predefined haptic effects to the host device over loopback BridgeWireProtocol v1.
 */
#include "../../common/aidl_util.h"
#include "../../common/bridge_client.h"

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <string>
#include <thread>
#include <unistd.h>

#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, "VibratorHAL", __VA_ARGS__)

namespace {

constexpr const char* kIvibDesc = "android.hardware.vibrator.IVibrator";
constexpr const char* kIvibCbDesc = "android.hardware.vibrator.IVibratorCallback";
constexpr const char* kIvibHash = "ea8742d6993e1a82917da38b9938e537aa7fcb54";
constexpr int32_t kIvibVersion = 2;

enum IvibTx : transaction_code_t {
    TX_GET_CAPABILITIES = 1,
    TX_OFF = 2,
    TX_ON = 3,
    TX_PERFORM = 4,
    TX_GET_SUPPORTED_EFFECTS = 5,
    TX_SET_AMPLITUDE = 6,
    TX_SET_EXTERNAL_CONTROL = 7,
    TX_GET_COMP_DELAY_MAX = 8,
    TX_GET_COMP_SIZE_MAX = 9,
    TX_GET_SUPPORTED_PRIMITIVES = 10,
    TX_GET_PRIMITIVE_DURATION = 11,
    TX_COMPOSE = 12,
    TX_GET_SUPPORTED_ALWAYS_ON = 13,
};

AIBinder_Class* g_cb_cls = nullptr;
std::atomic<float> g_amplitude{0.8f};

void* noop_create(void* a) { return a; }
void noop_destroy(void*) {}
binder_status_t noop_transact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

void send_vibrator_cmd(const char* action, int32_t duration_ms, int32_t amplitude_255, int32_t effect_id) {
    hw_bridge_desc_t desc;
    if (!hw_read_bridge_descriptor(&desc)) return;
    int fd = hw_connect_loopback(desc.port, 2, 2);
    if (fd < 0) return;

    char req[512];
    int n = snprintf(
        req, sizeof(req),
        "{\"version\":1,\"type\":\"VIBRATOR\",\"runId\":\"%s\","
        "\"params\":{\"action\":\"%s\",\"durationMs\":\"%d\",\"amplitude\":\"%d\",\"effect\":\"%d\"}}\n",
        desc.run_id, action, duration_ms, amplitude_255, effect_id);
    if (n > 0 && static_cast<size_t>(n) < sizeof(req)) {
        (void)hw_write_all(fd, req, static_cast<size_t>(n));
    }
    close(fd);
}

void complete_cb_after(AIBinder* cb, int32_t ms) {
    if (!cb) return;
    std::thread([cb, ms] {
        if (ms > 0) usleep(static_cast<useconds_t>(std::min(ms, 10000)) * 1000u);
        if (g_cb_cls) AIBinder_associateClass(cb, g_cb_cls);
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        if (AIBinder_prepareTransaction(cb, &in) == STATUS_OK) {
            AIBinder_transact(cb, 1 /* onComplete */, &in, &out, FLAG_ONEWAY);
            if (out) AParcel_delete(out);
        }
        AIBinder_decStrong(cb);
    }).detach();
}

void* vib_on_create(void* a) { return a; }
void vib_on_destroy(void*) {}

binder_status_t vib_on_transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    binder_status_t meta_st = STATUS_OK;
    if (hal::aidl::handle_meta_tx(code, out, kIvibVersion, kIvibHash, meta_st)) {
        return meta_st;
    }

    switch (code) {
        case TX_GET_CAPABILITIES: {
            binder_status_t st = hal::aidl::write_ok(out);
            // CAP_ON_CALLBACK(1) | CAP_PERFORM_CALLBACK(2) | CAP_AMPLITUDE_CONTROL(4)
            return st == STATUS_OK ? AParcel_writeInt32(out, 1 | 2 | 4) : st;
        }
        case TX_OFF: {
            std::thread([] { send_vibrator_cmd("off", 0, 0, -1); }).detach();
            return hal::aidl::write_ok(out);
        }
        case TX_ON: {
            int32_t timeout_ms = 0;
            AIBinder* cb = nullptr;
            AParcel_readInt32(in, &timeout_ms);
            (void)AParcel_readStrongBinder(in, &cb);
            const int32_t amp = std::max(1, std::min(255, static_cast<int32_t>(g_amplitude.load() * 255.0f)));
            std::thread([timeout_ms, amp] { send_vibrator_cmd("on", timeout_ms, amp, -1); }).detach();
            complete_cb_after(cb, timeout_ms);
            return hal::aidl::write_ok(out);
        }
        case TX_PERFORM: {
            int32_t effect = 0;
            int8_t strength = 1;
            AIBinder* cb = nullptr;
            AParcel_readInt32(in, &effect);
            AParcel_readByte(in, &strength);
            (void)AParcel_readStrongBinder(in, &cb);
            const int32_t ms = (effect == 1 /* DOUBLE_CLICK */) ? 45 : (effect == 5 /* HEAVY_CLICK */ ? 35 : 20);
            const int32_t amp = strength >= 2 ? 255 : (strength == 1 ? 180 : 110);
            std::thread([ms, amp, effect] { send_vibrator_cmd("perform", ms, amp, effect); }).detach();
            complete_cb_after(cb, ms);
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, ms) : st;
        }
        case TX_GET_SUPPORTED_EFFECTS: {
            static constexpr int32_t kEffects[] = {0, 1, 2, 3, 4, 5}; // CLICK..HEAVY_CLICK
            binder_status_t st = hal::aidl::write_ok(out);
            if (st == STATUS_OK) st = AParcel_writeInt32Array(out, kEffects, 6);
            return st;
        }
        case TX_SET_AMPLITUDE: {
            float amp = 1.0f;
            if (AParcel_readFloat(in, &amp) == STATUS_OK) {
                g_amplitude = std::max(0.05f, std::min(1.0f, amp));
            }
            return hal::aidl::write_ok(out);
        }
        case TX_GET_SUPPORTED_PRIMITIVES:
        case TX_GET_SUPPORTED_ALWAYS_ON: {
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, 0) : st;
        }
        case TX_GET_COMP_DELAY_MAX:
        case TX_GET_COMP_SIZE_MAX: {
            binder_status_t st = hal::aidl::write_ok(out);
            return st == STATUS_OK ? AParcel_writeInt32(out, 0) : st;
        }
        default:
            return hal::aidl::write_unsupported(out);
    }
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    hal::aidl::start_thread_pool(2);

    g_cb_cls = AIBinder_Class_define(kIvibCbDesc, noop_create, noop_destroy, noop_transact);
    AIBinder_Class* cls = AIBinder_Class_define(kIvibDesc, vib_on_create, vib_on_destroy, vib_on_transact);
    if (!cls) return 1;
    AIBinder* binder = AIBinder_new(cls, nullptr);
    hal::aidl::mark_vintf_stability(binder);
    binder_status_t st = hal::aidl::add_service(binder, "android.hardware.vibrator.IVibrator/default");
    ALOGI("Registered android.hardware.vibrator.IVibrator/default -> %d", st);
    AIBinder_decStrong(binder);

    hal::aidl::join_thread_pool();
    return 0;
}
