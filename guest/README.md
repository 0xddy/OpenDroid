# Guest 容器端组件（HAL 核对、桥接协议与镜像补丁）

本目录记录对基线 Android 13 镜像（Waydroid LineageOS 20 `waydroid_arm64_only` VANILLA + MAINLINE）的实机 VINTF/HAL 核对结果，以及 M3 硬件共享的容器端适配组件。

## 1. 原版镜像 VINTF / HAL 核对结果（2026-12-31 实测）

| 通道 | 镜像内声明 / 组件 | 实测结论 | M3 接入方式 |
| --- | --- | --- | --- |
| **R05 定位** | 无 GNSS HAL 二进制 | `LocationManagerService` 支持 `cmd location providers` 测试提供器 | 宿主 `AndroidLocationSource` + `GuestLocationShellInjector` 实时注入真实坐标与真实精度（无须重建镜像），停用/切后台立即移除 |
| **R06 运动** | VINTF 已声明 `android.hardware.sensors@1.0::ISensors/default`，`/vendor/bin/hw/android.hardware.sensors@1.0-service.waydroid` | 原版服务为桩实现（`dumpsys sensorservice` 返回 `No Sensors on the device`） | 宿主 `AndroidMotionSensorSource` + `SensorsHardwareBroker` 通过 `BridgeWireProtocol v1` 提供 50 Hz 陀螺仪/加速度计流；本目录 `hals/sensors/` 提供可重建的桥接客户端参考源码 |
| **R07 相机** | VINTF 已声明 `android.hardware.camera.provider@2.7::ICameraProvider/external/0`，`cameraserver` 运行但无厂商 Camera HAL 二进制 | `dumpsys media.camera` 返回 `Number of camera devices: 0` | 宿主 `AndroidCamera2Source` + `CameraHardwareBroker` 实现 Camera2 枚举、先关旧镜头再开新镜头、最多 3 帧有界缓冲与 1 s 内释放；能力经 `BridgeWireProtocol v1` 握手，不虚报未验证镜头 |
| **R08 麦克风/音频** | `android.hardware.audio@4.0` + `audio.primary.waydroid.so` + `libasound_module_pcm_pulse.so`（`Built-In Mic` -> `primary input`） | 已对接 `libvine_pulse.so` -> AAudio | 宿主 `AndroidMicrophoneSource` + `AudioHardwareBroker` 校验 `RECORD_AUDIO`、系统静音与真实采集启动状态（避免静默回退误报成功） |

## 2. 硬件通道协议（BridgeWireProtocol v1）

宿主在实例运行时于容器内 `/data/local/tmp/opendroid-hw-bridge.json` 写入回环连接描述（仅含 `version`、`host`、`port`、`instanceId`、`runId`，不含任何隐私数据），停机时删除。控制帧与数据帧采用换行分隔 JSON（上限 64 KB），拒绝未知协议版本与过期 `runId`（返回 `STALE_SESSION`）。

## 3. 目录说明

- `hals/sensors/opendroid_sensors_bridge.cpp` — 容器端 `BridgeWireProtocol v1` 运动传感器 C++ 客户端参考实现（可接入 `android.hardware.sensors@1.0-service` 镜像补丁）
