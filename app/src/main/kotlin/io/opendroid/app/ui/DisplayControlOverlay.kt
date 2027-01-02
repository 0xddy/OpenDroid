package io.opendroid.app.ui

import android.os.Build
import android.view.KeyEvent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.readProcessLimit
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.instance.InstanceState
import io.opendroid.instance.health.ContainerIncident
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private const val HANDLE_IDLE_DIM_MS = 3200L

internal enum class EdgeHandleStatus { IDLE, SHARING, PAUSED, ALERT }

@Composable
internal fun EdgeControlHandle(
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
internal fun DisplayControlOverlay(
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
internal fun FloatingAlertCapsule(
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
internal fun FloatingHardwarePausedCapsule(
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
internal fun BootOrStoppedView(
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
