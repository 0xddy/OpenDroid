package io.opendroid.app.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.DeviceProfileMode
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.instance.InstanceStatus
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InstanceDetailScreen(
    vm: OpenDroidViewModel,
    instanceId: String,
    onBack: () -> Unit,
    onOpenDisplay: () -> Unit,
) {
    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
    val isInstallingApk by vm.isInstallingApk.collectAsStateWithLifecycle()
    val deleteEstimateBytes by vm.deleteEstimateBytes.collectAsStateWithLifecycle()
    val hwMetrics by vm.hardwareMetrics.collectAsStateWithLifecycle()
    val health by remember(instanceId) { vm.observeHealth(instanceId) }.collectAsStateWithLifecycle()
    val incidents by remember(instanceId) { vm.observeIncidents(instanceId) }.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showRawDebug by remember { mutableStateOf(false) }
    var showEnvEditor by remember { mutableStateOf(false) }
    var pendingPermissionChannel by remember { mutableStateOf<BridgeChannel?>(null) }
    val resolvedEnv = remember(state.environmentProfile) { vm.resolveEnvironment(state.environmentProfile) }
    val hostSensorCount = remember { vm.hostSensorCount() }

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
            vm.showBanner("未授予真机${label}权限，已保持关闭，其余功能不受影响。")
        }
    }

    val pickApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.installApkFromUri(instanceId, uri)
        }
    }

    val exportReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            vm.exportSanitizedReport(uri)
        }
    }

    val exportBugReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            vm.exportHealthBugReport(instanceId, uri)
        }
    }

    LaunchedEffect(instanceId, state.status, state.bootCompleted) {
        vm.loadSanitizedReport(instanceId)
        vm.refreshHardwareMetrics()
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

    if (showDeleteConfirm) {
        val estimateLabel = deleteEstimateBytes?.let(::formatBytes) ?: "正在计算…"
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认删除实例？") },
            text = {
                Text(
                    "实例名称：${state.metadata?.name ?: instanceId}\n" +
                        "预计释放空间：$estimateLabel\n\n" +
                        "此操作将永久清除容器私有目录与全部应用数据（不可恢复）。\n" +
                        "外部原始 .vrom 镜像文件将被完整保留，不受影响。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        vm.deleteInstance(instanceId) { onBack() }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确认永久删除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("实例详情") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!banner.isNullOrBlank()) {
                BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(state.metadata?.name ?: instanceId, style = MaterialTheme.typography.titleMedium)
                    Text("状态：${statusLabel(state.status)}")
                    Text("镜像：${state.metadata?.imageDisplayName ?: "-"} (Android ${state.metadata?.androidVersion ?: "13"})")
                    Text("镜像摘要：${state.metadata?.imageSha256?.take(16) ?: "-"}")
                    Text("数据格式版本：v${state.metadata?.instanceFormatVersion ?: 1}")
                    Text("引擎基线：Wayondroid (${vm.capabilities.engineCommitShort})")
                    if (!state.errorMessage.isNullOrBlank()) {
                        Text(
                            "错误说明：${state.errorMessage}",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            // Host-Mirrored & Customizable Anti-Fingerprint Device Environment Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val presetLabel = DeviceProfilePresets.all
                        .firstOrNull { it.id == state.environmentProfile.presetId }
                        ?.label
                        ?: if (state.environmentProfile.mode == DeviceProfileMode.MIRROR_HOST) {
                            "与宿主一致（默认）"
                        } else {
                            "自定义机型"
                        }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("设备环境与硬件仿真", style = MaterialTheme.typography.titleMedium)
                        Text(
                            presetLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(
                        "默认自动镜像当前宿主设备属性与全硬件（零容器/模拟器特征），支持一键切换机型预设或逐项自定义。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("机型：${resolvedEnv.brand} ${resolvedEnv.model}（代号 ${resolvedEnv.device}）", style = MaterialTheme.typography.bodySmall)
                    Text("平台：${resolvedEnv.board} / ${resolvedEnv.hardware} · SoC ${resolvedEnv.socModel}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "指纹：${resolvedEnv.buildFingerprint}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        "时区/语言/运营商：${resolvedEnv.timezone} · ${resolvedEnv.locale} · ${resolvedEnv.carrierName} (${resolvedEnv.operatorNumeric})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "硬件直通：传感器 ${hostSensorCount} 类 · GNSS 原生 HAL（非模拟定位）· 电池 ${
                            if (resolvedEnv.mirrorHostBattery) "同步宿主" else "自定义 ${resolvedEnv.customBatteryLevel}%"
                        } · 震动马达 ${if (resolvedEnv.mirrorHostVibrator) "同步宿主" else "关闭"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (state.environmentProfilePendingRestart) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "设备环境已修改，需重启容器后生效",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(onClick = { vm.restartInstance(instanceId) { onOpenDisplay() } }) {
                                Text("立即重启")
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { showEnvEditor = true }) {
                            Text("切换预设 / 自定义配置")
                        }
                        if (state.environmentProfile.mode != DeviceProfileMode.MIRROR_HOST) {
                            OutlinedButton(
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
                            ) {
                                Text("恢复与宿主一致")
                            }
                        }
                    }
                }
            }

            // R03: APK Import, Install & Installed Guest Apps
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("容器测试应用（R03）", style = MaterialTheme.typography.titleMedium)
                        if (state.isActive && state.bootCompleted) {
                            TextButton(onClick = { vm.refreshInstalledApps(instanceId) }) { Text("刷新") }
                        }
                    }
                    if (!state.isActive || !state.bootCompleted) {
                        Text(
                            "请先启动容器并等待系统服务就绪后，再导入安装 APK 或查看已安装应用。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Button(
                            onClick = { pickApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                            enabled = !isInstallingApk,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (isInstallingApk) "正在安装 APK…" else "从文件选择器导入并安装 APK")
                        }
                        if (localApks.isNotEmpty()) {
                            Text("本地目录 APK：", style = MaterialTheme.typography.labelLarge)
                            for (apk in localApks) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(apk.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    OutlinedButton(
                                        onClick = {
                                            vm.installLocalApk(instanceId, apk, launchAfterInstall = true) {
                                                onOpenDisplay()
                                            }
                                        },
                                        enabled = !isInstallingApk,
                                    ) { Text("安装并打开") }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("已安装的第三方应用（${state.installedApps.size}）：", style = MaterialTheme.typography.labelLarge)
                        if (state.installedApps.isEmpty()) {
                            Text("暂未发现第三方应用，请导入测试 APK。", style = MaterialTheme.typography.bodySmall)
                        } else {
                            for (appInfo in state.installedApps) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(appInfo.label, fontWeight = FontWeight.Medium)
                                        Text(appInfo.packageName, style = MaterialTheme.typography.bodySmall)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            vm.launchGuestApp(instanceId, appInfo.packageName) {
                                                onOpenDisplay()
                                            }
                                        },
                                    ) { Text("启动") }
                                }
                            }
                        }
                    }
                }
            }

            // R04: Container Root Policy & Grants
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("容器内 Root 授权（R04）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "默认关闭；开启后须重启容器方生效，且仅限本次运行有效（停机或升级后自动失效）。容器内应用调用 su 时将在宿主弹窗确认（拒绝 / 允许一次 / 本次运行允许），且绝不能绕过宿主真机硬件开关。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("允许容器内按应用申请 Root", modifier = Modifier.weight(1f))
                        Switch(
                            checked = state.containerRootEnabled,
                            enabled = state.status != InstanceStatus.INCOMPATIBLE,
                            onCheckedChange = { vm.setContainerRoot(instanceId, it) },
                        )
                    }
                    if (state.containerRootPendingRestart) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "配置已变更，需重启实例后生效",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(onClick = { vm.restartInstance(instanceId) { onOpenDisplay() } }) {
                                Text("立即重启")
                            }
                        }
                    }
                    if (state.activeRootGrants.isNotEmpty()) {
                        Text("本次运行已授权应用：", style = MaterialTheme.typography.labelLarge)
                        for (grant in state.activeRootGrants) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(grant.packageName, fontWeight = FontWeight.Medium)
                                    Text("UID ${grant.containerUid} · ${grant.scope}", style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(onClick = { vm.revokeRootGrant(instanceId, grant) }) {
                                    Text("撤销", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }

            // R05-R08: Hardware Sharing Switches
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("真机硬件共享开关（R05–R08）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "宿主统一控制开关，容器内 Root 无法绕过。关闭共享或切回后台后立即停止采集并释放设备；仅统计状态与耗时，不记录原始坐标、画面或录音。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (state.hardwarePausedForBackground) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    state.hardwarePausedNotice ?: "切回后台已暂停真机硬件采集，返回前台后请手动操作。",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { vm.resumeHardwareAfterForeground(instanceId) }) {
                                        Text("恢复共享")
                                    }
                                    OutlinedButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) {
                                        Text("保持关闭")
                                    }
                                }
                            }
                        }
                    }
                    ShareToggleRow(
                        label = "定位与 GPS（R05 · 原生 IGnss HAL）",
                        subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.LOCATION]),
                        checked = state.hardwareShares.location,
                    ) { enabled ->
                        if (enabled && !vm.hasAnyLocationPermission()) {
                            pendingPermissionChannel = BridgeChannel.LOCATION
                            requestHwPermissions.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                ),
                            )
                        } else {
                            vm.updateHardwareShares(instanceId, state.hardwareShares.copy(location = enabled))
                        }
                    }
                    ShareToggleRow(
                        label = "全传感器桥接（R06 · 12 类宿主传感器）",
                        subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.MOTION_SENSORS]),
                        checked = state.hardwareShares.motionSensors,
                    ) { enabled ->
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(motionSensors = enabled))
                    }
                    ShareToggleRow(
                        label = "真机相机（R07）",
                        subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.CAMERA]),
                        checked = state.hardwareShares.camera,
                    ) { enabled ->
                        if (enabled && !vm.hasPermissions(arrayOf(Manifest.permission.CAMERA))) {
                            pendingPermissionChannel = BridgeChannel.CAMERA
                            requestHwPermissions.launch(arrayOf(Manifest.permission.CAMERA))
                        } else {
                            vm.updateHardwareShares(instanceId, state.hardwareShares.copy(camera = enabled))
                        }
                    }
                    ShareToggleRow(
                        label = "真机麦克风（R08）",
                        subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.AUDIO_INPUT]),
                        checked = state.hardwareShares.microphone,
                    ) { enabled ->
                        if (enabled && !vm.hasPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))) {
                            pendingPermissionChannel = BridgeChannel.AUDIO_INPUT
                            requestHwPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                        } else {
                            vm.updateHardwareShares(instanceId, state.hardwareShares.copy(microphone = enabled))
                        }
                    }
                    OutlinedButton(
                        onClick = { vm.revokeAllHardwareShares(instanceId) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("停止全部共享")
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.isActive) {
                    Button(onClick = onOpenDisplay) { Text("进入运行界面") }
                    OutlinedButton(onClick = { vm.stopInstance(instanceId) }) { Text("停止容器") }
                } else if (state.status == InstanceStatus.STOPPING) {
                    OutlinedButton(onClick = { vm.stopInstance(instanceId) }) { Text("重试停止") }
                } else {
                    Button(onClick = {
                        vm.startInstance(instanceId)
                        onOpenDisplay()
                    }) { Text("启动容器") }
                    OutlinedButton(
                        onClick = {
                            vm.loadDeleteEstimate(instanceId)
                            showDeleteConfirm = true
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("删除实例")
                    }
                }
            }

            // Host-side zero-fingerprint container health & incident collector (ANR / OOM / Crash / Hang)
            ContainerHealthMonitorCard(
                health = health,
                incidents = incidents,
                onProbeNow = { vm.probeHealthNow(instanceId) },
                onExportReport = { exportBugReport.launch("opendroid-bug-report-$instanceId.txt") },
                onClearIncidents = { vm.clearIncidents(instanceId) },
            )

            // R10: Strictly Allowlisted Sanitized Report Preview + User-Confirmed Export
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("脱敏诊断报告预览（R10）", style = MaterialTheme.typography.titleSmall)
                        Row {
                            TextButton(onClick = { vm.loadSanitizedReport(instanceId) }) { Text("刷新") }
                            TextButton(
                                onClick = {
                                    if (vm.snapshotSanitizedReportForExport()) {
                                        exportReport.launch("opendroid-diagnostic-${vm.capabilities.engineCommitShort}.txt")
                                    }
                                },
                            ) { Text("确认导出") }
                        }
                    }
                    Text(
                        sanitizedReport.ifBlank { "正在生成脱敏报告…" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(
                        onClick = {
                            showRawDebug = !showRawDebug
                            if (showRawDebug) vm.loadRawDebugLog(instanceId)
                        },
                    ) {
                        Text(if (showRawDebug) "隐藏本地调试日志" else "查看本地原始调试日志（仅限本机，不随报告导出）")
                    }
                    if (showRawDebug) {
                        Text(
                            rawDebugLog.ifBlank { "暂无引擎调试输出" },
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}
