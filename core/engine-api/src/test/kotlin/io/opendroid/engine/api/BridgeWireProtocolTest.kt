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
}
