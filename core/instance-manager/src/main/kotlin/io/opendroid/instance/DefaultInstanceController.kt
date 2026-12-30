package io.opendroid.instance

import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.EngineStage
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.InstanceConfig
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.image.HostImageEnvironment
import io.opendroid.image.ImageException
import io.opendroid.image.ImageManager
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class DefaultInstanceController(
    private val engine: ContainerEngine,
    private val imageManager: ImageManager,
    private val permissions: PermissionPolicyManager,
    private val hardwareBroker: HardwareBroker,
    private val instancesRootDir: File,
    private val hostEnvironmentProvider: () -> HostImageEnvironment,
    private val scope: CoroutineScope,
) : InstanceController {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val states = ConcurrentHashMap<String, MutableStateFlow<InstanceState>>()
    private val eventCollectors = ConcurrentHashMap<String, Job>()
    private val runCounter = AtomicLong(0L)
    private val allStatesFlow = MutableStateFlow<List<InstanceState>>(emptyList())

    override fun engineCapabilities(): EngineCapabilities = engine.capabilities()

    override fun observe(instanceId: String): StateFlow<InstanceState> =
        stateFlowFor(instanceId).asStateFlow()

    override fun observeAll(): StateFlow<List<InstanceState>> = allStatesFlow.asStateFlow()

    override suspend fun loadExistingInstances() {
        instancesRootDir.mkdirs()
        val dirs = instancesRootDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
        for (dir in dirs) {
            val meta = readMetadata(dir) ?: continue
            if (meta.pendingCleanup) {
                dir.deleteRecursively()
                continue
            }
            val initialStatus = if (meta.wasRunningBeforeExit) {
                InstanceStatus.INTERRUPTED
            } else {
                InstanceStatus.STOPPED
            }
            val stageMessage = if (initialStatus == InstanceStatus.INTERRUPTED) {
                "上次运行中断，实例数据已保留"
            } else {
                "已停止，数据已保留"
            }
            val state = InstanceState(
                instanceId = meta.instanceId,
                status = initialStatus,
                bootStage = BootStage.NONE,
                stageMessage = stageMessage,
                metadata = meta,
                hardwareShares = permissions.hardwareSharePolicy(InstanceId(meta.instanceId)),
                containerRootEnabled = permissions.isContainerRootEnabled(InstanceId(meta.instanceId)),
            )
            stateFlowFor(meta.instanceId).value = state
            engine.create(meta.toEngineConfig())
        }
        publishAllStates()
    }

    override suspend fun submit(command: InstanceCommand): OperationReceipt = when (command) {
        is InstanceCommand.ImportAndCreate -> handleImportAndCreate(command)
        is InstanceCommand.Start -> handleStart(command)
        is InstanceCommand.Stop -> handleStop(command)
        is InstanceCommand.Delete -> handleDelete(command)
        is InstanceCommand.MarkFirstFrame -> handleMarkFirstFrame(command)
        is InstanceCommand.UpdateHardwareShares -> handleUpdateHardwareShares(command)
        is InstanceCommand.RevokeAllHardwareShares -> handleRevokeAllHardwareShares(command)
        is InstanceCommand.SetContainerRootEnabled -> handleSetRoot(command)
    }

    override suspend fun sendTouch(
        instanceId: String,
        action: TouchAction,
        actionIndex: Int,
        contacts: List<TouchContact>,
    ) {
        engine.sendTouch(InstanceId(instanceId), action, actionIndex, contacts)
    }

    override suspend fun pressKey(instanceId: String, keyCode: Int) {
        engine.pressKey(InstanceId(instanceId), keyCode)
    }

    override suspend fun sendKey(instanceId: String, keyCode: Int, down: Boolean) {
        engine.sendKey(InstanceId(instanceId), keyCode, down)
    }

    override suspend fun sendText(instanceId: String, text: String) {
        engine.sendText(InstanceId(instanceId), text)
    }

    override suspend fun execInGuest(
        instanceId: String,
        argv: List<String>,
        timeoutMs: Long,
    ): EngineExecResult = engine.exec(InstanceId(instanceId), argv, timeoutMs)

    override suspend fun diagnostics(instanceId: String): String =
        engine.diagnostics(InstanceId(instanceId))

    override fun displayBufferPath(instanceId: String): String? =
        engine.displayBufferPath(InstanceId(instanceId))

    private suspend fun handleImportAndCreate(cmd: InstanceCommand.ImportAndCreate): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val flow = stateFlowFor(cmd.instanceId)
            if (flow.value.status == InstanceStatus.VALIDATING || flow.value.status == InstanceStatus.UNPACKING) {
                return@withLock OperationReceipt(cmd.operationId, accepted = false, message = "正在导入镜像中")
            }

            val vromFile = File(cmd.vromPath)
            val targetDir = File(instancesRootDir, cmd.instanceId)
            updateState(cmd.instanceId) {
                it.copy(
                    status = InstanceStatus.VALIDATING,
                    bootStage = BootStage.VALIDATING,
                    progress = 0.05f,
                    stageMessage = "正在校验本地镜像与设备兼容性…",
                    errorCode = null,
                    errorMessage = null,
                )
            }

            val unpackResult = imageManager.unpackToInstance(
                vromFile = vromFile,
                instanceDir = targetDir,
                env = hostEnvironmentProvider(),
                onProgress = { progress ->
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = InstanceStatus.UNPACKING,
                            bootStage = BootStage.UNPACKING,
                            progress = progress.fraction,
                            stageMessage = progress.stepName,
                        )
                    }
                },
            )

            unpackResult.fold(
                onSuccess = { inspection ->
                    val meta = InstanceMetadata(
                        instanceId = cmd.instanceId,
                        name = cmd.name.ifBlank { inspection.manifest.displayName },
                        instanceFormatVersion = InstanceMetadata.CURRENT_INSTANCE_FORMAT_VERSION,
                        imageSha256 = inspection.archiveSha256,
                        imageDisplayName = inspection.manifest.displayName,
                        androidVersion = inspection.manifest.androidVersion,
                        apiLevel = inspection.manifest.apiLevel,
                        lastSuccessfulEngineCommit = "",
                        requiredCapabilities = InstanceMetadata.DEFAULT_REQUIRED_CAPABILITIES,
                        createdAtMs = System.currentTimeMillis(),
                        displayWidth = cmd.displayWidth,
                        displayHeight = cmd.displayHeight,
                        dpi = cmd.dpi,
                        refreshHz = cmd.refreshHz,
                        ramMb = cmd.ramMb,
                        renderer = cmd.renderer,
                        storagePath = targetDir.absolutePath,
                        sourceVromPath = vromFile.absolutePath,
                    )
                    writeMetadata(targetDir, meta)
                    engine.create(meta.toEngineConfig())
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = InstanceStatus.STOPPED,
                            bootStage = BootStage.NONE,
                            progress = 1f,
                            stageMessage = "实例已就绪，可启动容器",
                            metadata = meta,
                            errorCode = null,
                            errorMessage = null,
                        )
                    }
                    OperationReceipt(cmd.operationId, accepted = true, message = "实例创建成功")
                },
                onFailure = { error ->
                    val code = (error as? ImageException)?.errorCode ?: EngineErrorCode.IMAGE_INVALID
                    val msg = error.message ?: "镜像校验或解包失败"
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = InstanceStatus.ERROR,
                            bootStage = BootStage.NONE,
                            progress = 0f,
                            stageMessage = "镜像导入失败",
                            errorCode = code,
                            errorMessage = msg,
                        )
                    }
                    OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = code)
                },
            )
        }
    }

    private suspend fun handleStart(cmd: InstanceCommand.Start): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            if (current.isActive) {
                return@withLock OperationReceipt(cmd.operationId, accepted = true, message = "容器已在运行或启动中")
            }

            val instanceDir = File(instancesRootDir, cmd.instanceId)
            val meta = readMetadata(instanceDir) ?: current.metadata
            if (meta == null) {
                val msg = "缺少实例元数据，为保护原有文件已拒绝启动"
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.INCOMPATIBLE,
                        errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                        errorMessage = msg,
                        stageMessage = msg,
                    )
                }
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = msg,
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }

            // R11 read-only pre-boot compatibility check before touching any files or starting processes.
            val caps = engine.capabilities()
            val incompatibleReason = checkCompatibility(meta, caps)
            if (incompatibleReason != null) {
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.INCOMPATIBLE,
                        bootStage = BootStage.NONE,
                        errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                        errorMessage = incompatibleReason,
                        stageMessage = "当前引擎暂不支持此实例的数据格式，原数据已保留",
                        metadata = meta,
                    )
                }
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = incompatibleReason,
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }

            val updatedMeta = meta.copy(
                displayWidth = cmd.displayWidth ?: meta.displayWidth,
                displayHeight = cmd.displayHeight ?: meta.displayHeight,
                dpi = cmd.dpi ?: meta.dpi,
                lastOperationPhase = "starting",
                wasRunningBeforeExit = true,
            )
            writeMetadata(instanceDir, updatedMeta)

            val id = InstanceId(cmd.instanceId)
            // Invalidate any previous run grants before launching the new run (R04 / R11).
            permissions.invalidateRunGrants(id)

            val runId = RunId("run-${runCounter.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}")
            engine.initialize()
            engine.create(updatedMeta.toEngineConfig())
            ensureEventCollector(id)

            updateState(cmd.instanceId) {
                it.copy(
                    status = InstanceStatus.BOOTING,
                    bootStage = BootStage.STARTING,
                    progress = 0.25f,
                    stageMessage = "正在启动容器引擎与 Android 13 系统服务…",
                    activeRunId = runId.value,
                    bootCompleted = false,
                    firstFrameRendered = false,
                    errorCode = null,
                    errorMessage = null,
                    metadata = updatedMeta,
                )
            }

            try {
                engine.start(id, runId)
                OperationReceipt(cmd.operationId, accepted = true, message = "已提交启动请求")
            } catch (e: Exception) {
                val msg = e.message ?: "容器启动失败"
                writeMetadata(instanceDir, updatedMeta.copy(lastOperationPhase = "error", wasRunningBeforeExit = false))
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.ERROR,
                        bootStage = BootStage.NONE,
                        stageMessage = "启动失败",
                        activeRunId = null,
                        errorCode = EngineErrorCode.START_FAILED,
                        errorMessage = msg,
                    )
                }
                OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = EngineErrorCode.START_FAILED)
            }
        }
    }

    private suspend fun handleStop(cmd: InstanceCommand.Stop): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            val id = InstanceId(cmd.instanceId)
            val runIdStr = current.activeRunId

            updateState(cmd.instanceId) {
                it.copy(
                    status = InstanceStatus.STOPPING,
                    stageMessage = "正在释放硬件共享并停止容器…",
                )
            }

            if (runIdStr != null) {
                hardwareBroker.revokeAll(runIdStr, StopReason.INSTANCE_STOPPING)
            }
            permissions.invalidateRunGrants(id)

            engine.stop(id, RunId(runIdStr ?: "none"))

            val instanceDir = File(instancesRootDir, cmd.instanceId)
            val meta = (current.metadata ?: readMetadata(instanceDir))?.copy(
                lastOperationPhase = "stopped",
                wasRunningBeforeExit = false,
            )
            if (meta != null && instanceDir.isDirectory) {
                writeMetadata(instanceDir, meta)
            }

            updateState(cmd.instanceId) {
                it.copy(
                    status = InstanceStatus.STOPPED,
                    bootStage = BootStage.NONE,
                    progress = 0f,
                    stageMessage = "已停止，实例数据已保留",
                    activeRunId = null,
                    bootCompleted = false,
                    firstFrameRendered = false,
                    errorCode = null,
                    errorMessage = null,
                    metadata = meta,
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "容器已停止")
        }
    }

    private suspend fun handleDelete(cmd: InstanceCommand.Delete): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            if (!cmd.confirmedByUser) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "删除实例需要用户二次确认",
                    errorCode = EngineErrorCode.DENIED,
                )
            }
            val current = stateFlowFor(cmd.instanceId).value
            if (current.isActive || current.status == InstanceStatus.STOPPING) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例尚未完全停止，请先停机后再删除",
                    errorCode = EngineErrorCode.BUSY,
                )
            }

            val id = InstanceId(cmd.instanceId)
            val instanceDir = File(instancesRootDir, cmd.instanceId)
            current.metadata?.let {
                if (instanceDir.isDirectory) {
                    writeMetadata(instanceDir, it.copy(pendingCleanup = true, lastOperationPhase = "deleting"))
                }
            }

            permissions.invalidateRunGrants(id)
            permissions.disableAllHardwareShares(id)

            try {
                engine.destroy(id)
                if (instanceDir.exists() && !instanceDir.deleteRecursively()) {
                    throw IllegalStateException("实例私有目录未能完全删除")
                }
                eventCollectors.remove(cmd.instanceId)?.cancel()
                states.remove(cmd.instanceId)
                publishAllStates()
                OperationReceipt(cmd.operationId, accepted = true, message = "实例已删除，外部原始镜像已保留")
            } catch (e: Exception) {
                val msg = e.message ?: "实例删除中断，已标记待清理"
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.ERROR,
                        errorCode = EngineErrorCode.DELETE_FAILED,
                        errorMessage = msg,
                        stageMessage = msg,
                    )
                }
                OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = EngineErrorCode.DELETE_FAILED)
            }
        }
    }

    private suspend fun handleMarkFirstFrame(cmd: InstanceCommand.MarkFirstFrame): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            if (current.activeRunId != cmd.runId) {
                return@withLock OperationReceipt(cmd.operationId, accepted = false, message = "忽略过期运行编号的首帧事件")
            }
            val instanceDir = File(instancesRootDir, cmd.instanceId)
            val meta = current.metadata?.copy(
                lastSuccessfulEngineCommit = engine.capabilities().engineCommit,
                lastOperationPhase = "running",
            )
            if (meta != null && instanceDir.isDirectory) {
                writeMetadata(instanceDir, meta)
            }
            updateState(cmd.instanceId) {
                it.copy(
                    firstFrameRendered = true,
                    bootStage = if (it.bootCompleted) BootStage.DESKTOP_READY else it.bootStage,
                    metadata = meta ?: it.metadata,
                )
            }
            OperationReceipt(cmd.operationId, accepted = true)
        }
    }

    private suspend fun handleUpdateHardwareShares(cmd: InstanceCommand.UpdateHardwareShares): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val previous = permissions.hardwareSharePolicy(id)
            permissions.updateHardwareSharePolicy(id, cmd.policy)
            val runId = stateFlowFor(cmd.instanceId).value.activeRunId
            if (runId != null && previous.activeChannels().any { it !in cmd.policy.activeChannels() }) {
                hardwareBroker.revokeAll(runId, StopReason.USER_DISABLED)
            }
            updateState(cmd.instanceId) { it.copy(hardwareShares = cmd.policy) }
            OperationReceipt(cmd.operationId, accepted = true)
        }
    }

    private suspend fun handleRevokeAllHardwareShares(cmd: InstanceCommand.RevokeAllHardwareShares): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            permissions.disableAllHardwareShares(id)
            stateFlowFor(cmd.instanceId).value.activeRunId?.let { runId ->
                hardwareBroker.revokeAll(runId, StopReason.USER_DISABLED)
            }
            updateState(cmd.instanceId) { it.copy(hardwareShares = HardwareSharePolicy()) }
            OperationReceipt(cmd.operationId, accepted = true, message = "已停止全部真机硬件共享")
        }
    }

    private suspend fun handleSetRoot(cmd: InstanceCommand.SetContainerRootEnabled): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            permissions.setContainerRootEnabled(id, cmd.enabled)
            updateState(cmd.instanceId) { it.copy(containerRootEnabled = cmd.enabled) }
            OperationReceipt(cmd.operationId, accepted = true)
        }
    }

    private fun ensureEventCollector(id: InstanceId) {
        eventCollectors.computeIfAbsent(id.value) {
            scope.launch {
                engine.observe(id).collect { event ->
                    onEngineEvent(event)
                }
            }
        }
    }

    private suspend fun onEngineEvent(event: EngineEvent) {
        val instanceId = event.instanceId.value
        val current = stateFlowFor(instanceId).value
        if (current.activeRunId == null || current.activeRunId != event.runId.value) {
            return
        }

        when (event.stage) {
            EngineStage.PREPARING -> updateState(instanceId) {
                it.copy(
                    status = InstanceStatus.BOOTING,
                    bootStage = BootStage.UNPACKING,
                    progress = 0.45f,
                    stageMessage = event.message.ifBlank { "正在解包并准备容器根文件系统…" },
                )
            }

            EngineStage.BOOTING -> updateState(instanceId) {
                it.copy(
                    status = InstanceStatus.BOOTING,
                    bootStage = BootStage.STARTING,
                    progress = 0.7f,
                    stageMessage = event.message.ifBlank { "正在启动 Android 13 init 与系统服务…" },
                )
            }

            EngineStage.READY -> {
                val instanceDir = File(instancesRootDir, instanceId)
                val meta = current.metadata?.copy(
                    lastSuccessfulEngineCommit = engine.capabilities().engineCommit,
                    lastOperationPhase = "running",
                    wasRunningBeforeExit = true,
                )
                if (meta != null && instanceDir.isDirectory) {
                    writeMetadata(instanceDir, meta)
                }
                updateState(instanceId) {
                    it.copy(
                        status = InstanceStatus.RUNNING,
                        bootStage = BootStage.DESKTOP_READY,
                        progress = 1f,
                        bootCompleted = true,
                        stageMessage = event.message.ifBlank { "桌面就绪" },
                        metadata = meta ?: it.metadata,
                    )
                }
            }

            EngineStage.PAUSED -> updateState(instanceId) {
                it.copy(status = InstanceStatus.PAUSED, stageMessage = "已暂停")
            }

            EngineStage.STOPPED -> {
                hardwareBroker.revokeAll(event.runId.value, StopReason.INSTANCE_STOPPING)
                permissions.invalidateRunGrants(event.instanceId)
                val instanceDir = File(instancesRootDir, instanceId)
                current.metadata?.let { meta ->
                    if (instanceDir.isDirectory) {
                        writeMetadata(instanceDir, meta.copy(lastOperationPhase = "stopped", wasRunningBeforeExit = false))
                    }
                }
                updateState(instanceId) {
                    it.copy(
                        status = InstanceStatus.STOPPED,
                        bootStage = BootStage.NONE,
                        activeRunId = null,
                        bootCompleted = false,
                        firstFrameRendered = false,
                        stageMessage = "已停止",
                    )
                }
            }

            EngineStage.FAILED -> {
                hardwareBroker.revokeAll(event.runId.value, StopReason.ERROR)
                permissions.invalidateRunGrants(event.instanceId)
                val instanceDir = File(instancesRootDir, instanceId)
                current.metadata?.let { meta ->
                    if (instanceDir.isDirectory) {
                        writeMetadata(instanceDir, meta.copy(lastOperationPhase = "error", wasRunningBeforeExit = false))
                    }
                }
                updateState(instanceId) {
                    it.copy(
                        status = InstanceStatus.ERROR,
                        bootStage = BootStage.NONE,
                        activeRunId = null,
                        bootCompleted = false,
                        firstFrameRendered = false,
                        errorCode = event.errorCode ?: EngineErrorCode.PROCESS_EXITED,
                        errorMessage = event.message.ifBlank { "容器运行异常退出" },
                        stageMessage = "启动或运行失败",
                    )
                }
            }

            EngineStage.IDLE, EngineStage.STOPPING -> Unit
        }
    }

    private fun checkCompatibility(meta: InstanceMetadata, caps: EngineCapabilities): String? {
        if (meta.instanceFormatVersion !in caps.supportedInstanceFormats) {
            return "当前引擎仅支持实例格式 ${caps.supportedInstanceFormats.first}..${caps.supportedInstanceFormats.last}，" +
                "该实例格式版本为 ${meta.instanceFormatVersion}，原数据已保留且未修改。"
        }
        val missingCaps = meta.requiredCapabilities - caps.requiredCapabilities
        if (missingCaps.isNotEmpty()) {
            return "当前引擎缺少所需能力：${missingCaps.joinToString()}，原数据已保留。"
        }
        if (meta.renderer !in caps.supportedRenderers) {
            return "当前引擎不支持实例配置的渲染模式 ${meta.renderer}，请切换渲染模式或兼容版本。"
        }
        return null
    }

    private fun lockFor(instanceId: String): Mutex =
        locks.computeIfAbsent(instanceId) { Mutex() }

    private fun stateFlowFor(instanceId: String): MutableStateFlow<InstanceState> =
        states.computeIfAbsent(instanceId) { MutableStateFlow(InstanceState(instanceId = instanceId)) }

    private fun updateState(instanceId: String, transform: (InstanceState) -> InstanceState) {
        val flow = stateFlowFor(instanceId)
        flow.value = transform(flow.value)
        publishAllStates()
    }

    private fun publishAllStates() {
        allStatesFlow.value = states.values
            .map { it.value }
            .sortedByDescending { it.metadata?.createdAtMs ?: 0L }
    }

    private fun metadataFile(instanceDir: File): File = File(instanceDir, METADATA_FILENAME)

    private fun readMetadata(instanceDir: File): InstanceMetadata? {
        val file = metadataFile(instanceDir)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(InstanceMetadata.serializer(), file.readText())
        }.getOrNull()
    }

    private fun writeMetadata(instanceDir: File, meta: InstanceMetadata) {
        instanceDir.mkdirs()
        val tmp = File(instanceDir, "$METADATA_FILENAME.tmp")
        tmp.writeText(json.encodeToString(meta))
        val target = metadataFile(instanceDir)
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun InstanceMetadata.toEngineConfig(): InstanceConfig = InstanceConfig(
        instanceId = InstanceId(instanceId),
        instanceDirPath = storagePath,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        dpi = dpi,
        refreshHz = refreshHz,
        ramMb = ramMb,
        renderer = renderer,
    )

    companion object {
        const val METADATA_FILENAME = "opendroid-instance.json"
    }
}
