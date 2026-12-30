package io.opendroid.app.hardware

import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.OperationReceipt
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantRecord
import io.opendroid.permission.RootGrantScope
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestOverlayAndIdentityTest {

    @Test
    fun overlayStagesAndRemovesSuAccordingToRootToggleAndStripsObsoleteHidl() {
        val instanceDir = Files.createTempDirectory("od-overlay-test").toFile()
        try {
            val rootfs = File(instanceDir, "rootless/rootfs").apply { mkdirs() }
            val vintfXml = File(rootfs, "vendor/etc/vintf/manifest.xml").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    <manifest version="5.0" type="device">
                        <hal format="hidl">
                            <name>android.hardware.audio</name>
                            <version>4.0</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.camera.provider</name>
                            <version>2.7</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.sensors</name>
                            <version>1.0</version>
                        </hal>
                    </manifest>
                    """.trimIndent(),
                )
            }

            val chmodLog = mutableMapOf<String, Int>()
            val symlinkLog = mutableMapOf<String, String>()
            val provisioner = GuestOverlayProvisioner(
                openAsset = { path -> ByteArrayInputStream("asset:$path".toByteArray()) },
                chmodFn = { file, mode -> chmodLog[file.relativeTo(rootfs).path] = mode },
                symlinkFn = { target, link ->
                    symlinkLog[link.relativeTo(rootfs).path] = target
                    link.writeText("symlink->$target")
                },
            )

            // 1. Root disabled -> su must NOT exist, sensors + camera HALs staged, HIDL entries stripped
            provisioner.apply(
                instanceDir = instanceDir,
                containerRootEnabled = false,
                hostLenses = listOf(
                    CameraLensInfo("0", CameraLensFacing.BACK, 640, 480, 90),
                    CameraLensInfo("1", CameraLensFacing.FRONT, 640, 480, 270),
                ),
            )
            assertFalse(File(rootfs, "system/xbin/su").exists())
            assertFalse(File(rootfs, "system/bin/su").exists())
            assertTrue(File(rootfs, "vendor/bin/opendroid-sensors").isFile)
            assertTrue(File(rootfs, "vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/opendroid-sensors.xml").isFile)
            assertTrue(File(rootfs, "system/bin/opendroid-camera").isFile)
            assertTrue(File(rootfs, "system/etc/init/opendroid-camera.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/opendroid-camera.xml").isFile)
            assertTrue(File(rootfs, "vendor/lib64/hw/gralloc.opendroid.so").isFile)
            val camConf = File(rootfs, "system/etc/opendroid-cameras.conf").readText()
            assertTrue(camConf.contains("0 back 90 640x480 320x240 | 640x480"))
            assertTrue(camConf.contains("1 front 270 640x480 320x240 | 640x480"))
            val updatedVintf = vintfXml.readText()
            assertTrue(updatedVintf.contains("android.hardware.audio"))
            assertFalse(updatedVintf.contains("android.hardware.sensors"))
            assertFalse(updatedVintf.contains("android.hardware.camera.provider"))

            // 2. Root enabled -> su staged with 04755 + /system/bin/su symlink
            provisioner.apply(instanceDir, containerRootEnabled = true, hostLenses = emptyList())
            assertTrue(File(rootfs, "system/xbin/su").isFile)
            assertEquals(GuestOverlayProvisioner.MODE_SETUID_EXEC, chmodLog["system/xbin/su"])
            assertEquals("/system/xbin/su", symlinkLog["system/bin/su"])

            // 3. Root disabled again -> su actively removed
            provisioner.apply(instanceDir, containerRootEnabled = false, hostLenses = emptyList())
            assertFalse(File(rootfs, "system/xbin/su").exists())
            assertFalse(File(rootfs, "system/bin/su").exists())
        } finally {
            instanceDir.deleteRecursively()
        }
    }

    @Test
    fun packageIdentityResolverParsesPackagesListAndFailsClosedOnUnknownUid() {
        val instanceDir = Files.createTempDirectory("od-identity-test").toFile()
        try {
            val packagesList = File(instanceDir, "rootless/data/system/packages.list").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    io.opendroid.probe 10125 0 /data/user/0/io.opendroid.probe default:targetSdkVersion=33 none 0 1 1 @null
                    com.example.other 10126 0 /data/user/0/com.example.other default:targetSdkVersion=33 none 0 1 1 @null
                    """.trimIndent(),
                )
            }
            val apk = File(instanceDir, "rootless/data/app/~~abc==/io.opendroid.probe-xyz==/base.apk").apply {
                parentFile?.mkdirs()
                writeText("fake-apk")
            }

            val resolver = GuestPackageIdentityResolver { file ->
                if (file == apk) "ABCDEF0123456789" else null
            }
            val probe = resolver.resolve(instanceDir, 10125)
            assertNotNull(probe)
            assertEquals("io.opendroid.probe", probe!!.packageName)
            assertEquals("abcdef0123456789", probe.signatureSha256)

            // Missing APK for uid 10126 -> fail closed
            assertNull(resolver.resolve(instanceDir, 10126))
            // Unknown UID -> fail closed
            assertNull(resolver.resolve(instanceDir, 19999))
            assertTrue(packagesList.isFile)
        } finally {
            instanceDir.deleteRecursively()
        }
    }

    @Test
    fun rootCoordinatorEnforcesOnceThisRunDeniedAndPendingRestart() = runTest {
        val rootDir = Files.createTempDirectory("od-root-coord-test").toFile()
        try {
            val instId = "od-test1234"
            val runId = "run-7"
            val instDir = File(rootDir, instId)
            File(instDir, "rootless/data/system/packages.list").apply {
                parentFile?.mkdirs()
                writeText("io.opendroid.probe 10125 0 /data/user/0/io.opendroid.probe default none 0 1 1 @null\n")
            }
            val apk = File(instDir, "rootless/data/app/~~1/io.opendroid.probe-1/base.apk").apply {
                parentFile?.mkdirs()
                writeText("apk")
            }

            val permissions = PermissionPolicyManager()
            permissions.setContainerRootEnabled(InstanceId(instId), true)
            val stateFlow = MutableStateFlow(
                InstanceState(
                    instanceId = instId,
                    status = InstanceStatus.RUNNING,
                    activeRunId = runId,
                    containerRootEnabled = true,
                    containerRootPendingRestart = false,
                ),
            )
            val fakeController = object : InstanceController by StubInstanceController(stateFlow, permissions) {}
            val coord = RootAuthorizationCoordinator(
                controller = fakeController,
                permissions = permissions,
                identityResolver = GuestPackageIdentityResolver { if (it == apk) "aabbcc112233" else null },
                instancesDir = rootDir,
                approvalTimeoutMs = 5_000L,
            )

            // 1. User approves ONCE -> 1st call succeeds, 2nd call prompts again (we deny it)
            val call1 = async { coord.authorize(instId, runId, 10125, "id") }
            while (coord.pendingApproval.value == null) yield()
            coord.decide(coord.pendingApproval.value!!.requestId, RootGrantScope.ONCE)
            assertTrue(call1.await().allowed)

            val call2 = async { coord.authorize(instId, runId, 10125, "id") }
            while (coord.pendingApproval.value == null) yield()
            coord.decide(coord.pendingApproval.value!!.requestId, RootGrantScope.DENIED)
            assertFalse(call2.await().allowed)

            // 2. User approves THIS_RUN -> subsequent call succeeds without prompting
            val call3 = async { coord.authorize(instId, runId, 10125, "id") }
            while (coord.pendingApproval.value == null) yield()
            coord.decide(coord.pendingApproval.value!!.requestId, RootGrantScope.THIS_RUN)
            assertTrue(call3.await().allowed)
            assertTrue(coord.authorize(instId, runId, 10125, "whoami").allowed)
            assertNull(coord.pendingApproval.value)

            // 3. Pending restart blocks authorization immediately
            stateFlow.value = stateFlow.value.copy(containerRootPendingRestart = true)
            assertFalse(coord.authorize(instId, runId, 10125, "id").allowed)
        } finally {
            rootDir.deleteRecursively()
        }
    }
}

