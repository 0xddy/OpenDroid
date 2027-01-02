# 宿主和两版客体的实际帧率、交互延迟与 CPU 开销

Android 16 在两组 3D 场景中接近宿主的可见帧率，仍有跳帧和额外的 CPU 开销。Android 13 未达到这一水平。以下是同一台真机上每组五轮短测的中位数，不能代替目标游戏的持续实测。

| 60 Hz 模式，3D 为 720×1600 | 宿主 | Android 13，P21 → P23 | Android 16，P21 → P23 |
| --- | ---: | ---: | ---: |
| 每帧 1 次绘制，FPS | 60.62 | 43.12 → 41.00 | 51.89 → 57.42 |
| 每帧 96 次绘制，FPS | 60.62 | 38.36 → 40.57 | 51.34 → 58.03 |
| 列表滚动，FPS | 60.61 | 44.49 → 44.96 | 56.42 → 56.16 |

主要收益来自 Android 16 的 GPU 缓冲区传递。两组 3D 可见帧率分别提高 10.7% 和 13.0%，每 108 帧的同 UID CPU 时间下降 35.8% 和 39.0%。P23 的 3D 帧间隔超过 25 ms 的比例仍有 6.7% 和 5.5%，宿主在同一阈值下为零。列表滚动平均帧率几乎持平，应用收到触摸到首次呈现从 118 ms 降至 71 ms。

即便在 Android 16，帧率接近宿主也不能保证每次刷新都能显示新画面。把每组五轮的帧间隔合并后，批量绘制和多次提交的 P99 分别为 33.04 和 33.03 ms。宿主为 16.72 和 16.71 ms，Android 13 为 49.53 和 49.54 ms。Android 16 五轮批量绘制的范围是 54.37～58.07 FPS，多次提交为 56.25～58.09 FPS。

## 版本和原始数据

主仓库和 Wayondroid 子模块都在 perf/async-engine 分支。P21 取消主动等待的五版对照见[读回实验](ADAPTIVE-ASG.md)。本次用 P21 作为帧率基准，中间版本 P22 用于判断显示链路的影响。P23 同时包含显示和硬件桥改动。

| 版本 | 主仓库 | Wayondroid | 宿主 APK SHA-256 |
| --- | --- | --- | --- |
| P21 | cf710be | 9eb9c49 | `e9340fe05ebf9b68f64d3758bf1326d65410b21de6a146cb0f253a9395b64781` |
| P22 | cfbbd8f | 7a97f5f | `1e949fc49baa5ca922ee5f94ae4a44786550a88ddd1e668b0967ad091de84298` |
| P23 | edde7cf | 7a97f5f | `37528df648f8a51845bb03900d5e6f67bfa29635588bcea842fb90199ebf71f7` |

Probe SHA-256 为 `d5104b2a24b4ecf390b0b5675c05dd1cac3760fef77f7352cdf7094cd761f964`。三个宿主均安装完整包，含两份 VROM、addons/manifest.json 和全部 13 项离线文件。每次安装均核对内置镜像、离线文件大小与 CRC，安装后核对设备端 APK 哈希。

[逐轮样本](frame-pacing-samples.csv)中的 host、base、direct、final 依次是宿主、P21、P22、P23，数字为客体版本。gles13 是在 P22 临时实例上试用的 threaded GLES 合成器，仍由 ANGLE 走 Vulkan。vkui16 是在 P22 临时实例让测试应用的 HWUI 改用 Skia Vulkan。原始时序以应用收到触摸为零点，单位微秒。读数均仅代表本机的测试窗口。

