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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioHardwareBrokerTest {

    private class FakeMicSource : HostMicrophoneSource {
        var permission = true
        var muted = false
        var failStart = false
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        var onErrorCb: ((EngineErrorCode, String) -> Unit)? = null

        override fun hasRecordAudioPermission(): Boolean = permission
        override fun isMicrophoneMuted(): Boolean = muted
        override fun startCapture(
            sampleRateHz: Int,
            onSamplesRead: (frames: Int, peakAbs: Int) -> Unit,
            onError: (EngineErrorCode, String) -> Unit,
        ): Result<Int> {
            startCount.incrementAndGet()
            onErrorCb = onError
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

    @Test
    fun driverReadFailureTearsDownActiveSessionsSoSubsequentOpenRestartsRecorder() = runTest {
        val perms = PermissionPolicyManager()
        val mic = FakeMicSource()
        val broker = AudioHardwareBroker(perms, mic)
        val id = InstanceId("inst-audio-err")
        val run1 = RunId("run-err")

        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(microphone = true))
        val first = broker.open(OpenRequest(id, run1, BridgeChannel.AUDIO_INPUT)) as OpenResult.Granted
        assertTrue(broker.currentAudioInputSnapshot().active)
        assertEquals(1, mic.startCount.get())

        // Inject driver read failure (P1-12) -> must tear down session immediately and stop recorder
        mic.onErrorCb!!.invoke(EngineErrorCode.BUSY, "read failed -3")
        assertFalse(broker.currentAudioInputSnapshot().active)
        assertFalse(broker.hasActiveSession(first.sessionId))
        assertEquals(0, broker.metricsSnapshot()[BridgeChannel.AUDIO_INPUT]?.activeSessions)
        assertEquals(1, mic.stopCount.get())
        assertEquals(EngineErrorCode.BUSY, broker.currentAudioInputSnapshot().lastErrorCode)

        // Subsequent OPEN must restart the host recorder fresh instead of reusing a dead capture
        val second = broker.open(OpenRequest(id, run1, BridgeChannel.AUDIO_INPUT))
        assertTrue(second is OpenResult.Granted)
        assertEquals(2, mic.startCount.get())
        assertTrue(broker.currentAudioInputSnapshot().active)
    }
}
