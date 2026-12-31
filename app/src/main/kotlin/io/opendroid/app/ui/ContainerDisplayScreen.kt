package io.opendroid.app.ui

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.theme.OpenDroidColors
import io.opendroid.app.ui.theme.SystemBarAppearance
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import kotlinx.coroutines.delay

@Composable
internal fun ContainerDisplayScreen(
    vm: OpenDroidViewModel,
    instanceId: String,
    onBack: () -> Unit,
    onOpenDetail: (initialTab: Int) -> Unit,
) {
    // Always use light status/nav bar icons over the pure black container display.
    SystemBarAppearance(lightIcons = true)

    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val health by remember(instanceId) { vm.observeHealth(instanceId) }.collectAsStateWithLifecycle()
    val currentState by rememberUpdatedState(state)
    val displaySession = remember(instanceId) { vm.createDisplaySession() }
    var guestWidth by remember(instanceId) { mutableIntStateOf(0) }
    var guestHeight by remember(instanceId) { mutableIntStateOf(0) }
    var guestFrames by remember(instanceId) { mutableLongStateOf(0L) }
    var showOverlayDiag by remember(instanceId) { mutableStateOf(false) }
    var dismissedIncidentId by remember(instanceId) { mutableStateOf<String?>(null) }
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()

    DisposableEffect(instanceId) {
        onDispose { displaySession.close() }
    }

    // Keep one stable polling loop per instanceId so STOPPED -> BOOTING -> RUNNING transitions
    // never bounce-close the DisplayBridge or flicker the SurfaceView.
    LaunchedEffect(instanceId) {
        var opened = false
        var openedRunId: String? = null
        var firstFrameMarked = false
        try {
            while (true) {
                val s = currentState
                val active = s.isActive
                val runId = s.activeRunId
                if (active && runId != null) {
                    if (opened && openedRunId != runId) {
                        displaySession.close()
                        opened = false
                        openedRunId = null
                        firstFrameMarked = false
                        guestFrames = 0L
                    }
                    val fbPath = vm.controller.displayBufferPath(instanceId)
                    if (!opened && !fbPath.isNullOrBlank()) {
                        opened = displaySession.open(fbPath, s.metadata?.refreshHz ?: 60)
                        if (opened) openedRunId = runId
                    }
                    if (opened) {
                        val stats = displaySession.pollStats()
                        if (stats.width > 0 && stats.height > 0) {
                            guestWidth = stats.width
                            guestHeight = stats.height
                        }
                        guestFrames = stats.guestFrames
                        if (stats.framesDrawn > 0L && !firstFrameMarked) {
                            firstFrameMarked = true
                            vm.markFirstFrame(instanceId, runId)
                        }
                    }
                } else if (opened || guestFrames != 0L) {
                    displaySession.close()
                    opened = false
                    openedRunId = null
                    firstFrameMarked = false
                    guestFrames = 0L
                }
                delay(if (opened) 250L else 350L)
            }
        } finally {
            displaySession.close()
        }
    }

    val aspectRatio = when {
        guestWidth > 0 && guestHeight > 0 -> guestWidth.toFloat() / guestHeight.toFloat()
        (state.metadata?.displayWidth ?: 0) > 0 && (state.metadata?.displayHeight ?: 0) > 0 -> {
            val m = state.metadata!!
            m.displayWidth.toFloat() / m.displayHeight.toFloat()
        }
        else -> 9f / 16f
    }

    val showGuestSurface = state.isActive && guestFrames > 0L

    Box(modifier = Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        if (showGuestSurface) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 60.dp),
                contentAlignment = Alignment.Center,
            ) {
                ContainerSurfaceView(
                    onSurfaceReady = { displaySession.attachSurface(it) },
                    onSurfaceDestroyed = { displaySession.detachSurface() },
                    onTouch = { action, index, contacts -> vm.sendTouch(instanceId, action, index, contacts) },
                    modifier = Modifier.aspectRatio(aspectRatio),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 60.dp)
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.isActive) {
                        CircularProgressIndicator(
                            color = OpenDroidColors.Indigo,
                            trackColor = Color(0xFF1F2633),
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                    Text(
                        text = stageTitle(state.status, state.bootStage),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    if (state.isActive) {
                        LinearProgressIndicator(
                            progress = { state.progress.coerceIn(0.15f, 0.95f) },
                            color = OpenDroidColors.Indigo,
                            trackColor = Color(0xFF1F2633),
                            modifier = Modifier.width(200.dp).height(5.dp).clip(RoundedCornerShape(50)),
                        )
                    }
                    Text(
                        text = state.stageMessage.ifBlank { "等待容器首帧输出…" },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB4BCD0),
                    )
                    if (!state.errorMessage.isNullOrBlank()) {
                        Text(
                            text = state.errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF8A80),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = {
                                showOverlayDiag = !showOverlayDiag
                                if (showOverlayDiag) vm.loadRawDebugLog(instanceId)
                            },
                        ) { Text(if (showOverlayDiag) "隐藏调试" else "查看实时调试", color = Color.White) }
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

        val activeAlert = health.latestCriticalIncident
        if (activeAlert != null && activeAlert.id != dismissedIncidentId && state.isActive) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color(0xFF7F1D1D))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "捕获 ${incidentKindLabel(activeAlert.kind)}：${activeAlert.processName}",
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onOpenDetail(3) }) {
                    Text("查看详情", color = Color(0xFFFFE082))
                }
                TextButton(onClick = { dismissedIncidentId = activeAlert.id }) {
                    Text("忽略", color = Color.White)
                }
            }
        } else if (state.hardwarePausedForBackground && state.isActive) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color(0xFF4A3500))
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

        // Sleek bottom control dock
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(60.dp)
                .background(Color(0xFF12151C))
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
            IconButton(onClick = { onOpenDetail(0) }) {
                Icon(Icons.Filled.Settings, contentDescription = "管理设置", tint = Color.White)
            }
            val activeShareCount = state.hardwareShares.activeChannels().size
            TextButton(onClick = {
                if (activeShareCount > 0) vm.revokeAllHardwareShares(instanceId) else onOpenDetail(2)
            }) {
                Icon(
                    Icons.Filled.Security,
                    contentDescription = null,
                    tint = if (activeShareCount > 0) OpenDroidColors.Emerald else Color(0xFF9CA3AF),
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    if (activeShareCount == 0) "硬件" else "共享($activeShareCount)",
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            TextButton(onClick = {
                vm.onHostBackgrounded()
                onBack()
            }) {
                Text("回宿主", color = Color.White, style = MaterialTheme.typography.labelMedium)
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
