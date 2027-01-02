package io.opendroid.instance

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.GuestAppInfo
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.RendererMode
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.RootGrantRecord
import io.opendroid.permission.RootGrantScope
import kotlinx.serialization.Serializable

@Serializable
enum class InstanceStatus {
    STOPPED,
    VALIDATING,
    UNPACKING,
    BOOTING,
    RUNNING,
    PAUSED,
    STOPPING,
    ERROR,
    INCOMPATIBLE,
    INTERRUPTED,
}

@Serializable
enum class BootStage {
    NONE,
    VALIDATING,
    UNPACKING,
    STARTING,
    DESKTOP_READY,
}

@Serializable
data class BootTimings(
    val startedAtMs: Long = 0L,
    val bootCompletedAtMs: Long? = null,
    val firstFrameAtMs: Long? = null,
    val desktopReadyDurationMs: Long? = null,
)

@Serializable
data class SystemAddonsConfig(
    val googleServicesEnabled: Boolean = false,
    val gappsArchivePath: String = "",
    val lsposedEnabled: Boolean = false,
    val keepAliveScreenOff: Boolean = false,
    val autoInstallApkPaths: List<String> = emptyList(),
)

@Serializable
data class InstanceMetadata(
    val instanceId: String,
    val name: String,
    val instanceFormatVersion: Int = CURRENT_INSTANCE_FORMAT_VERSION,
    val imageSha256: String,
    val imageDisplayName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val lastSuccessfulEngineCommit: String = "",
    val requiredCapabilities: Set<String> = DEFAULT_REQUIRED_CAPABILITIES,
    val createdAtMs: Long,
    val displayWidth: Int = 720,
    val displayHeight: Int = 1440,
    val dpi: Int = 320,
    val refreshHz: Int = 60,
    val ramMb: Int = 2048,
    val storagePath: String = "",
    val sourceVromPath: String = "",
    val containerRootEnabled: Boolean = false,
    val environmentProfile: DeviceEnvironmentProfile = DeviceEnvironmentProfile(),
    val systemAddons: SystemAddonsConfig = SystemAddonsConfig(),
    val bootCount: Int = 0,
    val pendingCleanup: Boolean = false,
    val lastOperationPhase: String = "idle",
    val wasRunningBeforeExit: Boolean = false,
    val pageSizes: List<Int> = listOf(4096),
    // Older metadata has no preset. Keep its automatic sizing on launch.
    val autoSizeDisplay: Boolean = true,
) {
    // Old metadata can carry "renderer": "SOFTWARE". The store ignores that
    // obsolete key. Every image now has the same, non-configurable renderer.
    val renderer: RendererMode get() = RendererMode.GFXSTREAM

    companion object {
        const val CURRENT_INSTANCE_FORMAT_VERSION = 1
        val DEFAULT_REQUIRED_CAPABILITIES = setOf("rootless-tawcroot", "wayland-vinefb")
    }
}

data class InstanceState(
    val instanceId: String,
    val status: InstanceStatus = InstanceStatus.STOPPED,
    val bootStage: BootStage = BootStage.NONE,
    val progress: Float = 0f,
    val stageMessage: String = "",
    val activeRunId: String? = null,
    val bootCompleted: Boolean = false,
    val firstFrameRendered: Boolean = false,
    val bootTimings: BootTimings = BootTimings(),
    val lastFailedStage: BootStage? = null,
    val errorCode: EngineErrorCode? = null,
    val errorMessage: String? = null,
    val metadata: InstanceMetadata? = null,
    val hardwareShares: HardwareSharePolicy = HardwareSharePolicy(),
    val hardwarePausedForBackground: Boolean = false,
    val hardwarePausedNotice: String? = null,
    val hardwareMetrics: Map<BridgeChannel, HardwareChannelMetrics> = emptyMap(),
    val containerRootEnabled: Boolean = false,
    val containerRootPendingRestart: Boolean = false,
    val environmentProfile: DeviceEnvironmentProfile = DeviceEnvironmentProfile(),
    val environmentProfilePendingRestart: Boolean = false,
    val systemAddons: SystemAddonsConfig = SystemAddonsConfig(),
    val systemAddonsPendingRestart: Boolean = false,
    val activeRootGrants: List<RootGrantRecord> = emptyList(),
    val installedApps: List<GuestAppInfo> = emptyList(),
) {
    val isActive: Boolean
        get() = status == InstanceStatus.BOOTING ||
            status == InstanceStatus.RUNNING ||
            status == InstanceStatus.PAUSED
}

