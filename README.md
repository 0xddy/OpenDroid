# OpenDroid

在未 Root 的 Android 手机上启动 Android 容器，提供独立宿主 APK、实例管理、权限策略与硬件共享框架。

宿主需要 ARM64 和支持 Vulkan 1.1 或更高版本的 GPU。可导入 Android 13–17（API 33–37）镜像进行兼容性测试。内置的 Android 13 镜像支持 4 KB 页，Android 16 镜像支持 4 KB 和 16 KB 页。所有实例均使用 GPU 渲染，详见[兼容性记录](docs/COMPATIBILITY.md)。

- [产品需求文档](docs/OpenDroid-PRD.md)
- [技术开发文档](docs/OpenDroid-DEV.md)
- [可复现构建清单](docs/BUILD-MANIFEST.md)
- [引擎版本与补丁索引](patches/wayondroid/README.md)
- [图形环事件通知、分段计时与 ARM64 实测](docs/ADAPTIVE-ASG.md)
- [宿主、Android 13 与 Android 16 的 3D 帧率和 CPU 实测](docs/FRAME-PACING.md)
- [SuperTuxKart 逐帧归因、CPU 唤醒与调度探针](docs/GAME-FRAME-ANALYSIS.md)
- [游戏长帧问题清单和下一轮验证顺序](docs/GAME-PACING-ISSUES.md)
- [SuperTuxKart 真机长测、合成开销和温度对比](docs/GAME-PACING.md)
- [统一异步运行时和 Android 13、16 真机对照](docs/COMPLETION-RUNTIME.md)
- [第一轮异步改造与真机对照测试](docs/ASYNC-ENGINE.md)
- [设备兼容性与验证状态](docs/COMPATIBILITY.md)
- [单机型验收记录模板](docs/ACCEPTANCE-TEMPLATE.yaml)

## 仓库结构

- `app/` — 【应用模块】OpenDroid 宿主应用壳层（拆分后的中文 Jetpack Compose 页面、ViewModel、前台服务，不直接依赖具体容器引擎）
- `engine/api/` — 【引擎契约】中立的 `ContainerEngine`、`HardwareBroker`、`BridgeWireProtocol` 接口与错误码（纯 Kotlin/JVM）
- `engine/wayondroid/` — 【引擎实现】Wayondroid 引擎适配库（从锁定子模块暂存源码构建 ARM64 原生组件，含 JNI 绑定、APEX 启动辅助程序和 Vulkan 图形后端）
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

每份宿主 APK 都完整内置 Android 13（4 KB）和 Android 16（4 KB / 16 KB）纯净 VROM。请将 `od13-lineage20-4k.vrom` 和 `od16-lineage23-4k16k.vrom` 放到 `images/` 或 `${OPENDROID_ADDONS_CACHE:-$HOME/AndroidDev/addons-cache}/roms/`。缺少任一镜像时构建会停止。安装前须用 `python3 -B scripts/verify_bundled_roms.py <APK路径>` 复核两份镜像的大小和 SHA-256。

新建虚拟机时，「预载服务」里的 Google Play 商店与服务、Aurora Store、Root、LSPosed 等默认关闭。可选资源随宿主 APK 独立提供，勾选后仅应用到当前实例。自行导入的外部镜像保留原有内容。

### Vulkan GPU 渲染

所有构建变体均从源码编译宿主 Gfxstream 后端和客体 Mesa Vulkan HAL。默认缓存目录为 `${OPENDROID_ADDONS_CACHE:-$HOME/AndroidDev/addons-cache}/gpu`，可通过 Gradle 属性 `opendroid.gpuCache` 指定其他路径。在该目录准备以下文件。构建脚本会逐一校验 SHA-256，上游 dev 下载链接的内容可能变化。

