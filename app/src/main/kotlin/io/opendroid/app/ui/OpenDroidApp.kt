package io.opendroid.app.ui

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
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.instance.BootStage
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.permission.HardwareSharePolicy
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

    MaterialTheme {
        when (val screen = currentScreen) {
            is Screen.Home -> HomeScreen(
                vm = vm,
                onOpenDetail = { currentScreen = Screen.Detail(it) },
                onOpenDisplay = { currentScreen = Screen.Display(it) },
                onOpenAbout = {
                    vm.loadDiagnostics(null)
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
            )

            is Screen.About -> AboutScreen(
                vm = vm,
                onBack = { currentScreen = Screen.Home },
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
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.importFromDocumentUri(uri)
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

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("导入 Android 13 镜像（.vrom）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "支持离线导入 64 位 Waydroid LineageOS 20（VANILLA）镜像。停机后将保留全部应用与数据。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { pickVrom.launch(arrayOf("*/*")) },
                        enabled = compat.isCompatible,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("从文件选择器导入 .vrom 镜像")
                    }
                    if (localVroms.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("已发现本地镜像（一键创建并启动）：", style = MaterialTheme.typography.labelLarge)
                        for (file in localVroms) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${file.length() / (1024 * 1024)} MB · ${file.parentFile?.name.orEmpty()}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        vm.importLocalVrom(file, autoStart = true) { newId ->
                                            onOpenDisplay(newId)
                                        }
                                    },
                                    enabled = compat.isCompatible,
                                ) {
                                    Text("导入并启动")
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
                        "暂无实例。请先导入本地 .vrom 镜像以创建首个 Android 13 容器。",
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
            Text("可用存储：${compat.freeStorageBytes / (1024 * 1024)} MB · 引擎：Wayondroid ($engineCommitShort)")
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
                "渲染方式：软件渲染 · 硬件共享：${shareSummary(state.hardwareShares)}",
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
    val diagnostics by vm.diagnosticsText.collectAsStateWithLifecycle()
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(instanceId) {
        vm.loadDiagnostics(instanceId)
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认删除实例？") },
            text = {
                Text(
                    "即将永久清除实例「${state.metadata?.name ?: instanceId}」的私有数据（不可恢复）。" +
                        "外部原始 .vrom 镜像文件将被保留，不受影响。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        vm.deleteInstance(instanceId) { onBack() }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确认删除") }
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
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(state.metadata?.name ?: instanceId, style = MaterialTheme.typography.titleMedium)
                    Text("状态：${statusLabel(state.status)}")
                    Text("镜像：${state.metadata?.imageDisplayName ?: "-"} (Android ${state.metadata?.androidVersion ?: "13"})")
                    Text("镜像摘要：${state.metadata?.imageSha256?.take(16) ?: "-"}")
                    Text("数据格式版本：v${state.metadata?.instanceFormatVersion ?: 1}")
                    Text("引擎基线：Wayondroid (${vm.capabilities.engineCommitShort})")
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("容器内 Root 授权（R04）", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("允许容器内按应用申请 Root（默认关闭）", modifier = Modifier.weight(1f))
                        Switch(
                            checked = state.containerRootEnabled,
                            onCheckedChange = { vm.setContainerRoot(instanceId, it) },
                        )
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("真机硬件共享开关（R05–R08）", style = MaterialTheme.typography.titleMedium)
                    Text("宿主统一控制共享开关，关闭后立即撤销会话；完整 HAL 桥接将在 M3 阶段交付。", style = MaterialTheme.typography.bodySmall)
                    ShareToggleRow("定位与 GPS", state.hardwareShares.location) {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(location = it))
                    }
                    ShareToggleRow("运动传感器（陀螺仪/加速度计）", state.hardwareShares.motionSensors) {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(motionSensors = it))
                    }
                    ShareToggleRow("真机相机", state.hardwareShares.camera) {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(camera = it))
                    }
                    ShareToggleRow("真机麦克风", state.hardwareShares.microphone) {
                        vm.updateHardwareShares(instanceId, state.hardwareShares.copy(microphone = it))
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
                } else {
                    Button(onClick = {
                        vm.startInstance(instanceId)
                        onOpenDisplay()
                    }) { Text("启动容器") }
                    OutlinedButton(
                        onClick = { showDeleteConfirm = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("删除实例")
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("实例诊断日志", style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = { vm.loadDiagnostics(instanceId) }) { Text("刷新") }
                    }
                    Text(
                        diagnostics.ifBlank { "正在加载诊断信息…" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShareToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ContainerDisplayScreen(
    vm: OpenDroidViewModel,
    instanceId: String,
    onBack: () -> Unit,
) {
    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val displaySession = remember(instanceId) { vm.createDisplaySession() }
    var guestWidth by remember { mutableIntStateOf(0) }
    var guestHeight by remember { mutableIntStateOf(0) }
    var guestFrames by remember { mutableLongStateOf(0L) }
    var showOverlayDiag by remember { mutableStateOf(false) }
    val diagnostics by vm.diagnosticsText.collectAsStateWithLifecycle()

    DisposableEffect(instanceId) {
        onDispose { displaySession.close() }
    }

    LaunchedEffect(instanceId, state.isActive, state.activeRunId) {
        var opened = false
        var firstFrameMarked = false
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
                    if (stats.guestFrames > 0L && !firstFrameMarked) {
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
                                if (showOverlayDiag) vm.loadDiagnostics(instanceId)
                            },
                        ) { Text(if (showOverlayDiag) "隐藏诊断" else "查看实时诊断") }
                        if (!state.isActive) {
                            Button(onClick = { vm.startInstance(instanceId) }) { Text("重新启动") }
                        }
                    }
                    if (showOverlayDiag) {
                        Text(
                            text = diagnostics.takeLast(1600),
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

        // Bottom control bar required by PRD §2 ("返回、主页、硬件状态、停止全部共享、停止容器")
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(64.dp)
                .background(Color(0xEE181818))
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.pressKey(instanceId, KeyEvent.KEYCODE_BACK) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "容器返回", tint = Color.White)
            }
            IconButton(onClick = { vm.pressKey(instanceId, KeyEvent.KEYCODE_HOME) }) {
                Icon(Icons.Filled.Home, contentDescription = "容器主页", tint = Color.White)
            }
            TextButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) {
                Icon(Icons.Filled.Security, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    if (state.hardwareShares.activeChannels().isEmpty()) "无共享" else "停止共享",
                    color = Color.White,
                )
            }
            TextButton(onClick = onBack) {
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
    val diagnostics by vm.diagnosticsText.collectAsStateWithLifecycle()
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
                    Text("脱敏诊断报告预览（仅本地展示，不自动上传）", style = MaterialTheme.typography.titleSmall)
                    Text(
                        diagnostics.ifBlank { "暂无诊断内容" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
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
    stage == BootStage.DESKTOP_READY -> "4/4 · 桌面已就绪（等待画面帧）"
    else -> statusLabel(status)
}

private fun shareSummary(policy: HardwareSharePolicy): String {
    val active = policy.activeChannels()
    return if (active.isEmpty()) "全部关闭" else "${active.size} 项已开启"
}
