package io.opendroid.runtime

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.instance.health.ContainerIncidentStore
import io.opendroid.instance.health.GuestIncidentParsers
import io.opendroid.instance.health.HealthLevel
import io.opendroid.instance.health.IncidentKind
import io.opendroid.instance.health.IncidentSeverity
import java.io.File
import io.opendroid.engine.api.CompletionRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Host-side, zero-fingerprint container health & incident monitor.
 *
 * Monitors active containers strictly from the host without injecting any monitoring APK or
 * agent process into the guest:
 * 1. Host filesystem watcher on `rootless/data/{anr,tombstones,system/dropbox}` (zero exec overhead).
 * 2. One-shot native frame callbacks armed only by visible user input.
 * 3. Event-driven guest diagnostics checking `/proc/meminfo`, critical service PID stability
 *    (`system_server`, `surfaceflinger`, 5 AIDL HALs), and crash/OOM/ANR/watchdog logcat lines.
 * 4. Lifecycle boot-hang / unexpected-exit capture and host `onTrimMemory` low-memory awareness.
 */
class ContainerHealthMonitor(
    private val context: Context,
    private val completions: CompletionRuntime,
    private val controller: InstanceController,
    private val instancesDir: File,
    private val scope: CoroutineScope,
    private val engineSummaryProvider: () -> String,
) {
    private class Input(val owner: DisplaySession, val since: Long) {
        val frame = CompletableDeferred<Unit>()
    }

    private class RunWatchState(
        val runId: String,
        val runStartedAtMs: Long,
    ) {
        val seenFiles = ConcurrentHashMap<String, Pair<Long, Long>>()
        var lastPids: Map<String, Int> = emptyMap()
        val response = GuestResponsiveness()
        val diagnostics = Channel<Unit>(Channel.CONFLATED)
        val inputs = Channel<Input?>(Channel.CONFLATED)
        var lastHeartbeatLatencyMs: Long? = null
        var guestMemAvailMb: Long? = null
        var guestMemTotalMb: Long? = null
        @Volatile var lastFrameCount: Long = 0L
        var lastFreezeIncidentMs: Long = 0L
        var lastOomIncidentMs: Long = 0L
        var lastHostLowMemIncidentMs: Long = 0L
        var lastArtifactHeartbeatMs: Long = 0L
        var lastProcessExitReportedRun: Boolean = false
    }

    private val store = ContainerIncidentStore(instancesDir)
    private val healthFlows = ConcurrentHashMap<String, MutableStateFlow<ContainerHealthSnapshot>>()
    private val incidentFlows = ConcurrentHashMap<String, MutableStateFlow<List<ContainerIncident>>>()
    private val runWatchStates = ConcurrentHashMap<String, RunWatchState>()
    private val monitorJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var hostLowMemoryFlag: Boolean = false

    fun start() {
        scope.launch(Dispatchers.IO) {
            controller.observeAll().collect { list ->
                val presentIds = list.map { it.instanceId }.toSet()
                for (inst in list) {
                    ensureLoaded(inst.instanceId)
                    reconcileInstance(inst)
                }
                for (trackedId in monitorJobs.keys.toList()) {
                    if (trackedId !in presentIds) {
                        monitorJobs.remove(trackedId)?.cancel()
                        runWatchStates.remove(trackedId)
                    }
                }
            }
        }
    }

    fun observeHealth(instanceId: String): StateFlow<ContainerHealthSnapshot> {
        ensureLoaded(instanceId)
        return healthFlowFor(instanceId).asStateFlow()
    }

    fun observeIncidents(instanceId: String): StateFlow<List<ContainerIncident>> {
        ensureLoaded(instanceId)
        return incidentFlowFor(instanceId).asStateFlow()
    }

    fun displayChanged(instanceId: String, runId: String?, owner: Any, visible: Boolean) {
        val watch = runWatchStates[instanceId]?.takeIf { it.runId == runId } ?: return
        if (!watch.response.displayChanged(owner, visible)) return
        watch.inputs.trySend(null)
        if (visible) watch.diagnostics.trySend(Unit)
        if (!visible) scope.launch(Dispatchers.IO) {
            if (runWatchStates[instanceId] === watch) publishSnapshot(controller.observe(instanceId).value, watch)
        }
    }

    fun recordUserInput(instanceId: String) {
        val watch = runWatchStates[instanceId] ?: return
        val display = watch.response.currentDisplay() ?: return
        val since = System.nanoTime() / 1_000_000L
        val stats = display.pollStats() // already mapped, no open/read on the UI thread
        if (!stats.open || !watch.response.input(stats.guestFrames, since)) return
        val input = Input(display, since)
        if (display.onNextFrame { input.frame.complete(Unit) }) watch.inputs.trySend(input)
        else watch.response.responded(display, since)
    }

    /** Called from Application.onTrimMemory() to correlate host LMK pressure with container exits. */
    fun onHostTrimMemory(level: Int) {
        val (hostAvailMb, hostLow) = readHostMemory()
        val criticalPressure = hostLow ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        hostLowMemoryFlag = criticalPressure
        if (!criticalPressure) return

        val now = System.currentTimeMillis()
        for (state in controller.observeAll().value) {
            if (!state.isActive) continue
            val watch = runWatchStates[state.instanceId] ?: continue
            if (now - watch.lastHostLowMemIncidentMs < HOST_LOW_MEM_COOLDOWN_MS) continue
            watch.lastHostLowMemIncidentMs = now
            watch.diagnostics.trySend(Unit)
            recordIncident(
                state.instanceId,
                ContainerIncident(
                    id = "inc-${UUID.randomUUID().toString().take(8)}",
                    instanceId = state.instanceId,
                    runId = state.activeRunId,
                    kind = IncidentKind.HOST_LOW_MEMORY,
                    severity = IncidentSeverity.WARNING,
                    timestampMs = now,
                    processName = "host:io.opendroid.app",
                    title = "宿主内存压力告警（trimLevel=$level）",
                    summary = "宿主可用内存仅 ${hostAvailMb ?: "-"} MB，系统 LMK 可能随时回收容器进程",
                    details = "onTrimMemory(level=$level), hostAvailMb=$hostAvailMb, lowMemory=$hostLow, guestAvailMb=${watch.guestMemAvailMb}",
                    source = "host_memory",
                    fingerprint = GuestIncidentParsers.sha256Short("host_low_mem|${state.activeRunId}|${now / HOST_LOW_MEM_COOLDOWN_MS}"),
                    guestMemAvailableMb = watch.guestMemAvailMb,
                    hostMemAvailableMb = hostAvailMb,
                ),
            )
            publishSnapshot(state, watch)
        }
    }

    /** Triggers an immediate full scan (filesystem artifacts + guest heartbeat + vinefb check). */
    fun probeNow(instanceId: String) {
        scope.launch(Dispatchers.IO) {
            val state = controller.observe(instanceId).value
            val watch = runWatchStates[instanceId] ?: RunWatchState(
                runId = state.activeRunId ?: "offline",
                runStartedAtMs = System.currentTimeMillis() - 86_400_000L,
            )
            scanGuestArtifactDirs(instanceId, watch, scanHistoricalWindow = true)
            if (state.status == InstanceStatus.RUNNING && state.bootCompleted) {
                runGuestHeartbeat(state, watch)
            }
            publishSnapshot(controller.observe(instanceId).value, runWatchStates[instanceId])
        }
    }

    fun clearIncidents(instanceId: String) {
        scope.launch(Dispatchers.IO) {
            val cleared = store.clear(instanceId)
            incidentFlowFor(instanceId).value = cleared
            val state = controller.observe(instanceId).value
            publishSnapshot(state, runWatchStates[instanceId])
        }
    }

    fun buildBugReportText(instanceId: String): String {
        ensureLoaded(instanceId)
        val snapshot = healthFlowFor(instanceId).value
        val incidents = incidentFlowFor(instanceId).value
        return store.formatBugReport(instanceId, snapshot, incidents, engineSummaryProvider())
    }

    private fun ensureLoaded(instanceId: String) {
        if (!incidentFlows.containsKey(instanceId)) {
            val loaded = store.load(instanceId)
            incidentFlows.putIfAbsent(instanceId, MutableStateFlow(loaded))
            healthFlowFor(instanceId)
            val state = controller.observe(instanceId).value
            publishSnapshot(state, runWatchStates[instanceId])
        }
    }

    private fun reconcileInstance(state: InstanceState) {
        val instanceId = state.instanceId
        val runId = state.activeRunId
        if (state.isActive && runId != null) {
            val existing = runWatchStates[instanceId]
            if (existing == null || existing.runId != runId) {
                val created = RunWatchState(runId = runId, runStartedAtMs = state.bootTimings.startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                runWatchStates[instanceId] = created
                monitorJobs.remove(instanceId)?.cancel()
                monitorJobs[instanceId] = scope.launch(Dispatchers.IO) {
                    monitorLoop(instanceId, created)
                }
            }
            if (state.status != InstanceStatus.RUNNING) runWatchStates[instanceId]?.let {
                it.response.reset()
                it.inputs.trySend(null)
            }
            publishSnapshot(state, runWatchStates[instanceId])
        } else {
            val prevWatch = runWatchStates[instanceId]
            monitorJobs.remove(instanceId)?.cancel()
            if (state.status == InstanceStatus.ERROR && prevWatch != null && !prevWatch.lastProcessExitReportedRun) {
                prevWatch.lastProcessExitReportedRun = true
                scope.launch(Dispatchers.IO) {
                    // Sweep any final tombstones / ANR traces written right before the container died.
                    scanGuestArtifactDirs(instanceId, prevWatch, scanHistoricalWindow = false)
                    val isBootTimeout = state.errorCode == EngineErrorCode.BOOT_TIMEOUT
                    val (hostAvailMb, _) = readHostMemory()
                    recordIncident(
                        instanceId,
                        ContainerIncident(
                            id = "inc-${UUID.randomUUID().toString().take(8)}",
                            instanceId = instanceId,
                            runId = prevWatch.runId,
                            kind = if (isBootTimeout) IncidentKind.BOOT_HANG else IncidentKind.PROCESS_EXIT,
                            severity = IncidentSeverity.CRITICAL,
                            timestampMs = System.currentTimeMillis(),
                            processName = "container:${state.instanceId}",
                            title = if (isBootTimeout) "容器启动超时卡死" else "容器异常退出（${state.errorCode ?: "ERROR"}）",
                            summary = state.errorMessage ?: state.stageMessage,
                            details = "status=${state.status}, failedStage=${state.lastFailedStage}, errorCode=${state.errorCode}, msg=${state.errorMessage}",
                            source = "lifecycle_observer",
                            fingerprint = GuestIncidentParsers.sha256Short("exit|${prevWatch.runId}|${state.errorCode}|${state.errorMessage}"),
                            guestMemAvailableMb = prevWatch.guestMemAvailMb,
                            hostMemAvailableMb = hostAvailMb,
                        ),
                    )
                    publishSnapshot(controller.observe(instanceId).value, prevWatch)
                }
            }
            runWatchStates.remove(instanceId)
            publishSnapshot(state, null)
        }
    }

    private suspend fun monitorLoop(instanceId: String, watch: RunWatchState) = coroutineScope {
        val states = controller.observe(instanceId)
        launch {
            observeArtifacts(File(instancesDir, instanceId)) {
                if (runWatchStates[instanceId] === watch) {
                    val foundNew = scanGuestArtifactDirs(instanceId, watch, false)
                    if (foundNew) {
                        val now = System.currentTimeMillis()
                        if (now - watch.lastArtifactHeartbeatMs >= ARTIFACT_HEARTBEAT_COOLDOWN_MS) {
                            watch.lastArtifactHeartbeatMs = now
                            watch.diagnostics.trySend(Unit)
                        } else {
                            publishSnapshot(states.value, watch)
                        }
                    }
                }
            }
        }
        launch {
            watch.inputs.receiveAsFlow().collectLatest { input ->
                if (input == null) return@collectLatest
                val left = (input.since + 8_000L - System.nanoTime() / 1_000_000L).coerceAtLeast(1)
                if (withTimeoutOrNull(left) { completions.awaitSignal(input.frame) } == null) {
                    if (runWatchStates[instanceId] !== watch) return@collectLatest
                    checkUiFreeze(instanceId, states.value, watch, System.currentTimeMillis())
                    watch.diagnostics.trySend(Unit)
                    publishSnapshot(states.value, watch)
                    if (watch.response.frozen) completions.awaitSignal(input.frame)
                }
                val wasFrozen = watch.response.frozen
                watch.response.responded(input.owner, input.since)
                watch.lastFrameCount = input.owner.pollStats().guestFrames
                if (wasFrozen && runWatchStates[instanceId] === watch) publishSnapshot(states.value, watch)
            }
        }
        launch {
            val left = watch.runStartedAtMs + BOOT_HANG_THRESHOLD_MS - System.currentTimeMillis()
            val finished = withTimeoutOrNull(left) {
                states.first { it.bootCompleted || !it.isActive || it.activeRunId != watch.runId }
            }
            if (finished != null) return@launch
            val now = System.currentTimeMillis()
            val state = states.value
            if (state.isActive && state.activeRunId == watch.runId && !state.bootCompleted) {
                val (hostAvailMb, _) = readHostMemory()
                recordIncident(
                    instanceId,
                    ContainerIncident(
                        id = "inc-${UUID.randomUUID().toString().take(8)}",
                        instanceId = instanceId,
                        runId = watch.runId,
                        kind = IncidentKind.BOOT_HANG,
                        severity = IncidentSeverity.WARNING,
                        timestampMs = now,
                        processName = "init/system_server",
                        title = "容器启动缓慢或卡住（>${BOOT_HANG_THRESHOLD_MS / 1000}s）",
                        summary = "启动耗时已达 ${(now - watch.runStartedAtMs) / 1000} 秒，当前阶段：${state.stageMessage}",
                        details = "bootStage=${state.bootStage}, progress=${state.progress}, stageMessage=${state.stageMessage}",
                        source = "boot_watchdog",
                        fingerprint = GuestIncidentParsers.sha256Short("boot_hang|${watch.runId}"),
                        hostMemAvailableMb = hostAvailMb,
                    ),
                )
            }

        }
        states.map { it.activeRunId == watch.runId && it.bootCompleted && it.status == InstanceStatus.RUNNING }
            .distinctUntilChanged().collectLatest { running ->
                if (!running) return@collectLatest
                watch.diagnostics.trySend(Unit)
                for (event in watch.diagnostics) {
                    if (runWatchStates[instanceId] !== watch) break
                    runGuestHeartbeat(states.value, watch)
                    if (runWatchStates[instanceId] !== watch) break
                    publishSnapshot(states.value, watch)
                }
            }
    }

    private fun checkUiFreeze(
        instanceId: String,
        state: InstanceState,
        watch: RunWatchState,
        now: Long,
    ) {
        val frameCount = watch.response.currentDisplay()?.pollStats()?.guestFrames ?: return
        watch.lastFrameCount = frameCount
        if (state.status != InstanceStatus.RUNNING) return
        val elapsed = watch.response.sample(frameCount, System.nanoTime() / 1_000_000L) ?: return
        if (now - watch.lastFreezeIncidentMs < UI_FREEZE_COOLDOWN_MS) return
        watch.lastFreezeIncidentMs = now
        val (hostAvailMb, _) = readHostMemory()
        recordIncident(
            instanceId,
            ContainerIncident(
                id = "inc-${UUID.randomUUID().toString().take(8)}",
                instanceId = instanceId,
                runId = watch.runId,
                kind = IncidentKind.UI_FREEZE,
                severity = IncidentSeverity.CRITICAL,
                timestampMs = now,
                processName = "surfaceflinger/ui",
                title = "容器画面疑似卡死（输入无帧响应）",
                summary = "宿主输入后连续 ${elapsed / 1000} 秒未产生新帧（frameCount=$frameCount）",
                details = "frameCount=$frameCount, " +
                    "guestAvailMb=${watch.guestMemAvailMb}, hostAvailMb=$hostAvailMb, pids=${watch.lastPids}",
                source = "vinefb_watchdog",
                fingerprint = GuestIncidentParsers.sha256Short("ui_freeze|${watch.runId}|$frameCount|${now / UI_FREEZE_COOLDOWN_MS}"),
                guestMemAvailableMb = watch.guestMemAvailMb,
                hostMemAvailableMb = hostAvailMb,
            ),
        )
    }

    private fun scanGuestArtifactDirs(
        instanceId: String,
        watch: RunWatchState,
        scanHistoricalWindow: Boolean,
    ): Boolean {
        val guestDataDir = File(instancesDir, "$instanceId/rootless/data")
        if (!guestDataDir.isDirectory) return false
        val minTimestampMs = if (scanHistoricalWindow) {
            System.currentTimeMillis() - 86_400_000L
        } else {
            watch.runStartedAtMs - 10_000L
        }
        val (hostAvailMb, _) = readHostMemory()
        // Guest filesystems can round timestamps down to a whole second.
        fun File.originRun() = watch.runId.takeIf { lastModified() / 1000 >= watch.runStartedAtMs / 1000 }
        var foundNew = false


        // 1. /data/anr/
        foundNew = scanDir(File(guestDataDir, "anr"), watch, minTimestampMs) { file, text ->
            val inc = GuestIncidentParsers.parseAnrTrace(
                instanceId = instanceId,
                runId = file.originRun(),
                fileName = file.name,
                text = text,
                timestampMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
            ).copy(guestMemAvailableMb = watch.guestMemAvailMb, hostMemAvailableMb = hostAvailMb)
            recordIncident(instanceId, inc)
        } || foundNew

        // 2. /data/tombstones/
        foundNew = scanDir(
            dir = File(guestDataDir, "tombstones"),
            watch = watch,
            minTimestampMs = minTimestampMs,
            fileFilter = { f -> !f.name.endsWith(".pb", ignoreCase = true) },
        ) { file, text ->
            val inc = GuestIncidentParsers.parseTombstone(
                instanceId = instanceId,
                runId = file.originRun(),
                fileName = file.name,
                text = text,
                timestampMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
            ).copy(guestMemAvailableMb = watch.guestMemAvailMb, hostMemAvailableMb = hostAvailMb)
            if (!GuestIncidentParsers.isKnownRootlessNoise(inc)) {
                recordIncident(instanceId, inc)
            }
        } || foundNew

        // 3. /data/system/dropbox/ (skip binary protobufs and redundant SYSTEM_TOMBSTONE mirrors)
        foundNew = scanDir(
            dir = File(guestDataDir, "system/dropbox"),
            watch = watch,
            minTimestampMs = minTimestampMs,
            fileFilter = { f ->
                val lower = f.name.lowercase(java.util.Locale.ROOT)
                !lower.endsWith(".dat") && !lower.endsWith(".pb") && "system_tombstone" !in lower
            },
        ) { file, text ->
            val inc = GuestIncidentParsers.parseDropboxEntry(
                instanceId = instanceId,
                runId = file.originRun(),
                fileName = file.name,
                text = text,
                timestampMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
            )?.copy(guestMemAvailableMb = watch.guestMemAvailMb, hostMemAvailableMb = hostAvailMb)
            if (inc != null && !GuestIncidentParsers.isKnownRootlessNoise(inc)) {
                recordIncident(instanceId, inc)
            }
        } || foundNew

        return foundNew
    }

    private fun scanDir(
        dir: File,
        watch: RunWatchState,
        minTimestampMs: Long,
        fileFilter: (File) -> Boolean = { true },
        onNewFile: (File, String) -> Unit,
    ): Boolean {
        if (!dir.isDirectory) return false
        val files = runCatching { dir.listFiles { f -> f.isFile && f.length() > 0L && fileFilter(f) } }.getOrNull().orEmpty()
        var foundNew = false
        for (file in files.sortedByDescending { it.lastModified() }.take(30)) {
            val mtime = file.lastModified()
            if (mtime > 0L && mtime < minTimestampMs) continue
            val sig = mtime to file.length()
            val key = file.absolutePath
            if (watch.seenFiles[key] == sig) continue
            watch.seenFiles[key] = sig
            val text = readTextBounded(file) ?: continue
            if (text.isNotBlank()) {
                foundNew = true
                runCatching { onNewFile(file, text) }
            }
        }
        return foundNew
    }

    private suspend fun runGuestHeartbeat(state: InstanceState, watch: RunWatchState) {
        val instanceId = state.instanceId
        if (runWatchStates[instanceId] !== watch || state.status != InstanceStatus.RUNNING) return
        val token = watch.response.beginProbe() ?: return
        val startNs = System.nanoTime()
        val res = try {
            controller.execInGuest(
                instanceId = instanceId,
                argv = listOf("/system/bin/sh", "-c", HEARTBEAT_SHELL_CMD),
                timeoutMs = HEARTBEAT_TIMEOUT_MS,
            )
        } catch (cancelled: CancellationException) {
            watch.response.finishProbe(token, null)
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val current = controller.observe(instanceId).value
        if (runWatchStates[instanceId] !== watch || current.activeRunId != watch.runId ||
            current.status != InstanceStatus.RUNNING || !current.bootCompleted
        ) {
            watch.response.finishProbe(token, null)
            return
        }
        if (!watch.response.finishProbe(token, res)) return
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        val (hostAvailMb, _) = readHostMemory()

        if (res == null || res.exitCode != 0) {
            if (watch.response.timeouts == 2) {
                recordIncident(
                    instanceId,
                    ContainerIncident(
                        id = "inc-${UUID.randomUUID().toString().take(8)}",
                        instanceId = instanceId,
                        runId = watch.runId,
                        kind = IncidentKind.SYSTEM_HANG,
                        severity = IncidentSeverity.CRITICAL,
                        timestampMs = now,
                        processName = "guest_system",
                        title = "容器心跳连续失联（疑似死锁/假死）",
                        summary = "连续 ${watch.response.timeouts} 次客体命令执行超时（耗时 ${elapsedMs}ms，err=${res?.error ?: "exception"}）",
                        details = "exit=${res?.exitCode}, error=${res?.error}, lastPids=${watch.lastPids}, lastFrameCount=${watch.lastFrameCount}",
                        source = "heartbeat",
                        fingerprint = GuestIncidentParsers.sha256Short("hang|${watch.runId}|${now / 60_000L}"),
                        guestMemAvailableMb = watch.guestMemAvailMb,
                        hostMemAvailableMb = hostAvailMb,
                    ),
                )
            }
            return
        }

        watch.lastHeartbeatLatencyMs = elapsedMs

        val body = res.output
        val memSection = extractSection(body, "===MEM===", "===PIDS===")
        val pidSection = extractSection(body, "===PIDS===", "===LOGS===")
        val logSection = extractSection(body, "===LOGS===", null)

        val (availMb, totalMb) = GuestIncidentParsers.parseMemInfoMb(memSection)
        watch.guestMemAvailMb = availMb
        watch.guestMemTotalMb = totalMb

        // Detect low guest memory / imminent OOM.
        if (availMb != null && availMb < GUEST_LOW_MEM_MB && (now - watch.lastOomIncidentMs) >= OOM_COOLDOWN_MS) {
            watch.lastOomIncidentMs = now
            recordIncident(
                instanceId,
                ContainerIncident(
                    id = "inc-${UUID.randomUUID().toString().take(8)}",
                    instanceId = instanceId,
                    runId = watch.runId,
                    kind = IncidentKind.OOM,
                    severity = if (availMb < 100L) IncidentSeverity.CRITICAL else IncidentSeverity.WARNING,
                    timestampMs = now,
                    processName = "guest_memory",
                    title = "容器可用内存过低（${availMb} MB）",
                    summary = "容器可用内存仅 ${availMb} MB / ${totalMb ?: "-"} MB，存在 OOM/LMK 强杀风险",
                    details = memSection.trim(),
                    source = "heartbeat_meminfo",
                    fingerprint = GuestIncidentParsers.sha256Short("lowmem|${watch.runId}|${now / OOM_COOLDOWN_MS}"),
                    guestMemAvailableMb = availMb,
                    hostMemAvailableMb = hostAvailMb,
                ),
            )
        }

        // Detect critical service or HAL crashes/restarts via PID mutations.
        val currentPids = GuestIncidentParsers.parseCriticalPids(pidSection)
        val prevPids = watch.lastPids
        if (prevPids.isNotEmpty() && currentPids.isNotEmpty()) {
            for ((svc, oldPid) in prevPids) {
                val newPid = currentPids[svc]
                if (newPid == null || newPid != oldPid) {
                    val isHal = svc.startsWith("android.hardware.")
                    recordIncident(
                        instanceId,
                        ContainerIncident(
                            id = "inc-${UUID.randomUUID().toString().take(8)}",
                            instanceId = instanceId,
                            runId = watch.runId,
                            kind = if (isHal) IncidentKind.HAL_CRASH else IncidentKind.PROCESS_EXIT,
                            severity = IncidentSeverity.CRITICAL,
                            timestampMs = now,
                            processName = svc,
                            title = if (newPid == null) "核心服务消失：$svc" else "核心服务异常重启：$svc",
                            summary = if (newPid == null) {
                                "$svc（原 PID=$oldPid）在运行期间意外退出"
                            } else {
                                "$svc 发生崩溃重启（PID $oldPid → $newPid）"
                            },
                            details = "service=$svc, oldPid=$oldPid, newPid=${newPid ?: "missing"}, guestAvailMb=$availMb, hostAvailMb=$hostAvailMb",
                            source = "pid_watchdog",
                            fingerprint = GuestIncidentParsers.sha256Short("pid|$svc|$oldPid|${newPid ?: -1}"),
                            guestMemAvailableMb = availMb,
                            hostMemAvailableMb = hostAvailMb,
                        ),
                    )
                }
            }
        }
        if (currentPids.isNotEmpty()) {
            watch.lastPids = currentPids
        }

        // Parse recent crash/OOM/ANR/watchdog logcat lines.
        val logIncidents = GuestIncidentParsers.parseLogcatBugLines(
            instanceId = instanceId,
            runId = watch.runId,
            logSection = logSection,
            timestampMs = now,
        )
        for (inc in logIncidents) {
            recordIncident(
                instanceId,
                inc.copy(guestMemAvailableMb = availMb, hostMemAvailableMb = hostAvailMb),
            )
        }
    }

    private fun recordIncident(instanceId: String, incident: ContainerIncident) {
        val (updated, _) = store.record(instanceId, incident)
        incidentFlowFor(instanceId).value = updated
    }

    private fun publishSnapshot(state: InstanceState, watch: RunWatchState?) {
        val incidents = incidentFlowFor(state.instanceId).value
        val counts = incidents.groupingBy { it.kind }.eachCount()
        val (hostAvailMb, hostLow) = readHostMemory()
        val currentRunCrit = state.activeRunId?.let { runId ->
            incidents.firstOrNull {
                it.runId == runId && it.severity == IncidentSeverity.CRITICAL &&
                    watch?.response?.isCurrent(it) == true
            }
        }

        val level = when {
            !state.isActive -> HealthLevel.IDLE
            watch != null && (watch.response.timeouts >= 2 || watch.response.frozen) -> HealthLevel.UNRESPONSIVE
            currentRunCrit != null || hostLow || hostLowMemoryFlag -> HealthLevel.DEGRADED
            watch != null && ((watch.guestMemAvailMb ?: Long.MAX_VALUE) < GUEST_LOW_MEM_MB || watch.response.timeouts == 1 || watch.response.probeFailed) -> HealthLevel.WARNING
            else -> HealthLevel.HEALTHY
        }

        val summary = when (level) {
            HealthLevel.IDLE -> if (incidents.isEmpty()) "未运行 · 暂无历史异常" else "未运行 · 已记录 ${incidents.size} 条历史异常"
            HealthLevel.UNRESPONSIVE -> if (watch?.response?.frozen == true) "检测到画面输入无响应（疑似卡死）" else "容器心跳失联（疑似死锁/假死）"
            HealthLevel.DEGRADED -> currentRunCrit?.title ?: "宿主内存紧张（存在 OOM 风险）"
            HealthLevel.WARNING -> if (watch?.response?.probeFailed == true) "暂时无法执行客体探针" else "内存偏低或探针响应偏慢"
            HealthLevel.HEALTHY -> "运行健康 · 实时监控 ANR / OOM / 崩溃 / 卡死"
        }

        healthFlowFor(state.instanceId).value = ContainerHealthSnapshot(
            instanceId = state.instanceId,
            level = level,
            monitoringActive = state.isActive,
            lastProbeAtMs = System.currentTimeMillis(),
            lastHeartbeatLatencyMs = watch?.lastHeartbeatLatencyMs,
            consecutiveHeartbeatTimeouts = watch?.response?.timeouts ?: 0,
            guestMemAvailableMb = watch?.guestMemAvailMb,
            guestMemTotalMb = watch?.guestMemTotalMb,
            hostMemAvailableMb = hostAvailMb,
            hostLowMemory = hostLow || hostLowMemoryFlag,
            lastFrameCount = watch?.lastFrameCount ?: 0L,
            uiFreezeSuspected = watch?.response?.frozen == true,
            criticalServicePids = watch?.lastPids.orEmpty(),
            totalIncidentCount = incidents.size,
            countsByKind = counts,
            latestCriticalIncident = currentRunCrit,
            statusSummary = summary,
        )
    }

    private fun readTextBounded(file: File): String? = runCatching {
        val rawStream = if (file.name.endsWith(".gz", ignoreCase = true)) {
            GZIPInputStream(file.inputStream().buffered())
        } else {
            file.inputStream().buffered()
        }
        rawStream.use { input ->
            val buf = ByteArray(MAX_READ_BYTES)
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            String(buf, 0, total, Charsets.UTF_8)
        }
    }.getOrNull()

    private fun readHostMemory(): Pair<Long?, Boolean> {
        val am = runCatching { context.getSystemService(ActivityManager::class.java) }.getOrNull()
            ?: return null to false
        val info = ActivityManager.MemoryInfo()
        runCatching { am.getMemoryInfo(info) }.getOrNull() ?: return null to false
        return (info.availMem / (1024L * 1024L)) to info.lowMemory
    }

    private fun extractSection(text: String, startMarker: String, endMarker: String?): String {
        val startIdx = text.indexOf(startMarker)
        if (startIdx < 0) return ""
        val afterStart = startIdx + startMarker.length
        val endIdx = if (endMarker != null) text.indexOf(endMarker, afterStart) else -1
        return if (endIdx > afterStart) text.substring(afterStart, endIdx) else text.substring(afterStart)
    }

    private fun healthFlowFor(instanceId: String): MutableStateFlow<ContainerHealthSnapshot> =
        healthFlows.computeIfAbsent(instanceId) { MutableStateFlow(ContainerHealthSnapshot(instanceId = instanceId)) }

    private fun incidentFlowFor(instanceId: String): MutableStateFlow<List<ContainerIncident>> =
        incidentFlows.computeIfAbsent(instanceId) { MutableStateFlow(emptyList()) }

    companion object {
        private const val MAX_READ_BYTES = 64 * 1024
        private const val HEARTBEAT_TIMEOUT_MS = 5_000L
        private const val UI_FREEZE_COOLDOWN_MS = 30_000L
        private const val BOOT_HANG_THRESHOLD_MS = 90_000L
        private const val GUEST_LOW_MEM_MB = 180L
        private const val OOM_COOLDOWN_MS = 60_000L
        private const val HOST_LOW_MEM_COOLDOWN_MS = 60_000L
        private const val ARTIFACT_HEARTBEAT_COOLDOWN_MS = 10_000L

        private const val HEARTBEAT_SHELL_CMD =
            "echo '===MEM==='; head -n 5 /proc/meminfo 2>/dev/null; " +
                "echo '===PIDS==='; " +
                "for p in system_server surfaceflinger " +
                "android.hardware.sensors-service.multihal " +
                "android.hardware.camera.provider-service " +
                "android.hardware.gnss-service " +
                "android.hardware.health-service " +
                "android.hardware.vibrator-service; do " +
                "pid=\$(pidof \"\$p\" 2>/dev/null | cut -d' ' -f1); " +
                "[ -n \"\$pid\" ] && echo \"\$p=\$pid\"; " +
                "done; " +
                "echo '===LOGS==='; " +
                "logcat -d -b crash,events -t 35 2>/dev/null | " +
                "grep -iE 'am_anr|am_low_memory|lowmemorykiller|OutOfMemoryError|FATAL EXCEPTION|Fatal signal|WATCHDOG KILLING' | tail -n 12; " +
                "true"
    }
}
