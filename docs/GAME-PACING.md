# SuperTuxKart 长帧、合成和 GPU 栅栏真机实测

在 OPPO PDHM00 的 60 Hz 模式下，宿主直接运行 SuperTuxKart 1.5 可维持约 60 FPS。Android 13 和 Android 16 的客体在全分辨率比赛中都达不到宿主的流畅度。[此前的短场景](FRAME-PACING.md)覆盖的工作量较轻，不能用于推断实际游戏帧率。

## 同一赛道和 2400×1080 分辨率，每组十分钟

P26 包含宿主刷新反馈、按序回收和批量接收栅栏。P29 在此基础上传递实际 GPU 完成信号，修复硬件 Binder 和临时呈现栅栏的文件回收。两次长测之间包含多项改动，无法用这组成绩把收益精确分摊给其中一项。测试顺序为宿主、P26 的 Android 13 和 16、P28 的 Android 13、P29 的 Android 16 和 13，组间另有诊断和构建工作。

### 物理呈现

帧间隔取宿主显示图层上相邻两次实际呈现的时间差。以 60 Hz 估算，超过 25 ms 通常已错过至少一次刷新。超过 50 ms 的间隔单独统计。末列是这些间隔的全长之和，包含正常绘制所需时间，不能理解为全部可消除的额外延迟。

| 组别 | FPS | 中位 ms | P95 ms | P99 ms | 最长 ms | >25 ms | >50 ms | >50 ms 的间隔累计时间 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 59.99 | 16.49 | 16.59 | 32.95 | 33.76 | 1.08% | 0.00% | 0.0 s |
| Android 13 P26 | 21.40 | 49.46 | 82.42 | 98.95 | 115.26 | 89.63% | 20.76% | 193.7 s |
| Android 13 P28 | 28.85 | 32.99 | 65.97 | 66.12 | 115.81 | 76.30% | 7.40% | 84.4 s |
| Android 13 P29 | 29.29 | 32.98 | 65.92 | 66.08 | 115.47 | 76.45% | 6.46% | 74.8 s |
| Android 16 P26 | 23.66 | 49.41 | 65.88 | 66.07 | 99.31 | 96.01% | 6.08% | 56.5 s |
| Android 16 P29 | 25.35 | 33.07 | 49.77 | 66.06 | 99.08 | 90.70% | 4.00% | 39.5 s |

P26 到 P29，Android 13 从 21.40 提高至 29.29 FPS，超过 50 ms 的间隔累计减少约 119 秒。P28 到 P29 仅增加 0.44 FPS。Android 16 从 23.66 提高至 25.35 FPS，增加 1.69 FPS，超过 50 ms 的间隔累计减少约 17 秒。两组 P29 仍有超过四分之三的间隔超过 25 ms，P99 均在 66 ms 左右。最慢一帧的时长也没有明显下降。[尚未解决的问题与验证顺序](GAME-PACING-ISSUES.md)单独跟踪。

### 每两分钟的帧率和超过 50 ms 的间隔比例

各格依次给出 FPS 和超过 50 ms 的比例。

| 组别 | 第 1～2 分钟 | 第 3～4 分钟 | 第 5～6 分钟 | 第 7～8 分钟 | 第 9～10 分钟 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 59.98 / 0.00% | 60.07 / 0.00% | 59.18 / 0.00% | 60.38 / 0.00% | 60.34 / 0.00% |
| Android 13 P26 | 23.08 / 16.06% | 21.76 / 20.18% | 20.81 / 21.66% | 20.89 / 22.94% | 20.45 / 23.50% |
| Android 13 P28 | 30.92 / 4.50% | 29.26 / 6.69% | 27.92 / 8.98% | 27.89 / 9.15% | 28.24 / 8.03% |
| Android 13 P29 | 30.59 / 3.84% | 28.68 / 7.61% | 29.52 / 7.31% | 28.90 / 6.95% | 28.78 / 6.72% |
| Android 16 P26 | 24.04 / 5.72% | 24.27 / 4.77% | 23.41 / 5.98% | 23.25 / 7.67% | 23.32 / 6.33% |
| Android 16 P29 | 26.25 / 3.24% | 24.79 / 4.47% | 25.83 / 4.00% | 25.07 / 3.99% | 24.84 / 4.36% |

### CPU、GPU 和内存

CPU 100% 表示一个逻辑核心。每帧 CPU 时间是全部相关进程累计消耗的 CPU 毫秒除以实际呈现间隔数，允许不同核心同时工作。客体 SurfaceFlinger (SF)、硬件合成服务 (HWC) 和 Kumquat 已计入 UID 总数。宿主只统计游戏，客体统计整套虚拟系统。GPU 只反映整机采样窗口。PSS 是单次按进程汇总的内存快照。

| 组别 | UID CPU | CPU ms/帧 | 客体 SF ms/帧 | HWC ms/帧 | Kumquat ms/帧 | 整机 GPU | PSS MiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 76.72% | 12.79 | — | — | — | 74.97% | 349.6 |
| Android 13 P26 | 193.48% | 90.41 | 18.80 | 8.14 | 12.91 | 55.79% | 2519.5 |
| Android 13 P28 | 228.51% | 79.22 | 16.55 | 6.70 | 11.85 | 64.45% | 1672.5 |
| Android 13 P29 | 232.16% | 79.25 | 16.73 | 6.69 | 11.68 | 65.67% | 1855.6 |
| Android 16 P26 | 207.42% | 87.69 | 14.47 | 7.49 | 12.26 | 58.56% | 2500.2 |
| Android 16 P29 | 214.17% | 84.47 | 14.12 | 7.81 | 11.85 | 60.11% | 1825.0 |

