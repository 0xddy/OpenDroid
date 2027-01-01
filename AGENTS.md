# OpenDroid APK 打包与安装

所有内置和导入的 VROM 都必须使用 Vulkan GPU 渲染。所有构建变体均包含 Gfxstream 和桥接库，不提供实验开关或软件渲染回退。验证时核对实际渲染器和 Probe 的像素读回结果。

每次构建、交付和安装 OpenDroid 宿主 APK 都必须完整内置 Android 13 和 Android 16 的 VROM。调试、界面验证、真机和模拟器使用同一要求。保留 `assets/addons/manifest.json` 和全部离线资源，禁止为加快安装而删除资源、重新签名精简包或用设备已有实例代替内置镜像。

OpenDroid 提供的 VROM 只用纯净系统底包。商店和可选服务随宿主 APK 独立打包，在新建虚拟机的「预载服务」中由用户勾选，默认全部关闭。更换镜像时检查实际分区内容，不向系统镜像写入这些组件，也不因选择服务而替换底包。

安装前对实际要安装的 APK 执行 `python3 -B scripts/verify_bundled_roms.py <APK路径>`，确认两份 VROM 的文件名、API、页大小、字节数和 SHA-256。缺失或损坏时修复镜像来源并重新构建，验证通过后再安装。
