package io.opendroid.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.VromPreviewState
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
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
                    Text("OpenDroid", style = MaterialTheme.typography.headlineSmall)
                },
                actions = {
                    FilledTonalButton(
                        onClick = { pickVrom.launch(arrayOf("*/*")) },
                        enabled = compat.isCompatible,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier
                            .padding(end = 12.dp)
                            .height(34.dp),
                    ) {
                        Icon(OpenDroidIcons.Plus, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("新建", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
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
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!banner.isNullOrBlank()) {
                BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
            }

            HostStatusPillBar(compat = compat)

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
                    InstanceExpressiveCard(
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
private fun HostStatusPillBar(compat: HostCompatibilityReport) {
    val semantics = OpenDroidSemantics.current
    Surface(
        shape = RoundedCornerShape(if (compat.isCompatible) 50 else 20),
        color = if (compat.isCompatible) MaterialTheme.colorScheme.surfaceContainer else semantics.dangerContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                            .background(if (compat.isCompatible) semantics.runningDot else semantics.danger),
                    )
                    Text(
                        text = if (compat.isCompatible) "环境就绪" else "环境受限",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (compat.isCompatible) MaterialTheme.colorScheme.onSurface else semantics.danger,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = "· ARM64 · ${compat.pageSizeBytes / 1024}KB",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Text(
                    text = "可用 ${formatBytes(compat.freeStorageBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (!compat.isCompatible) {
                val err = buildList {
                    if (compat.pageSizeBytes != 4096) add("非 4KB 页")
                    if (compat.missingBinaries.isNotEmpty()) add("缺 ${compat.missingBinaries.joinToString()}")
                    if (!compat.nativeLoaded) add("引擎未加载")
                }.joinToString(" · ")
                if (err.isNotBlank()) {
                    Text(err, style = MaterialTheme.typography.bodySmall, color = semantics.danger)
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
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = OpenDroidIcons.VmStack,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(26.dp),
                )
            }
            Text("暂无虚拟机", style = MaterialTheme.typography.titleMedium)
            Text(
                "导入 .vrom 镜像即可创建",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                Button(
                    onClick = onPickVrom,
                    enabled = compatOk,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.height(40.dp),
                ) {
                    Icon(OpenDroidIcons.Plus, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("导入镜像", maxLines = 1, softWrap = false)
                }
                if (localVromCount > 0) {
                    FilledTonalButton(
                        onClick = onOpenResources,
                        shape = RoundedCornerShape(50),
                        modifier = Modifier.height(40.dp),
                    ) {
                        Text("资源库 ($localVromCount)", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstanceExpressiveCard(
    state: InstanceState,
    healthLevel: HealthLevel,
    incidentCount: Int,
    hasGmsPresent: Boolean,
    onStart: () -> Unit,
    onEnterDisplay: () -> Unit,
    onStop: () -> Unit,
    onOpenDetail: (initialTab: Int) -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val (dotColor, pillBg, pillText) = statusBadgeStyle(state.status)
    val presetLabel = DeviceProfilePresets.all
        .firstOrNull { it.id == state.environmentProfile.presetId }
        ?.label
        ?: if (state.environmentProfile.mode == DeviceProfileMode.MIRROR_HOST) "与宿主一致" else "自定义机型"

    val meta = state.metadata
    val specLine = buildList {
        add("Android ${meta?.androidVersion ?: "13"}")
        if (meta != null) {
            add("${meta.displayWidth}×${meta.displayHeight}")
            add("${(meta.ramMb / 1024).coerceAtLeast(1)} GB")
        } else {
            add(presetLabel)
        }
    }.joinToString(" · ")

    val featureTags = buildList {
        if (state.containerRootEnabled) add("Root")
        if (state.systemAddons.googleServicesEnabled) {
            add(if (hasGmsPresent || state.systemAddons.gappsArchivePath.isNotBlank()) "GMS" else "GMS 待选")
        }
        if (state.systemAddons.keepAliveScreenOff) add("熄屏运行")
        shareCountLabel(state.hardwareShares)?.let { add(it) }
        if (state.systemAddons.autoInstallApkPaths.isNotEmpty()) {
            add("预装 ${state.systemAddons.autoInstallApkPaths.size}")
        }
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = meta?.name ?: state.instanceId,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = specLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                ExpressiveStatusPill(
                    text = statusLabel(state.status),
                    dotColor = dotColor,
                    containerColor = pillBg,
                    textColor = pillText,
                )
            }

            if (featureTags.isNotEmpty() || healthLevel == HealthLevel.UNRESPONSIVE || healthLevel == HealthLevel.DEGRADED || incidentCount > 0) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    for (tag in featureTags.take(4)) {
                        ExpressivePillTag(tag)
                    }
                    if (healthLevel == HealthLevel.UNRESPONSIVE || healthLevel == HealthLevel.DEGRADED || incidentCount > 0) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = semantics.dangerContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable { onOpenDetail(3) },
                        ) {
                            Text(
                                text = if (healthLevel == HealthLevel.UNRESPONSIVE) "疑似卡死" else "异常 $incidentCount",
                                style = MaterialTheme.typography.labelSmall,
                                color = semantics.danger,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            if (state.status == InstanceStatus.UNPACKING || state.status == InstanceStatus.BOOTING) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = state.stageMessage.ifBlank { stageTitle(state.status, state.bootStage) },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LinearProgressIndicator(
                        progress = { state.progress.coerceIn(0.08f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50)),
                    )
                }
            } else if (!state.errorMessage.isNullOrBlank()) {
                Text(
                    text = state.errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantics.danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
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
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                    ) {
                        Icon(OpenDroidIcons.EnterDisplay, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("进入画面", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = { onOpenDetail(0) },
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier.height(40.dp),
                    ) {
                        Icon(OpenDroidIcons.TuneSliders, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("管理", maxLines = 1, softWrap = false)
                    }
                    FilledTonalIconButton(
                        onClick = onStop,
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = semantics.dangerContainer,
                            contentColor = semantics.danger,
                        ),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(OpenDroidIcons.PowerStop, contentDescription = "停止", modifier = Modifier.size(18.dp))
                    }
                } else if (state.status == InstanceStatus.STOPPING) {
                    FilledTonalButton(
                        onClick = onStop,
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                    ) {
                        Text("重试停止", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = { onOpenDetail(0) },
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier.height(40.dp),
                    ) {
                        Icon(OpenDroidIcons.TuneSliders, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("管理", maxLines = 1, softWrap = false)
                    }
                } else {
                    Button(
                        onClick = onStart,
                        enabled = state.status != InstanceStatus.VALIDATING && state.status != InstanceStatus.UNPACKING,
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                    ) {
                        Icon(OpenDroidIcons.PowerStart, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("启动", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = { onOpenDetail(0) },
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier.height(40.dp),
                    ) {
                        Icon(OpenDroidIcons.TuneSliders, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("管理", maxLines = 1, softWrap = false)
                    }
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
    val semantics = OpenDroidSemantics.current
    when (preview) {
        is VromPreviewState.Inspecting -> {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("校验镜像中", style = MaterialTheme.typography.titleSmall)
                        Text(
                            preview.displayLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        is VromPreviewState.Valid -> {
            val ins = preview.inspection
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        ins.manifest.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        "Android ${ins.manifest.androidVersion} · ${formatBytes(ins.fileSizeBytes)} · 需 ${formatBytes(ins.requiredFreeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                    )
                    Text(
                        "SHA-256 ${ins.archiveSha256.take(16)}…",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 6.dp),
                    ) {
                        Button(
                            onClick = { onConfirmCreate(true) },
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.height(38.dp),
                        ) { Text("创建并启动", maxLines = 1, softWrap = false) }
                        FilledTonalButton(
                            onClick = { onConfirmCreate(false) },
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.height(38.dp),
                        ) { Text("仅创建", maxLines = 1, softWrap = false) }
                        TextButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            }
        }

        is VromPreviewState.Invalid -> {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = semantics.dangerContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像校验失败", style = MaterialTheme.typography.titleSmall, color = semantics.danger)
                    Text(preview.displayLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(preview.reason, style = MaterialTheme.typography.bodySmall, color = semantics.danger)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        Button(
                            onClick = onReselect,
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.height(36.dp),
                        ) { Text("重新选择", maxLines = 1, softWrap = false) }
                        TextButton(onClick = onDismiss) { Text("关闭") }
                    }
                }
            }
        }
    }
}
