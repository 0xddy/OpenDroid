# OpenDroid 技术开发文档

**文档 v0.2 · 开发预览版评审稿** · 2026-12-30 · 项目名暂定 · [产品需求文档](./OpenDroid-PRD.md)

> **架构决策**　OpenDroid 独立开发宿主应用。主仓库用 Git Submodule 引用 Wayondroid Fork 的固定提交，`engine-wayondroid` 在构建时集成运行时，通过 `ContainerEngine` 向实例管理模块提供能力。首版仅交付一个宿主 APK。

本稿规定目标架构和验证步骤。文中仓库别名、模块与任务属于拟建方案。已核对上游代码，尚未完成新工程构建与真机验证。

**目录**

1. [架构与代码来源](#1-架构与代码来源)
2. [构建与引擎集成](#2-构建与引擎集成)
3. [实例管理与恢复](#3-实例管理与恢复)
4. [权限模型](#4-权限模型)
5. [定位与运动](#5-定位与运动)
6. [相机与麦克风](#6-相机与麦克风)
7. [模块与接口草案](#7-模块与接口草案)
8. [测试与性能基准](#8-测试与性能基准)
9. [开发顺序与发布管理](#9-开发顺序与发布管理) · [升级与回退](#引擎升级与回退)
10. [技术风险](#10-技术风险)

## 1. 架构与代码来源

### 仓库分工

| 代码位置 | 维护内容 | 变更方式 |
| --- | --- | --- |
| OpenDroid 主仓库 | 宿主 APK、接口、适配层、实例管理、权限、硬件桥、容器端补丁与测试 | 日常开发在这里进行。常规产品改动不移动子模块指针 |
| Wayondroid Fork | 原始引擎及必须进入引擎内部的最小修复 | 独立提交、测试和评审。通用修复优先向上游提交 |
| `third_party/wayondroid/` | 主仓库中检出的 Fork 源码 | 通过 [Git 子模块](https://git-scm.com/docs/gitsubmodules)引用。`.gitmodules` 记录路径和地址，主仓库的 gitlink 锁定提交 |
| [Wayondroid 上游](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c) | 同步来源、原版对照与兼容性基线 | 从 `99f64b1` 开始验证，升级经单独的合并请求进入主仓库 |

[Waydroid](https://github.com/waydroid/waydroid) 面向 GNU/Linux 宿主，本项目使用它的容器镜像。[VOS](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/README.md#L204-L223) 提供原生组件拆分和桥接实现的参考。两者均不作为宿主应用的 Gradle 依赖。

### 为什么还需要引擎适配层

Git 子模块负责取得可追溯的源码。OpenDroid 自建的 `:core:engine-wayondroid` 是 [Android Library](https://developer.android.com/studio/projects/android-library)，负责将所需部分编入宿主 APK。此设计不要求用户安装上游应用，也不增加一套跨应用通信。

| 已核对的上游代码 | 对集成方案的影响 |
| --- | --- |
| [settings.gradle.kts](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/settings.gradle.kts#L22-L24) 只包含 `:app`，该模块使用[应用插件](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/build.gradle.kts#L10-L26) | 不把上游 `:app` 声明为库依赖，也不合并它的完整 Manifest |
| [原生构建](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/CMakeLists.txt#L39-L89)含 `vine_core`、`vine_runtime` 与可执行 helper，[Gradle 任务](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/build.gradle.kts#L187-L202)还写入上游 `jniLibs` | 适配层负责构建、收集和校验原生文件，最终宿主 APK 负责打包与释放 |
| [JNI 函数名](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/vine_runtime.cpp#L47-L103)包含原包名 | 先在适配层保留匹配的内部绑定类与方法签名，业务层无需沿用上游包名 |
| [VineService](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/java/com/hexadecinull/vineos/service/VineService.kt#L14-L18)依赖原应用入口与通知配置 | 由 OpenDroid 提供前台服务、通知、权限和界面生命周期 |

### 编译依赖

箭头从使用方指向依赖方。虚线表示编译时读取源码，不代表可直接引用的 Gradle 模块。

```mermaid
flowchart TB
    App[":app · 装配与界面"] --> Manager[":core:instance-manager"]
    App -->|装配实现| Adapter[":core:engine-wayondroid"]
    Manager --> API[":core:engine-api"]
    Adapter -->|实现接口| API
    Adapter -.->|编译选定源码| Source["third_party/wayondroid"]
    Manager --> Images[":core:image-manager"]
    Manager --> Grants[":core:permission-manager"]
    App --> Bridge["bridge · 定位、运动、相机、音频"]
    Bridge --> Grants
```

应用入口创建 `WayondroidEngine` 并把它作为 `ContainerEngine` 传给实例控制器。业务逻辑只引用接口。接入下一种引擎时，先通过相同的契约测试，再更换装配代码。

### 数据与控制的走向

```mermaid
flowchart TB
    subgraph Host["未 Root 的 Android 宿主"]
        UI["管理界面与共享开关"] --> Controller["InstanceController"]
        Controller --> Contract["ContainerEngine"]
        Contract --> Adapter["WayondroidEngine"]
        Adapter --> Engine["tawcroot 与 binderd"]
        UI --> Broker["HardwareBroker"]
        Broker --> SDK["LocationManager · SensorManager · Camera2 · AAudio"]
        View["宿主 Surface 与输入"]
    end
    subgraph Guest["容器内 Android 13"]
        System["init 与 Android 系统服务"]
        App["测试应用"] --> System
        System --> HAL["定位、运动、相机和音频适配层"]
        System --> Display["SurfaceFlinger 与合成器"]
    end
    Engine --> System
    Display --> View
    View -->|触摸与按键| System
    HAL <-->|授权请求与实时数据| Broker
```

图中两个区域表示代码职责。容器进程仍使用宿主应用的真实 UID，图示不代表内核强制的安全边界。音频优先保留原有 PulseAudio 通道，由共享控制器统一管理输入许可。

实例控制器按接口发出请求，适配层负责 JNI 调用和原生进程管理。容器内依次启动 init、zygote 和系统服务。应用画面经合成器送至宿主 Surface，输入沿反向路径送回。硬件请求另走本地通道，由宿主按权限提供数据。

上游[已知限制](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/README.md#known-limitations)包括偶发启动停滞和 GPU 兼容问题。两台候选手机先用相同镜像测试原版，再验证独立宿主。下文的接口与阈值均为设计建议。

## 2. 构建与引擎集成

以下步骤按[上游构建说明](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/README.md#building)整理，尚未在本项目执行。先用 Linux x86_64 环境复现原版，保留提交号、工具版本、完整构建日志与 APK 摘要。

| 构建项 | 建议准备方式 |
| --- | --- |
| Android 工具链 | 按[构建配置](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/build.gradle.kts)准备 JDK 17、SDK 37、CMake 3.22.1 和 NDK。设置 ANDROID_HOME，首次验证时只安装一个 NDK 版本 |
| 本地依赖 | 准备 Git、Bash、Python 3 和 C/C++ 编译工具。核对[依赖清单](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/deps/deps.list)，首次构建允许联网拉取依赖 |
| 图形加速 | 另备 Rust、Cargo、Meson、Ninja 和 pkg-config，安装 Rust 的 `aarch64-linux-android` 目标。按 [GPU 脚本](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/scripts/gpu/build-gpu.sh)和 [Mesa 脚本](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/scripts/gpu/build-mesa-gfxstream-android.sh)构建图形组件，单独保留软件与加速测试记录 |

### 原版对照构建

在主仓库之外的空目录执行本节命令。生成的 Wayondroid APK 只用于对照，不参与 OpenDroid 打包。

```bash
git clone https://github.com/yoro1836/wayondroid.git
cd wayondroid
git switch --detach 99f64b19a62500f03ee3b82175fe06ebcf54299c
bash tawcroot/test.sh --host
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

在真机安装调试 APK，先关闭图形加速。记录完软件模式结果后，再执行以下命令并重新安装。若脚本失败，保留首个失败阶段及对应依赖版本。

```bash
bash scripts/gpu/build-gpu.sh
./gradlew :app:assembleDebug
```

### 准备 Android 13 容器镜像

从 Waydroid 的 [VANILLA 系统清单](https://ota.waydro.id/system/lineage/waydroid_arm64_only/VANILLA.json)和 [MAINLINE 厂商清单](https://ota.waydro.id/vendor/waydroid_arm64_only/MAINLINE.json)选择匹配的 64 位 LineageOS 20 组合。校验下载包的 SHA-256，将 system.img 和 vendor.img 解压至仓库的 images 目录，再按[打包脚本](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/rom/package_vrom.py)生成本地镜像。

```bash
python3 rom/package_vrom.py --kind waydroid images od13.vrom \
    --name OpenDroid13 --android-version 13 --api-level 33
```

在 ROMs 页导入 od13.vrom，创建实例。断网启动到桌面，打开设置、输入文字并返回主页。保存镜像摘要及启动耗时。此步骤只验证原版运行基础，硬件桥接还需要配套的容器端组件。

### 初始化主仓库的子模块

以下命令由维护者在新建的 OpenDroid 主仓库根目录运行一次。先创建 Fork，将 `WAYONDROID_FORK_URL` 设为其可公开克隆的 Git 地址，并确认 Fork 中有目标提交。不要在原版对照目录执行。

```bash
set -eu
git submodule add "$WAYONDROID_FORK_URL" third_party/wayondroid
git -C third_party/wayondroid switch --detach 99f64b19a62500f03ee3b82175fe06ebcf54299c
git add .gitmodules third_party/wayondroid
git diff --cached --submodule=log
```

评审后将地址配置和子模块指针一并提交到主仓库。若 Fork 缺少目标提交，先补齐历史再继续。贡献者从已克隆的主仓库根目录按下列步骤还原锁定版本，切换产品分支后也执行同样的检查。

```bash
set -eu
git submodule sync --recursive
git submodule update --init --recursive --checkout
expected=$(git rev-parse HEAD:third_party/wayondroid)
actual=$(git -C third_party/wayondroid rev-parse HEAD)
test "$actual" = "$expected"
test -z "$(git -C third_party/wayondroid status --porcelain)"
```

[Git 的 checkout 模式](https://git-scm.com/docs/git-submodule)使用主仓库记录的提交。常规构建不跟随远程分支，也不使用 `--remote`。本地有改动时先保存到独立分支，构建流程不得强制覆盖。

### 构建独立宿主

1. **准备源码。** 适配层构建任务从已校验的子模块复制所需源码、依赖清单与脚本到自身 `build/` 下的临时目录，保留上游相对路径。上游脚本会向源树写入产物，应在副本内运行。输入包括引擎提交、ABI、工具链版本和 GPU 配置。
2. **生成原生组件。** 按 ARM64 构建 `tawcroot`、`binderd`、`vine_runtime`、`vine_helper`、显示与音频工具。复用上游 CMake 目标，收集每个 ABI 的必要文件到生成目录。先验证软件渲染，再加入图形加速产物。缺少必需文件或存在同名冲突时停止打包。
3. **接入宿主。** 适配层通过 Android Library 接入 JNI 与生成的原生文件。控制每个文件只有一个打包来源。宿主核对[原生文件提取配置](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/build.gradle.kts#L110-L115)，确保需要执行的 helper 能在应用原生库目录找到。为 JNI 内部类保留签名，验证开启混淆后的发布包。
4. **验证独立性。** 在没有安装 Wayondroid 的真机上，只安装 OpenDroid，导入对照镜像并断网启动。核对首帧、输入、停机重启和实例数据。检查合并后的 Manifest 不包含上游启动 Activity 或通知服务。

以下为拟建工程的 Gradle 验收入口，需先按[模块与接口草案](#7-模块与接口草案)创建模块、注册适配层构建任务并连接到 APK 构建。不能用原版工程执行这些任务来替代验收。

```bash
set -eu
./gradlew :core:instance-manager:test :core:engine-wayondroid:testDebugUnitTest
./gradlew :app:assembleDebug
git diff --exit-code HEAD -- third_party/wayondroid
test -z "$(git -C third_party/wayondroid status --porcelain)"
```

## 3. 实例管理与恢复

覆盖[创建、安装、停止与删除](./OpenDroid-PRD.md#2-首次使用)（R01–R03、R09）。

`:core:instance-manager` 提供 `InstanceController`，负责调用引擎接口和保存实例元数据。界面通过一次性操作编号提交 import、start、install、stop、delete，订阅只读状态。每个实例同一时刻只执行一项写操作。重复请求返回已有进度。

### 状态转换和异常处理

| 操作与状态 | 成功条件 | 失败处理 |
| --- | --- | --- |
| R01 导入与创建 | 选取本地文件，核对可信摘要、清单、ABI、页大小和解包空间 | 校验失败返回 IMAGE_INVALID 或 NO_SPACE，清理临时副本，保留原件 |
| R02 已停止 → 启动中 | 建立独占锁，写入新运行编号，清除旧的就绪标记 | 已运行则返回现有实例。检测到中断记录时，先核对进程是否存活 |
| R02 启动中 → 运行中 | 本轮开机标记有效，取得首帧，并能响应一次输入 | 超时记录最后阶段，停止本轮进程。GPU 失败时可选软件渲染重试 |
| R03 安装与持久化 | 通过系统文件选择器导入 APK，在容器内调用系统安装器，用户确认后校验包名 | 用户取消或签名冲突时保留旧应用，删除临时安装包 |
| R09 停止与删除 | 先停硬件，再停服务和进程。保持实例操作锁，核对删除确认并清理实例私有目录，完成后解锁 | 未完全停止时拒绝删除。删除中断后标记待清理，禁止误报成功 |

### 启动前检查旧实例

覆盖[升级兼容需求 R11](./OpenDroid-PRD.md#升级时的用户体验)。主仓库记录实例数据格式版本、镜像摘要、上次成功启动的引擎提交号及必要能力。适配层提供可读取的格式范围和能力清单。

1. 取得操作锁后只读检查元数据。引擎提交号变化触发复核，是否允许启动取决于格式、镜像和必需能力是否匹配。
2. 缺少元数据或格式不支持时，返回 `INSTANCE_INCOMPATIBLE`，记录原因并释放锁。不得清旧标记、解包、启动进程或改写实例目录。
3. 校验通过后才生成新的运行编号。旧授权会话全部失效，首次可交互后再更新成功记录。停机删除仍走 R09 的单独确认流程。

### 如何判断启动完成

依照[上游开机信号](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/docs/rootless-boot.md)，容器在 `sys.boot_completed=1` 后写出标记。记录启动请求、解包完成、开机标记、首帧和首次响应的单调时间。首次启动含解包与编译，单独计时。用测试应用回传触摸结果，排除桌面冻结。

### 如何保护原始数据

实例目录按随机 ID 隔离。解包限制路径、文件总量和展开字节数，禁止写出暂存目录。新文件校验完成后在同一文件系统切换目录。每次提交前后写入操作阶段，重启时只清理未提交的暂存文件。

## 4. 权限模型

覆盖容器内 Root（R04）与[宿主硬件授权](./OpenDroid-PRD.md#3-硬件共享)（R05–R08）。

**虚拟 Root 仅改变容器内身份。** Android 仍根据[宿主应用身份](https://source.android.com/docs/security/app-sandbox)限制其权限。容器进程共享宿主应用的真实 UID，不能据此承诺恶意应用之间的隔离。首版只运行可信测试程序。

### 按应用处理 Root 请求

参考 [VOS 的 su 设计说明](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/scripts/nbsu.c#L2-L13)。默认关闭面向应用的 su 入口。启用后重启容器，在可信管理界面显示来源包名、签名摘要与请求时长。首版仅允许拒绝、允许一次、本次运行允许。

| 场景 | 宿主决策 | 验证方法 |
| --- | --- | --- |
| 首次请求 | 绑定实例、运行编号、包名、签名摘要和容器 UID。身份不明或超时即拒绝 | 样例应用先拒绝再申请，普通读写应始终可用 |
| 授权后运行 | 仅向匹配请求返回容器内许可。设备共享另行判断 | 容器内身份检查返回 UID 0，真机仍为普通应用 UID。拒绝相机权限后无图像 |
| 撤销或重启 | 立即拒绝新请求，结束已有授权会话。无法确认已结束时停止实例 | 重启后必须重新确认。更换应用签名或实例也不得继承授权 |

### 每次开流都重新核对权限

由 `HardwareBroker` 统一检查运行编号、界面可见性、通道开关、宿主系统授权和硬件可用性。容器端由 Android 服务检查调用应用权限。宿主只信任自身状态，禁止按容器自报的权限打开设备。普通运动传感器也受共享开关控制。

撤销共享时，先让旧会话失效，停止交付并清空待发队列，再注销监听和关闭设备。后台切换、权限变化、断连和停机都走同一个关闭流程，记录释放时长。回到前台后等待用户恢复，遵守 [Android 后台与前台服务限制](https://developer.android.com/develop/background-work/services/fgs/service-types)。

## 5. 定位与运动

覆盖 GPS 与位置共享（R05）、陀螺仪与加速度计（R06）。

宿主通过 LocationManager 和 SensorManager 接收真机回调。容器端适配层把数据交给系统定位服务和 Sensors HAL，测试应用只调用标准 Android API。先核对选定 vendor 镜像声明的 HAL 接口和实例名，按实际版本接入。

### 拟定第一版通道协议

控制消息通过实例专用的本地套接字传递。包头包含协议版本、运行编号、会话编号、通道、序号和负载长度。接收端拒绝未知版本、超长负载及旧会话。控制消息的优先级高于数据。协议版本不匹配时禁用对应通道，保留容器其他功能。

| 消息 | 关键字段 | 接收规则 |
| --- | --- | --- |
| OPEN → ACK | 传感器类型、请求频率、协商频率、结果码 | 宿主授权后注册监听。缺少设备返回 UNSUPPORTED，未授权返回 DENIED |
| LOCATION | 经纬度、精度米数、采样时刻、位置来源 | 保留系统给出的精度。只获大致位置时不提升精度，无新定位显示等待 |
| MOTION | 类型、三轴值、精度、采样纳秒时间 | 陀螺仪用 rad/s，加速度用 m/s²。保留设备坐标系和[原始时间戳](https://developer.android.com/reference/android/hardware/SensorEvent#timestamp) |
| CLOSE → ACK | 会话编号、停止原因、释放结果 | 最后一个订阅取消时立即注销监听。重复关闭仍返回已停止 |

### 运动事件示例

以下 JSON 只展示逻辑字段。实际传输可使用定长二进制帧，原始数据不得写入诊断日志。

```json
{
  "version": 1,
  "runId": "run-17",
  "sessionId": "motion-3",
  "channel": "MOTION",
  "sequence": 108,
  "sensor": "GYROSCOPE",
  "timestampNs": 846221330000,
  "accuracy": 3,
  "values": [0.015, -0.251, 0.009],
  "unit": "rad/s"
}
```

### VOS 中需要重新实现的部分

[VOS 定位桥](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/bridge/hw/GnssBridge.kt)只参考真实位置来源。精确定位获准后测试 GPS 更新，不生成卫星测量值。[运动桥](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/bridge/hw/SensorBridge.kt#L24-L59)只保留最近读数，[容器端轮询](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/custom-rom/hals/sensors/vos_sensors_ndk.cpp#L295-L328)还需验证全部停订时的关闭通知。

改用有界事件队列，拥塞时丢弃最旧运动样本并累计丢帧数。若使用 AIDL，按 [AOSP 事件队列约定](https://source.android.com/docs/core/interaction/sensors/sensors-aidl-hal)完成初始化、写入和刷新。用 50 Hz 请求连续旋转手机一分钟，对齐两端序号，报告实际采样率、间隔分布、丢帧率和传输延迟。

## 6. 相机与麦克风

覆盖预览、拍照和镜头切换（R07）以及录音和回放（R08）。

先验证原版镜像是否能枚举设备。缺少接口时，将容器端服务、HAL 声明与配置作为可重建镜像补丁交付。启动时交换能力清单，未验证的镜头、采样格式和分辨率不对应用声明可用。

### 相机从预览开始

借鉴 [VOS 的 GuestCamera](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/bridge/hw/GuestCamera.kt) 使用 Camera2 采集。宿主按请求打开指定镜头，通过 ImageReader 接收图像。容器端相机服务经 HAL 返回预览帧和拍照结果，测试应用直接使用 Camera2。

| 环节 | 首轮实现 | 异常与回收 |
| --- | --- | --- |
| 实时预览 | 从双方支持的低分辨率开始，传递 YUV 平面、行跨度、像素跨度、方向与时间戳 | 最多保留三帧。队列满时丢旧预览帧，所有分支都要释放 Image |
| 切换与拍照 | 先关旧镜头再开新镜头。单独处理拍照请求和图像方向 | 被占用则返回 BUSY。切换超时取消旧请求，禁止混用镜头画面 |
| 麦克风输入 | 优先复用 PulseAudio 到 AAudio 的输入通道，协商单声道 PCM 格式 | 打开失败、权限撤销或系统静音时报告真实状态，停止写入录音文件 |
| 会话退出 | 先停止向容器交付，再释放相机、音频流和缓冲区 | 断连时由宿主回收。以真机应用能重新打开设备复核释放结果 |

### 需要修改的音频行为

上游 [AAudio 输入实现](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/audio/pulse/aaudio_backend.cpp#L138-L145)在打开失败时会回退到静音输入。优先在适配层传递错误。如果原生接口未返回失败状态，在 Fork 提交最小修复及回归测试，由主仓库更新指针。真实安静环境也会产生接近零的样本，不能只看振幅判断采集是否成功。

分别用前后摄像头拍摄临时标记，再录十秒带随机数字的语音并回放。分别测试系统隐私开关、拒绝授权、锁屏和另一应用抢占。日志只保留状态码、持续时长、帧数和丢帧数。

## 7. 模块与接口草案

### 主仓库目录

以下为目标目录。`core/` 下每个子目录对应独立 Gradle 模块。`third_party/wayondroid/` 只提供源码，不在主工程的 `settings.gradle.kts` 中注册上游 `:app`。

```text
OpenDroid/
├── app/                        宿主界面、前台服务、通知与依赖装配
├── core/
│   ├── engine-api/             容器接口、中立数据类型和错误码
│   ├── engine-wayondroid/      原生构建、JNI 绑定和引擎适配
│   ├── instance-manager/       实例状态、操作锁、任务与中断恢复
│   ├── image-manager/          镜像校验、版本检查与解包
│   └── permission-manager/     容器内授权与硬件共享策略
├── bridge/                     宿主侧 HardwareBroker
│   ├── location/               定位与 GPS
│   ├── sensors/                陀螺仪与加速度计
│   ├── camera/                 相机预览与拍照
│   └── audio/                  麦克风与音频输出
├── guest/                      HAL、容器端服务与镜像补丁
├── third_party/wayondroid/     Git 子模块
├── patches/wayondroid/         Fork 补丁索引与上游合入状态
├── samples/probe/              真机与容器共用的测试 APK
├── scripts/                    依赖检查、构建与测试
└── docs/                       产品和开发文档
```

### Gradle 与接口边界

`engine-api` 与 `instance-manager` 优先采用 Kotlin/JVM，Android 相关的服务和系统文件选择器留在宿主。适配层使用 Android Library 插件。下表描述直接依赖，表中只列与引擎相关的部分。

| 模块 | 可以依赖 | 检查方法 |
| --- | --- | --- |
| `:core:engine-api` | Kotlin 与协程类型 | 在无 Android 设备环境编译，不公开具体引擎类、JNI 句柄或 Android Context |
| `:core:instance-manager` | `engine-api`、镜像及权限策略接口 | 注入测试引擎即可测试连点启动、超时、中断和删除 |
| `:core:engine-wayondroid` | `engine-api`、选定的上游源码与原生组件 | 独立构建适配库，检查 ABI、符号与错误映射 |
| `:app` | 实例管理、硬件桥、引擎接口与适配层 | 只在依赖装配处创建具体实现。界面禁止直接导入上游类型 |

以下 [Gradle 模块依赖示例](https://developer.android.com/build/dependencies)分别放入注释标明的文件。仅列出引擎接入所需的依赖，省略插件、其他业务模块和工具链配置。

```kotlin
// settings.gradle.kts
include(":app", ":core:engine-api", ":core:instance-manager", ":core:engine-wayondroid")

// core/instance-manager/build.gradle.kts
dependencies {
    implementation(project(":core:engine-api"))
}

// core/engine-wayondroid/build.gradle.kts
dependencies {
    implementation(project(":core:engine-api"))
}

// app/build.gradle.kts
dependencies {
    implementation(project(":core:instance-manager"))
    implementation(project(":core:engine-api"))
    implementation(project(":core:engine-wayondroid"))
}
```

### 容器引擎接口

```kotlin
// core/engine-api
interface ContainerEngine {
    suspend fun initialize()
    fun capabilities(): EngineCapabilities
    suspend fun create(config: InstanceConfig): InstanceId
    suspend fun start(id: InstanceId, runId: RunId)
    fun observe(id: InstanceId): Flow<EngineEvent>
    suspend fun stop(id: InstanceId, runId: RunId)
    suspend fun destroy(id: InstanceId)
}

// app 中的依赖装配示意
val engine: ContainerEngine = WayondroidEngine(runtimeConfig)
val controller = DefaultInstanceController(engine, imageManager, permissions)
```

上述 Kotlin 片段只描述关键签名。`EngineCapabilities` 声明可读数据格式、ABI、渲染模式与可用桥接通道，具体使用权限仍由宿主决定。`EngineEvent` 携带实例编号、运行编号、阶段和可选错误码。订阅建立后再启动，`start` 返回只表示已受理，控制器依据[就绪条件](#如何判断启动完成)发布运行状态。

`WayondroidEngine` 负责映射原生返回值、进程退出与显示事件。宿主把实际 Surface 交给 Android 显示绑定组件，避免把 Android 平台类型引入通用接口。`stop` 可重复调用，`destroy` 仅接受已停机且经用户确认删除的实例，不能删除外部镜像。

### 宿主调用约定

```kotlin
interface InstanceController {
    fun observe(instanceId: String): StateFlow<InstanceState>
    suspend fun submit(command: InstanceCommand): OperationReceipt
}

interface HardwareBroker {
    suspend fun open(request: OpenRequest): OpenResult
    suspend fun close(sessionId: String, reason: StopReason): CloseResult
    suspend fun revokeAll(runId: String, reason: StopReason)
}
```

- `InstanceCommand` 包含 `operationId`、`instanceId`、操作类型和参数。`OperationReceipt` 只确认是否受理，界面通过 `observe` 等待最终状态。
- `OpenResult` 只在授权成功后包含新的 `sessionId` 和协商参数。拒绝时只返回错误码与是否可重试。
- 同一运行编号内，同一设备可以有多个订阅者。单个订阅退出仅减少引用计数，宿主撤权则关闭该设备的全部订阅。实例停止前必须完成 `revokeAll` 或进入清理失败状态。

### 撤权时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant H as 宿主共享控制器
    participant D as 真机传感器
    participant G as 容器适配层
    G->>H: 请求陀螺仪 50 Hz
    H->>H: 检查前台状态、用户开关和硬件能力
    alt 允许
        H->>D: 注册回调
        H-->>G: 返回会话编号与协商参数
        D-->>H: 带采样时间戳的三轴数据
        H-->>G: 转交当前会话的新样本
        U->>H: 关闭运动共享
        H->>H: 使会话失效并清空待发队列
        H-->>G: 通知停用并丢弃未消费的旧样本
        H->>D: 注销回调
        H-->>U: 显示已关闭并记录释放耗时
    else 拒绝
        H-->>G: 返回拒绝原因
    end
```

### 错误处理

| 状态码 | 用户看到的结果 | 开发侧行为 |
| --- | --- | --- |
| `IMAGE_INVALID` / `NO_SPACE` | 更换镜像或清理空间 | 删除本次暂存文件，保留原件 |
| `INSTANCE_INCOMPATIBLE` | 原数据已保留，显示兼容版本 | 只读检查失败，拒绝启动和自动迁移 |
| `BOOT_TIMEOUT` | 显示卡住的阶段与可选重试方式 | 结束本次运行，禁止两个启动流程并行 |
| `DENIED` / `REVOKED` | 显示未授权或已停用 | 不自动重试，不连续弹窗 |
| `UNSUPPORTED` / `BUSY` | 区分缺少设备与暂时占用 | 缺少设备时隐藏不可用配置。占用时允许手动重试 |
| `STALE_SESSION` | 保持当前状态 | 丢弃旧消息，只累加计数 |
| `CLOSE_TIMEOUT` | 显示设备未正常释放 | 暂停新会话，清理采集进程并重新核验设备状态 |

## 8. 测试与性能基准

首轮选择两台未 Root 的 ARM64 真机，覆盖 Adreno 及 Mali 或 Xclipse，内存页为 4 KB。Android 14 至 17 是候选范围，每条结论只适用于记录的机型、系统构建号、引擎提交、渲染模式和镜像摘要。未测项标记“待验证”。

### 适配层测试

- **接口测试。** 用测试实现 `FakeEngine` 驱动实例控制器，覆盖重复启动、旧运行编号回调、引擎异常退出、能力缺失和停机清理。测试期间无需加载任何 Wayondroid 原生库。
- **实现对照。** 对相同的启动、停止和错误场景，在真机上通过 `WayondroidEngine` 检查状态顺序、最终结果和资源回收。原版上游 APK 只作为行为对照。
- **集成验证。** 从干净目录按锁定的子模块提交构建，验证单个 APK 能独立启动，同时核对打包的原生文件、JNI 绑定、Manifest 和版本信息。

### 每台手机独立完成的测试

| 需求 | 测试动作 | 通过条件与证据 |
| --- | --- | --- |
| R01–R03 | 损坏镜像、低空间、连续点启动。全新创建三次，保留数据重启二十次 | 错误可重试。全新创建 3/3 成功，重启至少 19/20 可交互，样例记录完整 |
| R04 | 验证拒绝、允许一次、撤销和重启。换签名后再试 | 仅匹配应用获得容器内许可。宿主权限无变化 |
| R05–R06 | 户外步行并对照真机精度圈，分轴转动，取消最后一个订阅 | 实时位置与真机相符，转动轴与方向一致，无旧数据重放 |
| R07–R08 | 前后镜头切换、拍照和十秒录音回放。连续运行三十分钟 | 标记与语音可辨，过程无崩溃。逐项撤销 R05–R08 后无新样本，一秒内释放 |
| R09–R10 | 中断恢复、取消与确认删除、离线重启、预览导出、独立构建 | 外部原件摘要不变，无隐私数据导出。第二人可从源码构建并启动，诊断中的引擎提交号匹配 |
| R11 | 用同签名的候选 APK 覆盖旧版本，分别测试兼容实例和未知数据格式的测试副本 | 新版能读到旧记录，旧授权失效。不兼容时不启动进程，实例内容与元数据摘要一致 |

### 计算性能保留率

先在相同引擎提交、镜像和渲染模式下比较原版 Wayondroid 与 OpenDroid 的启动时间、帧时间和内存，定位适配层引入的额外开销。若候选 Fork 含专用补丁，单列补丁前后结果，不把差异全部归因于适配层。

用同一 APK、场景、分辨率与刷新率，原生和容器交替运行。预热后各测五轮，每轮六十秒，起始温度尽量一致。吞吐保留率等于容器吞吐中位数除以原生吞吐中位数，再乘 100%。CPU 计算任务以每秒完成次数衡量，图形测试以有效帧率衡量。

同时记录[帧时间](https://developer.android.com/topic/performance/issues/render)的 P50 与 P95、启动时间、整组进程的 [PSS 内存](https://developer.android.com/topic/performance/memory-overview)总和及温升。CPU 95%、图形 85% 仅作探索目标。触及刷新率上限时单列结果，不能据此推断无开销。

### 验收记录模板

每个测试组合保留一份脱敏报告，按[产品验收清单](./OpenDroid-PRD.md#5-验收清单)勾选。测试用坐标、图像和音频仅在设备内临时对照，不随报告导出。

```yaml
build_commit: null
upstream_base_commit: null
engine_fork_commit: null
engine_adapter_version: null
instance_format_version: null
previous_build_commit: null
upgrade_data_preserved: null
incompatible_instance_unchanged: null
image_sha256: null
device_model: null
android_build: null
page_size_kb: null
gpu: null
renderer: null
fresh_boot_passes_out_of_3: null
restart_passes_out_of_20: null
max_release_ms: null
samples_after_revoke: null
cpu_retention_pct: null
graphics_retention_pct: null
frame_p95_ms: null
total_pss_mib: null
result: pending
blocking_issues: []
```

## 9. 开发顺序与发布管理

每个合并请求注明需求编号、影响模块、回退方法和测试记录。以下里程碑将原版验证与独立宿主验收分开。

| 阶段 | 交付内容 | 通过条件 |
| --- | --- | --- |
| M0 原版基准 | 固定上游提交、镜像和工具链，保留两台手机的对照记录 | 记录免 Root 启动、触摸输入、停机重启的结果及不兼容项 |
| M1 引擎集成 | 独立主仓库、Fork、子模块、接口和首个适配层 | 测试引擎可替换。只装 OpenDroid 即可进桌面并操作，构建前后子模块干净 |
| M2 产品功能 | 实例、镜像、中文界面、APK 安装、容器内授权与中断恢复 | R01–R04、R09 通过，记录可用于升级测试的旧实例 |
| M3 硬件共享 | 接入定位、运动、相机与音频通道，交付容器端补丁 | R05–R08 通过，逐项验证拒绝、撤销、后台和断连 |
| M4 开发预览版 | 公开构建清单、兼容名单、性能记录、诊断与升级报告 | R10、R11 通过，两台参考机的 R01–R11 均有可复核证据 |

### 引擎升级与回退

**补丁只维护一份。** 能在适配层处理的变化留在主项目。必须修改上游原生代码时，在 Fork 的独立分支提交最小改动和回归用例。`patches/wayondroid/` 只记录补丁目的、Fork 提交号、对应上游版本、相关 PR 与移除条件，构建时不重复应用已在 Fork 中的补丁。

1. **同步。** 在 Fork 的独立工作副本获取上游候选提交，核查尚需保留的修复。上游已有相同修复时移除重复改动，保留已发布提交可供检出。
2. **更新。** 先确认候选提交能从公开 Fork 获取。在主仓库独立分支更新子模块指针、补丁索引和必要的适配代码。以下命令假设 `ENGINE_COMMIT` 是经评审的完整提交号，且子模块干净。
3. **验证。** 对照上个已验证版本运行契约、真机、升级和性能测试。报告写明主仓库提交、上游基线、Fork 提交、镜像摘要与工具链。全部通过后再发布。
4. **回退。** 未合入时放弃候选变更。合入后回退完整的升级变更集，包括指针、适配代码和配置，按锁定版本重建。已分发的版本用同一签名和更高的 `versionCode` 发布修复包，先验证旧引擎仍能读取数据。无法确认时保持只读拦截，不覆盖用户实例。

```bash
set -eu
engine_dir=third_party/wayondroid
test -z "$(git -C "$engine_dir" status --porcelain)"
git -C "$engine_dir" fetch origin --tags
git -C "$engine_dir" switch --detach "$ENGINE_COMMIT"
test "$(git -C "$engine_dir" rev-parse HEAD)" = "$ENGINE_COMMIT"
git add "$engine_dir"
git diff --cached --submodule=log -- "$engine_dir"
```

### 持续集成与诊断

持续集成先递归检出子模块，核对 gitlink 和工作区状态，再运行 Gradle 单元测试、原生测试、调试构建和协议异常输入测试。构建后复核无源码改动。若指针变化，还要核对升级说明、补丁索引和 R11 报告。带标签的候选版本由另一名贡献者从空目录复建。功能复现与二进制逐字节一致分开记录。

本地诊断限定为应用版本、构建号、引擎名与提交号、镜像摘要、机型、系统版本、阶段、匿名运行编号、错误码、计数和耗时。导出前允许预览。用含测试坐标、账号和录音标记的样本检查脱敏，发现泄露即停止发布。

### 开源交付

[Wayondroid](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/LICENSE) 与 [VOS](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/LICENSE) 均提供 GPL v3 许可文本。计划沿用 GPL v3，逐组件核对来源与许可，保留版权声明。随版本公开宿主、原生库、镜像补丁、测试程序及构建脚本。列明厂商驱动与上游镜像依赖，来源不明的预编译组件不得进入发布包。

首版只在工程内消费适配库。若出现第二个真实使用方，再评估独立 SDK 或 AAR 发布，补齐接口版本策略、公开示例、原生依赖清单和兼容性测试。

## 10. 技术风险

以下问题需要在样机上取得证据后再扩大支持范围。出现启动不稳定、错误权限或数据损坏时，保留原始文件和故障阶段，暂停对应机型或功能的发布。

| 风险 | 最小验证与决策 |
| --- | --- |
| Fork 引用失效 | 从空目录递归检出已发布标签，确认引擎提交仍可获得。保留发布引用和对应源码归档，禁止构建时自动改用最新分支 |
| 适配层失配 | 校验 JNI 签名、原生文件打包和服务入口。若原版可用而独立 APK 失败，先对照同一提交的产物与日志 |
| 宿主系统差异 | 逐台记录 Android 构建号、内核版本、页大小、GPU 与可用空间。从原版开始排查。若原版失败，先提交最小复现，不同时修改镜像与引擎 |
| 容器端服务不匹配 | 从[参考镜像设计](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/docs/CUSTOM_ROM.md)提取所需接口。逐项验证服务注册、应用枚举、采样和关闭。优先做单项补丁，必要时再维护配套镜像 |
| 应用身份共享 | 按应用授权适合可信程序的功能测试。若未来要接纳不可信应用，先单独评审隔离方案、权限边界与攻击面，再决定产品范围 |
| 性能和发热 | 分开测试空闲、软件渲染、GPU 渲染、单通道和多通道。先定位耗时及内存峰值，再决定是否引入共享缓冲区 |
| 快照恢复 | 暂缓首版交付。只有恢复后应用仍能访问原数据，且所有失败路径都能回滚，才开放入口 |

### 快照为何需要独立设计

VOS 的[恢复流程](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/app/src/main/java/io/greycode/vos/engine/SnapshotManager.kt#L85-L114)先复制并替换数据目录，再复制归属元数据。[归属表](https://github.com/GreyCodeNetwork/VOS/blob/3f6764548d76dfef9a34e5c3d77a00338718b1ed/third_party/wayondroid/tawcroot/src/owners.c#L193-L214)使用设备号和 inode 查找虚拟 UID、GID。复制后 inode 可能变化，旧归属表因此可能失效。此处为代码审查发现的风险，尚未实机复现。

后续仅在停机状态制作快照。记录相对路径、虚拟属主、权限与硬链接关系，在暂存目录重建归属映射。数据与元数据作为同一版本切换，验证完成前保留旧版本。

用两个不同 UID 的测试应用写入私有文件。在暂存、切换与校验阶段分别模拟空间耗尽和进程终止。恢复后核对文件摘要、归属、应用读写和回滚结果，有一项失败就保持功能关闭。
