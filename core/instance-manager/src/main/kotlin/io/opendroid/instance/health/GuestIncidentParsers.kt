package io.opendroid.instance.health

import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Pure JVM parsers for guest Android ANR traces, native tombstones, DropBox entries,
 * `/proc/meminfo`, critical service PID tables, and crash/event logcat snippets.
 */
object GuestIncidentParsers {

    private const val MAX_DETAILS_CHARS = 4_800

    fun parseAnrTrace(
        instanceId: String,
        runId: String?,
        fileName: String,
        text: String,
        timestampMs: Long,
    ): ContainerIncident {
        val lines = text.lineSequence().take(900).takeWhile { !it.startsWith("----- end ") }.toList()
        val cmdLine = lines.firstOrNull { it.startsWith("Cmd line:") }
            ?.removePrefix("Cmd line:")?.trim().orEmpty()
        val subject = lines.firstOrNull { it.startsWith("Subject:") }
            ?.removePrefix("Subject:")?.trim().orEmpty()
        val pidLine = lines.firstOrNull { it.startsWith("----- pid ") }.orEmpty()
        // In a rootless guest, procfs can retain zygote's original command line.
        val windowOwner = Regex("""Input dispatching timed out \([0-9a-fA-F]+ ([a-zA-Z0-9_.]+)/""")
            .find(subject)?.groupValues?.get(1)
        val process = if (cmdLine.startsWith("/system/bin/app_process") && windowOwner != null) {
            windowOwner
        } else cmdLine.ifBlank { Regex("""pid\s+\d+""").find(pidLine)?.value ?: fileName }

        // Android also writes diagnostic traces here before the watchdog
        // deadline. Only honor the explicit header before the first dump.
        val preWatchdog = lines.takeWhile { !it.startsWith("-----") }
            .any { it.trim() == "Watchdog-Type: pre_watchdog" }

        // Capture header + main thread stack snippet for actionable ANR triage.
        val snippet = buildString {
            if (preWatchdog) appendLine("Watchdog-Type: pre_watchdog")
            if (pidLine.isNotBlank()) appendLine(pidLine)
            if (cmdLine.isNotBlank()) appendLine("Cmd line: $cmdLine")
            if (subject.isNotBlank()) appendLine("Subject: $subject")
            val mainIdx = lines.indexOfFirst { it.startsWith("\"main\"") }
            val start = if (mainIdx >= 0) mainIdx else 0
            val render = lines.indexOfFirst { it.startsWith("\"RenderThread\"") }
            val draws = lines.drop(start).take(25).any { "syncAndDrawFrame" in it }
            if (draws && render >= 0) {
                for (index in listOf(start, render)) {
                    lines.drop(index).take(26).takeWhile { it.isNotBlank() }
                        .filterNot { it.trimStart().startsWith("|") }
                        .take(if (index == start) 9 else 20)
                        .forEach { appendLine(it.substringBefore(" (BuildId:")) }
                }
            } else {
                lines.drop(start).take(38).forEach { appendLine(it) }
            }
        }.trim().take(MAX_DETAILS_CHARS)

        val summary = subject.ifBlank {
            if (preWatchdog) "系统线程响应较慢，已采集堆栈" else "容器进程 $process 发生 ANR（文件：$fileName）"
        }
        return ContainerIncident(
            id = "inc-${UUID.randomUUID().toString().take(8)}",
            instanceId = instanceId,
            runId = runId,
            kind = if (preWatchdog) IncidentKind.SYSTEM_WARNING else IncidentKind.ANR,
            severity = if (preWatchdog) IncidentSeverity.WARNING else IncidentSeverity.CRITICAL,
            timestampMs = timestampMs,
            processName = process,
            title = if (preWatchdog) "系统看门狗预警" else "ANR：$process",
            summary = summary,
            details = snippet.ifBlank { text.take(MAX_DETAILS_CHARS) },
            source = "anr_trace:$fileName",
            fingerprint = sha256Short("anr|$fileName|$process|$subject"),
        )
    }

