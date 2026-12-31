package io.opendroid.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.RomDownloadProgress
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.DeviceProfileMode
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.instance.InstanceStatus
import java.io.File
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InstanceDetailScreen(
    vm: OpenDroidViewModel,
    instanceId: String,
    initialTab: Int = 0,
    onBack: () -> Unit,
    onOpenDisplay: () -> Unit,
) {
    val context = LocalContext.current
    val semantics = OpenDroidSemantics.current
    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val builtInGapps by vm.builtInGapps.collectAsStateWithLifecycle()
    val builtInApps by vm.builtInApps.collectAsStateWithLifecycle()
    val romDownload by vm.romDownload.collectAsStateWithLifecycle()
    val isInstallingApk by vm.isInstallingApk.collectAsStateWithLifecycle()
    val deleteEstimateBytes by vm.deleteEstimateBytes.collectAsStateWithLifecycle()
    val hwMetrics by vm.hardwareMetrics.collectAsStateWithLifecycle()
    val health by remember(instanceId) { vm.observeHealth(instanceId) }.collectAsStateWithLifecycle()
    val incidents by remember(instanceId) { vm.observeIncidents(instanceId) }.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    var selectedTab by remember(instanceId, initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showSanitizedDialog by remember { mutableStateOf(false) }
    var showRawLogDialog by remember { mutableStateOf(false) }
    var showEnvEditor by remember { mutableStateOf(false) }
    var showGappsPicker by remember { mutableStateOf(false) }
    var showPresetPicker by remember { mutableStateOf(false) }
    var pendingPermissionChannel by remember { mutableStateOf<BridgeChannel?>(null) }

    val resolvedEnv = remember(state.environmentProfile) { vm.resolveEnvironment(state.environmentProfile) }
    val hostSensorCount = remember { vm.hostSensorCount() }
    val hasGmsInRootfs = remember(instanceId, state.systemAddons, state.status) { vm.hasGmsPresent(instanceId) }

    val requestHwPermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val channel = pendingPermissionChannel
        pendingPermissionChannel = null
        if (channel == null) return@rememberLauncherForActivityResult
        val granted = when (channel) {
            BridgeChannel.LOCATION -> results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            BridgeChannel.CAMERA -> results[Manifest.permission.CAMERA] == true
            BridgeChannel.AUDIO_INPUT -> results[Manifest.permission.RECORD_AUDIO] == true
            else -> true
        }
        if (granted) {
            val nextPolicy = when (channel) {
                BridgeChannel.LOCATION -> state.hardwareShares.copy(location = true)
                BridgeChannel.CAMERA -> state.hardwareShares.copy(camera = true)
                BridgeChannel.AUDIO_INPUT -> state.hardwareShares.copy(microphone = true)
                else -> state.hardwareShares
            }
            vm.updateHardwareShares(instanceId, nextPolicy)
        } else {
            val label = when (channel) {
                BridgeChannel.LOCATION -> "定位"
                BridgeChannel.CAMERA -> "相机"
                BridgeChannel.AUDIO_INPUT -> "麦克风"
                else -> "硬件"
            }
            vm.showBanner("未授予${label}权限")
        }
    }

    val pickApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.installApkFromUri(instanceId, uri)
    }
    val pickGappsZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.importGappsZipFromUri(uri) { importedFile ->
                vm.updateSystemAddons(
                    instanceId,
                    state.systemAddons.copy(
                        googleServicesEnabled = true,
                        gappsArchivePath = importedFile.absolutePath,
                    ),
                )
            }
        }
    }
    val exportReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.exportSanitizedReport(uri)
    }
    val exportBugReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.exportHealthBugReport(instanceId, uri)
    }

    LaunchedEffect(instanceId, state.status, state.bootCompleted) {
        vm.loadSanitizedReport(instanceId)
        vm.refreshHardwareMetrics()
        vm.refreshLocalFiles()
        if (state.isActive && state.bootCompleted) {
            vm.refreshInstalledApps(instanceId)
        }
    }

    LaunchedEffect(instanceId, state.isActive) {
        while (state.isActive) {
            vm.refreshHardwareMetrics()
            delay(1500L)
        }
    }

    if (showEnvEditor) {
        DeviceEnvironmentEditorDialog(
            initialProfile = state.environmentProfile,
            hostSnapshot = vm.hostEnvironmentSnapshot(),
            onDismiss = { showEnvEditor = false },
            onSave = { updated ->
                showEnvEditor = false
                vm.updateEnvironmentProfile(instanceId, updated)
            },
        )
    }

    if (showGappsPicker) {
        val apiLevel = state.metadata?.apiLevel
        val matchingGapps = builtInGapps.filter { it.spec.apiLevel == apiLevel }
        val builtInFileNames = builtInGapps.map { it.spec.fileName }.toSet()
        val extraLocalPackages = localGapps.filter { it.summary.valid && it.summary.apiLevel == apiLevel && it.file.name !in builtInFileNames }
        AlertDialog(
            onDismissRequest = { showGappsPicker = false },
            shape = RoundedCornerShape(28.dp),
            icon = { Icon(OpenDroidIcons.PackageZip, contentDescription = null, modifier = Modifier.size(24.dp)) },
            title = { Text("GApps 扩展包") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (hasGmsInRootfs) {
                            "已检测到 Google 服务，可切换同版本扩展包。"
                        } else {
                            "仅可使用与本机镜像（API $apiLevel）匹配的 ARM64 扩展包。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    for (entry in matchingGapps) {
                        val cached = entry.cachedFile
                        val selected = cached != null && state.systemAddons.gappsArchivePath == cached.absolutePath
                        val isRecommended = entry.spec.coreGappsRangeTrim
                        FilledTonalButton(
                            onClick = {
                                showGappsPicker = false
                                if (cached != null) {
                                    vm.updateSystemAddons(
                                        instanceId,
                                        state.systemAddons.copy(
                                            googleServicesEnabled = true,
                                            gappsArchivePath = cached.absolutePath,
                                        ),
                                    )
                                } else {
                                    vm.downloadBuiltInGapps(entry.spec.id) { downloaded ->
                                        vm.updateSystemAddons(
                                            instanceId,
                                            state.systemAddons.copy(
                                                googleServicesEnabled = true,
                                                gappsArchivePath = downloaded.absolutePath,
                                            ),
                                        )
                                    }
                                }
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = if (selected || isRecommended) {
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            } else {
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                val prefix = if (selected) "✓ " else ""
                                val statusTag = if (cached != null) "已就绪" else formatBytes(entry.spec.expectedBytes)
                                Text(
                                    "$prefix${entry.spec.title} · $statusTag",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    entry.spec.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    for (entry in extraLocalPackages) {
                        val selected = state.systemAddons.gappsArchivePath == entry.file.absolutePath
                        FilledTonalButton(
                            onClick = {
                                showGappsPicker = false
                                vm.updateSystemAddons(
                                    instanceId,
                                    state.systemAddons.copy(
                                        googleServicesEnabled = true,
                                        gappsArchivePath = entry.file.absolutePath,
                                    ),
                                )
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                (if (selected) "✓ " else "") + entry.file.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    TextButton(
                        onClick = {
                            showGappsPicker = false
                            pickGappsZip.launch(arrayOf("application/zip", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(OpenDroidIcons.LocalFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("从本地导入其他 ZIP", maxLines = 1, softWrap = false)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showGappsPicker = false }) { Text("关闭") }
            },
        )
    }

    if (showPresetPicker) {
        val currentSet = state.systemAddons.autoInstallApkPaths.toSet()
        AlertDialog(
            onDismissRequest = { showPresetPicker = false },
            shape = RoundedCornerShape(28.dp),
            icon = { Icon(OpenDroidIcons.AutoInstallApps, contentDescription = null, modifier = Modifier.size(24.dp)) },
            title = { Text("开机自动预装") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (localApks.isEmpty()) {
                        Text(
                            "预装应用库为空，请先在「资源」页添加 APK。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        for (apk in localApks) {
                            val checked = apk.absolutePath in currentSet
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        val next = if (isChecked) {
                                            state.systemAddons.autoInstallApkPaths + apk.absolutePath
                                        } else {
                                            state.systemAddons.autoInstallApkPaths.filterNot { it == apk.absolutePath }
                                        }
                                        vm.updateSystemAddons(instanceId, state.systemAddons.copy(autoInstallApkPaths = next))
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(apk.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(formatBytes(apk.length()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPresetPicker = false }) { Text("完成") }
            },
        )
    }

    if (showDeleteConfirm) {
        val estimateLabel = deleteEstimateBytes?.let(::formatBytes) ?: "计算中…"
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            shape = RoundedCornerShape(28.dp),
            icon = {
                Icon(
                    OpenDroidIcons.TrashDelete,
                    contentDescription = null,
                    tint = semantics.danger,
                    modifier = Modifier.size(24.dp),
                )
            },
            title = { Text("删除 ${state.metadata?.name ?: instanceId}？") },
            text = {
                Text(
                    "将清除实例数据并释放约 $estimateLabel，原始 .vrom 镜像不受影响。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        vm.deleteInstance(instanceId) { onBack() }
                    },
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            },
        )
    }

    if (showSanitizedDialog) {
        AlertDialog(
            onDismissRequest = { showSanitizedDialog = false },
            shape = RoundedCornerShape(28.dp),
            title = { Text("脱敏诊断报告") },
            text = {
                Text(
                    text = sanitizedReport.ifBlank { "暂无内容" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .height(340.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSanitizedDialog = false
                        if (vm.snapshotSanitizedReportForExport()) {
                            exportReport.launch("opendroid-diagnostic-${vm.capabilities.engineCommitShort}.txt")
                        }
                    },
                ) { Text("导出") }
            },
            dismissButton = {
                TextButton(onClick = { showSanitizedDialog = false }) { Text("关闭") }
            },
        )
    }

    if (showRawLogDialog) {
        AlertDialog(
            onDismissRequest = { showRawLogDialog = false },
            shape = RoundedCornerShape(28.dp),
            title = { Text("原始日志") },
            text = {
                Text(
                    text = rawDebugLog.ifBlank { "暂无引擎输出" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .height(360.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.loadRawDebugLog(instanceId) }) { Text("刷新") }
            },
            dismissButton = {
                TextButton(onClick = { showRawLogDialog = false }) { Text("关闭") }
            },
        )
    }

    val tabs = listOf("系统", "应用", "硬件", if (incidents.isNotEmpty()) "监控 · ${incidents.size}" else "监控")

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Text(
                        text = state.metadata?.name ?: instanceId,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(OpenDroidIcons.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
                    }
                },
                actions = {
                    if (state.isActive) {
                        Button(
                            onClick = onOpenDisplay,
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .height(34.dp),
                        ) {
                            Icon(OpenDroidIcons.EnterDisplay, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("画面", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                        }
                    } else if (state.status == InstanceStatus.STOPPING) {
                        FilledTonalButton(
                            onClick = { vm.stopInstance(instanceId) },
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .height(34.dp),
                        ) {
                            Text("停止中", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                        }
                    } else {
                        Button(
                            onClick = {
                                vm.startInstance(instanceId)
                                onOpenDisplay()
                            },
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .height(34.dp),
                        ) {
                            Icon(OpenDroidIcons.PowerStart, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("启动", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            ExpressiveSegmentedTabs(
                tabs = tabs,
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!banner.isNullOrBlank()) {
                    BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
                }

                when (selectedTab) {
                    0 -> SystemAndEnvTab(
                        vm = vm,
                        instanceId = instanceId,
                        state = state,
                        resolvedEnv = resolvedEnv,
                        hasGmsInRootfs = hasGmsInRootfs,
                        gappsDownload = romDownload?.takeIf {
                            builtInGapps.any { entry -> entry.spec.id == it.romId && entry.spec.apiLevel == state.metadata?.apiLevel }
                        },
                        onShowGappsPicker = { showGappsPicker = true },
                        onShowEnvEditor = { showEnvEditor = true },
                        onRegisterGoogle = {
                            vm.copyGsfIdForRegistration(instanceId) { url ->
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                }
                            }
                        },
                        onStop = { vm.stopInstance(instanceId) },
                        onRestart = { vm.restartInstance(instanceId) { onOpenDisplay() } },
                        onDelete = {
                            vm.loadDeleteEstimate(instanceId)
                            showDeleteConfirm = true
                        },
                    )

                    1 -> AppsManagementTab(
                        vm = vm,
                        instanceId = instanceId,
                        state = state,
                        localApks = localApks,
                        builtInApps = builtInApps,
                        appDownload = romDownload?.takeIf { it.romId == BuiltInRomCatalog.ID_APP_AURORA_STORE },
                        isInstallingApk = isInstallingApk,
                        onPickApk = { pickApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                        onShowPresetPicker = { showPresetPicker = true },
                        onOpenDisplay = onOpenDisplay,
                    )

                    2 -> HardwareShareTab(
                        vm = vm,
                        instanceId = instanceId,
                        state = state,
                        hostSensorCount = hostSensorCount,
                        hwMetrics = hwMetrics,
                        onRequestPermission = { ch, perms ->
                            pendingPermissionChannel = ch
                            requestHwPermissions.launch(perms)
                        },
                    )

                    else -> MonitoringAndDiagTab(
                        vm = vm,
                        instanceId = instanceId,
                        health = health,
                        incidents = incidents,
                        onExportBugReport = { exportBugReport.launch("opendroid-bug-report-$instanceId.txt") },
                        onOpenSanitized = {
                            vm.loadSanitizedReport(instanceId)
                            showSanitizedDialog = true
                        },
                        onOpenRawLog = {
                            vm.loadRawDebugLog(instanceId)
                            showRawLogDialog = true
                        },
                    )
                }

                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SystemAndEnvTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: io.opendroid.instance.InstanceState,
    resolvedEnv: io.opendroid.instance.ResolvedDeviceEnvironment,
    hasGmsInRootfs: Boolean,
    gappsDownload: RomDownloadProgress?,
    onShowGappsPicker: () -> Unit,
    onShowEnvEditor: () -> Unit,
    onRegisterGoogle: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onDelete: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val addons = state.systemAddons
    val gappsFileName = addons.gappsArchivePath.takeIf { it.isNotBlank() }?.let { File(it).name }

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

    if (gappsDownload != null) {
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
                    Text("下载内置 Google 服务包", style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = { vm.cancelRomDownload() }) {
                        Text("取消", color = semantics.danger)
                    }
                }
                LinearProgressIndicator(
                    progress = { gappsDownload.fraction.coerceIn(0.02f, 1f) },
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
                        "${formatBytes(gappsDownload.downloadedBytes)} / ${formatBytes(gappsDownload.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (gappsDownload.bytesPerSecond > 0L) {
                        Text(
                            "${formatBytes(gappsDownload.bytesPerSecond)}/s",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
            val gmsSub = when {
                gappsDownload != null -> "正在下载内置包（${(gappsDownload.fraction * 100).toInt()}%）"
                gappsFileName != null && addons.googleServicesEnabled -> gappsFileName
                hasGmsInRootfs -> "镜像内置 · Play 商店与服务"
                addons.googleServicesEnabled -> "待下载扩展包 · 点下方一键获取"
                else -> "开启自动获取 Play 商店与服务"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.GooglePlay,
                title = "Google 服务",
                subtitle = gmsSub,
                checked = addons.googleServicesEnabled,
                enabled = state.status != InstanceStatus.INCOMPATIBLE && gappsDownload == null,
                onCheckedChange = { enabled ->
                    if (enabled) {
                        vm.enableGoogleServicesSmart(instanceId)
                    } else {
                        vm.updateSystemAddons(instanceId, addons.copy(googleServicesEnabled = false))
                    }
                },
            )
        }
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.PackageZip,
                title = "GApps 扩展包",
                subtitle = gappsFileName ?: if (hasGmsInRootfs) "镜像内置 GMS" else "点击下载内置包或导入本地 ZIP",
                onClick = onShowGappsPicker,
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
            add("${(meta.ramMb / 1024).coerceAtLeast(1)} GB")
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
private fun AppsManagementTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: io.opendroid.instance.InstanceState,
    localApks: List<File>,
    builtInApps: List<io.opendroid.app.BuiltInRomStatus>,
    appDownload: RomDownloadProgress?,
    isInstallingApk: Boolean,
    onPickApk: () -> Unit,
    onShowPresetPicker: () -> Unit,
    onOpenDisplay: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val ready = state.isActive && state.bootCompleted

    ExpressiveSectionHeader("内置应用市场")
    ExpressiveTileGroup {
        for (entry in builtInApps) {
            tile {
                val cached = entry.cachedFile
                val downloading = appDownload?.romId == entry.spec.id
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
                        Text(entry.spec.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (downloading) {
                                "下载中 ${(appDownload!!.fraction * 100).toInt()}%"
                            } else {
                                entry.spec.subtitle
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            if (cached != null && ready) {
                                vm.installLocalApk(instanceId, cached, launchAfterInstall = true) { onOpenDisplay() }
                            } else if (cached != null) {
                                val cur = state.systemAddons.autoInstallApkPaths
                                if (cached.absolutePath !in cur) {
                                    vm.updateSystemAddons(instanceId, state.systemAddons.copy(autoInstallApkPaths = cur + cached.absolutePath))
                                } else {
                                    vm.showBanner("已加入开机自动预装，启动后生效")
                                }
                            } else {
                                vm.downloadBuiltInPresetApp(entry.spec.id) { downloaded ->
                                    if (ready) {
                                        vm.installLocalApk(instanceId, downloaded, launchAfterInstall = true) { onOpenDisplay() }
                                    } else {
                                        val cur = state.systemAddons.autoInstallApkPaths
                                        if (downloaded.absolutePath !in cur) {
                                            vm.updateSystemAddons(instanceId, state.systemAddons.copy(autoInstallApkPaths = cur + downloaded.absolutePath))
                                        }
                                    }
                                }
                            }
                        },
                        enabled = !isInstallingApk && !downloading,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        val alreadyQueued = cached != null && cached.absolutePath in state.systemAddons.autoInstallApkPaths
                        val btnLabel = when {
                            downloading -> "下载中"
                            cached != null && ready -> "安装"
                            alreadyQueued -> "已预装"
                            cached != null -> "加入预装"
                            else -> "获取"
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
                            Text(formatBytes(apk.length()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun HardwareShareTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: io.opendroid.instance.InstanceState,
    hostSensorCount: Int,
    hwMetrics: Map<BridgeChannel, io.opendroid.engine.api.HardwareChannelMetrics>,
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
                subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.LOCATION], state.hardwareShares.location),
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
                subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.CAMERA], state.hardwareShares.camera),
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
                subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.AUDIO_INPUT], state.hardwareShares.microphone),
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
private fun MonitoringAndDiagTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    health: io.opendroid.instance.health.ContainerHealthSnapshot,
    incidents: List<io.opendroid.instance.health.ContainerIncident>,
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
