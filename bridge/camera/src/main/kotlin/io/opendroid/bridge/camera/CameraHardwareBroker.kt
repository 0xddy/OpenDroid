package io.opendroid.bridge.camera

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CameraFrameSummary
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class CameraPreviewBuffer(
    val width: Int,
    val height: Int,
    val crFirst: Boolean,
    val nv21Bytes: ByteArray,
    val sequence: Long,
)

interface HostCameraSource {
    fun hasCameraPermission(): Boolean
    fun enumerateLenses(): List<CameraLensInfo>
    suspend fun openLens(
        cameraId: String,
        onFrame: (CameraFrameSummary) -> Unit,
        onError: (EngineErrorCode, String) -> Unit,
    ): Result<CameraLensInfo>

    fun latestPreviewBuffer(): CameraPreviewBuffer? = null

    suspend fun capturePhoto(quality: Int = 85, orientationDeg: Int = 0): Result<ByteArray>

    /** Closes active camera device and returns release duration in milliseconds. */
    suspend fun closeLens(timeoutMs: Long = 1000L): Result<Long>
}

object NoOpHostCameraSource : HostCameraSource {
    override fun hasCameraPermission(): Boolean = false
    override fun enumerateLenses(): List<CameraLensInfo> = emptyList()
    override suspend fun openLens(
        cameraId: String,
        onFrame: (CameraFrameSummary) -> Unit,
        onError: (EngineErrorCode, String) -> Unit,
    ): Result<CameraLensInfo> = Result.failure(IllegalStateException("无可用真机相机"))

    override suspend fun capturePhoto(quality: Int, orientationDeg: Int): Result<ByteArray> =
        Result.failure(IllegalStateException("相机未打开"))

    override suspend fun closeLens(timeoutMs: Long): Result<Long> = Result.success(0L)
}

data class RoutedCameraFrame(
    val runId: String,
    val sessionId: String,
    val frame: CameraFrameSummary,
)

/**
 * Camera2 host hardware broker (R07, docs/OpenDroid-DEV.md §6).
 *
 * - Advertises only verified host lenses from enumerateLenses().
 * - Strictly closes old lens before opening new lens during switchLens() so frames never mix.
 * - Tracks CLOSE_TIMEOUT (> 1000 ms) and pauses new opens until camera device is confirmed released.
 * - Tears down active session immediately on driver disconnect/fatal error so stale frames are never served.
 */
