# R14 Vulkan 1.1–1.4 函数对照

所有内置和导入的 VROM 共用 Vulkan GPU 渲染路径。每次启动都要求宿主提供 Vulkan 1.1 以上（含 1.1）的 GPU 和图形队列。引擎在报告启动完成前读取 Guest 的 SurfaceFlinger，确认使用 Gfxstream。无法确认时会重查一次，仍无法确认或检测到软件渲染时中止启动。宿主不支持直接共享 GPU 缓冲区的设备可使用暂存传输，绘制仍由 GPU 执行。

验证时同时查看 Guest 的 SurfaceFlinger、应用实际使用的 GL 渲染器和输出像素。界面仍可能受到合成、同步、分辨率、CPU 和内存带宽的限制。

## 审查范围

按 [Khronos 版本说明](https://docs.vulkan.org/guide/latest/versions.html) 和 [Vulkan 规范](https://docs.vulkan.org/spec/latest/) 核对 1.1、1.2、1.3、1.4。使用 [Khronos 注册表 1.4.372](https://github.com/KhronosGroup/Vulkan-Headers/blob/v1.4.372/registry/vk.xml) 和引擎自带的 1.4.313 各扫描一次。两份结果中，各版本的命令数量一致。1.0 定义的基础函数计入 1.1。

扫描补丁后的 Gfxstream `host/vulkan` 实现和命令解码器的 C++ 成员调用，排除快照、序列化和测试代码。共 938 个调用位置，覆盖 363 个不同的入口名。统计包含按平台和客体命令选择的代码。函数指针间接调用、宏、Rust 桥接库及 ROM 内部调用不在此清单内。

| 核心版本 | 此版本纳入的入口数 | OPPO 可找到核心或别名候选 | 未找到候选 | 验证 |
| --- | ---: | ---: | ---: | --- |
| [1.1](https://docs.vulkan.org/refpages/latest/refpages/source/VK_VERSION_1_1.html) 含基础函数 | 163 | 163 | 0 | OPPO PDHM00，Android 13，4 KB，Vulkan 1.1.128 |
| [1.2](https://docs.vulkan.org/refpages/latest/refpages/source/VK_VERSION_1_2.html) | 13 | 10 | 3 | 离线分派测试 |
| [1.3](https://docs.vulkan.org/refpages/latest/refpages/source/VK_VERSION_1_3.html) | 37 | 0 | 37 | 两台 Android 16 AVD，4 KB 和 16 KB |
| [1.4](https://docs.vulkan.org/refpages/latest/refpages/source/VK_VERSION_1_4.html) | 19 | 3 | 16 | 离线分派测试 |
| 扩展入口名 | 131 | 53 | 78 | 按设备枚举，含核心别名和其他平台扩展 |

“候选”仅表示真机报告的物理设备版本或扩展列表中存在可能的入口。实际使用还取决于实例版本、启用的设备扩展、功能位、队列能力和函数指针。部分命令对这一设备不适用。此表不能作为功能通过率。[Android 扩展枚举](https://developer.android.com/ndk/guides/graphics/extensions) [Khronos 入口查询规则](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetDeviceProcAddr.html)

## 调用条件与处理

| 调用 | 当前处理与限制 |
| --- | --- |
| 全局命令 | 对 `vkCreateInstance` 和三个枚举命令用空实例查询，避免将全局命令误判为缺失。[vkGetInstanceProcAddr](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetInstanceProcAddr.html) |
| `vkCreateRenderPass2`、开始、子通道切换和结束 | 取宿主实例与物理设备共同支持的版本。达到 1.2 才选择核心入口，否则要求已启用 KHR 扩展并检查入口。创建入口缺失时返回扩展不可用。OPPO 命中 KHR。[VK_KHR_create_renderpass2](https://docs.vulkan.org/refpages/latest/refpages/source/VK_KHR_create_renderpass2.html) |
| `vkQueueSubmit2`、屏障、事件与时间戳 | 要求已开启 `synchronization2`。1.3 起优先核心入口，其余按已启用的 KHR 扩展选择。仅队列提交实现了旧接口转换。未在旧驱动上模拟完整的同步扩展。[vkQueueSubmit2](https://docs.vulkan.org/refpages/latest/refpages/source/vkQueueSubmit2.html) |
| 二进制信号量提交 | 在跟踪栅栏前把批次转为 `VkSubmitInfo`，保留命令、等待和栅栏。旧接口在批次末尾发信号，可能增加等待。不能直接表示的等待阶段扩大到全部命令。拒绝时间线、受保护提交、额外结构链和多设备选择。[Khronos 同步迁移指南](https://docs.vulkan.org/guide/latest/extensions/VK_KHR_synchronization2.html) |
| Android 缓冲区 | 对可导出的图像采用专用分配。按页大小探测可映射的 GPU BLOB，失败时使用共享内存并在提交和栅栏完成时同步。该方式增加拷贝开销，未保证多队列并发写入一致性。CPU 视频平面使用线性缓冲区，暂不支持 GPU 直接访问这些 YUV 平面。[Android 硬件缓冲区](https://docs.vulkan.org/spec/latest/chapters/memory.html) |

尚未覆盖的路径包括 1.2 时间线信号量、1.3 动态渲染和部分复制命令、1.4 的映射与主机图像复制。当前 OPPO 的 65 项设备扩展中有 `VK_KHR_create_renderpass2`，没有 `VK_KHR_synchronization2`。上表 56 个高版本核心入口缺少候选，不能对客体承诺这些能力。宿主和 Guest 各有自己的版本上限。Gfxstream 本次启动日志给出的 Guest Vulkan 上限是 1.3。

## Android 外部内存与同步

* Android 合成图像先由 gralloc 分配，检查实际格式、分配大小和可用内存类型。大小非零时按原大小专用导入，大小为零时显式请求专用 AHB 导出。两条路径均在绑定后查询图像内存需求。无法匹配的格式向调用方返回错误，保留后续图像请求的处理能力。参见 [Khronos 图像内存需求](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetImageMemoryRequirements.html) 和 [分配参数](https://docs.vulkan.org/refpages/latest/refpages/source/VkMemoryAllocateInfo.html)。
* 在 Android AHB 与 ExternalBlob 模式下，排除 SystemBlob 和 udmabuf 后，先探测 BLOB 映射能力，导出时再逐个验证。多描述符缓冲区要求恰好一个大小符合宿主页对齐、可读写、可共享映射且通过 DMA-BUF 同步检查的候选。探测失败时使用共享暂存。单次导出无法唯一确定数据文件时，仅该分配使用暂存。提交和完成时分别同步，回收映射前等待当前拷贝完成。两条路径均使用 Vulkan GPU 渲染。
* 导出对象持有一个 AHB 引用或一个文件描述符。取出后所有权转给接收方，重复 ID、丢弃的导出和上下文销毁会清理仍持有的资源。跨进程传递时检查消息和描述符数量，失败时关闭已收到的句柄。
* 驱动可能复用已释放的句柄值。删除或更新旧对象时，只有反向映射仍指向该对象才移除它。跨线程指令先检查序列号，缺少前序指令时在条件变量上等待。前序完成或上下文销毁时唤醒等待者。仅在等待期间以 100 毫秒为上限复查独立的渲染线程退出标志，超过 500 毫秒按指令记录一次 `Vulkan sequence stalled`。销毁上下文时先通知阻塞的解码器退出，再等待渲染线程结束。存活上下文始终按序执行，不会因超时跳过缺失的指令。
* 自 P27 起，客体通过 Kumquat 传递二进制信号量导出的原生 `SYNC_FD`。创建时核对当前 Vulkan 设备、上下文、传递能力和信号量导出类型。支持时将信号量留在 GPU 提交里，宿主只导出一次，已完成的特殊值单独编码。设备不支持时沿用 virtio 时间线。导出错误直接返回，不能用成功替代。P28 在归还硬件 Binder 缓冲区时释放借用的描述符。P29 修复游戏提交时导入临时呈现栅栏的生命周期，重置成功或重新导入后释放旧的描述符。[Khronos 外部信号量](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetSemaphoreFdKHR.html)和[真机验证](GAME-PACING.md)。
* 异步工作项提交时捕获对应的栅栏周期，重置、回收或销毁时唤醒旧等待者。等待提交和驱动完成共享一个超时预算。普通 Vulkan 多栅栏等待保留驱动的 waitAll 语义。二进制信号量只等待已经提交的操作。[Khronos 栅栏等待](https://docs.vulkan.org/refpages/latest/refpages/source/vkWaitForFences.html)

出现输入超时时，需同时查看主线程、RenderThread、容器图形服务和宿主驱动。两种页大小的模拟器都曾在嵌套驱动等待回包时卡住。真机启动向导也曾在 `QueuePresentKHR` 等待时出现 ANR。仅凭该堆栈无法把卡顿归因于页大小。

## SystemUI 线程与 Vulkan 指令等待

在同一份 LineageOS 23 上，旧版 4 KB 和 16 KB 都复现了 `opcode=292092830 done=300 waiting=302`。按 Gfxstream 协议，第 302 条是 `vkQueueSubmitAsync2GOOGLE`。宿主在等第 301 条，随后依赖该队列的同步调用也无法返回。两台 AVD 均能报告启动完成，验收还要检查 SystemUI 是否能响应。

两份 ANR 栈和旧版 HAL 的指令位置一致。以下偏移仅适用于 SHA-256 为 `d2076f2d1d2e799ba1129d8e9e8c7d7a757e15023679a4ae43010f67fd56e59c` 的旧客体驱动。

| 执行位置 | 观察结果 |
| --- | --- |
| SystemUI 主线程 | 在 `HardwareRenderer.overrideProperty` 同步等待 RenderThread |
| RenderThread | 呈现时提交队列。重新获得资源锁后，调用 `vkQueueWaitIdle` 读取宿主回复，操作码 20019，栈内偏移 `0x11bb74` |
| ANGLE-GC | 在 `BufferBlock::destroy` 中执行 `vkDestroyBuffer`，操作码 20051。取序号并写完包后在 `0x11f80c` 注销句柄时等锁，原本要在 `0x11f814` 调用的 `flush` 尚未执行 |
| 宿主解码器 | `vk_decoder.cpp` 等待前序指令完成 |

结合 [Mesa 的编码顺序](https://gitlab.freedesktop.org/mesa/mesa/-/blob/mesa-25.3.6/src/gfxstream/codegen/scripts/cereal/encoder.py#L363-425) 和 [队列提交时的锁范围](https://gitlab.freedesktop.org/mesa/mesa/-/blob/mesa-25.3.6/src/gfxstream/guest/vulkan_enc/ResourceTracker.cpp#L6458-6479)，可以解释这个循环等待。清理线程尚未发包就等待资源锁，渲染线程持锁等待宿主完成后续指令。现有日志没有直接记录第 301 条的操作码，无法单凭序号断定具体对象。

Fork 的 [Mesa 补丁 06](../third_party/wayondroid/deps/mesa-patches/mesa/06-publish-before-tracker-cleanup.patch) 将已经编码完的单向指令提前到资源回调和注销句柄前发出。同步调用仍通过读回复发送请求，命令缓冲仍按原规则批量提交。宿主继续按序执行。构建时 [检查生成的 C++](../scripts/build_guest_vulkan.py)，覆盖当前 27 个单向释放调用和 2 个读回复的释放调用。见[双页实测](COMPATIBILITY.md#r14-systemui-与后台长测)。

## 短生命周期绘制线程

Probe 每次绘制都创建新的工作线程并释放 EGL 对象。第一轮长测仍发现 GPU 服务的线程数随测试次数增长。Mesa 的连接管理器创建 `IOStream` 时持有初始引用，编码器又持有一份引用。线程退出时连接管理器没有释放初始引用。此外，旧代码直接删除连接的编码器，即使队列或命令缓冲区仍在使用它。切换到新编码器后，如果旧编码器恰好销毁，还会清空刚保存的新指针。

[补丁 07](../third_party/wayondroid/deps/mesa-patches/mesa/07-release-thread-streams.patch) 在销毁连接之后归还初始引用，连接只归还自己持有的编码器引用。队列和命令缓冲区切换时始终保留新指针。[离线测试](../scripts/test_guest_vulkan.py) 取打补丁后的析构、计数和切换代码，在无 GPU 的环境下验证重复建连、线程退出、同一编码器重复使用和跨线程移交。真机和 AVD 的线程、描述符及驻留内存趋势分开记录。

## 复测

在仓库根目录执行。完整函数清单包含对应的核心版本、扩展名、别名、设备候选和调用文件行号。离线测试编译补丁中的实际分派函数，组合四个版本、两种扩展状态、功能开关和核心及扩展指针有无共 128 种情况，断言渲染通道创建和队列提交的选择。覆盖范围限于入口选择。

```bash
cache="$HOME/AndroidDev/addons-cache/gpu"
python3 -B scripts/test_vulkan_dispatch.py --cache "$cache"
python3 -B scripts/test_guest_vulkan.py --cache "$cache"
adb -s "$ANDROID_SERIAL" shell cmd gpu vkjson > /tmp/opendroid-vk.json
python3 -B scripts/bench/audit_vulkan.py --cache "$cache" \
    --vkjson /tmp/opendroid-vk.json --out /tmp/opendroid-vulkan.tsv
```

可选参数 `--xml /path/to/vk.xml` 用于对照其他版本的注册表。不提供 `--vkjson` 时仅生成静态清单。此轮外部 XML 的 SHA-256 为 `ec7694a94dfec1d95a09b36b1c8e158d965768b6770b632be89bb3d9b8b7aff3`。本机构建产物和结果在 `images/R14-gpu/`，实际设备记录见[兼容性测试](COMPATIBILITY.md)。

## OPPO 宿主与容器的能力边界

从同一次运行的宿主和 Guest 分别执行 `cmd gpu vkjson`。宿主加载器为 1.3.0，Guest 加载器为 1.4.0，物理设备均为 1.1.128。两份设备报告的基础 `features` 和 124 个格式的特性位一致。格式表不含每种 AndroidHardwareBuffer 用途、内存类型、同步对象和跨进程导入组合的实际结果。

宿主列出 65 项设备扩展，Guest 列出 54 项，其中 51 项相同。Guest 没有报告 `VK_KHR_synchronization2`。旧的桥接代码收到 `VkSubmitInfo2` 消息，就调用了宿主的同名核心命令。这个消息结构本身无法证明宿主启用了相关功能。

Guest 独有以下 3 项。对照源码可以解释可能的提供层，尚未逐项做完整的扩展一致性测试。

- Android 16 加载器按外部栅栏能力决定是否提供 `VK_EXT_swapchain_maintenance1`。[AOSP driver.cpp](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android16-release/vulkan/libvulkan/driver.cpp#1092)
- `VK_EXT_external_memory_dma_buf` 与 `VK_EXT_image_drm_format_modifier` 涉及客体的内存传输和图像布局。Mesa Gfxstream 包含面向 Linux Guest 的扩展声明与布局模拟逻辑。此处的扩展清单采集自旧版预编译 HAL，未确认是否启用上述分支。[Mesa ResourceTracker.cpp](https://gitlab.freedesktop.org/mesa/mesa/-/blob/mesa-25.3.6/src/gfxstream/guest/vulkan_enc/ResourceTracker.cpp)

在审查命令中加 `--guest-vkjson /path/to/guest.json` 可输出扩展差异、基础功能与格式位的差异。对新增项应确认由哪一层实现，再验证对应的具体操作。不要仅按两个名称集合取交集，这会移除由中间层提供的能力。对新增渲染功能，至少要分别核对设备枚举、创建设备时实际启用的功能、可调用的入口，以及特定格式和用途的分配、导入、同步和读回。GPU 绘制和视频解码需要在同一实例中连续验证。

## 两台 AVD 的差异

两台测试 AVD 的物理设备接口都报告 1.3.0。4 KB 上两层均有 85 个设备扩展。16 KB 上宿主有 46 个，容器有 49 个，多出 `VK_KHR_external_memory_fd`、`VK_EXT_external_memory_dma_buf` 和 `VK_EXT_image_drm_format_modifier`。当前共享暂存路径向 Mesa 提供 FD 传输，解决了无法直接共享 GPU BLOB 的场景。该传输只验证了有限的读写和提交，不能由此推断所有 Vulkan 外部内存句柄、布局和栅栏都具备完整语义。上述两次 SystemUI 卡顿均有跨线程指令等待的证据，尚无证据将其归因于扩展数量差异。
