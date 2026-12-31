# OpenDroid 可复现构建清单（Build Manifest）

本文档列出 OpenDroid 开发预览版的锁定源码提交、工具链版本、源码构建范围与设备原厂依赖边界（对应 [OpenDroid-PRD.md](./OpenDroid-PRD.md) §1 与 [OpenDroid-DEV.md](./OpenDroid-DEV.md) §9）。

## 1. 源码与子模块基线

| 组件 | 仓库 | 锁定分支 / 提交 | 许可协议 |
| --- | --- | --- | --- |
| OpenDroid 主仓库 | `https://github.com/0xddy/OpenDroid` | `main`（参见 `git rev-parse HEAD`） | GNU GPL v3.0 |
| Wayondroid Fork 子模块（`third_party/wayondroid`） | `https://github.com/0xddy/wayondroid` | `main` @ `9e45632e68ca6598dfa3df3a0a65d3db5034fc86` | GNU GPL v3.0（`tawcroot` 为 MIT） |
| Wayondroid 上游基线 | `https://github.com/yoro1836/wayondroid` | `99f64b19a62500f03ee3b82175fe06ebcf54299c` | GNU GPL v3.0 |

Fork 补丁明细与上游合入追踪见 [patches/wayondroid/README.md](../patches/wayondroid/README.md)（P01 `netemu.c` 套接字缓冲区权限回退、P02 `syscalls_fs.c` Android 16 `trace_marker` SELinux 兼容、P03 预装 APEX / CAPEX 解包与启动状态通知、P04 实例私有 BPF 表、P05 虚拟挂载命名空间切换、P06 CLAT 表、P07 动态页大小与双页测试、P08 LineageOS 23.0 启动与应用安装、P09 双页启动检查与 HAL 稳定性）。

## 2. 锁定工具链版本

| 工具 | 锁定版本 | 说明 |
| --- | --- | --- |
| JDK | OpenJDK 17 | Gradle 与 Kotlin/JVM 编译工具链 |
| Gradle | `8.11.1` | 通过仓库内 `gradlew` 管理 |
| Android Gradle Plugin | `8.10.1` | 定义于 `gradle/libs.versions.toml` |
| Kotlin | `2.1.21` | JVM / Android / Compose 编译器插件 |
| Android SDK | `compileSdk = 36`、`minSdk = 29`、`targetSdk = 36` | `platforms;android-36`、`build-tools;36.0.0` |
| Android NDK | `27.3.13750724` | 交叉编译 `libtawcroot.so`、`libbinderd.so` 及 CMake 原生产物 |
| CMake | `3.22.1` | 构建 `:engine:wayondroid` 原生组件 |
| Python | Python 3.9+ | 运行 `scripts/build_tawcroot.py` 与 `scripts/verify_elf_alignment.py` |

原生 APEX 测试需要宿主 C/C++17 编译器、zlib 开发文件和 `mke2fs`。优先使用 PATH 内的工具，也可使用 Android SDK 的 `platform-tools/mke2fs`。

## 3. 源码构建产物与外部依赖边界

### 由本仓库公开源码直接构建

