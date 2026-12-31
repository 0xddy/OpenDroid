// Neutral Zygisk-v4 ABI bridge for running Vector/LSPosed inside Android 10-17
// rootless containers without ptrace or boot.img patching.
//
// Loaded solely into the primary `service zygote` process via `LD_PRELOAD` and
// immediately removes itself from the environment so child processes stay clean.
// Hooks `AndroidRuntime::startReg` via Dobby (`libdobby.so`), intercepts
// `com.android.internal.os.Zygote` RegisterNatives, and forwards specialization
// callbacks to `libvector_zygisk.so`.

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ZygoteBridge", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ZygoteBridge", __VA_ARGS__)

namespace {

constexpr const char *kModuleDir = "/system/etc/xposed";
constexpr const char *kModuleLibPath = "/system/lib64/libvector_zygisk.so";
constexpr const char *kDobbyLibPath = "/system/lib64/libdobby.so";
constexpr const char *kStartRegSym = "_ZN7android14AndroidRuntime8startRegEP7_JNIEnv";

using DobbyHookFn = int (*)(void *address, void *fake_func, void **out_origin_func);

// Zygisk API v4 structures (ARM64 LP64 layout matching upstream zygisk.hpp).
struct AppSpecializeArgs {
    jint &uid;
    jint &gid;
    jintArray &gids;
    jint &runtime_flags;
    jobjectArray &rlimits;
    jint &mount_external;
    jstring &se_info;
    jstring &nice_name;
    jstring &instruction_set;
    jstring &app_data_dir;

    jintArray *fds_to_ignore;
    jboolean *is_child_zygote;
    jboolean *is_top_app;
    jobjectArray *pkg_data_info_list;
    jobjectArray *whitelisted_data_info_list;
    jboolean *mount_data_dirs;
    jboolean *mount_storage_dirs;
};

struct ServerSpecializeArgs {
    jint &uid;
    jint &gid;
    jintArray &gids;
    jint &runtime_flags;
    jlong &permitted_capabilities;
    jlong &effective_capabilities;
};

struct ModuleAbi {
    long api_version;
    void *impl;
    void (*preAppSpecialize)(void *, AppSpecializeArgs *);
    void (*postAppSpecialize)(void *, const AppSpecializeArgs *);
    void (*preServerSpecialize)(void *, ServerSpecializeArgs *);
    void (*postServerSpecialize)(void *, const ServerSpecializeArgs *);
};

struct ApiTable {
    void *impl;
    bool (*registerModule)(ApiTable *, ModuleAbi *);
    void (*hookJniNativeMethods)(JNIEnv *, const char *, JNINativeMethod *, int);
    void (*pltHookRegister)(dev_t, ino_t, const char *, void *, void **);
    bool (*exemptFd)(int);
    bool (*pltHookCommit)();
    int (*connectCompanion)(void *);
    void (*setOption)(void *, int);
    int (*getModuleDir)(void *);
    uint32_t (*getFlags)(void *);
};

using ZygiskEntryFn = void (*)(ApiTable *, JNIEnv *);
using StartRegFn = jint (*)(JNIEnv *);
using RegisterNativesFn = jint (*)(JNIEnv *, jclass, const JNINativeMethod *, jint);

// API 29 (Android 10)
using ForkSpec29Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring, jboolean);
using SpecApp29Fn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean);

// API 30-34 (Android 11-14)
using ForkSpec30Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring,
    jboolean, jobjectArray, jobjectArray, jboolean, jboolean);
using SpecApp30Fn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean, jobjectArray,
    jobjectArray, jboolean, jboolean);

// API 35-36 (Android 15-16): adds bindMountSyspropOverrides at end
using ForkSpec35Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring,
    jboolean, jobjectArray, jobjectArray, jboolean, jboolean, jboolean);
using SpecApp35Fn = void (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jboolean, jstring, jstring, jboolean, jobjectArray,
    jobjectArray, jboolean, jboolean, jboolean);

