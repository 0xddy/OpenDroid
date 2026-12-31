package io.opendroid.app.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import io.opendroid.app.HostLaunchCheck
import io.opendroid.app.wireless.PROCESS_LIMIT

// Settings must never cover the code entry in OpenDroid's own task.
internal fun openDeveloperOptions(context: Context) {
    for (action in listOf(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, Settings.ACTION_DEVICE_INFO_SETTINGS)) {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isSuccess) return
    }
    Toast.makeText(context, "请在系统设置中搜索开发者选项", Toast.LENGTH_LONG).show()
}

@Composable
internal fun HostProcessDialog(
    check: HostLaunchCheck,
    onWireless: () -> Unit,
    onPrepare: () -> Unit,
    onContinue: () -> Unit,
    onCancel: () -> Unit,
) {
    val needsLimit = check.needsLimit
    val canPair = Build.VERSION.SDK_INT >= 30
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("启动前准备") },
        text = {
            Text(when {
                !canPair -> "缺少本机内核信息，启动时可能出现系统警告。"
                needsLimit -> {
                    val kernel = if (check.needsKernelInfo) "并导入内核信息" else ""
                    "将按需提高全机子进程上限至 $PROCESS_LIMIT$kernel。保留监控，可能增加耗电和内存占用。"
                }
                else -> "通过无线调试导入本机内核信息，供系统启动时校验。"
            })
        },
        confirmButton = {
            if (canPair) Button(onClick = onPrepare) {
                Text(if (needsLimit) "提高上限并启动" else "导入并启动")
            } else Button(onClick = onContinue) { Text("仍然启动") }
        },
        dismissButton = {
            if (canPair) {
                TextButton(onClick = onWireless) { Text("本机准备") }
                TextButton(onClick = onContinue) { Text("仍然启动") }
            } else TextButton(onClick = onCancel) { Text("取消") }
        },
    )
}