- **宿主 APK**：`app-debug.apk`（`io.opendroid.app`），包含 14 个由引擎和本项目构建的 ARM64 原生二进制（`libvine_runtime.so`、`libopendroid_rootfs.so`、`libvine_helper.so`、`libtawcroot.so`、`libbinderd.so`、`libvine_wl.so`、`libvine_lmkd.so`、`libvine_apexd_shim.so`、`libvine_apex_service.so`、`libvine_hwc_pool.so`、`libvine_kernel_info.so`、`libvine_pulse.so`、`libvine_gralloc.so`、`libvine_vold_shim.so`）以及 7 个由本仓库 `guest/` 源码通过 NDK 编译的零特征容器端 ARM64 组件（`assets/guest/su`、`android.hardware.sensors-service.multihal`、`android.hardware.gnss-service`、`android.hardware.health-service`、`android.hardware.vibrator-service`、`android.hardware.camera.provider-service`、`gralloc.sw_ext.so` 及 10 个标准 init `.rc` / VINTF XML 片段），无需单独安装 Wayondroid。
- **验收测试 APK**：`probe-debug.apk`（`io.opendroid.probe`），用于真机与容器对比测试（环境零特征、电池/马达/全传感器、R03、R04、R05–R08）。
- **Guest 容器端补丁源码与工具**：`guest/su/opendroid_su.c`（R04 宿主受控 `su` 桥）、`guest/hals/gnss/gnss_hal.cpp`（R05 标准 AIDL `IGnss/default` v2 非模拟定位）、`guest/hals/sensors/opendroid_sensors.cpp`（R06 标准 AIDL `ISensors/default` v1 动态 12 类全传感器）、`guest/hals/camera/opendroid_camera.cpp`（R07 标准 AIDL `ICameraProvider/internal/0` v1 + `guest/hals/gralloc/opendroid_gralloc_sw.c`）、`guest/hals/health/health_hal.cpp`（标准 AIDL `IHealth/default` v1 电池镜像）、`guest/hals/vibrator/vibrator_hal.cpp`（标准 AIDL `IVibrator/default` v2 震动马达桥接）、`scripts/build_guest_hals.sh` 与离线 `.vrom` 注入脚本 `scripts/repack_vrom.py`。

### 随 APK 打包的无线调试依赖

宿主通过 Gradle 引入 `com.github.MuntashirAkon:libadb-android:3.1.1`、传递依赖 `com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1`、`org.bouncycastle:bcprov-jdk15to18:1.81` 与 `org.conscrypt:conscrypt-android:2.5.3`。JitPack 仅用于前两个模块。首次构建需要能访问 JitPack 和 Maven Central。版本与来源见[开源致谢](ACKNOWLEDGEMENTS.md)。

`libspake2.so` 和 `libconscrypt_jni.so` 来自对应 AAR，和引擎库一起检查 16 KB 对齐。打包时排除旧依赖隐式引入的电话和外部存储权限。校验脚本检查合并清单，阻止这些权限和 `WRITE_SECURE_SETTINGS` 被意外引入。

### 由用户本地或宿主机提供（不随 APK 分发）

- **容器 Android 13 镜像（`.vrom`）**：基于 Waydroid 官方发布的 LineageOS 20 `waydroid_arm64_only` VANILLA `system.img` 与 MAINLINE `vendor.img`，可通过 `scripts/pack_waydroid_rom.sh` 打包为 `.vrom` 离线导入。
- **宿主手机系统与驱动**：ARM64、4 KB 或 16 KB 内存页、Android 14–17 系统内核与厂商 GPU/相机/音频/传感器 HAL。

## 4. 从空目录复现构建

当前版本在两个仓库中都只做了本地提交。已有工作区直接运行 `bash scripts/verify_all.sh`。在 Fork 和主仓库依次发布后，才可从空目录复现此版本。

```bash
git clone --recursive https://github.com/0xddy/OpenDroid.git
cd OpenDroid
bash scripts/verify_all.sh
```

说明：功能复现（13 个模块单测通过、至少 11 个必需 ARM64 `.so` 与 17 个零特征容器叠加层资源打包完整、Manifest 无上游泄漏、容器二进制零特征审计通过、构建前后子模块干净、容器可独立启动）与二进制逐字节一致分开记录。

## 5. 内存页与镜像校验

- `scripts/verify_all.sh` 用锁定 NDK 的 `llvm-readelf -lW` 审计 APK 内全部 `.so` 和 `assets/guest/` 下所有 ELF，包括依赖引入的库。每个文件必须有 `PT_LOAD`，每段对齐至少为 `0x4000` 且是 2 的幂，虚拟地址与文件偏移在 16 KB 页内的偏移必须相同。缺工具、缺文件或解析失败均阻断构建。当前 Debug APK 共检查 25 个 ELF，含 `libvine_apex_service.so`、`libvine_hwc_pool.so` 和 `libvine_kernel_info.so`。
- `Zip64ImageTest` 在临时目录流式生成并解包一个 4 GiB + 5 B 的分区，需预留至少 5 GiB 临时空间。测试覆盖解包空间边界、进度、SHA-256 及 4 GiB 后的尾部数据。
- 镜像清单要求 Android 13–17 与 API 33–37 一一对应。`pageSizes` 以字节为单位，缺省为 `[4096]`。只有已验证兼容两种页大小的镜像才应声明 `[4096, 16384]`。旧实例元数据继续使用格式版本 1。
- 启动前先按实例元数据检查页大小。16 KB 宿主在 ext4 解包后、写入 Guest 叠加层之前再次检查 `/system/bin/init` 与 `/system/bin/linker64`。绝对符号链接在 Guest 根目录内解析。校验失败保留原包和实例文件。
- `tawcroot` 从 `AT_PAGESZ` 获取页大小，用于 ELF 解析与映射、Guest 栈、跨页复制、Binder 及 PID 缓存和内存保护。解析与映射的页大小不一致时会拒绝映射。`vinefb` 两端从偏移 0 映射整文件，v1 像素起点仍为第 4096 字节。`vine_lmkd` 依据 `sysconf(_SC_PAGESIZE)` 换算 KiB，乘法与累加溢出时按上限处理。

