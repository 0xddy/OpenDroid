/*
 * opendroid-camera: Standalone NDK AIDL ICameraProvider/internal/0 HAL service (PRD R07 / DEV §5-6)
 *
 * Exposes host cameras listed in /system/etc/opendroid-cameras.conf to Android Camera2
 * (cameraserver) via Android 13+ AIDL ICameraProvider, streaming preview NV21/YUV frames
 * and single-shot JPEGs from OpenDroid's host HardwareBridgeServer (strictly gated by
 * CameraHardwareBroker + PermissionPolicyManager).
 *
 * License: GPL-3.0 (AIDL binder protocol structure aligned with Android 13 AOSP / NestBox).
 */
#include "../../../common/bridge_client.h"

#include <aidl/android/hardware/camera/common/Status.h>
#include <aidl/android/hardware/camera/device/BnCameraDevice.h>
#include <aidl/android/hardware/camera/device/BnCameraDeviceSession.h>
#include <aidl/android/hardware/camera/provider/BnCameraProvider.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <system/camera_metadata.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fstream>
#include <map>
#include <mutex>
#include <poll.h>
#include <signal.h>
#include <sstream>
#include <string>
#include <sys/syscall.h>
#include <thread>
#include <time.h>
#include <unistd.h>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CameraProvider", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "CameraProvider", __VA_ARGS__)

using namespace aidl::android::hardware::camera::common;
using namespace aidl::android::hardware::camera::device;
using namespace aidl::android::hardware::camera::provider;
using aidl::android::hardware::common::NativeHandle;
using aidl::android::hardware::common::fmq::GrantorDescriptor;
using aidl::android::hardware::common::fmq::MQDescriptor;
using aidl::android::hardware::common::fmq::SynchronizedReadWrite;
using aidl::android::hardware::graphics::common::BufferUsage;
using aidl::android::hardware::graphics::common::PixelFormat;
using ndk::ScopedAStatus;

extern "C" {
int AServiceManager_addService(AIBinder* binder, const char* instance);
bool ABinderProcess_setThreadPoolMaxThreadCount(uint32_t n);
void ABinderProcess_startThreadPool();
void ABinderProcess_joinThreadPool();
typedef struct native_handle {
    int version, numFds, numInts;
    int data[0];
} native_handle_t;
int AHardwareBuffer_createFromHandle(const AHardwareBuffer_Desc* desc, const native_handle_t* handle,
                                     int32_t method, AHardwareBuffer** out);
}

namespace {

constexpr const char* kCameraListPath = "/system/etc/camera_profiles.conf";
constexpr uint32_t kMaxPayloadBytes = 16u * 1024u * 1024u;
constexpr float kMaxZoom = 4.0f;

ScopedAStatus fail_status(Status s) {
    return ScopedAStatus::fromServiceSpecificError(static_cast<int32_t>(s));
}

int64_t now_mono_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

struct Size {
    int w = 640;
    int h = 480;
};

struct CameraSpec {
    std::string id;
    bool front = false;
    int orientation = 90;
    float focal = 4.2f;
    float sensor_w = 4.8f;
    float sensor_h = 3.6f;
    bool flash = false;
    std::vector<Size> preview_sizes;
    std::vector<Size> still_sizes;
};

std::vector<Size> parse_size_list(const std::string& token_list) {
    std::vector<Size> out;
    std::istringstream iss(token_list);
    std::string tok;
    while (iss >> tok) {
        int w = 0, h = 0;
        if (sscanf(tok.c_str(), "%dx%d", &w, &h) == 2 && w >= 64 && h >= 64 && w <= 4096 && h <= 4096) {
            bool dup = false;
            for (const auto& s : out) {
                if (s.w == w && s.h == h) dup = true;
            }
            if (!dup) out.push_back({w, h});
        }
    }
    return out;
}

std::vector<CameraSpec> load_camera_specs() {
    std::vector<CameraSpec> list;
    std::ifstream f(kCameraListPath);
    std::string line;
    while (std::getline(f, line)) {
        if (line.empty() || line[0] == '#') continue;
        const size_t bar = line.find('|');
        const std::string left = (bar == std::string::npos) ? line : line.substr(0, bar);
        const std::string right = (bar == std::string::npos) ? "" : line.substr(bar + 1);

        std::istringstream ls(left);
        CameraSpec spec;
        std::string facing;
        if (!(ls >> spec.id >> facing >> spec.orientation)) continue;
        spec.front = (facing == "front" || facing == "FRONT");
        spec.focal = spec.front ? 2.8f : 4.2f;
        std::string rest;
        std::getline(ls, rest);
        // Optional optics tokens: focal=4.2 sensor=4.8x3.6 flash=1
        std::istringstream rs(rest);
        std::string tok;
        std::string size_tokens;
        while (rs >> tok) {
            if (tok.rfind("focal=", 0) == 0) {
                float v = strtof(tok.c_str() + 6, nullptr);
                if (v > 0.5f && v < 100.0f) spec.focal = v;
            } else if (tok.rfind("sensor=", 0) == 0) {
                float sw = 0.0f, sh = 0.0f;
                if (sscanf(tok.c_str() + 7, "%fx%f", &sw, &sh) == 2 && sw > 0.5f && sh > 0.5f) {
                    spec.sensor_w = sw;
                    spec.sensor_h = sh;
                }
            } else if (tok.rfind("flash=", 0) == 0) {
                spec.flash = (tok.c_str()[6] == '1');
            } else {
                size_tokens += tok + " ";
            }
        }
        spec.preview_sizes = parse_size_list(size_tokens);
        spec.still_sizes = parse_size_list(right);
        if (spec.preview_sizes.empty()) {
            spec.preview_sizes = {{640, 480}, {320, 240}};
        }
        if (spec.still_sizes.empty()) {
            spec.still_sizes = {spec.preview_sizes.front()};
        }
        list.push_back(std::move(spec));
    }
    if (list.empty()) {
        list.push_back({"0", false, 90, 4.2f, 4.8f, 3.6f, true, {{640, 480}, {320, 240}}, {{640, 480}}});
        list.push_back({"1", true, 270, 2.8f, 3.6f, 2.7f, false, {{640, 480}, {320, 240}}, {{640, 480}}});
    }
    return list;
}

struct MetaEntry {
    size_t count = 0;
    std::vector<uint8_t> data;
};

struct Meta {
    std::map<uint32_t, MetaEntry> entries;

    template <typename T>
    void put(uint32_t tag, const std::vector<T>& v) {
        const auto* p = reinterpret_cast<const uint8_t*>(v.data());
        entries[tag] = {v.size(), std::vector<uint8_t>(p, p + v.size() * sizeof(T))};
    }
    void u8(uint32_t tag, std::vector<uint8_t> v) { put(tag, v); }
    void i32(uint32_t tag, std::vector<int32_t> v) { put(tag, v); }
    void i64(uint32_t tag, std::vector<int64_t> v) { put(tag, v); }
    void f32(uint32_t tag, std::vector<float> v) { put(tag, v); }

    template <typename T>
    T get(uint32_t tag, T fallback, size_t idx = 0) const {
        auto it = entries.find(tag);
        if (it == entries.end() || it->second.count <= idx) return fallback;
        T v{};
        std::memcpy(&v, it->second.data.data() + idx * sizeof(T), sizeof(T));
        return v;
    }

