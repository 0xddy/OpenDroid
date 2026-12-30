package io.opendroid.app.ui

import android.Manifest
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.BuildConfig
import io.opendroid.app.HostCompatibilityReport
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.VromPreviewState
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.instance.BootStage
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.RootGrantScope
import java.util.Locale
import kotlinx.coroutines.delay

sealed interface Screen {
    data object Home : Screen
    data class Detail(val instanceId: String) : Screen
    data class Display(val instanceId: String) : Screen
    data object About : Screen
}

@Composable
fun OpenDroidRoot(
    vm: OpenDroidViewModel,
    initialDisplayInstanceId: String? = null,
) {
    var currentScreen by remember {
        mutableStateOf<Screen>(
            if (initialDisplayInstanceId != null) Screen.Display(initialDisplayInstanceId) else Screen.Home,
        )
    }

    LaunchedEffect(initialDisplayInstanceId) {
        if (initialDisplayInstanceId != null) {
            currentScreen = Screen.Display(initialDisplayInstanceId)
        }
    }

    val pendingRoot by vm.pendingRootApproval.collectAsStateWithLifecycle()

    MaterialTheme {
        when (val screen = currentScreen) {
            is Screen.Home -> HomeScreen(
                vm = vm,
                onOpenDetail = { currentScreen = Screen.Detail(it) },
                onOpenDisplay = { currentScreen = Screen.Display(it) },
                onOpenAbout = {
                    vm.loadSanitizedReport(null)
                    currentScreen = Screen.About
                },
            )

            is Screen.Detail -> InstanceDetailScreen(
                vm = vm,
                instanceId = screen.instanceId,
                onBack = { currentScreen = Screen.Home },
                onOpenDisplay = { currentScreen = Screen.Display(screen.instanceId) },
            )

            is Screen.Display -> ContainerDisplayScreen(
                vm = vm,
                instanceId = screen.instanceId,
                onBack = { currentScreen = Screen.Home },
                onOpenDetail = { currentScreen = Screen.Detail(screen.instanceId) },
            )

            is Screen.About -> AboutScreen(
                vm = vm,
                onBack = { currentScreen = Screen.Home },
            )
        }

        pendingRoot?.let { req ->
            AlertDialog(
                onDismissRequest = { vm.decideRootApproval(req.requestId, RootGrantScope.DENIED) },
                title = { Text("容器内 Root 授权请求") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "容器内应用正在请求执行提权命令，请确认是否授权：",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text("应用包名：${req.packageName}", style = MaterialTheme.typography.bodySmall)
                        Text("容器 UID：${req.containerUid}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "签名摘要：${req.signatureSha256.take(16)}…",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            "请求命令：${req.commandPreview}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            "说明：授权仅对当前容器运行生效，绝不会影响宿主设备，也不能绕过真机硬件共享开关；容器重启或升级后将自动失效。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.ONCE) },
                        ) {
                            Text("允许一次")
                        }
                        Button(
                            onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.THIS_RUN) },
                        ) {
                            Text("本次运行允许")
                        }
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.DENIED) },
                    ) {
                        Text("拒绝")
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    vm: OpenDroidViewModel,
    onOpenDetail: (String) -> Unit,
    onOpenDisplay: (String) -> Unit,
    onOpenAbout: () -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val instances by vm.instances.collectAsStateWithLifecycle()
    val localVroms by vm.localVroms.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.inspectDocumentUri(uri)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("OpenDroid · 开发预览版") },
                actions = {
                    IconButton(onClick = { vm.refreshEnvironment() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                    }
                    IconButton(onClick = onOpenAbout) {
                        Icon(Icons.Filled.Info, contentDescription = "关于与诊断")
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
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(banner.orEmpty(), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { vm.clearBanner() }) { Text("知道了") }
                    }
                }
            }

            CompatibilityCard(compat = compat, engineCommitShort = vm.capabilities.engineCommitShort)

            // R01: Image inspection preview card shown before creating an instance
            vromPreview?.let { preview ->
                VromPreviewCard(
                    preview = preview,
                    onConfirmCreate = { autoStart ->
                        vm.confirmPendingVromImport(autoStart = autoStart) { newId ->
                            if (autoStart) onOpenDisplay(newId) else onOpenDetail(newId)
                        }
                    },
                    onReselect = {
                        vm.cancelVromPreview()
                        pickVrom.launch(arrayOf("*/*"))
                    },
                    onDismiss = { vm.cancelVromPreview() },
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("导入 Android 13 镜像（.vrom）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "支持离线导入 64 位 Waydroid LineageOS 20（VANILLA）镜像。导入前会校验版本、架构与空间需求；停机后将保留全部应用与数据。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { pickVrom.launch(arrayOf("*/*")) },
                        enabled = compat.isCompatible,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("从文件选择器选择 .vrom 镜像")
                    }
                    if (localVroms.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("已发现本地镜像：", style = MaterialTheme.typography.labelLarge)
                        for (file in localVroms) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${formatBytes(file.length())} · ${file.parentFile?.name.orEmpty()}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { vm.inspectLocalVrom(file) },
                                    enabled = compat.isCompatible,
                                ) {
                                    Text("校验预览")
                                }
                            }
                        }
                    }
                }
            }

            Text("容器实例（${instances.size}）", style = MaterialTheme.typography.titleMedium)
            if (instances.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "暂无实例。请先选择本地 .vrom 镜像并确认校验信息以创建 Android 13 容器。",
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                for (inst in instances) {
                    InstanceSummaryCard(
                        state = inst,
                        onStart = {
                            vm.startInstance(inst.instanceId)
                            onOpenDisplay(inst.instanceId)
                        },
                        onEnterDisplay = { onOpenDisplay(inst.instanceId) },
                        onStop = { vm.stopInstance(inst.instanceId) },
                        onDetail = { onOpenDetail(inst.instanceId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun VromPreviewCard(
    preview: VromPreviewState,
    onConfirmCreate: (autoStart: Boolean) -> Unit,
    onReselect: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (preview) {
        is VromPreviewState.Inspecting -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("正在校验镜像并计算 SHA-256…", fontWeight = FontWeight.Bold)
                        Text(preview.displayLabel, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        is VromPreviewState.Valid -> {
            val ins = preview.inspection
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像清单与兼容性检查通过（R01 预览）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("说明：解包创建阶段将对 system.img / vendor.img 逐文件校验 SHA-256。", style = MaterialTheme.typography.bodySmall)
                    Text("镜像名称：${ins.manifest.displayName}")
                    Text("容器系统：Android ${ins.manifest.androidVersion} (API ${ins.manifest.apiLevel}) · 类型：${ins.manifest.kind}")
                    Text("支持架构：${ins.manifest.supportedAbis.joinToString()}")
                    Text("来源：${preview.sourceLabel}")
                    Text("镜像体积：${formatBytes(ins.fileSizeBytes)} · 预计展开：${formatBytes(ins.estimatedUnpackBytes)}")
                    Text("所需可用空间：至少 ${formatBytes(ins.requiredFreeBytes)}")
                    Text("镜像 SHA-256：${ins.archiveSha256.take(24)}…", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onConfirmCreate(true) }) { Text("创建并启动") }
                        OutlinedButton(onClick = { onConfirmCreate(false) }) { Text("仅创建实例") }
                        TextButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            }
        }

        is VromPreviewState.Invalid -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像校验未通过（原始文件已保留）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("文件：${preview.displayLabel}", style = MaterialTheme.typography.bodySmall)
                    Text(preview.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onReselect) { Text("重新选择镜像") }
                        TextButton(onClick = onDismiss) { Text("关闭") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompatibilityCard(compat: HostCompatibilityReport, engineCommitShort: String) {
    val containerColor = if (compat.isCompatible) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (compat.isCompatible) "设备兼容性检查通过" else "设备兼容性受限",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text("机型：${compat.deviceModel} · Android ${compat.androidRelease} (API ${compat.apiLevel})")
            Text("架构：${compat.supportedAbis.joinToString()} · 内存页：${compat.pageSizeBytes / 1024} KB")
            Text("可用存储：${formatBytes(compat.freeStorageBytes)} · 引擎：Wayondroid ($engineCommitShort)")
            if (compat.pageSizeBytes != 4096) {
                Text("当前镜像仅支持 4 KB 内存页，请更换兼容镜像。", color = MaterialTheme.colorScheme.error)
            }
            if (compat.missingBinaries.isNotEmpty()) {
                Text("缺少原生引擎组件：${compat.missingBinaries.joinToString()}", color = MaterialTheme.colorScheme.error)
            }
            if (!compat.nativeLoaded) {
                Text("libvine_runtime.so 未成功加载。", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun InstanceSummaryCard(
    state: InstanceState,
    onStart: () -> Unit,
    onEnterDisplay: () -> Unit,
    onStop: () -> Unit,
    onDetail: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(state.metadata?.name ?: state.instanceId, style = MaterialTheme.typography.titleMedium)
                Text(statusLabel(state.status), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            }
            Text(
                "渲染方式：软件渲染 · 硬件共享：${shareSummary(state.hardwareShares)} · Root：${if (state.containerRootEnabled) "开" else "关"}",
                style = MaterialTheme.typography.bodySmall,
            )
            if (state.stageMessage.isNotBlank()) {
                Text(state.stageMessage, style = MaterialTheme.typography.bodySmall)
            }
            if (state.status == InstanceStatus.UNPACKING || state.status == InstanceStatus.BOOTING) {
                LinearProgressIndicator(progress = { state.progress.coerceIn(0.05f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            if (!state.errorMessage.isNullOrBlank()) {
                Text(state.errorMessage.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.isActive) {
                    Button(onClick = onEnterDisplay) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("进入画面")
                    }
                    OutlinedButton(onClick = onStop) { Text("停止") }
                } else if (state.status == InstanceStatus.STOPPING) {
                    OutlinedButton(onClick = onStop) { Text("重试停止") }
                } else {
                    Button(
                        onClick = onStart,
                        enabled = state.status != InstanceStatus.VALIDATING && state.status != InstanceStatus.UNPACKING,
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("启动容器")
                    }
                }
                OutlinedButton(onClick = onDetail) { Text("实例详情") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstanceDetailScreen(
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
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showRawDebug by remember { mutableStateOf(false) }
    var pendingPermissionChannel by remember { mutableStateOf<BridgeChannel?>(null) }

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
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(banner.orEmpty(), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { vm.clearBanner() }) { Text("知道了") }
                    }
                }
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
                        label = "定位与 GPS（R05）",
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
                        label = "运动传感器 · 陀螺仪/加速度计（R06）",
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

@Composable
private fun ShareToggleRow(
    label: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ContainerDisplayScreen(
    vm: OpenDroidViewModel,
    instanceId: String,
    onBack: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val displaySession = remember(instanceId) { vm.createDisplaySession() }
    var guestWidth by remember { mutableIntStateOf(0) }
    var guestHeight by remember { mutableIntStateOf(0) }
    var guestFrames by remember { mutableLongStateOf(0L) }
    var showOverlayDiag by remember { mutableStateOf(false) }
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()

    DisposableEffect(instanceId) {
        onDispose { displaySession.close() }
    }

    LaunchedEffect(instanceId, state.isActive, state.activeRunId) {
        var opened = false
        var firstFrameMarked = false
        try {
            while (true) {
                if (state.isActive) {
                    val fbPath = vm.controller.displayBufferPath(instanceId)
                    if (!opened && !fbPath.isNullOrBlank()) {
                        opened = displaySession.open(fbPath, state.metadata?.refreshHz ?: 60)
                    }
                    if (opened) {
                        val stats = displaySession.pollStats()
                        if (stats.width > 0 && stats.height > 0) {
                            guestWidth = stats.width
                            guestHeight = stats.height
                        }
                        guestFrames = stats.guestFrames
                        // Require an actual frame drawn to the host Surface before marking first frame rendered.
                        if (stats.framesDrawn > 0L && !firstFrameMarked) {
                            firstFrameMarked = true
                            state.activeRunId?.let { runId ->
                                vm.markFirstFrame(instanceId, runId)
                            }
                        }
                    }
                } else if (opened) {
                    displaySession.close()
                    opened = false
                    guestFrames = 0L
                }
                delay(if (opened) 400L else 500L)
            }
        } finally {
            displaySession.close()
        }
    }

    val aspectRatio = if (guestWidth > 0 && guestHeight > 0) {
        guestWidth.toFloat() / guestHeight.toFloat()
    } else {
        9f / 16f
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 64.dp),
            contentAlignment = Alignment.Center,
        ) {
            ContainerSurfaceView(
                onSurfaceReady = { displaySession.attachSurface(it) },
                onSurfaceDestroyed = { displaySession.detachSurface() },
                onTouch = { action, index, contacts -> vm.sendTouch(instanceId, action, index, contacts) },
                modifier = Modifier.aspectRatio(aspectRatio),
            )
        }

        if (guestFrames == 0L || !state.isActive) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 64.dp)
                    .background(Color.Black.copy(alpha = 0.85f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.isActive) {
                        CircularProgressIndicator(color = Color.White)
                    }
                    Text(
                        text = stageTitle(state.status, state.bootStage),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Text(
                        text = state.stageMessage.ifBlank { "等待容器首帧输出…" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.8f),
                    )
                    if (!state.errorMessage.isNullOrBlank()) {
                        Text(
                            text = state.errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF8A80),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                showOverlayDiag = !showOverlayDiag
                                if (showOverlayDiag) vm.loadRawDebugLog(instanceId)
                            },
                        ) { Text(if (showOverlayDiag) "隐藏调试" else "查看实时调试") }
                        if (!state.isActive) {
                            Button(onClick = { vm.startInstance(instanceId) }) { Text("重新启动") }
                        }
                    }
                    if (showOverlayDiag) {
                        Text(
                            text = rawDebugLog.takeLast(1600).ifBlank { "正在读取引擎调试输出…" },
                            color = Color(0xFFB9F6CA),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        }

        if (state.hardwarePausedForBackground && state.isActive) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color(0xDD4A3500))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "后台已暂停硬件共享",
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.resumeHardwareAfterForeground(instanceId) }) {
                    Text("恢复", color = Color(0xFFFFE082))
                }
                TextButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) {
                    Text("保持关闭", color = Color.White)
                }
            }
        }

        // Bottom control bar required by PRD §2 ("返回、主页、硬件状态、停止全部共享、停止容器")
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(64.dp)
                .background(Color(0xEE181818))
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.pressKey(instanceId, KeyEvent.KEYCODE_BACK) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "容器返回", tint = Color.White)
            }
            IconButton(onClick = { vm.pressKey(instanceId, KeyEvent.KEYCODE_HOME) }) {
                Icon(Icons.Filled.Home, contentDescription = "容器主页", tint = Color.White)
            }
            IconButton(onClick = onOpenDetail) {
                Icon(Icons.Filled.Apps, contentDescription = "应用与详情", tint = Color.White)
            }
            TextButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) {
                Icon(Icons.Filled.Security, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    if (state.hardwareShares.activeChannels().isEmpty()) "无共享" else "停共享",
                    color = Color.White,
                )
            }
            TextButton(onClick = {
                vm.onHostBackgrounded()
                onBack()
            }) {
                Text("回宿主", color = Color.White)
            }
            IconButton(onClick = {
                vm.stopInstance(instanceId)
                onBack()
            }) {
                Icon(Icons.Filled.PowerSettingsNew, contentDescription = "停止容器", tint = Color(0xFFFF8A80))
            }
        }
    }
}

@Composable
private fun ContainerSurfaceView(
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTouch: (TouchAction, Int, List<TouchContact>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val readyCb by rememberUpdatedState(onSurfaceReady)
    val destroyedCb by rememberUpdatedState(onSurfaceDestroyed)
    val touchCb by rememberUpdatedState(onTouch)

    AndroidView(
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = readyCb(holder.surface)
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) = destroyedCb()
                })
                setOnTouchListener { view, event ->
                    val action = when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> TouchAction.DOWN
                        MotionEvent.ACTION_UP -> TouchAction.UP
                        MotionEvent.ACTION_MOVE -> TouchAction.MOVE
                        MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
                        MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
                        MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
                        else -> null
                    }
                    if (action != null && view.width > 0 && view.height > 0) {
                        val w = view.width.toFloat()
                        val h = view.height.toFloat()
                        val contacts = List(event.pointerCount) { idx ->
                            TouchContact(
                                id = event.getPointerId(idx),
                                normalizedX = event.getX(idx) / w,
                                normalizedY = event.getY(idx) / h,
                            )
                        }
                        touchCb(action, event.actionIndex, contacts)
                    }
                    true
                }
            }
        },
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutScreen(
    vm: OpenDroidViewModel,
    onBack: () -> Unit,
) {
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    val exportReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            vm.exportSanitizedReport(uri)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("关于与脱敏诊断（R10）") },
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
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(banner.orEmpty(), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { vm.clearBanner() }) { Text("知道了") }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("OpenDroid ${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.titleMedium)
                    Text("容器引擎：${vm.capabilities.engineName} ${vm.capabilities.engineVersion}")
                    Text("锁定提交：${vm.capabilities.engineCommitShort} (${vm.capabilities.engineCommit})")
                    Text("适配层版本：${vm.capabilities.adapterVersion}")
                    Text("许可协议：GNU GPL v3.0")
                }
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("脱敏诊断报告预览", style = MaterialTheme.typography.titleSmall)
                        Button(
                            onClick = {
                                if (vm.snapshotSanitizedReportForExport()) {
                                    exportReport.launch("opendroid-report-${vm.capabilities.engineCommitShort}.txt")
                                }
                            },
                        ) { Text("确认并导出") }
                    }
                    Text(
                        "仅导出白名单字段，用户确认保存位置后才写入本地文件，绝不自动上传。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        sanitizedReport.ifBlank { "暂无诊断内容" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb)
    return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
}

