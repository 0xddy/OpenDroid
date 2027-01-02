package io.opendroid.engine.api

import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@JvmInline
@Serializable
value class InstanceId(val value: String)

@JvmInline
@Serializable
value class RunId(val value: String)

@Serializable
enum class RendererMode {
    GFXSTREAM,
}

@Serializable
enum class BridgeChannel {
    LOCATION,
    MOTION_SENSORS,
    CAMERA,
    AUDIO_INPUT,
    AUDIO_OUTPUT,
}

@Serializable
enum class EngineErrorCode {
    IMAGE_INVALID,
    NO_SPACE,
    INSTANCE_INCOMPATIBLE,
    BOOT_TIMEOUT,
    ENGINE_UNAVAILABLE,
    START_FAILED,
    STOP_FAILED,
    INSTALL_FAILED,
    PROCESS_EXITED,
    DENIED,
    REVOKED,
    UNSUPPORTED,
    BUSY,
    STALE_SESSION,
    CLOSE_TIMEOUT,
    DELETE_FAILED,
    UNKNOWN,
}

@Serializable
enum class EngineStage {
    IDLE,
    PREPARING,
    BOOTING,
    BOOT_COMPLETED,
    READY,
    PAUSED,
    STOPPING,
    STOPPED,
    FAILED,
}

data class EngineCapabilities(
    val engineName: String,
    val engineVersion: String,
    val engineCommit: String,
    val engineCommitShort: String,
    val adapterVersion: String,
    val supportedInstanceFormats: IntRange,
    val supportedAbis: Set<String>,
    val supportedRenderers: Set<RendererMode>,
    val supportedBridgeChannels: Set<BridgeChannel>,
    val requiredCapabilities: Set<String>,
)

data class InstanceConfig(
    val instanceId: InstanceId,
    val instanceDirPath: String,
    val displayWidth: Int = 720,
    val displayHeight: Int = 1440,
    val dpi: Int = 320,
    val refreshHz: Int = 60,
    val ramMb: Int = 2048,
    val bootTimeoutSec: Int = 900,
)

data class EngineEvent(
    val instanceId: InstanceId,
    val runId: RunId,
    val stage: EngineStage,
    val bootCompleted: Boolean = false,
    val message: String = "",
    val errorCode: EngineErrorCode? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

enum class TouchAction(val protocolCode: Int) {
    DOWN(0),
    UP(1),
    MOVE(2),
    CANCEL(3),
    POINTER_DOWN(5),
    POINTER_UP(6),
}

data class TouchContact(
    val id: Int,
    val normalizedX: Float,
    val normalizedY: Float,
)

data class DisplayStats(
    val open: Boolean = false,
    val rendering: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val guestFrames: Long = 0L,
    val framesDrawn: Long = 0L,
)

data class EngineExecResult(
    val exitCode: Int,
    val output: String,
    val error: String = "",
    /** True only when the guest command ran past its deadline, excluding helper/transport failures. */
    val timedOut: Boolean = false,
)

data class GuestAppInfo(
    val packageName: String,
    val label: String,
)

data class ApkInstallResult(
    val success: Boolean,
    val packageName: String? = null,
    val message: String = "",
)

/**
 * Thrown by [ContainerEngine.start] when the transport timed out or disconnected mid-request so
 * the engine cannot prove whether the guest started or rejected the launch. The controller must
 * retain the run identity and require explicit stop reconciliation before destructive actions.
 */
class EngineStartIndeterminateException(message: String) : IllegalStateException(message)

/**
 * Neutral container engine contract defined in docs/OpenDroid-DEV.md §7.
 * Upper layers depend exclusively on this interface and never reference engine internals.
 */
interface ContainerEngine {
    suspend fun initialize()

    fun capabilities(): EngineCapabilities

    suspend fun create(config: InstanceConfig): InstanceId

    suspend fun start(id: InstanceId, runId: RunId)

    fun observe(id: InstanceId): Flow<EngineEvent>

    suspend fun stop(id: InstanceId, runId: RunId)

    suspend fun destroy(id: InstanceId)

    fun sendTouch(
        id: InstanceId,
        action: TouchAction,
        actionIndex: Int,
        contacts: List<TouchContact>,
    ) {}

    suspend fun pressKey(id: InstanceId, keyCode: Int) {}

    fun sendKey(id: InstanceId, keyCode: Int, down: Boolean) {}

    fun sendText(id: InstanceId, text: String) {}

    suspend fun exec(id: InstanceId, argv: List<String>, timeoutMs: Long = 10_000L): EngineExecResult =
        EngineExecResult(exitCode = -1, output = "", error = "exec not supported")

    suspend fun installApk(id: InstanceId, apkPath: String, expectedPackageName: String? = null): ApkInstallResult =
        ApkInstallResult(success = false, message = "APK installation not supported by this engine")

    suspend fun listApps(id: InstanceId): List<GuestAppInfo> = emptyList()

    suspend fun launchApp(id: InstanceId, packageName: String): Boolean = false

    suspend fun rawDebugDiagnostics(id: InstanceId): String = ""

    fun displayBufferPath(id: InstanceId): String? = null

    /**
     * Resolves a host-accessible file inside the guest `/data` partition without leaking
     * engine-specific directory layout (`rootless/data`, etc.) into upper runtime layers.
     */
    fun guestDataFile(id: InstanceId, relativePath: String): File? = null
}
