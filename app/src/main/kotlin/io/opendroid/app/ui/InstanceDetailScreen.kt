package io.opendroid.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NightlightRound
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Shop
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.theme.OpenDroidColors
import io.opendroid.engine.api.BridgeChannel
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
    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val isInstallingApk by vm.isInstallingApk.collectAsStateWithLifecycle()
    val deleteEstimateBytes by vm.deleteEstimateBytes.collectAsStateWithLifecycle()
    val hwMetrics by vm.hardwareMetrics.collectAsStateWithLifecycle()
    val health by remember(instanceId) { vm.observeHealth(instanceId) }.collectAsStateWithLifecycle()
    val incidents by remember(instanceId) { vm.observeIncidents(instanceId) }.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    var selectedTab by remember(instanceId, initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showRawDebug by remember { mutableStateOf(false) }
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
            vm.showBanner("未授予真机${label}权限，已保持关闭，其余功能不受影响。")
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
        val validPackages = localGapps.filter { it.summary.valid }
        AlertDialog(
            onDismissRequest = { showGappsPicker = false },
            title = { Text("配置 Google 服务包（GApps）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (hasGmsInRootfs) {
                            "当前镜像已包含 Google 服务文件，可直接启停；也可以选择本地 MindTheGapps ZIP 覆盖更新。"
                        } else {
                            "当前镜像为纯净 VANILLA 版。请选择本地 Android 13 arm64 MindTheGapps ZIP，OpenDroid 将在启动前特权注入 Play 商店与 Play 服务。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    for (entry in validPackages) {
                        val selected = state.systemAddons.gappsArchivePath == entry.file.absolutePath
                        OutlinedButton(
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
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                (if (selected) "✓ " else "") + "${entry.file.name} (${entry.summary.apkCount} APK)",
                                maxLines = 1,
                            )
                        }
                    }
                    Button(
                        onClick = {
                            showGappsPicker = false
                            pickGappsZip.launch(arrayOf("application/zip", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("从文件选择器导入 MindTheGapps ZIP")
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
            title = { Text("启动自动预装应用") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "勾选后的 APK 将在容器首次启动就绪时自动静默安装（已安装过的会自动跳过）。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (localApks.isEmpty()) {
                        Text(
                            "本地预装应用库为空，请先在「镜像与扩展」页添加 APK，或将 APK 放入 Download 目录。",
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
                                    Text(apk.name, style = MaterialTheme.typography.bodyMedium)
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
        val estimateLabel = deleteEstimateBytes?.let(::formatBytes) ?: "正在计算…"
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认删除虚拟机？") },
            text = {
                Text(
                    "实例名称：${state.metadata?.name ?: instanceId}\n" +
                        "预计释放空间：$estimateLabel\n\n" +
                        "此操作将永久清除容器私有目录与全部应用数据（不可恢复）。\n" +
                        "外部原始 .vrom 镜像文件将被完整保留。",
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

    val tabs = listOf("系统", "应用", "硬件", if (incidents.isNotEmpty()) "监控 (${incidents.size})" else "监控")
    val (statusDot, statusBg) = statusColors(state.status)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column {
                        Text(state.metadata?.name ?: instanceId, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Android ${state.metadata?.androidVersion ?: "13"} · ${resolvedEnv.brand} ${resolvedEnv.model}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    StatusPill(
                        text = statusLabel(state.status),
                        dotColor = statusDot,
                        containerColor = statusBg,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Compact action strip + tabs
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.isActive) {
                    Button(
                        onClick = onOpenDisplay,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("进入画面")
                    }
                    OutlinedButton(
                        onClick = { vm.stopInstance(instanceId) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Filled.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(17.dp), tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(4.dp))
                        Text("停止")
                    }
                } else if (state.status == InstanceStatus.STOPPING) {
                    OutlinedButton(
                        onClick = { vm.stopInstance(instanceId) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text("重试停止") }
                } else {
                    Button(
                        onClick = {
                            vm.startInstance(instanceId)
                            onOpenDisplay()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("启动虚拟机")
                    }
                }
            }

            SecondaryTabRow(
                selectedTabIndex = selectedTab,
                containerColor = MaterialTheme.colorScheme.background,
            ) {
                tabs.forEachIndexed { idx, title ->
                    Tab(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        text = { Text(title, maxLines = 1) },
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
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
                        hostSensorCount = hostSensorCount,
                        hasGmsInRootfs = hasGmsInRootfs,
                        onShowGappsPicker = { showGappsPicker = true },
                        onShowPresetPicker = { showPresetPicker = true },
                        onShowEnvEditor = { showEnvEditor = true },
                        onRegisterGoogle = {
                            vm.copyGsfIdForRegistration(instanceId) { url ->
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                }
                            }
                        },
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
                        sanitizedReport = sanitizedReport,
                        rawDebugLog = rawDebugLog,
                        showRawDebug = showRawDebug,
                        onToggleRawDebug = {
                            showRawDebug = !showRawDebug
                            if (showRawDebug) vm.loadRawDebugLog(instanceId)
                        },
                        onExportBugReport = { exportBugReport.launch("opendroid-bug-report-$instanceId.txt") },
                        onExportSanitizedReport = {
                            if (vm.snapshotSanitizedReportForExport()) {
                                exportReport.launch("opendroid-diagnostic-${vm.capabilities.engineCommitShort}.txt")
                            }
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
    hostSensorCount: Int,
    hasGmsInRootfs: Boolean,
    onShowGappsPicker: () -> Unit,
    onShowPresetPicker: () -> Unit,
    onShowEnvEditor: () -> Unit,
    onRegisterGoogle: () -> Unit,
    onRestart: () -> Unit,
    onDelete: () -> Unit,
) {
    val addons = state.systemAddons
    val gappsFileName = addons.gappsArchivePath.takeIf { it.isNotBlank() }?.let { File(it).name }

    if (state.containerRootPendingRestart || state.environmentProfilePendingRestart || state.systemAddonsPendingRestart) {
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "部分系统配置已变更，需重启虚拟机后生效",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(onClick = onRestart) { Text("立即重启") }
            }
        }
    }

    // System toggles group (polished VOS-inspired section)
    SettingsSectionHeader("系统功能（System）")
    SettingsGroupCard {
        SettingsToggleRow(
            icon = Icons.Filled.AdminPanelSettings,
            iconTint = OpenDroidColors.Indigo,
            iconBg = OpenDroidColors.IndigoBg,
            title = "容器内 Root（su）",
            subtitle = "仅限本虚拟机内按应用弹窗授权，绝不影响宿主与硬件开关",
            checked = state.containerRootEnabled,
            enabled = state.status != InstanceStatus.INCOMPATIBLE,
            onCheckedChange = { vm.setContainerRoot(instanceId, it) },
        )
        SettingsGroupDivider()
        val gmsSubtitle = when {
            gappsFileName != null && addons.googleServicesEnabled -> "已挂载 $gappsFileName（Play 商店 & Play 服务）"
            hasGmsInRootfs && addons.googleServicesEnabled -> "已启用镜像内置 Google Play 商店与 Play 服务"
            hasGmsInRootfs -> "镜像已内置 GMS（当前已冻结，开启即恢复）"
            else -> "Play 商店与 Play 服务 · 支持 GAPPS 镜像或挂载 MindTheGapps ZIP"
        }
        SettingsToggleRow(
            icon = Icons.Filled.Shop,
            iconTint = OpenDroidColors.Emerald,
            iconBg = OpenDroidColors.EmeraldBg,
            title = "Google 服务（GMS）",
            subtitle = gmsSubtitle,
            checked = addons.googleServicesEnabled,
            enabled = state.status != InstanceStatus.INCOMPATIBLE,
            onCheckedChange = { enabled ->
                if (enabled && !hasGmsInRootfs && addons.gappsArchivePath.isBlank()) {
                    onShowGappsPicker()
                } else {
                    vm.updateSystemAddons(instanceId, addons.copy(googleServicesEnabled = enabled))
                }
            },
        )
        SettingsGroupDivider()
        SettingsActionRow(
            icon = Icons.Filled.Add,
            iconTint = OpenDroidColors.Emerald,
            iconBg = OpenDroidColors.EmeraldBg,
            title = "选择 / 更换 GApps 扩展包",
            subtitle = gappsFileName ?: if (hasGmsInRootfs) "当前使用镜像内置 GMS" else "未挂载（点击选择本地 MindTheGapps Android 13 ZIP）",
            trailingText = if (gappsFileName != null) "已挂载" else "配置",
            onClick = onShowGappsPicker,
        )
        if (addons.googleServicesEnabled) {
            SettingsGroupDivider()
            SettingsActionRow(
                icon = Icons.Filled.VerifiedUser,
                iconTint = OpenDroidColors.Cyan,
                iconBg = OpenDroidColors.CyanBg,
                title = "Google 设备认证（复制 GSF ID）",
                subtitle = "解决 Play 商店“设备未认证”：复制本机 GSF ID 并打开认证页面",
                onClick = onRegisterGoogle,
            )
        }
        SettingsGroupDivider()
        SettingsToggleRow(
            icon = Icons.Filled.NightlightRound,
            iconTint = OpenDroidColors.Purple,
            iconBg = OpenDroidColors.PurpleBg,
            title = "熄屏保活挂机",
            subtitle = "持有唤醒锁在熄屏后持续运行容器（挂机专用，会增加耗电）",
            checked = addons.keepAliveScreenOff,
            onCheckedChange = { vm.updateSystemAddons(instanceId, addons.copy(keepAliveScreenOff = it)) },
        )
        SettingsGroupDivider()
        SettingsActionRow(
            icon = Icons.Filled.Apps,
            iconTint = OpenDroidColors.Amber,
            iconBg = OpenDroidColors.AmberBg,
            title = "开机自动预装应用",
            subtitle = if (addons.autoInstallApkPaths.isEmpty()) {
                "选择本地 APK，在容器启动后自动静默安装"
            } else {
                "已勾选 ${addons.autoInstallApkPaths.size} 个 APK（重启/启动后自动安装）"
            },
            trailingText = if (addons.autoInstallApkPaths.isEmpty()) "设置" else "${addons.autoInstallApkPaths.size} 个",
            onClick = onShowPresetPicker,
        )
    }

    if (state.activeRootGrants.isNotEmpty()) {
        SettingsSectionHeader("本次运行已授 Root 应用")
        SettingsGroupCard {
            state.activeRootGrants.forEachIndexed { idx, grant ->
                if (idx > 0) SettingsGroupDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(grant.packageName, style = MaterialTheme.typography.titleSmall)
                        Text("UID ${grant.containerUid} · ${grant.scope}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { vm.revokeRootGrant(instanceId, grant) }) {
                        Text("撤销", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    // Device identity & anti-fingerprint group
    val presetLabel = DeviceProfilePresets.all
        .firstOrNull { it.id == state.environmentProfile.presetId }
        ?.label
        ?: if (state.environmentProfile.mode == DeviceProfileMode.MIRROR_HOST) "与宿主一致" else "自定义机型"

    SettingsSectionHeader("设备环境与防指纹仿真")
    SettingsGroupCard {
        SettingsActionRow(
            icon = Icons.Filled.PhoneAndroid,
            iconTint = OpenDroidColors.Indigo,
            iconBg = OpenDroidColors.IndigoBg,
            title = "${resolvedEnv.brand} ${resolvedEnv.model}（${resolvedEnv.device}）",
            subtitle = "平台 ${resolvedEnv.board} · ${resolvedEnv.timezone} · ${resolvedEnv.carrierName} · 传感器 $hostSensorCount 类",
            trailingText = presetLabel,
            onClick = onShowEnvEditor,
        )
        SettingsGroupDivider()
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                resolvedEnv.buildFingerprint,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.environmentProfile.mode != DeviceProfileMode.MIRROR_HOST) {
                TextButton(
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
                ) { Text("恢复默认（与宿主一致）") }
            }
        }
    }

    // Maintenance & metadata
    SettingsSectionHeader("维护与实例信息")
    SettingsGroupCard {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("镜像：${state.metadata?.imageDisplayName ?: "-"} · 格式 v${state.metadata?.instanceFormatVersion ?: 1}", style = MaterialTheme.typography.bodySmall)
            Text("镜像摘要：${state.metadata?.imageSha256?.take(16) ?: "-"} · 引擎 Wayondroid (${vm.capabilities.engineCommitShort})", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.isActive) {
            SettingsGroupDivider()
            SettingsActionRow(
                icon = Icons.Filled.Refresh,
                iconTint = OpenDroidColors.Amber,
                iconBg = OpenDroidColors.AmberBg,
                title = "重启虚拟机",
                subtitle = "安全停机并重新应用系统覆盖与环境配置",
                onClick = onRestart,
            )
        } else if (state.status != InstanceStatus.STOPPING) {
            SettingsGroupDivider()
            SettingsActionRow(
                icon = Icons.Filled.Delete,
                iconTint = OpenDroidColors.Crimson,
                iconBg = OpenDroidColors.CrimsonBg,
                title = "永久删除此实例",
                subtitle = "清除容器私有目录与数据，保留外部 .vrom 原始镜像",
                danger = true,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun AppsManagementTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: io.opendroid.instance.InstanceState,
    localApks: List<File>,
    isInstallingApk: Boolean,
    onPickApk: () -> Unit,
    onShowPresetPicker: () -> Unit,
    onOpenDisplay: () -> Unit,
) {
    SettingsSectionHeader("应用安装与预装管理")
    SettingsGroupCard {
        SettingsActionRow(
            icon = Icons.Filled.Add,
            iconTint = OpenDroidColors.Indigo,
            iconBg = OpenDroidColors.IndigoBg,
            title = if (isInstallingApk) "正在安装 APK 到容器…" else "从文件选择器安装 APK",
            subtitle = if (state.isActive && state.bootCompleted) "立即安装到运行中的容器" else "请先启动容器并等待系统服务就绪",
            enabled = state.isActive && state.bootCompleted && !isInstallingApk,
            onClick = onPickApk,
        )
        SettingsGroupDivider()
        SettingsActionRow(
            icon = Icons.Filled.Apps,
            iconTint = OpenDroidColors.Amber,
            iconBg = OpenDroidColors.AmberBg,
            title = "管理开机自动预装清单",
            subtitle = "已勾选 ${state.systemAddons.autoInstallApkPaths.size} 个本地 APK",
            trailingText = "配置",
            onClick = onShowPresetPicker,
        )
    }

    if (localApks.isNotEmpty() && state.isActive && state.bootCompleted) {
        SettingsSectionHeader("本地预装库快速安装")
        SettingsGroupCard {
            localApks.forEachIndexed { idx, apk ->
                if (idx > 0) SettingsGroupDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(apk.name, style = MaterialTheme.typography.titleSmall)
                        Text(formatBytes(apk.length()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalButton(
                        onClick = { vm.installLocalApk(instanceId, apk, launchAfterInstall = true) { onOpenDisplay() } },
                        enabled = !isInstallingApk,
                    ) { Text("安装并打开") }
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsSectionHeader("容器已装第三方应用（${state.installedApps.size}）")
        if (state.isActive && state.bootCompleted) {
            TextButton(onClick = { vm.refreshInstalledApps(instanceId) }) { Text("刷新列表") }
        }
    }
    SettingsGroupCard {
        if (!state.isActive || !state.bootCompleted) {
            Text(
                "容器启动完成后将自动列出容器内已安装的第三方应用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        } else if (state.installedApps.isEmpty()) {
            Text(
                "暂无第三方应用，可使用上方按钮安装 APK 或配置预装清单。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            state.installedApps.forEachIndexed { idx, appInfo ->
                if (idx > 0) SettingsGroupDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(appInfo.label, style = MaterialTheme.typography.titleSmall)
                        Text(appInfo.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(
                        onClick = { vm.launchGuestApp(instanceId, appInfo.packageName) { onOpenDisplay() } },
                    ) { Text("打开") }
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
    hwMetrics: Map<BridgeChannel, io.opendroid.engine.api.HardwareChannelMetrics>,
    onRequestPermission: (BridgeChannel, Array<String>) -> Unit,
) {
    if (state.hardwarePausedForBackground) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    state.hardwarePausedNotice ?: "切回后台已暂停真机硬件采集，返回前台后请手动恢复或保持关闭。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.resumeHardwareAfterForeground(instanceId) }) { Text("恢复共享") }
                    OutlinedButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) { Text("保持关闭") }
                }
            }
        }
    }

    SettingsSectionHeader("真机硬件直通桥接（容器 Root 无法绕过）")
    SettingsGroupCard {
        SettingsToggleRow(
            icon = Icons.Filled.LocationOn,
            iconTint = OpenDroidColors.Emerald,
            iconBg = OpenDroidColors.EmeraldBg,
            title = "定位与 GPS（原生 IGnss HAL）",
            subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.LOCATION]),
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
        SettingsGroupDivider()
        SettingsToggleRow(
            icon = Icons.Filled.Sensors,
            iconTint = OpenDroidColors.Indigo,
            iconBg = OpenDroidColors.IndigoBg,
            title = "全传感器桥接（原生 ISensors HAL）",
            subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.MOTION_SENSORS]),
            checked = state.hardwareShares.motionSensors,
            onCheckedChange = { enabled ->
                vm.updateHardwareShares(instanceId, state.hardwareShares.copy(motionSensors = enabled))
            },
        )
        SettingsGroupDivider()
        SettingsToggleRow(
            icon = Icons.Filled.CameraAlt,
            iconTint = OpenDroidColors.Cyan,
            iconBg = OpenDroidColors.CyanBg,
            title = "真机相机（Camera2 前后摄直通）",
            subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.CAMERA]),
            checked = state.hardwareShares.camera,
            onCheckedChange = { enabled ->
                if (enabled && !vm.hasPermissions(arrayOf(Manifest.permission.CAMERA))) {
                    onRequestPermission(BridgeChannel.CAMERA, arrayOf(Manifest.permission.CAMERA))
                } else {
                    vm.updateHardwareShares(instanceId, state.hardwareShares.copy(camera = enabled))
                }
            },
        )
        SettingsGroupDivider()
        SettingsToggleRow(
            icon = Icons.Filled.Mic,
            iconTint = OpenDroidColors.Purple,
            iconBg = OpenDroidColors.PurpleBg,
            title = "真机麦克风（AudioRecord）",
            subtitle = formatChannelTelemetry(hwMetrics[BridgeChannel.AUDIO_INPUT]),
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

    OutlinedButton(
        onClick = { vm.revokeAllHardwareShares(instanceId) },
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("一键停止全部真机硬件共享")
    }
}

@Composable
private fun MonitoringAndDiagTab(
    vm: OpenDroidViewModel,
    instanceId: String,
    health: io.opendroid.instance.health.ContainerHealthSnapshot,
    incidents: List<io.opendroid.instance.health.ContainerIncident>,
    sanitizedReport: String,
    rawDebugLog: String,
    showRawDebug: Boolean,
    onToggleRawDebug: () -> Unit,
    onExportBugReport: () -> Unit,
    onExportSanitizedReport: () -> Unit,
) {
    ContainerHealthMonitorCard(
        health = health,
        incidents = incidents,
        onProbeNow = { vm.probeHealthNow(instanceId) },
        onExportReport = onExportBugReport,
        onClearIncidents = { vm.clearIncidents(instanceId) },
    )

    SettingsSectionHeader("脱敏诊断报告（R10）")
    SettingsGroupCard {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("白名单脱敏诊断摘要", style = MaterialTheme.typography.titleSmall)
                Row {
                    TextButton(onClick = { vm.loadSanitizedReport(instanceId) }) { Text("刷新") }
                    TextButton(onClick = onExportSanitizedReport) { Text("确认导出") }
                }
            }
            Text(
                sanitizedReport.ifBlank { "正在生成脱敏报告…" },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onToggleRawDebug) {
                Text(if (showRawDebug) "隐藏本地原始调试日志" else "查看本地原始调试日志（仅本机可见）")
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
