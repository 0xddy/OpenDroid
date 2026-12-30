# OpenDroid

在一部未 Root 的 Android 手机上启动第二套 Android 13 容器，提供独立宿主 APK、实例管理、权限策略与硬件共享框架。

- [产品需求文档](docs/OpenDroid-PRD.md)
- [技术开发文档](docs/OpenDroid-DEV.md)

## 仓库结构

- `app/` — OpenDroid 宿主应用（中文 Jetpack Compose 界面、前台服务、依赖装配）
- `core/engine-api/` — 中立的 `ContainerEngine`、`HardwareBroker` 接口与错误码（纯 Kotlin/JVM）
- `core/engine-wayondroid/` — Wayondroid 引擎适配库（从子模块暂存源码构建原生组件与 JNI 绑定）
- `core/instance-manager/` — `InstanceController`、单实例写锁、启动前 R11 兼容性检查与单元测试
- `core/image-manager/` — `.vrom` 镜像校验、SHA-256 核对与安全解包
- `core/permission-manager/` — 容器内按应用 Root 授权与真机硬件共享策略
- `bridge/` — 宿主侧 `HardwareBroker`（`location`、`sensors`、`camera`、`audio`）
- `guest/` — 容器端 HAL 与镜像补丁说明
- `third_party/wayondroid/` — Git Submodule，锁定至 `0xddy/wayondroid` 的已验证提交
- `patches/wayondroid/` — Fork 补丁索引
- `samples/probe/` — 容器持久化与硬件探针测试应用
- `scripts/` — 子模块校验、跨平台 NDK 构建与 ROM 打包脚本

## 初始化与构建

```bash
git submodule sync --recursive
git submodule update --init --recursive --checkout
bash scripts/verify_submodule.sh

./gradlew :core:image-manager:test :core:permission-manager:test :core:instance-manager:test :core:engine-wayondroid:testDebugUnitTest
./gradlew :app:assembleDebug :samples:probe:assembleDebug
```

> **Android 12–16 测试提示**：容器运行会派生超过 32 个子进程，若在部分设备或模拟器上遇到 `exit=137`（Phantom Process Killer），请在宿主开发者选项中开启「停用子进程限制」（或通过 `adb shell settings put global settings_enable_monitor_phantom_procs false`）。

## 许可证

本项目采用 GNU General Public License v3.0，详见 [LICENSE](LICENSE)。底层引擎集成自 [Wayondroid](https://github.com/yoro1836/wayondroid)（GPL-3.0）及 `tawcroot`（MIT），容器镜像依赖 [Waydroid](https://github.com/waydroid/waydroid) / LineageOS 构建。
