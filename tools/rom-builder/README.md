# 构建 Android 15 / 16 双页 Waydroid 镜像

在 Linux x86_64 上构建 LineageOS 22.2 或 23.2 的 `waydroid_arm64_only` 精简版。只生成和打包 `system.img`、`vendor.img`，不编译内核，不发布文件。构建包含第三方源码和补丁，仅在可信、独立的构建目录中运行。锁定源码前应检查上游版本和授权。

## 独立构建包

可以直接从 OpenDroid 工作树运行下文命令。要带到其他机器，在仓库根目录运行以下命令生成一个新文件。它仅包含本工具、引擎读取器源码、ELF 校验器及许可证，不包含 ROM、Git 历史和账号配置。

```bash
python3 tools/rom-builder/bundle.py opendroid-rom.tar.gz
```

在目标机器解压，后续命令均从 `opendroid-rom` 根目录运行。

```bash
tar xzf opendroid-rom.tar.gz
cd opendroid-rom
python3 tools/rom-builder/preflight.py /work/lineage-23
```

使用 Codex Cloud 或自托管构建机时，先检查磁盘、内存、可持续运行时间和网络权限。同步需要访问 GitHub、Android Git 仓库及上游清单中的镜像站。任务结束前请保留输出文件。资源预检读取当前环境和 cgroup 的内存限制，容量不足会告警。全量构建参考 [AOSP 机器要求](https://source.android.com/docs/setup/start/requirements)，建议预留 400 GB 空间和 64 GB 内存，额外为解包和打包预留数倍镜像大小的临时空间。设置 `TMPDIR` 可指定临时目录。

## 环境与构建

按 [WayDroid-ATV 构建说明](https://github.com/WayDroid-ATV/waydroid-builds/blob/main/BUILDING.md) 配置 Linux 构建依赖，另需 Git LFS、[Repo](https://source.android.com/docs/setup/download)、可用的 Git 提交身份、Python 3.9+、C/C++17、zlib 开发包、util-linux、e2fsprogs 和 LLVM 或 GNU binutils。封装稀疏镜像还需要 `simg2img`。先跑不需要 Android 源码和模拟器的测试。

```bash
python3 -B tools/rom-builder/test_package.py -bv
JOBS=8 bash tools/rom-builder/build.sh all 16 /work/lineage-23 /work/od16-4k16k.vrom
```

- `all` 需要空目录，执行同步、应用 Waydroid 补丁、构建、核验和封装。首次同步会下载大量源码，脚本不会清空已有工作树。
- 也可以先执行 `bash tools/rom-builder/build.sh sync 15 /work/lineage-22`，之后用 `bash tools/rom-builder/build.sh build 15 /work/lineage-22 /work/od15-4k16k.vrom` 复用已打补丁的源码。两种模式都支持 `15` 和 `16`。更换版本使用独立目录。
- 同步使用 LineageOS 和 WayDroid-ATV 的对应版本分支，保存 `opendroid-sources.xml` 方便排查。补丁在本地应用，需保留补丁内容及工作树才能重现。输出文件必须不存在，所在文件系统需支持硬链接。
- 若只验证既有构建产物，运行 `python3 -B tools/rom-builder/package.py /work/images /work/checked.vrom --api 36`。Android 15 用 `--api 35`。使用 `--readelf` 指定 NDK 的 `llvm-readelf` 也可在 macOS 上执行。

## 检查范围

1. `configure.py` 临时配置 [AOSP 的两项用户态页大小变量](https://source.android.com/docs/core/architecture/16kb-page-size/16kb)，关闭 GApps，覆盖产品默认的 EROFS 选项。设置引导头版本 4 和 16 KiB 闪存块参数。Guest 共用宿主内核，任务仅构建两个文件系统镜像。正常退出或构建命令报错时恢复原始产品和板级文件。
2. 为兼容 4 KiB 内核和现有解包器，ext4 文件系统块保持 4096 字节。16 KiB 指 ELF 段对齐和可用的内核页大小。调用引擎实际使用的 ext4、APEX 和 CAPEX 读取器，检查 `system/build.prop`、`init`、`linker64`、`app_process64`、`surfaceflinger`、运行时的 `libc.so` 和 ART 的 `libart.so`。绝对链接在 Guest 根目录内解析。
3. 仅当 6 个文件都是 ARM64 ELF 且所有加载段都兼容 16 KiB，才写入含 `pageSizes: [4096, 16384]` 声明和两个原始分区 SHA-256 的 ZIP64 容器。单项失败不发布半成品。SHA-256 用于完整性校验，不能证实来源可信。
4. 通过格式与对齐验证后，还需在 4 KB 和 16 KB 设备上分别验证冷启动、显示、APK 安装和硬件桥接。AVD 的 GPT 整盘与动态分区镜像不能直接当作 Waydroid 的两个完整分区使用。
