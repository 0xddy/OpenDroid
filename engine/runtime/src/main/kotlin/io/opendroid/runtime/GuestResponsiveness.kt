package io.opendroid.runtime

import io.opendroid.engine.api.EngineExecResult
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.instance.health.IncidentKind

/** One run. Only a resumed display can arm the frame watchdog. */
internal class GuestResponsiveness {
    private var display: Any? = null
    private var pendingSinceMs: Long? = null
    private var inputFrame = 0L
    private var probe: Any? = null

    @Volatile var frozen = false
        private set
    @Volatile var timeouts = 0
        private set
    @Volatile var probeFailed = false
        private set

    @Synchronized
    fun displayChanged(owner: Any, visible: Boolean): Boolean {
        if (!visible && display !== owner) return false
        display = if (visible) owner else null
        clearInput()
        return true
    }

    @Synchronized
    fun currentDisplay(): DisplaySession? = display as? DisplaySession

    @Synchronized
    fun input(frame: Long, nowMs: Long): Boolean {
        if (display == null || pendingSinceMs != null) return false
        pendingSinceMs = nowMs
        inputFrame = frame
        return true
    }

    @Synchronized
    fun responded(owner: Any, since: Long) {
        if (display === owner && pendingSinceMs == since) clearInput()
    }

    /** Report one transition per unanswered input, not one incident per poll. */
    @Synchronized
    fun sample(frame: Long, nowMs: Long): Long? {
        val since = pendingSinceMs ?: return null
        if (inputFrame != frame) {
            clearInput()
            return null
        }
        val elapsed = nowMs - since
        if (frozen || elapsed < 8_000L) return null
        frozen = true
        return elapsed
    }

    private fun clearInput() {
        pendingSinceMs = null
        frozen = false
    }

    @Synchronized
    fun reset() {
        clearInput()
        probe = null
        timeouts = 0
        probeFailed = false
    }

    // A manual check can overlap the health heartbeat. Late replies from a
    // paused run must not complete a subsequent probe after resume.
    @Synchronized
    fun beginProbe(): Any? {
        if (probe != null) return null
        return Any().also { probe = it }
    }

    @Synchronized
    fun finishProbe(token: Any, result: EngineExecResult?): Boolean {
        if (token !== probe) return false
        probe = null
        timeouts = if (result?.timedOut == true) timeouts + 1 else 0
        probeFailed = result?.exitCode != 0 && timeouts == 0
        return true
    }

    fun isCurrent(incident: ContainerIncident): Boolean = when {
        incident.kind == IncidentKind.UI_FREEZE -> frozen
        incident.kind == IncidentKind.SYSTEM_HANG && incident.source == "heartbeat" -> timeouts >= 2
        else -> true
    }
}
