package io.opendroid.bridge.location

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.LocationSample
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

interface HostLocationSource {
    fun hasLocationPermission(): Boolean
    fun isCoarseOnlyPermission(): Boolean
    fun hasAvailableProvider(): Boolean
    fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean
    fun stopUpdates()
}

interface LocationGuestSink {
    suspend fun onLocationSessionStarted(instanceId: InstanceId, isCoarseOnly: Boolean)
    suspend fun onLocationSample(instanceId: InstanceId, sample: LocationSample)
    suspend fun onLocationSessionStopped(instanceId: InstanceId)
}

object NoOpHostLocationSource : HostLocationSource {
    override fun hasLocationPermission(): Boolean = false
    override fun isCoarseOnlyPermission(): Boolean = true
    override fun hasAvailableProvider(): Boolean = false
    override fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean = false
    override fun stopUpdates() = Unit
}

object NoOpLocationGuestSink : LocationGuestSink {
    override suspend fun onLocationSessionStarted(instanceId: InstanceId, isCoarseOnly: Boolean) = Unit
    override suspend fun onLocationSample(instanceId: InstanceId, sample: LocationSample) = Unit
    override suspend fun onLocationSessionStopped(instanceId: InstanceId) = Unit
}

data class RoutedLocationSample(
    val runId: String,
    val sessionId: String,
    val sequence: Long,
    val sample: LocationSample,
)

/**
 * Location & GPS host hardware broker (R05, docs/OpenDroid-DEV.md §§4–5).
 *
 * - Host policy & runtime permission control access; container Root cannot bypass this.
 * - Preserves real accuracy & coarse-only limitation; never fabricates fine fixes or satellite data.
 * - On revoke/background/stop, invalidates sessions first, clears bounded queue, stops host listener,
 *   and removes guest test provider cleanly.
 */
