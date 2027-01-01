package io.opendroid.bridge.camera

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CameraFrameSummary
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraHardwareBrokerTest {

    private class FakeCameraSource : HostCameraSource {
        var permission = true
        var failCloseWithTimeout = false
        val callLog = mutableListOf<String>()
        val lenses = listOf(
            CameraLensInfo("0", CameraLensFacing.BACK, 640, 480, 90),
            CameraLensInfo("1", CameraLensFacing.FRONT, 640, 480, 270),
        )
        var onFrameCb: ((CameraFrameSummary) -> Unit)? = null
        var onErrorCb: ((EngineErrorCode, String) -> Unit)? = null
        var previewBuf: CameraPreviewBuffer? = null

        override fun hasCameraPermission(): Boolean = permission
        override fun enumerateLenses(): List<CameraLensInfo> = lenses
        override fun latestPreviewBuffer(): CameraPreviewBuffer? = previewBuf

        override suspend fun openLens(
            cameraId: String,
            onFrame: (CameraFrameSummary) -> Unit,
            onError: (EngineErrorCode, String) -> Unit,
        ): Result<CameraLensInfo> {
            callLog.add("open:$cameraId")
            onFrameCb = onFrame
            onErrorCb = onError
            return Result.success(lenses.first { it.cameraId == cameraId })
        }

        override suspend fun capturePhoto(quality: Int, orientationDeg: Int): Result<ByteArray> {
            callLog.add("capture:$quality:$orientationDeg")
            return Result.success(byteArrayOf(1, 2, 3, 4))
        }

        override suspend fun closeLens(timeoutMs: Long): Result<Long> {
            callLog.add("close")
            onFrameCb = null
            return if (failCloseWithTimeout) {
                Result.failure(IllegalStateException("close timeout"))
            } else {
                Result.success(12L)
            }
        }
    }

    @Test
    fun switchLensClosesOldBeforeOpeningNewAndHandlesBusyAndCloseTimeout() = runTest {
        val perms = PermissionPolicyManager()
        val source = FakeCameraSource()
        val broker = CameraHardwareBroker(perms, source)
        val id = InstanceId("inst-cam")
        val run1 = RunId("run-1")

        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(camera = true))
        val granted = broker.open(OpenRequest(id, run1, BridgeChannel.CAMERA)) as OpenResult.Granted
        assertEquals("0", granted.negotiatedParams["cameraId"])

        // Concurrent open while active returns BUSY
        val busy = broker.open(OpenRequest(id, run1, BridgeChannel.CAMERA))
        assertEquals(EngineErrorCode.BUSY, (busy as OpenResult.Rejected).errorCode)

        // Switch to FRONT -> must log open:0, close, open:1 in strict order
        val switched = broker.switchLens(granted.sessionId, CameraLensFacing.FRONT)
        assertTrue(switched.isSuccess)
        assertEquals(listOf("open:0", "close", "open:1"), source.callLog)

        // Photo capture succeeds
        assertTrue(broker.capturePhoto(granted.sessionId).isSuccess)

        // Simulate CLOSE_TIMEOUT -> reports CLOSE_TIMEOUT and blocks while close still fails, then recovers when close succeeds
        source.failCloseWithTimeout = true
        val closeTimeout = broker.close(granted.sessionId, StopReason.BACKGROUNDED)
        assertFalse(closeTimeout.released)
        assertEquals(EngineErrorCode.CLOSE_TIMEOUT, closeTimeout.errorCode)

        val blocked = broker.open(OpenRequest(id, run1, BridgeChannel.CAMERA))
        assertEquals(EngineErrorCode.CLOSE_TIMEOUT, (blocked as OpenResult.Rejected).errorCode)

        // Recovery once hardware close succeeds
        source.failCloseWithTimeout = false
        val recovered = broker.open(OpenRequest(id, run1, BridgeChannel.CAMERA))
        assertTrue(recovered is OpenResult.Granted)

        // Authoritative background pause prevents reopening even when sharing policy remains true
        perms.setHardwarePausedForBackground(id, true)
        broker.revokeAll(run1.value, StopReason.BACKGROUNDED)
        val pausedOpen = broker.open(OpenRequest(id, run1, BridgeChannel.CAMERA))
        assertEquals(EngineErrorCode.REVOKED, (pausedOpen as OpenResult.Rejected).errorCode)
    }

    @Test
    fun opensExplicitCameraIdAndClearsLatestPreviewBufferOnRevoke() = runTest {
        val perms = PermissionPolicyManager()
        val source = FakeCameraSource()
        val broker = CameraHardwareBroker(perms, source)
        val id = InstanceId("inst-cam-id")
        val run1 = RunId("run-2")

        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(camera = true))
        val granted = broker.open(
            OpenRequest(id, run1, BridgeChannel.CAMERA, parameters = mapOf("cameraId" to "1")),
        ) as OpenResult.Granted
        assertEquals("1", granted.negotiatedParams["cameraId"])
        assertEquals("FRONT", granted.negotiatedParams["facing"])

        val delivered = async { broker.previewFrames(granted.sessionId).first() }
        kotlinx.coroutines.yield()
        assertFalse(delivered.isCompleted)
        source.previewBuf = CameraPreviewBuffer(640, 480, true, ByteArray(16), 1L)
        source.onFrameCb!!.invoke(CameraFrameSummary("1", CameraLensFacing.FRONT, 640, 480, 1, 16, 1))
        assertEquals(1L, delivered.await().sequence)
        assertNotNull(broker.latestPreviewBuffer(granted.sessionId))
        assertNull(broker.latestPreviewBuffer("other-session"))

        broker.revokeAll(run1.value, StopReason.USER_DISABLED)
        assertNull(broker.latestPreviewBuffer(granted.sessionId))
    }

    @Test
    fun driverDisconnectTearsDownSessionAndCapturePhotoForwardsQualityAndOrientation() = runTest {
        val perms = PermissionPolicyManager()
        val source = FakeCameraSource()
        val broker = CameraHardwareBroker(perms, source, backgroundScope)
        val id = InstanceId("inst-cam-err")
        val run1 = RunId("run-err")
        var terminatedSession: String? = null
        broker.onSessionTerminated = { _, sid, _ -> terminatedSession = sid }

        perms.updateHardwareSharePolicy(id, HardwareSharePolicy(camera = true))
        val granted = broker.open(OpenRequest(id, run1, BridgeChannel.CAMERA)) as OpenResult.Granted
        source.previewBuf = CameraPreviewBuffer(640, 480, true, ByteArray(16), 2L)

        // P1-19: quality & orientation forwarded cleanly
        assertTrue(broker.capturePhoto(granted.sessionId, quality = 72, orientationDeg = 90).isSuccess)
        assertTrue(source.callLog.contains("capture:72:90"))

        // P1-11: runtime disconnect immediately stops serving stale frames and releases lens
        source.onErrorCb!!.invoke(EngineErrorCode.BUSY, "camera evicted")
        assertNull(broker.latestPreviewBuffer(granted.sessionId))
        kotlinx.coroutines.yield()
        testScheduler.advanceUntilIdle()
        assertFalse(broker.hasActiveSession(granted.sessionId))
        assertTrue("Expected close in callLog, got: ${source.callLog}", source.callLog.contains("close"))
        assertEquals(granted.sessionId, terminatedSession)
    }
}
