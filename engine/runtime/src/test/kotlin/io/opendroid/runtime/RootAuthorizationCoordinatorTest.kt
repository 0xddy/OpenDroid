package io.opendroid.runtime

import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.guest.GuestPackageIdentityResolver
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.OperationReceipt
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantRecord
import io.opendroid.permission.RootGrantScope
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootAuthorizationCoordinatorTest {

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

            // 3. Concurrent ONCE request A cannot be stolen by sibling call B (P1-20)
            val instId2 = "od-once-race"
            val instDir2 = File(rootDir, instId2)
            File(instDir2, "rootless/data/system/packages.list").apply {
                parentFile?.mkdirs()
                writeText("io.opendroid.race 10126 0 /data/user/0/io.opendroid.race default none 0 1 1 @null\n")
            }
            val apk2 = File(instDir2, "rootless/data/app/~~1/io.opendroid.race-1/base.apk").apply {
                parentFile?.mkdirs()
                writeText("apk")
            }
            permissions.setContainerRootEnabled(InstanceId(instId2), true)
            val stateFlow2 = MutableStateFlow(
                InstanceState(
                    instanceId = instId2,
                    status = InstanceStatus.RUNNING,
                    activeRunId = runId,
                    containerRootEnabled = true,
                    containerRootPendingRestart = false,
                ),
            )
            val coord2 = RootAuthorizationCoordinator(
                controller = StubInstanceController(stateFlow2, permissions),
                permissions = permissions,
                identityResolver = GuestPackageIdentityResolver { if (it == apk2) "1122334455" else null },
                instancesDir = rootDir,
                approvalTimeoutMs = 5_000L,
            )
            val reqA = async { coord2.authorize(instId2, runId, 10126, "id") }
            val reqB = async { coord2.authorize(instId2, runId, 10126, "whoami") }
            while (coord2.pendingApproval.value == null) yield()
            val firstReq = coord2.pendingApproval.value!!
            coord2.decide(firstReq.requestId, RootGrantScope.ONCE)
            // Second request must still present its own prompt and never steal the first ONCE decision
            while (coord2.pendingApproval.value == null || coord2.pendingApproval.value!!.requestId == firstReq.requestId) yield()
            val secondReq = coord2.pendingApproval.value!!
            coord2.decide(secondReq.requestId, RootGrantScope.DENIED)
            val resA = reqA.await()
            val resB = reqB.await()
            assertTrue("Exactly one concurrent request must succeed", resA.allowed xor resB.allowed)
            assertTrue("ONCE grant must not persist in activeRootGrants", permissions.activeRootGrants(InstanceId(instId2), io.opendroid.engine.api.RunId(runId)).isEmpty())

            // 4. Pending restart blocks authorization immediately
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