    fun parseTombstone(
        instanceId: String,
        runId: String?,
        fileName: String,
        text: String,
        timestampMs: Long,
    ): ContainerIncident {
        val lines = text.lineSequence().take(220).toList()
        val pidHeader = lines.firstOrNull { it.startsWith("pid:") }.orEmpty()
        val process = Regex(""">>>\s*([^<\s]+)\s*<<<""").find(pidHeader)?.groupValues?.getOrNull(1)
            ?: Regex("""name:\s*([^\s,]+)""").find(pidHeader)?.groupValues?.getOrNull(1)
            ?: fileName
        val signalLine = lines.firstOrNull { it.startsWith("signal ") }.orEmpty()
        val abortLine = lines.firstOrNull { it.startsWith("Abort message:") }.orEmpty()
        val btIdx = lines.indexOfFirst { it.trim() == "backtrace:" }

        val snippet = buildString {
            if (pidHeader.isNotBlank()) appendLine(pidHeader)
            if (signalLine.isNotBlank()) appendLine(signalLine)
            if (abortLine.isNotBlank()) appendLine(abortLine)
            if (btIdx >= 0) {
                for (l in lines.drop(btIdx).take(26)) {
                    if (l.isBlank() && l != lines[btIdx]) break
                    appendLine(l)
                }
            }
        }.trim().take(MAX_DETAILS_CHARS)

        val summary = buildList {
            if (signalLine.isNotBlank()) add(signalLine)
            if (abortLine.isNotBlank()) add(abortLine)
        }.joinToString(" | ").ifBlank { "容器原生进程 $process 崩溃（$fileName）" }

        val isHal = process.contains("android.hardware.") || process.contains("surfaceflinger")
        return ContainerIncident(
            id = "inc-${UUID.randomUUID().toString().take(8)}",
            instanceId = instanceId,
            runId = runId,
            kind = if (isHal) IncidentKind.HAL_CRASH else IncidentKind.NATIVE_CRASH,
            severity = IncidentSeverity.CRITICAL,
            timestampMs = timestampMs,
            processName = process,
            title = if (isHal) "HAL/核心原生崩溃：$process" else "Native 崩溃：$process",
            summary = summary,
            details = snippet.ifBlank { text.take(MAX_DETAILS_CHARS) },
            source = "tombstone:$fileName",
            fingerprint = sha256Short("tombstone|$fileName|$process|$signalLine|$abortLine"),
        )
    }