class LocationHardwareBroker(
    private val permissions: PermissionPolicyManager,
    private val source: HostLocationSource = NoOpHostLocationSource,
    private val guestSink: LocationGuestSink = NoOpLocationGuestSink,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
) : HardwareBroker {

    private data class ActiveSession(
        val sessionId: String,
        val instanceId: InstanceId,
        val runId: String,
        val isCoarseOnly: Boolean,
        val startedAtMs: Long,
    )

    private val lock = Mutex()
    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val sessionSeq = AtomicLong(0L)
    private val sampleSeq = AtomicLong(0L)

    @Volatile
    private var activeRunId: String? = null

    @Volatile
    private var activeInstanceId: InstanceId? = null

    @Volatile
    private var acceptingSamples: Boolean = false

    private var queue = Channel<LocationSample>(capacity = QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var deliveryJob: Job? = null

    private val sampleFlow = MutableSharedFlow<RoutedLocationSample>(extraBufferCapacity = 32)
    val routedSamples: SharedFlow<RoutedLocationSample> = sampleFlow.asSharedFlow()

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
        if (request.channel != BridgeChannel.LOCATION) {
            return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "通道不匹配")
        }
        return lock.withLock {
            if (!permissions.hardwareSharePolicy(request.instanceId).location) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主未开启定位共享"
                return@withLock OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            if (!source.hasLocationPermission()) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主尚未授予真机定位权限"
                return@withLock OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            if (!source.hasAvailableProvider()) {
                lastErrorCode = EngineErrorCode.UNSUPPORTED
                statusMessage = "真机未开启定位服务或无可用定位来源"
                return@withLock OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = true, message = statusMessage)
            }
            val currentRun = activeRunId
            if (currentRun != null && currentRun != request.runId.value) {
                return@withLock OpenResult.Rejected(EngineErrorCode.BUSY, retryable = true, message = "定位会话被其他运行占用")
            }

            val coarseOnly = source.isCoarseOnlyPermission()
            val minIntervalMs = request.requestedRateHz
                ?.takeIf { it > 0 }
                ?.let { (1000L / it).coerceAtLeast(500L) }
                ?: DEFAULT_MIN_INTERVAL_MS

            val isFirstSubscriber = sessions.isEmpty()
            val sessionId = "loc-${sessionSeq.incrementAndGet()}"
            val session = ActiveSession(
                sessionId = sessionId,
                instanceId = request.instanceId,
                runId = request.runId.value,
                isCoarseOnly = coarseOnly,
                startedAtMs = System.currentTimeMillis(),
            )

            if (isFirstSubscriber) {
                queue = Channel(capacity = QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                activeRunId = request.runId.value
                activeInstanceId = request.instanceId
                acceptingSamples = true
                val started = source.startUpdates(minIntervalMs) { sample ->
                    onRawHostLocation(sample)
                }
                if (!started) {
                    acceptingSamples = false
                    activeRunId = null
                    activeInstanceId = null
                    lastErrorCode = EngineErrorCode.UNSUPPORTED
                    statusMessage = "无法启动宿主定位监听"
                    return@withLock OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = true, message = statusMessage)
                }
                runCatching { guestSink.onLocationSessionStarted(request.instanceId, coarseOnly) }
                startDeliveryLoop(request.instanceId, request.runId.value)
            }

            sessions[sessionId] = session
            lastErrorCode = null
            pausedReason = null
            statusMessage = if (coarseOnly) "定位共享中（仅获大致位置精度）" else "定位共享中（等待新定位…）"

            OpenResult.Granted(
                sessionId = sessionId,
                negotiatedParams = mapOf(
                    "precision" to if (coarseOnly) "coarse" else "fine",
                    "minIntervalMs" to minIntervalMs.toString(),
                ),
            )
        }
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult = lock.withLock {
        val removed = sessions.remove(sessionId)
        if (removed == null) {
            return@withLock CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        }
        if (sessions.isNotEmpty()) {
            return@withLock CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        }
        val elapsed = stopHardwareLocked(removed.instanceId, reason)
        CloseResult(sessionId = sessionId, released = true, releaseDurationMs = elapsed)
    }

    override suspend fun revokeAll(runId: String, reason: StopReason) {
        lock.withLock {
            val matching = sessions.values.filter { it.runId == runId }
            if (matching.isEmpty() && activeRunId != runId) return@withLock
            val instanceId = matching.firstOrNull()?.instanceId ?: activeInstanceId
            sessions.entries.removeIf { it.value.runId == runId }
            if (sessions.isEmpty() && instanceId != null) {
                stopHardwareLocked(instanceId, reason)
            }
        }
    }

    override fun metricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> = mapOf(
        BridgeChannel.LOCATION to HardwareChannelMetrics(
            channel = BridgeChannel.LOCATION,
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

    private fun onRawHostLocation(sample: LocationSample) {
        if (!acceptingSamples || sessions.isEmpty()) {
            staleDroppedCount.incrementAndGet()
            return
        }
        val enforced = if (source.isCoarseOnlyPermission() && !sample.isCoarseOnly) {
            sample.copy(isCoarseOnly = true)
        } else {
            sample
        }
        val result = queue.trySend(enforced)
        if (!result.isSuccess) {
            droppedCount.incrementAndGet()
        }
    }

    private fun startDeliveryLoop(instanceId: InstanceId, runId: String) {
        deliveryJob?.cancel()
        val localQueue = queue
        deliveryJob = scope.launch {
            for (sample in localQueue) {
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
                statusMessage = if (sample.isCoarseOnly) {
                    "定位共享中（仅大致位置，精度约 ${sample.accuracyMeters.toInt()} m）"
                } else {
                    "定位共享中（${sample.provider}，精度约 ${sample.accuracyMeters.toInt()} m）"
                }
                for (session in activeList) {
                    sampleFlow.tryEmit(RoutedLocationSample(runId, session.sessionId, seq, sample))
                }
                runCatching { guestSink.onLocationSample(instanceId, sample) }
            }
        }
    }

    private suspend fun stopHardwareLocked(instanceId: InstanceId, reason: StopReason): Long {
        val startNs = System.nanoTime()
        // Invalidate session acceptance first so no new samples enter or exit after revoke.
        acceptingSamples = false
        activeRunId = null
        activeInstanceId = null
        queue.close()
        deliveryJob?.cancel()
        deliveryJob = null

        runCatching { source.stopUpdates() }
        runCatching { guestSink.onLocationSessionStopped(instanceId) }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        lastReleaseDurationMs = elapsedMs
        if (elapsedMs > maxReleaseDurationMs) maxReleaseDurationMs = elapsedMs
        pausedReason = if (reason == StopReason.BACKGROUNDED || reason == StopReason.PERMISSION_REVOKED) reason else null
        statusMessage = when (reason) {
            StopReason.BACKGROUNDED -> "切回后台已暂停定位共享"
            StopReason.PERMISSION_REVOKED -> "宿主定位权限已撤销"
            StopReason.USER_DISABLED -> "已关闭定位共享"
            StopReason.INSTANCE_STOPPING -> "容器停机已释放定位"
            else -> "定位共享已停止"
        }
        return elapsedMs
    }

    companion object {
        private const val QUEUE_CAPACITY = 16
        private const val DEFAULT_MIN_INTERVAL_MS = 1000L
    }
}