data class SanitizedDiagnosticHostInfo(
    val appVersion: String,
    val versionCode: Int,
    val deviceModel: String,
    val androidRelease: String,
    val androidBuild: String,
    val apiLevel: Int,
    val pageSizeKb: Int,
    val supportedAbis: List<String>,
    val freeStorageMb: Long,
)

/**
 * Strictly allowlisted diagnostic report (docs/OpenDroid-DEV.md §9).
 * Never includes raw engine logs, filesystem paths, account names, coordinates, or media content.
 */
@Serializable
data class SanitizedDiagnosticReport(
    val reportSchemaVersion: Int = 1,
    val appVersion: String,
    val versionCode: Int,
    val engineName: String,
    val engineVersion: String,
    val engineCommit: String,
    val engineCommitShort: String,
    val adapterVersion: String,
    val deviceModel: String,
    val androidRelease: String,
    val androidBuild: String,
    val apiLevel: Int,
    val pageSizeKb: Int,
    val supportedAbis: List<String>,
    val freeStorageMb: Long,
    val instanceFormatVersion: Int? = null,
    val imageSha256Short: String? = null,
    val renderer: RendererMode? = null,
    val status: InstanceStatus? = null,
    val stage: BootStage? = null,
    val failedStage: BootStage? = null,
    val anonymousRunId: String? = null,
    val errorCode: EngineErrorCode? = null,
    val bootCount: Int? = null,
    val desktopReadyDurationMs: Long? = null,
    val activeHardwareShareCount: Int = 0,
    val maxHardwareReleaseMs: Long? = null,
    val staleHardwareDroppedCount: Long = 0L,
    val containerRootEnabled: Boolean = false,
    val generatedAtMs: Long = System.currentTimeMillis(),
) {
    fun toPrettyText(): String = buildString {
        appendLine("=== OpenDroid 脱敏诊断报告 ===")
        appendLine("报告格式版本: v$reportSchemaVersion")
        appendLine("应用版本: $appVersion ($versionCode)")
        appendLine("容器引擎: $engineName $engineVersion")
        appendLine("引擎提交: $engineCommitShort ($engineCommit)")
        appendLine("适配层版本: $adapterVersion")
        appendLine("设备型号: $deviceModel")
        appendLine("宿主系统: Android $androidRelease (Build $androidBuild, API $apiLevel)")
        appendLine("内存页大小: $pageSizeKb KB")
        appendLine("支持架构: ${supportedAbis.joinToString()}")
        appendLine("可用存储: $freeStorageMb MB")
        if (status != null) {
            appendLine()
            appendLine("--- 实例运行摘要（已脱敏） ---")
            appendLine("实例格式版本: ${instanceFormatVersion?.let { "v$it" } ?: "n/a"}")
            appendLine("镜像摘要前16位: ${imageSha256Short ?: "n/a"}")
            appendLine("渲染模式: ${renderer?.name ?: "n/a"}")
            appendLine("当前状态: $status")
            appendLine("当前阶段: $stage")
            if (failedStage != null) {
                appendLine("失败阶段: $failedStage")
            }
            appendLine("匿名运行编号: ${anonymousRunId ?: "none"}")
            appendLine("错误码: ${errorCode?.name ?: "NONE"}")
            appendLine("累计启动次数: ${bootCount ?: 0}")
            if (desktopReadyDurationMs != null) {
                appendLine("最近桌面就绪耗时: ${desktopReadyDurationMs} ms")
            }
            appendLine("已启用硬件共享数: $activeHardwareShareCount")
            if (maxHardwareReleaseMs != null) {
                appendLine("硬件最大释放耗时: ${maxHardwareReleaseMs} ms")
                appendLine("硬件过期样本丢弃数: $staleHardwareDroppedCount")
            }
            appendLine("容器内 Root 开关: ${if (containerRootEnabled) "已开启" else "已关闭"}")
        }
        appendLine()
        appendLine("说明：此报告严格按白名单字段生成，不包含原始日志、文件路径、位置坐标、账号或音视频数据。")
    }
}