// API 37 / extended signature with extra boolean before pkgDataInfoList
using ForkSpec37Fn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jint,
    jstring, jstring, jintArray, jintArray, jboolean, jstring, jstring,
    jboolean, jboolean, jobjectArray, jobjectArray, jboolean, jboolean, jboolean);

using ForkServerFn = jint (*)(
    JNIEnv *, jclass, jint, jint, jintArray, jint, jobjectArray, jlong, jlong);

StartRegFn g_orig_start_reg = nullptr;
RegisterNativesFn g_orig_register_natives = nullptr;
ModuleAbi *g_module = nullptr;
bool g_allow_unload = false;
bool g_entry_called = false;

ForkSpec29Fn g_orig_fork29 = nullptr;
ForkSpec30Fn g_orig_fork30 = nullptr;
ForkSpec35Fn g_orig_fork35 = nullptr;
ForkSpec37Fn g_orig_fork37 = nullptr;
SpecApp29Fn g_orig_spec29 = nullptr;
SpecApp30Fn g_orig_spec30 = nullptr;
SpecApp35Fn g_orig_spec35 = nullptr;
ForkServerFn g_orig_fork_server = nullptr;

bool api_register_module(ApiTable *, ModuleAbi *mod) {
    if (!mod || mod->api_version < 1) return false;
    g_module = mod;
    LOGI("registered module (api_version=%ld)", mod->api_version);
    return true;
}

