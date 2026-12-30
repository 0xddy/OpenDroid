package io.opendroid.engine.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeWireProtocolTest {

    @Test
    fun roundTripsValidMotionMessageAndRejectsInvalidVersionOversizeAndStaleRun() {
        val msg = BridgeWireMessage(
            version = BridgeWireProtocol.PROTOCOL_VERSION,
            type = BridgeWireProtocol.TYPE_MOTION,
            runId = "run-17",
            sessionId = "motion-3",
            channel = BridgeChannel.MOTION_SENSORS,
            sequence = 108L,
            motion = MotionSample(
                sensor = MotionSensorKind.GYROSCOPE,
                x = 0.015f,
                y = -0.251f,
                z = 0.009f,
                accuracy = 3,
                timestampNs = 846221330000L,
            ),
        )
        val encoded = BridgeWireProtocol.encode(msg)
        val decoded = BridgeWireProtocol.decode(encoded, expectedRunId = "run-17")
        assertTrue(decoded is BridgeDecodeResult.Valid)
        val valid = (decoded as BridgeDecodeResult.Valid).message
        assertEquals(108L, valid.sequence)
        assertEquals(MotionSensorKind.GYROSCOPE, valid.motion?.sensor)
        assertEquals("rad/s", valid.motion?.unit)

        // Stale runId rejected with STALE_SESSION
        val stale = BridgeWireProtocol.decode(encoded, expectedRunId = "run-18")
        assertTrue(stale is BridgeDecodeResult.Rejected)
        assertEquals(EngineErrorCode.STALE_SESSION, (stale as BridgeDecodeResult.Rejected).errorCode)

        // Unknown protocol version rejected with UNSUPPORTED
        val badVersion = BridgeWireProtocol.decode("""{"version":99,"type":"OPEN","runId":"run-17"}""", "run-17")
        assertTrue(badVersion is BridgeDecodeResult.Rejected)
        assertEquals(EngineErrorCode.UNSUPPORTED, (badVersion as BridgeDecodeResult.Rejected).errorCode)

        // Missing protocol version rejected with UNSUPPORTED (no implicit v1 default)
        val missingVersion = BridgeWireProtocol.decode("""{"type":"OPEN","runId":"run-17"}""", "run-17")
        assertTrue(missingVersion is BridgeDecodeResult.Rejected)
        assertEquals(EngineErrorCode.UNSUPPORTED, (missingVersion as BridgeDecodeResult.Rejected).errorCode)

        // Blank runId rejected with STALE_SESSION when expectedRunId is enforced
        val blankRun = BridgeWireProtocol.decode("""{"version":1,"type":"OPEN"}""", "run-17")
        assertTrue(blankRun is BridgeDecodeResult.Rejected)
        assertEquals(EngineErrorCode.STALE_SESSION, (blankRun as BridgeDecodeResult.Rejected).errorCode)

        // Oversized payload rejected with UNSUPPORTED
        val huge = "x".repeat(BridgeWireProtocol.MAX_LINE_BYTES + 16)
        val oversize = BridgeWireProtocol.decode(huge, "run-17")
        assertTrue(oversize is BridgeDecodeResult.Rejected)
        assertEquals(EngineErrorCode.UNSUPPORTED, (oversize as BridgeDecodeResult.Rejected).errorCode)
    }

    @Test
    fun roundTripsRootRequestAndDecisionScopedToRunId() {
        val req = BridgeWireMessage(
            version = BridgeWireProtocol.PROTOCOL_VERSION,
            type = BridgeWireProtocol.TYPE_ROOT_REQUEST,
            runId = "run-99",
            params = mapOf("callerUid" to "10125", "cmd" to "id"),
        )
        val decodedReq = BridgeWireProtocol.decode(BridgeWireProtocol.encode(req), expectedRunId = "run-99")
        assertTrue(decodedReq is BridgeDecodeResult.Valid)
        assertEquals("10125", (decodedReq as BridgeDecodeResult.Valid).message.params["callerUid"])

        val dec = BridgeWireMessage(
            version = BridgeWireProtocol.PROTOCOL_VERSION,
            type = BridgeWireProtocol.TYPE_ROOT_DECISION,
            runId = "run-99",
            ok = false,
            errorCode = EngineErrorCode.DENIED,
            message = "拒绝",
        )
        val decodedDec = BridgeWireProtocol.decode(BridgeWireProtocol.encode(dec), expectedRunId = "run-99")
        assertTrue(decodedDec is BridgeDecodeResult.Valid)
        assertEquals(false, (decodedDec as BridgeDecodeResult.Valid).message.ok)
        assertEquals(EngineErrorCode.DENIED, decodedDec.message.errorCode)
    }

    @Test
    fun roundTripsBatteryVibratorAndMultiSensorQuaternionMessages() {
        val battMsg = BridgeWireMessage(
            version = BridgeWireProtocol.PROTOCOL_VERSION,
            type = BridgeWireProtocol.TYPE_BATTERY,
            runId = "run-42",
            ok = true,
            battery = BatterySnapshot(
                acOnline = false,
                usbOnline = true,
                status = 2,
                health = 2,
                present = true,
                level = 73,
                voltageMv = 4120,
                temperatureTenthsC = 325,
                chargeCounterUah = 3500000,
                currentNowUa = 950000,
                technology = "Li-ion",
            ),
        )
        val decodedBatt = BridgeWireProtocol.decode(BridgeWireProtocol.encode(battMsg), expectedRunId = "run-42")
        assertTrue(decodedBatt is BridgeDecodeResult.Valid)
        val b = (decodedBatt as BridgeDecodeResult.Valid).message.battery!!
        assertEquals(73, b.level)
        assertEquals(true, b.usbOnline)
        assertEquals("Li-ion", b.technology)

        val vibMsg = BridgeWireMessage(
            version = BridgeWireProtocol.PROTOCOL_VERSION,
            type = BridgeWireProtocol.TYPE_VIBRATOR,
            runId = "run-42",
            params = mapOf("action" to "perform", "durationMs" to "35", "amplitude" to "180", "effect" to "5"),
        )
        val decodedVib = BridgeWireProtocol.decode(BridgeWireProtocol.encode(vibMsg), expectedRunId = "run-42")
        assertTrue(decodedVib is BridgeDecodeResult.Valid)
        assertEquals("5", (decodedVib as BridgeDecodeResult.Valid).message.params["effect"])

        val rotMsg = BridgeWireMessage(
            version = BridgeWireProtocol.PROTOCOL_VERSION,
            type = BridgeWireProtocol.TYPE_MOTION,
            runId = "run-42",
            sessionId = "s-1",
            channel = BridgeChannel.MOTION_SENSORS,
            sequence = 9L,
            motion = MotionSample(
                sensor = MotionSensorKind.ROTATION_VECTOR,
                sensorType = 11,
                x = 0.1f,
                y = 0.2f,
                z = 0.3f,
                w = 0.92f,
                v5 = 0.01f,
                accuracy = 3,
                timestampNs = 123456789L,
            ),
        )
        val decodedRot = BridgeWireProtocol.decode(BridgeWireProtocol.encode(rotMsg), expectedRunId = "run-42")
        assertTrue(decodedRot is BridgeDecodeResult.Valid)
        val m = (decodedRot as BridgeDecodeResult.Valid).message.motion!!
        assertEquals(11, m.sensorType)
        assertEquals(0.92f, m.w, 1e-4f)
    }
}
