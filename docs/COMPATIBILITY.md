# OpenDroid 设备兼容性与验证状态

遵循 [OpenDroid-PRD.md](./OpenDroid-PRD.md) §1 与 [OpenDroid-DEV.md](./OpenDroid-DEV.md) §8 原则：**支持名单仅收录通过实测验证的机型与系统版本，未测项如实标注“待验证”**。

## 1. 候选与已验证设备表

| 设备 / 环境 | 架构 & 页大小 | 宿主系统 | GPU / 渲染模式 | 引擎提交 | 状态 | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| Android 16 ARM64 Emulator (`Topnode_Pixel9`) | `arm64-v8a` / 4 KB | Android 16 (API 36) | 软件渲染 (`SOFTWARE`) | `10fd8b4` | 研发基线已验 | M1/M2/M3 主路径已验；需关闭幻影进程限制；无头 macOS QEMU CoreAudio 麦克风需在真机复验 |
| Adreno 参考真机（候选） | `arm64-v8a` / 4 KB | Android 14–17 | Adreno / 待测 | `10fd8b4` | 待真机验证 | 需完成 R01–R11 与 20 次重启基准 |
| Mali / Xclipse 参考真机（候选） | `arm64-v8a` / 4 KB | Android 14–17 | Mali 或 Xclipse / 待测 | `10fd8b4` | 待真机验证 | 需完成 R01–R11 与 20 次重启基准 |

## 2. 功能与硬件通道实测边界（2026-12-31 基线）

| 需求 | 当前实现状态 | 说明 |
| --- | --- | --- |
| R01 镜像校验与预览 | 已实现并单测通过 | 预览清单与空间需求，解包时逐文件校验 SHA-256 |
| R02 创建、4 阶段启动与首帧判定 | 已实现并实测通过 | 要求 `BOOT_COMPLETED` + `framesDrawn > 0` 才标记 `DESKTOP_READY` |
| R03 APK 安装与跨重启持久化 | 已实现并实测通过 | 流式 `pm install -r -t -S` 安装 `Probe`；写入记录跨 9 次重启与 3 次 APK 升级完整保留 |
| R04 容器内按应用 Root | 宿主策略已实现；容器内 `su` 桥待接入 | 开关持久化、重启生效、按运行/签名摘要/UID 隔离均已单测覆盖；容器内交互提权守护待后续接入 |
| R05 定位与 GPS | 端到端实测通过 | 宿主 `LocationManager` → 容器标准 `LocationManagerService`，支持实时更新与切后台 17 ms 释放 |
| R06 运动传感器 | 宿主 50 Hz 桥接流实测通过；标准容器 `ISensors` HAL 补丁待打包 | 原版镜像 `android.hardware.sensors@1.0-service.waydroid` 为空桩；`Probe` 已通过 `127.0.0.1` 硬件桥实测 50 Hz 陀螺仪/加速度计与 1 ms 释放 |
| R07 相机 | 宿主 Camera2 预览/切镜/释放实测通过；容器 `ICameraProvider` HAL 待交付 | 原版镜像 `dumpsys media.camera` 镜头数为 0；宿主 Camera2 已实测前后 640×480 枚举、788 帧预览与 178 ms 释放 |
| R08 麦克风与回放 | 宿主权限/静音/占用检查 + `Probe` 录音回放已就绪 | 容器内 PulseAudio 输入通道已存在，真机 10 秒实音回放与抢占场景待真机验收 |
| R09 停机、删除与中断恢复 | 已实现并实测通过 | 不跟软链删除、释放空间预估、外部 `.vrom` 保留、停机确认严格校验 |
| R10 版本与脱敏诊断导出 | 已实现并实测通过 | 严格白名单字段、匿名运行编号、预览快照一致导出、无原始日志与隐私泄露 |
| R11 升级兼容与只读保护 | 已实现并实测通过 | 同签名覆盖 M1 旧实例保留数据；`rootfs.stamp`/格式版本不兼容时只读拦截不写盘 |
