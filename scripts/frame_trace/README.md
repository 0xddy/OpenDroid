# OpenDroid 逐帧诊断

[实测与归因](../../docs/GAME-FRAME-ANALYSIS.md)对应 P29。诊断脚本独立于发布构建。使用 Python 3、adb 和支持 `query --format csv` 的 Perfetto trace_processor（本轮 v60.0）。下文的 `SERIAL` 为 adb 设备号，`TP` 为本机 trace_processor 可执行文件路径。每次采集使用新文件前缀。

## 只查两个线程为什么等 CPU

在已运行 SuperTuxKart 比赛的 OpenDroid 前台执行一次。无需修改或安装 APK，无需向游戏注入库。

```sh
umask 077
RUN=$(mktemp -d)
python3 -B scripts/frame_trace/probe.py "$RUN/race" --serial "$SERIAL" --tp "$TP" --seconds 15
```

- 宿主和容器共享调度器。脚本采集前读取一次宿主线程表，在 OpenDroid 所属 UID 内定位 SDLThread 和 Kumquat 候选。系统 Perfetto 订阅 sched_switch、sched_waking、sched_wakeup、cpu_idle、cpu_frequency。32 MiB 环形缓冲定期导出，1–120 秒后自动结束。脚本不轮询线程，不修改调度策略，不建立常驻服务。
- 过滤发生在离线分析阶段。全系统调度记录用于回答目标核当时在运行什么。按唤醒次数找最常唤醒游戏线程的解码线程，次高组合达到最高的一半时拒绝猜测。比赛中途重启进程或切换实例应重新采集。CPU 0–3、4–6、7 的分组针对本次 OPPO，其他拓扑须调整 `dispatch.cluster`。
- `.scheduler.csv` 提供两条线程的窗口合计，`wake` 为唤醒到运行，`requeue` 为重新排队，`from_peer` 为对端唤醒的时间。`on_*` 描述实际运行核，`stable_*` 只含目标核已确认且没有变化的激活至运行区间。`.occupants.csv` 列出这段等待与同核任务的重合。时长为 ns，重合项不能再相加。`idle_unobserved` 表示缺少 CPUIdle 记录的等待时间。缺失的内核事件不能按耗时为零解释。
- `.pftrace` 和 `.threads` 可能含其他进程名，仅保存在本机。离线重算时去掉 `--serial`。本轮用 b4 和 s2 真机记录验证了这个快捷入口的离线分析。完整真机实验使用下节的采集流程。快捷入口没有帧号或 GPU 时间戳，不能单独还原上屏间隔。

