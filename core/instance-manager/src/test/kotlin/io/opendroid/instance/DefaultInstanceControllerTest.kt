package io.opendroid.instance

import io.opendroid.engine.api.ApkInstallResult
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineStage
import io.opendroid.engine.api.EngineStartIndeterminateException
import io.opendroid.engine.api.GuestAppInfo
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.InstanceConfig
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RendererMode
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.HostImageEnvironment
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantScope
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultInstanceControllerTest {

    private class FakeEngine(
        private val caps: EngineCapabilities = defaultCaps(),
    ) : ContainerEngine {
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val destroyCount = AtomicInteger(0)
        val failNextStop = AtomicBoolean(false)
        val failNextDestroy = AtomicBoolean(false)
        var onStartHook: (suspend (InstanceId, RunId, MutableSharedFlow<EngineEvent>) -> Unit)? = null
        var stopGate: CompletableDeferred<Unit>? = null
        val installedPackages = CopyOnWriteArrayList<GuestAppInfo>()
        val launchedPackages = CopyOnWriteArrayList<String>()
        val observedEvents = CopyOnWriteArrayList<EngineEvent>()
        private val flows = ConcurrentHashMap<String, MutableSharedFlow<EngineEvent>>()

        override suspend fun initialize() = Unit

        override fun capabilities(): EngineCapabilities = caps

        override suspend fun create(config: InstanceConfig): InstanceId = config.instanceId

        override suspend fun start(id: InstanceId, runId: RunId) {
            startCount.incrementAndGet()
            val hook = onStartHook
            if (hook != null) {
                hook(id, runId, flowFor(id))
            } else {
                flowFor(id).emit(EngineEvent(id, runId, EngineStage.BOOTING, message = "fake booting"))
            }
        }

        override fun observe(id: InstanceId): Flow<EngineEvent> = kotlinx.coroutines.flow.flow {
            flowFor(id).collect {
                observedEvents.add(it)
                emit(it)
            }
        }

        override suspend fun stop(id: InstanceId, runId: RunId) {
            stopCount.incrementAndGet()
            stopGate?.await()
            if (failNextStop.getAndSet(false)) {
                throw IllegalStateException("helper stop timed out")
            }
        }

        override suspend fun destroy(id: InstanceId) {
            destroyCount.incrementAndGet()
            if (failNextDestroy.getAndSet(false)) {
                throw IllegalStateException("simulated destroy failure before trash move")
            }
        }

        override suspend fun installApk(id: InstanceId, apkPath: String, expectedPackageName: String?): ApkInstallResult {
            val pkg = expectedPackageName ?: "io.opendroid.probe"
            if (installedPackages.none { it.packageName == pkg }) {
                installedPackages.add(GuestAppInfo(packageName = pkg, label = "OpenDroid Probe"))
            }
            return ApkInstallResult(success = true, packageName = pkg, message = "Success")
        }

        override suspend fun listApps(id: InstanceId): List<GuestAppInfo> = installedPackages.toList()

        override suspend fun launchApp(id: InstanceId, packageName: String): Boolean {
            launchedPackages.add(packageName)
            return true
        }

        fun subscriptionCount(id: String): Int = flowFor(InstanceId(id)).subscriptionCount.value

        suspend fun emitEvent(event: EngineEvent) {
            flowFor(event.instanceId).emit(event)
        }

        private fun flowFor(id: InstanceId): MutableSharedFlow<EngineEvent> =
            flows.computeIfAbsent(id.value) { MutableSharedFlow(extraBufferCapacity = 32) }

        companion object {
            fun defaultCaps() = EngineCapabilities(
                engineName = "FakeEngine",
                engineVersion = "0.1.0-test",
                engineCommit = "10fd8b473d0cbbf20bfe3796d1a3a0ed7a9d3185",
                engineCommitShort = "10fd8b4",
                adapterVersion = "0.1.0",
                supportedInstanceFormats = 1..1,
                supportedAbis = setOf("arm64-v8a"),
                supportedRenderers = setOf(RendererMode.GFXSTREAM),
                supportedBridgeChannels = setOf(BridgeChannel.AUDIO_OUTPUT),
                requiredCapabilities = InstanceMetadata.DEFAULT_REQUIRED_CAPABILITIES,
            )
        }
    }

    private class RecordingHardwareBroker : HardwareBroker {
        val openedChannels = CopyOnWriteArrayList<BridgeChannel>()
        val revokedChannels = CopyOnWriteArrayList<Pair<BridgeChannel, StopReason>>()
        val revokedRuns = CopyOnWriteArrayList<Pair<String, StopReason>>()
        var rejectOpenCode: EngineErrorCode? = null

        override suspend fun open(request: OpenRequest): OpenResult {
            rejectOpenCode?.let {
                return OpenResult.Rejected(it, retryable = false, message = "denied")
            }
            openedChannels.add(request.channel)
            return OpenResult.Granted(sessionId = "sess-${request.channel.name}")
        }

        override suspend fun close(sessionId: String, reason: StopReason): CloseResult =
            CloseResult(sessionId, released = true, releaseDurationMs = 1L)

        override suspend fun revokeChannel(runId: String, channel: BridgeChannel, reason: StopReason) {
            revokedChannels.add(channel to reason)
        }

        override suspend fun revokeAll(runId: String, reason: StopReason) {
            revokedRuns.add(runId to reason)
        }
    }

    private val seedJson = Json { encodeDefaults = true; prettyPrint = true }

    private fun writeSeedMetadata(root: File, meta: InstanceMetadata): File {
        val dir = File(root, meta.instanceId).apply { mkdirs() }
        File(dir, DefaultInstanceController.METADATA_FILENAME).writeText(seedJson.encodeToString(meta))
        return dir
    }

    @Test
    fun launchingWithHostRecommendationsPreservesExplicitResolution() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-display").toFile()
        try {
            val controller = DefaultInstanceController(
                FakeEngine(), DefaultImageManager(), PermissionPolicyManager(), RecordingHardwareBroker(), root,
                { HostImageEnvironment(setOf("arm64-v8a"), 4096, Long.MAX_VALUE) }, backgroundScope,
            )
            for (auto in listOf(false, true)) {
                val id = "display-$auto"
                val dir = writeSeedMetadata(root, InstanceMetadata(
                    instanceId = id, name = "Test", imageSha256 = "a", imageDisplayName = "Android",
                    androidVersion = "13", apiLevel = 33, createdAtMs = 1,
                    displayWidth = 1080, displayHeight = 2400, dpi = 420, autoSizeDisplay = auto,
                ))
                controller.loadExistingInstances()
                val request = InstanceCommand.Start("start-$id", id, 720, 1600, 320)
                assertTrue(controller.submit(request).accepted)
                val stored = seedJson.decodeFromString<InstanceMetadata>(
                    File(dir, DefaultInstanceController.METADATA_FILENAME).readText(),
                )
                assertEquals(if (auto) 720 else 1080, stored.displayWidth)
                assertEquals(if (auto) 1600 else 2400, stored.displayHeight)
                assertEquals(if (auto) 320 else 420, stored.dpi)
                assertTrue(controller.submit(InstanceCommand.Stop("stop-$id", id)).accepted)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyInstanceOn16kIsRejectedBeforeAnyWriteOrEngineStart() = runTest {
        val root = Files.createTempDirectory("opendroid-pages").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine, DefaultImageManager(), PermissionPolicyManager(), RecordingHardwareBroker(), root,
                { HostImageEnvironment(setOf("arm64-v8a"), 16384, Long.MAX_VALUE) }, backgroundScope,
            )
            val dir = File(root, "legacy").apply { mkdirs() }
            val meta = File(dir, DefaultInstanceController.METADATA_FILENAME)
            val original = """{"instanceId":"legacy","name":"Old","imageSha256":"a","imageDisplayName":"OD13","androidVersion":"13","apiLevel":33,"createdAtMs":1}"""
            meta.writeText(original)
            val receipt = controller.submit(InstanceCommand.Start("start", "legacy"))
            assertFalse(receipt.accepted)
            assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, receipt.errorCode)
            assertTrue(receipt.message.contains("16 KB"))
            assertEquals(0, engine.startCount.get())
            assertEquals(original, meta.readText())
            assertEquals(listOf(meta), dir.listFiles()!!.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rendererIsMandatoryAcrossVersionsAndLegacyPreferencesAreIgnored() = runTest {
        val root = Files.createTempDirectory("opendroid-renderer").toFile()
        try {
            val store = InstanceMetadataStore(root)
            val engine = FakeEngine(FakeEngine.defaultCaps().copy(supportedRenderers = emptySet()))
            val controller = DefaultInstanceController(
                engine, DefaultImageManager(), PermissionPolicyManager(), RecordingHardwareBroker(), root,
                { HostImageEnvironment(setOf("arm64-v8a"), 4096, Long.MAX_VALUE) }, backgroundScope,
            )
            for (api in 33..37) {
                val id = "gpu-$api"
                val meta = InstanceMetadata(
                    instanceId = id, name = "Test", imageSha256 = "a", imageDisplayName = "Android",
                    androidVersion = (api - 20).toString(), apiLevel = api, createdAtMs = 1,
                )
                assertEquals(RendererMode.GFXSTREAM, meta.renderer)
                val dir = writeSeedMetadata(root, meta)
                val file = File(dir, DefaultInstanceController.METADATA_FILENAME)
                val original = file.readText()
                for (mode in listOf("SOFTWARE", "GFXSTREAM")) {
                    file.writeText(original.replaceFirst("{", """{"renderer":"$mode","""))
                    assertEquals(RendererMode.GFXSTREAM, store.read(dir)?.renderer)
                }
                val previous = file.readText()
                val rejected = controller.submit(InstanceCommand.Start("start-$api", id))
                assertFalse(rejected.accepted)
                assertTrue(rejected.message, rejected.message.contains("GPU"))
                assertEquals(previous, file.readText())
            }
            assertEquals(0, engine.startCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failed16kPreflightOnCachedRootfsDoesNotStartServiceOrIncrementBootCount() = runTest {
        val root = Files.createTempDirectory("opendroid-retry").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine, DefaultImageManager(), PermissionPolicyManager(), RecordingHardwareBroker(), root,
                { HostImageEnvironment(setOf("arm64-v8a"), 16384, Long.MAX_VALUE) }, backgroundScope,
            )
            val dir = writeSeedMetadata(root, InstanceMetadata(
                instanceId = "cached", name = "Test", imageSha256 = "a", imageDisplayName = "Android",
                androidVersion = "16", apiLevel = 36, createdAtMs = 1, pageSizes = listOf(4096, 16384),
            ))
            File(dir, "rootless/rootfs/system/bin").mkdirs()
            File(dir, "rootless/rootfs/system/bin/init").writeText("invalid")
            File(dir, "rootless/rootfs.stamp").writeText("vine-rootfs 1")
            val metadata = File(dir, DefaultInstanceController.METADATA_FILENAME)
            val original = metadata.readText()
            repeat(3) {
                val receipt = controller.submit(InstanceCommand.Start("start-$it", "cached"))
                assertFalse(receipt.accepted)
                assertTrue(receipt.message.contains("/system/bin/init"))
                assertEquals(InstanceStatus.INCOMPATIBLE, controller.observe("cached").value.status)
                assertEquals(original, metadata.readText())
            }
            assertEquals(0, engine.startCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun desktopReadyRequiresBothBootCompletedAndFirstFrameAndIgnoresStaleRunEvents() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-dup").toFile()
        try {
            val engine = FakeEngine()
            val broker = RecordingHardwareBroker()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = broker,
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )

            val instanceDir = writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-1",
                    name = "测试实例",
                    imageSha256 = "abc123",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                    storagePath = File(root, "inst-1").absolutePath,
                ),
            )
            controller.loadExistingInstances()

            val first = controller.submit(InstanceCommand.Start("op-1", "inst-1"))
            val second = controller.submit(InstanceCommand.Start("op-2", "inst-1"))
            assertTrue(first.accepted)
            assertTrue(second.accepted)
            assertEquals(1, engine.startCount.get())

            val activeRunId = controller.observe("inst-1").value.activeRunId
            assertNotNull(activeRunId)

            // Emit stale event from another runId: must be ignored
            engine.emitEvent(
                EngineEvent(
                    instanceId = InstanceId("inst-1"),
                    runId = RunId("stale-run-999"),
                    stage = EngineStage.FAILED,
                    message = "stale crash",
                    errorCode = EngineErrorCode.PROCESS_EXITED,
                ),
            )
            assertEquals(InstanceStatus.BOOTING, controller.observe("inst-1").value.status)

            // Emit BOOT_COMPLETED without first frame: must stay BOOTING until first frame renders
            engine.emitEvent(
                EngineEvent(
                    instanceId = InstanceId("inst-1"),
                    runId = RunId(activeRunId!!),
                    stage = EngineStage.BOOT_COMPLETED,
                    bootCompleted = true,
                    message = "boot completed",
                ),
            )
            val afterBoot = controller.observe("inst-1").value
            assertTrue(afterBoot.bootCompleted)
            assertFalse(afterBoot.firstFrameRendered)
            assertEquals(InstanceStatus.BOOTING, afterBoot.status)
            assertEquals("", afterBoot.metadata?.lastSuccessfulEngineCommit)

            // Mark first frame -> now promotes to RUNNING / DESKTOP_READY and records engine commit
            val frameReceipt = controller.submit(InstanceCommand.MarkFirstFrame("op-frame", "inst-1", activeRunId))
            assertTrue(frameReceipt.accepted)
            val afterFrame = controller.observe("inst-1").value
            assertEquals(InstanceStatus.RUNNING, afterFrame.status)
            assertEquals(BootStage.DESKTOP_READY, afterFrame.bootStage)
            assertTrue(afterFrame.firstFrameRendered)
            assertEquals(engine.capabilities().engineCommit, afterFrame.metadata?.lastSuccessfulEngineCommit)

            // Stop revokes hardware and preserves data
            val stopReceipt = controller.submit(InstanceCommand.Stop("op-3", "inst-1"))
            assertTrue(stopReceipt.accepted)
            assertEquals(InstanceStatus.STOPPED, controller.observe("inst-1").value.status)
            assertTrue(broker.revokedRuns.any { it.first == activeRunId && it.second == StopReason.INSTANCE_STOPPING })
            assertTrue(instanceDir.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun synchronousFailureInsideStartIsCapturedWithStandardTestDispatcher() = runTest(StandardTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-sync-fail").toFile()
        try {
            val engine = FakeEngine().apply {
                onStartHook = { id, runId, flow ->
                    assertTrue(
                        "Collector must be subscribed before engine.start()",
                        flow.subscriptionCount.value > 0,
                    )
                    flow.emit(
                        EngineEvent(
                            instanceId = id,
                            runId = runId,
                            stage = EngineStage.FAILED,
                            message = "immediate native failure",
                            errorCode = EngineErrorCode.PROCESS_EXITED,
                        ),
                    )
                }
            }
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-sync",
                    name = "同步失败实例",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()
            val receipt = controller.submit(InstanceCommand.Start("op-sync", "inst-sync"))
            assertTrue(receipt.accepted)
            kotlinx.coroutines.yield()
            testScheduler.advanceUntilIdle()

            val state = controller.observe("inst-sync").value
            assertEquals(InstanceStatus.ERROR, state.status)
            assertEquals(EngineErrorCode.PROCESS_EXITED, state.errorCode)
            assertNull(state.activeRunId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stopCancelsPreparationBeforeCallingEngineStop() = runTest(StandardTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-race").toFile()
        try {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val engine = FakeEngine().apply {
                onStartHook = { _, _, _ ->
                    entered.complete(Unit)
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            }
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-race",
                    name = "竞态实例",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()
            val starting = async { controller.submit(InstanceCommand.Start("start", "inst-race")) }
            entered.await()
            val stopped = controller.submit(InstanceCommand.Stop("stop", "inst-race"))
            assertTrue(stopped.accepted)
            assertTrue(cancelled.isCompleted)
            assertFalse(starting.await().accepted)
            assertNull(controller.observe("inst-race").value.activeRunId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun concurrentReadyEventAndStopCannotRevertToRunning() = runTest(StandardTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-race").toFile()
        try {
            val stopGate = CompletableDeferred<Unit>()
            val engine = FakeEngine().apply { this.stopGate = stopGate }
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-race",
                    name = "竞态实例",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()
            controller.submit(InstanceCommand.Start("op-start", "inst-race"))
            testScheduler.advanceUntilIdle()
            val runId = controller.observe("inst-race").value.activeRunId!!

            // Start stopping (suspended inside engine.stop while holding instance mutex)
            val stopDeferred = async { controller.submit(InstanceCommand.Stop("op-stop", "inst-race")) }
            testScheduler.runCurrent()

            // Emit READY while stop is in flight
            engine.emitEvent(
                EngineEvent(
                    instanceId = InstanceId("inst-race"),
                    runId = RunId(runId),
                    stage = EngineStage.READY,
                    bootCompleted = true,
                    message = "late ready",
                ),
            )
            stopGate.complete(Unit)
            val stopReceipt = stopDeferred.await()
            kotlinx.coroutines.yield()
            testScheduler.advanceUntilIdle()

            assertTrue(stopReceipt.accepted)
            assertTrue(engine.observedEvents.any { it.stage == EngineStage.READY })
            val finalState = controller.observe("inst-race").value
            assertEquals(InstanceStatus.STOPPED, finalState.status)
            assertNull(finalState.activeRunId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedStopBlocksDeleteUntilRetrySucceeds() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-stopfail").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-sf",
                    name = "停机失败测试",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()
            controller.submit(InstanceCommand.Start("op-start", "inst-sf"))

            engine.failNextStop.set(true)
            val failedStop = controller.submit(InstanceCommand.Stop("op-stop-1", "inst-sf"))
            assertFalse(failedStop.accepted)
            assertEquals(EngineErrorCode.STOP_FAILED, failedStop.errorCode)
            assertEquals(InstanceStatus.STOPPING, controller.observe("inst-sf").value.status)

            // Delete must still be rejected while stop is unconfirmed
            val blockedDelete = controller.submit(InstanceCommand.Delete("op-del-1", "inst-sf", confirmedByUser = true))
            assertFalse(blockedDelete.accepted)
            assertEquals(EngineErrorCode.BUSY, blockedDelete.errorCode)

            // Retry stop succeeds -> now delete succeeds
            val retryStop = controller.submit(InstanceCommand.Stop("op-stop-2", "inst-sf"))
            assertTrue(retryStop.accepted)
            assertEquals(InstanceStatus.STOPPED, controller.observe("inst-sf").value.status)

            val okDelete = controller.submit(InstanceCommand.Delete("op-del-2", "inst-sf", confirmedByUser = true))
            assertTrue(okDelete.accepted)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun provisionedInstanceWithMissingOrMismatchedRootfsStampIsBlockedReadOnly() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-stamp").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )

            val dir = writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-provisioned",
                    name = "已初始化实例",
                    imageSha256 = "def456",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            val sysImg = File(dir, "system.img").apply { writeBytes(ByteArray(128)) }
            val dataDir = File(dir, "rootless/data").apply { mkdirs() }
            val rootfsDir = File(dir, "rootless/rootfs").apply { mkdirs() }
            val probeRecord = File(dataDir, "probe_record.txt").apply { writeText("important-data") }
            val stampFile = File(dir, "rootless/rootfs.stamp")

            controller.loadExistingInstances()

            // Case 1: rootfs.stamp missing -> blocked read-only, probe_record untouched
            val missingStamp = controller.submit(InstanceCommand.Start("op-s1", "inst-provisioned"))
            assertFalse(missingStamp.accepted)
            assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, missingStamp.errorCode)
            assertEquals(0, engine.startCount.get())
            assertEquals("important-data", probeRecord.readText())

            // Case 2: rootfs.stamp mismatched -> blocked read-only
            stampFile.writeText("vine-rootfs 1\nsystem.img 999 12345\n")
            val badStamp = controller.submit(InstanceCommand.Start("op-s2", "inst-provisioned"))
            assertFalse(badStamp.accepted)
            assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, badStamp.errorCode)
            assertEquals(0, engine.startCount.get())

            // Case 3: exact matching stamp -> allowed to start!
            val mtime = Files.getLastModifiedTime(sysImg.toPath(), LinkOption.NOFOLLOW_LINKS).to(TimeUnit.SECONDS)
            stampFile.writeText("vine-rootfs 1\nsystem.img ${sysImg.length()} $mtime\n")
            assertTrue(rootfsDir.isDirectory)
            val okStart = controller.submit(InstanceCommand.Start("op-s3", "inst-provisioned"))
            assertTrue(okStart.accepted)
            assertEquals(1, engine.startCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptMetadataOnDiskBlocksStartWithoutFallingBackToMemoryCache() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-corrupt").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            val dir = writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-corrupt",
                    name = "元数据损坏测试",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()
            // Corrupt metadata file on disk after load
            File(dir, DefaultInstanceController.METADATA_FILENAME).writeText("{corrupt-json")

            val receipt = controller.submit(InstanceCommand.Start("op-corrupt", "inst-corrupt"))
            assertFalse(receipt.accepted)
            assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, receipt.errorCode)
            assertEquals(0, engine.startCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteDoesNotFollowSymlinksAndPreservesExternalVromAndEnforcesSingleInstance() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-del").toFile()
        val outsideDir = Files.createTempDirectory("opendroid-outside").toFile()
        val outsideFile = File(outsideDir, "must-survive.txt").apply { writeText("do-not-delete") }
        val externalVrom = File(outsideDir, "external.vrom").apply { writeText("vrom") }
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )

            val dir1 = writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-1",
                    name = "实例一",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                    storagePath = outsideDir.absolutePath, // Poisoned storagePath must be ignored!
                    sourceVromPath = externalVrom.absolutePath,
                ),
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-2",
                    name = "实例二",
                    imageSha256 = "def",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 2000L,
                ),
            )
            // Create symlink inside inst-1 pointing outside
            Files.createSymbolicLink(File(dir1, "escape-link").toPath(), outsideDir.toPath())

            controller.loadExistingInstances()

            // Single-instance admission guard: inst-1 starts -> inst-2 rejected as BUSY
            assertTrue(controller.submit(InstanceCommand.Start("op-start-1", "inst-1")).accepted)
            val secondStart = controller.submit(InstanceCommand.Start("op-start-2", "inst-2"))
            assertFalse(secondStart.accepted)
            assertEquals(EngineErrorCode.BUSY, secondStart.errorCode)

            // Stop inst-1 then delete -> symlink must not delete outsideDir, poisoned storagePath ignored
            assertTrue(controller.submit(InstanceCommand.Stop("op-stop-1", "inst-1")).accepted)
            val del = controller.submit(InstanceCommand.Delete("op-del-1", "inst-1", confirmedByUser = true))
            assertTrue(del.accepted)
            assertFalse(dir1.exists())
            assertTrue(outsideFile.exists())
            assertEquals("do-not-delete", outsideFile.readText())
            assertTrue(externalVrom.exists())
        } finally {
            root.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun apkInstallRootRestartPolicyAndSanitizedReportLeakCheck() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-m2").toFile()
        val fakeApk = File(root.parentFile, "probe-test-${System.nanoTime()}.apk").apply { writeBytes(ByteArray(64)) }
        try {
            val engine = FakeEngine()
            val permissions = PermissionPolicyManager()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = permissions,
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-m2",
                    name = "user@secret-email.com 37.7749,-122.4194",
                    imageSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                    sourceVromPath = "/sdcard/SecretUser/my_recording_987654.vrom",
                ),
            )
            controller.loadExistingInstances()
            controller.submit(InstanceCommand.Start("op-start", "inst-m2"))
            val runId = controller.observe("inst-m2").value.activeRunId!!
            engine.emitEvent(EngineEvent(InstanceId("inst-m2"), RunId(runId), EngineStage.BOOT_COMPLETED, bootCompleted = true))
            controller.submit(InstanceCommand.MarkFirstFrame("op-frame", "inst-m2", runId))

            // R03: install & launch APK
            val installReceipt = controller.submit(
                InstanceCommand.InstallApk("op-apk", "inst-m2", fakeApk.absolutePath, "io.opendroid.probe"),
            )
            assertTrue(installReceipt.accepted)
            assertEquals(1, controller.observe("inst-m2").value.installedApps.size)
            assertTrue(controller.submit(InstanceCommand.LaunchApp("op-launch", "inst-m2", "io.opendroid.probe")).accepted)
            assertEquals(listOf("io.opendroid.probe"), engine.launchedPackages)

            // R04: enabling root while running requires restart before grant is allowed
            val toggleOn = controller.submit(InstanceCommand.SetContainerRootEnabled("op-root-on", "inst-m2", enabled = true))
            assertTrue(toggleOn.accepted)
            assertTrue(controller.observe("inst-m2").value.containerRootPendingRestart)
            val prematureGrant = controller.submit(
                InstanceCommand.GrantRootAccess("op-grant-1", "inst-m2", "io.opendroid.probe", "AA:BB", 10123, RootGrantScope.THIS_RUN),
            )
            assertFalse(prematureGrant.accepted)

            // Restart -> root becomes active, grant succeeds, stop invalidates grant
            controller.submit(InstanceCommand.Stop("op-stop", "inst-m2"))
            controller.submit(InstanceCommand.Start("op-restart", "inst-m2"))
            assertFalse(controller.observe("inst-m2").value.containerRootPendingRestart)
            val okGrant = controller.submit(
                InstanceCommand.GrantRootAccess("op-grant-2", "inst-m2", "io.opendroid.probe", "AA:BB", 10123, RootGrantScope.THIS_RUN),
            )
            assertTrue(okGrant.accepted)
            assertEquals(1, controller.observe("inst-m2").value.activeRootGrants.size)

            // R10: sanitized report must NOT leak instance name (email/GPS), sourceVromPath, or raw runId
            val report = controller.buildSanitizedReport(
                hostInfo = SanitizedDiagnosticHostInfo(
                    appVersion = "0.1.0-dev",
                    versionCode = 1,
                    deviceModel = "TestDevice",
                    androidRelease = "16",
                    androidBuild = "BP1A.test",
                    apiLevel = 36,
                    pageSizeKb = 4,
                    supportedAbis = listOf("arm64-v8a"),
                    freeStorageMb = 4096L,
                ),
                instanceId = "inst-m2",
            )
            val text = report.toPrettyText()
            assertFalse("Report leaked email", text.contains("secret-email"))
            assertFalse("Report leaked GPS coordinates", text.contains("37.7749"))
            assertFalse("Report leaked host path", text.contains("SecretUser"))
            assertFalse("Report leaked raw runId", text.contains(controller.observe("inst-m2").value.activeRunId!!))
            assertTrue(text.contains("10fd8b4"))
            assertTrue(text.contains("0123456789abcdef"))
        } finally {
            root.deleteRecursively()
            fakeApk.delete()
        }
    }

    @Test
    fun hardwareSharePerChannelRevokeAndBackgroundPauseRequireExplicitResume() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-hw").toFile()
        try {
            val engine = FakeEngine()
            val broker = RecordingHardwareBroker()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = broker,
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-hw",
                    name = "硬件共享测试",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()
            controller.submit(InstanceCommand.Start("op-start", "inst-hw"))
            val runId = controller.observe("inst-hw").value.activeRunId!!
            engine.emitEvent(EngineEvent(InstanceId("inst-hw"), RunId(runId), EngineStage.BOOT_COMPLETED, bootCompleted = true))
            controller.submit(InstanceCommand.MarkFirstFrame("op-frame", "inst-hw", runId))

            // Enable Location + Motion + Camera:
            // All hardware channels (GNSS, Motion, Camera, Mic) are owned by guest HAL bridge sessions,
            // so updating host share policy never proactively opens redundant host sessions (P2-01).
            val enable = controller.submit(
                InstanceCommand.UpdateHardwareShares(
                    "op-hw-1",
                    "inst-hw",
                    io.opendroid.permission.HardwareSharePolicy(location = true, motionSensors = true, camera = true),
                ),
            )
            assertTrue(enable.accepted)
            assertTrue(broker.openedChannels.isEmpty())

            // Disable only Location -> revokes only Location channel without touching Motion
            controller.submit(
                InstanceCommand.UpdateHardwareShares(
                    "op-hw-2",
                    "inst-hw",
                    io.opendroid.permission.HardwareSharePolicy(location = false, motionSensors = true, camera = true),
                ),
            )
            assertTrue(broker.revokedChannels.any { it.first == BridgeChannel.LOCATION && it.second == StopReason.USER_DISABLED })
            assertFalse(broker.revokedChannels.any { it.first == BridgeChannel.MOTION_SENSORS })

            // Re-enable Location and test background pause -> sets authoritative permission pause flag & revokes run
            controller.submit(
                InstanceCommand.UpdateHardwareShares(
                    "op-hw-3",
                    "inst-hw",
                    io.opendroid.permission.HardwareSharePolicy(location = true, motionSensors = true, camera = true),
                ),
            )
            controller.setHostForeground(false)
            controller.submit(InstanceCommand.PauseHardwareForBackground("op-bg", "inst-hw"))
            assertTrue(controller.observe("inst-hw").value.hardwarePausedForBackground)
            assertTrue(broker.revokedRuns.any { it.first == runId && it.second == StopReason.BACKGROUNDED })

            // Resume while still backgrounded is rejected (P1-05)
            val bgResume = controller.submit(InstanceCommand.ResumeHardwareAfterForeground("op-fg-denied", "inst-hw"))
            assertFalse(bgResume.accepted)
            assertEquals(EngineErrorCode.REVOKED, bgResume.errorCode)

            // Explicit user resume once foregrounded clears paused state cleanly
            controller.setHostForeground(true)
            val fgResume = controller.submit(InstanceCommand.ResumeHardwareAfterForeground("op-fg", "inst-hw"))
            assertTrue(fgResume.accepted)
            assertFalse(controller.observe("inst-hw").value.hardwarePausedForBackground)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun indeterminateStartTimeoutStaysInterruptedAndFailedDeleteDoesNotAutoWipeOnRestart() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-p0-reg").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            val dir = writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-p0",
                    name = "P0 回归实例",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            controller.loadExistingInstances()

            // P0-01: Indeterminate start timeout transitions to INTERRUPTED keeping activeRunId & blocking Delete
            engine.onStartHook = { _, _, _ ->
                throw EngineStartIndeterminateException("start timed out after dispatch")
            }
            val timedOut = controller.submit(InstanceCommand.Start("op-start-timeout", "inst-p0"))
            assertFalse(timedOut.accepted)
            assertEquals(EngineErrorCode.BOOT_TIMEOUT, timedOut.errorCode)
            val interruptedState = controller.observe("inst-p0").value
            assertEquals(InstanceStatus.INTERRUPTED, interruptedState.status)
            assertNotNull(interruptedState.activeRunId)
            assertTrue(interruptedState.metadata?.wasRunningBeforeExit == true)

            val blockedDelete = controller.submit(InstanceCommand.Delete("op-del-blocked", "inst-p0", confirmedByUser = true))
            assertFalse(blockedDelete.accepted)
            assertEquals(EngineErrorCode.BUSY, blockedDelete.errorCode)

            // Reconciling via Stop confirms shutdown cleanly
            assertTrue(controller.submit(InstanceCommand.Stop("op-stop-reconcile", "inst-p0")).accepted)
            assertEquals(InstanceStatus.STOPPED, controller.observe("inst-p0").value.status)

            // P0-02: Failed delete before .trash commit must NOT leave pendingCleanup=true poisoning future restarts
            engine.failNextDestroy.set(true)
            val failedDel = controller.submit(InstanceCommand.Delete("op-del-fail", "inst-p0", confirmedByUser = true))
            assertFalse(failedDel.accepted)
            assertEquals(EngineErrorCode.DELETE_FAILED, failedDel.errorCode)
            assertTrue(dir.isDirectory)

            // User recovers and starts the instance again
            engine.onStartHook = null
            assertTrue(controller.submit(InstanceCommand.Start("op-start-recover", "inst-p0")).accepted)
            assertTrue(controller.submit(InstanceCommand.Stop("op-stop-recover", "inst-p0")).accepted)

            // Next cold app launch must NOT delete the recovered instance
            val reloaded = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )
            reloaded.loadExistingInstances()
            assertTrue("Recovered instance must survive next loadExistingInstances()", dir.isDirectory)
            assertEquals(InstanceStatus.STOPPED, reloaded.observe("inst-p0").value.status)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun delayedFirstFrameCannotReverseFailedStopAndIncompatibleRootWriteIsBlocked() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-p1-reg").toFile()
        try {
            val engine = FakeEngine()
            val controller = DefaultInstanceController(
                engine = engine,
                imageManager = DefaultImageManager(),
                permissions = PermissionPolicyManager(),
                hardwareBroker = RecordingHardwareBroker(),
                instancesRootDir = root,
                hostEnvironmentProvider = { HostImageEnvironment(setOf("arm64-v8a"), 4096, 10L * 1024 * 1024 * 1024) },
                scope = backgroundScope,
            )

            // 1) Delayed MarkFirstFrame after failed stop must NOT revert STOPPING to RUNNING
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-stop-guard",
                    name = "停机防回退",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                ),
            )
            // 2) Incompatible v99 metadata with extra future field must not be rewritten by SetContainerRootEnabled
            val futureDir = File(root, "inst-v99").apply { mkdirs() }
            val v99Json = """{"instanceId":"inst-v99","name":"Future","instanceFormatVersion":99,"imageSha256":"abc","imageDisplayName":"OD","androidVersion":"14","apiLevel":34,"createdAtMs":1000,"futureField":"keep-me"}"""
            val v99File = File(futureDir, DefaultInstanceController.METADATA_FILENAME).apply { writeText(v99Json) }

            controller.loadExistingInstances()
            controller.submit(InstanceCommand.Start("op-s1", "inst-stop-guard"))
            val runId = controller.observe("inst-stop-guard").value.activeRunId!!
            engine.emitEvent(EngineEvent(InstanceId("inst-stop-guard"), RunId(runId), EngineStage.BOOT_COMPLETED, bootCompleted = true))

            engine.failNextStop.set(true)
            val failedStop = controller.submit(InstanceCommand.Stop("op-stop-fail", "inst-stop-guard"))
            assertFalse(failedStop.accepted)
            assertEquals(InstanceStatus.STOPPING, controller.observe("inst-stop-guard").value.status)

            val lateFrame = controller.submit(InstanceCommand.MarkFirstFrame("op-late-frame", "inst-stop-guard", runId))
            assertFalse(lateFrame.accepted)
            assertEquals(InstanceStatus.STOPPING, controller.observe("inst-stop-guard").value.status)

            val rootWrite = controller.submit(InstanceCommand.SetContainerRootEnabled("op-v99-root", "inst-v99", enabled = true))
            assertFalse(rootWrite.accepted)
            assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, rootWrite.errorCode)
            assertEquals(v99Json, v99File.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
