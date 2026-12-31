package io.opendroid.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.opendroid.app.wireless.PROCESS_LIMIT
import io.opendroid.app.wireless.SetupAction
import io.opendroid.app.wireless.WirelessSetup
import io.opendroid.app.wireless.WirelessState
import io.opendroid.app.wireless.toLocalAdbPortOrNull

@Composable
internal fun WirelessSetupDialog(setup: WirelessSetup, state: WirelessState, done: () -> Unit) {
    val context = LocalContext.current
    val idle = !state.working
    var manual by remember { mutableStateOf(false) }
    var pairOverride by remember { mutableStateOf<String?>(null) }
    var connectOverride by remember { mutableStateOf<String?>(null) }
    val pairPort = pairOverride ?: state.pairingPort?.toString().orEmpty()
    val port = connectOverride ?: state.connectionPort?.toString().orEmpty()
    var code by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<SetupAction?>(null) }

    fun notifyAndOpen() {
        setup.offerReply()
        openDeveloperOptions(context)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) notifyAndOpen() else manual = true
    }

    AlertDialog(
        onDismissRequest = { if (idle) done() },
        title = { Text("本机无线调试") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.message.isNotBlank()) Text(state.message,
                    color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                Text("连接 Wi-Fi，在开发者选项中打开「无线调试」。首次使用请选「使用配对码配对设备」，保持弹窗打开并回复通知。已配对可直接执行下方操作。")
                OutlinedButton(
                    enabled = idle,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED
                        ) permission.launch(Manifest.permission.POST_NOTIFICATIONS) else notifyAndOpen()
                    },
                ) { Text("发送配对通知并打开设置") }
                TextButton(enabled = idle, onClick = { manual = !manual; code = "" }) {
                    Text(if (manual) "收起配对输入" else "分屏手动配对")
                }
                if (manual) {
                    Text("分屏打开系统设置，填写配对弹窗内的端口和六位配对码。")
                    PortInput("配对端口", pairPort, idle) { pairOverride = it }
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it.filter { c -> c in '0'..'9' }.take(6) },
                        label = { Text("六位配对码") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        enabled = idle,
                    )
                    Button(enabled = idle && code.length == 6 && pairPort.toLocalAdbPortOrNull() != null,
                        onClick = { setup.pair(pairPort.toLocalAdbPortOrNull(), code); code = "" }) { Text("配对本机") }
                }
                Text("连接端口取自无线调试主页的「IP 地址和端口」，与配对端口不同。")
                PortInput("连接端口 · 仅本机", port, idle) { connectOverride = it }
                Text(if (state.kernelCurrent) "内核信息与本机版本匹配" else "尚无匹配的内核信息")
                OutlinedButton(
                    enabled = idle, modifier = Modifier.fillMaxWidth(),
                    onClick = { setup.apply(port.toLocalAdbPortOrNull(), SetupAction.IMPORT) },
                ) { Text("导入内核信息") }
                if (!state.canRestore && Build.VERSION.SDK_INT >= 31) {
                    OutlinedButton(enabled = idle, modifier = Modifier.fillMaxWidth(),
                        onClick = { confirm = SetupAction.RAISE }) { Text("提高子进程上限至 $PROCESS_LIMIT") }
                }
                Button(enabled = idle, modifier = Modifier.fillMaxWidth(), onClick = {
                    confirm = if (state.canRestore) SetupAction.RESTORE else SetupAction.DISABLE
                }) { Text(if (state.canRestore) "恢复子进程原设置" else "停用子进程限制") }
                Text("请先停止实例。导入只读取内核配置和 SELinux 策略版本。完成后可关闭无线调试，在系统配对设备中移除 OpenDroid 授权。",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = idle, onClick = done) { Text("完成") } },
    )
    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(when (action) {
                SetupAction.DISABLE -> "停用子进程限制？"
                SetupAction.RAISE -> "提高子进程上限？"
                else -> "恢复宿主原设置？"
            }) },
            text = { Text(if (action == SetupAction.RAISE)
                "将本机所有应用共享的子进程上限设为 $PROCESS_LIMIT，保留监控。可能增加耗电和内存占用。关闭调试后设置仍可能生效，请在清除数据或卸载前恢复。已有自定义值时不会修改。"
                else if (action == SetupAction.DISABLE)
                "此操作会影响本机所有应用，可能增加耗电和内存占用。将备份当前设置，清除数据或卸载前请在此恢复。"
                else "恢复后，系统可能清理虚拟机的子进程。如果设置已由其他操作更改，将保留新值。") },
            confirmButton = { Button(onClick = { confirm = null; setup.apply(port.toLocalAdbPortOrNull(), action) }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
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
