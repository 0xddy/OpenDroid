package io.opendroid.runtime

import io.opendroid.engine.api.EngineExecResult
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.instance.health.IncidentKind
import io.opendroid.instance.health.IncidentSeverity
import org.junit.Assert.*
import org.junit.Test

class GuestResponsivenessTest {
    private val monitor = GuestResponsiveness()
    private val display = Any()
    private val timeout = EngineExecResult(-1, "", timedOut = true)

    @Test fun leavingAndReturningCannotReuseUnansweredInput() {
        monitor.displayChanged(display, true)
        monitor.input(10, 1000)
        monitor.displayChanged(display, false)
        monitor.input(10, 2000)
        assertNull(monitor.sample(10, 15000))
        monitor.displayChanged(display, true)
        assertNull(monitor.sample(10, 20000))
        assertFalse(monitor.frozen)
    }

    @Test fun rotationAndStaticFramesDoNotHideRealStalls() {
        monitor.displayChanged(display, true)
        val replacement = Any()
        monitor.displayChanged(replacement, true)
        monitor.displayChanged(display, false)
        assertNull(monitor.sample(42, 9999))
        monitor.input(42, 10000)
        monitor.input(42, 13000)
        assertNull(monitor.sample(42, 17999))
        assertEquals(8000L, monitor.sample(42, 18000))
        assertTrue(monitor.frozen)
        assertNull(monitor.sample(42, 19000))
        assertNull(monitor.sample(43, 20000))
        assertFalse(monitor.frozen)
    }

    @Test fun pausedOrOverlappingProbesDoNotLeakAcrossResume() {
        val pending = monitor.beginProbe()!!
        assertNull(monitor.beginProbe())
        monitor.reset()
        val current = monitor.beginProbe()!!
        assertFalse(monitor.finishProbe(pending, timeout))
        assertTrue(monitor.finishProbe(current, timeout))
        assertEquals(1, monitor.timeouts)
    }

    @Test fun onlyConsecutiveGuestDeadlinesCountAndRecoveryKeepsRealAnrs() {
        fun finish(result: EngineExecResult?) = monitor.finishProbe(monitor.beginProbe()!!, result)
        val hang = ContainerIncident("h", "i", "r", IncidentKind.SYSTEM_HANG, IncidentSeverity.CRITICAL,
            0, "guest", "", "", "", "heartbeat", "test")
        for (failure in listOf(EngineExecResult(-1, "", "instance is not running"), null, EngineExecResult(7, ""))) {
            finish(timeout)
            finish(failure)
            assertTrue(monitor.probeFailed)
            assertEquals(0, monitor.timeouts)
            assertFalse(monitor.isCurrent(hang))
        }
        finish(timeout)
        finish(timeout)
        assertTrue(monitor.isCurrent(hang))
        finish(EngineExecResult(0, "ok"))
        assertFalse(monitor.isCurrent(hang))
        assertTrue(monitor.isCurrent(hang.copy(source = "watchdog")))
        assertTrue(monitor.isCurrent(hang.copy(kind = IncidentKind.ANR, source = "anr_trace")))
    }
}
