package io.opendroid.instance

import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/**
 * Handles guest APK installation, installed-app enumeration, and app launching with run-session
 * staleness guards so an instance stop/restart never commits results from a superseded run.
 */
internal class GuestAppOperations(
    private val engine: ContainerEngine,
    private val registry: InstanceStateRegistry,
) {
    private val inFlightInstallRuns = ConcurrentHashMap<String, String>()

    fun hasInFlightInstall(instanceId: String): Boolean = inFlightInstallRuns.containsKey(instanceId)

    suspend fun handleInstallApk(cmd: InstanceCommand.InstallApk): OperationReceipt {
        val capturedRunId = registry.lockFor(cmd.instanceId).withLock {
            val current = registry.stateFlowFor(cmd.instanceId).value
            val runId = current.activeRunId
            if (!current.isActive || !current.bootCompleted || runId == null || current.status == InstanceStatus.STOPPING) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "请先等待容器启动完成后再安装 APK",
                    errorCode = EngineErrorCode.BUSY,
                )
            }
            if (inFlightInstallRuns.putIfAbsent(cmd.instanceId, runId) != null) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "已有 APK 正在安装中，请等待完成",
                    errorCode = EngineErrorCode.BUSY,
                )
            }
            runId
        }

        try {
            val apkFile = File(cmd.apkPath)
            if (!apkFile.isFile || !apkFile.canRead()) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "APK 文件不存在或无法读取",
                    errorCode = EngineErrorCode.INSTALL_FAILED,
                )
            }
            val id = InstanceId(cmd.instanceId)
            val result = try {
                engine.installApk(id, apkFile.absolutePath, cmd.expectedPackageName)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "安装 APK 失败：${e.message}",
                    errorCode = EngineErrorCode.INSTALL_FAILED,
                )
            }

            if (!result.success) {
                val stillSameRun = registry.lockFor(cmd.instanceId).withLock {
                    val nowState = registry.stateFlowFor(cmd.instanceId).value
                    nowState.isActive && nowState.activeRunId == capturedRunId
                }
                return if (!stillSameRun) {
                    OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "容器在安装期间已停止或重启，本次安装结果已作废",
                        errorCode = EngineErrorCode.STALE_SESSION,
                    )
                } else {
                    OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = result.message.ifBlank { "容器系统未能完成 APK 安装" },
                        errorCode = EngineErrorCode.INSTALL_FAILED,
                    )
                }
            }

            val apps = runCatching { engine.listApps(id) }.getOrNull()
            // Validate run identity after the final async query so a replacement run never receives stale apps.
            val stillSameRun = registry.lockFor(cmd.instanceId).withLock {
                val nowState = registry.stateFlowFor(cmd.instanceId).value
                if (nowState.isActive && nowState.activeRunId == capturedRunId) {
                    if (apps != null) {
                        registry.updateState(cmd.instanceId) { it.copy(installedApps = apps) }
                    }
                    true
                } else {
                    false
                }
            }
            if (!stillSameRun) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "容器在安装期间已停止或重启，本次安装结果已作废",
                    errorCode = EngineErrorCode.STALE_SESSION,
                )
            }
            val pkgHint = result.packageName?.let { "（$it）" }.orEmpty()
            return OperationReceipt(cmd.operationId, accepted = true, message = "APK 安装成功$pkgHint")
        } finally {
            inFlightInstallRuns.remove(cmd.instanceId, capturedRunId)
        }
    }

    suspend fun handleRefreshApps(cmd: InstanceCommand.RefreshApps): OperationReceipt {
        val capturedRunId = registry.lockFor(cmd.instanceId).withLock {
            val current = registry.stateFlowFor(cmd.instanceId).value
            val runId = current.activeRunId
            if (!current.isActive || !current.bootCompleted || runId == null) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "容器尚未启动完成",
                    errorCode = EngineErrorCode.BUSY,
                )
            }
            runId
        }
        val apps = try {
            engine.listApps(InstanceId(cmd.instanceId))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return OperationReceipt(cmd.operationId, accepted = false, message = "读取容器应用列表失败：${e.message}")
        }
        val committed = registry.lockFor(cmd.instanceId).withLock {
            val current = registry.stateFlowFor(cmd.instanceId).value
            if (current.isActive && current.activeRunId == capturedRunId) {
                registry.updateState(cmd.instanceId) { it.copy(installedApps = apps) }
                true
            } else {
                false
            }
        }
        return if (committed) {
            OperationReceipt(cmd.operationId, accepted = true, message = "已发现 ${apps.size} 个第三方应用")
        } else {
            OperationReceipt(
                cmd.operationId,
                accepted = false,
                message = "容器运行状态已变更，应用列表刷新已丢弃",
                errorCode = EngineErrorCode.STALE_SESSION,
            )
        }
    }

    suspend fun handleLaunchApp(cmd: InstanceCommand.LaunchApp): OperationReceipt {
        val current = registry.stateFlowFor(cmd.instanceId).value
        if (!current.isActive || !current.bootCompleted) {
            return OperationReceipt(cmd.operationId, accepted = false, message = "容器尚未启动完成", errorCode = EngineErrorCode.BUSY)
        }
        if (cmd.expectedRunId != null && current.activeRunId != cmd.expectedRunId) {
            return OperationReceipt(
                cmd.operationId,
                accepted = false,
                message = "容器已重启，忽略旧运行会话的应用启动请求",
                errorCode = EngineErrorCode.STALE_SESSION,
            )
        }
        val launched = try {
            engine.launchApp(InstanceId(cmd.instanceId), cmd.packageName)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
        return if (launched) {
            OperationReceipt(cmd.operationId, accepted = true, message = "已在容器内启动 ${cmd.packageName}")
        } else {
            OperationReceipt(cmd.operationId, accepted = false, message = "无法在容器内启动 ${cmd.packageName}")
        }
    }
}
