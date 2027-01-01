# OpenDroid 设备兼容性与验证状态

遵循 [OpenDroid-PRD.md](./OpenDroid-PRD.md) §1 与 [OpenDroid-DEV.md](./OpenDroid-DEV.md) §8 原则：**支持名单仅收录通过实测验证的机型与系统版本，未测项如实标注“待验证”**。

当前版本要求所有实例使用 Vulkan GPU。历史记录中的软件渲染和实验开关仅适用于对应的旧版本。详见 [R14 全部镜像使用 GPU](#r14-全部镜像使用-gpu)。

## 1. 候选与已验证设备表

| 设备 / 环境 | 架构 & 页大小 | 宿主系统 | GPU / 渲染模式 | 引擎提交 | 状态 | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| Android 16 ARM64 Emulator (`Topnode_Pixel9`) | `arm64-v8a` / 4 KB | Android 16 (API 36) | 软件渲染 (`SOFTWARE`) | `10fd8b4` | 研发基线已验 | M1/M2/M3 主路径已验；需关闭幻影进程限制；无头 macOS QEMU CoreAudio 麦克风需在真机复验 |
| Android 16 AVD (`OpenDroid_API36_4K`) | `arm64-v8a` / 4 KB | Android 16 (API 36) | 软件渲染 | `10fd8b4` | 桌面及重启实测 | 仓库 `od13-compressed.vrom` 搭配 ColorOS 13 预设。默认子进程限制触发一次 exit=137，关闭限制后，同一实例又两次进入桌面并正常停机，未新增异常记录 |
| Android 16 AVD (`OpenDroid_API36_16K`) | `arm64-v8a` / 16 KB | Android 16 (API 36) | 宿主 UI | `10fd8b4` | 宿主与拦截实测 | `google_apis_ps16k`，宿主冷启动通过。4 KB 镜像导入被拒绝，伪声明镜像在启动前被拦截 |
| Android 16 AVD (`R14LOS23_Q4K`) | ARM64 / 4 KB | API 36.1，内核 6.12.38 | 软件渲染 | `9e45632` | 桌面、重启和 Probe 通过 | LineageOS 23.0，已准备内核数据并停用子进程限制 |
| Android 16 AVD (`R14LOS23_16K`) | ARM64 / 16 KB | API 36，内核 6.6.66 | 软件渲染 | `9e45632` | 桌面、重启和 Probe 通过 | 同一 VROM 和配置，安装 Probe 时仍有对齐检查日志 |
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

## 3. 新版引擎第一阶段验证记录

两个独立 AVD 使用 `adb shell getconf PAGE_SIZE` 确认内核页大小。检查结果分为宿主、镜像导入和 Guest 运行三层。

| 范围 | 结果 |
| --- | --- |
| R14 宿主 | 两种页大小均可安装并冷启动宿主 App。16 KB AVD 首页显示环境就绪，默认进入本地导入，三个旧内置项显示“仅 4 KB 页”且不可选。 |
| A4 旧包 | 原始 Android 13 包缺省按 4096 字节处理，导入前阻止创建。单独复制并仅增加双页声明后，启动前报告 `/system/bin/init` 的 `p_align=4096`，拒绝启动时原包与实例均保留。对已解包的错误实例连续重试 5 次，宿主进程未退出、启动计数未增加。 |
| R15 版本和扩展包 | 已验证跨版本清单与 ZIP64。按实际包内 `build.prop` 匹配 ARM64 API 33、35、36。仅旧版精简缓存 `MindTheGapps-13-Core-PlayStore.zip` 在无版本文件时沿用 API 33。新增版本的 HTTP Range 通过本地服务测试，线上核对了 [MindTheGapps 15](https://github.com/MindTheGapps/15.0.0-arm64/releases/tag/MindTheGapps-15.0.0-arm64-20260915_032013) 和 [MindTheGapps 16](https://github.com/MindTheGapps/16.0.0-arm64/releases/tag/MindTheGapps-16.0.0-arm64-20261023_034858) 的 ZIP 目录、架构及版本字段。尚未实测新版 Guest 中的 Google 服务。 |
| 待验证 | Android 17 Guest、联网、实体硬件桥接与 16 KB 真机验收。Android 16 双页启动和应用安装结果见第 6 节。 |

## 4. R12 的 APEX 验证记录

本地 Wayondroid `858d37c` 使用预装模块。在独立的临时目录内，用两个 Android 16 ARM64 模拟器的系统包、`apexd.rc` 和本次 APK 的原生文件，先后运行首次准备与缓存复用。

| 设备 | APEX | CAPEX | 验证结果 |
| --- | ---: | ---: | --- |
| `OpenDroid_API36_4K` | 23 | 24 | 47 个模块的名称、版本、分区、预装路径和状态与系统一致 |
| `OpenDroid_API36_16K` | 24 | 24 | 48 个模块的相同字段与系统一致 |

两台设备的 `linker64`、`libc.so` 和 `dex2oat64` 均与系统启用的文件逐字节相同。检查了三个 Guest init 服务及 shim 的安装内容。CAPEX 解压后的包存放在实例的 `/apex`，所以不比较设备的 `modulePath` 和安装时间。主机测试用属性回调检查了 `activated` 和 `ready` 的顺序。已有 ColorOS 13 实例覆盖安装后进入桌面并正常停机，未新增异常。

这些测试覆盖启动前准备。尚未验证 Android 16 / 17 Guest 的 init、zygote 和 system_server 完整启动。shim 只负责启动状态，未实现 Binder apexservice、在线模块升级、回滚或快照。仅使用可信 ROM，ZIP CRC 和清单一致性检查无法验证 ROM 来源。

## 5. R13 的网络统计与挂载命名空间验证

Wayondroid 在本地 `main` 上通过 `0e14abd` 加入网络统计表，通过 `54d1323` 加入挂载视图切换，随后在 `d21a85e` 补齐 CLAT 表。测试方法见[构建清单](BUILD-MANIFEST.md)。

| 验证环境 | 实测结果 |
| --- | --- |
| Android 16 ARM64 AVD，4 KB 与 16 KB | 两台设备都用 APK 内的引擎完成 Hash / Array 表的创建、固定、打开、查询、更新、删除、遍历和信息读取。覆盖只读描述符、非法地址、哈希冲突和跨进程读写。 |
| 同上 | 两台设备分别完成 128 次挂载视图切换。检查同编号同目标的挂载隔离、`openat` / `readlinkat`、`mountinfo`、fork / exec、旧视图句柄、递归只读及子挂载移动。 |
| Android 16 ARM64 AVD，4 KB | tawcroot 设备模式的原生测试报告 1,731 项通过。用 NDK 27 在临时目录适配 macOS 的工具链路径和 Bash 语法，沿用设备模式已有的跳过条件。 |
| 4 KB AVD 上的 Android 13 既有实例 | 冷启动进入桌面，`boot_completed` 为 1。修复后检查本次启动新增的 DropBox 记录与 Guest 日志，未再看到 `NetworkStats` 和 `BpfInterfaceMapUpdater` 的 BPF 权限错误。 |

Android 13 的 12 张预建表中，10 张采用该镜像的 `netd_shared/netd.o` 布局，另外 2 张采用 `net_shared/clatd.o` 布局。表可由 Guest 程序读写。引擎不加载内核 BPF 程序，不收集真实流量。仍可见 `netd` 访问内核统计程序失败及其后续文件描述符错误。开发时的两版中间构建曾触发 `system_server` 重启，相关历史记录保留。

挂载操作只作用于当前实例的虚拟表。`open_tree` 支持打开已有挂载，`move_mount` 支持移动虚拟子树，`mount_setattr` 支持设置和取消只读属性。未实现分离挂载树和其他属性。尚未用 Android 16 / 17 Guest 镜像验证 `bpfloader`、完整启动与显示服务，也未在 ColorOS / HyperOS 真机上复验。

## 6. R14 的双页验证记录

本地 Wayondroid `1b9e56b`。两台 Android 16 ARM64 模拟器均使用 APK 中的 `libtawcroot.so` 运行临时测试 Guest。完整设备端原生套件另用 NDK 27 编译，沿用 R13 的 macOS 临时构建适配和设备模式跳过条件。

| 检查 | 4 KB AVD | 16 KB AVD |
| --- | --- | --- |
| tawcroot 设备套件 | 1,731 项通过 | 1,731 项通过 |
| `AT_PAGESZ`、跨页读取、保护页边缘的 execve 参数、LMKD 换算 | 4096，通过 | 16384，通过 |
| 仅 4 KB 对齐的静态 ELF | 正常退出 | 加载器在执行前拒绝，退出码 62 |
| 同一个双页 ELF、网络表和挂载切换 | 通过 | 通过 |
| v1 帧缓冲读写与并发帧一致性 | 18 项通过 | 18 项通过 |

第一次在 16 KB 设备上运行完整套件时，映射测试将当前进程的 ELF 按 4096 字节解析，随后崩溃。真实映射测试现使用 `sysconf`，纯几何测试仍分别覆盖两种页大小。修复后重跑两套均通过。

构建工具实测包括 macOS 与 Linux ARM64 容器里的 ext4 和 ZIP64 封装、6 个关键 ELF 逐一错位时拒绝、错误 ABI 与版本拒绝、旧文件保护、绝对链接和构建配置。额外将测试分区扩展至 4,294,983,680 字节，回读 ZIP64 长度与 SHA-256 一致。用本地 Android 16 SDK 的 `default` 和 `google_apis_ps16k` 两套镜像分别提取 system 与 vendor，完成 APEX / CAPEX 准备并核对 6 个关键 ELF。两套各 6 个均通过。

构建控制流程在 Linux 临时目录用模拟的 Soong 命令验证过成功和失败后的配置恢复。尚未完成 LineageOS 全量同步编译，未将 SDK 镜像当成可发布的 Waydroid ROM。A5、A6 仍需同一份真实双页 ROM 在 16 KB 与 4 KB 宿主上验证桌面、硬件桥接与应用安装，真机也待验证。

### R14 早期 APK 回归

- OpenDroid `6b97855` 锁定 Wayondroid `1b9e56b`，20 个 APK 内 ELF 均符合 16 KB 要求。Linux ARM64 容器只解开独立构建包即可完成 6 组封装测试。用模拟的 Android 16 编译输出生成 38.5 KB 测试包，4 KB 和 16 KB 上的 App 均显示双页校验通过。该包只验证导入预览，不含可启动的完整系统。
- 16 KB 上选择原始 `od13-compressed.vrom` 时，导入预览提示仅支持 4 KB 并保留文件。另一个声明双页的旧实例在启动前被拒绝，明确指出 `/system/bin/init` 的 `p_align=4096`。启动计数在重试前后均为 2。
- 4 KB 上既有 Android 13 实例第 14 次冷启动显示桌面，`boot_completed=1`，停机后状态为 `stopped`。异常计数从 38 增至 44。新增 6 条 Guest DropBox 记录涉及 Wi-Fi Supplicant 两项、PackageSettings 两项、SystemServerTiming 和 ActivityManager 各一项，与 R13 末次启动的类别相同。未清除历史记录，尚未满足零新增异常验收条件。

### R14 LineageOS 23.0 双页启动

本轮使用 [waydroid-on-asahi 的 LineageOS 23.0 预编译镜像](https://github.com/UtkarshVerma/waydroid-on-asahi/releases/tag/lineage-23.0)。这是第三方 Waydroid 构建，未从源码重编。镜像和 APK 均留在本地。

| 文件 | SHA-256 |
| --- | --- |
| `system.img` | `d15531bc174ca4eba7daad96cc8088b923326c45380b61f5356a5939c6ad5252` |
| `vendor.img` | `7bc46421d640a26f973cc77f5e660225c82e1ece401e2966428ae0beb90dec45` |
| `od16-lineage23-4k16k.vrom` | `cc774824465c4c6f0ac52f978f1d838cf5cdec4cbfd1e4419784ee48029bb16d` |

1. 两个输入文件与发布页摘要一致。在隔离的 Linux 容器中执行 `python3 tools/rom-builder/package.py /inputs /out/od16-lineage23-4k16k.vrom --api 36`。包大小为 998,812,907 字节。init、linker64、app_process64、surfaceflinger、libc 和 libart 通过 16 KB 对齐检查。
2. 两台专用 AVD 的 `getconf PAGE_SIZE` 分别返回 4096 和 16384。初测观察到宿主 ActivityManager 清理子进程，后续测试临时将 `settings_enable_monitor_phantom_procs` 设为 `false`。未在应用内自动写入设置。
3. 两端传输后的 VROM 摘要均与上表一致。分别导入全新实例，Guest 包含 36 个 APEX 模块。两端均在约 64 秒内从发起导入进入 LineageOS 欢迎页。Guest init 触发 `sys.boot_completed=1`，实例的 `rootless/run/boot_completed` 写入 `1`，ActivityManager 发出 `BOOT_COMPLETED`。
4. 手动完成首次设置，Guest ActivityTaskManager 确认显示 `com.android.launcher3/.uioverrides.QuickstepLauncher`。重启实例后解锁回到桌面，通过 OpenDroid 安装并运行 Probe，两端均记录 `Displayed io.opendroid.probe/.ProbeActivity`。
5. ARM64 原生回归覆盖应用 UID 对安装目录的写保护、netlink 分段写入、空 XFRM 表及最长前缀匹配。两个测试程序在两端均返回预期的 42。另用两台 AVD 自带的 49 / 48 个模块对照解包和复用结果，均通过。

**验收范围**　A6 桌面启动通过。A5 已验证桌面、触摸、重启及应用安装运行。摄像头、麦克风、定位和运动传感器的完整桥接及国产真机验证仍待完成。当前只支持出厂 APEX 清单查询，不提供在线模块更新或 IPsec。

**14740cd 的历史问题**　首次设置和重启时，Guest VINTF 读取的 `kernelSepolicyVersion` 为 0，低于要求的 30，会弹出 Android System 警告。确认后可继续操作。AuthGraph、Secretkeeper、蓝牙和 Wi-Fi 服务仍有异常记录。16 KB 下包管理器还记录了 Probe 对齐检查告警，实际安装和启动成功。未通过零异常验收。

### R14 子进程限制、VINTF 和 HAL 回归

使用 OpenDroid `14ca671`、Wayondroid `9e45632` 和上面的同一份 VROM。两台 AVD 在默认设置下均记录了 ActivityManager 以 `Trimming phantom processes` 终止 `libvine_helper.so` 和 `libbinderd.so`。两者的 `max_phantom_processes` 均为 32，`power_check_interval` 为 300000 毫秒。

1. 安装 Debug APK，按[宿主准备步骤](../README.md)通过已授权的 ADB 提供内核快照。两台 AVD 都测试了默认提示、开发者选项跳转、恢复原值和再次检查。只在测试时将宿主全局监控开关设置为 `false`。
2. 工具读取宿主的 `/proc/config.gz` 和 `/sys/fs/selinux/policyvers`，按 `uname -r` 和 `uname -v` 匹配。Guest 通过只读映射访问，系统 UID 在 libselinux 无法定位挂载点时可从映射中读取策略版本。两端实际值均为 33，框架仍要求至少 30。故意提供过期标记时两端都复现原告警。使用匹配数据后全新实例均进入欢迎页，没有 VINTF 弹窗。
3. 在 `apexd.status=ready` 后发布 `apex.all.ready=true`，使 AuthGraph 和 Secretkeeper 使用完整的 vendor APEX 清单。调整 netlink 文件描述符分配和 arm64 固定加载地址，避免 Wi-Fi 的 `FD_SET` 越界与 16 KB 模拟蓝牙 HAL 的 ASan 地址冲突。只有明确使用 Waydroid 蓝牙模拟服务的镜像才移除蓝牙和 BLE 能力声明。两端均用 `pm list features` 核实，未验证物理蓝牙。
4. 软件渲染改为按需编译着色器。对照启动的显示服务 `onBootPhase` 等待在 4 KB 上由 15089 ms 变为 70 ms，16 KB 由 12412 ms 变为 113 ms。这是本次两轮 AVD 观察值。监控器把带 `Watchdog-Type: pre_watchdog` 头的堆栈记为预警，常规 ANR 仍保留严重级别。
5. 两端均验证欢迎页、Launcher3 桌面、Probe 安装与显示。原生测试覆盖同时打开 40 个 netlink 套接字和安装路径写保护，均返回预期的 42。两端分别使用 49 / 48 个出厂 APEX 验证提取、复用和快照过期。
6. 从每台实例的启动标志出现起，每隔约 30 秒采样一次。两端各 11 次采样，4 KB 覆盖 302.01 秒，16 KB 覆盖 302.07 秒。宿主 App、两个 helper 和 binderd 的 PID 保持一致。Guest 中初始运行的 19 个 vendor 服务、wpa_supplicant 和 Zygote 的 PID 也未变化。没有出现 `restarting`、宿主清理记录、ANR 文件或 tombstone。该结果只覆盖一次检查周期。
7. 首启和连续采样使用引擎提交前的构建。提交后再打包，APK 内各文件只有包含引擎版本号的 `classes4.dex` 发生变化。最终 Debug APK 的 SHA-256 为 `02db08e0685f74b275e12d02bfc61baa5414c34ba3b7923224cc330fe1c68d2f`，与两台 AVD 上覆盖安装的文件一致。停止宿主并重新启动原实例，两端均收到 `BOOT_COMPLETED`，解锁回到桌面，重新安装和启动 Probe 成功。测试结束后两端均将监控设置恢复到原来的未设置状态。
8. `bash scripts/verify_all.sh` 通过，包含 13 个模块的测试任务、原生 APEX、宿主工具、打包及 23 个 ELF 的 16 KB 对齐检查。测试用 APK、截图、日志摘录和摘要保存在本机 `images/R14-host-hal/`，未纳入 Git。

**仍有限制**　默认宿主没有自动解除子进程限制。无法提供匹配内核数据时，Guest 仍可能出现 Android System 兼容性弹窗。软件渲染下，Waydroid 仍会通过通知提示 GPU 未加速、缺少 DMA-BUF 系统堆及 Waydroid 桌面集成不可用，视频播放能力未验证。16 KB 上安装 Probe 时仍记录 `Error occurred while checking alignment of package`，该 APK 内无原生库。本轮验证了进程稳定性，未覆盖实体蓝牙、完整硬件桥接、国产 ROM 真机或长时间压力测试。

### R14 本机无线调试

使用相同的 LineageOS 23.0 VROM 和 Wayondroid `9e45632`。操作步骤见 [README](../README.md)。本轮使用 Android 16 ARM64 模拟器，测试用电脑负责安装 APK、传送 VROM、驱动界面和读取结果。配对、导入和修改或恢复子进程开关都由 OpenDroid 通过本机无线调试完成，未运行电脑端准备脚本。

| 宿主 | 内核 | 配对 | App 内导入 | 关闭无线调试后 |
| --- | --- | --- | --- | --- |
| `R14Wifi_4K`，4096 字节 | 6.12.38 | 自动发现两类端口、通知回复 | 配置 47,423 字节，策略版本 33 | 完成首启、桌面、安装和启动 Probe |
| `R14Wifi_16K`，16384 字节 | 6.6.66 | 自动发现两类端口、通知回复 | 配置 45,595 字节，策略版本 33 | 完成首启、桌面、安装和启动 Probe |

- 两端的 `config.gz` 和 `policyvers` 都逐文件对比 SHA-256，和本机对应文件一致。快照标记与宿主 `uname -r`、`uname -v` 一致。通过 App 停用监控后读回 `false`，恢复后回到初始的未设置状态，备份文件已删除。App 不写入 `max_phantom_processes`。
- 首启使用测试构建（SHA-256 前缀 `351ac0c6581b`）。移开测试快照并重装后，从全新实例的启动检查打开无线准备，复用配对，导入并停用限制。关闭无线调试并返回完成检查后，实例继续启动，未弹出 VINTF 告警。
- 首启后各采样 11 次，4 KB 覆盖 303.75 秒，16 KB 覆盖 303.02 秒。宿主 App、两个 helper、binderd，以及 Guest 首次采样时运行的 19 个 vendor 服务、wpa_supplicant 和 Zygote 的 PID 保持一致。采样期间未观察到 `restarting`、子进程清理、ANR 文件或 tombstone。该时长覆盖一次 300 秒的宿主检查周期。
- 16 KB 测试时发现重新开启无线调试后，系统会短暂上报已失效的连接端口。OpenDroid `bb63e94` 校验本机连接端口是否可用，并保留手动输入。两台 AVD 上最终 Debug APK 的 SHA-256 均为 `5899d8d15d5ebf350b91c244257e20d0e0b077ddb4fb97f0440fdf5238f74f51`。
- 最终包在两端重新导入、恢复并再次停用监控。关闭无线调试后重启已有实例，两端均达到 `sys.boot_completed=1`，收到 `BOOT_COMPLETED`，解锁进入桌面，再次安装和打开 Probe。AuthGraph、Secretkeeper、wpa_supplicant 和 vendor.bluetooth-1-1 均为 `running`。
- 两端重开无线调试，自动识别新端口并恢复原设置。随后在系统中移除 OpenDroid 配对，使用最终包重新通过通知配对，单独导入内核信息并复核摘要，监控设置仍为未设置。测试结束后关闭无线调试。
- `bash scripts/verify_all.sh` 通过，包含 13 个模块的测试任务。Debug 和未签名 Release 包的 25 个 ELF 均通过 16 KB 对齐检查，与上一轮 Debug 包相比未新增权限。运行验证使用 Debug 包。最终 APK、截图、日志摘录及 `SHA256SUMS` 位于本机 `images/R14-wireless/`，未纳入 Git。

**覆盖范围**　16 KB 的 Probe 安装仍记录对齐检查告警，安装与显示成功。分屏手动配对和国产 ROM 真机尚未验证。无线调试准备取决于宿主允许本机配对、读取内核信息和修改相应设置。

### R14 Probe 对齐检查与持续运行

**告警原因**　Probe 只包含托管代码。LineageOS 23.0 的 [NativeLibraryHelper](https://github.com/LineageOS/android_frameworks_base/blob/lineage-23.0/core/java/com/android/internal/content/NativeLibraryHelper.java#L453-L495) 将找不到原生 ABI 的负返回值视为检查失败。16 KB 设备上的 [ScanPackageUtils](https://github.com/LineageOS/android_frameworks_base/blob/lineage-23.0/services/core/java/com/android/server/pm/ScanPackageUtils.java#L425-L455) 在没有显式声明页兼容模式时走到这个分支。旧版日志中的 `Error occurred while checking alignment of package : io.opendroid.probe` 因此不能作为某个 ELF 未对齐的证据。

**修复**　从 OpenDroid `b5077cb` 起，Probe 按 [Android 页大小兼容模式说明](https://developer.android.com/guide/practices/page-sizes#compatibility-mode) 在自身清单中设置 `android:pageSizeCompat="disabled"`，使用系统页大小。Probe 通过 `Os.sysconf(_SC_PAGESIZE)` 展示进程实际读数。宿主、Guest 的系统属性和其他应用的检查路径均未修改。`scripts/verify_all.sh` 检查打包后的 Probe 清单并阻止引入原生库。若将来加入原生代码，应先接入 ELF 和 APK 对齐检查。

**同机对照**　在两台测试机上依次安装定稿 Probe、旧 Probe（SHA-256 前缀 `d6573d420199`）并换回定稿。在 16 KB 下，只有旧版安装时出现上述告警。4 KB 对照组未出现该告警。以下持续运行测试重新创建了两台 AVD，仅使用定稿 APK。

**测试构建**　宿主为 Android 16 ARM64，使用同一份 LineageOS 23.0 VROM 和 Wayondroid `9e45632`。两个 Debug APK 均通过签名验证。两端在首次安装、长测中途和结束、重启打开及覆盖安装后，均核对实际安装文件与交付文件的 SHA-256。

| 文件 | SHA-256 |
| --- | --- |
| OpenDroid-r14-debug.apk | `5899d8d15d5ebf350b91c244257e20d0e0b077ddb4fb97f0440fdf5238f74f51` |
| Probe-r14-debug.apk | `2acf5e79b9912e0a0badded2362cf09a783350ce2a3afb33126c95d38039c3c3` |
| od16-lineage23-4k16k.vrom | `cc774824465c4c6f0ac52f978f1d838cf5cdec4cbfd1e4419784ee48029bb16d` |

| 全新宿主 | Probe 读数 | 持续运行 | 约 30 秒一次的采样 | 交互写入 | Probe 对齐告警 |
| --- | --- | --- | --- | --- | --- |
| R14Soak_4K，内核 6.12.38 | 4096 B | 2060.23 秒 | 69 次 | 92 次，跨度 1931.182 秒 | 0 |
| R14Soak_16K，内核 6.6.66 | 16384 B | 2058.12 秒 | 69 次 | 92 次，跨度 1929.749 秒 | 0 |

1. 由电脑部署宿主 APK、传送镜像、驱动 UI 并采集结果。通过 App 配对、导入内核信息、备份并停用子进程监控，关闭无线调试。两端均从全新实例启动，收到 `BOOT_COMPLETED`，完成 LineageOS 首次设置，进入 Launcher3，再通过 OpenDroid 安装并打开 Probe。两端 `primaryCpuAbi=null`，16 KB 下 `dumpsys package` 显示 `pageSizeCompat=64`，4 KB 下为 0。
2. 从 Guest 发布启动标志起，按宿主 `/proc/uptime` 计算跨度。两端均超过六个 300 秒检查周期。宿主 App、两个 helper、binderd 以及 Guest 的 19 个常驻 vendor 服务、wpa_supplicant、Zygote 和 SurfaceFlinger 保持原 PID。未观察到服务处于 `restarting`、宿主清理子进程、ANR 或原生崩溃。监控开关全程为 `false`，无线调试全程关闭。
3. Probe 打开后，后续 66 次前台采样均为 Probe。另跟踪 Probe 和 system_server 共 63 次，覆盖 1863.84 秒，PID 均未变化。每约 21 秒点击一次「R03 写入测试记录」，逐次读回文件，确认时间戳递增。
4. 长测完成后停止宿主，重新启动原实例。两端均记录重新扫描一个非系统应用，解锁后从应用抽屉打开已有 Probe，随后覆盖安装同一 APK 并启动。首装、启动扫包和覆盖安装三处均未复现告警。重启及覆盖安装后，记录文件均与第 92 次写入逐字节一致。最后通过 App 恢复子进程设置，并关闭无线调试。
5. `bash scripts/verify_all.sh` 通过。宿主 Debug 和未签名 Release 包内各 25 个 ELF 通过 16 KB 对齐检查，两版 Probe 均通过 `zipalign -c -P 16 4`。旧清单、加入模拟原生库两个反向用例均被构建检查拒绝。本机 `images/R14-soak/` 保存 APK、截图、逐次采样 CSV、日志摘录及 `SHA256SUMS`，未纳入 Git。

**验证边界**　本轮覆盖模拟器上约 34 分钟的前台持续运行。未覆盖国产 ROM 真机、后台休眠或高内存压力。Waydroid 的软件渲染、DMA-BUF 和桌面集成通知仍存在。此次清单设置仅针对 Probe，其他无原生库的应用仍可能触发该系统日志。

### R14 启动弹窗与系统通知

**启动弹窗**　在 4 KB 的原实例上，导入宿主内核信息后仍出现“设备内部出现了问题”。启用 LSPosed 时，旧引擎检测到主 Zygote 已加载桥接库，跳过了内核信息读取库。VINTF 读到的内核 SELinux 策略版本为 0，低于要求的 30，宿主实际为 33。Wayondroid `8dbc6dc` 让两个库在主 Zygote 中同时生效。覆盖安装后重启原实例，保留数据和选项，收到 `BOOT_COMPLETED`，未复现弹窗。App 对 Android 16 及以上实例分别检查内核信息和子进程限制。

**通知来源**　这份 LineageOS 23.0 的 `WayDroidService` 在启动完成时检查以下三项。4 KB 和 16 KB 测试机均发出相同通知。构建脚本只对 8 个叠加层二进制文件检查指定字符串，另行检查宿主清单。该结果不涵盖 ROM 的框架、资源和运行时通知。

| 通知 | 本次观察 | 影响 |
| --- | --- | --- |
| Waydroid 整合功能失效 | 服务未取得 Waydroid 的 `UserMonitor` | Waydroid 桌面工具的集成功能不可用。OpenDroid 调用容器内的 `pm install`，两台测试机都成功安装、查询并打开 Probe。 |
| Waydroid 正在无 GPU 加速模式下运行 | 原实例的 SurfaceFlinger 报告 ANGLE 使用 SwiftShader | 图形采用软件渲染，重负载下可能卡顿。 |
| 缺少 DMA-BUF 支持 | 原宿主有 `/dev/dma_heap/system`，容器内不可见 | 部分视频缓冲区共享路径可能受限，尚未实测视频播放。 |

**回归范围**　两台测试机均启用 Google 服务、Root、LSPosed 和熄屏运行，使用同一 Debug APK 首启并重启。两端均收到 `BOOT_COMPLETED`，未复现 VINTF 弹窗。16 KB 测试机记录到 Google 输入法在 `libjni_latinimegoogle.so` 初始化期间多次崩溃，数字健康首启时也因在解锁前访问凭据保护数据崩溃一次。这两项仍待处理。此次为启动回归，未重复上一轮长测。

### R14 桌面集成与媒体回归

本轮针对上节的三条通知。测试使用离线包中的 LineageOS 23.0，VROM 的 SHA-256 为 `6d51d967a0c9ac605a8cabd0e8ca704cfe004419384c009a55418eb9405d7f2f`。原镜像及其框架签名保持不变。

| 项目 | 改动与验证 |
| --- | --- |
| Linux 桌面集成 | 原有 `WayDroidService` 依赖 Linux 桌面的 UserMonitor。OpenDroid 通过容器内的 Android 包管理器安装和启动应用。使用只含资源的 [Android RRO](https://source.android.com/docs/core/runtime/rros) 调整启动服务列表，移除这项不适用的集成。日志确认另外 7 项服务均启动。未修改通知权限、渠道或通知管理器。 |
| 视频缓冲区 | 引擎 `59300ab` 使用宿主应用身份实际分配并映射一页 DMA-BUF。成功时为容器启动及命令执行单独绑定 `/dev/dma_heap/system`，保留 Codec2 的默认池。失败时使用原 gralloc 回退策略。 |
| 视频解码 | 仅当 FFmpeg 服务及其配置已存在、标准配置路径空缺时，才建立 Codec2 列表的相对链接。软件渲染使用支持 YV12 的 gralloc 扩展，按运行时页大小分配缓冲区。Probe 用 MediaExtractor 和 MediaCodec 检查 12 个不同时间戳的可读输出帧以及流结束标志。 |
| GPU | 当前包保持 ANGLE + SwiftShader。打开实例管理的「系统 → 图形与媒体」可查看渲染方式、宿主缓冲区和容器系统堆状态。能力检测按页大小和实际用途请求 HardwareBuffer，不匹配芯片型号。 |

**适用范围**　只有 API 36、`org.lineageos.platform-res.apk` 的 SHA-256 为 `a4edb58aa74880fb0fbbdc8fa7aa8019f09b0d7d144fca5d01b8dcfde4738c56`、产品分区没有自定义 overlay 配置时，才应用这份完整服务列表。升级镜像要重新核对原始数组。检测到其他版本时，只清理本工具安装且内容未变的资源包。原 ROM 仍含 Waydroid 框架代码、资源及部分必要的 HAL 文件名。Probe 的环境抽查仅报告检查到的字段。

**GPU 实验**　两台 AVD 都启用了宿主 GPU。实验版 Gfxstream 已能通过 Vulkan 读到渲染器，进入跨进程共享缓冲区分配时，两端均拒绝 `BLOB` 与 `GPU_DATA_BUFFER | CPU_READ_OFTEN | CPU_WRITE_OFTEN` 的组合。日志分别为 4096 × 1 和 16384 × 1，format 33、usage 0x1000033。[Android 16 模拟器分配器](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/android16-release/hals/gralloc/allocator.cpp#340) 对 BLOB 的 GPU 用途返回 UNSUPPORTED。实验后端未随包交付，硬件渲染仍待解决。

**实测记录**　使用本地 Debug 包 `6aaa3f46b90fbb22d3b839fbf594fe0691029c26e0529f36652eaf2aec46e1bd` 和 Probe `0b3b6c13fa6f36258df03bab4f9da39e69626d31a2c00da27d53671e2f3aef63`。通过 ADB 为临时 AVD 导入匹配的内核信息并暂时关闭子进程监控。未启用 Google 服务、Root 和 LSPosed。先安装上一节的 VINTF 修复版复现三条通知，再保留实例覆盖升级。另清空临时应用数据验证首启，完成 LineageOS 设置，进入 Launcher3 后重启原实例。安装包、Probe 与 VROM 摘要均在设备上逐一复核。

| ARM64 AVD | 升级前 / 后的三项通知 | 全新首启 / 重启 | H.264 覆盖升级 / 首启 / 重启 |
| --- | --- | --- | --- |
| 4 KB，内核 6.12.38 | 3 / 0 | 通过 / 通过 | 12 / 12 / 12 帧 |
| 16 KB，内核 6.6.66 | 3 / 0 | 通过 / 通过 | 12 / 12 / 12 帧 |

两端均记录到 `c2.ffmpeg.h264.decoder` 在同一进程使用 `system` DMA-BUF 堆。首启和重启均查看了容器通知栏，正常显示 Trust 提示，未检出 Waydroid 活动通知。未观察到服务反复重启、ANR 或 tombstone。软件 gralloc 仍会拒绝 4 × 4 的 format 59 请求，未影响本次测试。测试视频仅覆盖 1 秒、128 × 96、12 fps 的 AVC Baseline 字节缓冲区解码，不覆盖视频显示、音画同步、硬解、DRM 或长时间播放。本轮未重新验证 Google 组件、第三方 ROM 或真机。

`bash scripts/verify_all.sh` 通过。Debug 和未签名 Release 包各 29 个 ELF 通过 16 KB 对齐检查，两个 Probe 包通过 ZIP 对齐检查。原生 AVD 回归另行验证了重复准备、保留厂商配置和无系统堆时的配置回退。APK、通知栏截图及摘录位于本机 `images/R14-media/`，未纳入 Git。

**原服务对照**　最后在两台临时实例的产品分区添加自定义 overlay 配置，保持 APK 与内核不变再启动。引擎保留了该配置并撤下自己安装的资源包。原版 `WayDroidService` 恢复运行后，两端均只报桌面整合和 GPU 两项，未再报缺少 DMA-BUF。这说明系统堆修复独立生效，也说明默认实例不再显示 GPU 通知的原因是桌面服务已退出启动列表。实际 GPU 能力应查看宿主诊断。

### R14 真机启动、Vulkan 与缓冲区回归

测试包为本地 Debug 构建，Wayondroid 锁定 `1bb4b67`，APK SHA-256 为 `bf6157d5feb778f1fa2b9d88b014bb626211399accc925e87c3d4f47402a4c19`。同一完整 APK 覆盖安装在已创建的测试实例上，未清除实例数据。使用 LineageOS 23.0。图形测试通过 GLES 上传三角形顶点，逐帧更新颜色并读回 32 × 32 像素。H.264 使用 FFmpeg 的字节缓冲区输出，未验证硬件视频解码或视频 Surface。

| 宿主 | 实际渲染 | GLES | H.264 | 观察 |
| --- | --- | --- | --- | --- |
| OPPO PDHM00，Android 13，4 KB | Adreno 650，Vulkan 1.1.128 | 12/12 | 12/12 | 最终一轮从启动到停机约 160 秒，启动后约 109 个同 UID 进程。GPU、SurfaceFlinger、netd 运行，未见子进程裁剪 |
| Android 16 AVD，4 KB | Gfxstream，Vulkan 1.3 | 12/12 | 12/12 | 两项在同一进程完成 |
| Android 16 AVD，16 KB | Gfxstream，Vulkan 1.3 | 12/12 | 12/12 | 启动或界面切换曾卡住，重试后完成两项。稳定性验收未通过 |

**启动与子进程**　OPPO 的 ActivityManager 确实记录过 `Trimming phantom processes`。参考 [VOS 的处理](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/adb/ProcessLimit.kt#L29-L34)，新增有限上调和恢复选项。这台设备拒绝写入全局监控开关，允许通过已授权的 ADB 将子进程上限从 32 临时设为 160。测试结束后删除临时覆盖值，复核实际值 32、全局开关和覆盖值均为 null，随后卸载测试包。无线调试与电脑工具共享备份格式。本轮实机使用 USB ADB，无线配对没有在这台设备上全流程复测。

**旧内核**　4.19.157 宿主还触发了 Guest 的 Android 25Q2 网络 BPF 加载器最低版本检查。对该系列旧内核上使用用户态映射的目标 ROM，选择其兼容 ABI，运行原始 Guest 加载器创建所需的映射。保留宿主内核和 uname。参见 [LineageOS KernelUtils.h](https://github.com/LineageOS/android_packages_modules_Connectivity/blob/lineage-23.0/bpf/headers/include/bpf/KernelUtils.h#L32-L45)。内核 GPU 工作量统计跟踪点仍不可用。

**图形**　详见 [Vulkan 1.1–1.4 函数对照](VULKAN.md)。该轮旧版构建默认使用软件渲染。真机的原始 GPU 服务退出与桥接层调用不可用的渲染通道和队列入口有关。视频缓冲区还有独立的问题，CPU 用的 YUV 平面被当成可导出的 GPU 图像。早期改成线性 Vulkan 缓冲区后，16 KB AVD 报告绑定内存句柄无效并退出。最终对纯 CPU 的 Codec2 块和 YUV 平面直接分配共享内存，GPU 图像仍通过 Vulkan 处理。

**剩余风险**　16 KB AVD 的启动失败包含 SystemUI 等待 SurfaceFlinger 的调用栈。另有渲染线程在 Gfxstream 创建同步对象时等待的记录。日志中的 `sync_merge` 错误在正常运行的真机上也出现过，不能单据此归因。当前检查不等同于持续帧率、长时间压力、16 KB 真机或全部 Vulkan 应用通过。实验渲染仍需独立验证跨进程外部内存与同步对象的有效性。

`bash scripts/verify_all.sh` 通过。Debug 包的 33 个 ELF 通过 16 KB 对齐检查。构建、校验、日志和各设备 Probe 截图在本机 `images/R14-gpu/`。以 `SHA256SUMS`、`OPPO-verified.txt` 和 `complete-gpu-*.gl` 为最终一轮记录。

### R14 全部镜像使用 GPU

OpenDroid `d9adab1`，Wayondroid `cfb2862`。完整 Debug APK 的 SHA-256 为 `9f8b47187ffaa426f6453d70d79cd1676bffd905743533d793f46aeb964f8b6c`。本地交付目录为 `images/R14-gpu-required/`，包含两份 APK、`SHA256SUMS` 与 `GPU-verified.txt`。

| 宿主 | 客体 | 验证结果 |
| --- | --- | --- |
| OPPO PDHM00，Android 13，4 KB | 原有 Android 16 实例 | 覆盖安装后启动完成。宿主选中 Adreno 650，Vulkan 1.1.128。SurfaceFlinger 报告 ANGLE 和 Virtio-GPU GFXStream，SystemUI 已绘制 63 帧。未向该实例安装 Probe。 |
| 4 KB AVD | Android 13 旧实例、Android 16 导入实例 | 两者均使用 Gfxstream，Probe 图形读回和 H.264 解码均为 12/12 帧。 |
| 16 KB AVD | Android 16 旧实例、Android 16 导入实例 | 两者均使用 Gfxstream，Probe 图形读回和 H.264 解码均为 12/12 帧。 |

升级前两个旧实例分别使用 llvmpipe 和 SwiftShader，均记录了 `SOFTWARE`。升级时未重建实例。另用仅提供 SwiftShader 的 4 KB AVD 验证失败路径，后端拒绝 CPU 设备并退出，界面提示 GPU 启动失败。恢复宿主硬件加速后，同一实例可启动并通过 Probe。

该轮旧版构建在 OPPO 上可以分配 GPU 数据缓冲区，客体未检测到可读的 DMA-BUF 系统堆。视频解码单独验证，以上结果不代表硬件视频解码、16 KB 真机或全部外部镜像已通过测试。

### R14 DMA-BUF 系统堆

OpenDroid `8b4edfb`，Wayondroid `efb7486`。完整 Debug APK 的 SHA-256 为 `006c7ae6c56e6a1eaa11cf6dd0526070a7ec856d5314f6568ce3be34365c2789`。本机 `images/R14-dma-buf/` 包含完整安装包、Probe、校验值和 `DMA-BUF-verified.txt`。

OPPO PDHM00 的 `4.19.157-perf+` 内核没有 `/dev/dma_heap/system`，应用可以通过 `/dev/ion` 上的系统堆分配 DMA-BUF。引擎优先实测原生系统堆，失败时按类型查询 ION 系统堆，不依赖机型、堆名或固定编号。只有通过分配、映射和 CPU 同步读写后才向客体提供 `/dev/dma_heap/system`。兼容路径只转换系统堆分配请求，返回内核分配的 DMA-BUF 文件描述符。两种接口都不可用时保留原有回退路径。接口依据见 [Android 的 DMA-BUF 与 ION 文档](https://source.android.com/docs/core/architecture/kernel/dma-buf-heaps) 和 [Android 4.19 内核的 ION 接口定义](https://android.googlesource.com/platform/system/memory/libion/+/master/original-kernel-headers/linux/ion_4.19.h)。

启动时，客体 `/vendor/bin/system_heap_probe` 分配一页缓冲区，检查 `FD_CLOEXEC`、同步写入、解除映射、重新映射和同步读回。三组测试另用客体 `libdmabufheap` 交替申请一页、8193 字节及 1 MiB 的缓冲区。各组循环前后的文件描述符数量一致。每组均从 Probe 解码进程的日志核对了 `Using DMA-BUF heap named: system`。

| 宿主 | 客体 | 宿主分配接口 | 分配及读回 | H.264 解码 | GLES 像素读回 |
| --- | --- | --- | --- | --- | --- |
| OPPO PDHM00，Android 13，4 KB | Android 16 纯净临时实例 | ION | 256/256 | `c2.ffmpeg.h264.decoder` 12/12 | Adreno 650，Vulkan 1.1.128，12/12 |
| 4 KB AVD | Android 13 | DMA-BUF Heap | 256/256 | `c2.android.avc.decoder` 12/12 | Gfxstream，12/12 |
| 16 KB AVD | Android 16 | DMA-BUF Heap | 256/256 | `c2.ffmpeg.h264.decoder` 12/12 | Gfxstream，12/12 |

OPPO 已删除临时实例并恢复原有 Android 16 实例。原实例启动完成，记录到 `systemHeap=true`、`gpuDataBuffer=true` 和 Adreno 650，未向原实例安装 Probe。宿主子进程设置与测试前一致。两台 AVD 使用原生系统堆，独立的 GPU 数据缓冲区探测仍返回 `false`。本轮未验证 16 KB 真机、硬件视频解码或长时间播放。

### R14 国产宿主与新 GPU 回归

OpenDroid `4e74fd8`，Wayondroid `bea6a4c`。完整 Debug APK 的 SHA-256 为 `7328b78585d67b4ef19fa8bb98f2eb655aa66ed561ffc2311995239eada48e11`。本机交付目录为 `images/R14-host-compat/`。两个 VROM 均使用纯净底包，预载服务独立打包，默认关闭。

#### 从上游问题提取的检查项

| 上游观察 | OpenDroid 的处理 | 仍需验证 |
| --- | --- | --- |
| [NestBox 天玑 7400 Ultra](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/issues/4) 和 [Redmi 12](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/issues/5) 的启动问题 | 客体单独处理设备热插拔事件，避免读取宿主热插拔流。强制设置接收缓冲区遇到权限拒绝时改用普通设置。 | 实机核对 ueventd 和 init 是否能完成冷启动。 |
| [NestBox 的 Mali 缓冲区处理](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/blob/b88c435c01df37181f96ad9dd98bd269cb6f04c7/scripts/gpu_server.patch) 和 [POCO X6 Pro 反馈](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/issues/7) | 逐个检查共享文件描述符。不能确定数据文件时使用共享暂存。R8 等格式分配失败时返回错误，允许下一个请求继续执行。 | 天玑 8300 Ultra、Mali-G615 的真实多描述符布局和格式协商。 |
| [VOS 的 Adreno 740 分配问题](https://github.com/GreyCodeNetwork/VOS/blob/fecefe30aa19b76598e33b8a8701750882c243f9/scripts/vk_ahb_shim.c) | 使用 gralloc 实际分配的缓冲区和 Vulkan 返回的格式、内存类型、大小。对零大小单独请求专用导出。详见 [Vulkan 外部内存](./VULKAN.md#android-外部内存与同步)。 | [VOS 实测记录](https://github.com/GreyCodeNetwork/VOS/blob/fecefe30aa19b76598e33b8a8701750882c243f9/README.md#L102-L105) 涉及的骁龙 8 Gen 2、7s Gen 3 仍需 OpenDroid 真机验证。 |
| [红魔 9 Pro 反馈](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/issues/12) | 保持按设备和图形队列能力选择 GPU。保留 CPU 视频平面路径，实际合成和显示由 GPU 渲染。 | 骁龙 8 Gen 3、8 Elite 及更新平台需实测队列、图像共享和视频平面。没有开启未经验证的多平面 YUV 直接访问。 |
| [VOS 的失效文件描述符处理](https://github.com/GreyCodeNetwork/VOS/blob/fecefe30aa19b76598e33b8a8701750882c243f9/scripts/patch_tawcroot.py) 和 [NestBox 文件复制问题](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/issues/11) | 仅对客体 init 会话内当前进程自己的描述符目录检查有效性。只有明确返回 EBADF 才去掉已关闭项。运行时二进制完整复制并检查长度，保留磁盘镜像的稀疏复制。 | HyperOS 的 Zygote 启动和不同厂商文件系统上的升级安装。 |
| [NestBox 的渲染线程与句柄复用分析](https://github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS/blob/b88c435c01df37181f96ad9dd98bd269cb6f04c7/scripts/patch_gfxstream.py) | 在源码中检查反向映射归属，阻塞时分段休眠，在销毁上下文并等待渲染线程之前取消未完成的等待。 | 实际丢失前序指令的来源和长时间并发负载仍需跟踪。 |

宿主品牌只影响操作提示。退出码 137 可能来自内存压力、后台管理或系统子进程监控。已确认上限生效时，应用不再建议重复解限。提示覆盖小米系、OPPO 系、vivo、iQOO、华为、荣耀、中兴、努比亚、红魔、魅族和联想，不会自动修改厂商后台策略。参考 [VOS 的厂商设置引导](https://github.com/GreyCodeNetwork/VOS/blob/fecefe30aa19b76598e33b8a8701750882c243f9/app/src/main/java/io/greycode/vos/xiaomi/OemGuide.kt)。

#### 本轮实测

三组环境均安装同一份完整 APK。每次测试先核对实际渲染器和系统堆分配结果，再用 Probe 解码 H.264 并读回 GLES 像素。

| 宿主 | 客体 | 数据缓冲区路径 | 首启视频 / 图形 | 追加检查 |
| --- | --- | --- | --- | --- |
| OPPO PDHM00，Android 13，4 KB，Adreno 650 | Android 16 | Vulkan 1.1.128，GPU 数据缓冲区探测通过 | 12/12 帧、12/12 帧 | 系统堆读写通过，原实例已恢复 |
| 4 KB AVD | Android 13 | Vulkan 1.3.0，共享暂存 | 12/12 帧、12/12 帧 | 12 次 Probe 进程重建和 3 次容器重启通过 |
| 16 KB AVD | Android 16 | Vulkan 1.3.0，共享暂存 | 12/12 帧、12/12 帧 | 12 次 Probe 进程重建和 3 次容器重启通过 |

每次重建 Probe 都核对独立进程的 12 帧图形读回，每次重启容器都复测视频和图形。最终包的两台 AVD 在所查日志中未发现新增 ANR、致命异常或 Vulkan 指令长等待。早期引擎 `63603af` 在 16 KB 首启时出现过一次 SystemUI 锁屏服务超时（20 秒），当时客体渲染线程等待呈现，宿主解码器持续等待前序指令。最终包在上述样本中没有复现，仍无法确定前序指令缺失的原因。

### R14 SystemUI 与后台长测

2027-01-01，统一使用纯净 LineageOS 23.0 客体和 Vulkan GPU。实机为 OPPO PDHM00、Android 13、4 KB 页、Adreno 650。两台 Android 16 AVD 为 ARM64，使用同一台 Mac 的 GPU，分别为 4 KB 和 16 KB 页。未覆盖 16 KB 真机。

**复现与定位**　旧版 `48a2616` 在 4 KB 第二次、16 KB 第四次冷启动都出现 SystemUI ANR。前者为开机广播超时，后者为 KeyguardService 等待 20 秒。两次宿主解码器都已经完成第 300 条并在等待发往队列的第 302 条。客体清理线程在发送 `vkDestroyBuffer` 前等锁，渲染线程持锁等待 `vkQueueWaitIdle` 回复。详见[线程栈和发送顺序](VULKAN.md#systemui-线程与-vulkan-指令等待)。

**后台判断**　回到宿主列表时 Activity 仍可能处于前台。现在只有绑定了 Surface、处于运行状态且已恢复显示的实例才检查输入后 8 秒内是否更新帧。离开画面取消未完成的输入检查，仍按原有隐私要求暂停硬件共享。心跳只累计客体命令实际超时，连续两次才报告疑似无响应。此前出现过仅 7 毫秒就返回“实例未运行”却计作超时的记录。真实的客体 ANR、崩溃和退出仍单独采集，旧记录不再作为当前告警展示。

**长测中断**　对照版 `4aa0321` 已按新顺序发包。其 16 KB 首轮长测约 4 分半时，宿主实际子进程上限从 160 降为 32，ActivityManager 记录 `Trimming phantom processes`，引擎退出码为 137。未将这段并入通过的场次。仅在临时模拟器固定此项并核对 `dumpsys activity settings` 后重新计时。OPPO 沿用原有上限 160。另一次 16 KB 停机中，GNSS HAL 退出触发 `system_server` 重载，属性服务已拒绝写入 `persist.sys.xtra-daemon.enabled`。此记录保留在历史中，和启动时的循环等待分开统计。

**资源释放**　对照版三场完整测试中，GPU 服务线程数分别从 39 增至 96（OPPO，第 7 分钟开始采样）、51 增至 109（4 KB AVD，第 7 分钟开始）、32 增至 102（16 KB AVD，第 45 秒开始）。补上线程退出时的[传输流引用释放](VULKAN.md#短生命周期绘制线程)后，两台 AVD 又各运行了 32 轮独立绘制线程测试和 6 次冷启动。每轮读回 12/12 帧，未再出现逐轮增加一个线程的现象。

**修复版**　OpenDroid `ca8a7d5`、Wayondroid `9810b95`。三台设备用同一份完整 APK，SHA-256 为 `75aba452ad4944d1ea91830ec71f2d0442037ea699af0297b951d148ed9e01bb`。逐一核对实例实际加载的 HAL 文件与 APK 一致。每场约 30 秒一轮，回宿主列表 23 次、回系统桌面 23 次，每次在后台至少 12 秒，返回后复查焦点、帧计数和像素读回。每台均完成 71 轮 GLES 和 25 轮 H.264，每轮 12/12。视频为 FFmpeg 解码，图形为硬件 GPU 渲染。

| 宿主 | 持续时间 | GPU 线程 | GPU 文件描述符 | GPU RSS（MiB） | 补测音量面板超时帧 |
| --- | ---: | ---: | ---: | ---: | ---: |
| OPPO 4 KB | 35 分 09 秒 | 23 → 23 | 371 → 381 | 194.3 → 201.8 | 34/154 |
| AVD 4 KB | 35 分 05 秒 | 25 → 26 | 362 → 434 | 277.0 → 572.8 | 15/162 |
| AVD 16 KB | 35 分 04 秒 | 26 → 27 | 362 → 434 | 291.3 → 427.9 | 9/176 |

三场修复版长测均未见新增 ANR、Vulkan 指令长等待、致命异常或健康事件。宿主 App、客体 init、GPU 服务、SurfaceFlinger、system_server 和 SystemUI 的采样 PID 未变。长测后分别预热一次，在客体触发 5 次音量面板，均能显示和退出。表中末列是这段交互前后 SystemUI 的 `dumpsys gfxinfo` 增量。16 KB 在补测前的累计数据为 70/97 帧超时，包含启动阶段。该样本只能说明启动后能交互，仍存在明显的慢帧。

**后续观察**　OPPO 第 5 分钟至结束时，GPU 服务的 DMA-BUF 数量均为 228，`sync_file` 从 21 增至 25。两台模拟器的 `goldfish_pipe` 描述符都增加了 72 个，RSS 也有增长。仍需定位模拟器传输资源的回收时机，并在 16 KB 真机上复测。未对具体芯片做分支处理。

独立图像测试在 OPPO 上通过 RGBA8888、BGRA8888、RGB565、RGBA FP16 和 RGB10A2，R8 被拒绝后可继续分配 RGBA8888。两种页大小的 AVD 都返回零分配大小，专用导出通过 4 种格式，BGRA8888 和 R8 被拒绝。OPPO 的 BLOB 句柄还包含一个可写的 32 KiB DMA-BUF。数据文件与该文件同样大小时，选择器拒绝猜测。这里单独验证了选择器的拒绝结果，真实应用触发该尺寸时的逐块暂存性能仍待测。

OPPO 临时实例和测试文件已删除，原实例启动完成，`systemHeap=true`、`gpuDataBuffer=true`。宿主子进程上限测试前后均为 160。两台临时 AVD 的上限均已恢复为 32，测试机已删除。H.264 解码器分别为 `c2.ffmpeg.h264.decoder`（Android 16）和 `c2.android.avc.decoder`（Android 13）。硬件视频解码、长时间稳定性、16 KB 真机及上表列出的新平台仍待实测。

OPPO 已移除临时实例并恢复原实例，核对 `boot=1`、SystemUI 已绘制 154 帧、Adreno 650 渲染和系统堆可用。子进程上限与监控设置和测试前一致。本地逐轮数据在 `images/R14-systemui/soak.csv`。
