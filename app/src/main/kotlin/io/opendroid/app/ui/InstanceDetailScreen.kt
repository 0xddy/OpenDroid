package io.opendroid.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.instance.InstanceStatus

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
    val state by vm.observeInstance(instanceId).collectAsStateWithLifecycle()
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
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

    LaunchedEffect(instanceId, state.isActive, selectedTab) {
        if (!state.isActive || selectedTab != 2) return@LaunchedEffect
        vm.refreshHardwareMetrics()
        vm.hardwareMetricEvents.collect {
            withFrameNanos { vm.refreshHardwareMetrics() }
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

    if (showPresetPicker) {
        val currentSet = state.systemAddons.autoInstallApkPaths.toSet()
        ExpressiveBottomSheet(
            title = "开机自动预装",
            onDismiss = { showPresetPicker = false },
            footer = {
                Button(
                    onClick = { showPresetPicker = false },
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                ) { Text("完成") }
            },
        ) {
            ExpressiveTileGroup {
                if (localApks.isEmpty()) {
                    tile {
                        Text(
                            "预装应用库为空，请先在「资源」页添加 APK。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 20.dp),
                        )
                    }
                } else {
                    for (apk in localApks) {
                        tile {
                            val checked = apk.absolutePath in currentSet
                            ExpressiveToggleRow(
                                icon = OpenDroidIcons.InstallApk,
                                title = apk.name,
                                subtitle = apk.length().formatBytes(),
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
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        val estimateLabel = deleteEstimateBytes?.formatBytes() ?: "计算中…"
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
