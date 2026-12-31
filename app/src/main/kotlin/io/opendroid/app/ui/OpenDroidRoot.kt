package io.opendroid.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.theme.OpenDroidTheme
import io.opendroid.permission.RootGrantScope

enum class TopTab(val label: String, val icon: ImageVector) {
    MACHINES("虚拟机", Icons.Filled.Devices),
    RESOURCES("镜像与扩展", Icons.Filled.Extension),
    ABOUT("系统与关于", Icons.Filled.Info),
}

sealed interface Screen {
    data class Tabs(val tab: TopTab = TopTab.MACHINES) : Screen
    data class Detail(val instanceId: String, val initialTab: Int = 0) : Screen
    data class Display(val instanceId: String) : Screen
}

@Composable
fun OpenDroidRoot(
    vm: OpenDroidViewModel,
    initialDisplayInstanceId: String? = null,
) {
    var currentScreen by remember {
        mutableStateOf<Screen>(
            if (initialDisplayInstanceId != null) Screen.Display(initialDisplayInstanceId) else Screen.Tabs(TopTab.MACHINES),
        )
    }

    LaunchedEffect(initialDisplayInstanceId) {
        if (initialDisplayInstanceId != null) {
            currentScreen = Screen.Display(initialDisplayInstanceId)
        }
    }

    val pendingRoot by vm.pendingRootApproval.collectAsStateWithLifecycle()

    OpenDroidTheme {
        when (val screen = currentScreen) {
            is Screen.Tabs -> {
                Scaffold(
                    bottomBar = {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            for (tab in TopTab.entries) {
                                NavigationBarItem(
                                    selected = screen.tab == tab,
                                    onClick = {
                                        if (tab == TopTab.ABOUT) vm.loadSanitizedReport(null)
                                        if (tab == TopTab.RESOURCES) vm.refreshLocalFiles()
                                        currentScreen = Screen.Tabs(tab)
                                    },
                                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                                    label = { Text(tab.label) },
                                )
                            }
                        }
                    },
                ) { innerPadding ->
                    Box(modifier = Modifier.fillMaxSize().padding(bottom = innerPadding.calculateBottomPadding())) {
                        when (screen.tab) {
                            TopTab.MACHINES -> HomeScreen(
                                vm = vm,
                                onOpenDetail = { id, tabIdx -> currentScreen = Screen.Detail(id, tabIdx) },
                                onOpenDisplay = { currentScreen = Screen.Display(it) },
                                onOpenResources = {
                                    vm.refreshLocalFiles()
                                    currentScreen = Screen.Tabs(TopTab.RESOURCES)
                                },
                            )

                            TopTab.RESOURCES -> ResourcesScreen(
                                vm = vm,
                                onCreatedInstance = { newId, autoStart ->
                                    currentScreen = if (autoStart) Screen.Display(newId) else Screen.Detail(newId)
                                },
                            )

                            TopTab.ABOUT -> AboutScreen(vm = vm)
                        }
                    }
                }
            }

            is Screen.Detail -> InstanceDetailScreen(
                vm = vm,
                instanceId = screen.instanceId,
                initialTab = screen.initialTab,
                onBack = { currentScreen = Screen.Tabs(TopTab.MACHINES) },
                onOpenDisplay = { currentScreen = Screen.Display(screen.instanceId) },
            )

            is Screen.Display -> ContainerDisplayScreen(
                vm = vm,
                instanceId = screen.instanceId,
                onBack = { currentScreen = Screen.Tabs(TopTab.MACHINES) },
                onOpenDetail = { tabIdx -> currentScreen = Screen.Detail(screen.instanceId, tabIdx) },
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
                            "说明：授权仅对当前容器运行生效，绝不影响宿主设备，也不能绕过宿主硬件共享开关；容器重启或升级后自动失效。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.ONCE) },
                        ) { Text("允许一次") }
                        Button(
                            onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.THIS_RUN) },
                        ) { Text("本次运行允许") }
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.DENIED) },
                    ) { Text("拒绝") }
                },
            )
        }
    }
}
