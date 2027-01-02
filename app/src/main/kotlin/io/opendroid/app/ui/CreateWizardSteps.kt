package io.opendroid.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.opendroid.app.AndroidVersionChoice
import io.opendroid.app.BuiltInRomStatus
import io.opendroid.app.DisplayResolutionPreset
import io.opendroid.app.LocalVromEntry
import io.opendroid.app.SelectedRomSource
import io.opendroid.app.VromPreviewState
import io.opendroid.app.supportsPageSize
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.runtime.BundledAddonsInfo
import io.opendroid.runtime.BundledRomInfo

@Composable
internal fun WizardStepIndicator(
    currentStep: Int,
    onSelectStep: (Int) -> Unit,
) {
    val labels = listOf("1 配置", "2 版本", "3 ROM", "4 预载服务")
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        labels.forEachIndexed { idx, label ->
            val active = idx == currentStep
            val completed = idx < currentStep
            val containerColor = when {
                active -> MaterialTheme.colorScheme.primaryContainer
                completed -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> MaterialTheme.colorScheme.surfaceContainer
            }
            val textColor = when {
                active -> MaterialTheme.colorScheme.onPrimaryContainer
                completed -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = containerColor,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = completed) { onSelectStep(idx) },
            ) {
                Box(
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (completed) "✓ ${label.substringAfter(' ')}" else label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (active || completed) FontWeight.SemiBold else FontWeight.Medium,
                        color = textColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun StepBasicConfig(
    instanceName: String,
    presetLabel: String,
    resolution: DisplayResolutionPreset,
    ramMb: Int,
    onNameChange: (String) -> Unit,
    onEditPreset: () -> Unit,
    onEditSpec: () -> Unit,
) {
    ExpressiveSectionHeader("基本配置")
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "虚拟机名称",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = instanceName,
                onValueChange = onNameChange,
                singleLine = true,
                placeholder = { Text("输入名称") },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    ExpressiveTileGroup {
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.DeviceIdentity,
                title = "机型环境",
                trailingText = presetLabel,
                onClick = onEditPreset,
            )
        }
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.DisplaySpec,
                title = "分辨率与内存",
                trailingText = "${resolution.label} · $ramMb MB",
                onClick = onEditSpec,
            )
        }
    }
}

@Composable
internal fun StepAndroidVersion(
    versionChoices: List<AndroidVersionChoice>,
    selectedApiLevel: Int,
    hostPageSize: Int,
    onSelectVersion: (AndroidVersionChoice) -> Unit,
) {
    ExpressiveSectionHeader("选择安卓版本")
    ExpressiveTileGroup {
        for (choice in versionChoices) {
            tile {
                AndroidVersionRow(
                    choice = choice,
                    hostPageSize = hostPageSize,
                    selected = choice.apiLevel == selectedApiLevel,
                    onClick = { onSelectVersion(choice) },
                )
            }
        }
    }
}

