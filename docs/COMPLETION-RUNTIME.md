# OpenDroid 统一异步运行时与图形传输实测

本文中的最终版指 P19 的固定等待预算版。后续 P20 至 P21 的五版对照和分段测量见[图形环事件通知](ADAPTIVE-ASG.md)。P22 和 P23 的后续变更及实际呈现数据见[操作和 3D 实测](FRAME-PACING.md)。

分支 `perf/async-engine`。宿主协程、硬件桥、Wayondroid 和从源码构建的 Kumquat 都接入提交、完成和取消机制。不同进程各自管理执行队列，跨进程通过现有协议和共享内存交付结果。图形路径沿用已有的 ASG 环，改了等待和唤醒两端。

这次优化没有引入 io_uring 系统调用。图形回包仍须按协议顺序消费，不能对整条链路承诺全程零拷贝、无锁或每帧固定的系统调用次数。

本轮没有在所有测项上提速。Android 16 的空载 12 帧读回中位数下降 19.7%，Android 13 增加 9.4%。桥接在并发连接增加后维持相同的线程数，单条状态查询变慢。详见[分阶段实测](#分阶段真机测量)和[图形环实现](#图形指令实际走哪条路)。

## 分阶段真机测量

每格依次给出 P50 / P95，单位为 ms。最后两行独立标注了计数单位。上轮版本已包含[第一轮异步改造](ASYNC-ENGINE.md)，所有版本都用 Gfxstream。命令负载、预热与计时范围见[测量方法](#测量方法)。

### Android 13

| 测量项目 | 上轮版本 | 统一运行时中间版 | 本轮最终版 |
| --- | ---: | ---: | ---: |
| 触控至 12 帧读回 | 181/212 | 177.5/220 | 198/230 |
| 并发慢命令时读回 | 198.5/244 | 197.5/234 | 209/242 |
| 单次 ping | 91.575/100.5 | 87.265/100.64 | 83.01/100.45 |
| 并发慢命令时 ping | 88.875/93.29 | 86.265/95.53 | 86.515/98.73 |
| 客体 true | 100.455/120.92 | 96.415/116.19 | 94.125/113.22 |
| 客体 sleep 0.35 含启动 | 452.195/469.95 | 453.555/469.49 | 451.04/466.9 |
| 1 个慢任务中连发 8 次 ping | 153/194 | 156/197 | 157/187 |
| 8 个慢任务中连发 8 次 ping | 200.5/208 | 196/200 | 195/205 |
| 桥接查询，单连接 | 2.678/4.281 | 4.798/7.061 | 4.243/6.603 |
| 桥接查询，另有 32 个空闲连接 | 2.735/3.746 | 4.079/6.358 | 4.102/7.02 |
| 宿主总线程数，额外连接从 0 到 32 | 44 → 75 | 42 → 42 | 42 → 42 |
| 空闲主动切换次数每秒，helper / Wayland | 2.04 / 0.00 | 2.11 / 0.12 | 1.41 / 0.00 |

### Android 16

| 测量项目 | 上轮版本 | 统一运行时中间版 | 本轮最终版 |
| --- | ---: | ---: | ---: |
| 触控至 12 帧读回 | 154.5/196 | 156/184 | 124/176 |
| 并发慢命令时读回 | 143/182 | 147.5/210 | 140.5/174 |
| 单次 ping | 88.025/98.92 | 90.495/100.71 | 89.21/102.5 |
| 并发慢命令时 ping | 84.04/97.62 | 84.44/96 | 87.8/97.58 |
| 客体 true | 93.365/110.67 | 98.54/114.15 | 103.3/119.2 |
| 客体 sleep 0.35 含启动 | 453.02/473.15 | 458.785/478.37 | 457.325/474.1 |
| 1 个慢任务中连发 8 次 ping | 151/180 | 148.5/171 | 159.5/192 |
| 8 个慢任务中连发 8 次 ping | 201.5/222 | 195/206 | 199/206 |
| 桥接查询，单连接 | 2.198/6.114 | 3.866/5.8 | 4.079/6.083 |
| 桥接查询，另有 32 个空闲连接 | 2.748/4.419 | 3.804/5.012 | 4.077/6.599 |
| 宿主总线程数，额外连接从 0 到 32 | 84 → 84 | 48 → 48 | 49 → 49 |
| 空闲主动切换次数每秒，helper / Wayland | 2.08 / 0.00 | 1.40 / 0.00 | 2.07 / 0.00 |

### 如何解读

上轮版本和本轮最终版在慢命令尚未完成时都能继续处理控制请求，这个能力在 P16 已具备。在 Android 13 上同时执行 8 个慢任务时，8 次 ping 的中位数从 200.5 ms 降至 195 ms。一次触控到 12 帧读回的中位数反而增加了 17 ms，并发时增加 10.5 ms。Android 16 的空载读回中位数减少 30.5 ms，并发时减少 2.5 ms。每组只有 12 次有效读回，几毫秒的差异不宜作为确定性的增益。

桥接在 32 个额外连接下的中位数在 Android 13 上从 2.735 增至 4.102 ms，在 Android 16 上从 2.748 增至 4.077 ms。两套系统在最终版中加连接前后的总线程数都保持不变。上轮 Android 16 开始时线程池已经较大，仅凭该组总数不能推算每个连接的线程成本。测试经过 adb 转发，无法把全部差值归到某个函数。

### 是否保留图形环改动

已有的共享环负责批量传输。本轮新增的主要变量是等待策略。生产者遇到满环，或者消费者要等一段时间才会拿到回复时，按进度唤醒能让出 CPU。对于马上就会完成的同步请求，休眠、唤醒和重新调度可能比剩余等待更耗时。同步读回、资源依赖和 GPU 执行本身也不会因引入队列而消失。

建议暂时将 P19 留在性能分支。防漏唤醒的状态复查、读取失败时退出等正确性改动适合独立验证。当前数据不足以支持整体合入主线。表中的最终版还包含 USB 隔离和桥接调整，无法把所有差异归到图形环。要单独判断图形收益，应在同一份运行时和桥接代码上只切换 P19 的两端补丁，交错测相同图形负载的帧时间分布、进程 CPU 时间、实际唤醒次数和持续功耗。

### 渲染与设备状态

两个客体实际加载的 Vulkan 驱动与对应 APK 内的驱动一致。SurfaceFlinger 与 Probe 都报告 ANGLE、Vulkan 1.1.128、Virtio-GPU GFXStream、Adreno 650 和 gfxstream-25.3.6。核对了电量、振动、传感器和定位四个 HAL 二进制。Android 16 启动中电量为 HAL 初值 82%，桥接可用后切换到手机的 100% 和 USB 充电状态。

Android 13 静止页面四次采样的 [vinefb 帧头](../third_party/wayondroid/app/src/main/cpp/display/vinefb.h)资源 ID 均为 20，显示回执与帧序号均为 4324。这与 [AHardwareBuffer 的展示路径](../third_party/wayondroid/app/src/main/cpp/display/gpu_presenter.h)一致。Android 16 的资源 ID 和显示回执为 0，这些样本没有走该展示路径。客体使用 Vulkan 渲染和最终通过什么缓冲展示属于两项独立检查。

## 图形指令实际走哪条路

这次从构建脚本锁定的 Mesa 25.3.6 和 Gfxstream 源码复核了传输选择。客体的 `vulkan/gfxstream_vk_device.cpp` 通过 `renderControlGetTransport()` 选用 `GFXSTREAM_TRANSPORT_VIRTIO_GPU_ADDRESS_SPACE`。`VirtioGpuAddressSpaceStream.cpp` 创建可映射的 blob，映射中包含环和传输缓冲。用 [build_guest_vulkan.py](../scripts/build_guest_vulkan.py) 的 `prepare_mesa` 可在同一版本源码的 `src/gfxstream/guest` 下复核。

| 截图中的设想 | 对照代码与实测 |
| --- | --- |
| 共享内存和无锁双环 | 原来的 ASG 已有单生产者、单消费者环和原子读写位置。每个上下文有一个普通请求环、大块请求环和回传环。普通请求可以只传偏移与长度。回传是有顺序的字节流，缺少可供每条操作乱序匹配的完成项。[liburing 的 CQE](https://github.com/axboe/liburing/blob/master/man/io_uring.7) 则明确带回请求的 user_data。本项目的 Kotlin 提交与完成队列按编号关联，内部使用短锁。 |
| 批处理和唤醒 | 客体序列化指令后按缓冲空间、取返回值和协议顺序等要求刷新。Kumquat 的 Unix 套接字仍承担上下文、资源、通知和部分 fence 传递。没有依据把每条绘制指令都计作一次 sendmsg，也不能从有环推算出每帧只有一两次系统调用。 |
| 资源注册和零拷贝 | 部分路径可按资源 ID 找到 AHardwareBuffer 并共享底层缓冲。句柄交接、同步、纹理上传、软件合成表面和像素读回各有自己的成本。Probe 12/12 只证明实际渲染和像素正确。 |

这轮对 [Mesa 提交端](../third_party/wayondroid/deps/mesa-patches/mesa/08-asg-progress.patch)和 [Gfxstream 消费端](../third_party/wayondroid/deps/gfxstream-patches/gfxstream/12-asg-progress.patch)配对修改。宿主发布需要唤醒的状态后复查两个输入环，客体通过原子比较交换取得一次唤醒权。双方支持时直接唤醒等在共享字上的渲染线程。控制消息入队后也唤醒同一个等待者。输入环的短等待以约 48 μs 或 16384 次检查为限，随后可无限期休眠，兼容路径仍能用套接字发通知。环满、等待大块传输和等待回复时，先在约 80 μs 或 16384 次检查的预算内等短事务完成，随后登记等待并复查条件。对端推进读写位置后按需唤醒。两端共用 [asg_progress.h](../third_party/wayondroid/gpu/asg_progress.h)，复用对齐填充字，保留原布局。跨进程使用共享 futex，正在传输时的 50 ms 保护超时用于复查对端退出与设备错误。对端未支持该协议或内核不支持当前映射时，仍可能走让出 CPU 的兼容路径。

同步读现在先等回包可读，再检查请求区已释放才接触共享载荷。这样可以少一次仅通知取走请求的唤醒。读到设备错误或流结束时立即结束这次读取。

### 独立测量等待成本

[真机测试程序](../scripts/native_tests/test_asg_progress.cpp)编入同版本 Mesa 环实现，在两个进程之间通过共享匿名映射互发。每轮 200 次请求，对端每次人为延迟约 1 ms，6 轮交替测量。每轮另以两个方向各 32768 个值校验环绕与反压，不计入计时。程序还测了 8192 次输入唤醒、停止时没有新图形指令的情况和登记等待后立刻收到信号的竞争。[测量记录](asg-progress-samples.csv) 只比较接收侧的两种等待方式。

| 等待方式 | 接收线程 CPU 时间中位数 | 整轮耗时中位数 |
| --- | ---: | ---: |
| 无数据时 sched_yield | 221.38 ms | 222.93 ms |
| 等待共享环进度 | 30.94 ms | 255.96 ms |

在这组人为制造的等待中，接收线程 CPU 时间减少 86.0%，整轮耗时增加 14.8%。测试没有启动 Vulkan 驱动、没有测整机功耗，也没有统计游戏每帧的系统调用。以上百分比仅限该程序。

```bash
# MESA 指向 prepare_mesa 解开的源码，CXX 指向 NDK 的 aarch64-linux-android29-clang++
"$CXX" -O2 -std=c++17 -static-libstdc++ -Ithird_party/wayondroid/gpu \
  -I"$MESA/src/gfxstream/aemu/include" scripts/native_tests/test_asg_progress.cpp \
  "$MESA/src/gfxstream/aemu/ring_buffer.cpp" -o "$OUT/asg-progress"
target="/data/local/tmp/od-asg-$$"
adb -s "$SERIAL" push "$OUT/asg-progress" "$target"
adb -s "$SERIAL" shell chmod 700 "$target"
adb -s "$SERIAL" shell -T "$target"
adb -s "$SERIAL" shell rm -f "$target"
```

## 实现与边界

沿用 io_uring 的提交与完成分离、按标识关联、批量处理和背压设计。没有调用 io_uring 系统调用，也没有要求 Android 开放新的内核接口。宿主 Kotlin 进程共享一套 [CompletionRuntime](../engine/api/src/main/kotlin/io/opendroid/engine/api/CompletionRuntime.kt)。原生层在各自拥有文件描述符的事件循环中复用 [CompletionPort](../third_party/wayondroid/app/src/main/cpp/utils/completion_port.h)。跨进程仍使用管道、套接字、共享帧头和通知，双方通过请求编号、实例运行编号或帧序号对应完成结果。

| 路径 | 何时唤醒和交付 | 容量与取消 |
| --- | --- | --- |
| Kotlin | 协程提交非阻塞注册操作，回调投递完成结果。队列空闲时由调用方直接处理首批，超量交给后台协程。每轮最多各取 32 个提交和完成项。 | 数据 192 个名额，控制另留 32 个。取消时摘除待处理项，迟到和重复回调无效。 |
| Wayondroid helper | 可读管道按请求编号分发，子进程退出按 PID 分发。命令在管道 EOF 和进程退出都到达后交付。实例事件携带运行编号，避免为确认旧事件再发状态请求。 | 16 个客体命令，最多 2 个独立删除作业。超时、断连、停止都能注销待处理工作。调试连接单独设置读写截止时间。 |
| 显示和 GPU | 窗口切换交给渲染线程，首帧、首次提交和交互后的下一帧均有回调。Wayland 监听客户端和显示回执，PulseAudio 按音频连接唤醒。 | UI 释放显示会话时不等渲染线程退出。以 [Rust 源码](../third_party/wayondroid/gpu/kumquat/src/main.rs)构建的 libvine_kumquat.so 通过 C ABI 接入同一原生队列，最多接入 16 个 AHardwareBuffer 句柄连接。 |
| 宿主硬件桥 | 异步通道共用两个完成线程，提交 accept、读和分段写操作，首条回复立即发起，后续回复由同一协程分批写出，保留消息边界。相机预览仅保留最新帧，拍照结果单独排队。Camera2 关闭回调唤醒协程，录音线程退出读取后释放设备。 | 两个端口合计最多 48 个连接。文本发件箱 64 项，每批最多 16 条，帧写入共享 3 秒截止时间。 |
| 客体 HAL | 电量由系统广播和配置变动触发推送。Binder 读本地快照，注册回调即交付已有快照，桥接连上后刷新。定位与传感器的连接和握手可由控制事件打断。振动命令和定时回调用一个工作线程。 | 振动队列为 64 项，另保留一个停止名额。断线才重连。启动时先用 HAL 初值，避免 BatteryService 等待启动后才出现的桥接描述文件。 |
| 监测和界面 | 文件变更触发 ANR、tombstone 和 DropBox 检查。可见窗口有输入才登记下一帧与 8 秒超时。硬件页只在数据变化后更新。 | 目录事件合并 120 ms，硬件页刷新间隔下限 500 ms，空闲不重复扫描。保留运行中 12 秒健康心跳和启动看门狗。 |

原生后端对长期注册使用 epoll，对少量临时控制描述符使用 poll，等待截止时间取最近一项。稳定空闲时可睡眠，收到就绪通知才推进对应操作。就绪事件仅说明可以尝试读写，完整读写、协议解析和子进程退出仍由各协议层判定。宿主进程管道、相机取帧、音频采集仍有独立工作线程。Vulkan 指令顺序、缓冲区 fence、相机节拍、故障重连及缺失内核通知时的保底检查仍存在。测试没有覆盖所有驱动和设备的阻塞上界。


真正的 io_uring 可以提交 I/O 或关注某个描述符的就绪状态，执行方再从完成队列取结果。[Linux 的 io_uring 轮询实现](https://github.com/torvalds/linux/blob/master/io_uring/poll.c)仍调用 vfs_poll 并使用内核等待队列，[io_uring_enter](https://github.com/axboe/liburing/blob/master/man/io_uring_enter.2)也允许等待完成。这里的 epoll_wait 是原生事件循环休眠的位置。判断是否还有强制同步，要看慢任务是否占着循环、阻止下一个请求的提交和交付。

## 中间版本暴露的问题

- 最早的电量实现把首次回调推迟到桥接建立后，启动过程中两端会相互等待。现在先交付 HAL 已知值，桥接建立后推送新值。首次回调耗时只反映拿到初值的时间。
- Android 13 在两次覆盖安装后的首次启动中发生过 system_server SIGSEGV。堆栈经过 UsbDeviceManager、HIDL defaultServiceManager 和 RefBase。该版本的 [UsbService](https://github.com/LineageOS/android_frameworks_base/blob/lineage-20.0/services/usb/java/com/android/server/usb/UsbService.java#L175-L188) 根据 android_usb 目录是否存在决定是否初始化设备端 USB 服务。使用虚拟 binderfs 并直接共享宿主 /sys 时，[路径映射](../third_party/wayondroid/tawcroot/src/path_orchestrate.c)不再暴露宿主的 /sys/class/android_usb 子树，保留更具体的显式映射与 power_supply。这个改动针对本机堆栈所指向的触发路径。
- 首版 ASG 在 Android 13 上正常完成像素校验，但空载读回 P50/P95 分别为 298/398 和复测 280.5/363 ms，并发为 308.5/375 和 329.5/363 ms。该版等待短响应时很快进入休眠，常规输入仍经 Kumquat 发送唤醒。改为共享 futex 直接唤醒、合并宿主控制事件并短暂等待就近的回复后，空载为 213/255 ms，并发为 230/259 ms。最终版再合并等待、调整时间预算，桥接回复也改为空闲时立即发起。几项调整一起测试，无法独立归因。

## 测量方法

同一台 OPPO PDHM00，宿主 Android 13、ARM64、4 KB 页、Adreno 650。两套纯净临时客体分别为 Android 13 和 Android 16，均为 720×1600、2048 MB。每个系统前后都复用同一实例和同一 Probe，安装采用整包覆盖。先测上轮版本，再测统一运行时中间版，随后测加入客体 USB 隔离与图形环改动的版本。上轮的桥接测试在其余项目后执行，后续版本先测桥接。后台负载、温度、USB 链路和缓存会影响结果。各组相互独立，未按每个样本交错安装各版本。表中数字为毫秒，依次给出中位数和第 95 百分位，后者取升序第 ⌈0.95 × N⌉ 项。12 次采样的 P95 就是最大值。

- 触控至读回从设备执行 input tap 前打点，至客体 GraphicsProbe 输出 GFXStream 12/12 为止。两种负载交替 13 对，移除首对预热。并发组提前约 150 ms 提交 sleep 0.50。此项包含输入注入、宿主转发、客体调度和 12 帧 GPU 校验，无法直接换算成游戏 FPS 或触控到屏幕发光的延迟。
- 单次控制命令使用电脑单调时钟，含 adb、run-as、调试客户端启动和本地套接字往返。每组 24 次。并发组提前约 80 ms 提交 sleep 0.35，同时校验慢命令返回成功。
- 批量控制在手机端计时，先运行 1 或 8 条独立的 sleep 1.2，250 ms 后连续调用 8 次 ping。计时排除 adb 和 run-as 启动，包含 8 次调试客户端进程启动。检查慢任务在测量前后仍在执行且最终都成功。每组去掉一次预热后保留 12 轮。
- 桥接通过临时 adb 端口转发和一条长连接查询 AUDIO_STATUS，不打开麦克风或音频会话。额外 32 条连接会先各自完成一次请求，再保持空闲。每组预热 20 次，记录 200 次往返。宿主进程的总线程数只在每组开始时读取一次，包含协程池、系统和渲染线程，线程池可跨轮复用。
- 静止 Probe 页面分 3 个约 10 秒的窗口记录帧头与线程主动上下文切换，使用首尾快照实际间隔。它只能说明被采样线程的调度情况，无法代表整机功耗。

[原始样本](completion-runtime-samples.csv) 中 pre 是分支上轮版本，mid 是中间版，post 是本轮最终版本。early 与 repeat 保留首版 ASG 在 Android 13 上的首次实测与复测，direct 是首次改为直接唤醒后的过渡版本。表中不含预热数据。

## 验证范围

- 全量检查通过。当前 13 个模块 129 项单测通过，34 个 ELF 的加载段满足 16 KB 对齐。Linux 上的 rootless、LMKD、Wayland、PulseAudio、display 和帧写入合计 218 项检查通过。另测原生完成端口的批次、定时、复用描述符、取消和过期事件，以及客体 HAL 工作线程唤醒。
- 路径映射的 55 个测试函数在 Linux 上通过。该环境缺少完整 cleat，使用本地断言适配层执行原测试体。共享环程序也在 Linux 上用 ASan 和 UBSan 执行。
- 本次未测试实体 16 KB 页手机、真实相机预览、麦克风录音、实体定位更新或重负载游戏。桥接压力测试只查询状态。
- 最终 APK 的 Android 13 临时实例在覆盖安装后和重启宿主后各启动一次。两次都未产生新的 system_server 崩溃或 tombstone。客体看不到 /sys/class/android_usb，能够读取 /sys/class/power_supply，BatteryService 首次回调记录为 0 ms。首次启动时宿主与客体电量均为 100%。这两次验证只适用于该机型和本次启动条件。
- Android 13 上轮已有的“您的设备内部出现了问题”系统警告仍在。statsd 启动仍有找不到 libstatssocket.so 的日志，[原有启动配置](../third_party/wayondroid/app/src/main/cpp/rootless/rootless_prep.cpp)将其作为单次服务。未确认两者之间的因果关系。
- 最终版在两套客体各触发 26 轮 GLES 检查，包含预热，全部获得当次新产生的 12/12 帧像素读回结果。
- H.264 解码另测一次，各得到 12/12 帧。Android 13 使用 c2.android.avc.decoder，Android 16 使用 c2.ffmpeg.h264.decoder。视频解码器与图形渲染器分别检查。
- 在每个临时实例中运行一条 6 秒 sleep，确认 400 ms 后未完成，再通过宿主界面停止实例。自电脑发起停止点击至命令收到 instance stopped 回复，Android 13 用时 147 ms，Android 16 用时 136 ms。每个系统各一次，只验证请求能够中断。

## 可复现性

| 版本 | OpenDroid | Wayondroid | 完整 Debug APK SHA-256 |
| --- | --- | --- | --- |
| 上一轮 | `cf6f795`，分支记录 `f9e24d8` | `9e92ff6` | `de83a8d242d0cbe337b2b62ad449d3cd17d5f2b2f67bf939558db085649c3c5e` |
| 中间版本 | `66cebe3` | `ee86ec4` | `e55d74bea2741e4eecb6d607b4ce4f78ecc69765c41a3356348148517a396b57` |
| 首版 ASG，仅测 Android 13 | `b24427c` | `e59ce71` | `4a646e9c582e6f62ed618563a41fe3ac7363659e6b9e938c0264fb3ab55da5b4` |
| 直接唤醒试验，仅测 Android 13 | `6db8012` | `24d751c` | `f85eef0ad904a98c7d4e917a5a2e62229741d652dfb9afbb096cf21371ceec0b` |
| 本轮最终版 | `07b204a` | `40be2a8` | `5d7796c851eae44ef3b749e8b6570e0c00c507db8c829aa0f5bad4c47372b575` |

使用相同的完整离线资源，两份内置纯净 VROM 均通过文件名、API、页大小、字节数和 SHA-256 验证。Android 13 为 API 33、4 KB、742980761 字节。Android 16 为 API 36、4/16 KB、921549124 字节。13 项离线资源含清单在各版中名称、长度及 CRC 一致。物理设备只有 4 KB 页，16 KB 页验证限于镜像元数据、打包和 34 个 ELF 的对齐。

按[构建说明](../README.md#初始化与构建)准备依赖。各个版本均保留完整 APK，在同一实例上依次运行。以下坐标仅适用于这次测试的屏幕布局。先确认宿主前台为 OpenDroid，客体前台为 Probe。

```bash
bash scripts/verify_all.sh
python3 -B scripts/verify_bundled_roms.py "$APK" && adb -s "$SERIAL" install -r "$APK"
# 在客体中启动 Probe 后
python3 -B scripts/bench/benchmark_async_engine.py --serial "$SERIAL" --instance "$INSTANCE" \
  --probe-tap 540 1004 --output "$TAG.json"
python3 -B scripts/bench/benchmark_completion_load.py --serial "$SERIAL" --instance "$INSTANCE" --output "$TAG-load.json"
python3 -B scripts/bench/benchmark_async_idle.py --serial "$SERIAL" --instance "$INSTANCE" --output "$TAG-idle.json"
python3 -B scripts/bench/benchmark_bridge_completion.py --serial "$SERIAL" --instance "$INSTANCE" --output "$TAG-bridge.json"
```

Linux 上可在 Wayondroid 的 `app/src/main/cpp/tests/native` 中运行 rootless、wayland、pulse、display 四个脚本。另在 OpenDroid 仓库根目录验证 HAL 握手和中断。

```bash
g++ -std=c++17 -pthread -fsanitize=address,undefined -g -Wall -Wextra \
  -Iguest/common -Ithird_party/wayondroid/app/src/main/cpp/utils \
  scripts/native_tests/test_worker_wake.cpp -o /tmp/test_worker_wake && /tmp/test_worker_wake
```
