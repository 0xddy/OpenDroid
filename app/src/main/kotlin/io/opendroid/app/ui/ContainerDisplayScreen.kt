package io.opendroid.app.ui

import android.os.Build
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.instance.InstanceStatus
import io.opendroid.app.readProcessLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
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
    // Always use light status/nav bar icons over the dark container display.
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

    var attached by remember(displaySession) { mutableStateOf(false) }
    val runId = state.activeRunId
    if (attached && runId != null && state.status == InstanceStatus.RUNNING) {
        LifecycleResumeEffect(displaySession, runId) {
            vm.displayChanged(instanceId, runId, displaySession, true)
            onPauseOrDispose { vm.displayChanged(instanceId, runId, displaySession, false) }
        }
    }

    DisposableEffect(instanceId) {
        onDispose { displaySession.close() }
    }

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
    val accentDark = Color(0xFF829BFF)

    Box(modifier = Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        if (showGuestSurface) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 58.dp),
                contentAlignment = Alignment.Center,
            ) {
                ContainerSurfaceView(
                    onSurfaceReady = {
                        displaySession.attachSurface(it)
                        attached = true
                    },
                    onSurfaceDestroyed = {
                        attached = false
                        vm.displayChanged(instanceId, runId, displaySession, false)
                        displaySession.detachSurface()
                    },
                    onTouch = { action, index, contacts -> vm.sendTouch(instanceId, action, index, contacts) },
                    modifier = Modifier.aspectRatio(aspectRatio),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 58.dp)
                    .background(Color(0xFF0B0E13)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.isActive) {
                        CircularProgressIndicator(
                            color = accentDark,
                            trackColor = Color(0xFF1F2633),
                            strokeWidth = 2.8.dp,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                    Text(
                        text = state.status.stageTitle(state.bootStage),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    if (state.isActive) {
                        LinearProgressIndicator(
                            progress = { state.progress.coerceIn(0.15f, 0.95f) },
                            color = accentDark,
                            trackColor = Color(0xFF1F2633),
                            modifier = Modifier
                                .width(180.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(50)),
                        )
                    }
                    Text(
                        text = state.stageMessage.ifBlank { "初始化系统服务" },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9BA4BA),
                    )
                    if (!state.errorMessage.isNullOrBlank()) {
                        val message = state.errorMessage.orEmpty()
                        if (isEngineExit137(message)) {
                            val context = LocalContext.current
                            val hint by produceState<String?>(null, context, message, vm) {
                                value = withContext(Dispatchers.IO) {
                                    childProcessExitHint(
                                        context.readProcessLimit(), Build.MANUFACTURER, vm.wireless.hasVerifiedLimit(),
                                    )
                                }
                            }
                            hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
                        }
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFCA5A5),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(
                            onClick = {
                                showOverlayDiag = !showOverlayDiag
                                if (showOverlayDiag) vm.loadRawDebugLog(instanceId)
                            },
                        ) {
                            Text(if (showOverlayDiag) "隐藏日志" else "调试日志", color = Color(0xFF9BA4BA))
                        }
                        if (!state.isActive) {
                            Button(
                                onClick = { vm.startInstance(instanceId) },
                                shape = RoundedCornerShape(50),
                            ) { Text("重新启动") }
                        }
                    }
                    if (showOverlayDiag) {
                        Text(
                            text = rawDebugLog.takeLast(1600).ifBlank { "等待日志输出…" },
                            color = Color(0xFFCBD5E1),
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
                    .background(Color(0xFF441B1E))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "${incidentKindLabel(activeAlert.kind)} · ${activeAlert.processName}",
                    color = Color(0xFFFFDAD6),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onOpenDetail(3) }) {
                    Text("详情", color = Color(0xFFFDE68A))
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
                    .background(Color(0xFF3B2E0A))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "后台已暂停硬件桥接",
                    color = Color(0xFFFDE68A),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.resumeHardwareAfterForeground(instanceId) }) {
                    Text("恢复", color = Color.White)
                }
                TextButton(onClick = { vm.revokeAllHardwareShares(instanceId) }) {
                    Text("关闭", color = Color(0xFFCBD5E1))
                }
            }
        }

        // Clean semantic bottom dock
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(58.dp)
                .background(Color(0xFF10131A))
                .padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.pressKey(instanceId, KeyEvent.KEYCODE_BACK) }) {
                Icon(OpenDroidIcons.ArrowBack, contentDescription = "返回", tint = Color.White, modifier = Modifier.size(21.dp))
            }
            IconButton(onClick = { vm.pressKey(instanceId, KeyEvent.KEYCODE_HOME) }) {
                Icon(OpenDroidIcons.NavHome, contentDescription = "主页", tint = Color.White, modifier = Modifier.size(21.dp))
            }
            IconButton(onClick = { onOpenDetail(0) }) {
                Icon(OpenDroidIcons.TuneSliders, contentDescription = "管理", tint = Color.White, modifier = Modifier.size(20.dp))
            }
            val activeShareCount = state.hardwareShares.activeChannels().size
            TextButton(onClick = {
                if (activeShareCount > 0) vm.revokeAllHardwareShares(instanceId) else onOpenDetail(2)
            }) {
                Icon(
                    imageVector = OpenDroidIcons.HardwareBridge,
                    contentDescription = "硬件桥接",
                    tint = if (activeShareCount > 0) Color(0xFF4ADE80) else Color(0xFF9BA4BA),
                    modifier = Modifier.size(18.dp),
                )
                if (activeShareCount > 0) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        activeShareCount.toString(),
                        color = Color(0xFF4ADE80),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            IconButton(onClick = {
                vm.pauseHardwareForBackground()
                onBack()
            }) {
                Icon(OpenDroidIcons.ExitToHost, contentDescription = "回宿主", tint = Color(0xFFCBD5E1), modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = {
                vm.stopInstance(instanceId)
                onBack()
            }) {
                Icon(OpenDroidIcons.PowerStop, contentDescription = "停止", tint = Color(0xFFFCA5A5), modifier = Modifier.size(20.dp))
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
