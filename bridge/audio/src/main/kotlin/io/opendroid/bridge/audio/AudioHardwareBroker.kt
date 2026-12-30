package io.opendroid.bridge.audio

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager

/**
 * Audio & microphone host bridge scaffold (R08, wired for M3).
 * Audio output continues to use Wayondroid's PulseAudio -> AAudio channel.
 */
class AudioHardwareBroker(
    private val permissions: PermissionPolicyManager,
) : HardwareBroker {
    override suspend fun open(request: OpenRequest): OpenResult {
        if (request.channel == BridgeChannel.AUDIO_INPUT &&
            !permissions.hardwareSharePolicy(request.instanceId).microphone
        ) {
            return OpenResult.Rejected(EngineErrorCode.DENIED, retryable = false, message = "宿主未开启麦克风共享")
        }
        return OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "麦克风授权桥接将在 M3 阶段接入")
    }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult =
        CloseResult(sessionId = sessionId, released = true, releaseDurationMs = 0L)

    override suspend fun revokeAll(runId: String, reason: StopReason) = Unit
}