    CameraMetadata pack() const {
        size_t bytes = 0;
        for (const auto& kv : entries) {
            bytes += (kv.second.data.size() + 7u) & ~size_t(7u);
        }
        camera_metadata_t* m = allocate_camera_metadata(entries.size() + 1, bytes + 64);
        CameraMetadata out;
        if (!m) return out;
        for (const auto& kv : entries) {
            (void)add_camera_metadata_entry(m, kv.first, kv.second.data.data(), kv.second.count);
        }
        sort_camera_metadata(m);
        const auto* p = reinterpret_cast<const uint8_t*>(m);
        out.metadata.assign(p, p + get_camera_metadata_size(m));
        free_camera_metadata(m);
        return out;
    }

    static bool unpack(const CameraMetadata& in, Meta* out) {
        static const size_t kTypeSizes[] = {1, 4, 4, 8, 8, 8};
        if (in.metadata.empty()) return false;
        std::vector<uint64_t> aligned((in.metadata.size() + 7u) / 8u);
        std::memcpy(aligned.data(), in.metadata.data(), in.metadata.size());
        const auto* m = reinterpret_cast<const camera_metadata_t*>(aligned.data());
        if (validate_camera_metadata_structure(m, nullptr) != 0) return false;
        out->entries.clear();
        const size_t count = get_camera_metadata_entry_count(m);
        for (size_t i = 0; i < count; ++i) {
            camera_metadata_ro_entry_t e{};
            if (get_camera_metadata_ro_entry(m, i, &e) != 0 || e.type >= 6) return false;
            const size_t nbytes = e.count * kTypeSizes[e.type];
            out->entries[e.tag] = {e.count, std::vector<uint8_t>(e.data.u8, e.data.u8 + nbytes)};
        }
        return true;
    }
};

Meta build_characteristics(const CameraSpec& spec) {
    const Size big = spec.still_sizes.front();
    Meta m;
    m.u8(ANDROID_INFO_SUPPORTED_HARDWARE_LEVEL, {ANDROID_INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED});
    m.u8(ANDROID_COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, {ANDROID_COLOR_CORRECTION_ABERRATION_MODE_OFF});
    m.u8(ANDROID_CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, {ANDROID_CONTROL_AE_ANTIBANDING_MODE_AUTO});
    m.u8(ANDROID_CONTROL_AE_AVAILABLE_MODES, {ANDROID_CONTROL_AE_MODE_ON});
    m.i32(ANDROID_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, {15, 30, 30, 30});
    m.i32(ANDROID_CONTROL_AE_COMPENSATION_RANGE, {0, 0});
    m.put<camera_metadata_rational_t>(ANDROID_CONTROL_AE_COMPENSATION_STEP, {{0, 1}});
    m.u8(ANDROID_CONTROL_AE_LOCK_AVAILABLE, {ANDROID_CONTROL_AE_LOCK_AVAILABLE_FALSE});
    m.u8(ANDROID_CONTROL_AWB_LOCK_AVAILABLE, {ANDROID_CONTROL_AWB_LOCK_AVAILABLE_FALSE});
    m.u8(ANDROID_CONTROL_AF_AVAILABLE_MODES, {
        ANDROID_CONTROL_AF_MODE_OFF,
        ANDROID_CONTROL_AF_MODE_AUTO,
        ANDROID_CONTROL_AF_MODE_CONTINUOUS_VIDEO,
        ANDROID_CONTROL_AF_MODE_CONTINUOUS_PICTURE,
    });
    m.u8(ANDROID_CONTROL_AVAILABLE_EFFECTS, {ANDROID_CONTROL_EFFECT_MODE_OFF});
    m.u8(ANDROID_CONTROL_AVAILABLE_MODES, {ANDROID_CONTROL_MODE_AUTO});
    m.u8(ANDROID_CONTROL_AVAILABLE_SCENE_MODES, {ANDROID_CONTROL_SCENE_MODE_DISABLED});
    m.u8(ANDROID_CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, {ANDROID_CONTROL_VIDEO_STABILIZATION_MODE_OFF});
    m.u8(ANDROID_CONTROL_AWB_AVAILABLE_MODES, {ANDROID_CONTROL_AWB_MODE_AUTO});
    m.i32(ANDROID_CONTROL_MAX_REGIONS, {0, 0, 0});
    m.f32(ANDROID_CONTROL_ZOOM_RATIO_RANGE, {1.0f, kMaxZoom});
    m.u8(ANDROID_EDGE_AVAILABLE_EDGE_MODES, {ANDROID_EDGE_MODE_OFF});
    m.u8(ANDROID_FLASH_INFO_AVAILABLE, {uint8_t(spec.flash ? ANDROID_FLASH_INFO_AVAILABLE_TRUE : ANDROID_FLASH_INFO_AVAILABLE_FALSE)});
    m.u8(ANDROID_HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, {ANDROID_HOT_PIXEL_MODE_OFF});
    m.i32(ANDROID_JPEG_AVAILABLE_THUMBNAIL_SIZES, {0, 0, 160, 120, 320, 240});
    m.i32(ANDROID_JPEG_MAX_SIZE, {big.w * big.h + 131072});
    m.u8(ANDROID_LENS_FACING, {uint8_t(spec.front ? ANDROID_LENS_FACING_FRONT : ANDROID_LENS_FACING_BACK)});
    m.f32(ANDROID_LENS_INFO_AVAILABLE_FOCAL_LENGTHS, {spec.focal});
    m.f32(ANDROID_LENS_INFO_AVAILABLE_APERTURES, {2.0f});
    m.f32(ANDROID_LENS_INFO_AVAILABLE_FILTER_DENSITIES, {0.0f});
    m.u8(ANDROID_LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, {ANDROID_LENS_OPTICAL_STABILIZATION_MODE_OFF});
    m.u8(ANDROID_LENS_INFO_FOCUS_DISTANCE_CALIBRATION, {ANDROID_LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED});
    m.f32(ANDROID_LENS_INFO_MINIMUM_FOCUS_DISTANCE, {spec.front ? 0.0f : 10.0f});
    m.f32(ANDROID_LENS_INFO_HYPERFOCAL_DISTANCE, {spec.front ? 0.0f : 0.2f});
    m.u8(ANDROID_NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, {ANDROID_NOISE_REDUCTION_MODE_OFF});
    m.u8(ANDROID_REQUEST_AVAILABLE_CAPABILITIES, {ANDROID_REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
    m.i32(ANDROID_REQUEST_PARTIAL_RESULT_COUNT, {1});
    m.u8(ANDROID_REQUEST_PIPELINE_MAX_DEPTH, {4});
    m.i32(ANDROID_REQUEST_MAX_NUM_OUTPUT_STREAMS, {0, 3, 1});
    m.i32(ANDROID_REQUEST_MAX_NUM_INPUT_STREAMS, {0});
    m.f32(ANDROID_SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, {kMaxZoom});
    m.u8(ANDROID_SCALER_CROPPING_TYPE, {ANDROID_SCALER_CROPPING_TYPE_CENTER_ONLY});
    m.i32(ANDROID_SENSOR_AVAILABLE_TEST_PATTERN_MODES, {ANDROID_SENSOR_TEST_PATTERN_MODE_OFF});
    m.u8(ANDROID_SENSOR_INFO_TIMESTAMP_SOURCE, {ANDROID_SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN});
    m.i32(ANDROID_SENSOR_ORIENTATION, {spec.orientation});
    m.i32(ANDROID_SENSOR_INFO_ACTIVE_ARRAY_SIZE, {0, 0, big.w, big.h});
    m.i32(ANDROID_SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, {0, 0, big.w, big.h});
    m.i32(ANDROID_SENSOR_INFO_PIXEL_ARRAY_SIZE, {big.w, big.h});
    m.f32(ANDROID_SENSOR_INFO_PHYSICAL_SIZE, {spec.sensor_w, spec.sensor_h});
    m.i64(ANDROID_SENSOR_INFO_MAX_FRAME_DURATION, {200000000});
    m.u8(ANDROID_SHADING_AVAILABLE_MODES, {ANDROID_SHADING_MODE_OFF});
    m.u8(ANDROID_STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, {ANDROID_STATISTICS_FACE_DETECT_MODE_OFF});
    m.i32(ANDROID_STATISTICS_INFO_MAX_FACE_COUNT, {0});
    m.u8(ANDROID_STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES, {ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE_OFF});
    m.u8(ANDROID_STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES, {ANDROID_STATISTICS_LENS_SHADING_MAP_MODE_OFF});
    m.i32(ANDROID_SYNC_MAX_LATENCY, {ANDROID_SYNC_MAX_LATENCY_UNKNOWN});
    m.i32(ANDROID_TONEMAP_MAX_CURVE_POINTS, {0});
    m.u8(ANDROID_TONEMAP_AVAILABLE_TONE_MAP_MODES, {ANDROID_TONEMAP_MODE_FAST});

    std::vector<int32_t> configs;
    std::vector<int64_t> frame_dur, stall_dur;
    auto add_fmt = [&](int fmt, const std::vector<Size>& sizes, int64_t stall_ns) {
        for (const Size& s : sizes) {
            configs.insert(configs.end(), {fmt, s.w, s.h, ANDROID_SCALER_AVAILABLE_STREAM_CONFIGURATIONS_OUTPUT});
            frame_dur.insert(frame_dur.end(), {fmt, s.w, s.h, 33333333});
            stall_dur.insert(stall_dur.end(), {fmt, s.w, s.h, stall_ns});
        }
    };
    add_fmt(int(PixelFormat::IMPLEMENTATION_DEFINED), spec.preview_sizes, 0);
    add_fmt(int(PixelFormat::YCBCR_420_888), spec.preview_sizes, 0);
    add_fmt(int(PixelFormat::BLOB), spec.still_sizes, 300000000);
    m.i32(ANDROID_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, configs);
    m.i64(ANDROID_SCALER_AVAILABLE_MIN_FRAME_DURATIONS, frame_dur);
    m.i64(ANDROID_SCALER_AVAILABLE_STALL_DURATIONS, stall_dur);

    std::vector<int32_t> req_keys = {
        ANDROID_COLOR_CORRECTION_ABERRATION_MODE, ANDROID_CONTROL_AE_ANTIBANDING_MODE,
        ANDROID_CONTROL_AE_EXPOSURE_COMPENSATION, ANDROID_CONTROL_AE_LOCK, ANDROID_CONTROL_AE_MODE,
        ANDROID_CONTROL_AE_PRECAPTURE_TRIGGER, ANDROID_CONTROL_AE_TARGET_FPS_RANGE,
        ANDROID_CONTROL_AF_MODE, ANDROID_CONTROL_AF_TRIGGER, ANDROID_CONTROL_AWB_LOCK,
        ANDROID_CONTROL_AWB_MODE, ANDROID_CONTROL_CAPTURE_INTENT, ANDROID_CONTROL_EFFECT_MODE,
        ANDROID_CONTROL_MODE, ANDROID_CONTROL_SCENE_MODE, ANDROID_CONTROL_VIDEO_STABILIZATION_MODE,
        ANDROID_CONTROL_ZOOM_RATIO, ANDROID_FLASH_MODE, ANDROID_JPEG_ORIENTATION,
        ANDROID_JPEG_QUALITY, ANDROID_JPEG_THUMBNAIL_QUALITY, ANDROID_JPEG_THUMBNAIL_SIZE,
        ANDROID_LENS_FOCAL_LENGTH, ANDROID_LENS_OPTICAL_STABILIZATION_MODE,
        ANDROID_NOISE_REDUCTION_MODE, ANDROID_SCALER_CROP_REGION,
        ANDROID_SENSOR_TEST_PATTERN_MODE, ANDROID_STATISTICS_FACE_DETECT_MODE,
        ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE,
    };
    m.i32(ANDROID_REQUEST_AVAILABLE_REQUEST_KEYS, req_keys);
    req_keys.insert(req_keys.end(), {
        ANDROID_CONTROL_AE_STATE, ANDROID_CONTROL_AF_STATE, ANDROID_CONTROL_AWB_STATE,
        ANDROID_FLASH_STATE, ANDROID_LENS_STATE, ANDROID_REQUEST_PIPELINE_DEPTH,
        ANDROID_SENSOR_TIMESTAMP, ANDROID_STATISTICS_LENS_SHADING_MAP_MODE,
        ANDROID_STATISTICS_SCENE_FLICKER,
    });
    m.i32(ANDROID_REQUEST_AVAILABLE_RESULT_KEYS, req_keys);
    std::vector<int32_t> char_keys;
    for (const auto& kv : m.entries) char_keys.push_back(static_cast<int32_t>(kv.first));
    char_keys.push_back(ANDROID_REQUEST_AVAILABLE_CHARACTERISTICS_KEYS);
    m.i32(ANDROID_REQUEST_AVAILABLE_CHARACTERISTICS_KEYS, char_keys);
    return m;
}

Meta build_default_request(const CameraSpec& spec, RequestTemplate type) {
    const Size big = spec.still_sizes.front();
    const bool video = type == RequestTemplate::VIDEO_RECORD || type == RequestTemplate::VIDEO_SNAPSHOT;
    Meta m;
    m.u8(ANDROID_COLOR_CORRECTION_ABERRATION_MODE, {ANDROID_COLOR_CORRECTION_ABERRATION_MODE_OFF});
    m.u8(ANDROID_CONTROL_AE_ANTIBANDING_MODE, {ANDROID_CONTROL_AE_ANTIBANDING_MODE_AUTO});
    m.i32(ANDROID_CONTROL_AE_EXPOSURE_COMPENSATION, {0});
    m.u8(ANDROID_CONTROL_AE_LOCK, {ANDROID_CONTROL_AE_LOCK_OFF});
    m.u8(ANDROID_CONTROL_AE_MODE, {ANDROID_CONTROL_AE_MODE_ON});
    m.u8(ANDROID_CONTROL_AE_PRECAPTURE_TRIGGER, {ANDROID_CONTROL_AE_PRECAPTURE_TRIGGER_IDLE});
    m.i32(ANDROID_CONTROL_AE_TARGET_FPS_RANGE, {video ? 30 : 15, 30});
    m.u8(ANDROID_CONTROL_AF_MODE, {uint8_t(video ? ANDROID_CONTROL_AF_MODE_CONTINUOUS_VIDEO : ANDROID_CONTROL_AF_MODE_CONTINUOUS_PICTURE)});
    m.u8(ANDROID_CONTROL_AF_TRIGGER, {ANDROID_CONTROL_AF_TRIGGER_IDLE});
    m.u8(ANDROID_CONTROL_AWB_LOCK, {ANDROID_CONTROL_AWB_LOCK_OFF});
    m.u8(ANDROID_CONTROL_AWB_MODE, {ANDROID_CONTROL_AWB_MODE_AUTO});
    m.u8(ANDROID_CONTROL_EFFECT_MODE, {ANDROID_CONTROL_EFFECT_MODE_OFF});
    m.u8(ANDROID_CONTROL_MODE, {ANDROID_CONTROL_MODE_AUTO});
    m.u8(ANDROID_CONTROL_SCENE_MODE, {ANDROID_CONTROL_SCENE_MODE_DISABLED});
    m.u8(ANDROID_CONTROL_VIDEO_STABILIZATION_MODE, {ANDROID_CONTROL_VIDEO_STABILIZATION_MODE_OFF});
    m.f32(ANDROID_CONTROL_ZOOM_RATIO, {1.0f});
    m.u8(ANDROID_FLASH_MODE, {ANDROID_FLASH_MODE_OFF});
    m.i32(ANDROID_JPEG_ORIENTATION, {0});
    m.u8(ANDROID_JPEG_QUALITY, {90});
    m.u8(ANDROID_JPEG_THUMBNAIL_QUALITY, {85});
    m.i32(ANDROID_JPEG_THUMBNAIL_SIZE, {160, 120});
    m.f32(ANDROID_LENS_FOCAL_LENGTH, {spec.focal});
    m.u8(ANDROID_LENS_OPTICAL_STABILIZATION_MODE, {ANDROID_LENS_OPTICAL_STABILIZATION_MODE_OFF});
    m.u8(ANDROID_NOISE_REDUCTION_MODE, {ANDROID_NOISE_REDUCTION_MODE_OFF});
    m.i32(ANDROID_SCALER_CROP_REGION, {0, 0, big.w, big.h});
    m.i32(ANDROID_SENSOR_TEST_PATTERN_MODE, {ANDROID_SENSOR_TEST_PATTERN_MODE_OFF});
    m.u8(ANDROID_STATISTICS_FACE_DETECT_MODE, {ANDROID_STATISTICS_FACE_DETECT_MODE_OFF});
    m.u8(ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE, {ANDROID_STATISTICS_HOT_PIXEL_MAP_MODE_OFF});
    uint8_t intent = ANDROID_CONTROL_CAPTURE_INTENT_PREVIEW;
    if (type == RequestTemplate::STILL_CAPTURE) intent = ANDROID_CONTROL_CAPTURE_INTENT_STILL_CAPTURE;
    else if (type == RequestTemplate::VIDEO_RECORD) intent = ANDROID_CONTROL_CAPTURE_INTENT_VIDEO_RECORD;
    else if (type == RequestTemplate::VIDEO_SNAPSHOT) intent = ANDROID_CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT;
    m.u8(ANDROID_CONTROL_CAPTURE_INTENT, {intent});
    return m;
}

struct WireFrameHeader {
    uint32_t kind;     // 0=none/denied, 1=NV21/NV12 Y+interleaved UV, 2=JPEG
    uint32_t w;
    uint32_t h;
    uint32_t cr_first; // 1 for NV21 (V then U), 0 for NV12 (U then V)
    uint32_t bytes;
};

// One subscription per open camera. The receiver owns socket reads and
// overwrites a single preview slot. JPEG replies have a separate slot and
// cannot be overwritten by incoming previews.
class HostCameraLink {
    struct Packet {
        WireFrameHeader header{};
        std::vector<uint8_t> data;
        bool ready = false;
    };
    const std::string camera_id_;
    std::mutex mu_;
    std::condition_variable cv_;
    std::thread receiver_;
    int fd_ = -1;
    bool ended_ = false, stopped_ = false;
    Packet preview_, photo_;
    int64_t next_reconnect_ns_ = 0;

    void receive(int fd) {
        std::vector<uint8_t> data;
        for (;;) {
            WireFrameHeader h{};
            if (!hw_read_exact(fd, &h, sizeof h) || h.kind > 2 || h.bytes > kMaxPayloadBytes) break;
            if (h.kind == 1 && (!h.w || !h.h || h.w > 16384 || h.h > 16384 ||
                    h.bytes < uint64_t(h.w) * h.h * 3 / 2)) break;
            data.resize(h.bytes);
            if (h.bytes && !hw_read_exact(fd, data.data(), data.size())) break;
            {
                std::lock_guard<std::mutex> lock(mu_);
                if (ended_ || stopped_) break;
                auto& slot = h.kind == 1 ? preview_ : photo_;
                slot.header = h;
                slot.data.swap(data);
                slot.ready = true;
            }
            cv_.notify_all();
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            ended_ = true;
            preview_.ready = photo_.ready = false;
        }
        cv_.notify_all();
    }

    // Only the capture worker opens or closes an fd. Binder may interrupt
    // a pending read using shutdown(), never close a potentially reused fd.
    bool connect_if_needed() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (stopped_) return false;
            if (fd_ >= 0 && !ended_) return true;
        }
        disconnect();
        const int64_t now = now_mono_ns();
        if (now < next_reconnect_ns_) return false;
        next_reconnect_ns_ = now + 500000000LL;
        hw_bridge_desc_t desc;
        if (!hw_read_bridge_descriptor(&desc) || desc.camera_port <= 0) return false;
        int fd = hw_connect_loopback(desc.camera_port, 5, 3);
        if (fd < 0) return false;
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (stopped_) { close(fd); return false; }
            fd_ = fd;
            ended_ = false;
        }
        std::string cmd = "OPEN " + std::string(desc.run_id) + " " + camera_id_ + "\n";
        char line[256];
        if (!hw_write_all(fd, cmd.data(), cmd.size()) || hw_read_line(fd, line, sizeof line) <= 0 ||
            strncmp(line, "OK ", 3) != 0 || !hw_write_all(fd, "STREAM\n", 7)) {
            disconnect();
            return false;
        }
        receiver_ = std::thread([this, fd] { receive(fd); });
        return true;
    }

public:
    std::vector<uint8_t> payload;
    explicit HostCameraLink(std::string camera_id) : camera_id_(std::move(camera_id)) {}
    ~HostCameraLink() { disconnect(); }

