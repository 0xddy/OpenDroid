package io.opendroid.app

import io.opendroid.bridge.audio.AudioHardwareBroker
import io.opendroid.bridge.camera.CameraHardwareBroker
import io.opendroid.bridge.location.LocationHardwareBroker
import io.opendroid.bridge.sensors.SensorsHardwareBroker
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager

class CompositeHardwareBroker(
    permissions: PermissionPolicyManager,
) : HardwareBroker {
    private val location = LocationHardwareBroker(permissions)
    private val sensors = SensorsHardwareBroker(permissions)
    private val camera = CameraHardwareBroker(permissions)
    private val audio = AudioHardwareBroker(permissions)

    override suspend fun open(request: OpenRequest): OpenResult = when (request.channel) {
        BridgeChannel.LOCATION -> location.open(request)
        BridgeChannel.MOTION_SENSORS -> sensors.open(request)
        BridgeChannel.CAMERA -> camera.open(request)
        BridgeChannel.AUDIO_INPUT, BridgeChannel.AUDIO_OUTPUT -> audio.open(request)
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult {
        location.close(sessionId, reason)
        sensors.close(sessionId, reason)
        camera.close(sessionId, reason)
        return audio.close(sessionId, reason)
    }

    override suspend fun revokeAll(runId: String, reason: StopReason) {
        location.revokeAll(runId, reason)
        sensors.revokeAll(runId, reason)
        camera.revokeAll(runId, reason)
        audio.revokeAll(runId, reason)
    }
}