这台手机上宿主应用与客体进程的有效能力集均为空。单独加载用户态 .so 不会获得 [Linux 4.19 跟踪型 BPF 程序所需权限](https://github.com/torvalds/linux/blob/v4.19/kernel/bpf/syscall.c#L1292-L1295)。[Android 平台的 eBPF 加载机制](https://source.android.com/docs/core/architecture/kernel/bpf)需要系统配合。这里复用系统跟踪服务的事件和缓冲区，采集结束后释放本次会话。跟踪、缓冲区写入和导出都有成本。

## 同时定位图形往返、合成和上屏

仅在独立测试目录、可清理的纯净实例中使用。构建前准备好本机 Android 开发环境、两个完整镜像、全部离线资源和 GPU 源码缓存。以下命令从仓库根目录执行。临时提交用于使诊断子模块与临时项目的 gitlink 一致。仅生成诊断补丁，生产项目的子模块不变。

```sh
set -e
TEMP=$(mktemp -d)
git clone --shared --no-recurse-submodules . "$TEMP/replay"
git -C "$TEMP/replay" checkout --detach 7e7fd83
git clone --shared third_party/wayondroid "$TEMP/replay/third_party/wayondroid"
git -C "$TEMP/replay/third_party/wayondroid" checkout --detach "$(git rev-parse 7e7fd83:third_party/wayondroid)"
cp local.properties "$TEMP/replay/"
ln -s "$PWD/images" "$TEMP/replay/images"
python3 -B scripts/frame_trace/instrument.py "$TEMP/replay" "$HOME/AndroidDev/addons-cache/gpu"
git -C "$TEMP/replay/third_party/wayondroid" add app/src/main/cpp/display \
  deps/mesa-patches/mesa/12-frame-trace.patch deps/gfxstream-patches/gfxstream/15-frame-trace.patch
git -C "$TEMP/replay/third_party/wayondroid" commit -m 'Local diagnostic capture only'
git -C "$TEMP/replay" add third_party/wayondroid
git -C "$TEMP/replay" commit -m 'Local diagnostic capture only'
(cd "$TEMP/replay" && bash scripts/verify_all.sh)
APK="$TEMP/replay/app/build/outputs/apk/debug/app-debug.apk"
python3 -B scripts/verify_bundled_roms.py "$APK"
```

保留原宿主 APK、原实例和游戏状态。安装诊断包和恢复原包前分别对实际文件运行上述双镜像检查。保留 Android 13、16 VROM、addons 清单与资源，使用 Vulkan 并核对实际驱动和 Probe 像素读回。测试实例使用 1080×2400、420 dpi、2048 MiB、60 Hz。不要在原实例内运行诊断游戏。

使用 `adb shell ps` 所示的宿主 OpenDroid 用户名作为 `APP_UID`，用临时实例 ID 设置 `INSTANCE`。在比赛开始后采集。下面的快照只需在进程或线程变化时更新。

```sh
umask 077
RUN=$(mktemp -d)
adb -s "$SERIAL" shell ps -A -T -o USER,PID,TID,PRI,NI,PCY,COMM |
  awk -v u="$APP_UID" '$1==u {print $2,$3,$4,$5,$6,$7}' > "$RUN/b4.threads"
python3 -B scripts/frame_trace/capture.py "$SERIAL" "$RUN/b4" --instance "$INSTANCE" --seconds 9 --wakeup
python3 -B scripts/frame_trace/analyze.py --tp "$TP" --out "$RUN/report" --threads "$RUN/b4.threads" "$RUN/b4"
python3 -B scripts/frame_trace/probe.py --tp "$TP" "$RUN/b4"
```

`capture.py` 使用 [game_profile.pbtxt](../game_profile.pbtxt)。去掉 `--wakeup` 可仅采基础事件。宿主直跑时前台应是 SuperTuxKart，去掉 `--instance` 并换用新前缀。直跑的 `analyze.py` 默认取顶层 eglSwapBuffers 次数最多的线程，也可指定 `--native-tid`。直跑的图层显示时间与 eglSwapBuffers 返回时间分开统计。

诊断构建在宿主私有 files 和客体 /data/local/tmp 各映射一个 64 MiB 的 od-frame-v1.bin。图像映射从初始化就记录，其他事件受开关控制。每条记录 48 字节，原子预留后提交，顺序追加，不循环覆盖。同步文件只保留有限的副本，两个导出事件后读一次元数据，不主动等待。采集结束在 finally 关闭记录，按游标读取。断连时应停止本次诊断实例。溢出、未提交记录、时钟跳变和 Perfetto 报告的数据丢失会使分析失败。多次采集共用游标，切勿在线归零，空间不足时先停止相关进程再清理文件。

`analyze.py` 输出每个窗口的 .game.csv、.wake.csv 和客体 .display.csv，时长为 ns。若需按游戏帧拆出 pidof 与 cut 的占核时间，将已确认的游戏线程号和解码线程号分别设为 `SDL_TID`、`WK_TID`。

```sh
python3 -B scripts/frame_trace/occupants.py --tp "$TP" --threads "$RUN/b4.threads" \
  --game "$SDL_TID" --worker "$WK_TID" --out "$RUN/report/occupants-b.csv" "$RUN/b4"
python3 -B scripts/frame_trace/test_analysis.py
```

按 window 和 game_n 关联 .overlap.csv。仓库内的[逐帧表](../../docs/frame-trace/)已精简并将 game、display、surface 的时间换算成 ms。测试校验事件完整性、区间边界、请求归属、缓冲复用约束和逐帧时长等式。测试后停止并清理临时实例、临时安装的游戏和诊断文件，恢复原包与原实例，复核前台、实例 ID 和实际驱动。