    void interrupt(bool stop) {
        {
            std::lock_guard<std::mutex> lock(mu_);
            stopped_ |= stop;
            ended_ = true;
            if (fd_ >= 0) shutdown(fd_, SHUT_RDWR);
        }
        cv_.notify_all();
    }

    void disconnect() {
        interrupt(false);
        if (receiver_.joinable()) receiver_.join();
        std::lock_guard<std::mutex> lock(mu_);
        if (fd_ >= 0) close(fd_);
        fd_ = -1;
        preview_.ready = photo_.ready = false;
    }

    WireFrameHeader request(const std::string& still = {}) {
        if (!connect_if_needed()) return {};
        if (!still.empty()) {
            const auto wire = still + "\n";
            if (!hw_write_all(fd_, wire.data(), wire.size())) {
                disconnect();
                return {};
            }
        }
        auto& slot = still.empty() ? preview_ : photo_;
        std::unique_lock<std::mutex> lock(mu_);
        const auto limit = std::chrono::milliseconds(still.empty() ? 500 : 5000);
        if (!cv_.wait_for(lock, limit, [&] { return ended_ || slot.ready; })) {
            // A late JPEG must never satisfy a subsequent request.
            if (!still.empty()) {
                lock.unlock();
                disconnect();
            }
            return {};
        }
        if (ended_) return {};
        payload.swap(slot.data);
        slot.ready = false;
        return slot.header;
    }
};

