package io.opendroid.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.MultiWindowModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.opendroid.app.PHANTOM_FLAG
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.app.wireless.HostReadiness
import io.opendroid.app.wireless.PROCESS_LIMIT
import io.opendroid.app.wireless.SetupAction
import io.opendroid.app.wireless.WirelessSetup
import io.opendroid.app.wireless.WirelessState
import io.opendroid.app.wireless.toLocalAdbPortOrNull

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WirelessSetupScreen(setup: WirelessSetup, state: WirelessState, done: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = LocalActivity.current as? ComponentActivity
    var split by remember(activity) { mutableStateOf(activity?.isInMultiWindowMode == true) }
    DisposableEffect(activity) {
        val listener = Consumer<MultiWindowModeChangedInfo> { split = it.isInMultiWindowMode }
        activity?.addOnMultiWindowModeChangedListener(listener)
        onDispose { activity?.removeOnMultiWindowModeChangedListener(listener) }
    }
    val connect = state.showWireless && state.autoConnect
    LaunchedEffect(lifecycle, connect) {
        if (connect) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            setup.connectAfterSetup()
        }
    }
    val idle = !state.working && !state.autoConnect
    var advanced by rememberSaveable { mutableStateOf(false) }
    var ports by rememberSaveable { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var pairOverride by remember(state.pairingPort) { mutableStateOf<String?>(null) }
    var connectOverride by remember(state.connectionPort) { mutableStateOf<String?>(null) }
    val pairPort = pairOverride ?: state.pairingPort?.toString().orEmpty()
    val port = connectOverride ?: state.connectionPort?.toString().orEmpty()
    val showConnectionInput = (state.waitingForPort && state.paired) || (advanced && ports)
    var code by remember { mutableStateOf("") }
    var lastPort by remember { mutableStateOf(state.pairingPort) }
    LaunchedEffect(state.pairingPort) {
        if (lastPort != null && lastPort != state.pairingPort) code = ""
        lastPort = state.pairingPort
    }
    var confirm by remember { mutableStateOf<SetupAction?>(null) }

    fun notifyAndOpen() {
        if (setup.offerReply()) openDeveloperOptions(context)
    }

    fun back() {
        if (state.working) return
        if (!manual) return done()
        setup.endManualPairing()
        manual = false
        code = ""
        pairOverride = null
        ports = false
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) notifyAndOpen() else setup.notificationsBlocked()
    }

    fun requestPairing() {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) permission.launch(Manifest.permission.POST_NOTIFICATIONS) else notifyAndOpen()
    }

    LaunchedEffect(state.paired, split, state.working) {
        if (manual && !state.working && (state.paired || !split)) back()
    }

    BackHandler { back() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (manual) "分屏配对" else "本机准备") },
                navigationIcon = {
                    IconButton(enabled = !state.working, onClick = ::back) {
                        Icon(OpenDroidIcons.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val status = state.readiness ?: return@Column
            if (!state.showWireless) {
                LimitReadyBadge(status)
                ExpressiveTileGroup {
                    if (status.limitVerified) tile {
                        ExpressiveKeyValueRow("子进程上限", "已确认 ≥ $PROCESS_LIMIT",
                            valueColor = OpenDroidSemantics.current.running)
                    }
                    tile {
                        ExpressiveKeyValueRow("内核信息", if (status.kernelCurrent) "已匹配" else "待导入",
                            valueColor = if (status.kernelCurrent) OpenDroidSemantics.current.running
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(if (status.kernelCurrent) "准备完成，可关闭无线调试并直接启动。"
                    else "子进程无需再设置。Android 16 实例还需导入本机内核信息。",
                    style = MaterialTheme.typography.bodyMedium)
                Button(onClick = done, modifier = Modifier.fillMaxWidth()) { Text("完成") }
                TextButton(onClick = setup::manage) {
                    Text(when {
                        !status.kernelCurrent -> "导入内核信息"
                        status.canRestore -> "管理与恢复设置"
                        else -> "管理本机设置"
                    })
                }
                if (status.canRestore) Text("卸载前请先恢复原设置。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            if (manual && !state.autoConnect) {
                Text(if (pairPort.isEmpty()) "正在等待配对端口，请保持系统配对弹窗打开。"
                    else "本次配对端口 $pairPort，保持系统配对弹窗打开。")
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter { c -> c in '0'..'9' }.take(6) },
                    label = { Text("六位配对码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = idle,
                )
                Button(enabled = idle && code.length == 6,
                    modifier = Modifier.fillMaxWidth(), onClick = {
                        setup.pair(pairOverride?.toLocalAdbPortOrNull(), code)
                        code = ""
                    }) { Text("配对本机") }
                if (state.working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.message.isNotBlank()) Text(state.message,
                    color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                OutlinedButton(
                    enabled = idle, modifier = Modifier.fillMaxWidth(),
                    onClick = { back(); requestPairing() },
                ) { Text("改用通知配对") }
                TextButton(enabled = idle, onClick = { ports = !ports; pairOverride = null }) {
                    Text(if (ports) "恢复自动发现" else "手动填写配对端口")
                }
                if (ports) PortInput("配对端口", pairPort, idle) { pairOverride = it }
                return@Column
            }
            ExpressiveTileGroup {
                tile { ExpressiveKeyValueRow("配对", when {
                    state.connectionVerified -> "已配对"
                    state.paired -> "有配对记录"
                    else -> "待验证"
                }) }
                tile { ExpressiveKeyValueRow("本机连接", when {
                    state.connectionVerified -> "已验证"
                    state.connectionPort != null -> "已发现端口"
                    state.autoConnect -> "正在查找…"
                    else -> "等待连接端口"
                }) }
                tile { ExpressiveKeyValueRow("内核信息", if (status.kernelCurrent) "已匹配" else "待导入") }
                if (status.limitReady) tile {
                    ExpressiveKeyValueRow("子进程设置", if (status.limitVerified) "已确认 ≥ $PROCESS_LIMIT" else "无需调整",
                        valueColor = OpenDroidSemantics.current.running)
                } else if (status.canRestore) tile { ExpressiveKeyValueRow("子进程设置", "已备份原设置") }
            }
            if (!idle) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(when {
                    state.autoConnect && state.paired -> "正在验证本机连接，无需重新配对。"
                    state.autoConnect -> "正在查找本机无线调试…"
                    else -> state.message
                })
            } else if (state.waitingForPort) {
                Text(if (state.paired) "暂未发现连接端口。可重新连接，或填写无线调试主页上的端口。"
                    else "请检查 Wi-Fi 和无线调试。已配对可直接重新连接。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { openDeveloperOptions(context) }) { Text("打开开发者选项") }
            } else if (state.message.isNotBlank()) Text(state.message,
                color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            if (showConnectionInput) {
                PortInput("连接端口（冒号后的数字）", port, idle) { connectOverride = it }
            }
            if (state.needsNotifications) {
                TextButton(onClick = {
                    val intent = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }.onFailure {
                        Toast.makeText(context, "请在系统设置中允许 OpenDroid 通知", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("打开通知设置") }
            }
            if (state.launchPending || !state.connectionVerified || showConnectionInput) {
                OutlinedButton(enabled = idle && (port.isBlank() || port.toLocalAdbPortOrNull() != null),
                    onClick = { setup.reconnect(port.toLocalAdbPortOrNull()) },
                    modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.launchPending) "重新连接并启动" else "重新连接")
                }
            }
            if (!state.paired || advanced) {
                ExpressiveSectionHeader(if (state.paired) "重新配对" else "首次配对")
                Text("在无线调试中选择「使用配对码配对设备」。保持弹窗打开，不要切换应用。下拉展开 OpenDroid 通知，回复六位码后再返回。",
                    style = MaterialTheme.typography.bodyMedium)
                Button(
                    enabled = idle,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = ::requestPairing,
                ) { Text("用通知配对并打开设置") }
                if (split) TextButton(enabled = idle, onClick = {
                    setup.beginManualPairing()
                    manual = true
                }) { Text("在分屏中输入配对码") }
            }
            if (!state.launchPending) {
                ExpressiveSectionHeader("本机操作")
                ExpressiveTileGroup {
                    tile {
                        ExpressiveActionRow(OpenDroidIcons.DeviceCertify, "导入内核信息", enabled = idle,
                            subtitle = "读取内核配置和策略版本", onClick = {
                                setup.apply(port.toLocalAdbPortOrNull(), SetupAction.IMPORT)
                            })
                    }
                    if (status.canRestore) tile {
                        ExpressiveActionRow(OpenDroidIcons.ScanRefresh, "恢复子进程原设置", enabled = idle,
                            subtitle = "清除数据或卸载前请先恢复", onClick = { confirm = SetupAction.RESTORE })
                    } else if (Build.VERSION.SDK_INT >= 31 && !status.limitReady) tile {
                        ExpressiveActionRow(OpenDroidIcons.VmStack, "提高子进程上限至 $PROCESS_LIMIT", enabled = idle,
                            subtitle = "保留系统监控，影响所有应用", onClick = { confirm = SetupAction.RAISE })
                    }
                }
            }
            TextButton(enabled = idle, onClick = { advanced = !advanced; ports = false; pairOverride = null; connectOverride = null }) {
                Text(if (advanced) "收起高级选项" else "高级选项与手动端口")
            }
            if (advanced) {
                TextButton(enabled = idle, onClick = { ports = !ports; pairOverride = null; connectOverride = null }) {
                    Text(if (ports) "恢复自动发现" else "自动发现失败？手动填写端口")
                }
                TextButton(enabled = idle, onClick = { openDeveloperOptions(context) }) { Text("打开开发者选项") }
                if (Build.VERSION.SDK_INT >= 31 && !status.canRestore && !status.limitReady && !state.launchPending) {
                    TextButton(enabled = idle, onClick = { confirm = SetupAction.DISABLE }) { Text("停用子进程监控") }
                    TextButton(onClick = {
                        val command = "adb shell settings put global $PHANTOM_FLAG false"
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("ADB", command))
                        Toast.makeText(context, "已复制，请在连接此设备的电脑上执行", Toast.LENGTH_LONG).show()
                    }) { Text("复制停用监控的 ADB 命令") }
                }
            }
            Text("完成后可关闭无线调试。卸载前请在「关于 → 本机准备」恢复原设置。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(when (action) {
                SetupAction.DISABLE -> "停用子进程限制？"
                SetupAction.RAISE -> "提高子进程上限？"
                else -> "恢复宿主原设置？"
            }) },
            text = { Text(if (action == SetupAction.RAISE)
                "全机上限将提高到 $PROCESS_LIMIT，可能增加耗电和内存占用。已有自定义值时跳过。卸载前请恢复。"
                else if (action == SetupAction.DISABLE)
                "此操作会影响本机所有应用，可能增加耗电和内存占用。将备份当前设置，清除数据或卸载前请在此恢复。"
                else "恢复后，系统可能清理虚拟机的子进程。如果设置已由其他操作更改，将保留新值。") },
            confirmButton = { Button(onClick = { confirm = null; setup.apply(port.toLocalAdbPortOrNull(), action) }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun LimitReadyBadge(status: HostReadiness) {
    val semantics = OpenDroidSemantics.current
    Surface(shape = RoundedCornerShape(50), color = semantics.runningContainer, contentColor = semantics.running) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(OpenDroidIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(if (status.limitVerified) "子进程上限已设置" else "子进程无需调整",
                style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun PortInput(label: String, value: String, enabled: Boolean, update: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { if (it.length <= 5 && it.all { c -> c in '0'..'9' }) update(it) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    )
}
