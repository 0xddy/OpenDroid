package io.opendroid.app.ui

import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfileMode
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import java.io.File

@Composable
internal fun SystemAndEnvTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: InstanceState,
    resolvedEnv: ResolvedDeviceEnvironment,
    hasGmsInRootfs: Boolean,
    onShowEnvEditor: () -> Unit,
    onRegisterGoogle: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onDelete: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val addons = state.systemAddons
    val apiLevel = state.metadata?.apiLevel
    val bundledGms = apiLevel?.let { vm.bundledAddons.gappsFor(it) }
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val hasLocalGms = localGapps.any { it.summary.valid && it.summary.apiLevel == apiLevel }
    val gmsAvailable = hasGmsInRootfs || bundledGms != null || hasLocalGms || addons.gappsArchivePath.isNotBlank()

    val media by vm.mediaStatus.collectAsStateWithLifecycle()
    media?.takeIf { state.bootCompleted && it.instanceId == instanceId && it.runId == state.activeRunId }?.let {
        val renderer = it.renderer?.substringBefore(", OpenGL ES") ?: "未获取渲染器信息"
        val buffers = when (it.gpuDataBuffer) {
            false -> "宿主不支持直接共享 GPU 数据缓冲区"
            true -> "宿主支持 GPU 数据缓冲区"
            null -> "未确认宿主 GPU 缓冲区支持"
        }
        val heap = when (it.systemHeap) {
            true -> "DMA-BUF 系统堆可用"
            false -> "无法使用 DMA-BUF 系统堆，部分视频可能无法播放"
            null -> "未获取 DMA-BUF 状态"
        }
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("图形与媒体", style = MaterialTheme.typography.titleSmall)
                Text(renderer, style = MaterialTheme.typography.bodyMedium)
                Text(buffers, style = MaterialTheme.typography.bodySmall)
                Text(heap, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (state.containerRootPendingRestart || state.environmentProfilePendingRestart || state.systemAddonsPendingRestart) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = semantics.warningContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "配置变更，重启后生效",
                    style = MaterialTheme.typography.bodySmall,
                    color = semantics.onWarningContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRestart) {
                    Text("立即重启", maxLines = 1, softWrap = false)
                }
            }
        }
    }

    ExpressiveSectionHeader("系统")
    ExpressiveTileGroup {
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.RootHash,
                title = "Root (su)",
                subtitle = "仅限本虚拟机",
                checked = state.containerRootEnabled,
                enabled = state.status != InstanceStatus.INCOMPATIBLE,
                onCheckedChange = { vm.setContainerRoot(instanceId, it) },
            )
        }
        tile {
            val lspSub = if (vm.bundledAddons.lsposedBundled) {
                "${vm.bundledAddons.lsposedVersion} · Xposed 模块"
            } else {
                "当前版本不可用"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.LSPosedHook,
                title = "LSPosed",
                subtitle = lspSub,
                checked = addons.lsposedEnabled && vm.bundledAddons.lsposedBundled,
                enabled = state.status != InstanceStatus.INCOMPATIBLE && vm.bundledAddons.lsposedBundled,
                onCheckedChange = { vm.updateSystemAddons(instanceId, addons.copy(lsposedEnabled = it)) },
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.GooglePlay,
                title = "Google 服务",
                subtitle = if (gmsAvailable) "Play 商店、Play 服务和服务框架" else "请在「资源」页导入匹配版本的 Google 服务包",
                checked = addons.googleServicesEnabled,
                enabled = state.status != InstanceStatus.INCOMPATIBLE && (gmsAvailable || addons.googleServicesEnabled),
                onCheckedChange = { enabled ->
                    if (enabled) {
                        vm.enableGoogleServicesSmart(instanceId)
                    } else {
                        vm.updateSystemAddons(instanceId, addons.copy(googleServicesEnabled = false))
                    }
                },
            )
        }
        if (addons.googleServicesEnabled) {
            tile {
                ExpressiveActionRow(
                    icon = OpenDroidIcons.DeviceCertify,
                    title = "Google 设备认证",
                    subtitle = "复制 GSF ID 并注册",
                    onClick = onRegisterGoogle,
                )
            }
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.ScreenOffKeepAlive,
                title = "熄屏运行",
                subtitle = "后台挂机 · 增加耗电",
                checked = addons.keepAliveScreenOff,
                onCheckedChange = { vm.updateSystemAddons(instanceId, addons.copy(keepAliveScreenOff = it)) },
            )
        }
    }

    if (state.activeRootGrants.isNotEmpty()) {
        ExpressiveSectionHeader("已授 Root 应用")
        ExpressiveTileGroup {
            for (grant in state.activeRootGrants) {
                tile {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(grant.packageName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("UID ${grant.containerUid}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { vm.revokeRootGrant(instanceId, grant) }) {
                            Text("撤销", color = semantics.danger)
                        }
                    }
                }
            }
        }
    }

    val presetLabel = DeviceProfilePresets.all
        .firstOrNull { it.id == state.environmentProfile.presetId }
        ?.label
        ?: if (state.environmentProfile.mode == DeviceProfileMode.MIRROR_HOST) "与宿主一致" else "自定义"

    val meta = state.metadata
    val deviceSummary = buildList {
        add("${resolvedEnv.brand} ${resolvedEnv.model}".trim())
        if (meta != null) {
            add("${meta.displayWidth}×${meta.displayHeight}")
            add("${meta.ramMb} MB")
        }
    }.joinToString(" · ")

    ExpressiveSectionHeader("设备")
    ExpressiveTileGroup {
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.DeviceIdentity,
                title = "机型环境",
                subtitle = deviceSummary,
                trailingText = presetLabel,
                onClick = onShowEnvEditor,
            )
        }
        if (state.environmentProfile.mode != DeviceProfileMode.MIRROR_HOST) {
            tile {
                ExpressiveActionRow(
                    icon = OpenDroidIcons.RestartVm,
                    title = "恢复默认机型",
                    subtitle = "与宿主一致",
                    onClick = {
                        vm.updateEnvironmentProfile(
                            instanceId,
                            DeviceEnvironmentProfile(
                                mode = DeviceProfileMode.MIRROR_HOST,
                                presetId = DeviceEnvironmentProfile.PRESET_HOST,
                                mirrorHostBattery = state.environmentProfile.mirrorHostBattery,
                                mirrorHostVibrator = state.environmentProfile.mirrorHostVibrator,
                            ),
                        )
                    },
                )
            }
        }
    }

    ExpressiveSectionHeader("实例")
    ExpressiveTileGroup {
        if (state.isActive) {
            tile {
                ExpressiveActionRow(
                    icon = OpenDroidIcons.RestartVm,
                    title = "重启虚拟机",
                    onClick = onRestart,
                )
            }
            tile {
                ExpressiveActionRow(
                    icon = OpenDroidIcons.PowerStop,
                    title = "停止虚拟机",
                    danger = true,
                    onClick = onStop,
                )
            }
        } else if (state.status != InstanceStatus.STOPPING) {
            tile {
                ExpressiveActionRow(
                    icon = OpenDroidIcons.TrashDelete,
                    title = "删除虚拟机",
                    danger = true,
                    onClick = onDelete,
                )
            }
        }
    }
}