struct FrameView {
    const uint8_t* y = nullptr;
    const uint8_t* uv = nullptr;
    int w = 0;
    int h = 0;
    int cr_first = 1;
};

static inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

void draw_rgba(uint8_t* dst, int stride_bytes, int w, int h, const FrameView& f) {
    if (!f.y || f.w <= 0 || f.h <= 0) {
        for (int y = 0; y < h; ++y) {
            uint8_t* row = dst + size_t(y) * stride_bytes;
            for (int x = 0; x < w; ++x) {
                row[x * 4 + 0] = 0;
                row[x * 4 + 1] = 0;
                row[x * 4 + 2] = 0;
                row[x * 4 + 3] = 255;
            }
        }
        return;
    }
    const int cb_off = f.cr_first ? 1 : 0;
    const int cr_off = 1 - cb_off;
    for (int y = 0; y < h; ++y) {
        const int sy = (y * f.h) / h;
        const uint8_t* yrow = f.y + size_t(sy) * f.w;
        const uint8_t* uvrow = f.uv + size_t(sy / 2) * f.w;
        uint8_t* out = dst + size_t(y) * stride_bytes;
        for (int x = 0; x < w; ++x) {
            const int sx = (x * f.w) / w;
            const int uv_i = sx & ~1;
            const int l = int(yrow[sx]) * 1024;
            const int u = int(uvrow[uv_i + cb_off]) - 128;
            const int v = int(uvrow[uv_i + cr_off]) - 128;
            out[x * 4 + 0] = clamp_u8((l + 1436 * v) >> 10);
            out[x * 4 + 1] = clamp_u8((l - 352 * u - 731 * v) >> 10);
            out[x * 4 + 2] = clamp_u8((l + 1815 * u) >> 10);
            out[x * 4 + 3] = 255;
        }
    }
}

