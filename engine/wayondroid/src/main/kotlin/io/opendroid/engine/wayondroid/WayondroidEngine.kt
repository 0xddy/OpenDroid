package io.opendroid.engine.wayondroid

import io.opendroid.engine.api.CompletionRuntime
import android.os.Build
import android.os.FileObserver
import android.view.Surface
import com.hexadecinull.vineos.native.VineRuntime
import io.opendroid.engine.api.ApkInstallResult
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.DisplayStats
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.EngineStage
import io.opendroid.engine.api.EngineStartIndeterminateException
import io.opendroid.engine.api.GuestAppInfo
import io.opendroid.engine.api.InstanceConfig
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RendererMode
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class WayondroidRuntimeConfig(
    val instancesBaseDir: String,
    val nativeLibraryDir: String,
    val debugSocketPath: String? = null,
)

// FileObserver dispatches by inotify watch descriptor. Watching the
// instance directory here would compete with the incident monitor on
// first boot. Only create the display leaf, never a deleted instance.
internal fun displayWatchDirectory(frame: File): File? {
    val shared = frame.parentFile ?: return null
    if (shared.name != "shared" || frame.name != "vinefb") return null
    return shared.takeIf { it.isDirectory || it.mkdir() || it.isDirectory }
}

/**
 * Android-side display binding for Wayondroid's shared vinefb framebuffer.
 * Kept out of :core:engine-api so platform Surface types do not leak into JVM modules.
 */
class WayondroidDisplayBinding(private val completions: CompletionRuntime) {
    private val lock = Any()
    private var handle: Long = 0L
    private var attachedSurface: Surface? = null
    private var available = CompletableDeferred<Unit>()
    private var submitted = CompletableDeferred<Unit>()

    // The display server publishes its initialized framebuffer by rename.
    // Recheck after registration to cover publication during startWatching.
    private suspend fun awaitFile(file: File): Boolean {
        val parent = displayWatchDirectory(file) ?: return false
        if (file.isFile) return true
        val ready = CompletableDeferred<Unit>()
        val observer = object : FileObserver(parent, CREATE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == file.name) ready.complete(Unit)
            }
        }
        observer.startWatching()
        try {
            if (!file.isFile) ready.await()
            return file.isFile
        } finally {
            observer.stopWatching()
        }
    }

    suspend fun awaitOpen(path: String, refreshHz: Int): Boolean {
        if (!withContext(Dispatchers.IO) { awaitFile(File(path)) }) return false
        if (!open(path, refreshHz)) return false
        val frame = synchronized(lock) { available }
        completions.awaitSignal(frame)
        return true
    }

    suspend fun awaitFirstDraw() {
        val frame = synchronized(lock) { submitted }
        completions.awaitSignal(frame)
    }

    val isNativeLoaded: Boolean
        get() = VineRuntime.isLoaded

    fun open(vinefbPath: String, refreshHz: Int): Boolean {
        if (!VineRuntime.isLoaded) return false
        synchronized(lock) {
            if (handle != 0L) return true
            val opened = VineRuntime.openDisplay(vinefbPath)
            if (opened == 0L) return false
            handle = opened
            val ready = CompletableDeferred<Unit>().also { available = it }
            val drawn = CompletableDeferred<Unit>().also { submitted = it }
            VineRuntime.onDisplayFrames(opened, { ready.complete(Unit) }, { drawn.complete(Unit) })
            VineRuntime.setDisplayFrameRate(opened, refreshHz)
            attachedSurface?.let { surface ->
                VineRuntime.attachSurface(opened, surface)
            }
            if (!VineRuntime.startRendering(opened)) {
                close()
                return false
            }
            return true
        }
    }

    fun attachSurface(surface: Surface) {
        synchronized(lock) {
            attachedSurface = surface
            if (handle != 0L) {
                VineRuntime.attachSurface(handle, surface)
            }
        }
    }

    fun detachSurface() {
        synchronized(lock) {
            if (handle != 0L) {
                VineRuntime.detachSurface(handle)
            }
            attachedSurface = null
        }
    }

    fun onNextFrame(task: Runnable): Boolean = synchronized(lock) {
        handle != 0L && VineRuntime.onNextFrame(handle, task)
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
                // Retain native ownership until the render thread has stopped.
                // The UI never joins that thread or waits for an Android buffer.
                completions.release {
                    VineRuntime.stopRendering(current)
                    VineRuntime.closeDisplay(current)
                }
                handle = 0L
                available.cancel()
                submitted.cancel()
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

    private val gpuBinaries = listOf(
        "libvine_kumquat.so", "libgfxstream_backend.so", "libvine_vk_gfxstream.so",
        "libvine_egl_gfxstream.so", "libvine_glesv1_gfxstream.so", "libvine_glesv2_gfxstream.so",
        "libc++_shared.so", "libvine_gralloc.so",
    )

    internal fun missingGpuBinaries(nativeLibraryDir: String): List<String> =
        gpuBinaries.filterNot { File(nativeLibraryDir, it).isFile }

    fun verifyRequiredBinaries(nativeLibraryDir: String): List<String> {
        val required = listOf(
            "libvine_runtime.so",
            "libopendroid_rootfs.so",
            "libvine_helper.so",
            "libtawcroot.so",
            "libbinderd.so",
            "libvine_wl.so",
            "libvine_lmkd.so",
            "libvine_apexd_shim.so",
            "libvine_apex_service.so",
            "libvine_hwc_pool.so",
            "libvine_kernel_info.so",
            "libvine_pulse.so",
            "libvine_vold_shim.so",
        )
        return required.filterNot { File(nativeLibraryDir, it).isFile } + missingGpuBinaries(nativeLibraryDir)
    }
}

