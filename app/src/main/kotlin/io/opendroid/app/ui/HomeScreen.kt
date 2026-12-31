package io.opendroid.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.VromPreviewState
import io.opendroid.app.ui.theme.OpenDroidColors
import io.opendroid.instance.DeviceProfileMode
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.health.HealthLevel
import io.opendroid.runtime.HostCompatibilityReport

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    vm: OpenDroidViewModel,
    onOpenDetail: (instanceId: String, initialTab: Int) -> Unit,
    onOpenDisplay: (String) -> Unit,
    onOpenResources: () -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val instances by vm.instances.collectAsStateWithLifecycle()
    val localVroms by vm.localVroms.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.inspectDocumentUri(uri)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column {
                        Text("OpenDroid", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "免 Root 本地 Android 虚拟机",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.refreshEnvironment() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "刷新环境")
                    }
                    FilledTonalButton(
                        onClick = { pickVrom.launch(arrayOf("*/*")) },
                        enabled = compat.isCompatible,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.padding(end = 10.dp),
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("新建", style = MaterialTheme.typography.labelLarge)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!banner.isNullOrBlank()) {
                BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
            }

            HostStatusRibbon(compat = compat, engineCommitShort = vm.capabilities.engineCommitShort)

            vromPreview?.let { preview ->
                VromPreviewCard(
                    preview = preview,
                    onConfirmCreate = { autoStart ->
                        vm.confirmPendingVromImport(autoStart = autoStart) { newId ->
                            if (autoStart) onOpenDisplay(newId) else onOpenDetail(newId, 0)
                        }
                    },
                    onReselect = {
                        vm.cancelVromPreview()
                        pickVrom.launch(arrayOf("*/*"))
                    },
                    onDismiss = { vm.cancelVromPreview() },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "我的虚拟机（${instances.size}）",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (localVroms.isNotEmpty()) {
                    TextButton(onClick = onOpenResources) {
                        Text("本地镜像 ${localVroms.size} 个")
                    }
                }
            }

            if (instances.isEmpty()) {
                EmptyInstancesCard(
                    compatOk = compat.isCompatible,
                    localVromCount = localVroms.size,
                    onPickVrom = { pickVrom.launch(arrayOf("*/*")) },
                    onOpenResources = onOpenResources,
                )
            } else {
                for (inst in instances) {
                    val health by remember(inst.instanceId) { vm.observeHealth(inst.instanceId) }.collectAsStateWithLifecycle()
                    InstanceDashboardCard(
                        state = inst,
                        healthLevel = health.level,
                        incidentCount = health.totalIncidentCount,
                        hasGmsPresent = remember(inst.instanceId, inst.systemAddons) { vm.hasGmsPresent(inst.instanceId) },
                        onStart = {
                            vm.startInstance(inst.instanceId)
                            onOpenDisplay(inst.instanceId)
                        },
                        onEnterDisplay = { onOpenDisplay(inst.instanceId) },
                        onStop = { vm.stopInstance(inst.instanceId) },
                        onOpenDetail = { tab -> onOpenDetail(inst.instanceId, tab) },
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HostStatusRibbon(
    compat: HostCompatibilityReport,
    engineCommitShort: String,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (compat.isCompatible) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.errorContainer
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill(
                    text = if (compat.isCompatible) "宿主环境就绪" else "兼容性受限",
                    dotColor = if (compat.isCompatible) OpenDroidColors.Emerald else OpenDroidColors.Crimson,
                    containerColor = if (compat.isCompatible) OpenDroidColors.EmeraldBg else OpenDroidColors.CrimsonBg,
                )
                Text(
                    "Wayondroid · $engineCommitShort",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "ARM64 · ${compat.pageSizeBytes / 1024}KB 页 · API ${compat.apiLevel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Filled.Storage, contentDescription = null, modifier = Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "可用 ${formatBytes(compat.freeStorageBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (!compat.isCompatible) {
                val err = buildList {
                    if (compat.pageSizeBytes != 4096) add("内存页非 4KB")
                    if (compat.missingBinaries.isNotEmpty()) add("缺少原生组件 ${compat.missingBinaries.joinToString()}")
                    if (!compat.nativeLoaded) add("libvine_runtime.so 未加载")
                }.joinToString("；")
                if (err.isNotBlank()) {
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun EmptyInstancesCard(
    compatOk: Boolean,
    localVromCount: Int,
    onPickVrom: () -> Unit,
    onOpenResources: () -> Unit,
) {
    SettingsGroupCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(OpenDroidColors.IndigoBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Smartphone, contentDescription = null, tint = OpenDroidColors.Indigo, modifier = Modifier.size(28.dp))
            }
            Text("还没有 Android 虚拟机", style = MaterialTheme.typography.titleMedium)
            Text(
                "导入本地 Android 13 (.vrom) 镜像即可一键创建零指纹免 Root 虚拟机，支持 Google 服务扩展、硬件桥接与全自动健康监控。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onPickVrom, enabled = compatOk) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("选择 .vrom 镜像")
                }
                if (localVromCount > 0) {
                    OutlinedButton(onClick = onOpenResources) {
                        Text("查看本地镜像 ($localVromCount)")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstanceDashboardCard(
    state: InstanceState,
    healthLevel: HealthLevel,
    incidentCount: Int,
    hasGmsPresent: Boolean,
    onStart: () -> Unit,
    onEnterDisplay: () -> Unit,
    onStop: () -> Unit,
    onOpenDetail: (initialTab: Int) -> Unit,
) {
    val (dotColor, pillBg) = statusColors(state.status)
    val presetLabel = DeviceProfilePresets.all
        .firstOrNull { it.id == state.environmentProfile.presetId }
        ?.label
        ?: if (state.environmentProfile.mode == DeviceProfileMode.MIRROR_HOST) "与宿主一致" else "自定义机型"

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(pillBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Smartphone,
                        contentDescription = null,
                        tint = dotColor,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        state.metadata?.name ?: state.instanceId,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Android ${state.metadata?.androidVersion ?: "13"} · $presetLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusPill(
                    text = statusLabel(state.status),
                    dotColor = dotColor,
                    containerColor = pillBg,
                )
            }

            // Feature & status chips row
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val meta = state.metadata
                if (meta != null) {
                    SpecTag("${meta.displayWidth}×${meta.displayHeight} · ${meta.ramMb / 1024}GB")
                }
                if (state.systemAddons.googleServicesEnabled) {
                    SpecTag(
                        if (hasGmsPresent || state.systemAddons.gappsArchivePath.isNotBlank()) "Google 服务" else "GMS 待挂载",
                        highlighted = true,
                    )
                }
                if (state.containerRootEnabled) {
                    SpecTag("Root", highlighted = true)
                }
                if (state.systemAddons.keepAliveScreenOff) {
                    SpecTag("熄屏保活", highlighted = true)
                }
                if (state.systemAddons.autoInstallApkPaths.isNotEmpty()) {
                    SpecTag("预装 ${state.systemAddons.autoInstallApkPaths.size} 应用")
                }
                if (state.hardwareShares.activeChannels().isNotEmpty()) {
                    SpecTag("硬件：${shareSummary(state.hardwareShares)}", highlighted = true)
                }
                if (healthLevel == HealthLevel.UNRESPONSIVE || healthLevel == HealthLevel.DEGRADED || incidentCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = OpenDroidColors.CrimsonBg,
                        onClick = { onOpenDetail(3) },
                    ) {
                        Text(
                            if (healthLevel == HealthLevel.UNRESPONSIVE) "疑似卡死" else "异常 $incidentCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = OpenDroidColors.Crimson,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            if (state.status == InstanceStatus.UNPACKING || state.status == InstanceStatus.BOOTING) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        state.stageMessage.ifBlank { stageTitle(state.status, state.bootStage) },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(
                        progress = { state.progress.coerceIn(0.08f, 1f) },
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                    )
                }
            } else if (!state.errorMessage.isNullOrBlank()) {
                Text(
                    state.errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.isActive) {
                    Button(
                        onClick = onEnterDisplay,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("进入画面")
                    }
                    FilledTonalIconButton(onClick = onStop) {
                        Icon(
                            Icons.Filled.PowerSettingsNew,
                            contentDescription = "停止容器",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                } else if (state.status == InstanceStatus.STOPPING) {
                    OutlinedButton(
                        onClick = onStop,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text("重试停止") }
                } else {
                    Button(
                        onClick = onStart,
                        enabled = state.status != InstanceStatus.VALIDATING && state.status != InstanceStatus.UNPACKING,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("启动虚拟机")
                    }
                }
                OutlinedButton(
                    onClick = { onOpenDetail(0) },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("管理")
                }
            }
        }
    }
}

@Composable
internal fun VromPreviewCard(
    preview: VromPreviewState,
    onConfirmCreate: (autoStart: Boolean) -> Unit,
    onReselect: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (preview) {
        is VromPreviewState.Inspecting -> {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("正在校验镜像与 SHA-256…", style = MaterialTheme.typography.titleSmall)
                        Text(preview.displayLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        is VromPreviewState.Valid -> {
            val ins = preview.inspection
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像校验通过 · 准备创建虚拟机", style = MaterialTheme.typography.titleMedium)
                    Text("${ins.manifest.displayName} · Android ${ins.manifest.androidVersion} (API ${ins.manifest.apiLevel}) · ${ins.manifest.kind}", style = MaterialTheme.typography.bodySmall)
                    Text("架构：${ins.manifest.supportedAbis.joinToString()} · 体积 ${formatBytes(ins.fileSizeBytes)} · 需可用空间 ≥ ${formatBytes(ins.requiredFreeBytes)}", style = MaterialTheme.typography.bodySmall)
                    Text("来源：${preview.sourceLabel}", style = MaterialTheme.typography.bodySmall)
                    Text("SHA-256：${ins.archiveSha256.take(24)}…", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        Button(onClick = { onConfirmCreate(true) }) { Text("创建并启动") }
                        OutlinedButton(onClick = { onConfirmCreate(false) }) { Text("仅创建") }
                        TextButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            }
        }

        is VromPreviewState.Invalid -> {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像校验未通过（原始文件已保留）", style = MaterialTheme.typography.titleSmall)
                    Text("文件：${preview.displayLabel}", style = MaterialTheme.typography.bodySmall)
                    Text(preview.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onReselect) { Text("重新选择") }
                        TextButton(onClick = onDismiss) { Text("关闭") }
                    }
                }
            }
        }
    }
}