class CameraHardwareBroker(
    private val permissions: PermissionPolicyManager,
    private val source: HostCameraSource = NoOpHostCameraSource,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) : HardwareBroker {
    var onMetricsChanged: () -> Unit = {}


    private data class ActiveCameraSession(
        val sessionId: String,
        val runId: String,
        var lens: CameraLensInfo,
    )

    private val lock = Mutex()
    private val sessionSeq = AtomicLong(0L)
    private val deliveredCount = AtomicLong(0L)
    private val droppedCount = AtomicLong(0L)
    private val staleDroppedCount = AtomicLong(0L)

    private val session = MutableStateFlow<ActiveCameraSession?>(null)
    private var activeSession: ActiveCameraSession?
        get() = session.value
        set(value) { session.value = value }
    private val previewGeneration = MutableStateFlow(0L)

    suspend fun awaitRelease() {
        session.first { it == null }
    }

    // Conflate notifications, not image data. Slow receivers see only the
    // newest buffer, with ownership rechecked after every suspension.
    fun previewFrames(sessionId: String): Flow<CameraPreviewBuffer> =
        previewGeneration.mapNotNull { latestPreviewBuffer(sessionId) }
            .distinctUntilChangedBy { it.sequence }

    @Volatile
    private var acceptingFrames: Boolean = false

    @Volatile
    private var closeTimedOut: Boolean = false

    @Volatile
    private var lastReleaseDurationMs: Long = 0L

    @Volatile
    private var maxReleaseDurationMs: Long = 0L

    @Volatile
    private var lastErrorCode: EngineErrorCode? = null

    @Volatile
    private var pausedReason: StopReason? = null

    @Volatile
    private var statusMessage: String = "未开启"

    @Volatile
    var onSessionTerminated: ((runId: String, sessionId: String, reason: StopReason) -> Unit)? = null

    private val frameFlow = MutableSharedFlow<RoutedCameraFrame>(extraBufferCapacity = MAX_BUFFERED_FRAMES)
    val routedFrames: SharedFlow<RoutedCameraFrame> = frameFlow.asSharedFlow()

    fun hasActiveSession(sessionId: String): Boolean =
        acceptingFrames && activeSession?.sessionId == sessionId

    fun latestPreviewBuffer(sessionId: String): CameraPreviewBuffer? {
        val current = activeSession ?: return null
        if (!acceptingFrames || current.sessionId != sessionId) return null
        return source.latestPreviewBuffer()
    }

    fun availableLenses(): List<CameraLensInfo> =
        if (source.hasCameraPermission()) source.enumerateLenses() else emptyList()

    override suspend fun open(request: OpenRequest): OpenResult {
        if (request.channel != BridgeChannel.CAMERA) {
            return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "通道不匹配")
        }
        return lock.withLock {
            if (permissions.isHardwarePausedForBackground(request.instanceId)) {
                lastErrorCode = EngineErrorCode.REVOKED
                statusMessage = "切回后台已释放相机，请返回前台手动恢复"
                return@withLock OpenResult.Rejected(EngineErrorCode.REVOKED, retryable = true, message = statusMessage)
            }
            if (!permissions.hardwareSharePolicy(request.instanceId).camera) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主未开启相机共享"
                return@withLock OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            if (!source.hasCameraPermission()) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主尚未授予相机权限"
                return@withLock OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            if (closeTimedOut) {
                val recovery = source.closeLens(CLOSE_TIMEOUT_MS)
                if (recovery.isSuccess) {
                    closeTimedOut = false
                } else {
                    lastErrorCode = EngineErrorCode.CLOSE_TIMEOUT
                    statusMessage = "上一次相机释放超时，设备尚未恢复"
                    return@withLock OpenResult.Rejected(EngineErrorCode.CLOSE_TIMEOUT, retryable = true, message = statusMessage)
                }
            }
            if (activeSession != null) {
                lastErrorCode = EngineErrorCode.BUSY
                return@withLock OpenResult.Rejected(EngineErrorCode.BUSY, retryable = true, message = "真机相机正在使用中")
            }

            val lenses = source.enumerateLenses()
            if (lenses.isEmpty()) {
                lastErrorCode = EngineErrorCode.UNSUPPORTED
                statusMessage = "当前设备未枚举到可用摄像头"
                return@withLock OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = statusMessage)
            }

            val requestedCameraId = request.parameters["cameraId"]?.trim()?.takeIf { it.isNotEmpty() }
            val requestedFacing = request.parameters["facing"]
                ?.let { runCatching { CameraLensFacing.valueOf(it.uppercase()) }.getOrNull() }
            val chosen = requestedCameraId?.let { id -> lenses.firstOrNull { it.cameraId == id } }
                ?: requestedFacing?.let { f -> lenses.firstOrNull { it.facing == f } }
                ?: lenses.firstOrNull { it.facing == CameraLensFacing.BACK }
                ?: lenses.first()

            val sessionId = "cam-${sessionSeq.incrementAndGet()}"
            val runId = request.runId.value
            acceptingFrames = true
            try {
                val opened = source.openLens(
                    cameraId = chosen.cameraId,
                    onFrame = { frame -> onFrameArrived(sessionId, runId, chosen.cameraId, frame) },
                    onError = { code, msg -> onDriverFatalError(sessionId, runId, code, msg) },
                )
                opened.fold(
                    onSuccess = { lens ->
                        activeSession = ActiveCameraSession(sessionId, runId, lens)
                        lastErrorCode = null
                        pausedReason = null
                        statusMessage = "相机预览中（${facingLabel(lens.facing)} ${lens.previewWidth}x${lens.previewHeight}）"
                        OpenResult.Granted(
                            sessionId = sessionId,
                            negotiatedParams = mapOf(
                                "cameraId" to lens.cameraId,
                                "facing" to lens.facing.name,
                                "width" to lens.previewWidth.toString(),
                                "height" to lens.previewHeight.toString(),
                                "orientation" to lens.sensorOrientation.toString(),
                            ),
                        )
                    },
                    onFailure = { err ->
                        acceptingFrames = false
                        val msg = err.message ?: "无法打开真机摄像头"
                        val code = if (msg.contains("busy", ignoreCase = true) || msg.contains("in use", ignoreCase = true)) {
                            EngineErrorCode.BUSY
                        } else {
                            EngineErrorCode.START_FAILED
                        }
                        lastErrorCode = code
                        statusMessage = msg
                        OpenResult.Rejected(code, retryable = true, message = msg)
                    },
                )
            } finally {
                if (activeSession?.sessionId != sessionId) {
                    acceptingFrames = false
                }
            }
        }
    }

    suspend fun switchLens(sessionId: String, targetFacing: CameraLensFacing): Result<CameraLensInfo> = lock.withLock {
        val current = activeSession
        if (current == null || current.sessionId != sessionId) {
            return@withLock Result.failure(IllegalStateException("相机已关闭或会话已过期"))
        }
        val lenses = source.enumerateLenses()
        val nextLens = lenses.firstOrNull { it.facing == targetFacing }
            ?: return@withLock Result.failure(IllegalStateException("未找到${facingLabel(targetFacing)}摄像头"))

        // DEV §6: Strictly close old lens before opening new lens so frames never interleave.
        acceptingFrames = false
        val closeResult = source.closeLens(CLOSE_TIMEOUT_MS)
        if (closeResult.isFailure) {
            closeTimedOut = true
            activeSession = null
            lastErrorCode = EngineErrorCode.CLOSE_TIMEOUT
            statusMessage = "切换镜头时旧镜头释放超时"
            return@withLock Result.failure(IllegalStateException(statusMessage))
        }

        acceptingFrames = true
        var switchedOk = false
        try {
            val reopened = source.openLens(
                cameraId = nextLens.cameraId,
                onFrame = { frame -> onFrameArrived(sessionId, current.runId, nextLens.cameraId, frame) },
                onError = { code, msg -> onDriverFatalError(sessionId, current.runId, code, msg) },
            )
            reopened.onSuccess { lens ->
                current.lens = lens
                switchedOk = true
                lastErrorCode = null
                statusMessage = "相机预览中（${facingLabel(lens.facing)} ${lens.previewWidth}x${lens.previewHeight}）"
            }.onFailure {
                acceptingFrames = false
                activeSession = null
                lastErrorCode = EngineErrorCode.BUSY
                statusMessage = it.message ?: "切换镜头失败"
            }
        } finally {
            if (!switchedOk) {
                acceptingFrames = false
                activeSession = null
            }
        }
    }

    suspend fun capturePhoto(
        sessionId: String,
        quality: Int = 85,
        orientationDeg: Int = 0,
    ): Result<ByteArray> = lock.withLock {
        val current = activeSession
        if (current == null || current.sessionId != sessionId || !acceptingFrames) {
            return@withLock Result.failure(IllegalStateException("相机未处于有效预览会话"))
        }
        val clampedQuality = quality.coerceIn(50, 100)
        val normalizedOrientation = ((orientationDeg % 360) + 360) % 360
        source.capturePhoto(clampedQuality, normalizedOrientation)
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult = lock.withLock {
        val current = activeSession
        if (current == null || current.sessionId != sessionId) {
            return@withLock CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        }
        releaseCameraLocked(sessionId, reason)
    }

    override suspend fun revokeAll(runId: String, reason: StopReason) {
        lock.withLock {
            val current = activeSession ?: return@withLock
            if (current.runId != runId) return@withLock
            releaseCameraLocked(current.sessionId, reason)
        }
    }

    override fun metricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> = mapOf(
        BridgeChannel.CAMERA to HardwareChannelMetrics(
            channel = BridgeChannel.CAMERA,
            activeSessions = if (activeSession != null && acceptingFrames) 1 else 0,
            deliveredSamples = deliveredCount.get(),
            droppedSamples = droppedCount.get(),
            staleDroppedCount = staleDroppedCount.get(),
            lastReleaseDurationMs = lastReleaseDurationMs,
            maxReleaseDurationMs = maxReleaseDurationMs,
            lastErrorCode = lastErrorCode,
            pausedReason = pausedReason,
            statusMessage = statusMessage,
        ),
    )

    private fun onDriverFatalError(sessionId: String, runId: String, code: EngineErrorCode, msg: String) {
        lastErrorCode = code
        statusMessage = msg
        val current = activeSession
        if (current == null || current.sessionId != sessionId) return
        // Immediately stop serving frames from the failed session even before async close completes.
        acceptingFrames = false
        scope.launch {
            val terminated = lock.withLock {
                val cur = activeSession
                if (cur == null || cur.sessionId != sessionId) {
                    false
                } else {
                    releaseCameraLocked(sessionId, StopReason.DISCONNECTED)
                    lastErrorCode = code
                    statusMessage = msg
                    true
                }
            }
            if (terminated) {
                onSessionTerminated?.invoke(runId, sessionId, StopReason.DISCONNECTED)
            }
        }
    }

    private fun onFrameArrived(sessionId: String, runId: String, expectedCameraId: String, frame: CameraFrameSummary) {
        val current = activeSession
        if (!acceptingFrames || current == null || current.sessionId != sessionId || current.lens.cameraId != expectedCameraId) {
            staleDroppedCount.incrementAndGet()
            onMetricsChanged()
            return
        }
        previewGeneration.update { it + 1 }
        if (frameFlow.tryEmit(RoutedCameraFrame(runId, sessionId, frame))) {
            deliveredCount.incrementAndGet()
            onMetricsChanged()
        } else {
            droppedCount.incrementAndGet()
            onMetricsChanged()
        }
    }

    private suspend fun releaseCameraLocked(sessionId: String, reason: StopReason): CloseResult {
        acceptingFrames = false
        activeSession = null
        val startNs = System.nanoTime()
        val closeResult = source.closeLens(CLOSE_TIMEOUT_MS)
        val measuredMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val elapsedMs = closeResult.getOrDefault(measuredMs)
        lastReleaseDurationMs = elapsedMs
        if (elapsedMs > maxReleaseDurationMs) maxReleaseDurationMs = elapsedMs

        return if (closeResult.isSuccess && elapsedMs <= CLOSE_TIMEOUT_MS) {
            closeTimedOut = false
            pausedReason = if (reason == StopReason.BACKGROUNDED || reason == StopReason.PERMISSION_REVOKED) reason else null
            statusMessage = when (reason) {
                StopReason.BACKGROUNDED -> "切回后台已释放真机相机"
                StopReason.PERMISSION_REVOKED -> "宿主相机权限已撤销"
                StopReason.USER_DISABLED -> "已关闭相机共享"
                StopReason.INSTANCE_STOPPING -> "容器停机已释放相机"
                else -> "相机共享已停止"
            }
            CloseResult(sessionId = sessionId, released = true, releaseDurationMs = elapsedMs)
        } else {
            closeTimedOut = true
            lastErrorCode = EngineErrorCode.CLOSE_TIMEOUT
            statusMessage = "相机释放超时（>${CLOSE_TIMEOUT_MS}ms），已暂停新会话"
            CloseResult(
                sessionId = sessionId,
                released = false,
                releaseDurationMs = elapsedMs,
                errorCode = EngineErrorCode.CLOSE_TIMEOUT,
            )
        }
    }

    private fun facingLabel(facing: CameraLensFacing): String = when (facing) {
        CameraLensFacing.BACK -> "后置"
        CameraLensFacing.FRONT -> "前置"
        CameraLensFacing.EXTERNAL -> "外接"
    }

    companion object {
        const val MAX_BUFFERED_FRAMES = 3
        const val CLOSE_TIMEOUT_MS = 1000L
    }
}
