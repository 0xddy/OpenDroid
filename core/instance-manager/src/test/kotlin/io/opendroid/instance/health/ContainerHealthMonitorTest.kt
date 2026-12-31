package io.opendroid.instance.health

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerHealthMonitorTest {
    @Test
    fun mergesOnlyMatchingAnrMirrorsAndKeepsRenderFrames() {
        val root = Files.createTempDirectory("anr-mirrors").toFile()
        try {
            val subject = "Input dispatching timed out (aaa123 org.example.setup/.LocaleActivity is not responding)"
            val trace = GuestIncidentParsers.parseAnrTrace("od-1", "run-1", "anr_1", """
                Subject: $subject
                ----- pid 123 at 2027-01-01 -----
                Cmd line: /system/bin/app_process64 -Xzygote /system/bin
                "main" Native
                at HardwareRenderer.syncAndDrawFrame

                "RenderThread" Native
                native: libvulkan.so (QueuePresentKHR)
            """.trimIndent(), 1000)
            val report = requireNotNull(GuestIncidentParsers.parseDropboxEntry(
                "od-1", "run-1", "system_app_anr@2000.txt", "Process: org.example.setup\nPID: 123\nSubject: $subject", 2000,
            ))
            assertEquals("org.example.setup", trace.processName)
            File(root, "od-1").mkdirs()
            val store = ContainerIncidentStore(root)
            for (pair in listOf(listOf(trace, report), listOf(report, trace))) {
                store.clear("od-1")
                pair.forEach { store.record("od-1", it) }
                val merged = store.load("od-1").single()
                assertTrue(merged.details.contains("QueuePresentKHR"))
                assertTrue(merged.details.contains("PID: 123"))
                assertTrue(merged.source.contains("dropbox:") && merged.source.contains("anr_trace:"))
                assertEquals(1, store.record("od-1", trace).first.size)
                store.record("od-1", trace.copy(id = "id2", fingerprint = "fp2", runId = "run-2"))
                store.record("od-1", trace.copy(id = "id3", fingerprint = "fp3", timestampMs = 13000))
                store.record("od-1", trace.copy(id = "id4", fingerprint = "fp4", details = "----- pid 456 at other"))
                assertEquals(4, store.load("od-1").size)
            }
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun onlyPreWatchdogHeadersAreWarnings() {
        fun parse(text: String) = GuestIncidentParsers.parseAnrTrace("od-1", "run-1", "anr_1", text, 123L)
        val header = "Watchdog-Type: pre_watchdog"
        val dump = "----- pid 100 at 2026-12-31 -----\nCmd line: system_server"
        val warning = parse("Subject: Blocked in handler\n$header\n$dump")
        assertEquals(IncidentKind.SYSTEM_WARNING, warning.kind)
        assertEquals(IncidentSeverity.WARNING, warning.severity)
        assertTrue(warning.details.contains(header))
        assertEquals(IncidentSeverity.CRITICAL, parse("Watchdog-Type: watchdog\n$dump").severity)
        assertEquals(IncidentSeverity.CRITICAL, parse("$dump\n$header").severity)
    }

    @Test
    fun parsesAnrTraceTombstoneDropboxMeminfoAndLogcatAccurately() {
        val anrText = """
            ----- pid 4512 at 2026-12-31 12:30:01.123 -----
            Cmd line: com.example.heavyapp
            Subject: Input dispatching timed out (Waiting because no window has focus)
            "main" prio=5 tid=1 Blocked
              at com.example.heavyapp.MainActivity.onClick(MainActivity.kt:42)
              - waiting to lock <0x0a1b2c3d> held by thread 12
        """.trimIndent()
        val anr = GuestIncidentParsers.parseAnrTrace("od-1", "run-1", "anr_2026-12-31-12-30-01", anrText, 1000L)
        assertEquals(IncidentKind.ANR, anr.kind)
        assertEquals(IncidentSeverity.CRITICAL, anr.severity)
        assertEquals("com.example.heavyapp", anr.processName)
        assertTrue(anr.summary.contains("Input dispatching timed out"))
        assertTrue(anr.details.contains("MainActivity.onClick"))

        val halTombstone = """
            pid: 981, tid: 995, name: Binder:981_2  >>> /vendor/bin/hw/android.hardware.sensors-service.multihal <<<
            signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
            Abort message: 'null pointer dereference'
            backtrace:
              #00 pc 0000000000012340  /vendor/bin/hw/android.hardware.sensors-service.multihal
        """.trimIndent()
        val halCrash = GuestIncidentParsers.parseTombstone("od-1", "run-1", "tombstone_01", halTombstone, 2000L)
        assertEquals(IncidentKind.HAL_CRASH, halCrash.kind)
        assertTrue(halCrash.processName.contains("android.hardware.sensors"))
        assertTrue(halCrash.summary.contains("SIGSEGV"))
        assertTrue(halCrash.details.contains("#00 pc"))

        val watchdogDrop = """
            Process: system_server
            Subject: Blocked in monitor com.android.server.am.ActivityManagerService
            Build: Xiaomi/dada/dada:13/AQ3A/1:user/release-keys
        """.trimIndent()
        val dropInc = GuestIncidentParsers.parseDropboxEntry("od-1", "run-1", "system_server_watchdog@1798691000.txt", watchdogDrop, 3000L)
        assertNotNull(dropInc)
        assertEquals(IncidentKind.SYSTEM_HANG, dropInc!!.kind)
        assertEquals("system_server", dropInc.processName)

        val memInfo = """
            MemTotal:        8000000 kB
            MemFree:          120000 kB
            MemAvailable:     256000 kB
        """.trimIndent()
        val (availMb, totalMb) = GuestIncidentParsers.parseMemInfoMb(memInfo)
        assertEquals(250L, availMb)
        assertEquals(7812L, totalMb)

        val pids = GuestIncidentParsers.parseCriticalPids(
            "system_server=1024\nsurfaceflinger=512\nandroid.hardware.gnss-service=777\n",
        )
        assertEquals(mapOf("system_server" to 1024, "surfaceflinger" to 512, "android.hardware.gnss-service" to 777), pids)

        val logLines = """
            12-31 12:30:10.100  1024  1080 I am_anr  : [0,4512,com.example.heavyapp,8192,Input dispatching timed out]
            12-31 12:30:11.200  1024  1080 E AndroidRuntime: java.lang.OutOfMemoryError: Failed to allocate a 67108880 byte allocation
            12-31 12:30:12.300   500   500 I lowmemorykiller: Kill 'com.example.bg' (4999)
        """.trimIndent()
        val parsedLogs = GuestIncidentParsers.parseLogcatBugLines("od-1", "run-1", logLines, 4000L)
        assertEquals(3, parsedLogs.size)
        assertEquals(IncidentKind.ANR, parsedLogs[0].kind)
        assertEquals(IncidentKind.OOM, parsedLogs[1].kind)
        assertEquals(IncidentKind.OOM, parsedLogs[2].kind)
    }

    @Test
    fun filtersDuplicateTombstoneMirrorsBinaryProtoAndExpectedRootlessBpfNoise() {
        // DropBox tombstone mirrors & binary protobuf dumps must be ignored (tombstones dir is parsed directly).
        assertNull(
            GuestIncidentParsers.parseDropboxEntry(
                "od-1",
                "run-1",
                "SYSTEM_TOMBSTONE@1798697985112.txt.gz",
                "pid: 20939, tid: 20939, name: mdnsd >>> /system/bin/mdnsd <<<",
                1000L,
            ),
        )
        assertNull(
            GuestIncidentParsers.parseDropboxEntry(
                "od-1",
                "run-1",
                "SYSTEM_TOMBSTONE_PROTO@1798697985114.dat",
                "\u0008\u0001binary-proto",
                1000L,
            ),
        )

        // Expected unprivileged-container BPF EACCES WTF warnings must be filtered.
        val netStatsWtf = """
            Process: system_server
            Subject: NetworkStats
            android.util.Log${'$'}TerribleFailure: Cannot open cookie tag map: android.system.ErrnoException: nativeBpfFdGet failed: EACCES (Permission denied)
        """.trimIndent()
        assertNull(
            GuestIncidentParsers.parseDropboxEntry(
                "od-1",
                "run-1",
                "system_server_wtf@1798697984761.txt",
                netStatsWtf,
                1000L,
            ),
        )
        val bpfUpdaterWtf = """
            Process: system_server
            Subject: BpfInterfaceMapUpdater
            android.util.Log${'$'}TerribleFailure: Fail to start: Null bpf map
        """.trimIndent()
        assertNull(
            GuestIncidentParsers.parseDropboxEntry(
                "od-1",
                "run-1",
                "system_server_wtf@1798697984767.txt",
                bpfUpdaterWtf,
                1000L,
            ),
        )

        // Unexpected genuine system_server_wtf is still preserved, classified as SYSTEM_WARNING (not JAVA_CRASH).
        val realWtf = """
            Process: system_server
            Subject: ActivityManager
            android.util.Log${'$'}TerribleFailure: Unexpected null window token
        """.trimIndent()
        val parsedWtf = GuestIncidentParsers.parseDropboxEntry(
            "od-1",
            "run-1",
            "system_server_wtf@1798697999999.txt",
            realWtf,
            2000L,
        )
        assertNotNull(parsedWtf)
        assertEquals(IncidentKind.SYSTEM_WARNING, parsedWtf!!.kind)
        assertEquals(IncidentSeverity.INFO, parsedWtf.severity)

        // Known mdnsd FD_SETSIZE abort is recognized as rootless noise, while real native crashes are kept.
        val mdnsCrash = GuestIncidentParsers.parseTombstone(
            "od-1",
            "run-1",
            "tombstone_00",
            "pid: 20939, tid: 20939, name: mdnsd  >>> /system/bin/mdnsd <<<\n" +
                "signal 0 (SIGABRT), code -1 (SI_QUEUE)\n" +
                "Abort message: 'FORTIFY: FD_SET: file descriptor 1066 >= FD_SETSIZE 1024'\n",
            3000L,
        )
        assertTrue(GuestIncidentParsers.isKnownRootlessNoise(mdnsCrash))

        val realNativeCrash = GuestIncidentParsers.parseTombstone(
            "od-1",
            "run-1",
            "tombstone_01",
            "pid: 4000, tid: 4000, name: surfaceflinger  >>> /system/bin/surfaceflinger <<<\n" +
                "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0\n",
            4000L,
        )
        assertFalse(GuestIncidentParsers.isKnownRootlessNoise(realNativeCrash))
    }

    @Test
    fun incidentStoreDeduplicatesCapsHistoryAndFormatsBugReport() {
        val root = Files.createTempDirectory("od-health-store-test").toFile()
        try {
            val instId = "od-health1"
            File(root, instId).mkdirs()
            val store = ContainerIncidentStore(root, maxIncidentsPerInstance = 3)

            val inc1 = ContainerIncident(
                id = "inc-1",
                instanceId = instId,
                runId = "run-1",
                kind = IncidentKind.ANR,
                severity = IncidentSeverity.CRITICAL,
                timestampMs = 1000L,
                processName = "com.demo.app",
                title = "ANR：com.demo.app",
                summary = "Input dispatching timed out",
                details = "main thread blocked",
                source = "anr_trace:anr_01",
                fingerprint = "fp-1",
                guestMemAvailableMb = 640L,
                hostMemAvailableMb = 2100L,
            )
            val (afterFirst, added1) = store.record(instId, inc1)
            assertTrue(added1)
            assertEquals(1, afterFirst.size)

            // Duplicate fingerprint must be ignored
            val (afterDup, addedDup) = store.record(instId, inc1.copy(id = "inc-dup"))
            assertFalse(addedDup)
            assertEquals(1, afterDup.size)

            // Add 3 more distinct incidents -> capped at 3 newest
            for (i in 2..4) {
                store.record(
                    instId,
                    inc1.copy(id = "inc-$i", timestampMs = i * 1000L, fingerprint = "fp-$i", kind = IncidentKind.OOM),
                )
            }
            val loaded = store.load(instId)
            assertEquals(3, loaded.size)
            assertEquals("inc-4", loaded.first().id)

            val report = store.formatBugReport(
                instanceId = instId,
                snapshot = ContainerHealthSnapshot(
                    instanceId = instId,
                    level = HealthLevel.DEGRADED,
                    guestMemAvailableMb = 150L,
                    guestMemTotalMb = 4096L,
                    totalIncidentCount = loaded.size,
                    countsByKind = mapOf(IncidentKind.OOM to 3),
                ),
                incidents = loaded,
                engineSummary = "Wayondroid 0.2.0",
            )
            assertTrue(report.contains("OpenDroid 容器健康监控与异常收集报告"))
            assertTrue(report.contains("150 MB"))
            assertTrue(report.contains("OOM"))

            assertTrue(store.clear(instId).isEmpty())
            assertTrue(store.load(instId).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
