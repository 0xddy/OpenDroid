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
import kotlinx.coroutines.withTimeoutOrNull

interface HostLocationSource {
    fun hasLocationPermission(): Boolean
    fun isCoarseOnlyPermission(): Boolean
    fun hasAvailableProvider(): Boolean
    fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean
    fun stopUpdates()
}

interface LocationGuestSink {
    suspend fun onLocationSessionStarted(instanceId: InstanceId, isCoarseOnly: Boolean): Result<Unit>
    suspend fun onLocationSample(instanceId: InstanceId, sample: LocationSample): Result<Unit>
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
    override suspend fun onLocationSessionStarted(instanceId: InstanceId, isCoarseOnly: Boolean): Result<Unit> =
        Result.success(Unit)

    override suspend fun onLocationSample(instanceId: InstanceId, sample: LocationSample): Result<Unit> =
        Result.success(Unit)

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
 * - Enforces host toggle, background pause state, and runtime permission inside open().
 * - Tags each host listener registration with a monotonic acquisition generation so stale
 *   callbacks from previous sessions cannot enter a newly started session.
 * - Releases host LocationManager immediately and runs guest provider teardown off the critical path
 *   with a bounded timeout so camera/microphone revocation is never delayed.
 */
class LocationHardwareBroker(
    private val permissions: PermissionPolicyManager,
    private val source: HostLocationSource = NoOpHostLocationSource,
    private val guestSink: LocationGuestSink = NoOpLocationGuestSink,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
) : HardwareBroker {
    var onMetricsChanged: () -> Unit = {}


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
    private val acquisitionGen = AtomicLong(0L)

    @Volatile
    private var activeRunId: String? = null

    @Volatile
    private var activeInstanceId: InstanceId? = null

    @Volatile
    private var acceptingSamples: Boolean = false

    private var queue: Channel<LocationSample>? = null
    private var deliveryJob: Job? = null

    private val sampleFlow = MutableSharedFlow<RoutedLocationSample>(extraBufferCapacity = 32)
    val routedSamples: SharedFlow<RoutedLocationSample> = sampleFlow.asSharedFlow()

    private val deliveredCount = AtomicLong(0L)
    private val droppedCount = AtomicLong(0L)
    private val staleDroppedCount = AtomicLong(0L)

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

    fun hasActiveSession(sessionId: String): Boolean = sessions.containsKey(sessionId)

    override suspend fun open(request: OpenRequest): OpenResult {
        if (request.channel != BridgeChannel.LOCATION) {
            return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "通道不匹配")
        }
        return lock.withLock {
            if (permissions.isHardwarePausedForBackground(request.instanceId)) {
                lastErrorCode = EngineErrorCode.REVOKED
                statusMessage = "切回后台已暂停定位共享，请返回前台手动恢复"
                return@withLock OpenResult.Rejected(EngineErrorCode.REVOKED, retryable = true, message = statusMessage)
            }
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
                val sinkStart = runCatching {
                    guestSink.onLocationSessionStarted(request.instanceId, coarseOnly)
                }.getOrElse { Result.failure(it) }
                if (sinkStart.isFailure) {
                    val msg = sinkStart.exceptionOrNull()?.message ?: "容器侧定位提供器初始化失败"
                    lastErrorCode = EngineErrorCode.START_FAILED
                    statusMessage = msg
                    return@withLock OpenResult.Rejected(EngineErrorCode.START_FAILED, retryable = true, message = msg)
                }

                val gen = acquisitionGen.incrementAndGet()
                val localQueue = Channel<LocationSample>(capacity = QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                queue = localQueue
                activeRunId = request.runId.value
                activeInstanceId = request.instanceId
                acceptingSamples = true

                val started = source.startUpdates(minIntervalMs) { sample ->
                    onRawHostLocation(gen, localQueue, sample)
                }
                if (!started) {
                    acquisitionGen.incrementAndGet()
                    acceptingSamples = false
                    activeRunId = null
                    activeInstanceId = null
                    localQueue.close()
                    queue = null
                    scope.launch {
                        withTimeoutOrNull(GUEST_CLEANUP_TIMEOUT_MS) {
                            runCatching { guestSink.onLocationSessionStopped(request.instanceId) }
                        }
                    }
                    lastErrorCode = EngineErrorCode.UNSUPPORTED
                    statusMessage = "无法启动宿主定位监听"
                    return@withLock OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = true, message = statusMessage)
                }
                startDeliveryLoop(request.instanceId, request.runId.value, gen, localQueue)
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
            lastReleaseDurationMs = lastReleaseDurationMs,
            maxReleaseDurationMs = maxReleaseDurationMs,
            lastErrorCode = lastErrorCode,
            pausedReason = pausedReason,
            statusMessage = statusMessage,
        ),
    )

