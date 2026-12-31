# OpenDroid

在未 Root 的 Android 手机上启动 Android 13 容器，提供独立宿主 APK、实例管理、权限策略与硬件共享框架。

宿主已支持 ARM64 4 KB 和 16 KB 页检测。可导入 Android 13–17（API 33–37）镜像进行兼容性测试。离线包中的 Android 13 镜像仅支持 4 KB。Android 16 ARM64 模拟器已用同一份 LineageOS 23.0 镜像在两种页大小下启动容器并通过 Probe 的 H.264 解码测试。该版本使用 OpenDroid 安装应用，图形仍由软件渲染。详见[桌面集成与媒体回归](docs/COMPATIBILITY.md#r14-桌面集成与媒体回归)。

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
- `engine/guest-hals/` — 【容器叠加层】容器端 AIDL HAL 和 `su` 构建与 `GuestOverlayProvisioner`、`GuestPackageIdentityResolver`
- `engine/runtime/` — 【运行期门面】`OpenDroidRuntime` 与 `RootAuthorizationCoordinator`，统一编排引擎、叠加层、宿主桥接与实例控制
- `core/instance-manager/` — `InstanceController`、`DeviceEnvironmentProfile`（默认镜像宿主 + 旗舰机型预设/自定义）、脱敏报告
- `core/image-manager/` — `.vrom` 镜像校验、SHA-256 核对与安全解包
- `core/permission-manager/` — 容器内按应用 Root 授权与真机硬件共享策略
- `bridge/` — 硬件桥接层：纯 JVM 通道 Broker（`location`、`sensors`、`camera`、`audio`）+ Android 真机驱动与 TCP 桥服务（`bridge/android/`）
- `guest/` — 容器端 C/C++ AIDL HAL（GNSS / 12 类全传感器 / Camera2 / Health / Vibrator / gralloc）与 `su` 源码
- `third_party/wayondroid/` — Git Submodule，锁定至 `0xddy/wayondroid` 的已验证提交
- `patches/wayondroid/` — Fork 补丁索引
- `samples/probe/` — 通过标准 Android API 检查持久化、运行环境和硬件能力的测试应用
- `scripts/` — 子模块校验、跨平台 NDK 构建与 ROM 打包脚本

## 初始化与构建

```bash
git submodule sync --recursive
git submodule update --init --recursive --checkout
bash scripts/verify_all.sh
```

### 可选 Vulkan 渲染器

普通构建默认使用软件渲染。实验版需要 Meson、Ninja 和两个校验过的本地输入。将 [Gfxstream 源码](https://codeload.github.com/google/gfxstream/tar.gz/7f77a8faf1d67311deec9d9a1e5301223c06a039) 保存为 `gfxstream.tgz`，将 [Wayondroid 调试包](https://github.com/yoro1836/wayondroid/releases/download/dev/wayondroid-debug.apk) 保存为 `wayondroid-a45f80b.apk`。上游 dev 链接会变，脚本拒绝与固定 SHA-256 不符的文件。构建只从调试包提取三个桥接库，Gfxstream 后端从源码打补丁编译。

```bash
cache="$HOME/AndroidDev/addons-cache/gpu"
python3 -B scripts/test_vulkan_dispatch.py --cache "$cache"
./gradlew -Popendroid.gpuCache="$cache" :app:assembleDebug :samples:probe:assembleDebug
```

停止 Android 16 实例，在「系统」开启「Vulkan GPU 加速（实验）」后重新启动。「图形与媒体」可查看实际渲染器。遇到黑屏或卡在开机动画时，停机并关闭该开关。支持范围和复测步骤见 [Vulkan 函数对照](docs/VULKAN.md)。

## LineageOS 23.0 双页测试

Android 12 及以上宿主启动前会检查子进程限制。若 ActivityManager 记录了 `Trimming phantom processes`，可在支持的宿主上打开开发者选项中的「停用子进程限制」。返回后会重新检查。App 不会自行修改宿主设置，也允许选择「仍然启动」。仅凭 `exit=137` 无法区分子进程清理和内存不足。

### 本机无线准备

Android 16 及以上实例还会在启动前检查本机内核信息。即使已停用子进程限制，仍需单独导入内核信息。若虚拟机开机时提示“设备内部出现了问题”，请先确认已导入当前宿主的内核信息，再重启原实例。无需重建实例或关闭 LSPosed。

Android 11 及以上可在设备上完成准备。先停止实例，连接可信 Wi-Fi 并启用系统开发者选项。配对会向 OpenDroid 授予本机 ADB 调试权限，请仅向自己发起的配对通知回复配对码。

1. 在「关于 → 宿主环境 → 无线调试准备宿主」或启动提示的「本机准备」进入。
2. 选择「发送配对通知并打开设置」，允许通知。在开发者选项打开「无线调试」，选择「使用配对码配对设备」。保持弹窗打开，下拉通知栏回复六位配对码。若设备无法自动发现端口，回复配对弹窗中的端口、一个空格和六位配对码。通知两分钟后失效。也可分屏打开设置和 OpenDroid，使用「分屏手动配对」。
3. 返回 OpenDroid。若连接端口未自动填写，输入无线调试主页「IP 地址和端口」的端口。它与上一步的配对端口不同。
4. 选择「导入内核信息」。如需「停用子进程限制」，单独点击并确认。此更改影响**宿主全部应用**，可能增加内存占用和耗电。只导入内核信息不会修改此设置。
5. 完成后可关闭无线调试。点「完成」返回，启动提示会重新检查内核信息和子进程限制。内核升级后请重新导入。已有配对可在下次打开无线调试时复用。

若厂商拒绝更改全局监控开关，可选择「提高子进程上限至 160」。此操作保留监控，改变整个宿主的默认上限。已有自定义值时会停止操作。写入后若系统尚未确认生效，请检查实际值。启动前仍可能需要点「仍然启动」。

清除数据或卸载前，请先停机，重新开启无线调试，在同一页面「恢复子进程原设置」。若希望撤销配对，可在系统无线调试的配对设备列表中移除 OpenDroid。关闭无线调试或移除配对都不会自动恢复子进程设置。

本机模式仅连接回环地址，配对身份保存在 Android Keystore。部分厂商会限制无线调试或拒绝读取内核文件，App 会提示失败。必要时可尝试下方电脑方式，若系统拒绝相同的 ADB 权限，电脑方式也可能失败。

### 电脑 ADB 备用方式

在已安装 Debug APK、已授权 ADB 的 ARM64 测试设备上，先停止实例。将下方序列号替换为 `adb devices` 中的目标设备。第一条命令仅复制当前宿主的内核配置和 SELinux 策略版本，供 Guest 启动时校验。

```bash
python3 scripts/prepare_r14_host.py --serial emulator-5556 --snapshot
```

如果需要用 ADB 停用子进程限制，可选用下方命令。该设置对**整个宿主**生效，优先于开发者选项。工具在 App 私有目录保留原值，测试结束后请在清除数据或卸载之前恢复。直接粘贴应用内的 ADB 命令不会生成此备份。

```bash
# 保留监控并提高上限。如需停用监控，可改用 --disable-limit
python3 scripts/prepare_r14_host.py --serial emulator-5556 --raise-limit
# 测试完成并停止实例后恢复
python3 scripts/prepare_r14_host.py --serial emulator-5556 --restore-limit
```

使用电脑方式时，内核更新后要重新执行 `--snapshot`。若 ADB 无权读取任一文件，工具会报错。缺少匹配数据时，部分宿主仍会出现 Android System 兼容性告警。详见[验证范围和已知问题](docs/COMPATIBILITY.md)及[开源致谢](docs/ACKNOWLEDGEMENTS.md)。

## 许可证

本项目采用 GNU General Public License v3.0，详见 [LICENSE](LICENSE)。底层引擎集成自 [Wayondroid](https://github.com/yoro1836/wayondroid)（GPL-3.0）及 `tawcroot`（MIT），容器镜像依赖 [Waydroid](https://github.com/waydroid/waydroid) / LineageOS 构建。
