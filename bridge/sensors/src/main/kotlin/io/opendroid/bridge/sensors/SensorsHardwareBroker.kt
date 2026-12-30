package io.opendroid.bridge.sensors

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager

/**
 * Gyroscope & accelerometer host bridge scaffold (R06, wired for M3).
 */
class SensorsHardwareBroker(
    private val permissions: PermissionPolicyManager,
) : HardwareBroker {
    override suspend fun open(request: OpenRequest): OpenResult {
        if (request.channel != BridgeChannel.MOTION_SENSORS) {
            return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "channel mismatch")
        }
        if (!permissions.hardwareSharePolicy(request.instanceId).motionSensors) {
            return OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = "宿主未开启运动传感器共享")
        }
        return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "运动传感器真机桥接将在 M3 阶段接入")
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult =
        CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)

    override suspend fun revokeAll(runId: String, reason: StopReason) = Unit
}