## 6. 预装 APEX 验证

`scripts/verify_all.sh` 会运行 `test_apex.py`，使用临时 ext4 镜像检查解包、清单、链接、重试和启动状态。可在 macOS 或 Linux 单独运行带内存检查的测试。设备测试需要原厂 Android 16 ARM64 AVD，预留至少 1.5 GiB 临时空间，设置 `ANDROID_SERIAL` 和 `APK` 为目标设备序列号和本次构建的 APK 路径。

```bash
tests=third_party/wayondroid/app/src/main/cpp/tests/native
SANITIZE=1 python3 "$tests/test_apex.py" -v
python3 "$tests/test_apex_avd.py" "$ANDROID_SERIAL" "$APK" --ndk "$ANDROID_HOME/ndk/27.3.13750724"
```

测试覆盖情况及未完成项见 [兼容性记录](COMPATIBILITY.md)。格式依据见 [AOSP APEX](https://source.android.com/docs/core/ota/apex) 和 [ApexManifest](https://android.googlesource.com/platform/system/apex/+/refs/heads/main/proto/apex_manifest.proto)。

## 7. 网络统计表与挂载命名空间验证

`scripts/build_tawcroot.py` 在链接前使用 NDK 的 `llvm-nm` 检查 7 个 SIGSYS 相关目标文件的外部符号。它允许引擎内部函数和自带的内存、字符串函数，遇到意外依赖时停止构建。此检查覆盖编译后的直接依赖。

在构建 APK 后，可对每台 ARM64 模拟器分别执行下列命令。将 `ANDROID_SERIAL` 指向目标模拟器，`APK` 指向刚构建的 APK。测试从 APK 提取 `libtawcroot.so`，用 NDK 编译页边界、网络表、挂载及帧缓冲测试程序，在模拟器的独立临时目录执行并清理。无需安装 APK 或导入 ROM。

```bash
python3 third_party/wayondroid/tawcroot/tests/android/run_avd.py \
  "$ANDROID_SERIAL" "$APK" --ndk "$ANDROID_HOME/ndk/27.3.13750724"
```

`--init --fake-net` 会话使用实例的 `rootless/run/bpf` 目录。每次启动重建表和路径。每个对象上限为 8 MiB、65,536 条记录，每次启动最多创建 512 个对象。解除路径绑定后已打开的描述符仍有效，对象文件在下次启动时清理。接口覆盖范围及已知限制见[兼容性记录](COMPATIBILITY.md)。

## 8. 双页 ROM 流水线

[tools/rom-builder](../tools/rom-builder/README.md) 支持 Android 15 / 16 的 Linux 源码构建、既有 ext4 产物核验和本地打包。`bash scripts/verify_all.sh` 会检查构建脚本语法，并在无需 Android 源码树的情况下，用真实 ext4 测试分区、合成 ARM64 ELF 和引擎解包器验证双页封装。完整系统编译和 AVD 测试单独运行。

可在仓库根目录执行 `python3 tools/rom-builder/bundle.py opendroid-rom.tar.gz`，将必要源码及许可证导出到独立目录使用。该压缩包不含 Git 配置、ROM 和历史记录。发布前先确保 Fork 和主仓库已按顺序发布，当前提交仅保存在本地。
