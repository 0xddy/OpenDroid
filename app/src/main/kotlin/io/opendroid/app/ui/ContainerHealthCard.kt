package io.opendroid.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.instance.health.HealthLevel
import io.opendroid.instance.health.IncidentKind
import io.opendroid.instance.health.IncidentSeverity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ContainerHealthMonitorCard(
    health: ContainerHealthSnapshot,
    incidents: List<ContainerIncident>,
    onProbeNow: () -> Unit,
    onExportReport: () -> Unit,
    onClearIncidents: () -> Unit,
) {
    var expandedIncidentId by remember { mutableStateOf<String?>(null) }
    var showAll by remember { mutableStateOf(false) }

    val (badgeText, badgeColor) = when (health.level) {
        HealthLevel.IDLE -> "未运行" to MaterialTheme.colorScheme.onSurfaceVariant
        HealthLevel.HEALTHY -> "健康" to Color(0xFF2E7D32)
        HealthLevel.WARNING -> "内存偏低/慢响应" to Color(0xFFEF6C00)
        HealthLevel.DEGRADED -> "检测到异常" to MaterialTheme.colorScheme.error
        HealthLevel.UNRESPONSIVE -> "疑似卡死/失联" to MaterialTheme.colorScheme.error
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("容器健康监控与 BUG 采集", style = MaterialTheme.typography.titleMedium)
                Text(
                    badgeText,
                    style = MaterialTheme.typography.labelLarge,
                    color = badgeColor,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                health.statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Live telemetry summary (zero guest agent; collected strictly from host)
            val guestMemText = if (health.guestMemAvailableMb != null) {
                "${health.guestMemAvailableMb} / ${health.guestMemTotalMb ?: "-"} MB"
            } else {
                "-"
            }
            val hostMemText = health.hostMemAvailableMb?.let { "${it} MB" } ?: "-"
            val hbText = when {
                health.consecutiveHeartbeatTimeouts > 0 -> "连续超时 ${health.consecutiveHeartbeatTimeouts} 次"
                health.lastHeartbeatLatencyMs != null -> "${health.lastHeartbeatLatencyMs} ms"
                else -> "-"
            }
            Text(
                "容器可用内存：$guestMemText · 宿主可用：$hostMemText",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "心跳延迟：$hbText · 帧计数：${health.lastFrameCount} · 核心进程在线：${health.criticalServicePids.size} 个",
                style = MaterialTheme.typography.bodySmall,
            )

            if (health.countsByKind.isNotEmpty()) {
                val summaryChips = health.countsByKind.entries
                    .sortedByDescending { it.value }
                    .joinToString(" · ") { "${incidentKindLabel(it.key)} ${it.value}" }
                Text(
                    "累计捕获（${incidents.size}）：$summaryChips",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onProbeNow) {
                    Text("立即体检")
                }
                OutlinedButton(onClick = onExportReport) {
                    Text("导出 BUG 报告")
                }
                if (incidents.isNotEmpty()) {
                    TextButton(onClick = onClearIncidents) {
                        Text("清空", color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            if (incidents.isEmpty()) {
                Text(
                    "暂无 ANR / OOM / Native 崩溃 / Java 崩溃 / 画面卡死记录。运行期间宿主会自动静默监控并落盘保存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                HorizontalDivider()
                val visible = if (showAll) incidents else incidents.take(5)
                val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT) }
                for (inc in visible) {
                    val isExpanded = expandedIncidentId == inc.id
                    val containerColor = when (inc.severity) {
                        IncidentSeverity.CRITICAL -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                        IncidentSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)
                        IncidentSeverity.INFO -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    Card(
                        colors = CardDefaults.cardColors(containerColor = containerColor),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandedIncidentId = if (isExpanded) null else inc.id },
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "[${incidentKindLabel(inc.kind)}] ${inc.title}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    timeFmt.format(Date(inc.timestampMs)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                inc.summary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                "进程：${inc.processName} · 来源：${inc.source}" +
                                    (inc.guestMemAvailableMb?.let { " · 容器可用 ${it}MB" } ?: ""),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (isExpanded && inc.details.isNotBlank()) {
                                Text(
                                    inc.details.take(1800),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            } else if (inc.details.isNotBlank()) {
                                Text(
                                    "点击展开堆栈与现场上下文",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
                if (incidents.size > 5) {
                    TextButton(onClick = { showAll = !showAll }) {
                        Text(if (showAll) "收起列表" else "展开全部 ${incidents.size} 条记录")
                    }
                }
            }
        }
    }
}

internal fun incidentKindLabel(kind: IncidentKind): String = when (kind) {
    IncidentKind.ANR -> "ANR"
    IncidentKind.OOM -> "OOM/低内存"
    IncidentKind.NATIVE_CRASH -> "Native崩溃"
    IncidentKind.JAVA_CRASH -> "Java崩溃"
    IncidentKind.UI_FREEZE -> "画面卡死"
    IncidentKind.SYSTEM_HANG -> "系统假死"
    IncidentKind.BOOT_HANG -> "启动卡死"
    IncidentKind.HAL_CRASH -> "HAL重启"
    IncidentKind.HOST_LOW_MEMORY -> "宿主低内存"
    IncidentKind.PROCESS_EXIT -> "异常退出"
}
