#include <jni.h>
#include <string>

#include "rootless/rootless_prep.h"

extern "C" JNIEXPORT jstring JNICALL
Java_io_opendroid_engine_wayondroid_WayondroidRootfsPrep_nativeExtractRootfs(
    JNIEnv* env,
    jobject /* thiz */,
    jstring j_instance_dir
) {
    if (!j_instance_dir) {
        return env->NewStringUTF("instanceDir is null");
    }
    const char* raw_dir = env->GetStringUTFChars(j_instance_dir, nullptr);
    if (!raw_dir) {
        return env->NewStringUTF("failed to read instanceDir");
    }
    const std::string instance_dir(raw_dir);
    env->ReleaseStringUTFChars(j_instance_dir, raw_dir);

    std::string error;
    const auto layout = vine::rootless::layout_for(instance_dir);
    if (!vine::rootless::extract_rootfs(layout, &error)) {
        return env->NewStringUTF(error.empty() ? "extract_rootfs failed" : error.c_str());
    }
    return nullptr;
}