void draw_yuv(const AHardwareBuffer_Planes& pl, int w, int h, const FrameView& f) {
    auto* yo = static_cast<uint8_t*>(pl.planes[0].data);
    if (!f.y || f.w <= 0 || f.h <= 0) {
        for (int y = 0; y < h; ++y) {
            std::memset(yo + size_t(y) * pl.planes[0].rowStride, 0, size_t(w));
        }
        for (int k = 1; k < 3; ++k) {
            auto* p = static_cast<uint8_t*>(pl.planes[k].data);
            for (int y = 0; y < h / 2; ++y) {
                for (int x = 0; x < w / 2; ++x) {
                    p[size_t(y) * pl.planes[k].rowStride + size_t(x) * pl.planes[k].pixelStride] = 128;
                }
            }
        }
        return;
    }
    const bool same = (w == f.w && h == f.h);
    for (int y = 0; y < h; ++y) {
        const int sy = same ? y : (y * f.h) / h;
        const uint8_t* src = f.y + size_t(sy) * f.w;
        uint8_t* dst = yo + size_t(y) * pl.planes[0].rowStride;
        if (same) {
            std::memcpy(dst, src, size_t(w));
        } else {
            for (int x = 0; x < w; ++x) dst[x] = src[(x * f.w) / w];
        }
    }
    const int cb_off = f.cr_first ? 1 : 0;
    const int cr_off = 1 - cb_off;
    const size_t u_ps = pl.planes[1].pixelStride;
    const size_t v_ps = pl.planes[2].pixelStride;
    for (int y = 0; y < h / 2; ++y) {
        const int sy = (y * 2 * f.h) / h;
        const uint8_t* uvsrc = f.uv + size_t(sy / 2) * f.w;
        auto* udst = static_cast<uint8_t*>(pl.planes[1].data) + size_t(y) * pl.planes[1].rowStride;
        auto* vdst = static_cast<uint8_t*>(pl.planes[2].data) + size_t(y) * pl.planes[2].rowStride;
        for (int x = 0; x < w / 2; ++x) {
            const int sx = ((x * 2 * f.w) / w) & ~1;
            udst[size_t(x) * u_ps] = uvsrc[sx + cb_off];
            vdst[size_t(x) * v_ps] = uvsrc[sx + cr_off];
        }
    }
}

struct CaptureJob {
    int frame_number = 0;
    std::vector<StreamBuffer> outputs;
    Meta settings;
};

class CameraSession : public BnCameraDeviceSession {
    const CameraSpec spec_;
    std::shared_ptr<ICameraDeviceCallback> cb_;
    HostCameraLink link_;

    std::mutex mu_;
    std::condition_variable cv_;
    std::deque<CaptureJob> queue_;
    bool busy_ = false;
    bool closed_ = false;
    bool flushing_ = false;
    std::map<int, Stream> streams_;
    std::map<std::pair<int, int64_t>, AHardwareBuffer*> buffers_;
    Meta last_settings_;
    std::thread worker_;
    bool af_locked_ = false;

public:
    CameraSession(const CameraSpec& spec, std::shared_ptr<ICameraDeviceCallback> cb)
        : spec_(spec), cb_(std::move(cb)), link_(spec.id) {}

    ~CameraSession() override { stop(); }

    void start() {
        worker_ = std::thread([this] { worker_loop(); });
    }

    void stop() {
        {
            std::lock_guard<std::mutex> l(mu_);
            if (closed_) return;
            closed_ = true;
            flushing_ = true;
        }
        cv_.notify_all();
        link_.interrupt(true);
        if (worker_.joinable()) worker_.join();
        for (auto& kv : buffers_) AHardwareBuffer_release(kv.second);
        buffers_.clear();
        link_.disconnect();
    }

    ScopedAStatus close() override {
        stop();
        return ScopedAStatus::ok();
    }

    ScopedAStatus configureStreams(const StreamConfiguration& in, std::vector<HalStream>* out) override {
        wait_idle();
        std::lock_guard<std::mutex> l(mu_);
        if (in.streams.empty()) return fail_status(Status::ILLEGAL_ARGUMENT);
        std::map<int32_t, Stream> next_streams;
        std::vector<HalStream> next_out;
        next_out.reserve(in.streams.size());
        for (const Stream& s : in.streams) {
            if (s.streamType != StreamType::OUTPUT) return fail_status(Status::ILLEGAL_ARGUMENT);
            HalStream h;
            h.id = s.id;
            h.overrideFormat = s.format;
            h.producerUsage = BufferUsage(int64_t(BufferUsage::CPU_WRITE_OFTEN) | int64_t(BufferUsage::CAMERA_OUTPUT));
            h.consumerUsage = BufferUsage(0);
            h.maxBuffers = 4;
            h.overrideDataSpace = s.dataSpace;
            h.supportOffline = false;
            if (s.format == PixelFormat::IMPLEMENTATION_DEFINED) {
                h.overrideFormat = PixelFormat::RGBA_8888;
            } else if (s.format != PixelFormat::BLOB && s.format != PixelFormat::YCBCR_420_888 &&
                       s.format != PixelFormat::YV12 && s.format != PixelFormat::RGBA_8888) {
                return fail_status(Status::ILLEGAL_ARGUMENT);
            }
            Stream copy = s;
            copy.format = h.overrideFormat;
            copy.usage = BufferUsage(int64_t(s.usage) | int64_t(h.producerUsage));
            next_streams[s.id] = copy;
            next_out.push_back(std::move(h));
        }
        // Release cached buffers only for streams removed or reconfigured with different geometry/format.
        for (auto it = buffers_.begin(); it != buffers_.end();) {
            const int32_t sid = it->first.first;
            auto old_s = streams_.find(sid);
            auto new_s = next_streams.find(sid);
            const bool keep = (new_s != next_streams.end()) && (old_s != streams_.end()) &&
                              old_s->second.width == new_s->second.width &&
                              old_s->second.height == new_s->second.height &&
                              old_s->second.format == new_s->second.format &&
                              old_s->second.bufferSize == new_s->second.bufferSize;
            if (!keep) {
                AHardwareBuffer_release(it->second);
                it = buffers_.erase(it);
            } else {
                ++it;
            }
        }
        streams_ = std::move(next_streams);
        *out = std::move(next_out);
        LOGI("Camera %s configured %zu stream(s) (retained %zu buffers)",
             spec_.id.c_str(), streams_.size(), buffers_.size());
        return ScopedAStatus::ok();
    }

