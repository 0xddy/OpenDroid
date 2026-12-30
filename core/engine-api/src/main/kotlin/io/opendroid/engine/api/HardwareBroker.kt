package io.opendroid.engine.api

import kotlinx.serialization.Serializable

@Serializable
enum class StopReason {
    USER_DISABLED,
    BACKGROUNDED,
    PERMISSION_REVOKED,
    INSTANCE_STOPPING,
    DISCONNECTED,
    ERROR,
}

@Serializable
enum class MotionSensorKind {
    GYROSCOPE,
    ACCELEROMETER,
}

@Serializable
enum class CameraLensFacing {
    BACK,
    FRONT,
    EXTERNAL,
}

@Serializable
data class LocationSample(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val provider: String,
    val isCoarseOnly: Boolean,
    val timestampMs: Long,
    val altitudeMeters: Double? = null,
    val speedMetersPerSec: Float? = null,
    val bearingDegrees: Float? = null,
)

@Serializable
data class MotionSample(
    val sensor: MotionSensorKind,
    val x: Float,
    val y: Float,
    val z: Float,
    val accuracy: Int,
    val timestampNs: Long,
    val unit: String = if (sensor == MotionSensorKind.GYROSCOPE) "rad/s" else "m/s^2",
)

@Serializable
data class CameraLensInfo(
    val cameraId: String,
    val facing: CameraLensFacing,
    val previewWidth: Int,
    val previewHeight: Int,
    val sensorOrientation: Int,
)

@Serializable
data class CameraFrameSummary(
    val cameraId: String,
    val facing: CameraLensFacing,
    val width: Int,
    val height: Int,
    val timestampNs: Long,
    val byteCount: Int,
    val sequence: Long,
)

@Serializable
data class AudioInputSnapshot(
    val active: Boolean,
    val sampleRateHz: Int,
    val channelCount: Int,
    val isMutedBySystem: Boolean = false,
    val framesRead: Long = 0L,
    val lastErrorCode: EngineErrorCode? = null,
    val statusMessage: String = "",
)

@Serializable
data class HardwareChannelMetrics(
    val channel: BridgeChannel,
    val activeSessions: Int = 0,
    val deliveredSamples: Long = 0L,
    val droppedSamples: Long = 0L,
    val staleDroppedCount: Long = 0L,
    val samplesAfterRevoke: Long = 0L,
    val lastReleaseDurationMs: Long = 0L,
    val maxReleaseDurationMs: Long = 0L,
    val lastErrorCode: EngineErrorCode? = null,
    val pausedReason: StopReason? = null,
    val statusMessage: String = "未开启",
)

data class OpenRequest(
    val instanceId: InstanceId,
    val runId: RunId,
    val channel: BridgeChannel,
    val requestedRateHz: Int? = null,
    val parameters: Map<String, String> = emptyMap(),
)

sealed interface OpenResult {
    data class Granted(
        val sessionId: String,
        val negotiatedParams: Map<String, String> = emptyMap(),
    ) : OpenResult

    data class Rejected(
        val errorCode: EngineErrorCode,
        val retryable: Boolean,
        val message: String,
    ) : OpenResult
}

data class CloseResult(
    val sessionId: String,
    val released: Boolean,
    val releaseDurationMs: Long,
    val errorCode: EngineErrorCode? = null,
)

/**
 * Host-side hardware sharing broker contract (docs/OpenDroid-DEV.md §4–§7).
 */
interface HardwareBroker {
    suspend fun open(request: OpenRequest): OpenResult

    suspend fun close(sessionId: String, reason: StopReason): CloseResult

    suspend fun revokeChannel(runId: String, channel: BridgeChannel, reason: StopReason) =
        revokeAll(runId, reason)

    suspend fun revokeAll(runId: String, reason: StopReason)

    fun metricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> = emptyMap()
}
