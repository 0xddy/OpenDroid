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
    MAGNETOMETER,
    LIGHT,
    PRESSURE,
    PROXIMITY,
    GRAVITY,
    LINEAR_ACCELERATION,
    ROTATION_VECTOR,
    GAME_ROTATION_VECTOR,
    STEP_COUNTER,
    GEOMAGNETIC_ROTATION_VECTOR,
}

@Serializable
data class HostSensorDescriptor(
    val handle: Int,
    val type: Int,
    val typeString: String,
    val name: String,
    val vendor: String,
    val version: Int = 1,
    val maxRange: Float = 39.2266f,
    val resolution: Float = 0.001f,
    val powerMa: Float = 0.25f,
    val minDelayUs: Int = 20_000,
    val maxDelayUs: Int = 200_000,
    val flags: Int = 0,
)

@Serializable
data class BatterySnapshot(
    val acOnline: Boolean = false,
    val usbOnline: Boolean = false,
    val wirelessOnline: Boolean = false,
    val status: Int = 3, // DISCHARGING
    val health: Int = 2, // GOOD
    val present: Boolean = true,
    val level: Int = 82,
    val voltageMv: Int = 4080,
    val temperatureTenthsC: Int = 310,
    val chargeCounterUah: Int = 3800000,
    val currentNowUa: Int = -220000,
    val technology: String = "Li-poly",
)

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
    val sensorType: Int = when (sensor) {
        MotionSensorKind.ACCELEROMETER -> 1
        MotionSensorKind.MAGNETOMETER -> 2
        MotionSensorKind.GYROSCOPE -> 4
        MotionSensorKind.LIGHT -> 5
        MotionSensorKind.PRESSURE -> 6
        MotionSensorKind.PROXIMITY -> 8
        MotionSensorKind.GRAVITY -> 9
        MotionSensorKind.LINEAR_ACCELERATION -> 10
        MotionSensorKind.ROTATION_VECTOR -> 11
        MotionSensorKind.GAME_ROTATION_VECTOR -> 15
        MotionSensorKind.STEP_COUNTER -> 19
        MotionSensorKind.GEOMAGNETIC_ROTATION_VECTOR -> 20
    },
    val w: Float = 0f,
    val v5: Float = 0f,
)

@Serializable
data class CameraLensInfo(
    val cameraId: String,
    val facing: CameraLensFacing,
    val previewWidth: Int,
    val previewHeight: Int,
    val sensorOrientation: Int,
    val focalLengthMm: Float = 4.2f,
    val sensorSizeW: Float = 4.8f,
    val sensorSizeH: Float = 3.6f,
    val pixelArrayW: Int = previewWidth,
    val pixelArrayH: Int = previewHeight,
    val flashAvailable: Boolean = false,
    val extraPreviewSizes: List<String> = emptyList(),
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