    ScopedAStatus constructDefaultRequestSettings(RequestTemplate type, CameraMetadata* out) override {
        if (type == RequestTemplate::MANUAL || type == RequestTemplate::ZERO_SHUTTER_LAG) {
            return fail_status(Status::ILLEGAL_ARGUMENT);
        }
        *out = build_default_request(spec_, type).pack();
        return ScopedAStatus::ok();
    }

    ScopedAStatus flush() override {
        {
            std::lock_guard<std::mutex> l(mu_);
            flushing_ = true;
        }
        cv_.notify_all();
        link_.interrupt(false);
        wait_idle();
        std::lock_guard<std::mutex> l(mu_);
        if (!closed_) flushing_ = false;
        return ScopedAStatus::ok();
    }

    ScopedAStatus make_empty_mq(MQDescriptor<int8_t, SynchronizedReadWrite>* out) {
        int fd = int(syscall(__NR_memfd_create, "cam-mq", 1u));
        if (fd < 0 || ftruncate(fd, 4096) != 0) {
            if (fd >= 0) ::close(fd);
            return fail_status(Status::INTERNAL_ERROR);
        }
        const int64_t regions[4][2] = {{0, 8}, {8, 8}, {16, 0}, {24, 4}};
        for (const auto& r : regions) {
            GrantorDescriptor g;
            g.fdIndex = 0;
            g.offset = int32_t(r[0]);
            g.extent = r[1];
            out->grantors.push_back(g);
        }
        out->handle.fds.emplace_back(ndk::ScopedFileDescriptor(fd));
        out->quantum = 1;
        out->flags = 1;
        return ScopedAStatus::ok();
    }

    ScopedAStatus getCaptureRequestMetadataQueue(MQDescriptor<int8_t, SynchronizedReadWrite>* out) override {
        return make_empty_mq(out);
    }

    ScopedAStatus getCaptureResultMetadataQueue(MQDescriptor<int8_t, SynchronizedReadWrite>* out) override {
        return make_empty_mq(out);
    }

    ScopedAStatus isReconfigurationRequired(const CameraMetadata&, const CameraMetadata&, bool* out) override {
        *out = false;
        return ScopedAStatus::ok();
    }

    ScopedAStatus processCaptureRequest(const std::vector<CaptureRequest>& in,
                                        const std::vector<BufferCache>& gone,
                                        int32_t* done) override {
        *done = 0;
        std::unique_lock<std::mutex> l(mu_);
        for (const BufferCache& bc : gone) {
            auto it = buffers_.find({bc.streamId, bc.bufferId});
            if (it != buffers_.end()) {
                AHardwareBuffer_release(it->second);
                buffers_.erase(it);
            }
        }
        for (const CaptureRequest& r : in) {
            cv_.wait(l, [&] { return queue_.size() < 4 || closed_; });
            if (closed_) return fail_status(Status::INTERNAL_ERROR);
            if (!r.settings.metadata.empty() && !Meta::unpack(r.settings, &last_settings_)) {
                return fail_status(Status::ILLEGAL_ARGUMENT);
            }
            if (last_settings_.entries.empty() || r.outputBuffers.empty()) {
                return fail_status(Status::ILLEGAL_ARGUMENT);
            }
            CaptureJob job;
            job.frame_number = r.frameNumber;
            job.settings = last_settings_;
            for (const StreamBuffer& b : r.outputBuffers) {
                auto sit = streams_.find(b.streamId);
                if (sit == streams_.end()) return fail_status(Status::ILLEGAL_ARGUMENT);
                if (!buffers_.count({b.streamId, b.bufferId})) {
                    AHardwareBuffer* hb = import_buffer(sit->second, b.buffer);
                    if (!hb) return fail_status(Status::INTERNAL_ERROR);
                    buffers_[{b.streamId, b.bufferId}] = hb;
                }
                StreamBuffer mine;
                mine.streamId = b.streamId;
                mine.bufferId = b.bufferId;
                mine.status = BufferStatus::OK;
                if (!b.acquireFence.fds.empty()) {
                    mine.acquireFence.fds.push_back(b.acquireFence.fds[0].dup());
                }
                job.outputs.push_back(std::move(mine));
            }
            queue_.push_back(std::move(job));
            cv_.notify_all();
            ++(*done);
        }
        return ScopedAStatus::ok();
    }

    ScopedAStatus signalStreamFlush(const std::vector<int32_t>&, int32_t) override { return ScopedAStatus::ok(); }
    ScopedAStatus switchToOffline(const std::vector<int32_t>&, CameraOfflineSessionInfo*,
                                  std::shared_ptr<ICameraOfflineSession>*) override {
        return fail_status(Status::ILLEGAL_ARGUMENT);
    }
    ScopedAStatus repeatingRequestEnd(int32_t, const std::vector<int32_t>&) override { return ScopedAStatus::ok(); }

private:
    void wait_idle() {
        std::unique_lock<std::mutex> l(mu_);
        cv_.wait(l, [&] { return closed_ || (queue_.empty() && !busy_); });
    }

    static AHardwareBuffer* import_buffer(const Stream& s, const NativeHandle& in) {
        const size_t nf = in.fds.size(), ni = in.ints.size();
        if (!nf && !ni) return nullptr;
        std::vector<int> raw(3 + nf + ni);
        auto* h = reinterpret_cast<native_handle_t*>(raw.data());
        h->version = sizeof(native_handle_t);
        h->numFds = int(nf);
        h->numInts = int(ni);
        for (size_t i = 0; i < nf; ++i) h->data[i] = in.fds[i].get();
        for (size_t i = 0; i < ni; ++i) h->data[nf + i] = in.ints[i];

        AHardwareBuffer_Desc d{};
        const bool is_blob = (s.format == PixelFormat::BLOB);
        d.width = uint32_t(is_blob ? s.bufferSize : s.width);
        d.height = uint32_t(is_blob ? 1 : s.height);
        d.layers = 1;
        d.format = uint32_t(s.format);
        d.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
        d.stride = d.width;
        AHardwareBuffer* out = nullptr;
        int rc = AHardwareBuffer_createFromHandle(&d, h, 3 /* AHARDWAREBUFFER_CREATE_FROM_HANDLE_METHOD_CLONE */, &out);
        if (rc != 0) LOGW("AHardwareBuffer_createFromHandle(%ux%u fmt=0x%x) failed: %d", d.width, d.height, d.format, rc);
        return rc == 0 ? out : nullptr;
    }