    fun parseDropboxEntry(
        instanceId: String,
        runId: String?,
        fileName: String,
        text: String,
        timestampMs: Long,
    ): ContainerIncident? {
        val lower = fileName.lowercase(Locale.ROOT)
        // Skip binary protobuf dumps and DropBox mirrors of /data/tombstones/ (already parsed directly).
        if (lower.endsWith(".dat") || lower.endsWith(".pb") || "system_tombstone" in lower) {
            return null
        }
        val isWtf = "wtf" in lower
        val kind = when {
            "watchdog" in lower -> IncidentKind.SYSTEM_HANG
            "_anr" in lower || "anr@" in lower -> IncidentKind.ANR
            "tombstone" in lower || "native_crash" in lower -> IncidentKind.NATIVE_CRASH
            "lowmem" in lower || "oom" in lower -> IncidentKind.OOM
            isWtf -> IncidentKind.SYSTEM_WARNING
            "crash" in lower -> IncidentKind.JAVA_CRASH
            else -> return null
        }

        if (isWtf && isExpectedRootlessBpfWtf(text)) {
            return null
        }

        val lines = text.lineSequence().take(120).toList()
        val process = lines.firstOrNull { it.startsWith("Process:") }
            ?.removePrefix("Process:")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: lines.firstOrNull { it.startsWith("Package:") }
                ?.removePrefix("Package:")?.trim()?.substringBefore(' ')
                ?.takeIf { it.isNotBlank() }
            ?: fileName.substringBefore('@')
        val subject = lines.firstOrNull { it.startsWith("Subject:") }
            ?.removePrefix("Subject:")?.trim().orEmpty()
        val exceptionLine = lines.firstOrNull {
            it.contains("Exception") || it.contains("Error:") || it.startsWith("Caused by:")
        }?.trim().orEmpty()

        val summary = subject.ifBlank { exceptionLine }.ifBlank { "DropBox 记录：$fileName" }
        val severity = when {
            isWtf -> IncidentSeverity.INFO
            kind == IncidentKind.SYSTEM_HANG || kind == IncidentKind.ANR ||
                kind == IncidentKind.OOM || kind == IncidentKind.NATIVE_CRASH -> IncidentSeverity.CRITICAL
            else -> if ("system_server" in lower || "system_app" in lower) IncidentSeverity.CRITICAL else IncidentSeverity.WARNING
        }
        val titlePrefix = when {
            isWtf -> "系统告警(WTF)"
            kind == IncidentKind.ANR -> "ANR"
            kind == IncidentKind.OOM -> "OOM / 低内存"
            kind == IncidentKind.NATIVE_CRASH -> "Native 崩溃"
            kind == IncidentKind.SYSTEM_HANG -> "系统 Watchdog 卡死"
            else -> "Java 崩溃"
        }

        return ContainerIncident(
            id = "inc-${UUID.randomUUID().toString().take(8)}",
            instanceId = instanceId,
            runId = runId,
            kind = kind,
            severity = severity,
            timestampMs = timestampMs,
            processName = process,
            title = "$titlePrefix：$process",
            summary = summary,
            details = lines.take(65).joinToString("\n").take(MAX_DETAILS_CHARS),
            source = "dropbox:$fileName",
            fingerprint = sha256Short("dropbox|$fileName|$process|$summary"),
        )
    }

    /** Parses `/proc/meminfo` returning `(MemAvailable MB, MemTotal MB)`. */
    fun parseMemInfoMb(meminfoText: String): Pair<Long?, Long?> {
        var totalKb: Long? = null
        var availKb: Long? = null
        var freeKb: Long? = null
        for (line in meminfoText.lineSequence()) {
            when {
                line.startsWith("MemTotal:") -> totalKb = extractFirstLong(line)
                line.startsWith("MemAvailable:") -> availKb = extractFirstLong(line)
                line.startsWith("MemFree:") -> freeKb = extractFirstLong(line)
            }
        }
        val availMb = (availKb ?: freeKb)?.div(1024L)
        val totalMb = totalKb?.div(1024L)
        return availMb to totalMb
    }