    private fun onRawHostLocation(generation: Long, targetQueue: Channel<LocationSample>, sample: LocationSample) {
        if (!acceptingSamples || acquisitionGen.get() != generation || sessions.isEmpty()) {
            staleDroppedCount.incrementAndGet()
            onMetricsChanged()
            return
        }
        val enforced = if (source.isCoarseOnlyPermission() && !sample.isCoarseOnly) {
            sample.copy(isCoarseOnly = true)
        } else {
            sample
        }
        if (!targetQueue.trySend(enforced).isSuccess) {
            droppedCount.incrementAndGet()
            onMetricsChanged()
        }
    }

    private fun startDeliveryLoop(
        instanceId: InstanceId,
        runId: String,
        generation: Long,
        localQueue: Channel<LocationSample>,
    ) {
        deliveryJob?.cancel()
        deliveryJob = scope.launch {
            for (sample in localQueue) {
                if (!acceptingSamples || acquisitionGen.get() != generation || activeRunId != runId) {
                    staleDroppedCount.incrementAndGet()
                    onMetricsChanged()
                    continue
                }
                val activeList = sessions.values.filter { it.runId == runId }
                if (activeList.isEmpty()) {
                    staleDroppedCount.incrementAndGet()
                    onMetricsChanged()
                    continue
                }
                val sinkResult = runCatching {
                    guestSink.onLocationSample(instanceId, sample)
                }.getOrElse { Result.failure(it) }
                if (sinkResult.isFailure) {
                    droppedCount.incrementAndGet()
                    onMetricsChanged()
                    lastErrorCode = EngineErrorCode.UNKNOWN
                    statusMessage = sinkResult.exceptionOrNull()?.message ?: "向容器注入定位失败"
                    continue
                }
                val seq = sampleSeq.incrementAndGet()
                deliveredCount.incrementAndGet()
                onMetricsChanged()
                lastErrorCode = null
                statusMessage = if (sample.isCoarseOnly) {
                    "定位共享中（仅大致位置，精度约 ${sample.accuracyMeters.toInt()} m）"
                } else {
                    "定位共享中（${sample.provider}，精度约 ${sample.accuracyMeters.toInt()} m）"
                }
                for (session in activeList) {
                    sampleFlow.tryEmit(RoutedLocationSample(runId, session.sessionId, seq, sample))
                }
            }
        }
    }

    private fun stopHardwareLocked(instanceId: InstanceId, reason: StopReason): Long {
        val startNs = System.nanoTime()
        // Advance generation and reject new samples immediately before unregistering host listener.
        acquisitionGen.incrementAndGet()
        acceptingSamples = false
        activeRunId = null
        activeInstanceId = null
        queue?.close()
        queue = null
        deliveryJob?.cancel()
        deliveryJob = null

        runCatching { source.stopUpdates() }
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

        // Remove guest test provider asynchronously with bounded timeout so slow guest IPC never blocks other channels.
        scope.launch {
            withTimeoutOrNull(GUEST_CLEANUP_TIMEOUT_MS) {
                runCatching { guestSink.onLocationSessionStopped(instanceId) }
            }
        }
        return elapsedMs
    }

    companion object {
        private const val QUEUE_CAPACITY = 16
        private const val DEFAULT_MIN_INTERVAL_MS = 1000L
        private const val GUEST_CLEANUP_TIMEOUT_MS = 1500L
    }
}