@Composable
internal fun AppsManagementTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: InstanceState,
    localApks: List<File>,
    isInstallingApk: Boolean,
    onPickApk: () -> Unit,
    onShowPresetPicker: () -> Unit,
    onOpenDisplay: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val ready = state.isActive && state.bootCompleted

    ExpressiveSectionHeader("推荐应用")
    ExpressiveTileGroup {
        if (vm.bundledAddons.auroraStoreBundled) {
            tile {
                val auroraUri = vm.bundledAddons.auroraStoreAssetUri
                val alreadyQueued = auroraUri in state.systemAddons.autoInstallApkPaths
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        imageVector = OpenDroidIcons.GooglePlay,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Aurora Store", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "免登录开源应用市场 · v${vm.bundledAddons.auroraStoreVersion}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            if (ready) {
                                vm.installBundledAuroraStore(instanceId, launchAfterInstall = true) { onOpenDisplay() }
                            } else if (!alreadyQueued) {
                                vm.updateSystemAddons(
                                    instanceId,
                                    state.systemAddons.copy(autoInstallApkPaths = state.systemAddons.autoInstallApkPaths + auroraUri),
                                )
                            } else {
                                vm.showBanner("已加入开机自动预装，启动后自动安装")
                            }
                        },
                        enabled = !isInstallingApk,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        val btnLabel = when {
                            ready -> "安装"
                            alreadyQueued -> "已预装"
                            else -> "加入预装"
                        }
                        Text(btnLabel, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }

    ExpressiveSectionHeader("安装")
    ExpressiveTileGroup {
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.InstallApk,
                title = if (isInstallingApk) "安装中…" else "安装本地 APK",
                subtitle = if (ready) "" else "需先启动虚拟机",
                enabled = ready && !isInstallingApk,
                onClick = onPickApk,
            )
        }
        tile {
            val count = state.systemAddons.autoInstallApkPaths.size
            ExpressiveActionRow(
                icon = OpenDroidIcons.AutoInstallApps,
                title = "开机自动预装",
                trailingText = if (count == 0) "未选" else "已选 $count 项",
                onClick = onShowPresetPicker,
            )
        }
    }

    if (localApks.isNotEmpty() && ready) {
        ExpressiveSectionHeader("本地预装库")
        ExpressiveTileGroup {
            for (apk in localApks) {
                tile {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(apk.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(apk.length().formatBytes(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(
                            onClick = { vm.installLocalApk(instanceId, apk, launchAfterInstall = true) { onOpenDisplay() } },
                            enabled = !isInstallingApk,
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = semantics.tonalSurface,
                                contentColor = semantics.onTonalSurface,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text("安装", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }

    ExpressiveSectionHeader(
        title = "已安装 (${state.installedApps.size})",
        actionLabel = if (ready) "刷新" else null,
        onAction = if (ready) ({ vm.refreshInstalledApps(instanceId) }) else null,
    )
    ExpressiveTileGroup {
        if (!ready) {
            tile {
                Text(
                    "启动后显示",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 20.dp),
                )
            }
        } else if (state.installedApps.isEmpty()) {
            tile {
                Text(
                    "暂无第三方应用",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 20.dp),
                )
            }
        } else {
            for (appInfo in state.installedApps) {
                tile {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(appInfo.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                appInfo.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        FilledTonalButton(
                            onClick = { vm.launchGuestApp(instanceId, appInfo.packageName) { onOpenDisplay() } },
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = semantics.tonalSurface,
                                contentColor = semantics.onTonalSurface,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Icon(OpenDroidIcons.OpenApp, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("打开", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HardwareShareTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: InstanceState,
    hostSensorCount: Int,
    hwMetrics: Map<BridgeChannel, HardwareChannelMetrics>,
    onRequestPermission: (BridgeChannel, Array<String>) -> Unit,
) {
    val semantics = OpenDroidSemantics.current

    if (state.hardwarePausedForBackground) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = semantics.warningContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "后台已暂停硬件桥接",
                    style = MaterialTheme.typography.bodySmall,
                    color = semantics.onWarningContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.resumeHardwareAfterForeground(instanceId) }) { Text("恢复") }
                TextButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) { Text("关闭") }
            }
        }
    }

    ExpressiveSectionHeader("硬件桥接")
    ExpressiveTileGroup {
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.BridgeLocation,
                title = "定位",
                subtitle = hwMetrics[BridgeChannel.LOCATION].telemetryLabel(state.hardwareShares.location),
                checked = state.hardwareShares.location,
                onCheckedChange = { enabled ->
                    if (enabled && !vm.hasAnyLocationPermission()) {
                        onRequestPermission(
                            BridgeChannel.LOCATION,
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        )
                    } else {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(location = enabled))
                    }
                },
            )
        }
        tile {
            val sensorSub = if (state.hardwareShares.motionSensors) {
                val m = hwMetrics[BridgeChannel.MOTION_SENSORS]
                if (m != null && m.deliveredSamples > 0L) "$hostSensorCount 项 · ${m.deliveredSamples} 帧" else "$hostSensorCount 项已桥接"
            } else {
                "已关闭"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.BridgeSensors,
                title = "传感器",
                subtitle = sensorSub,
                checked = state.hardwareShares.motionSensors,
                onCheckedChange = { enabled ->
                    vm.updateHardwareShares(instanceId, state.hardwareShares.copy(motionSensors = enabled))
                },
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.BridgeCamera,
                title = "相机",
                subtitle = hwMetrics[BridgeChannel.CAMERA].telemetryLabel(state.hardwareShares.camera),
                checked = state.hardwareShares.camera,
                onCheckedChange = { enabled ->
                    if (enabled && !vm.hasPermissions(arrayOf(Manifest.permission.CAMERA))) {
                        onRequestPermission(BridgeChannel.CAMERA, arrayOf(Manifest.permission.CAMERA))
                    } else {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(camera = enabled))
                    }
                },
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.BridgeMic,
                title = "麦克风",
                subtitle = hwMetrics[BridgeChannel.AUDIO_INPUT].telemetryLabel(state.hardwareShares.microphone),
                checked = state.hardwareShares.microphone,
                onCheckedChange = { enabled ->
                    if (enabled && !vm.hasPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))) {
                        onRequestPermission(BridgeChannel.AUDIO_INPUT, arrayOf(Manifest.permission.RECORD_AUDIO))
                    } else {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(microphone = enabled))
                    }
                },
            )
        }
    }

    val anyActive = state.hardwareShares.location ||
        state.hardwareShares.motionSensors ||
        state.hardwareShares.camera ||
        state.hardwareShares.microphone

    if (anyActive) {
        FilledTonalButton(
            onClick = { vm.revokeAllHardwareShares(instanceId) },
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = semantics.dangerContainer,
                contentColor = semantics.danger,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp),
        ) {
            Text("全部关闭", maxLines = 1, softWrap = false)
        }
    }
}

@Composable
internal fun MonitoringAndDiagTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    health: ContainerHealthSnapshot,
    incidents: List<ContainerIncident>,
    onExportBugReport: () -> Unit,
    onOpenSanitized: () -> Unit,
    onOpenRawLog: () -> Unit,
) {
    ContainerHealthMonitorCard(
        health = health,
        incidents = incidents,
        onProbeNow = { vm.probeHealthNow(instanceId) },
        onExportReport = onExportBugReport,
        onClearIncidents = { vm.clearIncidents(instanceId) },
    )

    ExpressiveSectionHeader("诊断")
    ExpressiveTileGroup {
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.DiagnosticDoc,
                title = "脱敏诊断报告",
                onClick = onOpenSanitized,
            )
        }
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.RawLogTerminal,
                title = "原始日志",
                onClick = onOpenRawLog,
            )
        }
    }
}
