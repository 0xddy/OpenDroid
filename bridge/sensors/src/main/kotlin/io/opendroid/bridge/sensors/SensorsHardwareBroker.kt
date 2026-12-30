package io.opendroid.bridge.sensors

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.MotionSample
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface HostMotionSensorSource {
    fun hasGyroscope(): Boolean
    fun hasAccelerometer(): Boolean
    fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean
    fun stop()
}

object NoOpHostMotionSensorSource : HostMotionSensorSource {
    override fun hasGyroscope(): Boolean = false
    override fun hasAccelerometer(): Boolean = false
    override fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean = false
    override fun stop() = Unit
}

data class RoutedMotionSample(
    val runId: String,
    val sessionId: String,
    val sequence: Long,
    val sample: MotionSample,
)

/**
 * Gyroscope & accelerometer host hardware broker (R06, docs/OpenDroid-DEV.md §5).
 *
 * - Controlled by independent host motion toggle (no Android runtime dialog required).
 * - Uses bounded event queue dropping oldest samples on congestion and counting drops.
 * - Preserves device axes, units (rad/s & m/s^2), and raw SensorEvent.timestamp nanoseconds.
 */
class SensorsHardwareBroker(
    private val permissions: PermissionPolicyManager,
    private val source: HostMotionSensorSource = NoOpHostMotionSensorSource,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
) : HardwareBroker {

    private data class ActiveSession(
        val sessionId: String,
        val runId: String,
        val rateHz: Int,
    )

    private val lock = Mutex()
    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val sessionSeq = AtomicLong(0L)
    private val sampleSeq = AtomicLong(0L)

    @Volatile
    private var activeRunId: String? = null

    @Volatile
    private var acceptingSamples: Boolean = false

    @Volatile
    private var negotiatedRateHz: Int = 0

    private var queue = Channel<MotionSample>(capacity = QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var deliveryJob: Job? = null

    private val sampleFlow = MutableSharedFlow<RoutedMotionSample>(extraBufferCapacity = 128)
    val routedSamples: SharedFlow<RoutedMotionSample> = sampleFlow.asSharedFlow()

    private val queuedApprox = AtomicLong(0L)
    private val deliveredCount = AtomicLong(0L)
    private val droppedCount = AtomicLong(0L)
    private val staleDroppedCount = AtomicLong(0L)
    private val afterRevokeCount = AtomicLong(0L)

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

    override suspend fun open(request: OpenRequest): OpenResult {
        if (request.channel != BridgeChannel.MOTION_SENSORS) {
            return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "通道不匹配")
        }
        return lock.withLock {
            if (!permissions.hardwareSharePolicy(request.instanceId).motionSensors) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主未开启运动传感器共享"
                return@withLock OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            val hasGyro = source.hasGyroscope()
            val hasAccel = source.hasAccelerometer()
            if (!hasGyro && !hasAccel) {
                lastErrorCode = EngineErrorCode.UNSUPPORTED
                statusMessage = "当前设备缺少陀螺仪与加速度计"
                return@withLock OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = statusMessage)
            }
            val currentRun = activeRunId
            if (currentRun != null && currentRun != request.runId.value) {
                return@withLock OpenResult.Rejected(EngineErrorCode.BUSY, retryable = true, message = "传感器会话被其他运行占用")
            }

            val rateHz = (request.requestedRateHz ?: DEFAULT_RATE_HZ).coerceIn(MIN_RATE_HZ, MAX_RATE_HZ)
            val sessionId = "motion-${sessionSeq.incrementAndGet()}"
            val isFirst = sessions.isEmpty()

            if (isFirst || rateHz > negotiatedRateHz) {
                if (!isFirst) {
                    runCatching { source.stop() }
                } else {
                    queue = Channel(capacity = QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                    queuedApprox.set(0L)
                    activeRunId = request.runId.value
                    acceptingSamples = true
                    startDeliveryLoop(request.runId.value)
                }
                val started = source.start(rateHz) { sample -> onRawSample(sample) }
                if (!started) {
                    if (isFirst) stopHardwareLocked(StopReason.ERROR)
                    lastErrorCode = EngineErrorCode.UNSUPPORTED
                    statusMessage = "无法注册真机运动传感器监听"
                    return@withLock OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = true, message = statusMessage)
                }
                negotiatedRateHz = rateHz
            }

            sessions[sessionId] = ActiveSession(sessionId, request.runId.value, rateHz)
            lastErrorCode = null
            pausedReason = null
            val sensorLabel = buildList {
                if (hasGyro) add("陀螺仪")
                if (hasAccel) add("加速度计")
            }.joinToString("+")
            statusMessage = "运动共享中（$sensorLabel · ${negotiatedRateHz} Hz）"

            OpenResult.Granted(
                sessionId = sessionId,
                negotiatedParams = mapOf(
                    "negotiatedRateHz" to negotiatedRateHz.toString(),
                    "gyroscope" to hasGyro.toString(),
                    "accelerometer" to hasAccel.toString(),
                ),
            )
        }
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult = lock.withLock {
        val removed = sessions.remove(sessionId)
            ?: return@withLock CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        if (sessions.isNotEmpty()) {
            return@withLock CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        }
        val elapsed = stopHardwareLocked(reason)
        CloseResult(sessionId = sessionId, released = true, releaseDurationMs = elapsed)
    }

    override suspend fun revokeAll(runId: String, reason: StopReason) {
        lock.withLock {
            val hadMatching = sessions.values.any { it.runId == runId } || activeRunId == runId
            if (!hadMatching) return@withLock
            sessions.entries.removeIf { it.value.runId == runId }
            if (sessions.isEmpty()) {
                stopHardwareLocked(reason)
            }
        }
    }

    override fun metricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> = mapOf(
        BridgeChannel.MOTION_SENSORS to HardwareChannelMetrics(
            channel = BridgeChannel.MOTION_SENSORS,
            activeSessions = sessions.size,
            deliveredSamples = deliveredCount.get(),
            droppedSamples = droppedCount.get(),
            staleDroppedCount = staleDroppedCount.get(),
            samplesAfterRevoke = afterRevokeCount.get(),
            lastReleaseDurationMs = lastReleaseDurationMs,
            maxReleaseDurationMs = maxReleaseDurationMs,
            lastErrorCode = lastErrorCode,
            pausedReason = pausedReason,
            statusMessage = statusMessage,
        ),
    )

    private fun onRawSample(sample: MotionSample) {
        if (!acceptingSamples || sessions.isEmpty()) {
            staleDroppedCount.incrementAndGet()
            return
        }
        // Track bounded queue overflow accurately when DROP_OLDEST evicts an unconsumed item.
        if (queuedApprox.incrementAndGet() > QUEUE_CAPACITY) {
            queuedApprox.decrementAndGet()
            droppedCount.incrementAndGet()
        }
        val sendResult = queue.trySend(sample)
        if (!sendResult.isSuccess) {
            queuedApprox.decrementAndGet()
            droppedCount.incrementAndGet()
        }
    }

    private fun startDeliveryLoop(runId: String) {
        deliveryJob?.cancel()
        val localQueue = queue
        deliveryJob = scope.launch {
            for (sample in localQueue) {
                queuedApprox.updateAndGet { if (it > 0) it - 1 else 0 }
                if (!acceptingSamples || activeRunId != runId) {
                    staleDroppedCount.incrementAndGet()
                    continue
                }
                val activeList = sessions.values.filter { it.runId == runId }
                if (activeList.isEmpty()) {
                    staleDroppedCount.incrementAndGet()
                    continue
                }
                val seq = sampleSeq.incrementAndGet()
                deliveredCount.incrementAndGet()
                for (session in activeList) {
                    sampleFlow.tryEmit(RoutedMotionSample(runId, session.sessionId, seq, sample))
                }
            }
        }
    }

    private fun stopHardwareLocked(reason: StopReason): Long {
        val startNs = System.nanoTime()
        acceptingSamples = false
        activeRunId = null
        negotiatedRateHz = 0
        queue.close()
        queuedApprox.set(0L)
        deliveryJob?.cancel()
        deliveryJob = null
        runCatching { source.stop() }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        lastReleaseDurationMs = elapsedMs
        if (elapsedMs > maxReleaseDurationMs) maxReleaseDurationMs = elapsedMs
        pausedReason = if (reason == StopReason.BACKGROUNDED) reason else null
        statusMessage = when (reason) {
            StopReason.BACKGROUNDED -> "切回后台已暂停运动传感器"
            StopReason.USER_DISABLED -> "已关闭运动传感器共享"
            StopReason.INSTANCE_STOPPING -> "容器停机已释放传感器"
            else -> "运动传感器共享已停止"
        }
        return elapsedMs
    }

    companion object {
        const val QUEUE_CAPACITY = 64
        private const val MIN_RATE_HZ = 1
        private const val MAX_RATE_HZ = 50
        private const val DEFAULT_RATE_HZ = 50
    }
}