    void worker_loop() {
        for (;;) {
            CaptureJob job;
            {
                std::unique_lock<std::mutex> l(mu_);
                cv_.wait(l, [&] { return closed_ || !queue_.empty(); });
                if (queue_.empty()) return;
                job = std::move(queue_.front());
                queue_.pop_front();
                busy_ = true;
            }
            process_job(job);
            {
                std::lock_guard<std::mutex> l(mu_);
                busy_ = false;
            }
            cv_.notify_all();
        }
    }

    static NotifyMsg make_error(int frame, int stream, ErrorCode code) {
        ErrorMsg e;
        e.frameNumber = frame;
        e.errorStreamId = stream;
        e.errorCode = code;
        NotifyMsg m;
        m.set<NotifyMsg::error>(e);
        return m;
    }

    void finish_job(CaptureJob& j, CameraMetadata meta, int partial) {
        CaptureResult r;
        r.frameNumber = j.frame_number;
        r.fmqResultSize = 0;
        r.result = std::move(meta);
        r.outputBuffers = std::move(j.outputs);
        r.inputBuffer.streamId = -1;
        r.inputBuffer.bufferId = 0;
        r.partialResult = partial;
        std::vector<CaptureResult> all;
        all.push_back(std::move(r));
        cb_->processCaptureResult(all);
    }

    void abort_job(CaptureJob& j) {
        cb_->notify({make_error(j.frame_number, -1, ErrorCode::ERROR_REQUEST)});
        for (StreamBuffer& b : j.outputs) {
            b.status = BufferStatus::ERROR;
            b.releaseFence = std::move(b.acquireFence);
            b.acquireFence = NativeHandle();
        }
        finish_job(j, CameraMetadata(), 0);
    }

    void process_job(CaptureJob& j) {
        bool is_flushing = false;
        bool need_blob = false, need_preview = false;
        {
            std::lock_guard<std::mutex> l(mu_);
            is_flushing = flushing_;
            for (const auto& b : j.outputs) {
                auto it = streams_.find(b.streamId);
                if (it != streams_.end()) {
                    if (it->second.format == PixelFormat::BLOB) need_blob = true;
                    else need_preview = true;
                }
            }
        }
        if (is_flushing) {
            abort_job(j);
            return;
        }

        const int64_t t0 = now_mono_ns();
        std::vector<uint8_t> yuv_bytes;
        FrameView fv;
        if (need_preview || !need_blob) {
            WireFrameHeader hdr = link_.request();
            if (hdr.kind == 1 && hdr.w > 0 && hdr.h > 0 &&
                hdr.bytes >= uint32_t(hdr.w * hdr.h * 3 / 2)) {
                yuv_bytes.swap(link_.payload);
                fv = {yuv_bytes.data(), yuv_bytes.data() + size_t(hdr.w) * hdr.h,
                      int(hdr.w), int(hdr.h), int(hdr.cr_first)};
            } else {
                const int64_t rest = 33000000LL - (now_mono_ns() - t0);
                if (rest > 0) {
                    std::unique_lock<std::mutex> lock(mu_);
                    cv_.wait_for(lock, std::chrono::nanoseconds(rest), [&] { return flushing_ || closed_; });
                }
            }
        }

        const int64_t ts = now_mono_ns();
        ShutterMsg sm;
        sm.frameNumber = j.frame_number;
        sm.timestamp = ts;
        sm.readoutTimestamp = ts;
        NotifyMsg shutter;
        shutter.set<NotifyMsg::shutter>(sm);
        cb_->notify({shutter});

        std::vector<NotifyMsg> buf_errors;
        for (StreamBuffer& b : j.outputs) {
            bool fence_ok = true;
            if (!b.acquireFence.fds.empty()) {
                pollfd p = {b.acquireFence.fds[0].get(), POLLIN, 0};
                int pr = 0;
                do {
                    pr = poll(&p, 1, 1000);
                } while (pr < 0 && errno == EINTR);
                if (pr > 0 && (p.revents & POLLIN) && !(p.revents & (POLLERR | POLLNVAL))) {
                    b.acquireFence = NativeHandle();
                } else {
                    fence_ok = false;
                    b.releaseFence = std::move(b.acquireFence);
                    b.acquireFence = NativeHandle();
                }
            }
            if (!fence_ok) {
                b.status = BufferStatus::ERROR;
                buf_errors.push_back(make_error(j.frame_number, b.streamId, ErrorCode::ERROR_BUFFER));
                continue;
            }
            Stream s;
            AHardwareBuffer* hb = nullptr;
            {
                std::lock_guard<std::mutex> l(mu_);
                auto sit = streams_.find(b.streamId);
                if (sit != streams_.end()) s = sit->second;
                auto bit = buffers_.find({b.streamId, b.bufferId});
                if (bit != buffers_.end()) {
                    hb = bit->second;
                    AHardwareBuffer_acquire(hb);
                }
            }
            bool ok = false;
            if (hb) {
                ok = (s.format == PixelFormat::BLOB) ? write_still(hb, s, j.settings) : write_preview(hb, s, fv);
                AHardwareBuffer_release(hb);
            }
            if (!ok) {
                b.status = BufferStatus::ERROR;
                buf_errors.push_back(make_error(j.frame_number, b.streamId, ErrorCode::ERROR_BUFFER));
            }
        }
        if (!buf_errors.empty()) cb_->notify(buf_errors);

        Meta r = j.settings;
        const uint8_t af = r.get<uint8_t>(ANDROID_CONTROL_AF_MODE, 0);
        const uint8_t trig = r.get<uint8_t>(ANDROID_CONTROL_AF_TRIGGER, 0);
        if (trig == ANDROID_CONTROL_AF_TRIGGER_START) af_locked_ = true;
        if (trig == ANDROID_CONTROL_AF_TRIGGER_CANCEL) af_locked_ = false;
        r.u8(ANDROID_CONTROL_AF_STATE, {uint8_t(
            af == ANDROID_CONTROL_AF_MODE_OFF ? ANDROID_CONTROL_AF_STATE_INACTIVE
            : af_locked_ ? ANDROID_CONTROL_AF_STATE_FOCUSED_LOCKED
            : af == ANDROID_CONTROL_AF_MODE_AUTO ? ANDROID_CONTROL_AF_STATE_INACTIVE
            : ANDROID_CONTROL_AF_STATE_PASSIVE_FOCUSED
        )});
        r.u8(ANDROID_CONTROL_AE_STATE, {ANDROID_CONTROL_AE_STATE_CONVERGED});
        r.u8(ANDROID_CONTROL_AWB_STATE, {ANDROID_CONTROL_AWB_STATE_CONVERGED});
        r.u8(ANDROID_FLASH_STATE, {ANDROID_FLASH_STATE_UNAVAILABLE});
        r.u8(ANDROID_LENS_STATE, {ANDROID_LENS_STATE_STATIONARY});
        r.u8(ANDROID_REQUEST_PIPELINE_DEPTH, {4});
        r.i64(ANDROID_SENSOR_TIMESTAMP, {ts});
        r.u8(ANDROID_STATISTICS_LENS_SHADING_MAP_MODE, {ANDROID_STATISTICS_LENS_SHADING_MAP_MODE_OFF});
        r.u8(ANDROID_STATISTICS_SCENE_FLICKER, {ANDROID_STATISTICS_SCENE_FLICKER_NONE});
        finish_job(j, r.pack(), 1);
    }

