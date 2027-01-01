package io.opendroid.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.readProcessLimit
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.SystemBarAppearance
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.health.ContainerIncident
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private const val HANDLE_IDLE_DIM_MS = 3200L
private const val FIRST_GUIDE_DURATION_MS = 5000L

@Composable
internal fun ContainerDisplayScreen(
    vm: OpenDroidViewModel,
    instanceId: String,
    onBack: () -> Unit,
    onOpenDetail: (initialTab: Int) -> Unit,
) {
    // Always use light status/nav bar icons when transient host bars are revealed over the VM.
    SystemBarAppearance(lightIcons = true)

    val state by vm.controller.observe(instanceId).collectAsStateWithLifecycle()
    val health by remember(instanceId) { vm.observeHealth(instanceId) }.collectAsStateWithLifecycle()
    val displayPrefs by vm.displayPreferences.collectAsStateWithLifecycle()
    val currentState by rememberUpdatedState(state)
    val displaySession = remember(instanceId) { vm.createDisplaySession() }
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()

    var guestFrames by remember(instanceId) { mutableLongStateOf(0L) }
    var showOverlayDiag by remember(instanceId) { mutableStateOf(false) }
    var dismissedIncidentId by remember(instanceId) { mutableStateOf<String?>(null) }
    var showControlOverlay by remember(instanceId) { mutableStateOf(false) }
    var showFirstGuide by remember(instanceId) { mutableStateOf(false) }
    var surfaceViewRef by remember(instanceId) { mutableStateOf<SurfaceView?>(null) }
    var leaving by remember(instanceId) { mutableStateOf(false) }
    var pendingPermissionChannel by remember(instanceId) { mutableStateOf<BridgeChannel?>(null) }

    val showGuestSurface = state.isActive && guestFrames > 0L

    var attached by remember(displaySession) { mutableStateOf(false) }
    val runId = state.activeRunId
    if (attached && runId != null && state.status == InstanceStatus.RUNNING) {
        LifecycleResumeEffect(displaySession, runId) {
            vm.displayChanged(instanceId, runId, displaySession, true)
            onPauseOrDispose { vm.displayChanged(instanceId, runId, displaySession, false) }
        }
    }

    // Enter true edge-to-edge immersive mode and keep screen awake while the VM display is shown.
    ImmersiveDisplayEffect(keepScreenOn = displayPrefs.keepScreenOn && state.isActive)

    val requestHwPermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val channel = pendingPermissionChannel
        pendingPermissionChannel = null
        if (channel == null) return@rememberLauncherForActivityResult
        val granted = when (channel) {
            BridgeChannel.LOCATION -> results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            BridgeChannel.CAMERA -> results[Manifest.permission.CAMERA] == true
            BridgeChannel.AUDIO_INPUT -> results[Manifest.permission.RECORD_AUDIO] == true
            else -> true
        }
        if (granted) {
            val nextPolicy = when (channel) {
                BridgeChannel.LOCATION -> currentState.hardwareShares.copy(location = true)
                BridgeChannel.CAMERA -> currentState.hardwareShares.copy(camera = true)
                BridgeChannel.AUDIO_INPUT -> currentState.hardwareShares.copy(microphone = true)
                else -> currentState.hardwareShares
            }
            vm.updateHardwareShares(instanceId, nextPolicy)
        } else {
            val label = when (channel) {
                BridgeChannel.LOCATION -> "定位"
                BridgeChannel.CAMERA -> "相机"
                BridgeChannel.AUDIO_INPUT -> "麦克风"
                else -> "硬件"
            }
            vm.showBanner("未授予${label}权限")
        }
    }

    val toggleHardwareChannel: (BridgeChannel) -> Unit = { channel ->
        val current = state.hardwareShares
        when (channel) {
            BridgeChannel.LOCATION -> {
                if (current.location) {
                    vm.updateHardwareShares(instanceId, current.copy(location = false))
                } else if (vm.hasAnyLocationPermission()) {
                    vm.updateHardwareShares(instanceId, current.copy(location = true))
                } else {
                    pendingPermissionChannel = BridgeChannel.LOCATION
                    requestHwPermissions.launch(
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                    )
                }
            }

            BridgeChannel.MOTION_SENSORS -> {
                vm.updateHardwareShares(instanceId, current.copy(motionSensors = !current.motionSensors))
            }

            BridgeChannel.CAMERA -> {
                if (current.camera) {
                    vm.updateHardwareShares(instanceId, current.copy(camera = false))
                } else if (vm.hasPermissions(arrayOf(Manifest.permission.CAMERA))) {
                    vm.updateHardwareShares(instanceId, current.copy(camera = true))
                } else {
                    pendingPermissionChannel = BridgeChannel.CAMERA
                    requestHwPermissions.launch(arrayOf(Manifest.permission.CAMERA))
                }
            }

            BridgeChannel.AUDIO_INPUT -> {
                if (current.microphone) {
                    vm.updateHardwareShares(instanceId, current.copy(microphone = false))
                } else if (vm.hasPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))) {
                    vm.updateHardwareShares(instanceId, current.copy(microphone = true))
                } else {
                    pendingPermissionChannel = BridgeChannel.AUDIO_INPUT
                    requestHwPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                }
            }

            BridgeChannel.AUDIO_OUTPUT -> Unit
        }
    }

    val minimizeWithSnapshot: (() -> Unit) -> Unit = { after ->
        if (!leaving) {
            leaving = true
            showControlOverlay = false
            val targetView = if (showGuestSurface) surfaceViewRef else null
            captureSurfaceSnapshot(targetView) { bmp ->
                vm.saveDisplaySnapshot(instanceId, bmp)
                vm.pauseHardwareForBackground()
                after()
            }
        }
    }

    // Route host back gesture directly into the guest while running; close overlay first if visible.
    BackHandler(enabled = true) {
        when {
            showControlOverlay -> showControlOverlay = false
            showGuestSurface -> vm.pressKey(instanceId, KeyEvent.KEYCODE_BACK)
            else -> minimizeWithSnapshot(onBack)
        }
    }

    // Route physical volume keys directly to the guest while fullscreen is active.
    val overlayOpenState by rememberUpdatedState(showControlOverlay)
    val surfaceReadyState by rememberUpdatedState(showGuestSurface)
    DisposableEffect(instanceId, vm) {
        val keyHandler: (KeyEvent) -> Boolean = handler@{ event ->
            if (!surfaceReadyState || overlayOpenState || !GuestKeyRouter.isGuestVolumeKey(event.keyCode)) {
                return@handler false
            }
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    vm.sendHardwareKey(instanceId, event.keyCode, down = true)
                }
                KeyEvent.ACTION_UP -> vm.sendHardwareKey(instanceId, event.keyCode, down = false)
            }
            true
        }
        GuestKeyRouter.handler = keyHandler
        onDispose {
            if (GuestKeyRouter.handler === keyHandler) GuestKeyRouter.handler = null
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

    // Show a brief one-time interaction guide the first time the user enters fullscreen.
    LaunchedEffect(showGuestSurface, displayPrefs.seenFullscreenGuide) {
        if (showGuestSurface && !displayPrefs.seenFullscreenGuide) {
            showFirstGuide = true
            vm.markFullscreenGuideSeen()
            delay(FIRST_GUIDE_DURATION_MS)
            showFirstGuide = false
        }
    }

    val activeAlert = health.latestCriticalIncident?.takeIf { it.id != dismissedIncidentId && state.isActive }
    val activeShareCount = state.hardwareShares.activeChannels().size
    val handleStatus = when {
        activeAlert != null -> EdgeHandleStatus.ALERT
        state.hardwarePausedForBackground && state.isActive -> EdgeHandleStatus.PAUSED
        activeShareCount > 0 && state.isActive -> EdgeHandleStatus.SHARING
        else -> EdgeHandleStatus.IDLE
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (showGuestSurface) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (displayPrefs.avoidCutout) {
                            Modifier.windowInsetsPadding(WindowInsets.displayCutout)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                ContainerSurfaceView(
                    onViewReady = { surfaceViewRef = it },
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
                    onThreeFingerTap = { showControlOverlay = !showControlOverlay },
                    onTwoFingerTopSwipeDown = { vm.expandGuestNotifications(instanceId) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            BootOrStoppedView(
                vm = vm,
                instanceId = instanceId,
                state = state,
                showOverlayDiag = showOverlayDiag,
                rawDebugLog = rawDebugLog,
                onToggleDiag = {
                    showOverlayDiag = !showOverlayDiag
                    if (showOverlayDiag) vm.loadRawDebugLog(instanceId)
                },
                onBack = { minimizeWithSnapshot(onBack) },
                onStop = {
                    vm.stopInstance(instanceId)
                    onBack()
                },
            )
        }

        // Non-intrusive top floating status capsules (positioned safely below cutout & guest status bar).
        if (showGuestSurface && !showControlOverlay) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = 36.dp, start = 14.dp, end = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activeAlert != null) {
                    FloatingAlertCapsule(
                        incident = activeAlert,
                        onOpenDetail = { minimizeWithSnapshot { onOpenDetail(3) } },
                        onDismiss = { dismissedIncidentId = activeAlert.id },
                    )
                } else if (state.hardwarePausedForBackground && state.isActive) {
                    FloatingHardwarePausedCapsule(
                        onResume = { vm.resumeHardwareAfterForeground(instanceId) },
                        onDisable = { vm.revokeAllHardwareShares(instanceId) },
                    )
                }

                AnimatedVisibility(
                    visible = showFirstGuide,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0xE6141923),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                        modifier = Modifier.clickable { showFirstGuide = false },
                    ) {
                        Text(
                            text = if (displayPrefs.edgeHandleEnabled) {
                                "贴边微胶囊呼出控制台 · 侧滑返回虚拟机 · 顶部双指下拉拉通知栏"
                            } else {
                                "三指轻触呼出控制台 · 侧滑返回虚拟机 · 顶部双指下拉拉通知栏"
                            },
                            color = Color(0xFFE2E8F0),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }

        // Sleek edge micro-capsule for one-handed access to host controls without shrinking the VM.
        if (showGuestSurface && displayPrefs.edgeHandleEnabled && !showControlOverlay) {
            EdgeControlHandle(
                onRightEdge = displayPrefs.edgeHandleOnRight,
                yFraction = displayPrefs.edgeHandleYFraction,
                status = handleStatus,
                onOpenOverlay = { showControlOverlay = true },
                onPositionChanged = { onRight, yFrac ->
                    vm.updateDisplayPreferences {
                        it.copy(edgeHandleOnRight = onRight, edgeHandleYFraction = yFrac)
                    }
                },
            )
        }

        // OpenDroid Floating Control Overlay (lives above running SurfaceView with zero teardown).
        AnimatedVisibility(
            visible = showControlOverlay && showGuestSurface,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(140)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.46f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { showControlOverlay = false },
            )
        }

        AnimatedVisibility(
            visible = showControlOverlay && showGuestSurface,
            enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
            exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 14.dp),
        ) {
            DisplayControlOverlay(
                state = state,
                displayPrefs = displayPrefs,
                hasIncidentAlert = activeAlert != null || health.totalIncidentCount > 0,
                onDismiss = { showControlOverlay = false },
                onExpandGuestShade = {
                    showControlOverlay = false
                    vm.expandGuestNotifications(instanceId)
                },
                onGuestKey = { keyCode ->
                    showControlOverlay = false
                    vm.pressKey(instanceId, keyCode)
                },
                onToggleHardware = toggleHardwareChannel,
                onRevokeAllHardware = { vm.revokeAllHardwareShares(instanceId) },
                onToggleAvoidCutout = {
                    vm.updateDisplayPreferences { it.copy(avoidCutout = !it.avoidCutout) }
                },
                onOpenDetail = { tab ->
                    minimizeWithSnapshot { onOpenDetail(tab) }
                },
                onMinimizeToHost = { minimizeWithSnapshot(onBack) },
                onStopInstance = {
                    showControlOverlay = false
                    vm.stopInstance(instanceId)
                    onBack()
                },
            )
        }
    }
}