| 下载 | 本地文件名 | 用途 |
| --- | --- | --- |
| [Gfxstream](https://codeload.github.com/google/gfxstream/tar.gz/7f77a8faf1d67311deec9d9a1e5301223c06a039) | `gfxstream.tgz` | 宿主后端和客体 gralloc 头文件 |
| [Mesa 25.3.6](https://archive.mesa3d.org/mesa-25.3.6.tar.xz) | `mesa-25.3.6.tar.xz` | 客体 HAL、Vulkan 编码器和 Kumquat FFI |
| [libdrm 2.4.123](https://dri.freedesktop.org/libdrm/libdrm-2.4.123.tar.xz) | `libdrm-2.4.123.tar.xz` | Mesa 子项目 |
| [rutabaga_gfx](https://codeload.github.com/magma-gpu/rutabaga_gfx/tar.gz/2f0c6a55fd36e61b22a1b3679f69d4273c056602) | `rutabaga_gfx.tgz` | 与 Fork 的 Rust 源码一起编译 `libvine_kumquat.so` |
| [Wayondroid 调试包](https://github.com/yoro1836/wayondroid/releases/download/dev/wayondroid-debug.apk) | `wayondroid-a45f80b.apk` | 仅提取 `libc++_shared.so` |

编译机需要 Python 3、Git、patch、pkg-config 和带 Cargo 的 Rust 工具链。首次构建会按 Fork 的 `deps/mesa-patches/Cargo.lock` 和 `gpu/kumquat/Cargo.lock` 下载依赖。缓存齐备后可用 `CARGO_NET_OFFLINE=true` 离线编译客体驱动。

```bash
git submodule sync --recursive
git submodule update --init --recursive --checkout
cache="${OPENDROID_ADDONS_CACHE:-$HOME/AndroidDev/addons-cache}/gpu"
rustup target add aarch64-linux-android
python3 -m venv "$cache/venv"
"$cache/venv/bin/pip" install meson==1.11.2 ninja==1.13.2 Mako==1.3.12 PyYAML==6.0.3 packaging==26.3
bash scripts/verify_all.sh
```

内置和导入镜像统一通过 Gfxstream 使用宿主 GPU。旧实例升级后自动采用相同路径，启动后可在「系统」的「图形与媒体」查看实际渲染器。缺少图形组件、没有可用的 GPU 或无法确认客体使用了 Gfxstream 时，启动会中止并提示原因。参见 [Vulkan 函数对照](docs/VULKAN.md)。

## LineageOS 23.0 双页测试

Android 12 及以上宿主启动前会检查子进程限制。若 ActivityManager 记录了 `Trimming phantom processes`，可在支持的宿主上打开开发者选项中的「停用子进程限制」。返回后会重新检查。App 不会自行修改宿主设置，也允许选择「仍然启动」。仅凭 `exit=137` 无法区分子进程清理和内存不足。

### 本机无线准备

Android 16 及以上实例还会在启动前检查本机内核信息。即使已停用子进程限制，仍需单独导入内核信息。若虚拟机开机时提示“设备内部出现了问题”，请先确认已导入当前宿主的内核信息，再重启原实例。无需重建实例或关闭 LSPosed。

Android 11 及以上可在设备上完成准备。先停止实例，连接可信 Wi-Fi 并启用系统开发者选项。配对会向 OpenDroid 授予本机 ADB 调试权限，请仅向自己发起的配对通知回复配对码。

1. 在启动提示中选「提高上限并启动」或「导入并启动」。若本机已配对且无线调试可用，App 会校验内核信息和实际生效的上限，准备完成后继续这次启动。
2. 首次配对请点「用通知配对并打开设置」并允许通知。在开发者选项中打开「无线调试」，选「使用配对码配对设备」。
3. **保持系统配对弹窗打开，不要切换应用。** 下拉通知栏，展开 OpenDroid 的「已发现本机配对服务」通知，点「输入配对码」并回复当前六位码。配对完成后再返回应用。通知两分钟后失效。已在分屏模式下可用页内输入。
4. 配对弹窗每次重开都可能换端口和配对码。通知会更新当前配对端口，无需填写 IP。若无法自动发现，可在通知中回复本次配对端口、空格和六位配对码。「高级选项」里的连接端口来自无线调试主页，用于配对后的连接。
5. 配对成功后返回 OpenDroid，App 会验证独立的连接端口。若显示「有配对记录」但暂未发现连接端口，可点「重新连接」或填写无线调试主页的连接端口。若系统已撤销授权，可在「高级选项」中重新配对。
6. 也可在「关于 → 宿主环境 → 本机准备」分别导入内核信息、提高上限或恢复设置。完成后可以关闭无线调试。更换内核后重新导入。

提高上限会将宿主所有应用共享的子进程上限设为 160，保留监控，可能增加内存占用和耗电。上限已足够时会跳过写入，已有自定义设置时不会覆盖。App 会回读 ActivityManager 实际采用的值，无法确认时暂停自动启动。只导入内核信息不会改变上限。

「关于」和「本机准备」中的绿色对勾表示已停用监控，或本次开机内曾验证上限足够。内核信息也已匹配时，关闭容器或退出 App 后可直接启动，无需保持无线调试开启。部分系统会在本次开机期间重置上限。发生进程裁剪、重启手机或在外部改过上限后，可在「本机准备 → 管理与恢复设置」中重新连接复核。若系统已恢复默认值但仍有旧备份，先选「恢复子进程原设置」清除备份，再提高上限。

清除数据或卸载前，请先停机，重新开启无线调试。在「本机准备」中打开「管理与恢复设置」，选择「恢复子进程原设置」。若希望撤销配对，可在系统无线调试的配对设备列表中移除 OpenDroid。关闭无线调试或移除配对都不会自动恢复子进程设置。

本机模式仅连接回环地址，配对身份保存在 Android Keystore。系统未返回连接端口时，App 可尝试本次开机内上一次验证成功的连接端口并重新验证授权。不会保存 IP、配对端口或配对码。部分厂商会限制无线调试或拒绝读取内核文件，App 会提示失败。必要时可尝试下方电脑方式，若系统拒绝相同的 ADB 权限，电脑方式也可能失败。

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
