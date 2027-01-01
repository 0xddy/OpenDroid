package io.opendroid.bridge.audio

import io.opendroid.engine.api.AudioInputSnapshot
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

interface HostMicrophoneSource {
    fun hasRecordAudioPermission(): Boolean
    fun isMicrophoneMuted(): Boolean
    fun startCapture(
        sampleRateHz: Int,
        onSamplesRead: (frames: Int, peakAbs: Int) -> Unit,
        onError: (EngineErrorCode, String) -> Unit,
    ): Result<Int>

    fun stopCapture()
}

object NoOpHostMicrophoneSource : HostMicrophoneSource {
    override fun hasRecordAudioPermission(): Boolean = false
    override fun isMicrophoneMuted(): Boolean = false
    override fun startCapture(
        sampleRateHz: Int,
        onSamplesRead: (frames: Int, peakAbs: Int) -> Unit,
        onError: (EngineErrorCode, String) -> Unit,
    ): Result<Int> = Result.failure(IllegalStateException("无可用麦克风驱动"))

    override fun stopCapture() = Unit
}

/**
 * Audio & microphone host hardware broker (R08, docs/OpenDroid-DEV.md §6).
 *
 * - Audio output uses Wayondroid's PulseAudio -> AAudio channel.
 * - Microphone input enforces host toggle + RECORD_AUDIO permission + real capture verification:
 *   explicitly surfaces DENIED, BUSY, or system-muted state instead of reporting silent fallback as success.
 * - Immediately tears down active sessions and releases the recorder on reader error so dead sessions
 *   cannot masquerade as live capture.
 */