private enum class EdgeHandleStatus { IDLE, SHARING, PAUSED, ALERT }

@Composable
private fun EdgeControlHandle(
    onRightEdge: Boolean,
    yFraction: Float,
    status: EdgeHandleStatus,
    onOpenOverlay: () -> Unit,
    onPositionChanged: (onRight: Boolean, yFraction: Float) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    var dragging by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }
    var liveYFraction by remember(yFraction) { mutableFloatStateOf(yFraction) }
    var liveOnRight by remember(onRightEdge) { mutableStateOf(onRightEdge) }

    val currentOnOpen by rememberUpdatedState(onOpenOverlay)
    val currentOnPosChanged by rememberUpdatedState(onPositionChanged)

    LaunchedEffect(dragging, status, liveOnRight, liveYFraction) {
        if (dragging) {
            dimmed = false
        } else {
            dimmed = false
            delay(HANDLE_IDLE_DIM_MS)
            dimmed = true
        }
    }

    val handleAlpha by animateFloatAsState(
        targetValue = when {
            dragging -> 0.96f
            dimmed && status == EdgeHandleStatus.IDLE -> 0.34f
            dimmed -> 0.56f
            else -> 0.82f
        },
        animationSpec = tween(260),
        label = "edgeHandleAlpha",
    )

    val dotColor = when (status) {
        EdgeHandleStatus.ALERT -> Color(0xFFFCA5A5)
        EdgeHandleStatus.PAUSED -> Color(0xFFFBBF24)
        EdgeHandleStatus.SHARING -> Color(0xFF4ADE80)
        EdgeHandleStatus.IDLE -> Color.White.copy(alpha = 0.55f)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val maxHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val hitHeightDp = 84.dp
        val hitHeightPx = with(density) { hitHeightDp.toPx() }
        val openThresholdPx = with(density) { 26.dp.toPx() }
        val yOffsetPx = (liveYFraction * maxHeightPx - hitHeightPx * 0.5f)
            .coerceIn(maxHeightPx * 0.12f, (maxHeightPx * 0.84f - hitHeightPx).coerceAtLeast(0f))

        Box(
            modifier = Modifier
                .align(if (liveOnRight) Alignment.TopEnd else Alignment.TopStart)
                .offset { IntOffset(0, yOffsetPx.roundToInt()) }
                .width(22.dp)
                .height(hitHeightDp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            currentOnOpen()
                        },
                    )
                }
                .pointerInput(maxHeightPx, liveOnRight) {
                    var totalDragX = 0f
                    var totalDragY = 0f
                    var openedByDrag = false
                    detectDragGestures(
                        onDragStart = {
                            dragging = true
                            totalDragX = 0f
                            totalDragY = 0f
                            openedByDrag = false
                        },
                        onDragCancel = { dragging = false },
                        onDragEnd = {
                            dragging = false
                            if (!openedByDrag) {
                                currentOnPosChanged(liveOnRight, liveYFraction)
                            }
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            if (openedByDrag) return@detectDragGestures
                            totalDragX += dragAmount.x
                            totalDragY += dragAmount.y
                            val inwardPull = if (liveOnRight) -totalDragX else totalDragX
                            // Quick inward horizontal pull opens the control panel immediately.
                            if (inwardPull >= openThresholdPx && abs(totalDragX) > abs(totalDragY) * 1.35f) {
                                openedByDrag = true
                                dragging = false
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                currentOnOpen()
                                return@detectDragGestures
                            }
                            val nextY = (liveYFraction + dragAmount.y / maxHeightPx).coerceIn(0.15f, 0.82f)
                            liveYFraction = nextY
                        },
                    )
                },
            contentAlignment = if (liveOnRight) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            val pillShape = if (liveOnRight) {
                RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp)
            } else {
                RoundedCornerShape(topEnd = 10.dp, bottomEnd = 10.dp)
            }
            Box(
                modifier = Modifier
                    .width(if (dragging) 7.dp else 5.dp)
                    .height(if (dragging) 60.dp else 52.dp)
                    .alpha(handleAlpha)
                    .clip(pillShape)
                    .background(Color(0xD91E2433))
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(
                    modifier = Modifier
                        .size(if (status == EdgeHandleStatus.IDLE) 3.dp else 4.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
        }
    }
}