    /** Parses `service_key=pid` lines emitted by the host heartbeat command. */
    fun parseCriticalPids(pidSection: String): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (raw in pidSection.lineSequence()) {
            val line = raw.trim()
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val name = line.substring(0, eq).trim()
            val pid = line.substring(eq + 1).trim().substringBefore(' ').toIntOrNull()
            if (name.isNotEmpty() && pid != null && pid > 0) {
                out[name] = pid
            }
        }
        return out
    }

    /** Extracts structured OOM / ANR / Watchdog / Java Crash incidents from filtered guest logcat lines. */
    fun parseLogcatBugLines(
        instanceId: String,
        runId: String?,
        logSection: String,
        timestampMs: Long,
    ): List<ContainerIncident> {
        val results = mutableListOf<ContainerIncident>()
        val seen = mutableSetOf<String>()
        for (raw in logSection.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("WARNING: linker:")) continue
            val lower = line.lowercase(Locale.ROOT)
            val (kind, title, process) = when {
                "watchdog killing system process" in lower -> Triple(
                    IncidentKind.SYSTEM_HANG,
                    "Watchdog 强杀 system_server",
                    "system_server",
                )
                "am_anr" in lower -> {
                    val proc = Regex("""am_anr\s*:\s*\[[^,]*,[^,]*,([^,\]]+)""").find(line)?.groupValues?.getOrNull(1) ?: "unknown"
                    Triple(IncidentKind.ANR, "ANR 事件：$proc", proc)
                }
                "outofmemoryerror" in lower -> Triple(
                    IncidentKind.OOM,
                    "Java OutOfMemoryError",
                    extractLogProcess(line),
                )
                "am_low_memory" in lower || "lowmemorykiller" in lower || "lmkd" in lower && "kill" in lower -> Triple(
                    IncidentKind.OOM,
                    "容器低内存 / LMK 查杀",
                    extractLogProcess(line),
                )
                "fatal exception" in lower -> Triple(
                    IncidentKind.JAVA_CRASH,
                    "Java 致命异常",
                    extractLogProcess(line),
                )
                "fatal signal" in lower -> Triple(
                    IncidentKind.NATIVE_CRASH,
                    "Native 致命信号崩溃",
                    extractLogProcess(line),
                )
                else -> continue
            }
            // Strip leading timestamp for stable dedupe across consecutive polls of the same logcat line.
            val normalizedLine = line.replace(Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+"""), "")
            val fp = sha256Short("logcat|$runId|$kind|$normalizedLine")
            if (!seen.add(fp)) continue
            results.add(
                ContainerIncident(
                    id = "inc-${UUID.randomUUID().toString().take(8)}",
                    instanceId = instanceId,
                    runId = runId,
                    kind = kind,
                    severity = IncidentSeverity.CRITICAL,
                    timestampMs = timestampMs,
                    processName = process,
                    title = title,
                    summary = normalizedLine.take(220),
                    details = line.take(MAX_DETAILS_CHARS),
                    source = "guest_logcat",
                    fingerprint = fp,
                ),
            )
        }
        return results
    }

    private fun extractFirstLong(line: String): Long? =
        Regex("""\d+""").find(line)?.value?.toLongOrNull()

    private fun extractLogProcess(line: String): String {
        val m = Regex("""Process:\s*([^\s,]+)""").find(line)
        if (m != null) return m.groupValues[1]
        val m2 = Regex("""\b([a-zA-Z][a-zA-Z0-9_]*\.[a-zA-Z0-9_.]+)\b""").find(line)
        return m2?.groupValues?.getOrNull(1) ?: "guest"
    }

    fun isExpectedRootlessBpfWtf(text: String): Boolean {
        val low = text.lowercase(Locale.ROOT)
        return "nativebpffdget failed: eacces" in low ||
            ("bpfinterfacemapupdater" in low && "null bpf map" in low)
    }

    /**
     * Identifies known harmless rootless-sandbox artifacts (duplicate DropBox tombstone mirrors,
     * binary protobuf DropBox files, unprivileged kernel BPF EACCES WTFs, and mdnsd FD_SETSIZE aborts)
     * so real ANR/OOM/crash incidents stay prominent.
     */
    fun isKnownRootlessNoise(incident: ContainerIncident): Boolean {
        val src = incident.source.lowercase(Locale.ROOT)
        if (src.startsWith("dropbox:") && (src.endsWith(".dat") || src.endsWith(".pb") || "system_tombstone" in src)) {
            return true
        }
        if ("wtf" in src && isExpectedRootlessBpfWtf("${incident.summary}\n${incident.details}")) {
            return true
        }
        val proc = incident.processName.lowercase(Locale.ROOT)
        if (proc.endsWith("/mdnsd") || proc == "mdnsd") {
            val combined = "${incident.summary}\n${incident.details}".lowercase(Locale.ROOT)
            if ("fd_setsize" in combined || "mdnsposixgetfdset" in combined) {
                return true
            }
        }
        return false
    }

    fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(10).joinToString("") { "%02x".format(it) }
    }
}