skiagl13 在 P23 的临时 Android 13 实例中设置 `debug.renderengine.backend=skiagl`，测试不使用独立渲染线程的 SkiaGL。配置入口和枚举值见 LineageOS [SurfaceFlinger](https://github.com/LineageOS/android_frameworks_native/blob/lineage-20.0/services/surfaceflinger/SurfaceFlinger.cpp#L756-L770) 和 [RenderEngine](https://github.com/LineageOS/android_frameworks_native/blob/lineage-20.0/libs/renderengine/RenderEngine.cpp#L30-L53)。此设置只用于诊断。三种临时试验均保留 Gfxstream 和 Vulkan 驱动，未写入分发镜像。

## 改了什么

### P22 的 GPU 帧传递

两个客体都使用 ANGLE、Vulkan、Gfxstream 和 Adreno 650。Android 13 在 P21 就有 `wayondroid-gpu` 图层。Android 16 的 `/vendor/waydroid.prop` 写的是 `vine`，运行时 `ro.hardware.gralloc` 却是 `default`。在临时实例中分别补充用户数据配置、把属性设置提前到 early-init，实际结果仍是 `default`。两项试验已撤销。

Waydroid 合成器根据 gralloc 名称选择协议。名称为 default 时用共享内存传像素，Android gralloc 且服务端支持 android_wlegl 时可传缓冲区句柄。参见上游[创建显示](https://github.com/waydroid/android_hardware_waydroid/blob/a575cfcc12ab79a122844218f2c6df5bd208cca0/hwcomposer/hwcomposer.cpp#L758-L767)、[判断分配器类型](https://github.com/waydroid/android_hardware_waydroid/blob/a575cfcc12ab79a122844218f2c6df5bd208cca0/hwcomposer/wayland-hwc.cpp#L1996-L2007)和[选择缓冲协议](https://github.com/waydroid/android_hardware_waydroid/blob/a575cfcc12ab79a122844218f2c6df5bd208cca0/hwcomposer/gralloc_handler.cpp#L317-L335)。这些上游源码用于理解行为，实际结论由手机上的属性、文件和帧序号验证。

实机确认两个 gralloc 文件的 SHA-256 一致，均由 OpenDroid 提供。沿用仅注入 vendor.hwcomposer-2-1 的[兼容库](../third_party/wayondroid/app/src/main/cpp/rootless/hwc_pool.c)，仅当 GPU 标志为 1、Vulkan 驱动是 gfxstream 且原分配器为 default 时向合成器返回 vine。全局属性仍然是 default。因此验证要同时看 GPU 资源编号、宿主确认序号和实际显示图层。这里只消除了原有显示链路里的全帧搬运，其他操作仍可涉及纹理上传、合成和读回。

- [显示服务](../third_party/wayondroid/app/src/main/cpp/display/wayland/wl_server.cpp)先监听再原子发布 input 套接字。[显示桥](../third_party/wayondroid/app/src/main/cpp/display/display_bridge.cpp)先监听目录再尝试连接，去掉 200 ms 定时重连。
- [GPU 呈现](../third_party/wayondroid/app/src/main/cpp/display/gpu_presenter.cpp)按尺寸变化更新几何，复用共享头映射写入已显示帧序号。映射不可用时可写回文件。缓冲请求只在新帧、重建表面或重置后重发，取消 16 ms 与 1 s 的定时重试。保留一次请求的失败期限。当前帧的资源若未能导出且之后一直没有新事件，该帧可能要等下一次更新才能显示。

### P23 的硬件通知和触摸

- [运行时](../engine/runtime/src/main/kotlin/io/opendroid/runtime/OpenDroidRuntime.kt)把运动、定位和后台暂停状态交给[硬件桥](../bridge/android/src/main/kotlin/io/opendroid/bridge/android/HardwareBridgeServer.kt)。状态变化才原子替换描述文件，现有监听端口不变。权限始终由宿主在 OPEN 时检查。
- [客体 HAL](../guest/common/bridge_watch.h)在读取前监听描述文件目录。未发布、未授权或连接失败时等待文件发布、激活、配置或退出事件。传感器、定位和健康服务去掉 300～1000 ms 周期性重试。已建立的连接断开后可重新发起握手。健康服务在启动阶段仍响应本地快照请求。
- [传感器服务](../guest/hals/sensors/opendroid_sensors.cpp)只在写入 flush 完成事件时遇到满队列才启动额外的等待线程。它等待[Android 传感器接口的 EVENTS_READ](https://github.com/LineageOS/android_hardware_interfaces/blob/lineage-23.2/sensors/aidl/android/hardware/sensors/ISensors.aidl)，重建队列时唤醒并保留旧映射直至等待结束。[Android 13](https://github.com/LineageOS/android_frameworks_native/blob/lineage-20.0/services/sensorservice/AidlSensorHalWrapper.cpp#L642)和[Android 16](https://github.com/LineageOS/android_frameworks_native/blob/lineage-23.2/services/sensorservice/AidlSensorHalWrapper.cpp#L207)均在消费后发信号。
- [输入协议](../engine/wayondroid/src/main/kotlin/io/opendroid/engine/wayondroid/WayondroidHelperProtocol.kt)直接向字符串缓冲写四位小数，减少多指移动时的格式化和临时列表。保留边界值和转义回归测试。

## 帧率怎样测

同一台 OPPO PDHM00，宿主 Android 13，Adreno 650，4 KB 页，1080×2400，60 Hz 模式。两个临时客体均为 720×1600、2048 MB、纯净底包、未选服务。宿主直接运行同一个调试版 Probe，使用原生 Adreno GLES。两边在同一块屏幕呈现。虚拟机包含额外的系统、驱动、转发和缩放开销。

[测试场景](../samples/probe/src/debug/kotlin/io/opendroid/probe/PaceActivity.kt)只在调试版 Probe 中提供。每次点击启动 108 帧，结束后没有循环绘制。每组先预热一轮，再测五轮。连续场景保留 EGL 上下文，不读回像素，不调用 glFinish。像素另用独立 Probe 校验。

- 列表由 Android Canvas 绘制，逻辑尺寸 720×1600，每帧位移 23 个逻辑像素。宿主实际窗口像素更多。这组用于观察操作体验，不能当成严格相同分辨率的填充测试。
- 3D 使用相同的 720×1600 EGL 窗口，每帧 96 个运动球体、147456 个三角形，开启深度测试、逐像素光照和高光。批量场景每帧发一次实例化绘制，多次提交场景发 96 次。模拟的是 GLES 3 图形负载，未覆盖具体游戏、复杂纹理、物理、网络、长时间发热或原生 Vulkan 游戏。
- [采样脚本](../scripts/bench/benchmark_pacing.py)在手机上注入触摸，等待本轮的完成日志，读取宿主 SurfaceFlinger 对应图层的实际呈现时间，排除重复、未完成和历史记录。保留从第 9 次绘制开始到倒数第 5 次绘制开始的窗口。共记录 140 轮和 12905 个实际呈现间隔，包括下表中的诊断组。帧率为窗口内间隔数除以该组时间跨度。绘制 FPS 根据应用回调时间计算，可见 FPS 根据实际呈现计算。帧间隔 P95 每轮取第 95 百分位。表中时间、CPU 和 FPS 为五轮中位数，长帧按各轮合并计数。
- 首次变化从测试应用收到触摸到宿主图层的首次呈现，受同时发生的界面更新影响，包含合成和队列延迟。没有覆盖触摸硬件、宿主到客体的输入传递或屏幕像素响应。
- CPU 使用触摸前至完成日志之后，同 UID 存活进程的 /proc 计数差，单位是 CPU 毫秒，可跨多核累计。宿主原生组只含 Probe，虚拟机组包含宿主 OpenDroid、客体进程及转发服务。两组都排除独立的宿主系统服务和 GPU，不能据此推算整机功耗。首尾新增或退出进程未计入。多版本顺序测试，未控制调频，幅度小的变化可能来自运行波动。

### 列表滚动

| 版本 | 绘制 FPS | 可见 FPS | 帧间隔 P95，ms | >25 ms | >50 ms | 首次变化，ms | CPU，ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 60.64 | 60.61 | 16.68 | 0.0% | 0/470 | 35.34 | 1350 |
| 13 P21 | 45.31 | 44.49 | 33.04 | 33.1% | 0/465 | 76.53 | 5320 |
| 13 P22 | 47.79 | 44.41 | 33.04 | 30.7% | 0/453 | 88.10 | 5090 |
| 13 P23 | 48.44 | 44.96 | 33.05 | 34.5% | 0/449 | 88.03 | 5290 |
| 16 P21 | 56.66 | 56.42 | 32.98 | 8.2% | 1/474 | 118.07 | 6270 |
| 16 P22 | 59.99 | 56.79 | 32.99 | 6.5% | 0/446 | 67.89 | 4630 |
| 16 P23 | 60.03 | 56.16 | 32.97 | 7.2% | 0/443 | 71.04 | 4200 |
| 13 GLES 合成 | 33.99 | 34.12 | 49.46 | 68.0% | 0/469 | 83.01 | 6650 |
| 16 Skia Vulkan UI | 59.99 | 56.80 | 32.99 | 6.5% | 0/446 | 74.74 | 4240 |
| 13 SkiaGL 合成 | 20.57 | 20.50 | 66.01 | 97.9% | 129/470 | 78.79 | 9340 |

### 批量 3D

| 版本 | 绘制 FPS | 可见 FPS | 帧间隔 P95，ms | >25 ms | >50 ms | 首次变化，ms | CPU，ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 60.60 | 60.62 | 16.66 | 0.0% | 0/470 | 28.13 | 290 |
| 13 P21 | 44.43 | 43.12 | 33.17 | 37.8% | 1/460 | 72.39 | 5080 |
| 13 P22 | 44.13 | 42.63 | 33.16 | 40.2% | 0/460 | 80.97 | 5240 |
| 13 P23 | 41.24 | 41.00 | 33.35 | 40.0% | 0/463 | 68.59 | 5380 |
| 16 P21 | 52.15 | 51.89 | 33.02 | 13.9% | 0/469 | 101.94 | 5930 |
| 16 P22 | 59.77 | 56.81 | 32.97 | 7.0% | 0/446 | 63.72 | 3950 |
| 16 P23 | 59.91 | 57.42 | 32.95 | 6.7% | 0/447 | 60.53 | 3810 |
| 13 GLES 合成 | 31.64 | 31.32 | 49.51 | 71.5% | 3/466 | 84.16 | 6670 |
| 13 SkiaGL 合成 | 18.16 | 18.15 | 98.89 | 88.7% | 142/471 | 71.12 | 8910 |

### 多次提交 3D

| 版本 | 绘制 FPS | 可见 FPS | 帧间隔 P95，ms | >25 ms | >50 ms | 首次变化，ms | CPU，ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 60.57 | 60.62 | 16.68 | 0.0% | 0/470 | 30.91 | 370 |
| 13 P21 | 38.74 | 38.36 | 49.49 | 46.9% | 0/469 | 70.72 | 5530 |
| 13 P22 | 41.78 | 40.41 | 49.46 | 44.3% | 0/456 | 72.14 | 5290 |
| 13 P23 | 41.59 | 40.57 | 49.47 | 42.2% | 0/460 | 66.38 | 5150 |
| 16 P21 | 50.93 | 51.34 | 33.02 | 19.2% | 0/473 | 106.08 | 6110 |
| 16 P22 | 59.78 | 57.39 | 32.96 | 6.0% | 0/449 | 63.78 | 3900 |
| 16 P23 | 59.87 | 58.03 | 16.85 | 5.5% | 0/452 | 64.60 | 3730 |
| 13 GLES 合成 | 27.14 | 26.72 | 49.54 | 85.5% | 4/469 | 82.43 | 7400 |
| 13 SkiaGL 合成 | 17.73 | 17.64 | 98.88 | 99.1% | 217/470 | 101.73 | 9540 |

## 静止时的 CPU

[静止样本](frame-pacing-idle.csv)均在前台无新增帧的窗口内测量，100% 相当于占满一个核心。每组只有一个短窗口。空白的传感器字段表示该组未单独分离对应进程。

| 组别 | 秒 | 同 UID 合计 | 传感器服务 |
| --- | ---: | ---: | ---: |
| Android 13 P21 | 10.35 | 11.40% | |
| Android 13 P23 | 11.43 | 7.26% | |
| Android 16 P21 | 10.90 | 23.21% | |
| Android 16 P22 | 9.98 | 31.86% | 11.02% |
| Android 16 P22，另一次诊断后 | 12.40 | 33.32% | 12.26% |
| Android 16 P23 | 13.20 | 22.19% | 0.00% |

P23 的 Android 16 传感器服务在这个窗口内的 CPU 计数增量为零，计数精度为 10 ms。前台静止时仍有开销，SurfaceFlinger 和合成服务合计占一个核心约 16%。P22 的第二个窗口处于另一次 HWUI 试验之后，不能用来精确计算单项改动的收益。

在临时 Android 16 实例里打开运动共享后，传感器从监听发布文件切换到连接状态。关闭后回到监听状态，读取次数不再增加。两版系统启动时 BatteryService 均记录 0 ms 收到更新。未在真机模拟定位授权和满队列。另用 [C++ 测试](../scripts/native_tests/test_worker_wake.cpp)验证唤醒时序。

## 独立像素校验

[读回数据](frame-pacing-readback.csv)覆盖两套系统的 P22、P23，四组各做 6 次空载和 6 次并发慢命令。48 次均确认 ANGLE、Vulkan、GFXStream、Adreno 650 和 12/12 帧像素。下表用毫秒列出空载与并发的中位数。整次耗时从注入触摸前的时间戳量到结果日志，首次绘制和 12 次读回为 Probe 内部分段。这个场景每轮重新建立上下文。

| 组别 | 整次耗时，空载 / 并发 | 首次绘制，空载 / 并发 | 读回累计，空载 / 并发 |
| --- | ---: | ---: | ---: |
| Android 13 P22 | 236.5 / 278.5 | 65.8 / 80.9 | 27.4 / 30.1 |
| Android 13 P23 | 213.5 / 258.0 | 57.1 / 81.9 | 24.0 / 29.0 |
| Android 16 P22 | 144.0 / 163.0 | 11.1 / 14.9 | 27.0 / 34.9 |
| Android 16 P23 | 166.5 / 155.5 | 14.7 / 14.5 | 32.4 / 31.6 |

Android 13 空载首次绘制仍较慢。Android 16 空载的整次耗时在 P23 增加了 22.5 ms，不能用连续 3D 的改进来推断短任务也会加速。首次绘制的指令差异见[读回分析](ADAPTIVE-ASG.md)。

## 剩余开销

P23 每 108 帧的 Android 16 Wayland 进程在两项 3D 中仅用 40 和 50 ms CPU，P21 是 1530 和 1600 ms。Android 13 的两个版本一直走句柄，均只用 50 ms。P23 的 Android 13 在批量绘制时可见帧率回落 4.9%，多次提交提高 5.8%，两项的 CPU 时间分别增加 5.9% 和减少 6.9%。列表的首次变化延迟从 76.5 ms 增加至 88.0 ms。

P23 在这两组 3D 下，Android 13 的 SurfaceFlinger 分别用了 2430 和 2260 ms CPU，Android 16 为 1530 和 1480 ms。下一步值得跟踪客体合成、提交到栅栏完成以及宿主显示节拍之间的关系。分进程 CPU 数据无法单独证明哪一个阶段导致跳帧。原生宿主的 CPU 统计不含宿主 SurfaceFlinger，不应与整个虚拟机作等口径功耗比较。

在 P23 上另做了一次全新 Android 16 导入和首次启动。应用自动从解包界面进入启动动画和 LineageOS 欢迎页。运行时 Vulkan 驱动与 APK 内文件的 SHA-256 一致，SurfaceFlinger 报告 ANGLE、Vulkan、GFXStream 和 Adreno 650。全局 gralloc 仍为 default，宿主有 wayondroid-gpu 图层。进入欢迎页后，帧头 GPU 资源号为 20，提交和确认序号均为 2542，硬件桥描述文件已发布。

Android 13 临时实例在多个版本启动时均出现过设备内部问题提示，日志包含 VINTF 对 CONFIG_SECURITY_PERF_EVENTS_RESTRICT 的检查失败。没有屏蔽告警。测试在进入桌面并关闭提示后执行。

保留系统默认的合成配置。Android 13 旧版 GLES 合成的两组 3D 中位数只有 31.32 和 26.72 FPS。禁用 SkiaGL 独立渲染线程时进一步降到 18.15 和 17.64 FPS，CPU 时间也更高。Android 16 调整 HWUI 只看了滚动，未看到明显帧率提升。这些诊断都没有加入产品，也没有用降低分辨率、跳过校验或增加主动等待来换帧率。

## 复测步骤

1. 按仓库构建说明执行 `bash scripts/verify_all.sh`。安装前运行 `python3 -B scripts/verify_bundled_roms.py "$APK"`，安装完整宿主，确认 GPU、双 VROM 和离线资源齐全。
2. 把同一份调试版 Probe 安装到宿主和纯净测试客体。脚本会重新启动 Probe、点击屏幕中央，并查验宿主和客体焦点。测试期间保持屏幕点亮，使用支持按图层导出 SurfaceFlinger 时间戳的设备。宿主原生和两个客体分别运行，每次只启动一个客体。脚本只识别本次测试用到的图层命名，其他系统可能需要适配。
3. 确认每个客体的 3D 应用日志含 GFXStream 以及对应的物理 GPU 型号，另做 Probe 离屏绘制和 12/12 像素校验。检查共享帧头中的 GPU 资源号和已显示序号。只看 EGL 或应用绘制速率无法确认实际送显。

```bash
python3 -B scripts/bench/test_benchmark_pacing.py
python3 -B scripts/bench/benchmark_pacing.py --serial "$SERIAL" --output "$OUT/host.json"
# 前台启动指定实例后
python3 -B scripts/bench/benchmark_pacing.py --serial "$SERIAL" --instance "$INSTANCE" --output "$OUT/guest.json"
# 在静止期的首尾各取一次，使用不同的输出文件
python3 -B scripts/bench/benchmark_pacing.py --serial "$SERIAL" --instance "$INSTANCE" --snapshot --output "$OUT/$POINT.json"
```

test_benchmark_pacing.py 也会回放逐轮样本里的微秒时间戳，复核窗口、帧率和长帧计数。静止期用相同 PID 和进程启动计数匹配进程，求每个进程的用户态和内核态 CPU 时钟增量之和，再除以 CLK_TCK 和采样区间。帧头第 10 个 32 位字段为累计帧数，确认静止期没有重绘。可在 Linux 或 Android NDK 环境下单独编译 [test_worker_wake.cpp](../scripts/native_tests/test_worker_wake.cpp)，头文件目录为 guest/common 和 third_party/wayondroid/app/src/main/cpp/utils。