@Composable
private fun DisplayControlOverlay(
    state: InstanceState,
    displayPrefs: DisplayPreferences,
    hasIncidentAlert: Boolean,
    onDismiss: () -> Unit,
    onExpandGuestShade: () -> Unit,
    onGuestKey: (Int) -> Unit,
    onToggleHardware: (BridgeChannel) -> Unit,
    onRevokeAllHardware: () -> Unit,
    onToggleAvoidCutout: () -> Unit,
    onOpenDetail: (tabIndex: Int) -> Unit,
    onMinimizeToHost: () -> Unit,
    onStopInstance: () -> Unit,
) {
    val activeChannels = state.hardwareShares.activeChannels()
    val meta = state.metadata
    val title = meta?.name ?: state.instanceId
    val subtitle = "Android ${meta?.androidVersion ?: "13"} · Vulkan GPU"

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = Color(0xF2161B26),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
        shadowElevation = 18.dp,
        modifier = Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF4ADE80)),
                    )
                    Column {
                        Text(
                            text = title,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitle,
                            color = Color(0xFF9BA4BA),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                        )
                    }
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = OpenDroidIcons.CloseX,
                        contentDescription = "关闭控制台",
                        tint = Color(0xFFCBD5E1),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Row 1: Guest System Actions (Notification Shade + Navigation fallback)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OverlayActionTile(
                    icon = OpenDroidIcons.GuestNotificationBell,
                    label = "通知栏",
                    accent = true,
                    onClick = onExpandGuestShade,
                    modifier = Modifier.weight(1f),
                )
                OverlayActionTile(
                    icon = OpenDroidIcons.ArrowBack,
                    label = "返回",
                    onClick = { onGuestKey(KeyEvent.KEYCODE_BACK) },
                    modifier = Modifier.weight(1f),
                )
                OverlayActionTile(
                    icon = OpenDroidIcons.NavHome,
                    label = "主页",
                    onClick = { onGuestKey(KeyEvent.KEYCODE_HOME) },
                    modifier = Modifier.weight(1f),
                )
                OverlayActionTile(
                    icon = OpenDroidIcons.NavRecents,
                    label = "多任务",
                    onClick = { onGuestKey(KeyEvent.KEYCODE_APP_SWITCH) },
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 2: Direct Host Hardware Bridge Toggles (no need to leave fullscreen)
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (state.hardwarePausedForBackground) "真机硬件共享（已暂停）" else "真机硬件共享",
                        color = Color(0xFF9BA4BA),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    if (activeChannels.isNotEmpty()) {
                        Text(
                            text = "全部停止",
                            color = Color(0xFFFCA5A5),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable(onClick = onRevokeAllHardware)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    HardwareChip(
                        icon = OpenDroidIcons.BridgeLocation,
                        label = "定位",
                        enabled = state.hardwareShares.location,
                        paused = state.hardwarePausedForBackground,
                        onClick = { onToggleHardware(BridgeChannel.LOCATION) },
                        modifier = Modifier.weight(1f),
                    )
                    HardwareChip(
                        icon = OpenDroidIcons.BridgeSensors,
                        label = "传感器",
                        enabled = state.hardwareShares.motionSensors,
                        paused = state.hardwarePausedForBackground,
                        onClick = { onToggleHardware(BridgeChannel.MOTION_SENSORS) },
                        modifier = Modifier.weight(1f),
                    )
                    HardwareChip(
                        icon = OpenDroidIcons.BridgeCamera,
                        label = "相机",
                        enabled = state.hardwareShares.camera,
                        paused = state.hardwarePausedForBackground,
                        onClick = { onToggleHardware(BridgeChannel.CAMERA) },
                        modifier = Modifier.weight(1f),
                    )
                    HardwareChip(
                        icon = OpenDroidIcons.BridgeMic,
                        label = "麦克风",
                        enabled = state.hardwareShares.microphone,
                        paused = state.hardwarePausedForBackground,
                        onClick = { onToggleHardware(BridgeChannel.AUDIO_INPUT) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Row 3: Quick Settings & Detail Jump
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SecondaryMiniChip(
                    label = if (displayPrefs.avoidCutout) "避让挖孔：开" else "避让挖孔：关",
                    highlighted = displayPrefs.avoidCutout,
                    onClick = onToggleAvoidCutout,
                    modifier = Modifier.weight(1f),
                )
                SecondaryMiniChip(
                    label = "实例管理",
                    highlighted = false,
                    onClick = { onOpenDetail(0) },
                    modifier = Modifier.weight(1f),
                )
                SecondaryMiniChip(
                    label = if (hasIncidentAlert) "运行告警" else "健康日志",
                    highlighted = hasIncidentAlert,
                    danger = hasIncidentAlert,
                    onClick = { onOpenDetail(3) },
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 4: Inside -> Outside Primary Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onMinimizeToHost,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF829BFF),
                        contentColor = Color(0xFF0D1A4A),
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1.3f).height(42.dp),
                ) {
                    Icon(OpenDroidIcons.ExitToHost, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("最小化回宿主", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = onStopInstance,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF441B1E),
                        contentColor = Color(0xFFFCA5A5),
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f).height(42.dp),
                ) {
                    Icon(OpenDroidIcons.PowerStop, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("停止容器", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun OverlayActionTile(
    icon: ImageVector,
    label: String,
    accent: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (accent) Color(0xFF263566) else Color(0xFF222836),
        border = if (accent) BorderStroke(1.dp, Color(0xFF829BFF).copy(alpha = 0.4f)) else null,
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (accent) Color(0xFFDCE4FF) else Color(0xFFE2E8F0),
                modifier = Modifier.size(19.dp),
            )
            Text(
                text = label,
                color = if (accent) Color(0xFFDCE4FF) else Color(0xFFCBD5E1),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun HardwareChip(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    paused: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        enabled && paused -> Color(0xFF3B2E0A)
        enabled -> Color(0xFF163322)
        else -> Color(0xFF202634)
    }
    val fg = when {
        enabled && paused -> Color(0xFFFDE68A)
        enabled -> Color(0xFF86EFAC)
        else -> Color(0xFF9BA4BA)
    }
    val borderColor = when {
        enabled && paused -> Color(0xFFFBBF24).copy(alpha = 0.45f)
        enabled -> Color(0xFF4ADE80).copy(alpha = 0.45f)
        else -> Color.White.copy(alpha = 0.08f)
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(imageVector = icon, contentDescription = label, tint = fg, modifier = Modifier.size(16.dp))
            Text(label, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun SecondaryMiniChip(
    label: String,
    highlighted: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        danger -> Color(0xFF441B1E)
        highlighted -> Color(0xFF263566)
        else -> Color(0xFF202634)
    }
    val fg = when {
        danger -> Color(0xFFFFDAD6)
        highlighted -> Color(0xFFDCE4FF)
        else -> Color(0xFFCBD5E1)
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = bg,
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(label, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun FloatingAlertCapsule(
    incident: ContainerIncident,
    onOpenDetail: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0xEE441B1E),
        border = BorderStroke(1.dp, Color(0xFFFCA5A5).copy(alpha = 0.4f)),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${incidentKindLabel(incident.kind)} · ${incident.processName}",
                color = Color(0xFFFFDAD6),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            TextButton(
                onClick = onOpenDetail,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) {
                Text("详情", color = Color(0xFFFDE68A), style = MaterialTheme.typography.labelSmall)
            }
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) {
                Text("忽略", color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun FloatingHardwarePausedCapsule(
    onResume: () -> Unit,
    onDisable: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0xEE3B2E0A),
        border = BorderStroke(1.dp, Color(0xFFFBBF24).copy(alpha = 0.45f)),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "后台已暂停硬件桥接",
                color = Color(0xFFFDE68A),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
            TextButton(
                onClick = onResume,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) {
                Text("恢复", color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
            }
            TextButton(
                onClick = onDisable,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) {
                Text("关闭", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun BootOrStoppedView(
    vm: OpenDroidViewModel,
    instanceId: String,
    state: InstanceState,
    showOverlayDiag: Boolean,
    rawDebugLog: String,
    onToggleDiag: () -> Unit,
    onBack: () -> Unit,
    onStop: () -> Unit,
) {
    val accentDark = Color(0xFF829BFF)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0E13))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) {
                Icon(OpenDroidIcons.ArrowBack, contentDescription = "返回", tint = Color(0xFFCBD5E1), modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("返回", color = Color(0xFFCBD5E1))
            }
            if (state.isActive) {
                TextButton(onClick = onStop) {
                    Text("停止容器", color = Color(0xFFFCA5A5))
                }
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(28.dp),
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
                                context.readProcessLimit(),
                                Build.MANUFACTURER,
                                vm.wireless.hasVerifiedLimit(),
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
                TextButton(onClick = onToggleDiag) {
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

@Composable
private fun ImmersiveDisplayEffect(keepScreenOn: Boolean) {
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    DisposableEffect(view, lifecycleOwner) {
        val window = view.context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevCutoutMode = window?.attributes?.layoutInDisplayCutoutMode

        fun applyImmersive() {
            window?.let { w ->
                val attrs = w.attributes
                attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                w.attributes = attrs
            }
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        }

        applyImmersive()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                applyImmersive()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (window != null && prevCutoutMode != null) {
                val attrs = window.attributes
                attrs.layoutInDisplayCutoutMode = prevCutoutMode
                window.attributes = attrs
            }
        }
    }
}

private fun captureSurfaceSnapshot(view: SurfaceView?, onDone: (Bitmap?) -> Unit) {
    if (view == null || view.width <= 1 || view.height <= 1 || !view.holder.surface.isValid) {
        onDone(null)
        return
    }
    val completed = AtomicBoolean(false)
    val handler = Handler(Looper.getMainLooper())
    val bmp = Bitmap.createBitmap(
        (view.width / 2).coerceAtLeast(1),
        (view.height / 2).coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val finish: (Bitmap?) -> Unit = { resultBmp ->
        if (completed.compareAndSet(false, true)) {
            if (resultBmp == null && !bmp.isRecycled) bmp.recycle()
            onDone(resultBmp)
        }
    }
    handler.postDelayed({ finish(null) }, 350L)
    runCatching {
        PixelCopy.request(
            view,
            bmp,
            { result -> finish(if (result == PixelCopy.SUCCESS) bmp else null) },
            handler,
        )
    }.onFailure { finish(null) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun ContainerSurfaceView(
    onViewReady: (SurfaceView) -> Unit,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTouch: (TouchAction, Int, List<TouchContact>) -> Unit,
    onThreeFingerTap: () -> Unit,
    onTwoFingerTopSwipeDown: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewReadyCb by rememberUpdatedState(onViewReady)
    val readyCb by rememberUpdatedState(onSurfaceReady)
    val destroyedCb by rememberUpdatedState(onSurfaceDestroyed)
    val touchCb by rememberUpdatedState(onTouch)
    val threeFingerCb by rememberUpdatedState(onThreeFingerTap)
    val twoFingerTopCb by rememberUpdatedState(onTwoFingerTopSwipeDown)

    AndroidView(
        factory = { ctx ->
            val tracker = DisplayGestureTracker(density = ctx.resources.displayMetrics.density)
            SurfaceView(ctx).apply {
                viewReadyCb(this)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = readyCb(holder.surface)
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) = destroyedCb()
                })
                setOnTouchListener { view, event ->
                    val w = view.width
                    val h = view.height
                    if (w <= 0 || h <= 0) return@setOnTouchListener true

                    val samples = List(event.pointerCount) { idx ->
                        TouchPointerSample(
                            id = event.getPointerId(idx),
                            x = event.getX(idx),
                            y = event.getY(idx),
                        )
                    }
                    val contacts = samples.map { s ->
                        TouchContact(
                            id = s.id,
                            normalizedX = (s.x / w.toFloat()).coerceIn(0f, 1f),
                            normalizedY = (s.y / h.toFloat()).coerceIn(0f, 1f),
                        )
                    }

                    when (tracker.onEvent(event.actionMasked, event.eventTime, h, samples)) {
                        DisplayGestureOutcome.TWO_FINGER_TOP_SWIPE_DOWN -> {
                            touchCb(TouchAction.CANCEL, 0, contacts)
                            twoFingerTopCb()
                        }

                        DisplayGestureOutcome.THREE_FINGER_TAP -> {
                            touchCb(TouchAction.CANCEL, 0, contacts)
                            threeFingerCb()
                        }

                        DisplayGestureOutcome.SWALLOW -> Unit

                        DisplayGestureOutcome.FORWARD_TO_GUEST -> {
                            val action = when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> TouchAction.DOWN
                                MotionEvent.ACTION_UP -> TouchAction.UP
                                MotionEvent.ACTION_MOVE -> TouchAction.MOVE
                                MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
                                MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
                                MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
                                else -> null
                            }
                            if (action != null) {
                                touchCb(action, event.actionIndex, contacts)
                            }
                        }
                    }
                    true
                }
            }
        },
        modifier = modifier,
    )
}
