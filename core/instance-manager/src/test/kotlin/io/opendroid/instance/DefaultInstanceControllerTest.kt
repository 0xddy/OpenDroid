package io.opendroid.instance

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineStage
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
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        private val flows = ConcurrentHashMap<String, MutableSharedFlow<EngineEvent>>()

        override suspend fun initialize() = Unit

        override fun capabilities(): EngineCapabilities = caps

        override suspend fun create(config: InstanceConfig): InstanceId = config.instanceId

        override suspend fun start(id: InstanceId, runId: RunId) {
            startCount.incrementAndGet()
            flowFor(id).emit(EngineEvent(id, runId, EngineStage.BOOTING, message = "fake booting"))
        }

        override fun observe(id: InstanceId): Flow<EngineEvent> = flowFor(id)

        override suspend fun stop(id: InstanceId, runId: RunId) {
            stopCount.incrementAndGet()
        }

        override suspend fun destroy(id: InstanceId) {
            destroyCount.incrementAndGet()
        }

        suspend fun emitEvent(event: EngineEvent) {
            flowFor(event.instanceId).emit(event)
        }

        private fun flowFor(id: InstanceId): MutableSharedFlow<EngineEvent> =
            flows.computeIfAbsent(id.value) { MutableSharedFlow(extraBufferCapacity = 32) }

        companion object {
            fun defaultCaps() = EngineCapabilities(
                engineName = "FakeEngine",
                engineVersion = "0.1.0-test",
                engineCommit = "99f64b19a62500f03ee3b82175fe06ebcf54299c",
                engineCommitShort = "99f64b1",
                adapterVersion = "0.1.0",
                supportedInstanceFormats = 1..1,
                supportedAbis = setOf("arm64-v8a"),
                supportedRenderers = setOf(RendererMode.SOFTWARE),
                supportedBridgeChannels = setOf(BridgeChannel.AUDIO_OUTPUT),
                requiredCapabilities = InstanceMetadata.DEFAULT_REQUIRED_CAPABILITIES,
            )
        }
    }

    private class RecordingHardwareBroker : HardwareBroker {
        val revokedRuns = CopyOnWriteArrayList<Pair<String, StopReason>>()

        override suspend fun open(request: OpenRequest): OpenResult =
            OpenResult.Rejected(EngineErrorCode.UNSUPPORTED, retryable = false, message = "fake")

        override suspend fun close(sessionId: String, reason: StopReason): CloseResult =
            CloseResult(sessionId, released = true, releaseDurationMs = 1L)

        override suspend fun revokeAll(runId: String, reason: StopReason) {
            revokedRuns.add(runId to reason)
        }
    }

    private fun writeSeedMetadata(root: File, meta: InstanceMetadata) {
        val dir = File(root, meta.instanceId).apply { mkdirs() }
        File(dir, DefaultInstanceController.METADATA_FILENAME).writeText(Json.encodeToString(meta))
    }

    @Test
    fun duplicateStartOnlyLaunchesEngineOnceAndIgnoresStaleRunEvents() = runTest(UnconfinedTestDispatcher()) {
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

            val instanceDir = File(root, "inst-1")
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-1",
                    name = "测试实例",
                    imageSha256 = "abc123",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                    storagePath = instanceDir.absolutePath,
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
            testScheduler.advanceUntilIdle()
            assertEquals(InstanceStatus.BOOTING, controller.observe("inst-1").value.status)

            // Emit real READY event
            engine.emitEvent(
                EngineEvent(
                    instanceId = InstanceId("inst-1"),
                    runId = RunId(activeRunId!!),
                    stage = EngineStage.READY,
                    bootCompleted = true,
                    message = "桌面就绪",
                ),
            )
            testScheduler.advanceUntilIdle()
            assertEquals(InstanceStatus.RUNNING, controller.observe("inst-1").value.status)
            assertTrue(controller.observe("inst-1").value.bootCompleted)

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
    fun incompatibleInstanceIsBlockedReadOnlyWithoutMutatingDisk() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-r11").toFile()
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

            val instanceDir = File(root, "inst-future")
            val sentinel = File(instanceDir, "user-data.txt")
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-future",
                    name = "未来格式实例",
                    instanceFormatVersion = 99,
                    imageSha256 = "def456",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                    storagePath = instanceDir.absolutePath,
                ),
            )
            sentinel.writeText("preserve-me")
            val metaFile = File(instanceDir, DefaultInstanceController.METADATA_FILENAME)
            val beforeText = metaFile.readText()

            controller.loadExistingInstances()
            val receipt = controller.submit(InstanceCommand.Start("op-r11", "inst-future"))

            assertFalse(receipt.accepted)
            assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, receipt.errorCode)
            assertEquals(0, engine.startCount.get())
            assertEquals(InstanceStatus.INCOMPATIBLE, controller.observe("inst-future").value.status)
            assertEquals("preserve-me", sentinel.readText())
            assertEquals(beforeText, metaFile.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteRequiresConfirmationAndStoppedStateAndPreservesExternalVrom() = runTest(UnconfinedTestDispatcher()) {
        val root = Files.createTempDirectory("opendroid-test-del").toFile()
        val externalVrom = File(root.parentFile, "external-test-${System.nanoTime()}.vrom").apply { writeText("vrom") }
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

            val instanceDir = File(root, "inst-del")
            writeSeedMetadata(
                root,
                InstanceMetadata(
                    instanceId = "inst-del",
                    name = "待删除实例",
                    imageSha256 = "abc",
                    imageDisplayName = "OpenDroid13",
                    androidVersion = "13",
                    apiLevel = 33,
                    createdAtMs = 1000L,
                    storagePath = instanceDir.absolutePath,
                    sourceVromPath = externalVrom.absolutePath,
                ),
            )
            controller.loadExistingInstances()

            // Start first -> delete must reject while active
            controller.submit(InstanceCommand.Start("op-start", "inst-del"))
            val busyDelete = controller.submit(InstanceCommand.Delete("op-del-1", "inst-del", confirmedByUser = true))
            assertFalse(busyDelete.accepted)
            assertEquals(EngineErrorCode.BUSY, busyDelete.errorCode)

            // Stop -> unconfirmed delete must reject
            controller.submit(InstanceCommand.Stop("op-stop", "inst-del"))
            val unconfirmed = controller.submit(InstanceCommand.Delete("op-del-2", "inst-del", confirmedByUser = false))
            assertFalse(unconfirmed.accepted)
            assertTrue(instanceDir.exists())

            // Confirmed delete removes instance dir while keeping external .vrom
            val confirmed = controller.submit(InstanceCommand.Delete("op-del-3", "inst-del", confirmedByUser = true))
            assertTrue(confirmed.accepted)
            assertFalse(instanceDir.exists())
            assertTrue(externalVrom.exists())
            assertEquals(1, engine.destroyCount.get())
        } finally {
            root.deleteRecursively()
            externalVrom.delete()
        }
    }
}
