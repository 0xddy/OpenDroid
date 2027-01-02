package io.opendroid.instance

import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates host hardware sharing policy toggles, foreground/background revocation,
 * and active broker channel teardown per instance.
 */
internal class HardwareShareCoordinator(
    private val permissions: PermissionPolicyManager,
    private val hardwareBroker: HardwareBroker,
    private val registry: InstanceStateRegistry,
) {
    private val hostInForeground = AtomicBoolean(true)

    fun setHostForeground(inForeground: Boolean) {
        hostInForeground.set(inForeground)
    }

    fun isHostInForeground(): Boolean = hostInForeground.get()

    suspend fun handleUpdateHardwareShares(cmd: InstanceCommand.UpdateHardwareShares): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val previous = permissions.hardwareSharePolicy(id)
            permissions.updateHardwareSharePolicy(id, cmd.policy)
            val state = registry.stateFlowFor(cmd.instanceId).value
            val runId = state.activeRunId

            if (runId != null) {
                val removed = previous.activeChannels() - cmd.policy.activeChannels()
                for (ch in removed) {
                    hardwareBroker.revokeChannel(runId, ch, StopReason.USER_DISABLED)
                }
            }

            val finalPolicy = permissions.hardwareSharePolicy(id)
            if (finalPolicy.activeChannels().isEmpty()) {
                permissions.setHardwarePausedForBackground(id, false)
            } else if (!hostInForeground.get()) {
                permissions.setHardwarePausedForBackground(id, true)
                if (runId != null) {
                    hardwareBroker.revokeAll(runId, StopReason.BACKGROUNDED)
                }
            }

            val isPaused = permissions.isHardwarePausedForBackground(id)
            registry.updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = finalPolicy,
                    hardwarePausedForBackground = isPaused,
                    hardwarePausedNotice = if (isPaused) {
                        it.hardwarePausedNotice ?: BACKGROUND_PAUSE_NOTICE
                    } else {
                        null
                    },
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true)
        }

    suspend fun handleRevokeAllHardwareShares(cmd: InstanceCommand.RevokeAllHardwareShares): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            permissions.disableAllHardwareShares(id)
            registry.stateFlowFor(cmd.instanceId).value.activeRunId?.let { runId ->
                hardwareBroker.revokeAll(runId, StopReason.USER_DISABLED)
            }
            registry.updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = HardwareSharePolicy(),
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已停止全部真机硬件共享")
        }

    suspend fun handlePauseHardwareForBackground(cmd: InstanceCommand.PauseHardwareForBackground): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val state = registry.stateFlowFor(cmd.instanceId).value
            val runId = state.activeRunId ?: return@withLock OperationReceipt(cmd.operationId, accepted = true)
            if (state.hardwareShares.activeChannels().isEmpty()) {
                return@withLock OperationReceipt(cmd.operationId, accepted = true)
            }
            permissions.setHardwarePausedForBackground(id, true)
            hardwareBroker.revokeAll(runId, StopReason.BACKGROUNDED)
            registry.updateState(cmd.instanceId) {
                it.copy(
                    hardwarePausedForBackground = true,
                    hardwarePausedNotice = BACKGROUND_PAUSE_NOTICE,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已暂停后台硬件采集")
        }

    suspend fun handleResumeHardwareAfterForeground(cmd: InstanceCommand.ResumeHardwareAfterForeground): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            if (!hostInForeground.get()) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "当前应用不在前台，无法恢复真机硬件共享",
                    errorCode = EngineErrorCode.REVOKED,
                )
            }
            val id = InstanceId(cmd.instanceId)
            permissions.setHardwarePausedForBackground(id, false)
            registry.updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = permissions.hardwareSharePolicy(id),
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已恢复真机硬件共享")
        }

    companion object {
        private const val BACKGROUND_PAUSE_NOTICE =
            "切回后台已暂停真机硬件采集并释放设备，回到前台后请手动恢复或保持关闭。"
    }
}