@Composable
internal fun StepRomSelection(
    versionChoice: AndroidVersionChoice,
    hostPageSize: Int,
    selectedSource: SelectedRomSource?,
    vromPreview: VromPreviewState?,
    compatOk: Boolean,
    busy: Boolean,
    onSelectBundled: (BundledRomInfo) -> Unit,
    onSelectLocal: (LocalVromEntry) -> Unit,
    onSelectBuiltIn: (BuiltInRomStatus) -> Unit,
    onPickLocalVrom: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current

    ExpressiveSectionHeader("选择 ROM · Android ${versionChoice.androidVersion}")
    ExpressiveTileGroup {
        for (rom in versionChoice.bundledRoms) {
            tile {
                val compatible = rom.supportsPageSize(hostPageSize)
                val selected = (selectedSource as? SelectedRomSource.BundledAsset)?.rom?.id == rom.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (compatible) 1f else 0.6f)
                        .clickable(enabled = compatible) { onSelectBundled(rom) }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = OpenDroidIcons.RomDisc,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            text = rom.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "纯净版 · ${rom.sizeBytes.formatBytes()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (compatible) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = if (compatible) "已就绪" else rom.pageSizes.pageMismatchLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (compatible) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    ExpressiveCheckCircle(selected = selected)
                }
            }
        }

        for (entry in versionChoice.readyLocalRoms) {
            tile {
                val compatible = entry.supportsPageSize(hostPageSize)
                val selected = (selectedSource as? SelectedRomSource.LocalFile)?.entry == entry
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (compatible) 1f else 0.6f)
                        .clickable(enabled = compatible) { onSelectLocal(entry) }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = OpenDroidIcons.RomDisc,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        val vromTitle = entry.file.nameWithoutExtension
                        val localSubtitle = if (entry.displayName != vromTitle) {
                            "${entry.displayName} · ${entry.file.length().formatBytes()}"
                        } else {
                            entry.file.length().formatBytes()
                        }
                        Text(
                            text = vromTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = localSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (compatible) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = if (compatible) "已就绪" else entry.pageSizes.pageMismatchLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (compatible) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    ExpressiveCheckCircle(selected = selected)
                }
            }
        }

        for (entry in versionChoice.builtInRoms) {
            tile {
                val compatible = entry.supportsPageSize(hostPageSize)
                val selected = (selectedSource as? SelectedRomSource.BuiltInCatalogRom)?.status == entry
                BuiltInRomTile(
                    entry = entry,
                    compatible = compatible,
                    selected = selected,
                    onClick = { onSelectBuiltIn(entry) },
                )
            }
        }

        tile {
            val validPicked = (selectedSource as? SelectedRomSource.PickedPreview)?.preview
            ExpressiveActionRow(
                icon = OpenDroidIcons.LocalFile,
                title = "从本地选择 .vrom",
                subtitle = validPicked?.inspection?.fileName
                    ?: "导入 Android ${versionChoice.androidVersion} 镜像",
                enabled = compatOk && !busy,
                onClick = onPickLocalVrom,
            )
        }
    }

    if (vromPreview != null) {
        CompactLocalPreviewStatus(preview = vromPreview)
    }
}

