# Wayondroid Fork 补丁索引

本目录仅记录对 Wayondroid Fork (`https://github.com/0xddy/wayondroid`) 所做的最小引擎补丁索引与上游合入状态。构建流程**不会**重复应用已在 Fork 中提交的补丁。

- **上游基线仓库**: `https://github.com/yoro1836/wayondroid`
- **上游基线提交**: `99f64b19a62500f03ee3b82175fe06ebcf54299c`
- **子模块路径**: `third_party/wayondroid/`
- **当前锁定 Fork 提交**: `10fd8b473d0cbbf20bfe3796d1a3a0ed7a9d3185`（分支 `opendroid/rootless-compat`）

| 补丁编号 | 涉及文件 | 目的 | Fork 提交号 | 对应上游基线 | 上游 PR | 移除条件 |
| --- | --- | --- | --- | --- | --- | --- |
| P01 | `tawcroot/src/netemu.c` | 当宿主 `rmem_max`/`wmem_max` 小于容器请求（如默认 `256 KiB` 宿主上 `ueventd` 申请 `16 MiB`）且 `SO_RCVBUFFORCE`/`SO_SNDBUFFORCE` 返回 `EPERM` 时，回退为 `SO_RCVBUF`/`SO_SNDBUF`，避免 `ueventd` 连续退出触发 `init` 致命重启 | `10fd8b4` | `99f64b1` | 待提 | 上游合入同等功能后移除 |
| P02 | `tawcroot/src/syscalls_fs.c` | 在 `--init` 会话中拒绝打开宿主 `/sys/kernel/tracing/trace_marker` 与 `/sys/kernel/debug/tracing/trace_marker`，避免 Android 16 SELinux 允许 `open` 却拒绝 `getattr`（`fstat` 返回 `EACCES`）导致 `zygote64` 在 `FileDescriptorInfo::CreateFromFd` 中止 | `10fd8b4` | `99f64b1` | 待提 | 上游合入同等功能后移除 |
