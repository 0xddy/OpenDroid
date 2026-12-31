package io.opendroid.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidTheme
import io.opendroid.permission.RootGrantScope

enum class TopTab(val label: String, val iconProvider: () -> ImageVector) {
    MACHINES("虚拟机", { OpenDroidIcons.VmStack }),
    RESOURCES("资源", { OpenDroidIcons.ResourceLibrary }),
    ABOUT("关于", { OpenDroidIcons.HostInfo }),
}

sealed interface Screen {
    data class Tabs(val tab: TopTab = TopTab.MACHINES) : Screen
    data class Create(val initialLocalVromPath: String? = null) : Screen
    data class Detail(val instanceId: String, val initialTab: Int = 0) : Screen
    data class Display(val instanceId: String) : Screen
}

private val ScreenSaver = listSaver<Screen, Any>(
    save = { screen ->
        when (screen) {
            is Screen.Tabs -> listOf("tabs", screen.tab.name)
            is Screen.Create -> listOf("create", screen.initialLocalVromPath.orEmpty())
            is Screen.Detail -> listOf("detail", screen.instanceId, screen.initialTab)
            is Screen.Display -> listOf("display", screen.instanceId)
        }
    },
    restore = { saved ->
        when (saved.firstOrNull() as? String) {
            "create" -> Screen.Create(
                initialLocalVromPath = (saved.getOrNull(1) as? String)?.takeIf { it.isNotBlank() },
            )
            "detail" -> Screen.Detail(
                instanceId = saved.getOrNull(1) as? String ?: "",
                initialTab = saved.getOrNull(2) as? Int ?: 0,
            )
            "display" -> Screen.Display(instanceId = saved.getOrNull(1) as? String ?: "")
            else -> {
                val tabName = saved.getOrNull(1) as? String
                val tab = TopTab.entries.firstOrNull { it.name == tabName } ?: TopTab.MACHINES
                Screen.Tabs(tab)
            }
        }
    },
)

@Composable
fun OpenDroidRoot(
    vm: OpenDroidViewModel,
    initialDisplayInstanceId: String? = null,
) {
    var currentScreen by rememberSaveable(stateSaver = ScreenSaver) {
        mutableStateOf<Screen>(
            if (initialDisplayInstanceId != null) Screen.Display(initialDisplayInstanceId) else Screen.Tabs(TopTab.MACHINES),
        )
    }

    LaunchedEffect(initialDisplayInstanceId) {
        if (initialDisplayInstanceId != null) {
            currentScreen = Screen.Display(initialDisplayInstanceId)
        }
    }

    val themeMode by vm.themeMode.collectAsStateWithLifecycle()
    val pendingRoot by vm.pendingRootApproval.collectAsStateWithLifecycle()
    val launchCheck by vm.launchCheck.collectAsStateWithLifecycle()

    BackHandler(
        enabled = when (val s = currentScreen) {
            is Screen.Create, is Screen.Detail -> true
            is Screen.Tabs -> s.tab != TopTab.MACHINES
            is Screen.Display -> false
        },
    ) {
        currentScreen = Screen.Tabs(TopTab.MACHINES)
    }

    OpenDroidTheme(themeMode = themeMode) {
        val wireless by vm.wireless.state.collectAsStateWithLifecycle()
        if (wireless.visible) {
            WirelessSetupScreen(vm.wireless, wireless) {
                vm.wireless.close()
                vm.recheckHostSetup()
            }
            return@OpenDroidTheme
        }
        when (val screen = currentScreen) {
            is Screen.Tabs -> {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    bottomBar = {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 0.dp,
                        ) {
                            for (tab in TopTab.entries) {
                                NavigationBarItem(
                                    selected = screen.tab == tab,
                                    onClick = {
                                        if (tab == TopTab.ABOUT) vm.loadSanitizedReport(null)
                                        if (tab == TopTab.RESOURCES) vm.refreshLocalFiles()
                                        currentScreen = Screen.Tabs(tab)
                                    },
                                    icon = {
                                        Icon(
                                            imageVector = tab.iconProvider(),
                                            contentDescription = tab.label,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    },
                                    label = { Text(tab.label, maxLines = 1, softWrap = false) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    ),
                                )
                            }
                        }
                    },
                ) { innerPadding ->
                    Box(modifier = Modifier.fillMaxSize().padding(bottom = innerPadding.calculateBottomPadding())) {
                        when (screen.tab) {
                            TopTab.MACHINES -> HomeScreen(
                                vm = vm,
                                onOpenCreate = { currentScreen = Screen.Create() },
                                onOpenDetail = { id, tabIdx -> currentScreen = Screen.Detail(id, tabIdx) },
                                onOpenDisplay = { currentScreen = Screen.Display(it) },
                                onOpenResources = {
                                    vm.refreshLocalFiles()
                                    currentScreen = Screen.Tabs(TopTab.RESOURCES)
                                },
                            )

                            TopTab.RESOURCES -> ResourcesScreen(
                                vm = vm,
                                onOpenCreateWithVrom = { vromPath -> currentScreen = Screen.Create(vromPath) },
                            )

                            TopTab.ABOUT -> AboutScreen(vm = vm)
                        }
                    }
                }
            }

            is Screen.Create -> CreateInstanceScreen(
                vm = vm,
                initialLocalVromPath = screen.initialLocalVromPath,
                onBack = { currentScreen = Screen.Tabs(TopTab.MACHINES) },
                onCreated = { newId, autoStart ->
                    currentScreen = if (autoStart) Screen.Display(newId) else Screen.Detail(newId)
                },
            )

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

        launchCheck?.let { check ->
            HostProcessDialog(
                check = check,
                onWireless = vm.wireless::show,
                onPrepare = vm::prepareAndStart,
                onContinue = { vm.completeLaunchCheck(true) },
                onCancel = {
                    vm.completeLaunchCheck(false)
                    if (currentScreen is Screen.Display) currentScreen = Screen.Tabs(TopTab.MACHINES)
                },
            )
        }

        pendingRoot?.let { req ->
            AlertDialog(
                onDismissRequest = { vm.decideRootApproval(req.requestId, RootGrantScope.DENIED) },
                shape = RoundedCornerShape(28.dp),
                icon = {
                    Icon(
                        imageVector = OpenDroidIcons.RootHash,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                },
                title = { Text("Root 授权请求") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${req.packageName}（UID ${req.containerUid}）", style = MaterialTheme.typography.titleSmall)
                        Text(
                            req.commandPreview,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "仅限本次容器运行生效，不影响宿主。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.ONCE) },
                            shape = RoundedCornerShape(50),
                        ) { Text("仅本次") }
                        Button(
                            onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.THIS_RUN) },
                            shape = RoundedCornerShape(50),
                        ) { Text("允许") }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { vm.decideRootApproval(req.requestId, RootGrantScope.DENIED) }) {
                        Text("拒绝")
                    }
                },
            )
        }
    }
}
