package io.opendroid.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.permission.RootGrantScope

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
