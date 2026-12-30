# Guest 容器端组件（HAL、服务与镜像补丁）

本目录用于维护 M3 阶段交付的容器内（Android 13 Guest）适配组件与可重建镜像补丁：

- `hals/location/` — 定位与 GPS HAL 适配层（R05）
- `hals/sensors/` — 陀螺仪与加速度计 Sensors HAL 适配层（R06）
- `hals/camera/` — Camera2 容器端相机 HAL 与服务（R07）
- `patches/` — 镜像补丁及 VINTF 清单补丁脚本

当前 M1 骨架阶段仅保留目录边界与文档说明，首轮容器启动直接使用 Waydroid `waydroid_arm64_only` VANILLA + MAINLINE 基线镜像。
