package io.opendroid.bridge.audio

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioHardwareBrokerTest {

    private class FakeMicSource : HostMicrophoneSource {
        var permission = true
        var muted = false
        var failStart = false
        val stopCount = AtomicInteger(0)

        override fun hasRecordAudioPermission(): Boolean = permission
        override fun isMicrophoneMuted(): Boolean = muted
        override fun startCapture(
            sampleRateHz: Int,
            onSamplesRead: (frames: Int, peakAbs: Int) -> Unit,
            onError: (EngineErrorCode, String) -> Unit,
        ): Result<Int> {
            if (failStart) return Result.failure(IllegalStateException("mic busy"))
            onSamplesRead(1024, 500)
            return Result.success(sampleRateHz)
        }

        override fun stopCapture() {
            stopCount.incrementAndGet()
        }
    }

    @Test
    fun rejectsMutedOrDeniedMicInsteadOfFakingSilenceSuccess() = runTest {
        val perms = PermissionPolicyManager()
        val mic = FakeMicSource()
        val broker = AudioHardwareBroker(perms, mic)
        val id = InstanceId("inst-audio")
        val run1 = RunId("run-1")

        // Audio output always allowed
        assertTrue(broker.open(OpenRequest(id, run1, BridgeChannel.AUDIO_OUTPUT)) is OpenResult.Granted)

        // Mic denied when host toggle off
        val off = broker.open(OpenRequest(id, run1, BridgeChannel.AUDIO_INPUT))
        assertEquals(EngineErrorCode.DENIED, (off as OpenResult.Rejected).errorCode)

        // Enable toggle, but system privacy mute is on -> must reject instead of silent fallback
        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(microphone = true))
        mic.muted = true
        val muted = broker.open(OpenRequest(id, run1, BridgeChannel.AUDIO_INPUT))
        assertEquals(EngineErrorCode.DENIED, (muted as OpenResult.Rejected).errorCode)

        // Unmute -> open succeeds and tracks real read frames; revoke stops cleanly
        mic.muted = false
        val granted = broker.open(OpenRequest(id, run1, BridgeChannel.AUDIO_INPUT, requestedRateHz = 16_000)) as OpenResult.Granted
        assertEquals("16000", granted.negotiatedParams["sampleRateHz"])
        broker.revokeAll(run1.value, StopReason.USER_DISABLED)
        assertEquals(1, mic.stopCount.get())
    }
}
