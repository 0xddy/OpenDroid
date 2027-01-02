# 开源致谢

本项目的免 Root 引擎基于 [Wayondroid](https://github.com/yoro1836/wayondroid)（GPL-3.0）和其中的 tawcroot（MIT）。[补丁索引](../patches/wayondroid/README.md) 记录上游版本和本地改动。

R14 宿主启动检查参考 [GreyCodeNetwork/VOS](https://github.com/GreyCodeNetwork/VOS/tree/3f6764548d76dfef9a34e5c3d77a00338718b1ed)（GPL-3.0）的 [SetupChecks.kt](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/xiaomi/SetupChecks.kt) 和 [DeviceCompat.kt](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/host/DeviceCompat.kt)。感谢该项目演示如何结合 Android 版本、全局设置和开发者选项判断子进程限制。OpenDroid 独立实现了状态判断、启动前提示和可恢复的 ADB 工具。

无线准备流程另参考 VOS 同一提交的 [PairingService.kt](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/adb/PairingService.kt)、[ProcessLimit.kt](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/adb/ProcessLimit.kt) 和 [VosAdb.kt](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/adb/VosAdb.kt)。感谢通知回复和本机服务发现的实践。OpenDroid 使用自己的 Keystore 身份、操作确认、内核快照和恢复逻辑。

无线调试使用 [LibADB Android 3.1.1](https://github.com/MuntashirAkon/libadb-android/tree/3.1.1)（GPL-3.0-or-later 或 Apache-2.0）、[SPAKE2 Java 2.2.1](https://github.com/MuntashirAkon/spake2-java/tree/2.2.1)（LGPL-3.0）与 [Conscrypt 2.5.3](https://github.com/google/conscrypt/tree/2.5.3)（Apache-2.0）。

Android 16 的行为依据包括 [FeatureFlagUtils](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-release/core/java/android/util/FeatureFlagUtils.java)、[PhantomProcessPreferenceController](https://android.googlesource.com/platform/packages/apps/Settings/+/refs/heads/android16-release/src/com/android/settings/development/PhantomProcessPreferenceController.java)、[apexd](https://android.googlesource.com/platform/system/apex/+/refs/heads/android16-release/apexd/apexd.cpp) 和 [SurfaceFlinger](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android16-release/services/surfaceflinger/SurfaceFlinger.cpp)。

双页回归使用 [waydroid-on-asahi 发布的 LineageOS 23.0 构建](https://github.com/UtkarshVerma/waydroid-on-asahi/releases/tag/lineage-23.0)，来源和摘要见[兼容性记录](COMPATIBILITY.md)。

Vulkan 渲染使用 [Google Gfxstream](https://github.com/google/gfxstream/tree/7f77a8faf1d67311deec9d9a1e5301223c06a039) 的宿主后端。宿主桥接库 `libvine_kumquat.so` 从 [Wayondroid 的 Rust 源码](../third_party/wayondroid/gpu/kumquat) 与 [rutabaga_gfx](https://github.com/magma-gpu/rutabaga_gfx/tree/2f0c6a55fd36e61b22a1b3679f69d4273c056602) 构建，`libc++_shared.so` 直接取自锁定版本 NDK 的 ARM64 sysroot。版本与扩展对照使用 [Khronos Vulkan 注册表](https://github.com/KhronosGroup/Vulkan-Headers/tree/v1.4.372/registry)。输入文件的 SHA-256 见 [构建脚本](../scripts/build_gfxstream.py)，构建输入和 APK 均未加入源码仓库。