void api_hook_jni(JNIEnv *, const char *, JNINativeMethod *, int) {}
void api_plt_register(dev_t, ino_t, const char *, void *, void **) {}
bool api_exempt_fd(int) { return true; }
bool api_plt_commit() { return true; }
int api_connect_companion(void *) { return -1; }
void api_set_option(void *, int opt) {
    // Option::DLCLOSE_MODULE_LIBRARY == 1
    if (opt == 1) g_allow_unload = true;
}
int api_get_module_dir(void *) {
    return open(kModuleDir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
}
uint32_t api_get_flags(void *) { return 0; }

ApiTable g_api_table{
    .impl = nullptr,
    .registerModule = &api_register_module,
    .hookJniNativeMethods = &api_hook_jni,
    .pltHookRegister = &api_plt_register,
    .exemptFd = &api_exempt_fd,
    .pltHookCommit = &api_plt_commit,
    .connectCompanion = &api_connect_companion,
    .setOption = &api_set_option,
    .getModuleDir = &api_get_module_dir,
    .getFlags = &api_get_flags,
};

// Activate strictly inside the primary zygote (never webview_zygote, app_zygote, or CLI tools).
bool is_primary_zygote() {
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[512];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';

    bool has_zygote = false;
    bool has_system_server = false;
    bool is_secondary_zygote = false;
    for (ssize_t i = 0; i < n;) {
        const char *arg = buf + i;
        size_t len = strnlen(arg, static_cast<size_t>(n - i));
        if (strcmp(arg, "--zygote") == 0) has_zygote = true;
        if (strcmp(arg, "--start-system-server") == 0) has_system_server = true;
        if (strstr(arg, "webview_zygote") != nullptr || strstr(arg, "app_zygote") != nullptr) {
            is_secondary_zygote = true;
        }
        i += static_cast<ssize_t>(len) + 1;
    }
    return has_zygote && has_system_server && !is_secondary_zygote;
}

bool ensure_module_loaded(JNIEnv *env) {
    if (g_module) return true;
    if (g_entry_called) return false;
    g_entry_called = true;

    void *handle = dlopen(kModuleLibPath, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        LOGE("dlopen(%s) failed: %s", kModuleLibPath, dlerror());
        return false;
    }
    auto *entry = reinterpret_cast<ZygiskEntryFn>(dlsym(handle, "zygisk_module_entry"));
    if (!entry) {
        LOGE("dlsym(zygisk_module_entry) failed: %s", dlerror());
        return false;
    }
    entry(&g_api_table, env);
    if (!g_module) {
        LOGE("module entry did not register ABI");
        return false;
    }
    return true;
}

jint hook_fork29(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        nullptr, nullptr, nullptr, nullptr,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork29(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

jint hook_fork30(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork30(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp,
                             pkgDataInfoList, allowlistedDataInfoList,
                             bindMountAppDataDirs, bindMountAppStorageDirs);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

jint hook_fork35(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs,
                 jboolean bindMountSyspropOverrides) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork35(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp,
                             pkgDataInfoList, allowlistedDataInfoList,
                             bindMountAppDataDirs, bindMountAppStorageDirs,
                             bindMountSyspropOverrides);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

jint hook_fork37(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jintArray fdsToClose,
                 jintArray fdsToIgnore, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jboolean extraFlag, jobjectArray pkgDataInfoList,
                 jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs,
                 jboolean bindMountSyspropOverrides) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        &fdsToIgnore, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork37(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                             mountExternal, seInfo, niceName, fdsToClose, fdsToIgnore,
                             isChildZygote, instructionSet, appDataDir, isTopApp,
                             extraFlag, pkgDataInfoList, allowlistedDataInfoList,
                             bindMountAppDataDirs, bindMountAppStorageDirs,
                             bindMountSyspropOverrides);
    if (pid == 0) {
        if (g_module && g_module->postAppSpecialize) {
            g_module->postAppSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

void hook_spec29(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        nullptr, &isChildZygote, &isTopApp,
        nullptr, nullptr, nullptr, nullptr,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    g_orig_spec29(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                  mountExternal, seInfo, niceName, isChildZygote,
                  instructionSet, appDataDir, isTopApp);
    if (g_module && g_module->postAppSpecialize) {
        g_module->postAppSpecialize(g_module->impl, &args);
    }
    if (g_allow_unload) g_module = nullptr;
}

void hook_spec30(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        nullptr, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    g_orig_spec30(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                  mountExternal, seInfo, niceName, isChildZygote,
                  instructionSet, appDataDir, isTopApp,
                  pkgDataInfoList, allowlistedDataInfoList,
                  bindMountAppDataDirs, bindMountAppStorageDirs);
    if (g_module && g_module->postAppSpecialize) {
        g_module->postAppSpecialize(g_module->impl, &args);
    }
    if (g_allow_unload) g_module = nullptr;
}

void hook_spec35(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                 jint runtimeFlags, jobjectArray rlimits, jint mountExternal,
                 jstring seInfo, jstring niceName, jboolean isChildZygote,
                 jstring instructionSet, jstring appDataDir, jboolean isTopApp,
                 jobjectArray pkgDataInfoList, jobjectArray allowlistedDataInfoList,
                 jboolean bindMountAppDataDirs, jboolean bindMountAppStorageDirs,
                 jboolean bindMountSyspropOverrides) {
    g_allow_unload = false;
    AppSpecializeArgs args{
        uid, gid, gids, runtimeFlags, rlimits, mountExternal,
        seInfo, niceName, instructionSet, appDataDir,
        nullptr, &isChildZygote, &isTopApp,
        &pkgDataInfoList, &allowlistedDataInfoList,
        &bindMountAppDataDirs, &bindMountAppStorageDirs,
    };
    if (g_module && g_module->preAppSpecialize) {
        g_module->preAppSpecialize(g_module->impl, &args);
    }
    g_orig_spec35(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                  mountExternal, seInfo, niceName, isChildZygote,
                  instructionSet, appDataDir, isTopApp,
                  pkgDataInfoList, allowlistedDataInfoList,
                  bindMountAppDataDirs, bindMountAppStorageDirs,
                  bindMountSyspropOverrides);
    if (g_module && g_module->postAppSpecialize) {
        g_module->postAppSpecialize(g_module->impl, &args);
    }
    if (g_allow_unload) g_module = nullptr;
}

jint hook_fork_server(JNIEnv *env, jclass clazz, jint uid, jint gid, jintArray gids,
                      jint runtimeFlags, jobjectArray rlimits,
                      jlong permittedCapabilities, jlong effectiveCapabilities) {
    g_allow_unload = false;
    ServerSpecializeArgs args{
        uid, gid, gids, runtimeFlags,
        permittedCapabilities, effectiveCapabilities,
    };
    if (g_module && g_module->preServerSpecialize) {
        g_module->preServerSpecialize(g_module->impl, &args);
    }
    jint pid = g_orig_fork_server(env, clazz, uid, gid, gids, runtimeFlags, rlimits,
                                  permittedCapabilities, effectiveCapabilities);
    if (pid == 0) {
        if (g_module && g_module->postServerSpecialize) {
            g_module->postServerSpecialize(g_module->impl, &args);
        }
        if (g_allow_unload) g_module = nullptr;
    }
    return pid;
}

bool has_zygote_methods(const JNINativeMethod *methods, jint numMethods) {
    if (!methods || numMethods <= 0) return false;
    for (jint i = 0; i < numMethods; ++i) {
        if (methods[i].name && strcmp(methods[i].name, "nativeForkAndSpecialize") == 0) {
            return true;
        }
    }
    return false;
}

constexpr const char *kSigFork29 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;[I[IZLjava/lang/String;Ljava/lang/String;Z)I";
constexpr const char *kSigFork30 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;[I[IZLjava/lang/String;Ljava/lang/String;Z"
    "[Ljava/lang/String;[Ljava/lang/String;ZZ)I";
constexpr const char *kSigFork35 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;[I[IZLjava/lang/String;Ljava/lang/String;Z"
    "[Ljava/lang/String;[Ljava/lang/String;ZZZ)I";
constexpr const char *kSigFork37 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;[I[IZLjava/lang/String;Ljava/lang/String;ZZ"
    "[Ljava/lang/String;[Ljava/lang/String;ZZZ)I";

constexpr const char *kSigSpec29 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;Z)V";
constexpr const char *kSigSpec30 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;Z"
    "[Ljava/lang/String;[Ljava/lang/String;ZZ)V";
constexpr const char *kSigSpec35 =
    "(II[II[[IILjava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;Z"
    "[Ljava/lang/String;[Ljava/lang/String;ZZZ)V";

constexpr const char *kSigForkServer = "(II[II[[IJJ)I";

jint hook_RegisterNatives(JNIEnv *env, jclass clazz,
                          const JNINativeMethod *methods, jint numMethods) {
    if (has_zygote_methods(methods, numMethods) && ensure_module_loaded(env)) {
        auto *patched = static_cast<JNINativeMethod *>(
            calloc(static_cast<size_t>(numMethods), sizeof(JNINativeMethod)));
        if (patched) {
            memcpy(patched, methods, static_cast<size_t>(numMethods) * sizeof(JNINativeMethod));
            for (jint i = 0; i < numMethods; ++i) {
                const char *nm = patched[i].name;
                const char *sig = patched[i].signature;
                if (!nm || !sig || !patched[i].fnPtr) continue;
                if (strcmp(nm, "nativeForkAndSpecialize") == 0) {
                    if (strcmp(sig, kSigFork35) == 0) {
                        g_orig_fork35 = reinterpret_cast<ForkSpec35Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork35);
                        LOGI("hooked nativeForkAndSpecialize (API 35-36)");
                    } else if (strcmp(sig, kSigFork30) == 0) {
                        g_orig_fork30 = reinterpret_cast<ForkSpec30Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork30);
                        LOGI("hooked nativeForkAndSpecialize (API 30-34)");
                    } else if (strcmp(sig, kSigFork37) == 0) {
                        g_orig_fork37 = reinterpret_cast<ForkSpec37Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork37);
                        LOGI("hooked nativeForkAndSpecialize (API 37)");
                    } else if (strcmp(sig, kSigFork29) == 0) {
                        g_orig_fork29 = reinterpret_cast<ForkSpec29Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork29);
                        LOGI("hooked nativeForkAndSpecialize (API 29)");
                    } else {
                        LOGE("unrecognized nativeForkAndSpecialize signature: %s", sig);
                    }
                } else if (strcmp(nm, "nativeSpecializeAppProcess") == 0) {
                    if (strcmp(sig, kSigSpec35) == 0) {
                        g_orig_spec35 = reinterpret_cast<SpecApp35Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_spec35);
                        LOGI("hooked nativeSpecializeAppProcess (API 35-36)");
                    } else if (strcmp(sig, kSigSpec30) == 0) {
                        g_orig_spec30 = reinterpret_cast<SpecApp30Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_spec30);
                        LOGI("hooked nativeSpecializeAppProcess (API 30-34)");
                    } else if (strcmp(sig, kSigSpec29) == 0) {
                        g_orig_spec29 = reinterpret_cast<SpecApp29Fn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_spec29);
                        LOGI("hooked nativeSpecializeAppProcess (API 29)");
                    } else {
                        LOGE("unrecognized nativeSpecializeAppProcess signature: %s", sig);
                    }
                } else if (strcmp(nm, "nativeForkSystemServer") == 0) {
                    if (strcmp(sig, kSigForkServer) == 0) {
                        g_orig_fork_server = reinterpret_cast<ForkServerFn>(patched[i].fnPtr);
                        patched[i].fnPtr = reinterpret_cast<void *>(&hook_fork_server);
                        LOGI("hooked nativeForkSystemServer");
                    } else {
                        LOGE("unrecognized nativeForkSystemServer signature: %s", sig);
                    }
                }
            }
            jint rc = g_orig_register_natives(env, clazz, patched, numMethods);
            free(patched);
            return rc;
        }
    }
    return g_orig_register_natives(env, clazz, methods, numMethods);
}

jint hook_startReg(JNIEnv *env) {
    if (!env || !env->functions || !env->functions->RegisterNatives) {
        return g_orig_start_reg(env);
    }
    const JNINativeInterface *orig_funcs = env->functions;
    JNINativeInterface patched_funcs = *orig_funcs;
    g_orig_register_natives = orig_funcs->RegisterNatives;
    patched_funcs.RegisterNatives = &hook_RegisterNatives;
    env->functions = &patched_funcs;
    jint rc = g_orig_start_reg(env);
    env->functions = orig_funcs;
    return rc;
}

__attribute__((constructor)) void zygote_bridge_init() {
    unsetenv("LD_PRELOAD");
    if (!is_primary_zygote()) return;

    void *dobby = dlopen(kDobbyLibPath, RTLD_NOW | RTLD_LOCAL);
    if (!dobby) {
        LOGE("dlopen(%s) failed: %s", kDobbyLibPath, dlerror());
        return;
    }
    auto *hook_fn = reinterpret_cast<DobbyHookFn>(dlsym(dobby, "DobbyHook"));
    if (!hook_fn) {
        LOGE("dlsym(DobbyHook) failed: %s", dlerror());
        return;
    }

    void *rt = dlopen("libandroid_runtime.so", RTLD_NOLOAD | RTLD_NOW);
    void *sym = rt ? dlsym(rt, kStartRegSym) : nullptr;
    if (!sym) sym = dlsym(RTLD_DEFAULT, kStartRegSym);
    if (!sym) {
        LOGE("startReg symbol not found (rt=%p)", rt);
        return;
    }
    if (hook_fn(sym, reinterpret_cast<void *>(&hook_startReg),
                reinterpret_cast<void **>(&g_orig_start_reg)) != 0) {
        LOGE("DobbyHook(startReg) failed");
        return;
    }
    LOGI("armed primary zygote bridge at %p", sym);
}

}  // namespace