相对 P26，Android 13 每帧 CPU 时间减少约 12%，客体合成进程从 18.80 降到 16.73 ms/帧。由于每秒显示更多帧，客体合成进程 CPU 总量从 40.22% 上升至 49.02%，OpenDroid UID 增加 38.68 个百分点。Android 16 每帧 CPU 时间只减少约 4%，HWC 每帧耗时反而略增，UID 增加 6.75 个百分点。两组都没有达成整体低占用目标。

### 温度和系统热状态

| 组别 | 机身开始 → 结束 °C | 机身峰值 °C | 电池峰值 °C | CPU 峰值 °C | GPU 峰值 °C | 最高热状态 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 宿主 | 34.10 → 33.83 | 34.12 | 29.7 | 45.9 | 44.0 | 0 |
| Android 13 P26 | 34.26 → 32.35 | 34.48 | 30.0 | 46.7 | 42.4 | 0 |
| Android 13 P28 | 34.63 → 33.93 | 34.63 | 29.7 | 52.1 | 45.9 | 0 |
| Android 13 P29 | 33.93 → 34.87 | 35.29 | 30.3 | 49.8 | 47.5 | 0 |
| Android 16 P26 | 34.83 → 32.66 | 34.83 | 29.3 | 47.1 | 44.8 | 0 |
| Android 16 P29 | 33.95 → 32.98 | 33.95 | 28.9 | 47.8 | 45.9 | 0 |

峰值取自每十秒一次的采样。各组开场温度不同，未按环境温度或起始温度归一化。未观察到系统热状态升级，无法据此判断功耗相同。

## 长帧发生在哪一段

Android 13 的 P26 全分辨率栈另起一次同配置比赛获取。8 秒两线程共 16.03 秒，未能还原的调用链约为 0.58%。还原后的游戏线程栈出现了以下调用。

```text
vk_common_QueueSignalReleaseImageANDROID
  gfxstream_vk_QueueSubmit2
    ResourceTracker::on_vkQueueSubmitTemplate<VkSubmitInfo2, VkSemaphoreSubmitInfo>
      VkEncoder::vkQueueWaitIdle
```