class WayondroidEngine(
    private val runtimeConfig: WayondroidRuntimeConfig,
    /** Returns a failure message unless SurfaceFlinger is using the host GPU bridge. */
    private val verifyGuestGraphics: suspend (InstanceId, RunId) -> String?,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val completions: CompletionRuntime = CompletionRuntime(scope),
    private val beforeStartOverlay: (suspend (InstanceId, File) -> Unit)? = null,
) : ContainerEngine {

    private data class ActiveRun(
        val runId: RunId,
        @Volatile var closing: Boolean = false,
        var graphicsVerified: Boolean = false,
        var verification: Job? = null,
    )

    private val configs = ConcurrentHashMap<String, InstanceConfig>()
    private val activeRuns = ConcurrentHashMap<String, ActiveRun>()
    // Serialize competing lifecycle commands only. The event collector never takes this lock.
    private val instanceLocks = ConcurrentHashMap<String, Mutex>()
    private val eventFlows = ConcurrentHashMap<String, MutableSharedFlow<EngineEvent>>()

    private val helperClient = WayondroidHelperClient(scope, completions) {
        File(runtimeConfig.instancesBaseDir).mkdirs()
        val cmd = WayondroidHelperProtocol.rootlessCommand(
            nativeLibraryDir = runtimeConfig.nativeLibraryDir,
            instancesBaseDir = runtimeConfig.instancesBaseDir,
            debugSocketPath = runtimeConfig.debugSocketPath,
        )
        ProcessBuilder(cmd).start()
    }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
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
        supportedRenderers = if (WayondroidHostProbe.missingGpuBinaries(runtimeConfig.nativeLibraryDir).isEmpty()) {
            setOf(RendererMode.GFXSTREAM)
        } else emptySet(),
        supportedBridgeChannels = setOf(BridgeChannel.AUDIO_OUTPUT),
        requiredCapabilities = setOf("rootless-tawcroot", "wayland-vinefb"),
    )

    override suspend fun create(config: InstanceConfig): InstanceId {
        configs[config.instanceId.value] = config
        eventFlowFor(config.instanceId)
        return config.instanceId
    }

    override suspend fun start(id: InstanceId, runId: RunId) {
        lockFor(id.value).withLock {
            val cfg = configs[id.value] ?: throw IllegalStateException("未注册实例配置：${id.value}")
            if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" || it == "x86_64" }) {
                throw IllegalStateException("Wayondroid 免 Root 引擎需要 64 位设备（arm64-v8a）")
            }

            val missing = WayondroidHostProbe.missingGpuBinaries(runtimeConfig.nativeLibraryDir)
            check(missing.isEmpty()) { "缺少必需的 Vulkan GPU 组件 ${missing.joinToString()}" }
            val state = helperClient.connect()
            if (state is HelperConnectionState.Failed) {
                throw IllegalStateException(state.reason)
            }

            activeRuns[id.value] = ActiveRun(runId = runId)
            emitEvent(
                EngineEvent(
                    instanceId = id,
                    runId = runId,
                    stage = EngineStage.PREPARING,
                    message = "正在解包根文件系统并准备容器运行环境…",
                ),
            )

            // Pre-extract system.img/vendor.img (no-op if rootfs.stamp already matches) so
            // OpenDroid can stage R04 su & R06/R07 AIDL HAL overlays before init launches.
            val instanceDir = File(cfg.instanceDirPath)
            val extractRes = withContext(Dispatchers.IO) { WayondroidRootfsPrep.ensureExtracted(instanceDir) }
            if (extractRes.isFailure) {
                removeRun(id.value)
                val err = extractRes.exceptionOrNull()?.message ?: "预解包根文件系统失败"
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
            if (beforeStartOverlay != null) {
                try {
                    withContext(Dispatchers.IO) { beforeStartOverlay.invoke(id, instanceDir) }
                } catch (e: Exception) {
                    // Nothing has been dispatched to the helper yet.
                    removeRun(id.value)
                    throw e
                }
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
                "graphics=gfxstream",
                "run=${runId.value}",
                timeoutMs = 120_000L,
            )
            if (!reply.ok) {
                val err = reply.payload.ifBlank { "Wayondroid 拒绝启动实例" }
                if (reply.timedOut) {
                    // Command timed out after dispatch: helper may still be booting the guest.
                    // Retain activeRuns so late state events remain routed and stop() reconciles cleanly.
                    throw EngineStartIndeterminateException(err)
                }
                removeRun(id.value)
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
    }

    override fun observe(id: InstanceId): Flow<EngineEvent> = eventFlowFor(id).asSharedFlow()

    private suspend fun stopHelperLocked(id: InstanceId) {
        if (!helperClient.isReady) {
            val reconnected = helperClient.connect(timeoutMs = 5_000L)
            if (reconnected !is HelperConnectionState.Ready) {
                throw IllegalStateException("Wayondroid 后台引擎未连接，无法确认容器已停止，请重试")
            }
        }

        var stopReply = helperClient.request("stop", id.value, timeoutMs = 30_000L)
        if (!stopReply.ok) {
            val killReply = helperClient.request("kill", id.value, timeoutMs = 15_000L)
            if (killReply.ok) {
                stopReply = killReply
            }
        }

        val statusReply = helperClient.request("status", id.value, timeoutMs = 5_000L)
        val confirmedStopped = if (statusReply.ok) {
            val status = WayondroidHelperProtocol.parseStatus(statusReply.payload)
            status.state == "stopped" || status.state == "idle" || status.state == "none"
        } else {
            // Only treat an explicit "not found / unknown instance" response as stopped;
            // never treat transport timeouts or disconnected replies as confirmed shutdown.
            val msg = statusReply.payload.lowercase()
            stopReply.ok && (msg.contains("not found") || msg.contains("unknown") || msg.contains("no such"))
        }

        if (!confirmedStopped) {
            val detail = stopReply.payload.ifBlank { statusReply.payload }.ifBlank { "未知状态" }
            throw IllegalStateException("未能确认容器已完全停止：$detail")
        }
    }

    override suspend fun stop(id: InstanceId, runId: RunId) {
        lockFor(id.value).withLock {
            val run = activeRuns[id.value]
            if (run != null && run.runId != runId) return@withLock
            stopRun(id, run)
            val finishedRun = removeRun(id.value)?.runId ?: runId
            emitEvent(
                EngineEvent(
                    instanceId = id,
                    runId = finishedRun,
                    stage = EngineStage.STOPPED,
                    message = "容器已停止",
                ),
            )
        }
    }

    override suspend fun destroy(id: InstanceId) {
        lockFor(id.value).withLock {
            configs.remove(id.value)
            removeRun(id.value)
        }
    }

    override fun sendTouch(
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
        // The helper routes unsupported evdev keys to guest input itself.
        sendKey(id, keyCode, true)
        sendKey(id, keyCode, false)
    }

    override fun sendKey(id: InstanceId, keyCode: Int, down: Boolean) {
        helperClient.send("agent_send", id.value, WayondroidHelperProtocol.keyLine(keyCode, down))
    }

    override fun sendText(id: InstanceId, text: String) {
        helperClient.send("agent_send", id.value, WayondroidHelperProtocol.textLine(text))
    }

    override suspend fun exec(id: InstanceId, argv: List<String>, timeoutMs: Long): EngineExecResult {
        if (!helperClient.isReady) {
            return EngineExecResult(exitCode = -1, output = "", error = "引擎未运行")
        }
        val args = listOf(id.value, timeoutMs.toString()) + argv
        val reply = helperClient.request("exec", *args.toTypedArray(), timeoutMs = timeoutMs + 5_000L)
        return reply.toGuestExecResult()
    }

    override suspend fun installApk(
        id: InstanceId,
        apkPath: String,
        expectedPackageName: String?,
    ): ApkInstallResult = withContext(Dispatchers.IO) {
        val cfg = configs[id.value]
            ?: return@withContext ApkInstallResult(success = false, message = "未找到实例配置")
        if (!helperClient.isReady) {
            return@withContext ApkInstallResult(success = false, message = "容器引擎未运行")
        }
        val sourceApk = File(apkPath)
        if (!sourceApk.isFile || !sourceApk.canRead()) {
            return@withContext ApkInstallResult(success = false, message = "APK 文件不存在或无法读取")
        }

        val guestTmpDir = File(cfg.instanceDirPath, "rootless/data/local/tmp").apply { mkdirs() }
        val tmpName = "pkg-install-${System.nanoTime()}.apk"
        val stagedApk = File(guestTmpDir, tmpName)
        try {
            sourceApk.inputStream().buffered(256 * 1024).use { input ->
                stagedApk.outputStream().buffered(256 * 1024).use { output ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            }
            stagedApk.setReadable(true, false)

            val guestPath = "/data/local/tmp/$tmpName"
            val apkSizeBytes = stagedApk.length()
            // Stream APK via stdin (-S <size>) so guest system_server does not reject host app_data_file SELinux label.
            val installRes = exec(
                id,
                listOf("/system/bin/sh", "-c", "pm install -r -t -S $apkSizeBytes < '$guestPath'"),
                timeoutMs = 120_000L,
            )
            val cleanedLines = (installRes.output + "\n" + installRes.error)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("WARNING: linker:") }
                .toList()
            val ok = installRes.exitCode == 0 && cleanedLines.any { it.contains("Success", ignoreCase = true) }
            if (!ok) {
                val summary = cleanedLines.take(3).joinToString(" | ")
                    .ifBlank { "容器 pm install 失败（exit=${installRes.exitCode}）" }
                return@withContext ApkInstallResult(
                    success = false,
                    packageName = expectedPackageName,
                    message = summary,
                )
            }

            if (!expectedPackageName.isNullOrBlank()) {
                val verify = exec(id, listOf("pm", "path", expectedPackageName), timeoutMs = 15_000L)
                if (verify.exitCode != 0 || !verify.output.contains("package:")) {
                    return@withContext ApkInstallResult(
                        success = false,
                        packageName = expectedPackageName,
                        message = "安装后校验未找到包 $expectedPackageName",
                    )
                }
            }
            ApkInstallResult(
                success = true,
                packageName = expectedPackageName,
                message = "Success",
            )
        } catch (e: Exception) {
            ApkInstallResult(success = false, packageName = expectedPackageName, message = "安装失败：${e.message}")
        } finally {
            stagedApk.delete()
        }
    }

    override suspend fun listApps(id: InstanceId): List<GuestAppInfo> {
        if (!helperClient.isReady) return emptyList()
        val res = exec(id, listOf("pm", "list", "packages", "-3"), timeoutMs = 15_000L)
        if (res.exitCode != 0) return emptyList()
        return res.output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { PACKAGE_NAME_REGEX.matches(it) }
            .sorted()
            .map { pkg ->
                GuestAppInfo(
                    packageName = pkg,
                    label = pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() },
                )
            }
            .toList()
    }

    override suspend fun launchApp(id: InstanceId, packageName: String): Boolean {
        if (!helperClient.isReady || !PACKAGE_NAME_REGEX.matches(packageName)) return false
        val monkey = exec(
            id,
            listOf("monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1"),
            timeoutMs = 15_000L,
        )
        if (monkey.exitCode == 0 && !monkey.output.contains("No activities found", ignoreCase = true)) {
            return true
        }
        val resolved = exec(
            id,
            listOf("cmd", "package", "resolve-activity", "--brief", packageName),
            timeoutMs = 10_000L,
        )
        val component = resolved.output.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains('/') && !it.startsWith("priority=") }
            ?: return false
        val started = exec(id, listOf("am", "start", "-n", component), timeoutMs = 15_000L)
        return started.exitCode == 0
    }

    override suspend fun rawDebugDiagnostics(id: InstanceId): String {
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

    private suspend fun handleHelperEvent(event: HelperEvent) {
        when (event.name) {
            "state" -> {
                val instanceIdStr = event.fields.getOrNull(0) ?: return
                val stateName = event.fields.getOrNull(1).orEmpty()
                val errDetail = event.fields.getOrNull(2).orEmpty()
                val active = activeRuns[instanceIdStr] ?: return
                // The helper echoes the generation. A late stop must never cause
                // a synchronous status round trip or tear down a newer run.
                if (event.fields.getOrNull(3) != active.runId.value) return
                synchronized(active) {
                    if (activeRuns[instanceIdStr] !== active || active.closing) return
                    val id = InstanceId(instanceIdStr)
                    when (stateName) {
                        "booting" -> {
                            emitEvent(
                                EngineEvent(
                                    instanceId = id,
                                    runId = active.runId,
                                    stage = EngineStage.BOOTING,
                                    message = "正在启动 Android 容器（首次启动需要解包和编译系统应用）…",
                                ),
                            )
                        }

                        "running" -> {
                            if (active.graphicsVerified) {
                                publishBoot(id, active)
                            } else if (active.verification == null) {
                                // Guest I/O must not hold an instance mutex or block the
                                // helper event collector. Publish only for this exact run.
                                active.verification = scope.launch {
                                    val error = try {
                                        verifyGuestGraphics(id, active.runId)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        "GPU 验证失败 ${e.message}"
                                    }
                                    if (error != null) {
                                        lockFor(instanceIdStr).withLock {
                                            if (activeRuns[instanceIdStr] === active && !active.closing) {
                                                rejectGraphicsLocked(id, active, error)
                                            }
                                        }
                                    } else synchronized(active) {
                                        if (activeRuns[instanceIdStr] === active && !active.closing &&
                                            active.verification?.isActive == true) {
                                            active.verification = null
                                            active.graphicsVerified = true
                                            publishBoot(id, active)
                                        }
                                    }
                                }
                            }
                        }

                        "paused" -> {
                            active.verification?.cancel()
                            active.verification = null
                            emitEvent(EngineEvent(id, active.runId, EngineStage.PAUSED, message = "容器已暂停"))
                        }

                        "stopped" -> {
                            removeRun(instanceIdStr)
                            emitEvent(
                                EngineEvent(
                                    instanceId = id,
                                    runId = active.runId,
                                    stage = EngineStage.STOPPED,
                                    message = "容器已停止",
                                ),
                            )
                        }

                        "error" -> {
                            removeRun(instanceIdStr)
                            val errorCode = if (errDetail.contains("did not finish booting", ignoreCase = true)) {
                                EngineErrorCode.BOOT_TIMEOUT
                            } else {
                                EngineErrorCode.PROCESS_EXITED
                            }
                            emitEvent(
                                EngineEvent(
                                    instanceId = id,
                                    runId = active.runId,
                                    stage = EngineStage.FAILED,
                                    message = if (errDetail.startsWith("The GPU server exited")) {
                                        "GPU 服务已退出。请确认宿主支持 Vulkan 1.1 及以上版本，并检查图形驱动。"
                                    } else {
                                        errDetail.ifBlank { "容器运行异常终止" }
                                    },
                                    errorCode = errorCode,
                                ),
                            )
                        }
                    }
                }
            }

            "helper_exit" -> {
                val reason = event.fields.getOrNull(0).orEmpty().ifBlank { "Wayondroid 后台引擎意外退出" }
                val snapshot = activeRuns.keys.toList()
                for (instanceIdStr in snapshot) {
                    val active = activeRuns[instanceIdStr] ?: continue
                    synchronized(active) {
                        if (!activeRuns.remove(instanceIdStr, active)) return@synchronized
                        active.verification?.cancel()
                        emitEvent(
                            EngineEvent(
                                instanceId = InstanceId(instanceIdStr),
                                runId = active.runId,
                                stage = EngineStage.FAILED,
                                message = reason,
                                errorCode = EngineErrorCode.PROCESS_EXITED,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun publishBoot(id: InstanceId, run: ActiveRun) {
        emitEvent(
            EngineEvent(
                instanceId = id,
                runId = run.runId,
                stage = EngineStage.BOOT_COMPLETED,
                bootCompleted = true,
                message = "Android 系统服务已就绪，等待桌面首帧渲染…",
            ),
        )
    }

    private fun removeRun(key: String): ActiveRun? =
        activeRuns.remove(key)?.also { it.verification?.cancel() }

    private fun lockFor(instanceId: String): Mutex =
        instanceLocks.computeIfAbsent(instanceId) { Mutex() }

    private fun eventFlowFor(id: InstanceId): MutableSharedFlow<EngineEvent> =
        eventFlows.computeIfAbsent(id.value) { MutableSharedFlow(extraBufferCapacity = 64) }

    private suspend fun stopRun(id: InstanceId, run: ActiveRun?) {
        if (run != null) synchronized(run) { run.closing = true }
        try {
            stopHelperLocked(id)
        } catch (e: Exception) {
            run?.closing = false
            throw e
        }
    }

    private suspend fun rejectGraphicsLocked(id: InstanceId, run: ActiveRun, error: String) {
        val runId = run.runId
        try {
            stopRun(id, run)
        } catch (e: IllegalStateException) {
            // Keep the live run addressable so an explicit Stop can reconcile it.
            emitEvent(EngineEvent(id, runId, EngineStage.BOOTING, message = "$error ${e.message}，请手动停止实例。"))
            return
        }
        removeRun(id.value)
        emitEvent(EngineEvent(id, runId, EngineStage.FAILED, message = error, errorCode = EngineErrorCode.START_FAILED))
    }

    private fun emitEvent(event: EngineEvent) {
        eventFlowFor(event.instanceId).tryEmit(event)
    }

    companion object {
        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