private fun statusLabel(status: InstanceStatus): String = when (status) {
    InstanceStatus.STOPPED -> "已停止"
    InstanceStatus.VALIDATING -> "校验中"
    InstanceStatus.UNPACKING -> "解包中"
    InstanceStatus.BOOTING -> "启动中"
    InstanceStatus.RUNNING -> "运行中"
    InstanceStatus.PAUSED -> "已暂停"
    InstanceStatus.STOPPING -> "停止中"
    InstanceStatus.ERROR -> "错误"
    InstanceStatus.INCOMPATIBLE -> "格式不兼容"
    InstanceStatus.INTERRUPTED -> "上次运行中断"
}

private fun stageTitle(status: InstanceStatus, stage: BootStage): String = when {
    status == InstanceStatus.ERROR -> "容器启动或运行失败"
    status == InstanceStatus.INCOMPATIBLE -> "实例格式不兼容（原数据已保留）"
    stage == BootStage.VALIDATING -> "1/4 · 校验镜像"
    stage == BootStage.UNPACKING -> "2/4 · 解包根文件系统"
    stage == BootStage.STARTING -> "3/4 · 启动 Android 13 系统服务"
    stage == BootStage.DESKTOP_READY -> "4/4 · 桌面已就绪"
    else -> statusLabel(status)
}

private fun formatChannelTelemetry(metrics: HardwareChannelMetrics?): String {
    if (metrics == null) return "未开启"
    val parts = mutableListOf(metrics.statusMessage)
    if (metrics.deliveredSamples > 0L || metrics.droppedSamples > 0L) {
        parts.add("已交付 ${metrics.deliveredSamples} / 丢弃 ${metrics.droppedSamples}")
    }
    if (metrics.maxReleaseDurationMs > 0L) {
        parts.add("最大释放 ${metrics.maxReleaseDurationMs} ms")
    }
    return parts.joinToString(" · ")
}

private fun shareSummary(policy: HardwareSharePolicy): String {
    val active = policy.activeChannels()
    if (active.isEmpty()) return "全部关闭"
    val names = active.mapNotNull { ch ->
        when (ch) {
            BridgeChannel.LOCATION -> "定位"
            BridgeChannel.MOTION_SENSORS -> "运动"
            BridgeChannel.CAMERA -> "相机"
            BridgeChannel.AUDIO_INPUT -> "麦克风"
            BridgeChannel.AUDIO_OUTPUT -> null
        }
    }
    return names.joinToString("/")
}
