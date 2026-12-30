package io.opendroid.runtime

import io.opendroid.engine.api.BridgeRootDecision
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RunId
import io.opendroid.guest.GuestPackageIdentityResolver
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceController
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantScope
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class PendingRootApproval(
    val requestId: String,
    val instanceId: String,
    val runId: String,
    val packageName: String,
    val signatureSha256: String,
    val containerUid: Int,
    val commandPreview: String,
)

typealias RootAuthorizationDecision = BridgeRootDecision

/**
 * Coordinates interactive R04 container Root authorization between guest `su`,
 * host [PermissionPolicyManager], and the host Compose approval dialog.
 *
 * Security invariants:
 * - Fail closed if containerRootEnabled=false, pendingRestart=true, runId mismatched, or caller identity unknown.
 * - `THIS_RUN` grants are recorded in [PermissionPolicyManager] for the exact expected runId.
 * - `ONCE` grants authorize ONLY the pending invocation directly (never stored in shared policy state,
 *   preventing concurrent callers from stealing a one-time approval or leaving stale UI grants).
 * - Absolute approval deadline begins when authorize() is invoked so queued prompts expire within guest timeout.
 */
internal class RootAuthorizationCoordinator(
    private val controller: InstanceController,
    private val permissions: PermissionPolicyManager,
    private val identityResolver: GuestPackageIdentityResolver,
    private val instancesDir: File,
    private val approvalTimeoutMs: Long = 45_000L,
) {
    private val promptMutex = Mutex()
    private val pendingDecisions = ConcurrentHashMap<String, CompletableDeferred<RootGrantScope>>()

    private val _pendingApproval = MutableStateFlow<PendingRootApproval?>(null)
    val pendingApproval: StateFlow<PendingRootApproval?> = _pendingApproval.asStateFlow()

    suspend fun authorize(
        instanceId: String,
        runId: String,
        callerUid: Int,
        commandPreview: String,
    ): RootAuthorizationDecision {
        val deadlineMs = System.currentTimeMillis() + approvalTimeoutMs
        val state = controller.observe(instanceId).value
        if (!state.isActive || state.activeRunId != runId) {
            return RootAuthorizationDecision(false, "实例未运行或运行编号已失效")
        }
        if (!state.containerRootEnabled || !permissions.isContainerRootEnabled(InstanceId(instanceId))) {
            return RootAuthorizationDecision(false, "容器内 Root 总开关未开启")
        }
        if (state.containerRootPendingRestart) {
            return RootAuthorizationDecision(false, "容器内 Root 设置已变更，需重启实例后生效")
        }

        val instanceDir = File(instancesDir, instanceId)
        val identity = identityResolver.resolve(instanceDir, callerUid)
            ?: return RootAuthorizationDecision(false, "无法验证容器内调用方身份（uid=$callerUid）")

        val instId = InstanceId(instanceId)
        val rId = RunId(runId)

        // Fast-path: already granted for THIS_RUN.
        if (permissions.verifyRootAccess(instId, rId, identity.packageName, identity.signatureSha256, callerUid)) {
            return RootAuthorizationDecision(true, "已命中本次运行授权")
        }

        return promptMutex.withLock {
            // Re-check inside lock in case a concurrent call from the same app was just granted THIS_RUN.
            val freshState = controller.observe(instanceId).value
            if (!freshState.isActive || freshState.activeRunId != runId ||
                !freshState.containerRootEnabled || freshState.containerRootPendingRestart
            ) {
                return@withLock RootAuthorizationDecision(false, "容器状态或 Root 开关已变更")
            }
            if (permissions.verifyRootAccess(instId, rId, identity.packageName, identity.signatureSha256, callerUid)) {
                return@withLock RootAuthorizationDecision(true, "已命中本次运行授权")
            }

            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) {
                return@withLock RootAuthorizationDecision(false, "等待宿主 Root 授权已超时")
            }

            val requestId = "root-${UUID.randomUUID().toString().take(8)}"
            val deferred = CompletableDeferred<RootGrantScope>()
            pendingDecisions[requestId] = deferred
            _pendingApproval.value = PendingRootApproval(
                requestId = requestId,
                instanceId = instanceId,
                runId = runId,
                packageName = identity.packageName,
                signatureSha256 = identity.signatureSha256,
                containerUid = callerUid,
                commandPreview = commandPreview.take(180).ifBlank { "/system/bin/sh" },
            )

            val scope = try {
                withTimeoutOrNull(remainingMs) { deferred.await() } ?: RootGrantScope.DENIED
            } finally {
                pendingDecisions.remove(requestId)
                if (_pendingApproval.value?.requestId == requestId) {
                    _pendingApproval.value = null
                }
            }

            if (scope == RootGrantScope.DENIED) {
                return@withLock RootAuthorizationDecision(false, "宿主拒绝了容器内 Root 授权")
            }

            // Re-verify instance is still in the same run with Root enabled before approving.
            val postState = controller.observe(instanceId).value
            if (!postState.isActive || postState.activeRunId != runId ||
                !postState.containerRootEnabled || postState.containerRootPendingRestart ||
                !permissions.isContainerRootEnabled(instId)
            ) {
                return@withLock RootAuthorizationDecision(false, "授权完成时容器状态已失效")
            }

            if (scope == RootGrantScope.ONCE) {
                // Bind one-time approval exclusively to this pending invocation; never store in shared policy state.
                return@withLock RootAuthorizationDecision(true, "已允许一次")
            }

            val receipt = controller.submit(
                InstanceCommand.GrantRootAccess(
                    operationId = "grant-$requestId",
                    instanceId = instanceId,
                    packageName = identity.packageName,
                    signatureSha256 = identity.signatureSha256,
                    containerUid = callerUid,
                    scope = RootGrantScope.THIS_RUN,
                    expectedRunId = runId,
                ),
            )
            if (!receipt.accepted) {
                return@withLock RootAuthorizationDecision(false, receipt.message)
            }

            val allowed = permissions.verifyRootAccess(
                instId,
                rId,
                identity.packageName,
                identity.signatureSha256,
                callerUid,
            )
            if (allowed) {
                RootAuthorizationDecision(true, "已允许本次运行")
            } else {
                RootAuthorizationDecision(false, "权限校验未通过")
            }
        }
    }

    fun decide(requestId: String, scope: RootGrantScope) {
        pendingDecisions.remove(requestId)?.complete(scope)
        if (_pendingApproval.value?.requestId == requestId) {
            _pendingApproval.value = null
        }
    }

    fun cancelAllPending() {
        for ((id, deferred) in pendingDecisions) {
            deferred.complete(RootGrantScope.DENIED)
            pendingDecisions.remove(id)
        }
        _pendingApproval.value = null
    }
}