data class OperationReceipt(
    val operationId: String,
    val accepted: Boolean,
    val message: String = "",
    val errorCode: EngineErrorCode? = null,
)

sealed interface InstanceCommand {
    val operationId: String
    val instanceId: String

    data class ImportAndCreate(
        override val operationId: String,
        override val instanceId: String,
        val name: String,
        val vromPath: String,
        val displayWidth: Int = 720,
        val displayHeight: Int = 1440,
        val dpi: Int = 320,
        val refreshHz: Int = 60,
        val ramMb: Int = 2048,
        val containerRootEnabled: Boolean = false,
        val environmentProfile: DeviceEnvironmentProfile = DeviceEnvironmentProfile(),
        val systemAddons: SystemAddonsConfig = SystemAddonsConfig(),
        val expectedUnpackBytes: Long = 0L,
        val archiveSha256Hint: String = "",
        val autoSizeDisplay: Boolean = true,
    ) : InstanceCommand

    data class Start(
        override val operationId: String,
        override val instanceId: String,
        val displayWidth: Int? = null,
        val displayHeight: Int? = null,
        val dpi: Int? = null,
    ) : InstanceCommand

    data class Stop(
        override val operationId: String,
        override val instanceId: String,
        val reason: String = "user_requested",
    ) : InstanceCommand

    data class Delete(
        override val operationId: String,
        override val instanceId: String,
        val confirmedByUser: Boolean,
    ) : InstanceCommand

    data class MarkFirstFrame(
        override val operationId: String,
        override val instanceId: String,
        val runId: String,
    ) : InstanceCommand

    data class InstallApk(
        override val operationId: String,
        override val instanceId: String,
        val apkPath: String,
        val expectedPackageName: String? = null,
    ) : InstanceCommand

    data class RefreshApps(
        override val operationId: String,
        override val instanceId: String,
    ) : InstanceCommand

    data class LaunchApp(
        override val operationId: String,
        override val instanceId: String,
        val packageName: String,
        val expectedRunId: String? = null,
    ) : InstanceCommand

    data class UpdateHardwareShares(
        override val operationId: String,
        override val instanceId: String,
        val policy: HardwareSharePolicy,
    ) : InstanceCommand

    data class RevokeAllHardwareShares(
        override val operationId: String,
        override val instanceId: String,
    ) : InstanceCommand

    data class PauseHardwareForBackground(
        override val operationId: String,
        override val instanceId: String,
    ) : InstanceCommand

    data class ResumeHardwareAfterForeground(
        override val operationId: String,
        override val instanceId: String,
    ) : InstanceCommand

    data class SetContainerRootEnabled(
        override val operationId: String,
        override val instanceId: String,
        val enabled: Boolean,
    ) : InstanceCommand

    data class UpdateEnvironmentProfile(
        override val operationId: String,
        override val instanceId: String,
        val profile: DeviceEnvironmentProfile,
    ) : InstanceCommand

    data class UpdateSystemAddons(
        override val operationId: String,
        override val instanceId: String,
        val addons: SystemAddonsConfig,
    ) : InstanceCommand

    data class GrantRootAccess(
        override val operationId: String,
        override val instanceId: String,
        val packageName: String,
        val signatureSha256: String,
        val containerUid: Int,
        val scope: RootGrantScope,
        val expectedRunId: String? = null,
    ) : InstanceCommand

    data class RevokeRootGrant(
        override val operationId: String,
        override val instanceId: String,
        val packageName: String,
        val signatureSha256: String,
        val containerUid: Int,
    ) : InstanceCommand
}
