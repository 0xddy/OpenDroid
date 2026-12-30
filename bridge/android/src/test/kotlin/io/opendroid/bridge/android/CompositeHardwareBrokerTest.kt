package io.opendroid.bridge.android

import io.opendroid.bridge.location.HostLocationSource
import io.opendroid.bridge.sensors.HostMotionSensorSource
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.BridgeWireMessage
import io.opendroid.engine.api.BridgeWireProtocol
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.LocationSample
import io.opendroid.engine.api.MotionSample
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositeHardwareBrokerTest {

    @Test
    fun deniesDisabledChannelsAndRevokesActiveSessionsConcurrently() = runTest {
        val perms = PermissionPolicyManager()
        val instId = InstanceId("od-bridge-test")
        val runId = RunId("run-1")
        var sensorRunning = false
        var locationRunning = false
        val fakeSensors = object : HostMotionSensorSource {
            override fun hasGyroscope() = true
            override fun hasAccelerometer() = true
            override fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean {
                sensorRunning = true
                return true
            }

            override fun stop() {
                sensorRunning = false
            }
        }
        val fakeLocation = object : HostLocationSource {
            override fun hasLocationPermission() = true
            override fun isCoarseOnlyPermission() = false
            override fun hasAvailableProvider() = true
            override fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean {
                locationRunning = true
                return true
            }

            override fun stopUpdates() {
                locationRunning = false
            }
        }
        val broker = CompositeHardwareBroker(
            permissions = perms,
            locationSource = fakeLocation,
            sensorSource = fakeSensors,
            scope = backgroundScope,
        )

        val denied = broker.open(OpenRequest(instId, runId, BridgeChannel.MOTION_SENSORS))
        assertTrue(denied is OpenResult.Rejected)
        assertEquals(EngineErrorCode.DENIED, (denied as OpenResult.Rejected).errorCode)

        perms.updateHardwareSharePolicy(instId, HardwareSharePolicy(motionSensors = true, location = true))
        val grantedMotion = broker.open(OpenRequest(instId, runId, BridgeChannel.MOTION_SENSORS))
        val grantedLoc = broker.open(OpenRequest(instId, runId, BridgeChannel.LOCATION))
        assertTrue(grantedMotion is OpenResult.Granted)
        assertTrue(grantedLoc is OpenResult.Granted)
        assertTrue(sensorRunning)
        assertTrue(locationRunning)

        val motionSid = (grantedMotion as OpenResult.Granted).sessionId
        val locSid = (grantedLoc as OpenResult.Granted).sessionId
        assertTrue(broker.isSessionActive(motionSid))
        assertTrue(broker.isSessionActive(locSid))

        broker.revokeAll(runId.value, StopReason.BACKGROUNDED)
        assertFalse(broker.isSessionActive(motionSid))
        assertFalse(broker.isSessionActive(locSid))
        assertFalse(sensorRunning)
        assertFalse(locationRunning)
    }

    @Test
    fun bridgeServerClosesMotionClientOnBackgroundRevokeSoGuestReopensOnResume() = runBlocking {
        val rootDir = Files.createTempDirectory("od-bridge-revoke-test").toFile()
        val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val instId = "od-revoke"
            val runId = "run-revoke-1"
            File(rootDir, "$instId/rootless/data").mkdirs()

            val perms = PermissionPolicyManager()
            perms.updateHardwareSharePolicy(InstanceId(instId), HardwareSharePolicy(motionSensors = true))
            val sensorStarts = AtomicInteger(0)
            val sensorStops = AtomicInteger(0)
            val fakeSensors = object : HostMotionSensorSource {
                override fun hasGyroscope() = true
                override fun hasAccelerometer() = true
                override fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean {
                    sensorStarts.incrementAndGet()
                    return true
                }

                override fun stop() {
                    sensorStops.incrementAndGet()
                }
            }
            val broker = CompositeHardwareBroker(permissions = perms, sensorSource = fakeSensors, scope = ioScope)
            val server = HardwareBridgeServer(broker = broker, instancesDir = rootDir, scope = ioScope)
            server.startForRun(instId, runId)

            val descFile = File(rootDir, "$instId/${HardwareBridgeServer.DESCRIPTOR_RELATIVE_PATH}")
            assertTrue("Descriptor must be published atomically", descFile.isFile)
            val port = Json.parseToJsonElement(descFile.readText()).jsonObject["port"]!!.jsonPrimitive.content.toInt()

            // 1. Guest HAL connects and opens MOTION_SENSORS
            val client1 = Socket("127.0.0.1", port).apply { soTimeout = 2_000 }
            val out1 = OutputStreamWriter(client1.getOutputStream(), Charsets.UTF_8)
            val in1 = BufferedReader(InputStreamReader(client1.getInputStream(), Charsets.UTF_8))
            val openMsg = BridgeWireProtocol.encode(
                BridgeWireMessage(
                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                    type = BridgeWireProtocol.TYPE_OPEN,
                    runId = runId,
                    channel = BridgeChannel.MOTION_SENSORS,
                    requestedRateHz = 25,
                ),
            )
            out1.write(openMsg + "\n")
            out1.flush()
            val ack1 = in1.readLine()
            assertTrue("Expected OK ack, got: $ack1", ack1 != null && ack1.contains("\"ok\":true"))
            assertEquals(1, sensorStarts.get())

            // 2. Host backgrounds & revokes all -> server MUST close client1 socket so guest poll() sees EOF (P0-03)
            perms.setHardwarePausedForBackground(InstanceId(instId), true)
            broker.revokeAll(runId, StopReason.BACKGROUNDED)
            val eof = runCatching { in1.readLine() }.getOrNull()
            assertNull("Revoked motion client must observe EOF/closure", eof)
            runCatching { client1.close() }
            assertEquals(1, sensorStops.get())

            // 3. Host manually resumes -> guest reconnect loop re-OPENs and restarts host driver cleanly
            perms.setHardwarePausedForBackground(InstanceId(instId), false)
            val client2 = Socket("127.0.0.1", port).apply { soTimeout = 2_000 }
            val out2 = OutputStreamWriter(client2.getOutputStream(), Charsets.UTF_8)
            val in2 = BufferedReader(InputStreamReader(client2.getInputStream(), Charsets.UTF_8))
            out2.write(openMsg + "\n")
            out2.flush()
            val ack2 = in2.readLine()
            assertTrue("Expected resumed OK ack, got: $ack2", ack2 != null && ack2.contains("\"ok\":true"))
            assertEquals(2, sensorStarts.get())
            runCatching { client2.close() }
            server.stop()
        } finally {
            ioScope.cancel()
            rootDir.deleteRecursively()
        }
    }
}
