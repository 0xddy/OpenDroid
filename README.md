# OpenDroid

在未 Root 的 Android 手机上启动 Android 13 容器，提供独立宿主 APK、实例管理、权限策略与硬件共享框架。

宿主已支持 ARM64 4 KB 和 16 KB 页检测。可导入 Android 13–17（API 33–37）镜像进行兼容性测试。已验证的容器桌面仍为 4 KB 宿主上的 Android 13。16 KB 宿主需要专门对齐的镜像，当前内置镜像均为 4 KB。

- [产品需求文档](docs/OpenDroid-PRD.md)
- [技术开发文档](docs/OpenDroid-DEV.md)
- [可复现构建清单](docs/BUILD-MANIFEST.md)
- [引擎版本与补丁索引](patches/wayondroid/README.md)
- [设备兼容性与验证状态](docs/COMPATIBILITY.md)
- [单机型验收记录模板](docs/ACCEPTANCE-TEMPLATE.yaml)

## 仓库结构

- `app/` — 【应用模块】OpenDroid 宿主应用壳层（拆分后的中文 Jetpack Compose 页面、ViewModel、前台服务，不直接依赖具体容器引擎）
- `engine/api/` — 【引擎契约】中立的 `ContainerEngine`、`HardwareBroker`、`BridgeWireProtocol` 接口与错误码（纯 Kotlin/JVM）
- `engine/wayondroid/` — 【引擎实现】Wayondroid 引擎适配库（从锁定子模块暂存源码构建 11 个必需的 ARM64 原生组件，含 JNI 绑定和 APEX 启动辅助程序）
- `engine/guest-hals/` — 【容器叠加层】`guest/` 7 个零特征容器端 AIDL HAL / `su` 构建与 `GuestOverlayProvisioner`、`GuestPackageIdentityResolver`
- `engine/runtime/` — 【运行期门面】`OpenDroidRuntime` 与 `RootAuthorizationCoordinator`，统一编排引擎、叠加层、宿主桥接与实例控制
- `core/instance-manager/` — `InstanceController`、`DeviceEnvironmentProfile`（默认镜像宿主 + 旗舰机型预设/自定义）、脱敏报告
- `core/image-manager/` — `.vrom` 镜像校验、SHA-256 核对与安全解包
- `core/permission-manager/` — 容器内按应用 Root 授权与真机硬件共享策略
- `bridge/` — 硬件桥接层：纯 JVM 通道 Broker（`location`、`sensors`、`camera`、`audio`）+ Android 真机驱动与 TCP 桥服务（`bridge/android/`）
- `guest/` — 容器端 C/C++ AIDL HAL（GNSS / 12 类全传感器 / Camera2 / Health / Vibrator / gralloc）与 `su` 源码
- `third_party/wayondroid/` — Git Submodule，锁定至 `0xddy/wayondroid` 的已验证提交
- `patches/wayondroid/` — Fork 补丁索引
- `samples/probe/` — 容器持久化、零特征体检与全硬件标准 API 探针应用
- `scripts/` — 子模块校验、跨平台 NDK 构建与 ROM 打包脚本

## 初始化与构建

```bash
git submodule sync --recursive
git submodule update --init --recursive --checkout
bash scripts/verify_all.sh
```

> **Android 12–16 测试提示**：容器运行会派生超过 32 个子进程，若在部分设备或模拟器上遇到 `exit=137`（Phantom Process Killer），请在宿主开发者选项中开启「停用子进程限制」（或通过 `adb shell settings put global settings_enable_monitor_phantom_procs false`）。

## 许可证

本项目采用 GNU General Public License v3.0，详见 [LICENSE](LICENSE)。底层引擎集成自 [Wayondroid](https://github.com/yoro1836/wayondroid)（GPL-3.0）及 `tawcroot`（MIT），容器镜像依赖 [Waydroid](https://github.com/waydroid/waydroid) / LineageOS 构建。
