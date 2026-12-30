package io.opendroid.instance

import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.RendererMode
import io.opendroid.permission.HardwareSharePolicy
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
    val renderer: RendererMode = RendererMode.SOFTWARE,
    val storagePath: String,
    val sourceVromPath: String = "",
    val pendingCleanup: Boolean = false,
    val lastOperationPhase: String = "idle",
    val wasRunningBeforeExit: Boolean = false,
) {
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
    val errorCode: EngineErrorCode? = null,
    val errorMessage: String? = null,
    val metadata: InstanceMetadata? = null,
    val hardwareShares: HardwareSharePolicy = HardwareSharePolicy(),
    val containerRootEnabled: Boolean = false,
) {
    val isActive: Boolean
        get() = status == InstanceStatus.BOOTING ||
            status == InstanceStatus.RUNNING ||
            status == InstanceStatus.PAUSED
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
        val renderer: RendererMode = RendererMode.SOFTWARE,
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

    data class UpdateHardwareShares(
        override val operationId: String,
        override val instanceId: String,
        val policy: HardwareSharePolicy,
    ) : InstanceCommand

    data class RevokeAllHardwareShares(
        override val operationId: String,
        override val instanceId: String,
    ) : InstanceCommand

    data class SetContainerRootEnabled(
        override val operationId: String,
        override val instanceId: String,
        val enabled: Boolean,
    ) : InstanceCommand
}