[Android 交还图像的实现](https://gitlab.freedesktop.org/mesa/mesa/-/blob/mesa-25.3.6/src/vulkan/runtime/vk_android.c#L398-459)传入空的 VkFence，同时向队列提交一个可导出二进制信号量。旧的 [Gfxstream Android 补丁](../third_party/wayondroid/deps/gfxstream-patches/gfxstream/05-android-resource-lifetime.patch)禁用外部同步，目的是避免把特殊的负描述符交给需要有效 fd 的传输层。这样 [ResourceTracker](https://gitlab.freedesktop.org/mesa/mesa/-/blob/mesa-25.3.6/src/gfxstream/guest/vulkan_enc/ResourceTracker.cpp#L6383-6535) 会将信号量移出 GPU 提交，放进 post_wait_sync_fds。列表非空时，在游戏线程上等待队列空闲。这个分支在 1080p 的 Android 13 上尤为明显。

在 Android 16，ANGLE 的 postSubmitCheck 及查询栅栏占用仍突出。仅移除图像交还路径的同步无法消除命令编码、缓冲区创建和查询栅栏的同步读回。不能在没有完成依据时缓存成功状态，或把队列提交本身当成 GPU 完成。[栅栏查询语义](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetFenceStatus.html)和[重置语义](https://docs.vulkan.org/refpages/latest/refpages/source/vkResetFences.html)要求区分每次使用。缓存内存要求也不能替代创建对象时返回的真实资源和错误。[缓冲区创建语义](https://docs.vulkan.org/refpages/latest/refpages/source/vkCreateBuffer.html)

在 Android 13 P28 的 1080p 另一次取样中，326 帧全部由客户端合成。客体游戏层期望 26.53 FPS，客体报告 26.51 FPS，宿主物理呈现 26.71 FPS。游戏图层的 post2acquire 中位数为 5 ms，latch2present 为 11 ms。真实栅栏允许游戏先交还图像，接收方仍需等图像可用。这些数据与下节 720p 记录的分辨率和采集时刻不同。

Android 13 P29 的 1080p 窗口中，322 帧全部由客户端合成。客体期望和报告均为 28.00 FPS，宿主物理呈现 28.08 FPS。post2acquire 中位数为 6 ms，latch2present 为 13 ms。

Android 16 P29 的 1080p 诊断窗口里 309 帧全部是客户端合成。客体游戏层通过 TimeStats 报告 27.50 FPS，latch2present 的中位数为 8 ms。另一个略短的宿主图层窗口为 26.53 FPS。该次客体图层没有返回逐帧 latency 数据，无法配对计算。

### 辅助对照中的 720p 游戏图层

在 720p 比赛稳定后，另外截取相邻的客体游戏图层和宿主呈现窗口。客体合成器没有完整的物理显示栅栏，第一列是期望时间，第二列是客体报告的呈现时间。两侧窗口只有近似重合，不能用两组同下标时间相减计算传输延迟。另开短窗口收集客体 SurfaceFlinger TimeStats，结束时关闭统计。

| P26 游戏 | 客体游戏层期望 FPS | 客体报告 FPS | 宿主物理 FPS | 客体 / 宿主超过 25 ms | 客体 CLIENT 帧 | latch 到 present 中位数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Android 13 | 29.11 | 29.08 | 29.16 | 81.75% / 81.75% | 295 / 295 | 9 ms |
| Android 16 | 28.57 | 28.39 | 28.83 | 86.40% / 84.92% | 287 / 287 | 8 ms |

两端都在约 29 FPS，游戏层期望帧本身的间隔也已超过 30 ms。单靠提高宿主呈现频率，无法补回这些缺失的游戏帧。客体在这两个窗口里每帧都由客户端合成。TimeStats 的 frameDuration 直方图中位数分别为 22 和 16 ms。它与应用渲染、排队及显示有重叠，不能简单相加。两个窗口的 post2acquire 都记录为 0 ms，也不能据此断言 GPU 立即完成。

### 同步耗时来自哪里

在正式采样之外，向真机的游戏主线程 SDLThread 和客体合成线程 RenderEngine 同时附加 Simpleperf。记录 8 秒、200 Hz、帧指针回溯，包含调度切出时间。使用与发布驱动相同的构建输入恢复符号，并校验去符号后的驱动与实机 APK 文件一致。旧版重建对照和 P26 的 Mesa、Gfxstream 宿主后端二进制逐字节相同。

下表取游戏线程上的包含子调用的时间占比。分母为**两个线程合计约 16 秒**。每行有包含关系，不能横向相加，不能当作 GPU 执行时间或估算提速百分比。Buffer 列为 VkEncoder::vkCreateBufferWithRequirementsGOOGLE，查询列为 ResourceTracker::on_vkGetFenceStatus。

| 构建和场景 | AddressSpaceStream::readFully | 查询栅栏 | 创建 Buffer | 重置栅栏 | 队列等空闲 |
| --- | ---: | ---: | ---: | ---: | ---: |
| P23 Android 13 720p | 34.22% | 14.23% | 11.62% | 2.11% | 6.18% |
| P23 Android 16 720p | 33.12% | 18.03% | 6.42% | 5.18% | 3.43% |
| P26 Android 16 720p | 32.47% | 18.11% | 5.60% | 5.25% | 3.43% |
| P26 Android 13 1080p | 37.46% | 10.72% | 8.50% | 1.40% | 16.59% |
| P26 Android 16 1080p | 34.43% | 15.82% | 8.87% | 4.99% | 4.70% |
| P28 Android 13 1080p | 30.73% | 13.78% | 13.07% | 2.07% | — |
| P29 Android 13 1080p | 30.53% | 14.02% | 13.08% | 1.94% | — |
| P29 Android 16 1080p | 32.12% | 17.42% | 7.78% | 5.34% | — |

表中的破折号表示在当前报告阈值下未发现相应的游戏线程调用。使用未剥离二进制的符号范围复核了 VkEncoder::vkQueueWaitIdle，在报告中逐项检查已列出的驱动符号。这一结果只描述当前采样窗口。

P29 游戏线程上，Android 13 和 16 的交还图像路径分别占双线程总采样时间的 3.65% 和 3.50%。原生信号量导出本身仍有代价。两版的队列等空闲均未在 0.25% 阈值的报告中出现。以上数据无法证明其他场景都不再进入该路径。

### 游戏线程被图形工作线程唤醒后的开销

以下是独立的约 11 秒 Perfetto 窗口。每行仅计入由执行过 QueueSubmit 的 Kumquat 工作线程唤醒的 SDLThread 完整休眠片段。最后两列是其中同一工作线程在休眠期间完整提交，且最后一次提交结束后超过 5 ms 才唤醒的子集。

| 版本 | 唤醒次数 | 唤醒前挂起 ms | 唤醒后排队 ms | 提交后超过 5 ms 的次数 | 这些提交结束到唤醒累计 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| P26 Android 13 | 5,403 | 4337.18 | 1726.95 | 193 | 2122.53 |
| P26 Android 16 | 8,398 | 3037.64 | 2696.78 | 24 | 173.95 |
| P28 Android 13 | 6,947 | 2170.11 | 1757.62 | 0 | 0.00 |
| P29 Android 13 | 6,943 | 2244.82 | 1766.58 | 0 | 0.00 |
| P29 Android 16 | 8,759 | 2434.67 | 2831.60 | 0 | 0.00 |

P28 的 Android 13 游戏线程在交还图像的调用上从 16.60% 降到 3.85%，其中可见导出信号量的调用。队列等空闲在 0.25% 的报告阈值下没有出现。另一组独立证据是同一工作线程在提交后超过 5 ms 才唤醒游戏线程的情况从 193 次降到 0 次。改动消除了这个采样窗口里的长等待，无法证明所有路径都已异步化。唤醒后的排队时间并未随之减少。查询栅栏和创建缓冲区的包含时间占比上升，实际帧数也增加了，不能推断单次调用变慢。

在 Android 16，提交后超过 5 ms 才唤醒的游戏线程样本也从 24 次降到 0 次，整局比赛仍只有 25.35 FPS。独立采样中，游戏线程被 Kumquat 工作线程唤醒后约有 2.83 秒处于可运行状态，等待 CPU，超过该组唤醒前的 2.43 秒挂起时间。栅栏查询在两线程合计时间中的占比为 17.42%。这些数据提示交还图像以外的开销也值得单独定位。下一步应分别记录每次栅栏查询的提交代次、是否就绪、宿主处理时间和唤醒后排队时间，再判断能否用同一代次的真实完成事件替代重复往返。缓冲区创建也需要单独的分布统计。

[分组数据](game-wakeups.csv)还列出客体 RenderEngine 的结果。Perfetto 的 ftrace 配置有部分事件不可用，每份记录均保留了实际使用的调度切片和 QueueSubmit 标记。Android 13 的三份记录中，P26、P28、P29 的解析器另分别丢弃了两个、一个、两个负时间戳。各行是对实际记录到的样本求和，分组已先舍入到 0.01 ms。与 Simpleperf 和十分钟帧率分别采集，不逐帧对齐。

## 这版改了什么

| 版本 | OpenDroid | Wayondroid | 验证用完整 APK 的 SHA-256 |
| --- | --- | --- | --- |
| P23 初测 | edde7cf | 7a97f5f | `37528df648f8a51845bb03900d5e6f67bfa29635588bcea842fb90199ebf71f7` |
| P23 重建对照 | edde7cf | 7a97f5f | `fac963b78ad9783e45cd2c7d81044d1bf0937393ea04bd3751414cb8a23bb99e` |
| P25 | 1afa478 | a71d0b1 | `3d4abfb91e2ba0179d0d4684f927feea7e9a676a33fa3694c3fe2772472b2b42` |
| P26 | fe28db4 | 5708d3a | `252a1123ba5e7e48bd7c743f3074ce5cab0c0f28eaf8a8d018697bde025316d8` |
| P27 | aa2e858 | b1142f9 | `f6dc23b17539030ddfcaaed3d4fef8a2502c6bd44e4a0223a8d7c4c253212e2f` |
| P28 | 6839503 | 8b281b2 | `18ae474dbfa38a6d380f1884b7e6a44d0661d1730f858a742fb825a1c5d98ab0` |
| P29 | 7def8df | 73940e0 | `044423963a514ec64ba03c535bd1c439722802e80bc34d05d7a1868899b1ccf1` |

- [GPU 提交](../third_party/wayondroid/app/src/main/cpp/display/gpu_presenter.cpp)启用支持机型的 SurfaceControl 背压，最多保留三笔待完成事务。交给显示线程的[栅栏队列](../third_party/wayondroid/app/src/main/cpp/display/frame_fences.h)收集本次呈现和前一缓冲区的释放栅栏。Binder 回调只交接描述符并通知 eventfd，原有完成端口一次接收多帧已就绪的栅栏。只有从队首先后满足条件的事务能推进释放帧号。切换表面时清理旧队列。
- [Wayland 服务](../third_party/wayondroid/app/src/main/cpp/display/wayland/wl_server.cpp)经原有订阅连接接收宿主实际栅栏时间戳，通过 `wp_presentation` 反馈。失效帧发 discarded，无法得到有效时间戳时不使用软件时间猜测屏幕扫描时刻。订阅存续期间，超时不能替代缓冲释放确认。上游[合成器](https://github.com/waydroid/android_hardware_waydroid/blob/a575cfcc12ab79a122844218f2c6df5bd208cca0/hwcomposer/hwcomposer.cpp#L283-L302)用反馈调整 VSync 相位。两个系统的日志都确认收到宿主栅栏。上游 HWC 仍有自己的 VSync 线程，反馈不会取消该线程。
- [Binder 适配](../third_party/wayondroid/tawcroot/src/binder.c)用私有 futex 挂起竞争槽位的调用者，按线程缓存已安装的信号掩码，合并对齐 Parcel 数据和对象表的受检读取。只剩一个阻塞套接字时直接接收，仍能取消的事务保留对信号和响应的联合监听。未加主动等待、人工升频或固定绑核。
- [实例控制器](../core/instance-manager/src/main/kotlin/io/opendroid/instance/DefaultInstanceController.kt)保留显式选择的分辨率和密度。历史元数据没有此字段时，沿用原有自动尺寸行为。[启动属性](../third_party/wayondroid/app/src/main/cpp/rootless/rootless_prep.cpp)允许 Waydroid 游戏按请求横屏，同时保留显式旋转策略。对照 [Android 13 DisplayRotation](https://github.com/LineageOS/android_frameworks_base/blob/lineage-20.0/services/core/java/com/android/server/wm/DisplayRotation.java#L416-L421)。P25 只识别含打包 APEX 的系统，P26 同时覆盖 Android 13 的扁平化 APEX。
- 没有启用无释放栅栏的单层直通。上游 [HWC 图层提交](https://github.com/waydroid/android_hardware_waydroid/blob/a575cfcc12ab79a122844218f2c6df5bd208cca0/hwcomposer/hwcomposer.cpp#L341-L380)将图层释放栅栏设为 -1。宿主对合成结果的确认不能证明游戏输入缓冲可以重用。实现直通前需要端到端传递真实的输入缓冲释放信号，覆盖遮挡、旋转、切换窗口和丢帧路径。

### P27 与 P28 的处理

- [宿主 Gfxstream](../third_party/wayondroid/deps/gfxstream-patches/gfxstream/14-android-sync-file.patch)只为请求 SYNC_FD 的二进制信号量准备导出。在第一次提交前，用现有内部命令的保留 ID 确认当前上下文、设备扩展、导出函数和该信号量本身是否支持。Android 不把 opaque fd 当同步文件。保留 ID 超出客体 32 位同步对象编号的取值范围。
- [客体 Mesa](../third_party/wayondroid/deps/mesa-patches/mesa/10-android-sync-file.patch)把可导出的信号量留在提交里，再经 Gfxstream 和 Kumquat 现有通路获取一次原生文件描述符。收到宿主成功且明确返回的已触发值 -1 时，用独立的内部返回码传到客体，避免将负数放入 SCM_RIGHTS。无能力时在提交前选择原有的 Vulkan 时间线。导出失败后不会再尝试消费同一次信号。[Khronos 导出所有权](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetSemaphoreFdKHR.html)和[导入时的特殊值](https://docs.vulkan.org/refpages/latest/refpages/source/VkImportSemaphoreFdInfoKHR.html)。
- Kumquat 旧的等待函数忽略 timeout，读取 eventfd 后再写回。该做法既会阻塞状态查询，也不适用于 sync_file。修改后只观察可读状态，零超时只检查一次，阻塞调用按调用者的期限等待内核通知。只在信号中断后按剩余时间重新进入系统调用。导入的外部依赖无法满足时返回错误。未改成主动等待，也没有用延时掩盖 GPU 未完成。
- P27 的 Android 13 在首个 70 秒窗口达到 32.05 FPS，超过 50 ms 的间隔为 3.96%。随后发现合成服务的描述符数从 4,442 增至 6,018，约 26 秒内增长 1,576。上限为 32,768，为避免耗尽描述符，提前停止。只列出该次前 70 秒作为诊断，未将其当作完整长测。这个问题在 P27 被观察到，未确认最早引入的版本。
- P28 对照 [Android 内核的 binder_transaction_buffer_release](https://android.googlesource.com/kernel/common/+/refs/heads/android-mainline/drivers/android/binder.c#2316)。[binderd](../third_party/wayondroid/tawcroot/binderd/binderd.c)标识 BINDER_TYPE_FDA 归属的缓冲区。[接收端](../third_party/wayondroid/tawcroot/src/binder_fda.h)记录实际接收的文件编号，只在已消费的 BC_FREE_BUFFER 命令和连接清理时释放。用发送前的交付序号限制回收范围，防止旧命令关闭同一地址上较晚交付的文件。独立的 BINDER_TYPE_FD 仍由接收方管理，显式复制的描述符仍由复制者管理。

### P29 修正 Android 16 游戏进程的临时栅栏

P28 在 Android 13 跑满 600 秒，游戏进程的同步文件维持在 30～32 个，合成服务的文件描述符为 121～122 个。在 Android 16，合成服务维持在 101～102 个，游戏进程的同步文件却从 772 个变成 1,402 个，约 22 秒增加 630 个。约 80 秒时已达到 2,629 个。停止比赛后只保留前 70 秒作为诊断。

在临时客体单独启用 [Android fdtrack](https://android.googlesource.com/platform/bionic/+/refs/heads/android16-s2-release/docs/fdtrack.md)，重新启动测试游戏。抽取的分配栈反复出现 dup 和 QueuePresentKHR。对照实机系统库中调用点的结构类型和 [LineageOS 23.2 的呈现逻辑](https://github.com/LineageOS/android_frameworks_native/blob/lineage-23.2/vulkan/libvulkan/swapchain.cpp#L2339-L2352)，这里把图像就绪信号的副本作为临时负载导入 VkFence。导入成功后 Vulkan 驱动取得文件所有权。诊断后关闭了 fdtrack，数据不计入性能成绩。

在 P28 的独立复现中，普通 VkFence 连续 32 轮，每轮先导入一个实际同步文件，再替换一次并重置。额外导入一次已触发的 -1 并重置。销毁栅栏后进程中的同步文件数从 0 增至 64，33 次重置后查询均没有返回预期的 VK_NOT_READY。Mesa 把清理放在 Goldfish 条件编译内，Kumquat 不会执行。重置逻辑还跳过了创建时未请求外部导出的普通栅栏。

[P29 补丁](../third_party/wayondroid/deps/mesa-patches/mesa/11-temporary-fence-ownership.patch)在成功导入时直接接管文件，替换时释放旧文件，重置成功时清除临时信号，包括 -1。重新导出时交还相应的临时负载。等待多枚导入的同步文件中任意一枚时使用一次联合事件等待，只有被系统信号打断才按剩余预算重入。同步文件仍由内核报告完成。对照 [Khronos 导入语义](https://docs.vulkan.org/refpages/latest/refpages/source/vkImportFenceFdKHR.html)、[重置语义](https://docs.vulkan.org/refpages/latest/refpages/source/vkResetFences.html)和[多栅栏语义](https://docs.vulkan.org/refpages/latest/refpages/source/vkWaitForFences.html)。

每次长测在开场、赛中和末尾通过对应客体进程的 /proc 目录抽样。[描述符计数](game-fds.csv)中的时间是与该组第一次描述符快照相隔的秒数，来自采集机文件写入时间，允许少量偏差。pre13 和 pre16 在中止前的诊断快照比归档的 70 秒帧率窗口稍长。SDLActivity 对应游戏进程，composer@2.1-se 对应客体硬件合成服务。有限次抽样只能排除类似每帧泄漏一个文件的持续增长。

| P29 进程计数 | Android 13 采样范围 | Android 16 采样范围 |
| --- | ---: | ---: |
| 游戏同步文件 | 31～33 | 33～34 |
| 硬件合成服务全部文件 | 119～121 | 106～107 |

### 正确性检查

- 运行 `bash scripts/verify_all.sh`，确认宿主包内两份纯净 VROM、离线资源、GPU 库、桥接库和页面对齐。安装前针对实际文件另执行 `python3 -B scripts/verify_bundled_roms.py "$APK"`，安装后核对手机上 base.apk 的 SHA-256。驱动与带符号构建的去符号副本逐字节比较一致。
- [描述符单元测试](../scripts/native_tests/test_kumquat_sync.cpp)覆盖空队列立即返回、重复查询、复制、无效及已关闭描述符。在手机上用 eventfd 校验原始计数未被消耗。[Binder 描述符测试](../third_party/wayondroid/tawcroot/tests/unit/test_binder_fda.c)验证命令截断、跨线程释放、同地址新旧交付、独立 fd、复制和清理，真机跑完 10 万轮。
- [Vulkan 验证程序](../scripts/native_tests/test_android_sync_fd.cpp)在同一二进制信号量上连续提交并导出 32 次。每轮核对内核 SYNC_IOC_FILE_INFO 和信号状态。P26 两版系统都在第一次查询返回 ENOTTY，说明当时拿到的描述符不是 Linux 同步文件。该程序测的是描述符类型、所有权和复用，空提交不覆盖所有 GPU 负载。对已触发特殊值的处理还需能产生该值的设备验证。

测试使用 NDK 27.3 的 `aarch64-linux-android28-clang++`、`-std=c++17 -static-libstdc++` 和 `-lvulkan`。在测试用客体内运行验证程序时，向独立命令行进程传入与系统图形服务相同的 Kumquat 环境。下例在客体内执行。

```sh
/system/bin/env LD_LIBRARY_PATH=/vendor/lib64/hw:/vendor/lib64:/system/lib64 \
  VIRTGPU_KUMQUAT=1 VIRTGPU_KUMQUAT_GPU_SOCKET=/run/user/1000/kumquat-gpu-0 \
  /data/local/tmp/od_sync_gpu
```

P29 的测试还覆盖普通栅栏和可导出栅栏的临时导入、重复替换、重置、重新导出、两个已导入栅栏的联合等待，以及混合宿主栅栏和已导入栅栏时的零超时查询。重新导出后核对文件类型和状态，最终销毁并清点 /proc/self/fd。P29 的 Android 13 和 16 均通过 32 轮，重置后未发现陈旧的完成状态，文件数从 0 回到 0。两套客体均观察到宿主首个呈现栅栏，Probe 的 12 帧像素读回全部通过。CPU 回归测试另覆盖导入失败保留原文件、宿主重置失败保留原信号，以及未请求导出能力的普通栅栏清理。

## 重启同一实例后的 720p 对照

### 赛车

以下取各自连续 70 秒的宿主物理图层。两列 CPU 同时给出整个 OpenDroid UID 和其中客体 SurfaceFlinger 的用量。长帧比例按实际间隔数统计，最大连串为连续超过 25 ms 的间隔个数。

| 客体和版本 | FPS | >25 ms | >50 ms | P99 ms | 最大连串 | UID CPU | 客体 SF CPU |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Android 13 P23 | 29.89 | 81.56% | 3.54% | 66.04 | 40 | 235.20% | 55.23% |
| Android 13 P26 | 29.79 | 79.86% | 2.83% | 65.99 | 56 | 230.38% | 51.11% |
| Android 16 P23 | 26.10 | 88.83% | 5.86% | 66.06 | 73 | 220.44% | 40.62% |
| Android 16 P26 | 27.06 | 87.70% | 1.58% | 65.97 | 143 | 216.58% | 37.93% |

两版 Android 的客体合成进程 CPU 都出现小幅下降。P26 在 Android 16 的 P95 从 65.87 降到 49.59 ms，但连续长帧的最大串反而变长。在 60 Hz 屏幕上每两次刷新才出现一个新画面，也会形成长串。玩家仍然会感到卡顿。

### Probe

每个场景先热身，再测五轮。FPS 和合成 CPU 取各轮中位数，长帧率取五轮有效间隔合并后的结果。批量场景每帧一次绘制，多次提交场景每帧 96 次绘制。两者几何量相同。[逐轮数据](game-probe-samples.csv)保留绘制和物理呈现时刻，计时相对于每轮开始。

| 客体与场景 | P23 → P26 FPS | P23 → P26 超过 25 ms | P23 → P26 合成 CPU 毫秒 / 108 帧 |
| --- | ---: | ---: | ---: |
| Android 13 批量 | 43.51 → 43.84 | 36.34% → 35.61% | 2130 → 2110 |
| Android 13 多次提交 | 44.50 → 43.38 | 34.27% → 36.03% | 2320 → 2150 |
| Android 16 批量 | 57.47 → 59.99 | 5.52% → 1.28% | 1500 → 1400 |
| Android 16 多次提交 | 57.45 → 60.00 | 5.79% → 0.64% | 1510 → 1410 |

Android 16 的两个轻量场景都有改善。Android 13 在多次提交时的 FPS 和长帧比例略有回退。轻量场景不能替代实际赛车。

## 可复现的对照条件

手机为 OPPO PDHM00，Android 13、4 KB 页、Adreno 650。显示模式为 60 Hz，计时以合成器实际呈现为准。USB 连接期间手机已充满。两个临时实例各配置 2048 MB，不选任何附加服务，分别启动，测试完删除。最终包使用同一份驱动和同一份纯净底包。未对游戏、系统温控、设备频率或画质打补丁。

采用官方 [SuperTuxKart 1.5](https://github.com/supertuxkart/stk-code/releases/tag/1.5) Android 版，包名 `org.supertuxkart.stk`，版本码 328，APK SHA-256 为 `e1f2f49152abfb8f3ed0ced47981e84096758bff9758563aa3b917111a2a3cbd`。游戏的 [ProfileWorld](https://github.com/supertuxkart/stk-code/blob/1.5/src/modes/profile_world.cpp) 自动驾驶，使用真实赛道、车辆、物理、计时与特效。这个结果只覆盖一款游戏的一条赛道，未测触控到光子延迟。

- 三组共用同一份配置，关闭音乐和音效，禁止联网，保留默认 OpenGL 路径、动态光照和 4 倍各向异性过滤。宿主直接用 Adreno，两个客体的游戏日志均报告 ANGLE、Vulkan 1.1.128、Virtio-GPU GFXStream 和 Adreno 650。默认配置的 SHA-256 为 `a07af4387da8230d84259017dd287f7a13ab2cead56788bfbad319296e1ac117`。
- 在专用测试账号首次运行后退出，保留自己的原配置。用游戏配置中的 `commandline` 传入下列[启动参数](https://github.com/supertuxkart/stk-code/blob/1.5/src/utils/command_line.cpp)。日志须确认 lighthouse、六车及 850 秒自动驾驶。每次独立启动。验证比赛画面、实际缓冲尺寸和前台焦点后采样。样本无固定随机种子，各轮车距和特效时点会有差异。
- 720p 表中的物理显示仍为 1080×2400，客体为 720×1600，横屏应用为 1600×720。长测中临时实例的显示配置固定为 1080×2400、420 dpi，游戏横屏为 2400×1080。测试通过专用实例元数据设置分辨率，未改个人实例。SurfaceFlinger 可能记录经预旋转的 1080×2400 缓冲。按应用和合成图层核验，配置文件内通用桌面默认宽高不能证明手机实际显示尺寸。

```xml
<commandline value="--profile-time=850 --track=lighthouse --aiNP=tux,gnu,kiki,puffy,hexley,konqi --difficulty=2" />
```

在测试机开始比赛后，分别运行以下[采集脚本](../scripts/bench/benchmark_game.py)。已有的输出文件不会被覆盖。宿主使用游戏的 BLAST 图层，客体使用 `wayondroid-gpu`。脚本只适配能返回对应图层和传感器格式的设备。

```sh
python3 -B scripts/bench/benchmark_game.py --serial "$SERIAL" --seconds 600 --output host.jsonl
python3 -B scripts/bench/benchmark_game.py --serial "$SERIAL" --guest --seconds 600 --output game13.jsonl
python3 -B scripts/bench/benchmark_game.py --serial "$SERIAL" --guest --seconds 600 --output game16.jsonl
python3 -B scripts/bench/summarize_game.py host.jsonl game13.jsonl game16.jsonl
python3 -B scripts/bench/summarize_game.py --samples host.jsonl game13.jsonl game16.jsonl > samples.csv
```

### 读数口径

- 每秒从电脑侧获取一次 `dumpsys SurfaceFlinger --latency` 的重叠窗口。只用第二列，丢弃无效、重复和未完成时间戳。相邻窗口不相接就判为无效。每个样本从首尾实际呈现时间和期间的间隔数计算 FPS。合并间隔后按最近秩取 P95、P99。长帧严格按大于 25 毫秒计数。连续长帧描述连续错过 60 Hz 刷新机会，期间仍可能有新画面。
- 每 10 秒由 `ps -A -o USER,PID,TIME+,RSS,NAME` 取同一 UID 各进程累计 CPU 时间差。只对两端 PID 和进程名相符、计数未回退的进程求和。100% 代表一个逻辑核心，短命进程可能漏计。宿主统计游戏 UID，客体统计 OpenDroid UID，包括整个客体、硬件桥和图形服务。两者均不含宿主系统合成器。数值不能直接换算为能耗。
- GPU 为手机 `kgsl-3d0/gpubusy` 返回的忙时间总和除以同批总时间，只代表采样窗口内整机的 GPU 忙碌率。每 10 秒一次，无法按应用分账。内存用 `dumpsys meminfo -c` 的 PSS 组按同 UID 的 PID 汇总，在单独的比赛快照取值。它随缓存和进程数量变化，不能与实例的配置内存直接比较。
- 温度来自 `dumpsys thermalservice` 的 HAL 当前值。记录机身、电池及 CPU 和 GPU 各自最热测点，系统热状态达到 3 会中止采样。温度受起始温度、环境和测试先后影响。热状态为 0 也无法排除厂商时钟策略。未测瓦数。

### 调度与调用栈的复测方式

使用 [Perfetto](https://perfetto.dev/docs/analysis/trace-processor-python) 的调度记录与驱动标记。每次单独取约 11 秒。查任务列表和 /proc 的 schedstat 核对最活跃的 SDLThread、客体 RenderEngine 及同 UID 的 Kumquat 工作线程。部分设备的 trace 无进程名，查询保留 TID 以便现场核验。以下命令以独立的诊断窗口为例。

```sh
adb -s "$SERIAL" shell -T perfetto --txt -c - -o - < scripts/bench/game_profile.pbtxt > game.pftrace
trace_processor query --format csv -f scripts/bench/game_waits.sql game.pftrace
adb -s "$SERIAL" shell simpleperf record --app io.opendroid.app -e cpu-clock:u \
  --call-graph fp --trace-offcpu -f 200 -t "$SDL_TID,$RE_TID" --duration 8 \
  --no-inherit -o /data/local/tmp/odgame.perf
adb -s "$SERIAL" shell simpleperf report -i /data/local/tmp/odgame.perf \
  --children --sort tid,symbol --percent-limit 0.25
adb -s "$SERIAL" shell rm /data/local/tmp/odgame.perf
```

[查询](../scripts/bench/game_waits.sql)选取游戏主线程或合成线程从可中断休眠 S 进入可运行 R 的完整相邻切片，按唤醒者归类。只保留记录到 QueueSubmit 的工作线程。blocked_ms 是唤醒前的挂起时间，runnable_ms 是唤醒后进入 CPU 之前的排队时间。若挂起期间包含来自同一唤醒者的完整 QueueSubmit，则另外统计最后一次提交结束到唤醒的时间。5 ms 仅用于划分样本，未作为运行时参数。睡眠可能有其他依赖，不能从相邻事件推断每次都由特定 Vulkan 接口引起。

### 对结果的限制

1. 同一部手机顺序测量，每种游戏长测各一次。没有固定帧序列、环境温度和 CPU 时钟。结果适合判断几十毫秒的差距，不能用来证明小幅改动的统计显著性。GPU 忙碌率低也可能包含等待 CPU 提交、驱动排队和同步依赖。
2. 首次导入后的 P23 记录为 43.03 和 40.64 FPS。当时宿主应用主进程本身接近占满一核，机身升至约 42～43 °C。重建相同提交并重启实例后降到 29.89 和 26.10 FPS。额外工作可能改变调频，未确认原因为何。前一组只存档，不用作改造前基准。
3. 中间版 P25 验证过固定 CPU 集合。Android 13 把 RenderEngine 放到小核，多次提交的 Probe 能到 48.72 FPS，比赛只有 30.00 FPS。Android 16 把游戏线程放到大核的短测只有 25.94 FPS。没有把绑核策略带入产品。
4. 单独在 Android 16 的 P25 和 P29 上试过游戏的原生 Vulkan 渲染器。P29 的日志确认游戏直接选择 Virtio-GPU GFXStream 和 Adreno 650。能看到界面，赛道黑屏，排除出对照。主测成绩只代表游戏默认图形路径，不能证明所有 Vulkan 游戏兼容。Probe 的像素检查不能替代复杂场景验证。
5. Android 13 临时实例开机时仍出现过[设备内部问题提示](FRAME-PACING.md)。没有屏蔽系统提示，进入正常比赛后才开始采样。
6. 多枚导入的同步文件可以联合等待。普通宿主栅栏与导入栅栏混用，且要求任意一个在非零超时内完成时，客体仍串行处理两组依赖，可能错过先就绪的宿主栅栏。本轮测试只覆盖混用时的零超时查询。该场景未在比赛调用栈里确认为热点。

## 复核数据

- [逐组统计](game-pacing.csv)和[每十秒计数与逐帧间隔](game-pacing-samples.csv)中的 host 是宿主，game13 和 game16 是 P26，final13 和 final16 是 P29。p28game13 是 P28 跑满 600 秒的成绩。pre13 和 pre16 是 P27 的 Android 13 与 P28 的 Android 16 诊断，各保留前 70 秒。其余跑分为 720p，p23game 是初测，ctrlgame 是重建对照，p25game 和 p26game 对应中间版本，little13 和 aff16 是绑核诊断。后缀 13 和 16 对应两版 Android。
- samples 表的 intervals_ns 是以空格分隔的实际帧间隔。每个区间含本次取样时新出现的间隔。第零秒的一行给出传感器和计时起点。CPU 列是前后两次读取之间的增量。GPU 忙时间和分母来自设备同一次读取。归档省略设备 ID、进程编号和绝对时间戳。
- [调度窗口](game-wakeups.csv)只包含相邻且可核对来源的唤醒。[Probe 记录](game-probe-samples.csv)中 ctrl 是重建对照，p25short 和 p26short 是相应版本，render13 和 auto13 属于调度诊断。Probe 表和游戏表使用不同的渲染场景。
