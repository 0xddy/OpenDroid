package io.opendroid.bridge.sensors

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.MotionSample
import io.opendroid.engine.api.MotionSensorKind
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SensorsHardwareBrokerTest {

    private class FakeSensorSource : HostMotionSensorSource {
        var gyro = true
        var accel = true
        val stopCount = AtomicInteger(0)
        var callback: ((MotionSample) -> Unit)? = null

        override fun hasGyroscope(): Boolean = gyro
        override fun hasAccelerometer(): Boolean = accel
        override fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean {
            callback = onSample
            return true
        }

        override fun stop() {
            stopCount.incrementAndGet()
            callback = null
        }
    }

    @Test
    fun dropsOldestOnBoundedQueueOverflowAndStopsCleanlyOnRevoke() = runTest(StandardTestDispatcher()) {
        val perms = PermissionPolicyManager()
        val source = FakeSensorSource()
        val broker = SensorsHardwareBroker(perms, source, backgroundScope)
        val id = InstanceId("inst-sensor")
        val run1 = RunId("run-1")

        // Denied when host toggle off
        val denied = broker.open(OpenRequest(id, run1, BridgeChannel.MOTION_SENSORS, requestedRateHz = 50))
        assertEquals(EngineErrorCode.DENIED, (denied as OpenResult.Rejected).errorCode)

        // Unsupported when hardware missing
        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(motionSensors = true))
        source.gyro = false
        source.accel = false
        val unsupported = broker.open(OpenRequest(id, run1, BridgeChannel.MOTION_SENSORS, requestedRateHz = 50))
        assertEquals(EngineErrorCode.UNSUPPORTED, (unsupported as OpenResult.Rejected).errorCode)

        // Open at 50 Hz and burst 100 samples before consumer drains -> bounded queue drops oldest
        source.gyro = true
        source.accel = true
        val granted = broker.open(OpenRequest(id, run1, BridgeChannel.MOTION_SENSORS, requestedRateHz = 50)) as OpenResult.Granted
        assertEquals("50", granted.negotiatedParams["negotiatedRateHz"])

        repeat(100) { idx ->
            source.callback?.invoke(
                MotionSample(MotionSensorKind.GYROSCOPE, 0.1f * idx, -0.2f, 0.01f, 3, 1000L + idx),
            )
        }
        kotlinx.coroutines.yield()
        testScheduler.advanceUntilIdle()
        val metricsBeforeStop = broker.metricsSnapshot()[BridgeChannel.MOTION_SENSORS]!!
        assertEquals(36L, metricsBeforeStop.droppedSamples)
        assertEquals(64L, metricsBeforeStop.deliveredSamples)

        // Close last subscriber -> hardware unregistered immediately
        val closeRes = broker.close(granted.sessionId, StopReason.USER_DISABLED)
        assertTrue(closeRes.released)
        assertEquals(1, source.stopCount.get())
    }
}
