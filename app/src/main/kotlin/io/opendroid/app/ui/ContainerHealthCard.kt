package io.opendroid.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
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
    val semantics = OpenDroidSemantics.current
    var expandedIncidentId by remember { mutableStateOf<String?>(null) }
    var showAll by remember { mutableStateOf(false) }

    val (statusText, statusDot) = when (health.level) {
        HealthLevel.IDLE -> "未运行" to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        HealthLevel.HEALTHY -> "运行健康" to semantics.runningDot
        HealthLevel.WARNING -> "负载偏高" to semantics.warning
        HealthLevel.DEGRADED -> "存在异常" to semantics.danger
        HealthLevel.UNRESPONSIVE -> "疑似卡死" to semantics.danger
    }

    val guestMem = health.guestMemAvailableMb?.let { mb ->
        if (mb >= 1024L) String.format(Locale.ROOT, "%.1f GB", mb / 1024.0) else "$mb MB"
    } ?: "—"
    val hbText = when {
        health.consecutiveHeartbeatTimeouts > 0 -> "超时 ×${health.consecutiveHeartbeatTimeouts}"
        health.lastHeartbeatLatencyMs != null -> "${health.lastHeartbeatLatencyMs} ms"
        else -> "—"
    }
    val procText = if (health.criticalServicePids.isNotEmpty()) "${health.criticalServicePids.size} / 7" else "—"
    val framesText = if (health.lastFrameCount > 0L) health.lastFrameCount.toString() else "—"

    // 24dp MD3 Expressive Telemetry Card with 2x2 metric grid
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusDot),
                    )
                    Text(statusText, style = MaterialTheme.typography.titleSmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(
                        onClick = onProbeNow,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(OpenDroidIcons.HealthPulse, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("体检", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                    }
                    TextButton(
                        onClick = onExportReport,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(OpenDroidIcons.ExportReport, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导出", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetricCell("容器内存", guestMem, Modifier.weight(1f))
                    MetricCell("心跳延迟", hbText, Modifier.weight(1f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetricCell("核心进程", procText, Modifier.weight(1f))
                    MetricCell("渲染帧数", framesText, Modifier.weight(1f))
                }
            }
        }
    }

    // Segmented Incident Log
    ExpressiveSectionHeader(
        title = "异常记录 (${incidents.size})",
        actionLabel = if (incidents.isNotEmpty()) "清空" else null,
        onAction = if (incidents.isNotEmpty()) onClearIncidents else null,
    )
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.ROOT) }
    ExpressiveTileGroup {
        if (incidents.isEmpty()) {
            tile {
                Text(
                    "无异常记录",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 20.dp),
                )
            }
        } else {
            val visible = if (showAll) incidents else incidents.take(5)
            for (inc in visible) {
                tile {
                    val isExpanded = expandedIncidentId == inc.id
                    val (badgeColor, badgeBg) = when (inc.severity) {
                        IncidentSeverity.CRITICAL -> semantics.danger to semantics.dangerContainer
                        IncidentSeverity.WARNING -> semantics.warning to semantics.warningContainer
                        IncidentSeverity.INFO -> MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandedIncidentId = if (isExpanded) null else inc.id }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(shape = RoundedCornerShape(50), color = badgeBg) {
                                Text(
                                    text = incidentKindLabel(inc.kind),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = badgeColor,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = inc.processName,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = timeFmt.format(Date(inc.timestampMs)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        Text(
                            text = inc.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (isExpanded) 8 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isExpanded && inc.details.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = inc.details.take(1800),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (incidents.size > 5) {
                tile {
                    TextButton(
                        onClick = { showAll = !showAll },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (showAll) "收起" else "展开全部 ${incidents.size} 条")
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

internal fun incidentKindLabel(kind: IncidentKind): String = when (kind) {
    IncidentKind.ANR -> "ANR"
    IncidentKind.OOM -> "OOM"
    IncidentKind.NATIVE_CRASH -> "Native"
    IncidentKind.JAVA_CRASH -> "Crash"
    IncidentKind.SYSTEM_WARNING -> "告警"
    IncidentKind.UI_FREEZE -> "卡死"
    IncidentKind.SYSTEM_HANG -> "假死"
    IncidentKind.BOOT_HANG -> "启动超时"
    IncidentKind.HAL_CRASH -> "HAL"
    IncidentKind.HOST_LOW_MEMORY -> "宿主低内存"
    IncidentKind.PROCESS_EXIT -> "退出"
}
