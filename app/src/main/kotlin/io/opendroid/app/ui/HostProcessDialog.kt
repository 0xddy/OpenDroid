package io.opendroid.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.opendroid.app.HostLaunchCheck
import io.opendroid.app.PHANTOM_FLAG
import io.opendroid.app.ProcessLimit

internal fun openDeveloperOptions(context: Context) {
    for (action in listOf(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, Settings.ACTION_DEVICE_INFO_SETTINGS)) {
        if (runCatching { context.startActivity(Intent(action)) }.isSuccess) return
    }
    Toast.makeText(context, "请在系统设置中搜索开发者选项", Toast.LENGTH_LONG).show()
}

@Composable
internal fun HostProcessDialog(
    check: HostLaunchCheck,
    onWireless: () -> Unit,
    onRetry: () -> Unit,
    onContinue: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val needsLimit = check.limit != ProcessLimit.UNRESTRICTED
    val canPair = Build.VERSION.SDK_INT >= 30
    val hasToggle = Build.VERSION.SDK_INT >= 34
    val command = "adb shell settings put global $PHANTOM_FLAG false"
    val copy = {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ADB", command))
        Toast.makeText(context, "已复制，请在连接此设备的电脑上执行", Toast.LENGTH_LONG).show()
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (check.needsKernelInfo) "启动前检查宿主环境" else "启动前检查子进程限制") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (check.needsKernelInfo) {
                    Text("缺少与本机匹配的内核信息，虚拟机启动时可能提示“设备内部出现了问题”。")
                    if (canPair) {
                        Text("请先停止运行中的虚拟机，再通过本机无线调试导入内核信息。")
                    }
                }
                if (needsLimit) Text(when (check.limit) {
                    ProcessLimit.MONITORED -> "系统正在限制子进程，虚拟机可能在启动几分钟后被关闭。"
                    ProcessLimit.DEFAULT -> "系统使用默认的子进程限制。虚拟机运行时可能超过上限，被系统关闭。"
                    else -> "无法确认系统的子进程限制。如果限制已停用，可直接尝试启动。"
                })
                if (needsLimit && hasToggle) {
                    Text("打开开发者选项中的「停用子进程限制」。返回后会自动检查并继续启动。如果找不到该选项，可使用 ADB。")
                }
                if (needsLimit) {
                    if (canPair) TextButton(onClick = onWireless) { Text("无线调试 · 本机准备") }
                    Text("请先记下原设置。停用限制会影响宿主上的所有应用，ADB 设置会优先于开发者选项。")
                    TextButton(onClick = copy) { Text("复制 ADB 命令") }
                    Text(command, style = MaterialTheme.typography.bodySmall)
                }
                if (hasToggle || (!needsLimit && canPair)) TextButton(onClick = onRetry) { Text("重新检查") }
            }
        },
        confirmButton = {
            when {
                !needsLimit && canPair -> Button(onClick = onWireless) { Text("本机准备") }
                needsLimit && hasToggle -> Button(onClick = { openDeveloperOptions(context) }) { Text("开发者选项") }
                else -> Button(onClick = onRetry) { Text("重新检查") }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("取消") }
            TextButton(onClick = onContinue) { Text("仍然启动") }
        },
    )
}
