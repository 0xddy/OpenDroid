#pragma once

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>

#include <cstdint>
#include <dlfcn.h>
#include <string>

namespace hal::aidl {

inline void* binder_ndk_handle() {
    static void* h = dlopen("libbinder_ndk.so", RTLD_NOW | RTLD_GLOBAL);
    return h;
}

inline binder_status_t add_service(AIBinder* binder, const char* instance) {
    using Fn = binder_status_t (*)(AIBinder*, const char*);
    static auto fn = reinterpret_cast<Fn>(dlsym(binder_ndk_handle(), "AServiceManager_addService"));
    return fn ? fn(binder, instance) : STATUS_UNKNOWN_ERROR;
}

inline void mark_vintf_stability(AIBinder* binder) {
    using Fn = void (*)(AIBinder*);
    static auto fn = reinterpret_cast<Fn>(dlsym(binder_ndk_handle(), "AIBinder_markVintfStability"));
    if (fn) fn(binder);
}

inline void start_thread_pool(uint32_t max_threads = 4) {
    using SetFn = void (*)(uint32_t);
    using StartFn = void (*)(void);
    auto set_fn = reinterpret_cast<SetFn>(dlsym(binder_ndk_handle(), "ABinderProcess_setThreadPoolMaxThreadCount"));
    auto start_fn = reinterpret_cast<StartFn>(dlsym(binder_ndk_handle(), "ABinderProcess_startThreadPool"));
    if (set_fn) set_fn(max_threads);
    if (start_fn) start_fn();
}

inline void join_thread_pool() {
    using JoinFn = void (*)(void);
    auto join_fn = reinterpret_cast<JoinFn>(dlsym(binder_ndk_handle(), "ABinderProcess_joinThreadPool"));
    if (join_fn) join_fn();
}

inline binder_status_t write_ok(AParcel* out) {
    return AParcel_writeInt32(out, 0);
}

inline binder_status_t write_exception(AParcel* out, binder_exception_t code, const char* msg) {
    AStatus* st = msg ? AStatus_fromExceptionCodeWithMessage(code, msg) : AStatus_fromExceptionCode(code);
    const binder_status_t r = AParcel_writeStatusHeader(out, st);
    AStatus_delete(st);
    return r;
}

inline binder_status_t write_unsupported(AParcel* out) {
    return write_exception(out, EX_UNSUPPORTED_OPERATION, "unsupported");
}

inline binder_status_t write_illegal_argument(AParcel* out, const char* msg = "illegal argument") {
    return write_exception(out, EX_ILLEGAL_ARGUMENT, msg);
}

inline binder_status_t write_str(AParcel* out, const std::string& s) {
    return AParcel_writeString(out, s.c_str(), static_cast<int32_t>(s.size()));
}

template <typename Fn>
inline binder_status_t write_parcelable(AParcel* p, Fn&& fn) {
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

inline bool handle_meta_tx(transaction_code_t code, AParcel* out, int32_t version, const char* hash,
                           binder_status_t& out_st) {
    if (code == FIRST_CALL_TRANSACTION + 16777214) { // 16777215: getInterfaceVersion
        out_st = write_ok(out);
        if (out_st == STATUS_OK) out_st = AParcel_writeInt32(out, version);
        return true;
    }
    if (code == FIRST_CALL_TRANSACTION + 16777213) { // 16777214: getInterfaceHash
        out_st = write_ok(out);
        if (out_st == STATUS_OK) out_st = write_str(out, hash);
        return true;
    }
    return false;
}

} // namespace hal::aidl