    static bool write_preview(AHardwareBuffer* hb, const Stream& s, const FrameView& f) {
        if (s.format == PixelFormat::RGBA_8888) {
            void* p = nullptr;
            int32_t bpp = 0, bps = 0;
            int rc = AHardwareBuffer_lockAndGetInfo(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &p, &bpp, &bps);
            if (rc != 0) rc = AHardwareBuffer_lock(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &p);
            if (rc != 0 || !p) return false;
            draw_rgba(static_cast<uint8_t*>(p), bps > 0 ? bps : s.width * 4, s.width, s.height, f);
        } else {
            AHardwareBuffer_Planes pl{};
            if (AHardwareBuffer_lockPlanes(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pl) != 0) {
                return false;
            }
            if (pl.planeCount == 3) draw_yuv(pl, s.width, s.height, f);
        }
        return AHardwareBuffer_unlock(hb, nullptr) == 0;
    }

    bool write_still(AHardwareBuffer* hb, const Stream& s, const Meta& m) {
        const int quality = m.get<uint8_t>(ANDROID_JPEG_QUALITY, 90);
        const int orientation = m.get<int32_t>(ANDROID_JPEG_ORIENTATION, 0);
        const WireFrameHeader hdr = link_.request(
            "STILL " + std::to_string(quality) + " " + std::to_string(orientation));
        struct CameraBlobTail {
            int32_t id = 0xff; // CAMERA_JPEG_BLOB_ID
            int32_t size = 0;
        } tail;
        if (hdr.kind != 2 || hdr.bytes == 0 || size_t(hdr.bytes) + sizeof(tail) > size_t(s.bufferSize)) {
            LOGW("STILL unavailable: kind=%u bytes=%u bufSize=%d", hdr.kind, hdr.bytes, s.bufferSize);
            return false;
        }
        void* p = nullptr;
        if (AHardwareBuffer_lock(hb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &p) != 0 || !p) {
            return false;
        }
        tail.size = int32_t(hdr.bytes);
        std::memcpy(p, link_.payload.data(), hdr.bytes);
        std::memcpy(static_cast<uint8_t*>(p) + s.bufferSize - sizeof(tail), &tail, sizeof(tail));
        return AHardwareBuffer_unlock(hb, nullptr) == 0;
    }
};

class CameraDeviceImpl : public BnCameraDevice {
    const CameraSpec spec_;
    std::mutex mu_;
    std::weak_ptr<CameraSession> active_;

public:
    explicit CameraDeviceImpl(CameraSpec spec) : spec_(std::move(spec)) {}

    ScopedAStatus getCameraCharacteristics(CameraMetadata* out) override {
        *out = build_characteristics(spec_).pack();
        return ScopedAStatus::ok();
    }
    ScopedAStatus getPhysicalCameraCharacteristics(const std::string&, CameraMetadata*) override {
        return fail_status(Status::ILLEGAL_ARGUMENT);
    }
    ScopedAStatus getResourceCost(CameraResourceCost* out) override {
        out->resourceCost = 100;
        return ScopedAStatus::ok();
    }
    ScopedAStatus isStreamCombinationSupported(const StreamConfiguration& in, bool* out) override {
        int stills = 0, previews = 0;
        *out = !in.streams.empty();
        for (const auto& s : in.streams) {
            if (s.streamType != StreamType::OUTPUT) *out = false;
            const bool is_blob = (s.format == PixelFormat::BLOB);
            ++(is_blob ? stills : previews);
            bool known = false;
            for (const Size& z : (is_blob ? spec_.still_sizes : spec_.preview_sizes)) {
                if (z.w == s.width && z.h == s.height) known = true;
            }
            if (!known || !(is_blob || s.format == PixelFormat::IMPLEMENTATION_DEFINED ||
                            s.format == PixelFormat::YCBCR_420_888)) {
                *out = false;
            }
        }
        if (stills > 1 || previews > 3) *out = false;
        return ScopedAStatus::ok();
    }
    ScopedAStatus open(const std::shared_ptr<ICameraDeviceCallback>& cb,
                       std::shared_ptr<ICameraDeviceSession>* out) override {
        if (!cb) return fail_status(Status::ILLEGAL_ARGUMENT);
        std::lock_guard<std::mutex> l(mu_);
        if (auto prev = active_.lock()) prev->stop();
        auto sess = ndk::SharedRefBase::make<CameraSession>(spec_, cb);
        sess->start();
        active_ = sess;
        *out = sess;
        return ScopedAStatus::ok();
    }
    ScopedAStatus openInjectionSession(const std::shared_ptr<ICameraDeviceCallback>&,
                                       std::shared_ptr<ICameraInjectionSession>*) override {
        return fail_status(Status::OPERATION_NOT_SUPPORTED);
    }
    ScopedAStatus setTorchMode(bool) override { return fail_status(Status::OPERATION_NOT_SUPPORTED); }
    ScopedAStatus turnOnTorchWithStrengthLevel(int32_t) override { return fail_status(Status::OPERATION_NOT_SUPPORTED); }
    ScopedAStatus getTorchStrengthLevel(int32_t*) override { return fail_status(Status::OPERATION_NOT_SUPPORTED); }
};

class CameraProviderImpl : public BnCameraProvider {
    std::map<std::string, std::shared_ptr<CameraDeviceImpl>> devices_;

public:
    CameraProviderImpl() {
        int idx = 0;
        for (const auto& spec : load_camera_specs()) {
            const std::string key = "device@1.1/internal/" + std::to_string(idx++);
            devices_[key] = ndk::SharedRefBase::make<CameraDeviceImpl>(spec);
        }
        LOGI("Registered %zu virtual camera device(s)", devices_.size());
    }

    ScopedAStatus setCallback(const std::shared_ptr<ICameraProviderCallback>&) override {
        return ScopedAStatus::ok();
    }
    ScopedAStatus getVendorTags(std::vector<VendorTagSection>* out) override {
        out->clear();
        return ScopedAStatus::ok();
    }
    ScopedAStatus getCameraIdList(std::vector<std::string>* out) override {
        out->clear();
        for (const auto& kv : devices_) out->push_back(kv.first);
        return ScopedAStatus::ok();
    }
    ScopedAStatus getCameraDeviceInterface(const std::string& name,
                                           std::shared_ptr<ICameraDevice>* out) override {
        auto it = devices_.find(name);
        if (it == devices_.end()) return fail_status(Status::ILLEGAL_ARGUMENT);
        *out = it->second;
        return ScopedAStatus::ok();
    }
    ScopedAStatus notifyDeviceStateChange(int64_t) override { return ScopedAStatus::ok(); }
    ScopedAStatus getConcurrentCameraIds(std::vector<ConcurrentCameraIdCombination>* out) override {
        out->clear();
        return ScopedAStatus::ok();
    }
    ScopedAStatus isConcurrentStreamCombinationSupported(const std::vector<CameraIdAndStreamCombination>&,
                                                         bool* out) override {
        *out = false;
        return ScopedAStatus::ok();
    }
};

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    ABinderProcess_setThreadPoolMaxThreadCount(6);
    ABinderProcess_startThreadPool();
    auto provider = ndk::SharedRefBase::make<CameraProviderImpl>();
    const std::string name = std::string(ICameraProvider::descriptor) + "/internal/0";
    const int rc = AServiceManager_addService(provider->asBinder().get(), name.c_str());
    LOGI("AServiceManager_addService(%s) -> %d", name.c_str(), rc);
    if (rc != 0) return 1;
    ABinderProcess_joinThreadPool();
    return 1;
}
