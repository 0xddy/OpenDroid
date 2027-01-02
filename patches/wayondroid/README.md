# Wayondroid Fork 补丁索引

本目录仅记录对 Wayondroid Fork (`https://github.com/0xddy/wayondroid`) 所做的最小引擎补丁索引与上游合入状态。构建流程**不会**重复应用已在 Fork 中提交的补丁。

- **上游基线仓库**: `https://github.com/yoro1836/wayondroid`
- **上游基线提交**: `99f64b19a62500f03ee3b82175fe06ebcf54299c`
- **子模块路径**: `third_party/wayondroid/`
- **当前锁定 Fork 提交**: `5f4880f71778dbde28e9acab9f1ee6c5ce07e917`（`perf/async-engine`）

| 补丁编号 | 涉及文件 | 目的 | Fork 提交号 | 对应上游基线 | 上游 PR | 移除条件 |
| --- | --- | --- | --- | --- | --- | --- |
| P01 | `tawcroot/src/netemu.c` | 当宿主 `rmem_max`/`wmem_max` 小于容器请求（如默认 `256 KiB` 宿主上 `ueventd` 申请 `16 MiB`）且 `SO_RCVBUFFORCE`/`SO_SNDBUFFORCE` 返回 `EPERM` 时，回退为 `SO_RCVBUF`/`SO_SNDBUF`，避免 `ueventd` 连续退出触发 `init` 致命重启 | `10fd8b4` | `99f64b1` | 待提 | 上游合入同等功能后移除 |
| P02 | `tawcroot/src/syscalls_fs.c` | 在 `--init` 会话中拒绝打开宿主 `/sys/kernel/tracing/trace_marker` 与 `/sys/kernel/debug/tracing/trace_marker`，避免 Android 16 SELinux 允许 `open` 却拒绝 `getattr`（`fstat` 返回 `EACCES`）导致 `zygote64` 在 `FileDescriptorInfo::CreateFromFd` 中止 | `10fd8b4` | `99f64b1` | 待提 | 上游合入同等功能后移除 |
| P03 | `rootless/rootless_apex*.cpp`、`rootless/rootless_prep.cpp`、`rootless/apexd_shim.c`、`rootless/ext4_extract.c`、CMake 与原生测试 | 解包预装 APEX / CAPEX，按清单生成版本目录和模块链接，支持缓存复用、失败重试及分阶段通知 Guest init | `858d37c` | `99f64b1` | 待提 | 上游合入等效功能并通过双页 AVD 和旧 ROM 回归后移除 |
| P04 | `tawcroot/src/bpf.c`、网络与命名空间处理、`rootless_prep.cpp`、`rootless_instance.cpp` | 在每次启动的实例私有目录中建立 Hash / Array 表及固定路径，供 Android 13 网络统计服务跨进程读写 | `0e14abd` | `99f64b1` | 待提 | 上游提供等效表操作并通过 Android 13 网络服务回归后移除 |
| P05 | `tawcroot/src/mounts.c`、`proc_shadow.c`、`syscalls_control.c`、`syscalls_fs.c` | 通过描述符切换 bootstrap 和 default 虚拟挂载表，支持移动子树和递归只读属性，覆盖 fork / exec 与同名挂载隔离 | `54d1323` | `99f64b1` | 待提 | 上游实现等效接口并通过双页 AVD 回归后移除 |
| P06 | `tawcroot/src/bpf.c`、`rootless_prep.cpp`、`tawcroot/tests/android/` | 按 Android 13 的 `clatd.o` 布局在实例内预建 CLAT 的两张表，验证键值长度和增删查 | `d21a85e` | `99f64b1` | 待提 | 上游提供等效 CLAT 表并通过双页 AVD 回归后移除 |
| P07 | `tawcroot/src`、`tawcroot/include`、Android 构建与测试脚本、`vinefb`、`vine_lmkd.c` | 统一 ELF 解析和映射页大小，按 AT_PAGESZ 处理跨页读取、缓存和内存保护，验证帧缓冲偏移并防止内存换算溢出 | `1b9e56b` | `99f64b1` | 待提 | 上游合入等效处理并通过 4 KB 和 16 KB 设备端回归后移除 |
| P08 | `rootless`、`tawcroot`、原生测试 | Android 16 打包 APEX 激活和只读清单服务、HWC 线程池、用户目录、安装目录写保护、私有网络表及 netlink 请求 | `14740cd` | `99f64b1` | 待提 | 上游支持等价的 Android 16 首启、重启与应用安装并完成双页回归后移除 |
| P09 | `rootless`、`tawcroot`、原生测试 | APEX 完成通知、内核元数据只读映射、模拟蓝牙能力、软件着色器按需编译、16 KB ASan 地址与 netlink 描述符 | `9e45632` | `99f64b1` | 待提 | 上游支持相同的内核检查和服务启动，双页 AVD 无反复重启后按项移除 |
| P10 | Guest 启动与媒体 | 内核信息、系统堆及 Codec2 配置 | `8dbc6dc`、`59300ab` | `99f64b1` | 待提 | 上游通过内核检查与双页媒体回归后移除 |
| P11 | Guest 启动 | 旧内核上的用户态 BPF 映射、APEX 库路径、init 重复启动保护和 Vulkan 选择 | `7dd620f` | `99f64b1` | 待提 | 上游在旧内核真机通过启动回归后移除 |
| P12 | Gfxstream 和 gralloc | 按功能启用 Vulkan 入口，区分 GPU 图像、共享暂存区和 CPU 视频平面 | `f4ffea8`、`5838a32`、`1bb4b67` | `99f64b1` | 待提 | 上游支持同等分派和缓冲区语义并通过双页回归后移除 |
| P13 | Mesa 25.3.6 Vulkan 编码器、客体驱动构建脚本 | 在资源回调与注销句柄前发送有序包，避免与持锁等待回复的队列形成循环等待 | `e7aa967` | `99f64b1` | 待提 | 上游保证同等发送顺序、生成代码校验和双页长测通过后移除 |
| P14 | rootless 执行协议与原生测试 | 明确区分客体命令超时、非零退出和实例状态错误，供健康检查判断 | `80dcb50`、`994cf52` | `99f64b1` | 待提 | 上游协议可独立报告执行超时，宿主完成协议兼容回归后移除 |
| P15 | Mesa 的连接管理器、Vulkan 编码器与资源跟踪 | 线程退出时释放传输流的初始引用，保留队列及命令缓冲区仍在使用的编码器 | `9810b95` | `99f64b1` | 待提 | 上游在多线程切换与短线程连续绘制时正确回收资源，经双页回归后移除 |
| P16 | rootless、Wayland、JNI、Gfxstream、Kumquat、binderd 和音频 | 按请求完成、帧通知和释放确认唤醒，分离 GPU 句柄接收与渲染控制，批量处理就绪事件 | `9e92ff6` | `99f64b1` | 待提 | 上游具备同等取消和完成语义并通过[并发与渲染回归](../../docs/ASYNC-ENGINE.md)后移除 |
| P17 | 原生完成队列、实例代次、文件删除、Surface、音频与 Kumquat AHB | 依就绪令牌和截止时间分发任务，关联管道与子进程结果，按连接唤醒并隔离过期回调 | `ee86ec4` | `99f64b1` | 待提 | 上游支持相同的取消、双完成条件和显示生命周期并通过[分层回归](../../docs/COMPLETION-RUNTIME.md)后移除 |
| P18 | tawcroot 路径映射 | 使用虚拟 binderfs 时不向客体提供手机 USB gadget 控制目录，保留显式设备映射 | `340fa5a` | `99f64b1` | 待提 | 上游隔离宿主 USB 控制器且 Android 13 多次启动正常时移除 |
| P19 | Mesa 与 Gfxstream 的 ASG 传输 | 共用环进度通知，消费者睡眠前复查游标，直接唤醒渲染线程并合并请求和回复等待 | `e59ce71`、`24d751c`、`40be2a8` | `99f64b1` | 待提 | 上游两端支持同等的拥塞等待、退出与通知语义后移除 |
| P20 | ASG 共享进度等待（已由 P21 替代） | 按线程和等待点区分短暂休眠和连续长等待，调整自旋时长 | `5ab05c7`、`0ba9e93` | `99f64b1` | 待提 | 上游具备相同自适应策略且通过[真机分段对照](../../docs/ADAPTIVE-ASG.md)后移除 |
| P21 | ASG、VkEncoder、Vulkan 栅栏和命令排序、渲染线程回收、帧读取 | 去掉自旋与固定时长重试，按提交代次共享完成结果，错误时唤醒各环 | `60532a5`、`9eb9c49` | `99f64b1` | 待提 | 上游提供同等的事件通知、取消和资源生命周期保证并通过[对照测试](../../docs/ADAPTIVE-ASG.md)后移除 |
| P22 | 合成服务、显示重连、帧确认 | 按 GPU 分配器传递句柄，监听输入套接字发布并通过共享映射确认呈现 | `7a97f5f` | `99f64b1` | 待提 | 上游提供等效的句柄传递和事件驱动重连并通过[两套客体呈现验证](../../docs/FRAME-PACING.md)后移除 |
| P24 | 宿主 SurfaceControl、显示桥、Wayland | 同时接收呈现和释放栅栏，按提交顺序更新已显示帧号，经 wp_presentation 回送宿主时间戳 | `6b27b41` | `99f64b1` | 待提 | 上游有等效的呈现回执和缓冲区生命周期管理后移除 |
| P25 | Binder、Waydroid 显示默认值 | 竞争时挂起线程，缓存信号掩码，合并对齐 Parcel 的读取，允许游戏请求横屏 | `a71d0b1` | `99f64b1` | 待提 | 上游支持等效 Binder 路径和全屏旋转后移除 |
| P26 | GPU 栅栏和 Android 13 横屏 | 一次处理多帧栅栏，覆盖扁平化 APEX 的系统 | `5708d3a` | `99f64b1` | 待提 | 上游通过乱序栅栏和[真实游戏验证](../../docs/GAME-PACING.md)后移除 |
| P27 | Mesa、宿主 Gfxstream 和 Kumquat 描述符 | 创建时协商 SYNC_FD，移交实际完成信号，按调用者的超时观察就绪状态 | `7cbdd81`、`b1142f9` | `99f64b1` | 待提 | 上游支持 Android 原生同步文件和已触发信号的传输后移除 |
| P28 | binderd 和接收端 Binder 适配 | 用事务缓冲区地址和交付序号跟踪借用的 FDA 描述符，归还缓冲区时释放 | `8b281b2` | `99f64b1` | 待提 | 上游实现同等的 FD 数组生命周期并通过地址复用测试后移除 |
| P29 | 客体 Mesa 临时栅栏 | 导入成功后接管同步文件，在重置和替换时释放，修正重置完成状态及多枚导入栅栏的联合等待 | `73940e0` | `99f64b1` | 待提 | 上游具备等效临时栅栏生命周期并通过 Android 16 长测后移除 |
| P30 | 共享内存 GPU 栅栏状态表、Gfxstream 热路径、tawcroot ioctl BPF 放行、ADPF 与全量 `-O2` | 宿主经 SYNC_FD 与单设备 epoll 零自旋推送栅栏完成状态，客体零 IPC 查态；`submitLegacy` 零堆分配、`DeviceOpTracker` 内部栅栏池化、`COMPOSER_OVERLAY` 优先分配、`tawcroot` 非模拟 `ioctl` cBPF 直接放行、Binder O(1) 线程探测及全量原生 `-O2` 构建 | `3cc8f3f` | `99f64b1` | 待提 | 上游合入等效渲染链路优化并通过真机同步与游戏回归后移除 |
| P31 | 客体 HWC 单层全屏 `DEVICE` 直通、Wayland/vinefb 旋转与释放栅栏、异步 `vkResetFences`/`vkCreateBuffer` | 单层全屏 GPU 画面在客体 HWC 提升为 `HWC_OVERLAY`（`DEVICE`）跳过 SurfaceFlinger RenderEngine GPU 合成，附带 `poll()` 获取栅栏等待、关闭 `HWC2On1Adapter` 残留 target 获取栅栏、按 Kumquat 单调 `host_handle` 分配不复用 `native_handle_t*` 键槽（杜绝 `hwcomposer.waydroid.so` 单窗口 `buffer_map` 因堆地址复用命中已结束游戏的旧 `wl_buffer`）并由 `vine_wl` 回收超出上限的空闲 GPU 缓冲重复 fd、经 `wayland-0.sync`（`SCM_RIGHTS`）注册并由 `vine_wl` 在宿主退休后发信的真实 `eventfd` 释放栅栏（`releaseFenceFd`，零阻塞且杜绝连续渲染游戏覆盖在屏缓冲闪屏）与 `ASurfaceTransaction_setGeometry` 旋转支持（覆盖 Android 13/16）；配对 Gfxstream/Mesa 增加受追踪栅栏异步重置与基于每设备前缀和已验证内存需求缓存的异步 `vkCreateBuffer` | `0370b1a`、`eed8425`、`827f61f`、`157b051` | `99f64b1` | 待提 | 上游具备同等 HWC 直通与零往返 Vulkan 路径并通过真机验证后移除 |
| P32 | 端到端 Acquire Fence 透传、异步 `vkBindBufferMemory`、Stage2 精确映射、`dup`/`dup3` cBPF、精确 `poll_drain` 与多 TID ADPF | 客体 HWC 在 `DEVICE`/`CLIENT` 双路径均改为经 `wayland-0.sync` → `vine_wl`（`watch_fence`）→ `DisplayBridge` 将真实 GPU `acquireFenceFd` 透传给宿主 `ASurfaceTransaction_setBuffer`，移除 `hwc_pool.c` 同步 `poll()` 与 `hwcomposer.waydroid.so` `sync_wait()` 串行阻塞；Mesa/Gfxstream 增加经客体本地校验的异步 `vkBindBufferMemory`/`vkBindBufferMemory2`（`kOpBindBufferMemoryAsync`）并把 `submitLegacy` 的 Vulkan 1.3 Copy/Blit/Resolve/Clear/VertexInput/PreRasterization Stage2 位精确映射到 1.1 阶段位；`tawcroot` 对低 fd `dup`/`dup3`/`fchdir` 直接 cBPF 放行，`binderd`/`binder` 以 `poll_drain` 计数替代每笔 IPC 无条件 `drain_poll` 额外 `recvmsg`；宿主 `DisplayHintSession` 升级为多 TID（涵盖 `vine_kumquat` 与渲染线程）并上报真实帧间隔 | `eae1de3` | `99f64b1` | 待提 | 上游具备同等端到端显式同步、异步绑定与调度优化并通过真机验证后移除 |
| P33 | Gfxstream `VkDecoderGlobalState` 读写锁/免锁热路径与 `HybridEntityManager` 16 分片锁优化 | 将 `VkDecoderGlobalState::mMutex` 替换为基于 Bionic `pthread_rwlock_t`（Win32 `SRWLOCK`）的 `DecoderRwMutex`，38 处只读查询改为共享读锁；通过原子活跃设备计数（模拟纹理/DebugUtils）在 `GuestVulkanOnly` 且未启用快照时为命令录制热路径开启免锁快速路径；将宿主 Vulkan 对象创建/销毁及 `vkDeviceWaitIdle` 移出全局锁外并消除无外部栅栏时 `on_vkResetFences` 的二次加锁；将 `BoxedHandleManager` 免锁 SeqLock 快速槽扩容至 `32768`，并将 `HybridEntityManager` 高位句柄映射由全局互斥锁改为 16 分片读写锁与原子索引递增 | `efcd875` | `99f64b1` | 待提 | 上游具备同等解码器与句柄表并发优化并通过真机多线程游戏回归后移除 |
| P34 | Gfxstream GLES 宿主直通（`libEGL.so`/`libGLESv2.so`）、AHB 零拷贝共享、异步 `glFenceSync` 与客体编码流水线优化 | 在 Kumquat 与宿主后端启用 `gfxstream-gles`（`EglOnEgl` + `AsyncComposeSupport`），让客体 GLES 经 ASG 直通宿主物理机 `/system/lib64/libEGL.so` + `libGLESv2.so`（绕过客体 ANGLE 双重翻译）同时保留 P33 Vulkan 免锁热路径；惰性创建 `ColorBufferGl` 零拷贝导入 `ColorBufferVk` 的 `AHardwareBuffer` 并通过 `EGL_ANDROID_native_fence_sync` 导出原生 `sync_file` 栅栏；新增单遍硬件 `glBlitFramebuffer` Y 轴翻转、宿主 `GfxRender` 渲染线程 `nice=-8` / Kumquat 主线程 `nice=-4` 调度提升以及异步客户端分配 `OP_glFenceSyncAsyncAEMU`；新增 16 KB 对齐客体 `libEGL_emulation.so`/`libGLESv1_CM_emulation.so`/`libGLESv2_emulation.so` 构建与 `rootless_prep` 注入（含 Android 16 `/data/misc/waydroid_settings` 自动迁移），优化 Type-1 ASG 内联缓冲与纹理上传、批量客体 Buffer/VAO ID 池、`m_drawCallFlushInterval=16` 并行解码与延迟 `dequeueBuffer` | `d57163a` | `99f64b1` | 待提 | 上游具备同等 Android 宿主 GLES 直通、AHB 共享与零阻塞编码路径并通过 Android 13/16 真机 GLES/Vulkan 双回归后移除 |
| P35 | 宿主 GLES Translator 热路径、`swapBuffers` 单次 `glFlush`、`tawcroot` cBPF 放行、`binder`/`binderd` 与 HWC 属性去重 | 宿主 GLES 后端独立正交补丁（`21-host-gles-translator-opt.patch`）引入 `NameSpace` 平坦 O(1) 槽位表、单上下文免锁 `ShareGroup`（以 `Lock` 替代自旋）、VAO `bufferBackedDirty` 缓存与直接指针表、高频 `glEnable`/`glDisable` 位图快路径、精简 `glBindTexture`/`glUseProgram`、平坦 Uniform 位置表、Android `EGL_KHR_create_context_no_error`、省略每帧 reset 状态查询与经 `eglSetImageFenceNoFlushANDROID` 合并 blit+sync_fd 为单次 `glFlush`；客体 GLES（`02-guest-gles-texture-cache.patch`）增加 `SharedTextureDataMap` O(1) 纹理快表；`tawcroot` 新增已连接 `sendto` 与非拦截 `getsockopt` cBPF 原生放行、`tawcroot_identity_euid` 原子快读、`binder.c` 复用 `MADV_WIPEONFORK` PID 缓存/零 fd `sendto`/跳过非阻塞 `ppoll`/合并 `tawc_writev_to_guest` 写回；`binderd` 新增 256 桶 `node_hash`、O(1) `unwaited_todo_threads` 计数与有界对象池；`hwc_pool.c` 对 `waydroid.open_windows`/`waydroid.active_apps` 帧级去重消除每帧 60 次 `init` 唤醒 | `0f12bb8` | `99f64b1` | 待提 | 上游合入同等 GLES Translator、cBPF/Binder 与 HWC 优化并通过 Android 13/16 真机回归后移除 |
| P36 | 深度定制显示与 HWC 模块化拆解（`wl_server`、`hwc_pool` 与共享 `wl_sync_protocol.h`） | 仅拆分我方深度定制的 Wayland 显示服务与 HWC1 直通垫片，不动上游未改动 `tawcroot` 代码：抽出共享协议头 `wl_sync_protocol.h` 消除 `wayland-0.sync` 魔数双写；将 `wl_server.cpp`（1,601 行）拆为 `wl_server.cpp`（协议对象与提交）、`wl_client.cpp`（连接 I/O 与缓冲生命周期）、`wl_sync.cpp`（同步栅栏通道）、`wl_input.cpp`（输入与帧监听）与 `wl_internal.h`；将 `hwc_pool.c`（532 行）拆出 `hwc_sync_client.{h,c}` 与 `hwc_key_arena.{h,c}` 并隐藏内部符号，保持对外仅导出 4 个 `LD_PRELOAD` 拦截符号 | `5f4880f` | `99f64b1` | 待提 | 随 P31/P32 显示与 HWC 补丁一并维护或在上游吸收对应模块后移除 |

## 引擎开发与发布

本次改造从 Fork 的 `main` 提交 `9810b95` 创建 `perf/async-engine`。OpenDroid 通过 gitlink 锁定提交，不跟随分支头。

- `origin` 指向 `https://github.com/0xddy/wayondroid.git`。上游 `https://github.com/yoro1836/wayondroid.git` 仅用于同步修复。有需要时通过 `git log --left-right main...upstream/main` 查看差异，用 `git cherry-pick -x` 保留来源。
- 每次提交只改一个主题，使用 `[pagesize]`、`[apex]`、`[bpf]`、`[mountns]` 或 `[a16-a17]` 前缀。记录来源、许可、验证环境及回归结果。保留所有已被主仓库引用的提交。
- 发布时先推送并确认 Fork 的目标提交可获取，再发布引用该提交的 OpenDroid 版本。运行 `bash scripts/verify_all.sh` 时，构建前后都要求子模块工作区干净且 HEAD 与主仓库已提交的 gitlink 一致。
