package io.opendroid.engine.wayondroid

import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WayondroidHelperProtocolTest {

    @Test
    fun guestDeadlineDoesNotIncludeTransportOrLifecycleFailures() {
        val deadline = HelperReply(true, "exit=timeout\npartial").toGuestExecResult()
        assertTrue(deadline.timedOut)
        assertEquals("partial", deadline.output)
        for (reply in listOf(
            HelperReply(true, "exit=-1\n"),
            HelperReply(false, "instance is not running"),
            HelperReply(false, "helper deadline", timedOut = true),
            HelperReply(true, "invalid"),
        )) {
            val result = reply.toGuestExecResult()
            assertTrue(!result.timedOut && result.exitCode != 0)
        }
        assertEquals(7, HelperReply(true, "exit=7\n").toGuestExecResult().exitCode)
    }

    @Test
    fun escapeAndUnescapeRoundTrip() {
        val raw = "line1\nline2\twith\\slash\rend"
        val escaped = WayondroidHelperProtocol.escape(raw)
        assertEquals("line1\\nline2\\twith\\\\slash\\rend", escaped)
        assertEquals(raw, WayondroidHelperProtocol.unescape(escaped))
    }

    @Test
    fun parseReplyAndEventMessages() {
        val reply = WayondroidHelperProtocol.parseLine("42\tok\tstate=running\\nboot=1")
        assertTrue(reply is HelperMessage.Reply)
        val r = reply as HelperMessage.Reply
        assertEquals("42", r.id)
        assertTrue(r.reply.ok)
        val status = WayondroidHelperProtocol.parseStatus(r.reply.payload)
        assertEquals("running", status.state)
        assertTrue(status.bootSeen)

        val evt = WayondroidHelperProtocol.parseLine("*\tstate\tinst-1\trunning\t")
        assertTrue(evt is HelperMessage.Event)
        val e = evt as HelperMessage.Event
        assertEquals("state", e.event.name)
        assertEquals(listOf("inst-1", "running", ""), e.event.fields)

        // P0-01 regression: missing state field must never default to "stopped".
        val missingState = WayondroidHelperProtocol.parseStatus("init_pid=22\nboot=1")
        assertEquals("unknown", missingState.state)
        assertEquals(22, missingState.initPid)
        assertTrue(missingState.bootSeen)
    }

    @Test
    fun multiTouchKeepsTheWireFormatAcrossRoundingBoundaries() {
        val values = listOf(-1f, 0f, 0.00004f, 0.00005f, 0.00006f, 0.008f, 0.03125f, 0.99996f, 1.5f)
        val contacts = values.mapIndexed { i, f -> TouchContact(i, f, values[values.lastIndex - i]) }
        val expected = contacts.joinToString(" ") {
            String.format(java.util.Locale.ROOT, "%d %.4f %.4f", it.id,
                it.normalizedX.coerceIn(0f, 1f), it.normalizedY.coerceIn(0f, 1f))
        }
        assertEquals("touch 2 1 9 $expected", WayondroidHelperProtocol.touchLine(TouchAction.MOVE, 1, contacts))
        assertEquals("-\tagent_send\t123\tA\\tB\\nC\\\\",
            WayondroidHelperProtocol.encodeRequest("-", "agent_send", listOf("123", "A\tB\nC\\")))
    }

    @Test
    fun formatTouchAndKeyLines() {
        val touch = WayondroidHelperProtocol.touchLine(
            action = TouchAction.DOWN,
            actionIndex = 0,
            contacts = listOf(TouchContact(id = 0, normalizedX = 0.5f, normalizedY = 0.25f)),
        )
        assertEquals("touch 0 0 1 0 0.5000 0.2500", touch)
        assertEquals("key 4 1", WayondroidHelperProtocol.keyLine(4, down = true))
        assertEquals("key 4 0", WayondroidHelperProtocol.keyLine(4, down = false))
    }

    @Test
    fun engineCapabilitiesExposeLockedCommitMetadata() {
        val engine = WayondroidEngine(
            WayondroidRuntimeConfig(
                instancesBaseDir = "/tmp/opendroid-test-instances",
                nativeLibraryDir = "/tmp/opendroid-test-libs",
            ),
            verifyGuestGraphics = { _, _ -> null },
        )
        val caps = engine.capabilities()
        assertEquals("Wayondroid", caps.engineName)
        assertTrue("arm64-v8a" in caps.supportedAbis)
        assertTrue(1 in caps.supportedInstanceFormats)
        assertTrue(
            "Expected locked 40-char hex submodule commit, got: ${caps.engineCommit}",
            caps.engineCommit.matches(Regex("^[0-9a-f]{40}$")),
        )
        assertEquals(caps.engineCommit.substring(0, 7), caps.engineCommitShort)
    }
}
