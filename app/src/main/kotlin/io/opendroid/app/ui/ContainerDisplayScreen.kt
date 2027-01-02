package io.opendroid.app.ui

import android.Manifest
import android.view.KeyEvent
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.theme.SystemBarAppearance
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.instance.InstanceStatus
import kotlinx.coroutines.delay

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

    val state by vm.observeInstance(instanceId).collectAsStateWithLifecycle()
    val health by remember(instanceId) { vm.observeHealth(instanceId) }.collectAsStateWithLifecycle()
    val displayPrefs by vm.displayPreferences.collectAsStateWithLifecycle()
    val currentState by rememberUpdatedState(state)
    val displaySession = remember(instanceId) { vm.createDisplaySession() }
    val rawDebugLog by vm.rawDebugLogText.collectAsStateWithLifecycle()

    var displayRun by remember(instanceId) { mutableStateOf<String?>(null) }
    var showOverlayDiag by remember(instanceId) { mutableStateOf(false) }
    var dismissedIncidentId by remember(instanceId) { mutableStateOf<String?>(null) }
    var showControlOverlay by remember(instanceId) { mutableStateOf(false) }
    var showFirstGuide by remember(instanceId) { mutableStateOf(false) }
    var surfaceViewRef by remember(instanceId) { mutableStateOf<SurfaceView?>(null) }
    var leaving by remember(instanceId) { mutableStateOf(false) }
    var pendingPermissionChannel by remember(instanceId) { mutableStateOf<BridgeChannel?>(null) }

    val showGuestSurface = state.isActive && displayRun != null && displayRun == state.activeRunId

    var attached by remember(displaySession) { mutableStateOf(false) }
    val runId = state.activeRunId
    if (attached && runId != null && state.status == InstanceStatus.RUNNING) {
        LifecycleResumeEffect(displaySession, runId) {
            vm.displayChanged(instanceId, runId, displaySession, true)
            onPauseOrDispose { vm.displayChanged(instanceId, runId, displaySession, false) }
        }
    }

    val guestWidth = state.metadata?.displayWidth ?: 0
    val guestHeight = state.metadata?.displayHeight ?: 0
    val guestAspect = guestDisplayAspectRatio(guestWidth, guestHeight)
    val lockOrientation = hostOrientationForGuestDisplay(guestWidth, guestHeight)

    // Enter true edge-to-edge immersive mode, lock host orientation to the guest virtual panel's
    // natural orientation so landscape games are not double-rotated, and keep screen awake.
    ImmersiveDisplayEffect(
        keepScreenOn = displayPrefs.keepScreenOn && state.isActive,
        lockOrientation = lockOrientation,
    )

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

    val fbPath = if (state.isActive) vm.displayBufferPath(instanceId) else null
    DisposableEffect(displaySession, runId, fbPath) {
        onDispose {
            displayRun = null
            displaySession.close()
        }
    }
    LaunchedEffect(displaySession, runId, fbPath) {
        if (runId == null || fbPath.isNullOrBlank()) return@LaunchedEffect
        if (displaySession.awaitOpen(fbPath, state.metadata?.refreshHz ?: 60)) {
            displayRun = runId
            displaySession.awaitFirstDraw()
            vm.markFirstFrame(instanceId, runId)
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
                    modifier = if (guestAspect != null) Modifier.aspectRatio(guestAspect) else Modifier.fillMaxSize(),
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