@Composable
internal fun StepInitialServices(
    apiLevel: Int,
    romIncludesGms: Boolean,
    bundledAddons: BundledAddonsInfo,
    hasLocalGapps: Boolean,
    gmsEnabled: Boolean,
    rootEnabled: Boolean,
    lsposedEnabled: Boolean,
    auroraStoreEnabled: Boolean,
    screenOffEnabled: Boolean,
    onGmsChange: (Boolean) -> Unit,
    onRootChange: (Boolean) -> Unit,
    onLsposedChange: (Boolean) -> Unit,
    onAuroraChange: (Boolean) -> Unit,
    onScreenOffChange: (Boolean) -> Unit,
) {
    val bundledGms = bundledAddons.gappsFor(apiLevel)
    val gmsAvailable = romIncludesGms || bundledGms != null || hasLocalGapps

    ExpressiveSectionHeader("预载服务")
    Text(
        text = if (romIncludesGms) {
            "导入的镜像自带 Google 服务。其他选项仅应用到本虚拟机。"
        } else {
            "默认全部关闭。只为本虚拟机添加选中的服务。"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ExpressiveTileGroup {
        tile {
            val gmsSub = when {
                romIncludesGms -> "外部镜像自带"
                bundledGms != null -> "Play 商店、Play 服务和服务框架"
                hasLocalGapps -> "使用本地 GApps 包"
                else -> "需导入 API $apiLevel 本地 GApps 包"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.GooglePlay,
                title = "Google Play 商店与服务",
                subtitle = gmsSub,
                checked = gmsEnabled && gmsAvailable,
                enabled = gmsAvailable,
                onCheckedChange = onGmsChange,
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.RootHash,
                title = "Root (su)",
                subtitle = "仅限本虚拟机",
                checked = rootEnabled,
                onCheckedChange = onRootChange,
            )
        }
        tile {
            val lspSub = if (bundledAddons.lsposedBundled) {
                "${bundledAddons.lsposedVersion} · Xposed 模块"
            } else {
                "当前版本不可用"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.LSPosedHook,
                title = "LSPosed",
                subtitle = lspSub,
                checked = lsposedEnabled && bundledAddons.lsposedBundled,
                enabled = bundledAddons.lsposedBundled,
                onCheckedChange = onLsposedChange,
            )
        }
        tile {
            val auroraSub = if (bundledAddons.auroraStoreBundled) {
                "免登录开源应用市场"
            } else {
                "当前版本不可用"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.InstallApk,
                title = "Aurora Store",
                subtitle = auroraSub,
                checked = auroraStoreEnabled && bundledAddons.auroraStoreBundled,
                enabled = bundledAddons.auroraStoreBundled,
                onCheckedChange = onAuroraChange,
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.ScreenOffKeepAlive,
                title = "熄屏运行",
                subtitle = "后台挂机 · 增加耗电",
                checked = screenOffEnabled,
                onCheckedChange = onScreenOffChange,
            )
        }
    }
}

@Composable
private fun AndroidVersionRow(
    choice: AndroidVersionChoice,
    hostPageSize: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val compatible = choice.isCompatibleWithHost(hostPageSize)
    val readyBundledCount = choice.bundledRoms.count { it.supportsPageSize(hostPageSize) }
    val readyLocalCount = choice.readyLocalRoms.count { it.supportsPageSize(hostPageSize) }
    val readyBuiltInCount = choice.builtInRoms.count { it.isReadyLocally && it.supportsPageSize(hostPageSize) }
    val statusText = when {
        !compatible -> "仅 4 KB 页"
        readyBundledCount > 0 || readyLocalCount > 0 || readyBuiltInCount > 0 -> "已就绪"
        choice.builtInRoms.any { it.supportsPageSize(hostPageSize) } -> "可下载"
        else -> "本地导入"
    }
    val isReady = compatible && (readyBundledCount > 0 || readyLocalCount > 0 || readyBuiltInCount > 0)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (compatible) 1f else 0.58f)
            .clickable(enabled = compatible, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = OpenDroidIcons.AndroidVersion,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = choice.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = choice.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = if (isReady) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = if (isReady) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        ExpressiveCheckCircle(selected = selected)
    }
}

@Composable
private fun BuiltInRomTile(
    entry: BuiltInRomStatus,
    compatible: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (compatible) 1f else 0.65f)
            .clickable(enabled = compatible, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = OpenDroidIcons.RomDisc,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = entry.spec.fileName.removeSuffix(".vrom"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = entry.spec.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = if (compatible && entry.isReadyLocally) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = when {
                    !compatible -> entry.spec.pageSizes.pageMismatchLabel()
                    entry.isReadyLocally -> "已就绪"
                    else -> entry.spec.expectedBytes.formatBytes()
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (compatible && entry.isReadyLocally) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        ExpressiveCheckCircle(selected = selected)
    }
}

@Composable
private fun CompactLocalPreviewStatus(preview: VromPreviewState) {
    val semantics = OpenDroidSemantics.current
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = when (preview) {
            is VromPreviewState.Invalid -> semantics.dangerContainer
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (preview) {
                is VromPreviewState.Inspecting -> {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        text = "正在校验 ${preview.displayLabel}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                is VromPreviewState.Valid -> {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${preview.inspection.fileName.removeSuffix(".vrom")} · 校验通过",
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.running,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Android ${preview.inspection.manifest.androidVersion} · ${preview.inspection.fileSizeBytes.formatBytes()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                is VromPreviewState.Invalid -> {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${preview.displayLabel} 校验失败",
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.danger,
                        )
                        Text(
                            text = preview.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = semantics.danger,
                        )
                    }
                }
            }
        }
    }
}
