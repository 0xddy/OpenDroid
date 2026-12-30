package io.opendroid.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.instance.BootStage
import io.opendroid.instance.InstanceStatus
import io.opendroid.permission.HardwareSharePolicy
import java.util.Locale

@Composable
internal fun BannerMessageCard(
    message: String,
    onDismiss: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    }
}

@Composable
internal fun ShareToggleRow(
    label: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb)
    return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
}

internal fun statusLabel(status: InstanceStatus): String = when (status) {
    InstanceStatus.STOPPED -> "已停止"
    InstanceStatus.VALIDATING -> "校验中"
    InstanceStatus.UNPACKING -> "解包中"
    InstanceStatus.BOOTING -> "启动中"
    InstanceStatus.RUNNING -> "运行中"
    InstanceStatus.PAUSED -> "已暂停"
    InstanceStatus.STOPPING -> "停止中"
    InstanceStatus.ERROR -> "错误"
    InstanceStatus.INCOMPATIBLE -> "格式不兼容"
    InstanceStatus.INTERRUPTED -> "上次运行中断"
}

internal fun stageTitle(status: InstanceStatus, stage: BootStage): String = when {
    status == InstanceStatus.ERROR -> "容器启动或运行失败"
    status == InstanceStatus.INCOMPATIBLE -> "实例格式不兼容（原数据已保留）"
    stage == BootStage.VALIDATING -> "1/4 · 校验镜像"
    stage == BootStage.UNPACKING -> "2/4 · 解包根文件系统"
    stage == BootStage.STARTING -> "3/4 · 启动 Android 13 系统服务"
    stage == BootStage.DESKTOP_READY -> "4/4 · 桌面已就绪"
    else -> statusLabel(status)
}

internal fun formatChannelTelemetry(metrics: HardwareChannelMetrics?): String {
    if (metrics == null) return "未开启"
    val parts = mutableListOf(metrics.statusMessage)
    if (metrics.deliveredSamples > 0L || metrics.droppedSamples > 0L) {
        parts.add("已交付 ${metrics.deliveredSamples} / 丢弃 ${metrics.droppedSamples}")
    }
    if (metrics.maxReleaseDurationMs > 0L) {
        parts.add("最大释放 ${metrics.maxReleaseDurationMs} ms")
    }
    return parts.joinToString(" · ")
}

internal fun shareSummary(policy: HardwareSharePolicy): String {
    val active = policy.activeChannels()
    if (active.isEmpty()) return "全部关闭"
    val names = active.mapNotNull { ch ->
        when (ch) {
            BridgeChannel.LOCATION -> "定位"
            BridgeChannel.MOTION_SENSORS -> "运动"
            BridgeChannel.CAMERA -> "相机"
            BridgeChannel.AUDIO_INPUT -> "麦克风"
            BridgeChannel.AUDIO_OUTPUT -> null
        }
    }
    return names.joinToString("/")
}
