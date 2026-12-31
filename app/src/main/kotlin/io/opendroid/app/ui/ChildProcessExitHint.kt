package io.opendroid.app.ui

internal fun isEngineExit137(message: String): Boolean =
    "免 Root 引擎异常退出（exit=137）" in message ||
        "exited (137)" in message || "init exited with 137)" in message ||
        message.endsWith("Preparing the rootfs failed: exit 137")

// Exit 137 suggests SIGKILL. Only host logs can identify who sent it.
internal fun childProcessExitHint(sdk: Int, monitor: String?, manufacturer: String): String = buildString {
    append("引擎被强制终止，请检查可用内存和后台限制。")
    if (sdk >= 31 && monitor?.trim()?.lowercase() !in setOf("false", "0")) {
        append("若开发者选项中有「停用子进程限制」，可开启后重试。")
    }
    when (manufacturer.trim().lowercase()) {
        "xiaomi", "redmi", "poco" -> append("请检查 OpenDroid 的自启动和省电策略。")
        "oppo", "oneplus", "realme" -> append("请检查是否允许 OpenDroid 在后台运行。")
    }
}