private class StubInstanceController(
    private val stateFlow: MutableStateFlow<InstanceState>,
    private val permissions: PermissionPolicyManager,
) : InstanceController {
    override fun engineCapabilities() = throw UnsupportedOperationException()
    override fun observe(instanceId: String): StateFlow<InstanceState> = stateFlow
    override fun observeAll(): StateFlow<List<InstanceState>> = MutableStateFlow(listOf(stateFlow.value))
    override suspend fun loadExistingInstances() = Unit
    override suspend fun inspectImage(vromFile: File) = throw UnsupportedOperationException()
    override suspend fun submit(command: InstanceCommand): OperationReceipt {
        if (command is InstanceCommand.GrantRootAccess) {
            permissions.grantRoot(
                RootGrantRecord(
                    instanceId = command.instanceId,
                    runId = stateFlow.value.activeRunId.orEmpty(),
                    packageName = command.packageName,
                    signatureSha256 = command.signatureSha256,
                    containerUid = command.containerUid,
                    scope = command.scope,
                    grantedAtMs = System.currentTimeMillis(),
                ),
            )
            return OperationReceipt(command.operationId, accepted = true, message = "ok")
        }
        return OperationReceipt(command.operationId, accepted = false, message = "unsupported")
    }
    override suspend fun estimateInstanceSizeBytes(instanceId: String) = 0L
    override fun buildSanitizedReport(hostInfo: io.opendroid.instance.SanitizedDiagnosticHostInfo, instanceId: String?) =
        throw UnsupportedOperationException()
    override suspend fun rawDebugDiagnostics(instanceId: String) = ""
    override fun hardwareMetricsSnapshot() = emptyMap<io.opendroid.engine.api.BridgeChannel, io.opendroid.engine.api.HardwareChannelMetrics>()
    override fun displayBufferPath(instanceId: String): String? = null
    override fun sendTouch(instanceId: String, action: TouchAction, actionIndex: Int, contacts: List<TouchContact>) = Unit
    override suspend fun pressKey(instanceId: String, keyCode: Int) = Unit
    override fun sendKey(instanceId: String, keyCode: Int, down: Boolean) = Unit
    override fun sendText(instanceId: String, text: String) = Unit
    override suspend fun execInGuest(instanceId: String, argv: List<String>, timeoutMs: Long) =
        EngineExecResult(exitCode = 0, output = "")
}
