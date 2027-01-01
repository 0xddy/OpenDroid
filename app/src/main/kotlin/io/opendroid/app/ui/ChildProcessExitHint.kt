package io.opendroid.app.ui

import io.opendroid.app.ProcessLimit

internal fun isEngineExit137(message: String): Boolean =
    "免 Root 引擎异常退出（exit=137）" in message ||
        "exited (137)" in message || "init exited with 137)" in message ||
        message.endsWith("Preparing the rootfs failed: exit 137")

// Exit 137 suggests SIGKILL. Only host logs can identify who sent it.
internal fun childProcessExitHint(
    limit: ProcessLimit,
    manufacturer: String,
    verifiedLimit: Boolean = false,
): String = buildString {
    append("引擎被强制终止，请检查可用内存和后台限制。")
    if (!verifiedLimit && limit != ProcessLimit.UNRESTRICTED) {
        append("若开发者选项中有「停用子进程限制」，可开启后重试。")
    }
    when (manufacturer.trim().lowercase()) {
        "xiaomi", "redmi", "poco" -> append("请检查 OpenDroid 的自启动权限和省电策略，必要时将省电策略设为「无限制」。")
        "oppo", "oneplus", "realme" -> append("请在 OpenDroid 的耗电管理中检查是否允许后台运行和自启动。")
        "vivo", "iqoo" -> append("请检查 OpenDroid 的自启动权限和后台高耗电设置。")
        "huawei", "honor" -> append("请在应用启动管理中检查 OpenDroid 的自启动和后台活动权限。")
        "zte", "nubia", "redmagic", "meizu", "lenovo" -> append("请检查 OpenDroid 在后台的省电限制和自启动权限。")
    }
}
