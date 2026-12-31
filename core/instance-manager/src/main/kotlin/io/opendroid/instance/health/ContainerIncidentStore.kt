package io.opendroid.instance.health

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Host-private persistent JSONL incident ring buffer stored at `instances/<id>/health-incidents.jsonl`
 * (strictly outside `rootless/` so zero monitoring files ever enter the guest container).
 */
class ContainerIncidentStore(
    private val instancesRootDir: File,
    private val maxIncidentsPerInstance: Int = 200,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    fun load(instanceId: String): List<ContainerIncident> = synchronized(lock) {
        coalesceAnrs(readRecords(instanceId))
    }

    private fun readRecords(instanceId: String): List<ContainerIncident> {
        val file = storeFile(instanceId)
        if (!file.isFile) return emptyList()
        val items = mutableListOf<ContainerIncident>()
        runCatching {
            file.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    runCatching { json.decodeFromString(ContainerIncident.serializer(), trimmed) }
                        .onSuccess { inc ->
                            if (!GuestIncidentParsers.isKnownRootlessNoise(inc)) {
                                items.add(inc)
                            }
                        }
                }
            }
        }
        return items.sortedByDescending { it.timestampMs }
    }

    private val tracePid = Regex("""(?m)^----- pid (\d+) at """)
    private val dropboxPid = Regex("""(?m)^PID:\s*(\d+)\s*$""")

    // Keep both original fingerprints on disk. The same ANR can arrive in
    // either order, and existing installations can already contain both.
    private fun coalesceAnrs(records: List<ContainerIncident>): List<ContainerIncident> {
        val results = records.toMutableList()
        for (report in records) {
            if (report.kind != IncidentKind.ANR || !report.source.startsWith("dropbox:")) continue
            val pid = dropboxPid.find(report.details)?.groupValues?.get(1) ?: continue
            val trace = results.asSequence().filter {
                it.kind == IncidentKind.ANR && it.source.startsWith("anr_trace:") &&
                    it.runId == report.runId && it.summary == report.summary &&
                    kotlin.math.abs(it.timestampMs - report.timestampMs) <= 5_000 &&
                    tracePid.find(it.details)?.groupValues?.get(1) == pid
            }.minByOrNull { kotlin.math.abs(it.timestampMs - report.timestampMs) } ?: continue
            val first = minOf(results.indexOf(trace), results.indexOf(report))
            results.remove(trace)
            results.remove(report)
            results.add(first, report.copy(
                id = trace.id,
                timestampMs = maxOf(trace.timestampMs, report.timestampMs),
                source = "${report.source} + ${trace.source}",
                details = "${trace.details}\n\n${report.details}",
            ))
        }
        return results
    }

    /**
     * Appends [incident] unless its [ContainerIncident.fingerprint] is already stored,
     * pruning oldest records beyond [maxIncidentsPerInstance] atomically.
     * Returns the updated newest-first incident list and whether the incident was newly added.
     */
    fun record(instanceId: String, incident: ContainerIncident): Pair<List<ContainerIncident>, Boolean> = synchronized(lock) {
        val existing = readRecords(instanceId).toMutableList()
        if (existing.any { it.fingerprint == incident.fingerprint }) {
            return coalesceAnrs(existing) to false
        }
        existing.add(0, incident)
        val trimmed = if (existing.size > maxIncidentsPerInstance) {
            existing.take(maxIncidentsPerInstance)
        } else {
            existing
        }
        persistAtomic(instanceId, trimmed)
        coalesceAnrs(trimmed) to true
    }

    fun clear(instanceId: String): List<ContainerIncident> = synchronized(lock) {
        runCatching { Files.deleteIfExists(storeFile(instanceId).toPath()) }
        emptyList()
    }

    fun formatBugReport(
        instanceId: String,
        snapshot: ContainerHealthSnapshot,
        incidents: List<ContainerIncident>,
        engineSummary: String,
    ): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        appendLine("=== OpenDroid 容器健康监控与异常收集报告 ===")
        appendLine("生成时间: ${fmt.format(Date())}")
        appendLine("实例标识: $instanceId")
        appendLine("引擎信息: $engineSummary")
        appendLine("健康状态: ${snapshot.level} (${snapshot.statusSummary})")
        appendLine("容器内存: ${snapshot.guestMemAvailableMb ?: "-"} MB 可用 / ${snapshot.guestMemTotalMb ?: "-"} MB 总计")
        appendLine("宿主内存: ${snapshot.hostMemAvailableMb ?: "-"} MB 可用 (lowMemory=${snapshot.hostLowMemory})")
        appendLine("最近帧数: ${snapshot.lastFrameCount} (卡死疑点=${snapshot.uiFreezeSuspected})")
        appendLine("心跳延迟: ${snapshot.lastHeartbeatLatencyMs?.let { "${it} ms" } ?: "-"} (连续超时=${snapshot.consecutiveHeartbeatTimeouts})")
        if (snapshot.criticalServicePids.isNotEmpty()) {
            appendLine("核心进程 PID: ${snapshot.criticalServicePids.entries.joinToString { "${it.key}=${it.value}" }}")
        }
        appendLine("累计异常数: ${incidents.size}")
        if (snapshot.countsByKind.isNotEmpty()) {
            appendLine("分类统计: ${snapshot.countsByKind.entries.joinToString { "${it.key}=${it.value}" }}")
        }
        appendLine()
        if (incidents.isEmpty()) {
            appendLine("（暂无 ANR / OOM / 崩溃 / 卡死记录）")
        } else {
            for ((idx, inc) in incidents.withIndex()) {
                appendLine("------------------------------------------------------------")
                appendLine("#${idx + 1} [${inc.kind} / ${inc.severity}] ${inc.title}")
                appendLine("时间: ${fmt.format(Date(inc.timestampMs))} | 进程: ${inc.processName} | 来源: ${inc.source}")
                if (inc.guestMemAvailableMb != null || inc.hostMemAvailableMb != null) {
                    appendLine("内存现场: 容器可用=${inc.guestMemAvailableMb ?: "-"} MB, 宿主可用=${inc.hostMemAvailableMb ?: "-"} MB")
                }
                appendLine("摘要: ${inc.summary}")
                if (inc.details.isNotBlank()) {
                    appendLine("详细堆栈/现场:")
                    appendLine(inc.details)
                }
            }
        }
    }

    private fun storeFile(instanceId: String): File =
        File(File(instancesRootDir, instanceId), STORE_FILENAME)

    private fun persistAtomic(instanceId: String, incidents: List<ContainerIncident>) {
        val dir = File(instancesRootDir, instanceId)
        if (!dir.isDirectory) return
        val target = storeFile(instanceId)
        val tmp = File(dir, "$STORE_FILENAME.tmp.${System.nanoTime()}")
        try {
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                for (inc in incidents) {
                    writer.write(json.encodeToString(inc))
                    writer.newLine()
                }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    companion object {
        const val STORE_FILENAME = "health-incidents.jsonl"
    }
}
