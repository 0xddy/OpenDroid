package io.opendroid.engine.wayondroid

import android.os.Build
import android.view.Surface
import com.hexadecinull.vineos.native.VineRuntime
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.DisplayStats
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.EngineStage
import io.opendroid.engine.api.InstanceConfig
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RendererMode
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

data class WayondroidRuntimeConfig(
    val instancesBaseDir: String,
    val nativeLibraryDir: String,
    val debugSocketPath: String? = null,
)

/**
 * Android-side display binding for Wayondroid's shared vinefb framebuffer.
 * Kept out of :core:engine-api so platform Surface types do not leak into JVM modules.
 */
class WayondroidDisplayBinding {
    private val lock = Any()
    private var handle: Long = 0L
    private var attachedSurface: Surface? = null

    val isNativeLoaded: Boolean
        get() = VineRuntime.isLoaded

    fun open(vinefbPath: String, refreshHz: Int): Boolean {
        if (!VineRuntime.isLoaded) return false
        synchronized(lock) {
            if (handle != 0L) return true
            val opened = VineRuntime.openDisplay(vinefbPath)
            if (opened == 0L) return false
            handle = opened
            VineRuntime.setDisplayFrameRate(opened, refreshHz)
            attachedSurface?.let { surface ->
                VineRuntime.attachSurface(opened, surface)
                VineRuntime.startRendering(opened)
            }
            return true
        }
    }

    fun attachSurface(surface: Surface) {
        synchronized(lock) {
            attachedSurface = surface
            if (handle != 0L) {
                VineRuntime.attachSurface(handle, surface)
                VineRuntime.startRendering(handle)
            }
        }
    }

    fun detachSurface() {
        synchronized(lock) {
            if (handle != 0L) {
                VineRuntime.stopRendering(handle)
                VineRuntime.detachSurface(handle)
            }
            attachedSurface = null
        }
    }

    fun pollStats(): DisplayStats {
        val current = synchronized(lock) { handle }
        if (current == 0L || !VineRuntime.isLoaded) return DisplayStats()
        val info = VineRuntime.displayInfo(current)
        if (info.size < 6) return DisplayStats()
        return DisplayStats(
            open = info[0] != 0L,
            rendering = info[1] != 0L,
            width = info[2].toInt(),
            height = info[3].toInt(),
            guestFrames = info[4],
            framesDrawn = info[5],
        )
    }

    fun close() {
        synchronized(lock) {
            val current = handle
            if (current != 0L) {
                VineRuntime.stopRendering(current)
                VineRuntime.detachSurface(current)
                VineRuntime.closeDisplay(current)
                handle = 0L
            }
        }
    }
}

object WayondroidHostProbe {
    val isNativeLoaded: Boolean get() = VineRuntime.isLoaded

    fun runtimeVersion(): String =
        if (VineRuntime.isLoaded) VineRuntime.getRuntimeVersion() else "native library unavailable"

    fun hostProbeText(): String =
        if (VineRuntime.isLoaded) VineRuntime.probeHost() else "libvine_runtime.so 未加载"

    fun supportsAArch32(): Boolean =
        VineRuntime.isLoaded && VineRuntime.hostSupportsAArch32()

    fun verifyRequiredBinaries(nativeLibraryDir: String): List<String> {
        val required = listOf(
            "libvine_runtime.so",
            "libvine_helper.so",
            "libtawcroot.so",
            "libbinderd.so",
            "libvine_wl.so",
            "libvine_lmkd.so",
            "libvine_pulse.so",
            "libvine_gralloc.so",
            "libvine_vold_shim.so",
        )
        return required.filterNot { File(nativeLibraryDir, it).isFile }
    }
}

