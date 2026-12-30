package io.opendroid.bridge.location

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.LocationSample
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocationHardwareBrokerTest {

    private class FakeLocationSource : HostLocationSource {
        var permission = true
        var coarseOnly = false
        var providerAvailable = true
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        var callback: ((LocationSample) -> Unit)? = null

        override fun hasLocationPermission(): Boolean = permission
        override fun isCoarseOnlyPermission(): Boolean = coarseOnly
        override fun hasAvailableProvider(): Boolean = providerAvailable
        override fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean {
            startCount.incrementAndGet()
            callback = onSample
            return true
        }

        override fun stopUpdates() {
            stopCount.incrementAndGet()
            callback = null
        }
    }

    private class RecordingGuestSink : LocationGuestSink {
        val started = AtomicInteger(0)
        val stopped = AtomicInteger(0)
        val delivered = CopyOnWriteArrayList<LocationSample>()
        var failStart = false
        var failSamples = false

        override suspend fun onLocationSessionStarted(instanceId: InstanceId, isCoarseOnly: Boolean): Result<Unit> {
            started.incrementAndGet()
            return if (failStart) Result.failure(IllegalStateException("guest setup failed")) else Result.success(Unit)
        }

        override suspend fun onLocationSample(instanceId: InstanceId, sample: LocationSample): Result<Unit> {
            if (failSamples) return Result.failure(IllegalStateException("guest inject failed"))
            delivered.add(sample)
            return Result.success(Unit)
        }

        override suspend fun onLocationSessionStopped(instanceId: InstanceId) {
            stopped.incrementAndGet()
        }
    }

    @Test
    fun enforcesHostTogglePauseGenerationIsolationAndSinkErrors() = runTest(UnconfinedTestDispatcher()) {
        val perms = PermissionPolicyManager()
        val source = FakeLocationSource()
        val sink = RecordingGuestSink()
        val broker = LocationHardwareBroker(perms, source, sink, backgroundScope)
        val id = InstanceId("inst-loc")
        val run1 = RunId("run-1")

        // Denied when host toggle is off (even if container Root is enabled!)
        perms.setContainerRootEnabled(id, true)
        val denied = broker.open(OpenRequest(id, run1, BridgeChannel.LOCATION))
        assertTrue(denied is OpenResult.Rejected)
        assertEquals(EngineErrorCode.DENIED, (denied as OpenResult.Rejected).errorCode)

        // Enable toggle + coarse-only -> precision reported honestly as coarse
        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(location = true))
        source.coarseOnly = true
        val g1 = broker.open(OpenRequest(id, run1, BridgeChannel.LOCATION)) as OpenResult.Granted
        val g2 = broker.open(OpenRequest(id, run1, BridgeChannel.LOCATION)) as OpenResult.Granted
        assertEquals("coarse", g1.negotiatedParams["precision"])
        assertEquals(1, source.startCount.get())

        val gen1Callback = source.callback!!
        gen1Callback.invoke(
            LocationSample(31.23, 121.47, 800f, "network", isCoarseOnly = false, timestampMs = 1000L),
        )
        assertEquals(1, sink.delivered.size)
        assertTrue(sink.delivered.first().isCoarseOnly)

        // Closing one subscriber decrements refcount without stopping hardware
        broker.close(g1.sessionId, StopReason.USER_DISABLED)
        assertEquals(0, source.stopCount.get())

        // Background pause blocks new opens and stops hardware immediately
        perms.setHardwarePausedForBackground(id, true)
        broker.revokeAll(run1.value, StopReason.BACKGROUNDED)
        assertEquals(1, source.stopCount.get())
        assertEquals(1, sink.stopped.get())
        val blockedInBg = broker.open(OpenRequest(id, run1, BridgeChannel.LOCATION))
        assertTrue(blockedInBg is OpenResult.Rejected)
        assertEquals(EngineErrorCode.REVOKED, (blockedInBg as OpenResult.Rejected).errorCode)

        // Resume -> new generation starts; old gen1Callback MUST be dropped as stale!
        perms.setHardwarePausedForBackground(id, false)
        val g3 = broker.open(OpenRequest(id, run1, BridgeChannel.LOCATION)) as OpenResult.Granted
        gen1Callback.invoke(LocationSample(31.24, 121.48, 10f, "gps", false, 2000L))
        assertEquals(1, sink.delivered.size)
        assertTrue(broker.metricsSnapshot()[BridgeChannel.LOCATION]!!.staleDroppedCount >= 1L)

        // Failed guest sample injection must NOT increment deliveredSamples
        sink.failSamples = true
        source.callback?.invoke(LocationSample(31.25, 121.49, 10f, "gps", false, 3000L))
        assertEquals(1L, broker.metricsSnapshot()[BridgeChannel.LOCATION]!!.deliveredSamples)
        assertTrue(broker.metricsSnapshot()[BridgeChannel.LOCATION]!!.droppedSamples >= 1L)
        broker.close(g3.sessionId, StopReason.USER_DISABLED)
    }
}
