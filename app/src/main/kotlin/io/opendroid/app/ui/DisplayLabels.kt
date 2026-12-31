package io.opendroid.app.ui

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.image.isValidPageSizeDeclaration
import io.opendroid.instance.BootStage
import io.opendroid.instance.InstanceStatus
import io.opendroid.permission.HardwareSharePolicy
import java.util.Locale

internal fun Long.formatBytes(): String {
    if (this < 1024L) return "$this B"
    val kb = this / 1024.0
    if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb)
    return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
}

internal fun InstanceStatus.statusLabel(): String = when (this) {
    InstanceStatus.STOPPED -> "已停止"
    InstanceStatus.VALIDATING -> "校验中"
    InstanceStatus.UNPACKING -> "解包中"
    InstanceStatus.BOOTING -> "启动中"
    InstanceStatus.RUNNING -> "运行中"
    InstanceStatus.PAUSED -> "已暂停"
    InstanceStatus.STOPPING -> "停止中"
    InstanceStatus.ERROR -> "异常"
    InstanceStatus.INCOMPATIBLE -> "不兼容"
    InstanceStatus.INTERRUPTED -> "已中断"
}

internal fun InstanceStatus.stageTitle(stage: BootStage): String = when {
    this == InstanceStatus.ERROR -> "启动失败"
    this == InstanceStatus.INCOMPATIBLE -> "格式不兼容"
    stage == BootStage.VALIDATING -> "校验镜像"
    stage == BootStage.UNPACKING -> "解包系统"
    stage == BootStage.STARTING -> "启动中"
    stage == BootStage.DESKTOP_READY -> "就绪"
    else -> statusLabel()
}

internal fun HardwareChannelMetrics?.telemetryLabel(enabled: Boolean): String {
    if (!enabled) return "已关闭"
    if (this == null) return "就绪"
    return when {
        deliveredSamples > 0L -> "运行中 · ${deliveredSamples} 帧"
        statusMessage.isNotBlank() -> statusMessage
        else -> "运行中"
    }
}

internal fun HardwareSharePolicy.shareCountLabel(): String? {
    val count = activeChannels().count { it != BridgeChannel.AUDIO_OUTPUT }
    return if (count > 0) "硬件 $count" else null
}

internal fun List<Int>.pageLabel(): String =
    if (isValidPageSizeDeclaration()) sorted().joinToString("·") { "${it / 1024}K" } else "页大小无效"

internal fun List<Int>.pageMismatchLabel(): String = when {
    !isValidPageSizeDeclaration() -> "页大小无效"
    size == 1 -> "仅 ${single() / 1024} KB 页"
    else -> "不兼容"
}