class AudioHardwareBroker(
    private val permissions: PermissionPolicyManager,
    private val micSource: HostMicrophoneSource = NoOpHostMicrophoneSource,
) : HardwareBroker {
    var onMetricsChanged: () -> Unit = {}


    private data class ActiveMicSession(
        val sessionId: String,
        val runId: String,
        val sampleRateHz: Int,
    )

    private val stateLock = Any()
    private val sessions = ConcurrentHashMap<String, ActiveMicSession>()
    private val sessionSeq = AtomicLong(0L)
    private val acquisitionGen = AtomicLong(0L)
    private val framesRead = AtomicLong(0L)
    private val staleDropped = AtomicLong(0L)

    @Volatile
    private var activeRunId: String? = null

    @Volatile
    private var acceptingAudio: Boolean = false

    @Volatile
    private var negotiatedSampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ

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
    var onSessionsRevoked: ((runId: String, sessionIds: Set<String>, reason: StopReason) -> Unit)? = null

    fun hasActiveSession(sessionId: String): Boolean =
        acceptingAudio && sessions.containsKey(sessionId)

    fun currentAudioInputSnapshot(): AudioInputSnapshot = AudioInputSnapshot(
        active = acceptingAudio && sessions.isNotEmpty(),
        sampleRateHz = negotiatedSampleRateHz,
        channelCount = 1,
        isMutedBySystem = micSource.isMicrophoneMuted(),
        framesRead = framesRead.get(),
        lastErrorCode = lastErrorCode,
        statusMessage = statusMessage,
    )

    override suspend fun open(request: OpenRequest): OpenResult {
        if (request.channel == BridgeChannel.AUDIO_OUTPUT) {
            return OpenResult.Granted(
                sessionId = "audio-out-${sessionSeq.incrementAndGet()}",
                negotiatedParams = mapOf("backend" to "pulse-aaudio", "sampleRateHz" to "48000", "channels" to "2"),
            )
        }
        if (request.channel != BridgeChannel.AUDIO_INPUT) {
            return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "通道不匹配")
        }

        return synchronized(stateLock) {
            if (permissions.isHardwarePausedForBackground(request.instanceId)) {
                lastErrorCode = EngineErrorCode.REVOKED
                statusMessage = "切回后台已释放麦克风，请返回前台手动恢复"
                return@synchronized OpenResult.Rejected(EngineErrorCode.REVOKED, retryable = true, message = statusMessage)
            }
            if (!permissions.hardwareSharePolicy(request.instanceId).microphone) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主未开启麦克风共享"
                return@synchronized OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            if (!micSource.hasRecordAudioPermission()) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主尚未授予录音权限（RECORD_AUDIO）"
                return@synchronized OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = statusMessage)
            }
            if (micSource.isMicrophoneMuted()) {
                lastErrorCode = EngineErrorCode.DENIED
                statusMessage = "宿主系统麦克风处于隐私静音状态，拒绝将静音标记为可用"
                return@synchronized OpenResult.Rejected(EngineErrorCode.DENIED, retryable = true, message = statusMessage)
            }
            val currentRun = activeRunId
            if (currentRun != null && currentRun != request.runId.value) {
                return@synchronized OpenResult.Rejected(EngineErrorCode.BUSY, retryable = true, message = "麦克风会话被其他运行占用")
            }

            val requestedRate = request.requestedRateHz?.takeIf { it in ALLOWED_SAMPLE_RATES } ?: DEFAULT_SAMPLE_RATE_HZ
            val sessionId = "mic-${sessionSeq.incrementAndGet()}"
            val isFirst = sessions.isEmpty()

            if (isFirst) {
                val gen = acquisitionGen.incrementAndGet()
                acceptingAudio = true
                val started = micSource.startCapture(
                    sampleRateHz = requestedRate,
                    onSamplesRead = { frames, _ ->
                        if (acceptingAudio && acquisitionGen.get() == gen && sessions.isNotEmpty()) {
                            framesRead.addAndGet(frames.toLong())
                            onMetricsChanged()
                            if (micSource.isMicrophoneMuted()) {
                                statusMessage = "麦克风已被系统静音（未采集真实语音）"
                            }
                        } else {
                            staleDropped.incrementAndGet()
                            onMetricsChanged()
                        }
                    },
                    onError = { code, msg ->
                        handleDriverError(gen, code, msg)
                    },
                )
                val actualRate = started.getOrElse { err ->
                    if (acquisitionGen.get() == gen) {
                        acquisitionGen.incrementAndGet()
                        acceptingAudio = false
                        runCatching { micSource.stopCapture() }
                    }
                    val msg = err.message ?: "无法打开真机麦克风（可能被其他应用占用）"
                    val code = if (msg.contains("busy", ignoreCase = true) || msg.contains("occupied", ignoreCase = true)) {
                        EngineErrorCode.BUSY
                    } else {
                        EngineErrorCode.START_FAILED
                    }
                    lastErrorCode = code
                    statusMessage = msg
                    return@synchronized OpenResult.Rejected(code, retryable = true, message = msg)
                }
                // Guard against synchronous onError fired inside startCapture before returning success.
                if (acquisitionGen.get() != gen || !acceptingAudio) {
                    val code = lastErrorCode ?: EngineErrorCode.START_FAILED
                    val msg = statusMessage
                    return@synchronized OpenResult.Rejected(code, retryable = true, message = msg)
                }
                negotiatedSampleRateHz = actualRate
                activeRunId = request.runId.value
            }

            sessions[sessionId] = ActiveMicSession(sessionId, request.runId.value, negotiatedSampleRateHz)
            lastErrorCode = null
            pausedReason = null
            statusMessage = "麦克风共享中（单声道 PCM ${negotiatedSampleRateHz} Hz）"

            OpenResult.Granted(
                sessionId = sessionId,
                negotiatedParams = mapOf(
                    "format" to "PCM_16BIT",
                    "channels" to "1",
                    "sampleRateHz" to negotiatedSampleRateHz.toString(),
                ),
            )
        }
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult = synchronized(stateLock) {
        sessions.remove(sessionId)
            ?: return@synchronized CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        if (sessions.isNotEmpty()) {
            return@synchronized CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)
        }
        val elapsed = stopMicLocked(reason)
        CloseResult(sessionId = sessionId, released = true, releaseDurationMs = elapsed)
    }

    override suspend fun revokeAll(runId: String, reason: StopReason) {
        synchronized(stateLock) {
            val hadMatching = sessions.values.any { it.runId == runId } || activeRunId == runId
            if (!hadMatching) return@synchronized
            sessions.entries.removeIf { it.value.runId == runId }
            if (sessions.isEmpty()) {
                stopMicLocked(reason)
            }
        }
    }

    override fun metricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> = mapOf(
        BridgeChannel.AUDIO_INPUT to HardwareChannelMetrics(
            channel = BridgeChannel.AUDIO_INPUT,
            activeSessions = sessions.size,
            deliveredSamples = framesRead.get(),
            droppedSamples = 0L,
            staleDroppedCount = staleDropped.get(),
            lastReleaseDurationMs = lastReleaseDurationMs,
            maxReleaseDurationMs = maxReleaseDurationMs,
            lastErrorCode = lastErrorCode,
            pausedReason = pausedReason,
            statusMessage = statusMessage,
        ),
    )

    private fun handleDriverError(gen: Long, code: EngineErrorCode, msg: String) {
        var affectedRunId: String? = null
        var affectedSessions: Set<String> = emptySet()
        synchronized(stateLock) {
            if (acquisitionGen.get() != gen) return
            acquisitionGen.incrementAndGet()
            acceptingAudio = false
            affectedRunId = activeRunId
            affectedSessions = sessions.keys.toSet()
            sessions.clear()
            activeRunId = null
            runCatching { micSource.stopCapture() }
            lastErrorCode = code
            statusMessage = msg
        }
        val runId = affectedRunId
        if (runId != null && affectedSessions.isNotEmpty()) {
            onSessionsRevoked?.invoke(runId, affectedSessions, StopReason.DISCONNECTED)
        }
    }

    private fun stopMicLocked(reason: StopReason): Long {
        val startNs = System.nanoTime()
        acquisitionGen.incrementAndGet()
        acceptingAudio = false
        activeRunId = null
        runCatching { micSource.stopCapture() }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        lastReleaseDurationMs = elapsedMs
        if (elapsedMs > maxReleaseDurationMs) maxReleaseDurationMs = elapsedMs
        pausedReason = if (reason == StopReason.BACKGROUNDED || reason == StopReason.PERMISSION_REVOKED) reason else null
        statusMessage = when (reason) {
            StopReason.BACKGROUNDED -> "切回后台已释放麦克风"
            StopReason.PERMISSION_REVOKED -> "宿主录音权限已撤销"
            StopReason.USER_DISABLED -> "已关闭麦克风共享"
            StopReason.INSTANCE_STOPPING -> "容器停机已释放麦克风"
            else -> "麦克风共享已停止"
        }
        return elapsedMs
    }

    companion object {
        private const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        private val ALLOWED_SAMPLE_RATES = setOf(8_000, 16_000, 24_000, 44_100, 48_000)
    }
}
