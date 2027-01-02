package io.opendroid.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.opendroid.app.DisplayResolutionPreset
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.engine.api.DeviceProfilePresets
import kotlin.math.roundToInt

@Composable
internal fun CreateBottomBar(
    currentStep: Int,
    busy: Boolean,
    isDownloading: Boolean,
    needsRomDownload: Boolean,
    canSubmitFinal: Boolean,
    canAdvanceStep: Boolean,
    onCancelDownload: () -> Unit,
    onPrevStep: () -> Unit,
    onNextStep: () -> Unit,
    onSubmitStart: () -> Unit,
    onSubmitOnly: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (isDownloading) "下载镜像中…" else "创建虚拟机中…",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                if (isDownloading) {
                    FilledTonalButton(
                        onClick = onCancelDownload,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.dangerContainer,
                            contentColor = semantics.danger,
                        ),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Text("取消", maxLines = 1, softWrap = false)
                    }
                }
            } else if (currentStep < CREATE_STEP_SERVICES) {
                if (currentStep > CREATE_STEP_BASIC) {
                    FilledTonalButton(
                        onClick = onPrevStep,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 18.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Text("上一步", maxLines = 1, softWrap = false)
                    }
                }
                val nextLabel = when (currentStep) {
                    CREATE_STEP_BASIC -> "下一步：选择版本"
                    CREATE_STEP_ANDROID_VERSION -> "下一步：选择 ROM"
                    else -> "下一步 · 预载服务"
                }
                Button(
                    onClick = onNextStep,
                    enabled = canAdvanceStep,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                ) {
                    Text(nextLabel, maxLines = 1, softWrap = false)
                }
            } else {
                FilledTonalButton(
                    onClick = onPrevStep,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = semantics.tonalSurface,
                        contentColor = semantics.onTonalSurface,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    modifier = Modifier.height(44.dp),
                ) {
                    Text("上一步", maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onSubmitStart,
                    enabled = canSubmitFinal,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                ) {
                    Icon(
                        imageVector = if (needsRomDownload) OpenDroidIcons.DownloadCloud else OpenDroidIcons.PowerStart,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (needsRomDownload) "下载并启动" else "创建并启动",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (!needsRomDownload) {
                    FilledTonalButton(
                        onClick = onSubmitOnly,
                        enabled = canSubmitFinal,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Text("仅创建", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RomDownloadProgressCard(
    title: String,
    downloadedBytes: Long,
    totalBytes: Long,
    fraction: Float,
    bytesPerSecond: Long,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "正在下载 $title",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Text(
                    text = "${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0.02f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(50)),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "${downloadedBytes.formatBytes()} / ${totalBytes.formatBytes()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (bytesPerSecond > 0L) {
                    Text(
                        "${bytesPerSecond.formatBytes()}/s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DevicePresetPickerDialog(
    selectedPresetId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ExpressiveBottomSheet(
        title = "机型环境",
        onDismiss = onDismiss,
    ) {
        ExpressiveTileGroup {
            for (preset in DeviceProfilePresets.all) {
                tile {
                    ExpressiveSelectRow(
                        title = preset.label,
                        subtitle = preset.summary,
                        selected = preset.id == selectedPresetId,
                        onClick = { onSelect(preset.id) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpecPickerDialog(
    resolutionId: String,
    ramMb: Int,
    minRamMb: Int,
    hostMaxRamMb: Int,
    onResolutionChange: (String) -> Unit,
    onRamChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val maxRamMb = hostMaxRamMb.coerceAtLeast(minRamMb)
    val clampedRam = ramMb.coerceIn(minRamMb, maxRamMb)
    val presetStops = remember(minRamMb, maxRamMb) {
        buildRamPresetStops(minRamMb, maxRamMb)
    }

    ExpressiveBottomSheet(
        title = "分辨率与内存",
        onDismiss = onDismiss,
        footer = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
            ) { Text("完成") }
        },
    ) {
        ExpressiveSectionHeader("分辨率")
        ExpressiveTileGroup {
            for (opt in DisplayResolutionPreset.entries) {
                tile {
                    ExpressiveSelectRow(
                        title = opt.label,
                        subtitle = when (opt) {
                            DisplayResolutionPreset.AUTO -> "自动匹配当前设备屏幕比例"
                            DisplayResolutionPreset.HD_720 -> "低负载 · 320 DPI"
                            DisplayResolutionPreset.FHD_1080 -> "高清显示 · 420 DPI"
                        },
                        selected = opt.id == resolutionId,
                        onClick = { onResolutionChange(opt.id) },
                    )
                }
            }
        }

        ExpressiveSectionHeader("运行内存")
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "分配大小",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "$clampedRam MB",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Slider(
                    value = clampedRam.toFloat(),
                    onValueChange = { raw ->
                        val snapped = snapRamMb(raw, minRamMb, maxRamMb)
                        onRamChange(snapped)
                    },
                    valueRange = minRamMb.toFloat()..maxRamMb.toFloat(),
                    enabled = maxRamMb > minRamMb,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "$minRamMb MB",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "宿主机上限 $maxRamMb MB",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (presetStops.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        for (stop in presetStops) {
                            val selected = clampedRam == stop
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .clickable { onRamChange(stop) },
                            ) {
                                Text(
                                    text = "${stop}M",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun snapRamMb(raw: Float, minRamMb: Int, maxRamMb: Int): Int {
    if (maxRamMb <= minRamMb) return minRamMb
    if (raw >= maxRamMb - 64f) return maxRamMb
    val step = 128
    val snapped = ((raw / step).roundToInt() * step)
    return snapped.coerceIn(minRamMb, maxRamMb)
}

internal fun buildRamPresetStops(minRamMb: Int, maxRamMb: Int): List<Int> {
    if (maxRamMb <= minRamMb) return listOf(minRamMb)
    val candidates = listOf(1024, 2048, 3072, 4096, 6144, 8192, 12288)
    val stops = candidates.filter { it in minRamMb..maxRamMb }.toMutableList()
    if (stops.isEmpty()) stops.add(minRamMb)
    if (maxRamMb - stops.last() >= 256) {
        stops.add(maxRamMb)
    }
    return stops.distinct()
}