class WayondroidEngine(
    private val runtimeConfig: WayondroidRuntimeConfig,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) : ContainerEngine {

    private val configs = ConcurrentHashMap<String, InstanceConfig>()
    private val activeRuns = ConcurrentHashMap<String, RunId>()
    private val eventFlows = ConcurrentHashMap<String, MutableSharedFlow<EngineEvent>>()

    private val helperClient = WayondroidHelperClient(scope) {
        File(runtimeConfig.instancesBaseDir).mkdirs()
        val cmd = WayondroidHelperProtocol.rootlessCommand(
            nativeLibraryDir = runtimeConfig.nativeLibraryDir,
            instancesBaseDir = runtimeConfig.instancesBaseDir,
            debugSocketPath = runtimeConfig.debugSocketPath,
        )
        ProcessBuilder(cmd).start()
    }

    init {
        scope.launch {
            helperClient.events.collect { event ->
                handleHelperEvent(event)
            }
        }
    }

    override suspend fun initialize() {
        val missing = WayondroidHostProbe.verifyRequiredBinaries(runtimeConfig.nativeLibraryDir)
        if (missing.isNotEmpty()) {
            throw IllegalStateException("缺少 Wayondroid 原生组件：${missing.joinToString()}")
        }
        val state = helperClient.connect()
        if (state is HelperConnectionState.Failed) {
            throw IllegalStateException(state.reason)
        }
    }

    override fun capabilities(): EngineCapabilities = EngineCapabilities(
        engineName = "Wayondroid",
        engineVersion = "0.2.0-rootless",
        engineCommit = BuildConfig.WAYONDROID_COMMIT,
        engineCommitShort = BuildConfig.WAYONDROID_COMMIT_SHORT,
        adapterVersion = BuildConfig.ADAPTER_VERSION,
        supportedInstanceFormats = 1..1,
        supportedAbis = setOf("arm64-v8a"),
        supportedRenderers = setOf(RendererMode.SOFTWARE),
        supportedBridgeChannels = setOf(BridgeChannel.AUDIO_OUTPUT),
        requiredCapabilities = setOf("rootless-tawcroot", "wayland-vinefb"),
    )

    override suspend fun create(config: InstanceConfig): InstanceId {
        configs[config.instanceId.value] = config
        eventFlowFor(config.instanceId)
        return config.instanceId
    }

    override suspend fun start(id: InstanceId, runId: RunId) {
        val cfg = configs[id.value] ?: throw IllegalStateException("未注册实例配置：${id.value}")
        if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" || it == "x86_64" }) {
            throw IllegalStateException("Wayondroid 免 Root 引擎需要 64 位设备（arm64-v8a）")
        }

        val state = helperClient.connect()
        if (state is HelperConnectionState.Failed) {
            throw IllegalStateException(state.reason)
        }

        activeRuns[id.value] = runId
        emitEvent(
            EngineEvent(
                instanceId = id,
                runId = runId,
                stage = EngineStage.PREPARING,
                message = "正在解包根文件系统并准备容器运行环境…",
            ),
        )

        val graphicsArg = when (cfg.renderer) {
            RendererMode.SOFTWARE -> "cpu"
            RendererMode.GFXSTREAM -> "gfxstream"
        }
        val reply = helperClient.request(
            "start",
            id.value,
            cfg.instanceDirPath,
            "width=${cfg.displayWidth}",
            "height=${cfg.displayHeight}",
            "dpi=${cfg.dpi}",
            "refresh=${cfg.refreshHz}",
            "ram_mb=${cfg.ramMb}",
            "boot_timeout=${cfg.bootTimeoutSec}",
            "graphics=$graphicsArg",
            timeoutMs = 120_000L,
        )
        if (!reply.ok) {
            activeRuns.remove(id.value)
            val err = reply.payload.ifBlank { "Wayondroid 拒绝启动实例" }
            emitEvent(
                EngineEvent(
                    instanceId = id,
                    runId = runId,
                    stage = EngineStage.FAILED,
                    message = err,
                    errorCode = EngineErrorCode.START_FAILED,
                ),
            )
            throw IllegalStateException(err)
        }
    }

    override fun observe(id: InstanceId): Flow<EngineEvent> = eventFlowFor(id).asSharedFlow()

    override suspend fun stop(id: InstanceId, runId: RunId) {
        if (helperClient.isReady) {
            helperClient.request("stop", id.value, timeoutMs = 30_000L)
        }
        val trackedRun = activeRuns.remove(id.value) ?: runId
        emitEvent(
            EngineEvent(
                instanceId = id,
                runId = trackedRun,
                stage = EngineStage.STOPPED,
                message = "容器已停止",
            ),
        )
    }

    override suspend fun destroy(id: InstanceId) {
        val cfg = configs.remove(id.value)
        activeRuns.remove(id.value)
        if (cfg != null) {
            val dir = File(cfg.instanceDirPath)
            if (dir.exists()) {
                dir.deleteRecursively()
            }
            if (dir.exists() && helperClient.isReady) {
                helperClient.request("rmtree", dir.absolutePath, timeoutMs = 120_000L)
            }
        }
    }

    override suspend fun sendTouch(
        id: InstanceId,
        action: TouchAction,
        actionIndex: Int,
        contacts: List<TouchContact>,
    ) {
        helperClient.send(
            "agent_send",
            id.value,
            WayondroidHelperProtocol.touchLine(action, actionIndex, contacts),
            droppable = action == TouchAction.MOVE,
        )
    }

    override suspend fun pressKey(id: InstanceId, keyCode: Int) {
        if (!helperClient.isReady) return
        val ping = helperClient.request("agent", id.value, "1500", "ping", timeoutMs = 3_000L)
        if (ping.ok) {
            helperClient.send("agent_send", id.value, WayondroidHelperProtocol.keyLine(keyCode, down = true))
            helperClient.send("agent_send", id.value, WayondroidHelperProtocol.keyLine(keyCode, down = false))
        } else {
            helperClient.request("exec", id.value, "5000", "input", "keyevent", keyCode.toString(), timeoutMs = 8_000L)
        }
    }

    override suspend fun sendKey(id: InstanceId, keyCode: Int, down: Boolean) {
        helperClient.send("agent_send", id.value, WayondroidHelperProtocol.keyLine(keyCode, down))
    }

    override suspend fun sendText(id: InstanceId, text: String) {
        helperClient.send("agent_send", id.value, WayondroidHelperProtocol.textLine(text))
    }

    override suspend fun exec(id: InstanceId, argv: List<String>, timeoutMs: Long): EngineExecResult {
        if (!helperClient.isReady) {
            return EngineExecResult(exitCode = -1, output = "", error = "引擎未运行")
        }
        val args = listOf(id.value, timeoutMs.toString()) + argv
        val reply = helperClient.request("exec", *args.toTypedArray(), timeoutMs = timeoutMs + 5_000L)
        if (!reply.ok) {
            return EngineExecResult(exitCode = -1, output = "", error = reply.payload)
        }
        val nl = reply.payload.indexOf('\n')
        val firstLine = if (nl >= 0) reply.payload.substring(0, nl) else reply.payload
        val exitCode = firstLine.removePrefix("exit=").toIntOrNull() ?: 0
        val body = if (nl >= 0) reply.payload.substring(nl + 1) else ""
        return EngineExecResult(exitCode = exitCode, output = body)
    }

    override suspend fun diagnostics(id: InstanceId): String {
        val sb = StringBuilder()
        sb.append("Engine: Wayondroid (").append(BuildConfig.WAYONDROID_COMMIT_SHORT).append(")\n")
        sb.append("Adapter: ").append(BuildConfig.ADAPTER_VERSION).append('\n')
        sb.append("Runtime: ").append(WayondroidHostProbe.runtimeVersion()).append('\n')
        sb.append("Host ABIs: ").append(Build.SUPPORTED_ABIS.joinToString(", ")).append('\n')
        val missing = WayondroidHostProbe.verifyRequiredBinaries(runtimeConfig.nativeLibraryDir)
        if (missing.isNotEmpty()) {
            sb.append("Missing native binaries: ").append(missing.joinToString(", ")).append('\n')
        }
        if (helperClient.isReady) {
            val diagReply = helperClient.request("diag", id.value, timeoutMs = 15_000L)
            if (diagReply.ok && diagReply.payload.isNotBlank()) {
                sb.append('\n').append(diagReply.payload)
            }
        }
        return sb.toString()
    }

    override fun displayBufferPath(id: InstanceId): String? {
        val cfg = configs[id.value] ?: return null
        return File(cfg.instanceDirPath, "shared/vinefb").absolutePath
    }

    private fun handleHelperEvent(event: HelperEvent) {
        when (event.name) {
            "state" -> {
                val instanceIdStr = event.fields.getOrNull(0) ?: return
                val stateName = event.fields.getOrNull(1).orEmpty()
                val errDetail = event.fields.getOrNull(2).orEmpty()
                val runId = activeRuns[instanceIdStr] ?: return
                val id = InstanceId(instanceIdStr)
                when (stateName) {
                    "booting" -> emitEvent(
                        EngineEvent(
                            instanceId = id,
                            runId = runId,
                            stage = EngineStage.BOOTING,
                            message = "正在启动 Android 13 容器（首次启动需要解包和编译系统应用）…",
                        ),
                    )
                    "running" -> emitEvent(
                        EngineEvent(
                            instanceId = id,
                            runId = runId,
                            stage = EngineStage.READY,
                            bootCompleted = true,
                            message = "Android 13 桌面已就绪",
                        ),
                    )
                    "paused" -> emitEvent(
                        EngineEvent(
                            instanceId = id,
                            runId = runId,
                            stage = EngineStage.PAUSED,
                            message = "容器已暂停",
                        ),
                    )
                    "stopped" -> {
                        activeRuns.remove(instanceIdStr)
                        emitEvent(
                            EngineEvent(
                                instanceId = id,
                                runId = runId,
                                stage = EngineStage.STOPPED,
                                message = "容器已停止",
                            ),
                        )
                    }
                    "error" -> {
                        activeRuns.remove(instanceIdStr)
                        val errorCode = if (errDetail.contains("did not finish booting", ignoreCase = true)) {
                            EngineErrorCode.BOOT_TIMEOUT
                        } else {
                            EngineErrorCode.PROCESS_EXITED
                        }
                        emitEvent(
                            EngineEvent(
                                instanceId = id,
                                runId = runId,
                                stage = EngineStage.FAILED,
                                message = errDetail.ifBlank { "容器运行异常终止" },
                                errorCode = errorCode,
                            ),
                        )
                    }
                }
            }

            "helper_exit" -> {
                val reason = event.fields.getOrNull(0).orEmpty().ifBlank { "Wayondroid 后台引擎意外退出" }
                val snapshot = activeRuns.entries.toList()
                activeRuns.clear()
                for ((instanceIdStr, runId) in snapshot) {
                    emitEvent(
                        EngineEvent(
                            instanceId = InstanceId(instanceIdStr),
                            runId = runId,
                            stage = EngineStage.FAILED,
                            message = reason,
                            errorCode = EngineErrorCode.PROCESS_EXITED,
                        ),
                    )
                }
            }
        }
    }

    private fun eventFlowFor(id: InstanceId): MutableSharedFlow<EngineEvent> =
        eventFlows.computeIfAbsent(id.value) { MutableSharedFlow(extraBufferCapacity = 64) }

    private fun emitEvent(event: EngineEvent) {
        eventFlowFor(event.instanceId).tryEmit(event)
    }
}
