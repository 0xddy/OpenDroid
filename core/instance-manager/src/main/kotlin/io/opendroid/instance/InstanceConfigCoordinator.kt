package io.opendroid.instance

import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.Digests
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RunId
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantRecord
import kotlinx.coroutines.sync.withLock

/**
 * Handles persistent per-instance configuration updates (Root toggle & per-run grants,
 * device environment profile, system add-ons) and builds sanitized diagnostic reports.
 */
internal class InstanceConfigCoordinator(
    private val engine: ContainerEngine,
    private val permissions: PermissionPolicyManager,
    private val hardwareBroker: HardwareBroker,
    private val metadataStore: InstanceMetadataStore,
    private val registry: InstanceStateRegistry,
) {
    suspend fun handleSetRoot(cmd: InstanceCommand.SetContainerRootEnabled): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val current = registry.stateFlowFor(cmd.instanceId).value
            val instanceDir = registry.resolveInstanceDir(cmd.instanceId)
            val diskMeta = metadataStore.read(instanceDir)
            if (diskMeta == null || registry.checkCompatibility(diskMeta, engine.capabilities()) != null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例元数据缺失或格式不兼容，已拒绝修改配置并保留原文件",
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }
            val updatedMeta = diskMeta.copy(containerRootEnabled = cmd.enabled)
            if (instanceDir.isDirectory) {
                val written = runCatching { metadataStore.writeAtomic(instanceDir, updatedMeta) }
                if (written.isFailure) {
                    return@withLock OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "保存容器 Root 配置失败：${written.exceptionOrNull()?.message}",
                        errorCode = EngineErrorCode.NO_SPACE,
                    )
                }
            }

            val pendingRestart = if (current.isActive) {
                if (!cmd.enabled) {
                    permissions.setContainerRootEnabled(id, false)
                }
                true
            } else {
                permissions.setContainerRootEnabled(id, cmd.enabled)
                false
            }
            val activeRunId = current.activeRunId?.let(::RunId)
            registry.updateState(cmd.instanceId) {
                it.copy(
                    containerRootEnabled = cmd.enabled,
                    containerRootPendingRestart = pendingRestart,
                    activeRootGrants = permissions.activeRootGrants(id, activeRunId),
                    metadata = updatedMeta,
                )
            }
            val msg = when {
                pendingRestart && cmd.enabled -> "已开启容器内 Root 配置，请重启容器后生效"
                pendingRestart && !cmd.enabled -> "已关闭容器内 Root 并撤销当前授权，建议重启容器"
                cmd.enabled -> "已开启容器内 Root 配置（下次启动生效）"
                else -> "已关闭容器内 Root"
            }
            OperationReceipt(cmd.operationId, accepted = true, message = msg)
        }

    suspend fun handleUpdateEnvironmentProfile(cmd: InstanceCommand.UpdateEnvironmentProfile): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val current = registry.stateFlowFor(cmd.instanceId).value
            val instanceDir = registry.resolveInstanceDir(cmd.instanceId)
            val diskMeta = metadataStore.read(instanceDir)
            if (diskMeta == null || registry.checkCompatibility(diskMeta, engine.capabilities()) != null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例元数据缺失或格式不兼容，已拒绝修改设备环境配置",
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }
            val updatedMeta = diskMeta.copy(environmentProfile = cmd.profile)
            if (instanceDir.isDirectory) {
                val written = runCatching { metadataStore.writeAtomic(instanceDir, updatedMeta) }
                if (written.isFailure) {
                    return@withLock OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "保存设备环境配置失败：${written.exceptionOrNull()?.message}",
                        errorCode = EngineErrorCode.NO_SPACE,
                    )
                }
            }
            val pendingRestart = current.isActive
            registry.updateState(cmd.instanceId) {
                it.copy(
                    environmentProfile = cmd.profile,
                    environmentProfilePendingRestart = pendingRestart,
                    metadata = updatedMeta,
                )
            }
            val msg = if (pendingRestart) {
                "设备环境配置已保存（重启容器后生效；电池与震动设置即时生效）"
            } else {
                "设备环境配置已保存（下次启动容器生效）"
            }
            OperationReceipt(cmd.operationId, accepted = true, message = msg)
        }

    suspend fun handleUpdateSystemAddons(cmd: InstanceCommand.UpdateSystemAddons): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val current = registry.stateFlowFor(cmd.instanceId).value
            val instanceDir = registry.resolveInstanceDir(cmd.instanceId)
            val diskMeta = metadataStore.read(instanceDir)
            if (diskMeta == null || registry.checkCompatibility(diskMeta, engine.capabilities()) != null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例元数据缺失或格式不兼容，已拒绝修改系统组件配置",
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }
            val cleanedAddons = cmd.addons.copy(
                gappsArchivePath = cmd.addons.gappsArchivePath.trim(),
                autoInstallApkPaths = cmd.addons.autoInstallApkPaths
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct(),
            )
            val updatedMeta = diskMeta.copy(systemAddons = cleanedAddons)
            if (instanceDir.isDirectory) {
                val written = runCatching { metadataStore.writeAtomic(instanceDir, updatedMeta) }
                if (written.isFailure) {
                    return@withLock OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "保存系统组件配置失败：${written.exceptionOrNull()?.message}",
                        errorCode = EngineErrorCode.NO_SPACE,
                    )
                }
            }
            val gappsOverlayChanged = current.systemAddons.gappsArchivePath != cleanedAddons.gappsArchivePath ||
                (cleanedAddons.gappsArchivePath.isNotBlank() &&
                    current.systemAddons.googleServicesEnabled != cleanedAddons.googleServicesEnabled)
            val lsposedChanged = current.systemAddons.lsposedEnabled != cleanedAddons.lsposedEnabled
            val pendingRestart = current.isActive &&
                (current.systemAddonsPendingRestart || gappsOverlayChanged || lsposedChanged)
            registry.updateState(cmd.instanceId) {
                it.copy(
                    systemAddons = cleanedAddons,
                    systemAddonsPendingRestart = pendingRestart,
                    metadata = updatedMeta,
                )
            }
            val msg = when {
                pendingRestart -> "系统组件配置已保存，重启容器后生效"
                current.isActive -> "系统组件配置已更新并生效"
                else -> "系统组件配置已保存（下次启动生效）"
            }
            OperationReceipt(cmd.operationId, accepted = true, message = msg)
        }

    suspend fun handleGrantRoot(cmd: InstanceCommand.GrantRootAccess): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val current = registry.stateFlowFor(cmd.instanceId).value
            val runIdStr = current.activeRunId
            if (!current.isActive || runIdStr == null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "容器未运行，无法授予本次运行 Root 权限",
                    errorCode = EngineErrorCode.DENIED,
                )
            }
            if (cmd.expectedRunId != null && cmd.expectedRunId != runIdStr) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "容器运行会话已变更，本次 Root 授权请求已过期",
                    errorCode = EngineErrorCode.STALE_SESSION,
                )
            }
            if (!permissions.isContainerRootEnabled(id) || current.containerRootPendingRestart) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "请先开启容器内 Root 并重启实例",
                    errorCode = EngineErrorCode.DENIED,
                )
            }
            permissions.grantRoot(
                RootGrantRecord(
                    instanceId = cmd.instanceId,
                    runId = runIdStr,
                    packageName = cmd.packageName,
                    signatureSha256 = cmd.signatureSha256,
                    containerUid = cmd.containerUid,
                    scope = cmd.scope,
                    grantedAtMs = System.currentTimeMillis(),
                ),
            )
            registry.updateState(cmd.instanceId) {
                it.copy(activeRootGrants = permissions.activeRootGrants(id, RunId(runIdStr)))
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已更新 ${cmd.packageName} 的容器内 Root 策略")
        }

    suspend fun handleRevokeRootGrant(cmd: InstanceCommand.RevokeRootGrant): OperationReceipt =
        registry.lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            permissions.revokeRootGrant(id, cmd.packageName, cmd.signatureSha256, cmd.containerUid)
            val activeRunId = registry.stateFlowFor(cmd.instanceId).value.activeRunId?.let(::RunId)
            registry.updateState(cmd.instanceId) {
                it.copy(activeRootGrants = permissions.activeRootGrants(id, activeRunId))
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已撤销 ${cmd.packageName} 的容器内 Root 授权")
        }

    fun buildSanitizedReport(
        hostInfo: SanitizedDiagnosticHostInfo,
        instanceId: String?,
    ): SanitizedDiagnosticReport {
        val caps = engine.capabilities()
        val state = instanceId?.takeIf(registry::isValidInstanceId)?.let { registry.currentOrNull(it) }
        val meta = state?.metadata
        val hwMetrics = hardwareBroker.metricsSnapshot()
        val maxRel = hwMetrics.values.map { it.maxReleaseDurationMs }.maxOrNull()?.takeIf { it > 0L }
        val staleDroppedTotal = hwMetrics.values.sumOf { it.staleDroppedCount }
        return SanitizedDiagnosticReport(
            appVersion = hostInfo.appVersion,
            versionCode = hostInfo.versionCode,
            engineName = caps.engineName,
            engineVersion = caps.engineVersion,
            engineCommit = caps.engineCommit,
            engineCommitShort = caps.engineCommitShort,
            adapterVersion = caps.adapterVersion,
            deviceModel = hostInfo.deviceModel,
            androidRelease = hostInfo.androidRelease,
            androidBuild = hostInfo.androidBuild,
            apiLevel = hostInfo.apiLevel,
            pageSizeKb = hostInfo.pageSizeKb,
            supportedAbis = hostInfo.supportedAbis,
            freeStorageMb = hostInfo.freeStorageMb,
            instanceFormatVersion = meta?.instanceFormatVersion,
            imageSha256Short = meta?.imageSha256?.take(16),
            renderer = meta?.renderer,
            status = state?.status,
            stage = state?.bootStage,
            failedStage = state?.lastFailedStage,
            anonymousRunId = state?.activeRunId?.let { "anon-" + Digests.sha256Short(it, byteCount = 4) },
            errorCode = state?.errorCode,
            bootCount = meta?.bootCount,
            desktopReadyDurationMs = state?.bootTimings?.desktopReadyDurationMs,
            activeHardwareShareCount = state?.hardwareShares?.activeChannels()?.size ?: 0,
            maxHardwareReleaseMs = maxRel,
            staleHardwareDroppedCount = staleDroppedTotal,
            containerRootEnabled = state?.containerRootEnabled ?: false,
        )
    }
}
