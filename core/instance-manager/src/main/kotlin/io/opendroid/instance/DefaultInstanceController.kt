package io.opendroid.instance

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.EngineStage
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.InstanceConfig
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.image.HostImageEnvironment
import io.opendroid.image.ImageCheckResult
import io.opendroid.image.ImageException
import io.opendroid.image.ImageManager
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantRecord
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
        encodeDefaults = true
    }

    private val admissionLock = Mutex()
    private val startingInstances = mutableSetOf<String>()
    private val importInProgress = AtomicBoolean(false)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val states = ConcurrentHashMap<String, MutableStateFlow<InstanceState>>()
    private val eventCollectors = ConcurrentHashMap<String, Job>()
    private val inFlightInstallRuns = ConcurrentHashMap<String, String>()
    private val controllerLocationSessions = ConcurrentHashMap<String, String>()
    private val bootStartMonotonicNs = ConcurrentHashMap<String, Long>()
    private val runCounter = AtomicLong(0L)
    private val allStatesFlow = MutableStateFlow<List<InstanceState>>(emptyList())

    private val recentReceipts: MutableMap<String, OperationReceipt> = Collections.synchronizedMap(
        object : LinkedHashMap<String, OperationReceipt>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OperationReceipt>): Boolean =
                size > MAX_RECENT_RECEIPTS
        },
    )

    override fun engineCapabilities(): EngineCapabilities = engine.capabilities()

    override fun observe(instanceId: String): StateFlow<InstanceState> =
        stateFlowFor(instanceId).asStateFlow()

    override fun observeAll(): StateFlow<List<InstanceState>> = allStatesFlow.asStateFlow()

    override suspend fun inspectImage(vromFile: File): ImageCheckResult =
        imageManager.inspect(vromFile, hostEnvironmentProvider())

    override suspend fun loadExistingInstances() {
        instancesRootDir.mkdirs()

        // Clean up any abandoned staging directories or trash items from interrupted operations.
        cleanupLeftoverArtifacts()

        val dirs = instancesRootDir.listFiles { f ->
            !Files.isSymbolicLink(f.toPath()) && f.isDirectory && !f.name.startsWith(".")
        }.orEmpty()

        for (dir in dirs) {
            if (!isValidInstanceId(dir.name)) continue
            val meta = readMetadata(dir)
            if (meta == null) {
                // Keep directory untouched and mark incompatible rather than silently deleting unknown user data.
                stateFlowFor(dir.name).value = InstanceState(
                    instanceId = dir.name,
                    status = InstanceStatus.INCOMPATIBLE,
                    stageMessage = "实例元数据缺失或已损坏，原目录已保留",
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                    errorMessage = "无法读取 ${METADATA_FILENAME}，已拒绝自动清除。",
                )
                continue
            }
            if (meta.pendingCleanup) {
                moveToTrashAndDelete(dir)
                continue
            }
            val id = InstanceId(dir.name)
            val normalizedMeta = meta.copy(
                instanceId = dir.name,
                storagePath = dir.absolutePath,
            )
            permissions.setContainerRootEnabled(id, normalizedMeta.containerRootEnabled)

            val initialStatus = if (normalizedMeta.wasRunningBeforeExit) {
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
                instanceId = dir.name,
                status = initialStatus,
                bootStage = BootStage.NONE,
                stageMessage = stageMessage,
                metadata = normalizedMeta,
                hardwareShares = permissions.hardwareSharePolicy(id),
                containerRootEnabled = normalizedMeta.containerRootEnabled,
                containerRootPendingRestart = false,
                environmentProfile = normalizedMeta.environmentProfile,
                environmentProfilePendingRestart = false,
                activeRootGrants = emptyList(),
            )
            stateFlowFor(dir.name).value = state
            engine.create(normalizedMeta.toEngineConfig(dir))
        }
        publishAllStates()
    }

    override suspend fun submit(command: InstanceCommand): OperationReceipt {
        if (!isValidInstanceId(command.instanceId)) {
            return OperationReceipt(
                operationId = command.operationId,
                accepted = false,
                message = "非法的实例标识：${command.instanceId}",
                errorCode = EngineErrorCode.DENIED,
            )
        }
        recentReceipts[command.operationId]?.let { return it }

        val receipt = when (command) {
            is InstanceCommand.ImportAndCreate -> handleImportAndCreate(command)
            is InstanceCommand.Start -> handleStart(command)
            is InstanceCommand.Stop -> handleStop(command)
            is InstanceCommand.Delete -> handleDelete(command)
            is InstanceCommand.MarkFirstFrame -> handleMarkFirstFrame(command)
            is InstanceCommand.InstallApk -> handleInstallApk(command)
            is InstanceCommand.RefreshApps -> handleRefreshApps(command)
            is InstanceCommand.LaunchApp -> handleLaunchApp(command)
            is InstanceCommand.UpdateHardwareShares -> handleUpdateHardwareShares(command)
            is InstanceCommand.RevokeAllHardwareShares -> handleRevokeAllHardwareShares(command)
            is InstanceCommand.PauseHardwareForBackground -> handlePauseHardwareForBackground(command)
            is InstanceCommand.ResumeHardwareAfterForeground -> handleResumeHardwareAfterForeground(command)
            is InstanceCommand.SetContainerRootEnabled -> handleSetRoot(command)
            is InstanceCommand.UpdateEnvironmentProfile -> handleUpdateEnvironmentProfile(command)
            is InstanceCommand.GrantRootAccess -> handleGrantRoot(command)
            is InstanceCommand.RevokeRootGrant -> handleRevokeRootGrant(command)
        }
        recentReceipts[command.operationId] = receipt
        return receipt
    }

    override fun sendTouch(
        instanceId: String,
        action: TouchAction,
        actionIndex: Int,
        contacts: List<TouchContact>,
    ) {
        if (!isValidInstanceId(instanceId)) return
        engine.sendTouch(InstanceId(instanceId), action, actionIndex, contacts)
    }

    override suspend fun pressKey(instanceId: String, keyCode: Int) {
        if (!isValidInstanceId(instanceId)) return
        engine.pressKey(InstanceId(instanceId), keyCode)
    }

    override fun sendKey(instanceId: String, keyCode: Int, down: Boolean) {
        if (!isValidInstanceId(instanceId)) return
        engine.sendKey(InstanceId(instanceId), keyCode, down)
    }

    override fun sendText(instanceId: String, text: String) {
        if (!isValidInstanceId(instanceId)) return
        engine.sendText(InstanceId(instanceId), text)
    }

    override suspend fun execInGuest(
        instanceId: String,
        argv: List<String>,
        timeoutMs: Long,
    ): EngineExecResult {
        if (!isValidInstanceId(instanceId)) {
            return EngineExecResult(exitCode = -1, output = "", error = "非法实例标识")
        }
        return engine.exec(InstanceId(instanceId), argv, timeoutMs)
    }

    override suspend fun estimateInstanceSizeBytes(instanceId: String): Long = withContext(Dispatchers.IO) {
        if (!isValidInstanceId(instanceId)) return@withContext 0L
        val dir = resolveInstanceDir(instanceId)
        val rootPath = dir.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return@withContext 0L
        var total = 0L
        runCatching {
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) {
                            total += attrs.size()
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        }
        total
    }

    override fun buildSanitizedReport(
        hostInfo: SanitizedDiagnosticHostInfo,
        instanceId: String?,
    ): SanitizedDiagnosticReport {
        val caps = engine.capabilities()
        val state = instanceId?.takeIf(::isValidInstanceId)?.let { states[it]?.value }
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
            anonymousRunId = state?.activeRunId?.let(::anonymizeRunId),
            errorCode = state?.errorCode,
            bootCount = meta?.bootCount,
            desktopReadyDurationMs = state?.bootTimings?.desktopReadyDurationMs,
            activeHardwareShareCount = state?.hardwareShares?.activeChannels()?.size ?: 0,
            maxHardwareReleaseMs = maxRel,
            staleHardwareDroppedCount = staleDroppedTotal,
            containerRootEnabled = state?.containerRootEnabled ?: false,
        )
    }

    override suspend fun rawDebugDiagnostics(instanceId: String): String {
        if (!isValidInstanceId(instanceId)) return ""
        return engine.rawDebugDiagnostics(InstanceId(instanceId))
    }

    override fun hardwareMetricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> =
        hardwareBroker.metricsSnapshot()

    override fun displayBufferPath(instanceId: String): String? {
        if (!isValidInstanceId(instanceId)) return null
        return engine.displayBufferPath(InstanceId(instanceId))
    }

    private suspend fun handleImportAndCreate(cmd: InstanceCommand.ImportAndCreate): OperationReceipt {
        if (!importInProgress.compareAndSet(false, true)) {
            return OperationReceipt(
                operationId = cmd.operationId,
                accepted = false,
                message = "已有镜像正在导入，请等待完成后再试",
                errorCode = EngineErrorCode.BUSY,
            )
        }
        try {
            return lockFor(cmd.instanceId).withLock {
                val flow = stateFlowFor(cmd.instanceId)
                if (flow.value.status == InstanceStatus.VALIDATING || flow.value.status == InstanceStatus.UNPACKING) {
                    return@withLock OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "正在导入镜像中",
                        errorCode = EngineErrorCode.BUSY,
                    )
                }

                val vromFile = File(cmd.vromPath)
                val targetDir = resolveInstanceDir(cmd.instanceId)
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.VALIDATING,
                        bootStage = BootStage.VALIDATING,
                        progress = 0.05f,
                        stageMessage = "正在校验本地镜像与设备兼容性…",
                        lastFailedStage = null,
                        errorCode = null,
                        errorMessage = null,
                    )
                }

                var createdMeta: InstanceMetadata? = null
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
                    beforeCommit = { stagingDir, inspection ->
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
                            containerRootEnabled = false,
                            bootCount = 0,
                        )
                        writeMetadata(stagingDir, meta)
                        createdMeta = meta
                    },
                )

                unpackResult.fold(
                    onSuccess = {
                        val meta = createdMeta ?: readMetadata(targetDir)
                            ?: throw IllegalStateException("实例元数据未能提交")
                        engine.create(meta.toEngineConfig(targetDir))
                        updateState(cmd.instanceId) {
                            it.copy(
                                status = InstanceStatus.STOPPED,
                                bootStage = BootStage.NONE,
                                progress = 1f,
                                stageMessage = "实例已就绪，可启动容器",
                                metadata = meta,
                                lastFailedStage = null,
                                errorCode = null,
                                errorMessage = null,
                            )
                        }
                        OperationReceipt(cmd.operationId, accepted = true, message = "实例创建成功")
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        val code = (error as? ImageException)?.errorCode ?: EngineErrorCode.IMAGE_INVALID
                        val msg = error.message ?: "镜像校验或解包失败"
                        val failedStage = flow.value.bootStage.takeIf { it != BootStage.NONE } ?: BootStage.VALIDATING
                        updateState(cmd.instanceId) {
                            it.copy(
                                status = InstanceStatus.ERROR,
                                bootStage = BootStage.NONE,
                                progress = 0f,
                                stageMessage = "镜像导入失败",
                                lastFailedStage = failedStage,
                                errorCode = code,
                                errorMessage = msg,
                            )
                        }
                        OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = code)
                    },
                )
            }
        } finally {
            importInProgress.set(false)
        }
    }

    private suspend fun handleStart(cmd: InstanceCommand.Start): OperationReceipt {
        // Single-instance admission guard (dev preview runs at most one active container at a time).
        val conflictId = admissionLock.withLock {
            val active = states.entries.firstOrNull { (id, flow) ->
                id != cmd.instanceId && (flow.value.isActive || flow.value.status == InstanceStatus.STOPPING)
            }?.key
            val starting = startingInstances.firstOrNull { it != cmd.instanceId }
            val conflict = active ?: starting
            if (conflict == null) {
                startingInstances.add(cmd.instanceId)
            }
            conflict
        }
        if (conflictId != null) {
            return OperationReceipt(
                operationId = cmd.operationId,
                accepted = false,
                message = "已有其他实例（$conflictId）正在运行或停止中，首版仅支持单实例运行",
                errorCode = EngineErrorCode.BUSY,
            )
        }

        try {
            return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            if (current.isActive) {
                return@withLock OperationReceipt(cmd.operationId, accepted = true, message = "容器已在运行或启动中")
            }
            if (current.status == InstanceStatus.STOPPING) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "容器仍在停止中，请先确认停止完成",
                    errorCode = EngineErrorCode.BUSY,
                )
            }

            val instanceDir = resolveInstanceDir(cmd.instanceId)
            // Always read metadata from disk; never fall back to stale in-memory metadata if disk is missing/corrupt.
            val meta = readMetadata(instanceDir)
            if (meta == null) {
                val msg = "缺少或损坏实例元数据（$METADATA_FILENAME），为保护原有文件已拒绝启动"
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.INCOMPATIBLE,
                        bootStage = BootStage.NONE,
                        lastFailedStage = BootStage.VALIDATING,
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

            // R11 read-only pre-boot compatibility & provisioned-data integrity checks before any writes or launch.
            val caps = engine.capabilities()
            val incompatibleReason = checkCompatibility(meta, caps)
                ?: checkProvisionedIntegrity(instanceDir)
            if (incompatibleReason != null) {
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.INCOMPATIBLE,
                        bootStage = BootStage.NONE,
                        lastFailedStage = BootStage.VALIDATING,
                        errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                        errorMessage = incompatibleReason,
                        stageMessage = "当前引擎暂不支持此实例或数据校验不匹配，原数据已保留",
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

            val now = System.currentTimeMillis()
            val updatedMeta = meta.copy(
                instanceId = cmd.instanceId,
                storagePath = instanceDir.absolutePath,
                displayWidth = cmd.displayWidth ?: meta.displayWidth,
                displayHeight = cmd.displayHeight ?: meta.displayHeight,
                dpi = cmd.dpi ?: meta.dpi,
                bootCount = meta.bootCount + 1,
                lastOperationPhase = "starting",
                wasRunningBeforeExit = true,
            )
            writeMetadata(instanceDir, updatedMeta)

            val id = InstanceId(cmd.instanceId)
            // Invalidate any previous run grants, clear background pause, and apply persisted root toggle on fresh start.
            permissions.invalidateRunGrants(id)
            permissions.setHardwarePausedForBackground(id, false)
            permissions.setContainerRootEnabled(id, updatedMeta.containerRootEnabled)
            controllerLocationSessions.remove(cmd.instanceId)
            bootStartMonotonicNs[cmd.instanceId] = System.nanoTime()

            val runId = RunId("run-${runCounter.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}")
            updateState(cmd.instanceId) {
                it.copy(
                    status = InstanceStatus.BOOTING,
                    bootStage = BootStage.STARTING,
                    progress = 0.25f,
                    stageMessage = "正在启动容器引擎与 Android 13 系统服务…",
                    activeRunId = runId.value,
                    bootCompleted = false,
                    firstFrameRendered = false,
                    bootTimings = BootTimings(startedAtMs = now),
                    lastFailedStage = null,
                    errorCode = null,
                    errorMessage = null,
                    metadata = updatedMeta,
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    containerRootEnabled = updatedMeta.containerRootEnabled,
                    containerRootPendingRestart = false,
                    environmentProfile = updatedMeta.environmentProfile,
                    environmentProfilePendingRestart = false,
                    activeRootGrants = emptyList(),
                    installedApps = emptyList(),
                )
            }

            try {
                engine.initialize()
                engine.create(updatedMeta.toEngineConfig(instanceDir))
                ensureEventCollector(id)
                engine.start(id, runId)
                OperationReceipt(cmd.operationId, accepted = true, message = "已提交启动请求")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: "容器启动失败"
                writeMetadata(
                    instanceDir,
                    updatedMeta.copy(lastOperationPhase = "error", wasRunningBeforeExit = false),
                )
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.ERROR,
                        bootStage = BootStage.NONE,
                        stageMessage = "启动失败",
                        activeRunId = null,
                        bootCompleted = false,
                        firstFrameRendered = false,
                        lastFailedStage = BootStage.STARTING,
                        errorCode = EngineErrorCode.START_FAILED,
                        errorMessage = msg,
                    )
                }
                OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = EngineErrorCode.START_FAILED)
            }
        }
        } finally {
            admissionLock.withLock { startingInstances.remove(cmd.instanceId) }
        }
    }

    private suspend fun handleStop(cmd: InstanceCommand.Stop): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            val needsStop = current.isActive ||
                current.status == InstanceStatus.STOPPING ||
                current.status == InstanceStatus.INTERRUPTED ||
                current.activeRunId != null
            if (!needsStop) {
                return@withLock OperationReceipt(cmd.operationId, accepted = true, message = "容器已处于停止状态")
            }

            val id = InstanceId(cmd.instanceId)
            val runIdStr = current.activeRunId

            updateState(cmd.instanceId) {
                it.copy(
                    status = InstanceStatus.STOPPING,
                    stageMessage = "正在释放硬件共享并停止容器…",
                )
            }

            permissions.setHardwarePausedForBackground(id, false)
            controllerLocationSessions.remove(cmd.instanceId)
            if (runIdStr != null) {
                hardwareBroker.revokeAll(runIdStr, StopReason.INSTANCE_STOPPING)
            }
            permissions.invalidateRunGrants(id)

            try {
                engine.stop(id, RunId(runIdStr ?: "none"))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: "未能确认容器完全停止，已阻止后续破坏性操作，请重试停止"
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.STOPPING,
                        stageMessage = "停止未确认完成，请重试停止",
                        errorCode = EngineErrorCode.STOP_FAILED,
                        errorMessage = msg,
                        activeRootGrants = emptyList(),
                    )
                }
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = msg,
                    errorCode = EngineErrorCode.STOP_FAILED,
                )
            }

            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val meta = (readMetadata(instanceDir) ?: current.metadata)?.copy(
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
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                    containerRootPendingRestart = false,
                    environmentProfilePendingRestart = false,
                    activeRootGrants = emptyList(),
                    installedApps = emptyList(),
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
            if (current.isActive || current.status == InstanceStatus.STOPPING || current.activeRunId != null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例尚未完全停止，请先停机后再删除",
                    errorCode = EngineErrorCode.BUSY,
                )
            }
            if (inFlightInstallRuns.containsKey(cmd.instanceId)) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "正在安装 APK，请等待完成后再删除实例",
                    errorCode = EngineErrorCode.BUSY,
                )
            }
            if (current.status == InstanceStatus.INTERRUPTED) {
                // Reconcile interrupted instance with engine before deleting files on disk.
                try {
                    engine.stop(InstanceId(cmd.instanceId), RunId("interrupted-reconcile"))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    return@withLock OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "无法确认中断实例进程已全部退出，请先点击停止再删除：${e.message}",
                        errorCode = EngineErrorCode.STOP_FAILED,
                    )
                }
            }

            val id = InstanceId(cmd.instanceId)
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val diskMeta = readMetadata(instanceDir) ?: current.metadata
            if (diskMeta != null && instanceDir.isDirectory) {
                writeMetadata(instanceDir, diskMeta.copy(pendingCleanup = true, lastOperationPhase = "deleting"))
            }

            permissions.invalidateRunGrants(id)
            permissions.disableAllHardwareShares(id)

            try {
                engine.destroy(id)
                if (Files.exists(instanceDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    moveToTrashAndDelete(instanceDir)
                }
                if (Files.exists(instanceDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw IllegalStateException("实例私有目录未能完全删除")
                }
                eventCollectors.remove(cmd.instanceId)?.cancel()
                states.remove(cmd.instanceId)
                publishAllStates()
                OperationReceipt(cmd.operationId, accepted = true, message = "实例已删除，外部原始镜像已保留")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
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
            if (current.status == InstanceStatus.STOPPING || current.activeRunId != cmd.runId) {
                return@withLock OperationReceipt(cmd.operationId, accepted = false, message = "忽略过期或停机中的首帧事件")
            }
            val now = System.currentTimeMillis()
            val monotonicElapsedMs = bootStartMonotonicNs[cmd.instanceId]?.let { startNs ->
                ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            }
            val updatedTimings = current.bootTimings.copy(
                firstFrameAtMs = current.bootTimings.firstFrameAtMs ?: now,
                desktopReadyDurationMs = if (current.bootCompleted) {
                    current.bootTimings.desktopReadyDurationMs ?: monotonicElapsedMs
                } else {
                    current.bootTimings.desktopReadyDurationMs
                },
            )
            val promoteReady = current.bootCompleted
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val meta = if (promoteReady) {
                current.metadata?.copy(
                    lastSuccessfulEngineCommit = engine.capabilities().engineCommit,
                    lastOperationPhase = "running",
                    wasRunningBeforeExit = true,
                )?.also {
                    if (instanceDir.isDirectory) writeMetadata(instanceDir, it)
                }
            } else {
                current.metadata
            }
            updateState(cmd.instanceId) {
                it.copy(
                    status = if (promoteReady) InstanceStatus.RUNNING else it.status,
                    bootStage = if (promoteReady) BootStage.DESKTOP_READY else it.bootStage,
                    progress = if (promoteReady) 1f else it.progress.coerceAtLeast(0.85f),
                    firstFrameRendered = true,
                    bootTimings = updatedTimings,
                    stageMessage = if (promoteReady) "桌面就绪" else it.stageMessage,
                    metadata = meta ?: it.metadata,
                )
            }
            OperationReceipt(cmd.operationId, accepted = true)
        }
    }

    private suspend fun handleInstallApk(cmd: InstanceCommand.InstallApk): OperationReceipt {
        val capturedRunId = lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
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

            // Re-validate run identity under instance lock so a concurrent Stop/Restart invalidates obsolete install results.
            val stillSameRun = lockFor(cmd.instanceId).withLock {
                val nowState = stateFlowFor(cmd.instanceId).value
                nowState.isActive && nowState.activeRunId == capturedRunId
            }
            if (!stillSameRun) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "容器在安装期间已停止或重启，本次安装结果已作废",
                    errorCode = EngineErrorCode.STALE_SESSION,
                )
            }
            if (!result.success) {
                return OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = result.message.ifBlank { "容器系统未能完成 APK 安装" },
                    errorCode = EngineErrorCode.INSTALL_FAILED,
                )
            }
            val apps = runCatching { engine.listApps(id) }.getOrNull()
            if (apps != null) {
                lockFor(cmd.instanceId).withLock {
                    val nowState = stateFlowFor(cmd.instanceId).value
                    if (nowState.isActive && nowState.activeRunId == capturedRunId) {
                        updateState(cmd.instanceId) { it.copy(installedApps = apps) }
                    }
                }
            }
            val pkgHint = result.packageName?.let { "（$it）" }.orEmpty()
            return OperationReceipt(cmd.operationId, accepted = true, message = "APK 安装成功$pkgHint")
        } finally {
            inFlightInstallRuns.remove(cmd.instanceId, capturedRunId)
        }
    }

    private suspend fun handleRefreshApps(cmd: InstanceCommand.RefreshApps): OperationReceipt {
        val current = stateFlowFor(cmd.instanceId).value
        if (!current.isActive || !current.bootCompleted) {
            return OperationReceipt(cmd.operationId, accepted = false, message = "容器尚未启动完成", errorCode = EngineErrorCode.BUSY)
        }
        val apps = try {
            engine.listApps(InstanceId(cmd.instanceId))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return OperationReceipt(cmd.operationId, accepted = false, message = "读取容器应用列表失败：${e.message}")
        }
        lockFor(cmd.instanceId).withLock {
            if (stateFlowFor(cmd.instanceId).value.isActive) {
                updateState(cmd.instanceId) { it.copy(installedApps = apps) }
            }
        }
        return OperationReceipt(cmd.operationId, accepted = true, message = "已发现 ${apps.size} 个第三方应用")
    }

    private suspend fun handleLaunchApp(cmd: InstanceCommand.LaunchApp): OperationReceipt {
        val current = stateFlowFor(cmd.instanceId).value
        if (!current.isActive || !current.bootCompleted) {
            return OperationReceipt(cmd.operationId, accepted = false, message = "容器尚未启动完成", errorCode = EngineErrorCode.BUSY)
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

    private suspend fun handleUpdateHardwareShares(cmd: InstanceCommand.UpdateHardwareShares): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val previous = permissions.hardwareSharePolicy(id)
            permissions.updateHardwareSharePolicy(id, cmd.policy)
            val state = stateFlowFor(cmd.instanceId).value
            val runId = state.activeRunId
            val messages = mutableListOf<String>()

            if (runId != null) {
                val removed = previous.activeChannels() - cmd.policy.activeChannels()
                for (ch in removed) {
                    if (ch == BridgeChannel.LOCATION) {
                        controllerLocationSessions.remove(cmd.instanceId)?.let { sid ->
                            hardwareBroker.close(sid, StopReason.USER_DISABLED)
                        }
                    }
                    hardwareBroker.revokeChannel(runId, ch, StopReason.USER_DISABLED)
                }

                // Separate host share permission from guest acquisition:
                // - Motion/Camera/Audio sessions are owned by guest bridge clients so host toggles never steal Camera's slot.
                // - Location uses proactive host->guest injection, so the controller explicitly tracks its own sessionId.
                if (cmd.policy.location &&
                    !previous.location &&
                    state.isActive &&
                    state.bootCompleted &&
                    !permissions.isHardwarePausedForBackground(id)
                ) {
                    ensureControllerLocationSessionLocked(cmd.instanceId, runId)?.let { errMsg ->
                        permissions.updateHardwareSharePolicy(id, permissions.hardwareSharePolicy(id).copy(location = false))
                        messages.add(errMsg)
                    }
                }
            }

            val finalPolicy = permissions.hardwareSharePolicy(id)
            if (finalPolicy.activeChannels().isEmpty()) {
                permissions.setHardwarePausedForBackground(id, false)
            }
            updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = finalPolicy,
                    hardwarePausedForBackground = permissions.isHardwarePausedForBackground(id),
                    hardwarePausedNotice = if (permissions.isHardwarePausedForBackground(id)) it.hardwarePausedNotice else null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            if (messages.isEmpty()) {
                OperationReceipt(cmd.operationId, accepted = true)
            } else {
                OperationReceipt(cmd.operationId, accepted = false, message = messages.joinToString("；"))
            }
        }
    }

    private suspend fun handleRevokeAllHardwareShares(cmd: InstanceCommand.RevokeAllHardwareShares): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            permissions.disableAllHardwareShares(id)
            controllerLocationSessions.remove(cmd.instanceId)
            stateFlowFor(cmd.instanceId).value.activeRunId?.let { runId ->
                hardwareBroker.revokeAll(runId, StopReason.USER_DISABLED)
            }
            updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = HardwareSharePolicy(),
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已停止全部真机硬件共享")
        }
    }

    private suspend fun handlePauseHardwareForBackground(cmd: InstanceCommand.PauseHardwareForBackground): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val state = stateFlowFor(cmd.instanceId).value
            val runId = state.activeRunId ?: return@withLock OperationReceipt(cmd.operationId, accepted = true)
            val activeChannels = state.hardwareShares.activeChannels()
            if (activeChannels.isEmpty()) {
                return@withLock OperationReceipt(cmd.operationId, accepted = true)
            }
            // Authoritatively block all broker opens BEFORE revoking existing sessions so no channel can reopen in background.
            permissions.setHardwarePausedForBackground(id, true)
            controllerLocationSessions.remove(cmd.instanceId)
            hardwareBroker.revokeAll(runId, StopReason.BACKGROUNDED)
            updateState(cmd.instanceId) {
                it.copy(
                    hardwarePausedForBackground = true,
                    hardwarePausedNotice = "切回后台已暂停真机硬件采集并释放设备，回到前台后请手动恢复或保持关闭。",
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已暂停后台硬件采集")
        }
    }

    private suspend fun handleResumeHardwareAfterForeground(cmd: InstanceCommand.ResumeHardwareAfterForeground): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val state = stateFlowFor(cmd.instanceId).value
            val runId = state.activeRunId
            permissions.setHardwarePausedForBackground(id, false)
            val policy = permissions.hardwareSharePolicy(id)
            val failures = mutableListOf<String>()
            if (runId != null && state.isActive && state.bootCompleted && policy.location) {
                ensureControllerLocationSessionLocked(cmd.instanceId, runId)?.let { errMsg ->
                    permissions.updateHardwareSharePolicy(id, permissions.hardwareSharePolicy(id).copy(location = false))
                    failures.add(errMsg)
                }
            }
            updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = permissions.hardwareSharePolicy(id),
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            if (failures.isEmpty()) {
                OperationReceipt(cmd.operationId, accepted = true, message = "已恢复真机硬件共享")
            } else {
                OperationReceipt(cmd.operationId, accepted = false, message = failures.joinToString("；"))
            }
        }
    }

    private suspend fun ensureControllerLocationSessionLocked(instanceId: String, runId: String): String? {
        if (controllerLocationSessions.containsKey(instanceId)) return null
        return when (val res = hardwareBroker.open(OpenRequest(InstanceId(instanceId), RunId(runId), BridgeChannel.LOCATION))) {
            is OpenResult.Granted -> {
                controllerLocationSessions[instanceId] = res.sessionId
                null
            }

            is OpenResult.Rejected -> res.message
        }
    }

    private suspend fun handleSetRoot(cmd: InstanceCommand.SetContainerRootEnabled): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val current = stateFlowFor(cmd.instanceId).value
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val diskMeta = readMetadata(instanceDir)
            if (diskMeta == null || checkCompatibility(diskMeta, engine.capabilities()) != null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例元数据缺失或格式不兼容，已拒绝修改配置并保留原文件",
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }
            val updatedMeta = diskMeta.copy(containerRootEnabled = cmd.enabled)
            if (instanceDir.isDirectory) {
                writeMetadata(instanceDir, updatedMeta)
            }

            // R04: Enabling Root while running requires restarting the instance before grants take effect.
            // Disabling Root immediately revokes active grants.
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
            updateState(cmd.instanceId) {
                it.copy(
                    containerRootEnabled = cmd.enabled,
                    containerRootPendingRestart = pendingRestart,
                    activeRootGrants = permissions.activeRootGrants(id, activeRunId),
                    metadata = updatedMeta ?: it.metadata,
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
    }

    private suspend fun handleUpdateEnvironmentProfile(cmd: InstanceCommand.UpdateEnvironmentProfile): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val diskMeta = readMetadata(instanceDir)
            if (diskMeta == null || checkCompatibility(diskMeta, engine.capabilities()) != null) {
                return@withLock OperationReceipt(
                    cmd.operationId,
                    accepted = false,
                    message = "实例元数据缺失或格式不兼容，已拒绝修改设备环境配置",
                    errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                )
            }
            val updatedMeta = diskMeta.copy(environmentProfile = cmd.profile)
            if (instanceDir.isDirectory) {
                writeMetadata(instanceDir, updatedMeta)
            }
            val pendingRestart = current.isActive
            updateState(cmd.instanceId) {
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
    }

    private suspend fun handleGrantRoot(cmd: InstanceCommand.GrantRootAccess): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val current = stateFlowFor(cmd.instanceId).value
            val runIdStr = current.activeRunId
            if (!current.isActive || runIdStr == null) {
                return@withLock OperationReceipt(cmd.operationId, accepted = false, message = "容器未运行，无法授予本次运行 Root 权限", errorCode = EngineErrorCode.DENIED)
            }
            if (!permissions.isContainerRootEnabled(id) || current.containerRootPendingRestart) {
                return@withLock OperationReceipt(cmd.operationId, accepted = false, message = "请先开启容器内 Root 并重启实例", errorCode = EngineErrorCode.DENIED)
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
            updateState(cmd.instanceId) {
                it.copy(activeRootGrants = permissions.activeRootGrants(id, RunId(runIdStr)))
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已更新 ${cmd.packageName} 的容器内 Root 策略")
        }
    }

    private suspend fun handleRevokeRootGrant(cmd: InstanceCommand.RevokeRootGrant): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            permissions.revokeRootGrant(id, cmd.packageName, cmd.signatureSha256, cmd.containerUid)
            val activeRunId = stateFlowFor(cmd.instanceId).value.activeRunId?.let(::RunId)
            updateState(cmd.instanceId) {
                it.copy(activeRootGrants = permissions.activeRootGrants(id, activeRunId))
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已撤销 ${cmd.packageName} 的容器内 Root 授权")
        }
    }

    private fun ensureEventCollector(id: InstanceId) {
        eventCollectors.computeIfAbsent(id.value) {
            // UNDISPATCHED guarantees subscription is active before engine.start() emits synchronous events.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observe(id).collect { event ->
                    onEngineEvent(event)
                }
            }
        }
    }

    private suspend fun onEngineEvent(event: EngineEvent) {
        val instanceId = event.instanceId.value
        if (!isValidInstanceId(instanceId)) return

        lockFor(instanceId).withLock {
            val current = stateFlowFor(instanceId).value
            if (current.activeRunId == null || current.activeRunId != event.runId.value) {
                return@withLock
            }
            // While STOPPING, ignore nonterminal startup/readiness/pause callbacks so a failed stop cannot revert to RUNNING.
            if (current.status == InstanceStatus.STOPPING &&
                event.stage != EngineStage.STOPPED &&
                event.stage != EngineStage.FAILED
            ) {
                return@withLock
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

                EngineStage.BOOT_COMPLETED, EngineStage.READY -> {
                    val now = System.currentTimeMillis()
                    val alreadyHasFrame = current.firstFrameRendered
                    val monotonicElapsedMs = bootStartMonotonicNs[instanceId]?.let { startNs ->
                        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                    }
                    val updatedTimings = current.bootTimings.copy(
                        bootCompletedAtMs = current.bootTimings.bootCompletedAtMs ?: now,
                        desktopReadyDurationMs = if (alreadyHasFrame) {
                            current.bootTimings.desktopReadyDurationMs ?: monotonicElapsedMs
                        } else {
                            current.bootTimings.desktopReadyDurationMs
                        },
                    )
                    val id = InstanceId(instanceId)
                    // Start controller-owned Location injection if user enabled Location before boot finished.
                    if (permissions.hardwareSharePolicy(id).location && !permissions.isHardwarePausedForBackground(id)) {
                        ensureControllerLocationSessionLocked(instanceId, event.runId.value)?.let {
                            permissions.updateHardwareSharePolicy(id, permissions.hardwareSharePolicy(id).copy(location = false))
                        }
                    }
                    val instanceDir = resolveInstanceDir(instanceId)
                    val meta = if (alreadyHasFrame) {
                        current.metadata?.copy(
                            lastSuccessfulEngineCommit = engine.capabilities().engineCommit,
                            lastOperationPhase = "running",
                            wasRunningBeforeExit = true,
                        )?.also {
                            if (instanceDir.isDirectory) writeMetadata(instanceDir, it)
                        }
                    } else {
                        current.metadata
                    }
                    updateState(instanceId) {
                        it.copy(
                            status = if (alreadyHasFrame) InstanceStatus.RUNNING else InstanceStatus.BOOTING,
                            bootStage = if (alreadyHasFrame) BootStage.DESKTOP_READY else BootStage.STARTING,
                            progress = if (alreadyHasFrame) 1f else 0.9f,
                            bootCompleted = true,
                            bootTimings = updatedTimings,
                            stageMessage = if (alreadyHasFrame) {
                                event.message.ifBlank { "桌面就绪" }
                            } else {
                                "Android 13 系统服务已启动，等待首帧画面…"
                            },
                            metadata = meta ?: it.metadata,
                            hardwareShares = permissions.hardwareSharePolicy(id),
                            hardwareMetrics = hardwareBroker.metricsSnapshot(),
                        )
                    }
                }

                EngineStage.PAUSED -> updateState(instanceId) {
                    it.copy(status = InstanceStatus.PAUSED, stageMessage = "已暂停")
                }

                EngineStage.STOPPED -> {
                    hardwareBroker.revokeAll(event.runId.value, StopReason.INSTANCE_STOPPING)
                    permissions.invalidateRunGrants(event.instanceId)
                    val instanceDir = resolveInstanceDir(instanceId)
                    val meta = (readMetadata(instanceDir) ?: current.metadata)?.copy(
                        lastOperationPhase = "stopped",
                        wasRunningBeforeExit = false,
                    )
                    if (meta != null && instanceDir.isDirectory) {
                        writeMetadata(instanceDir, meta)
                    }
                    updateState(instanceId) {
                        it.copy(
                            status = InstanceStatus.STOPPED,
                            bootStage = BootStage.NONE,
                            activeRunId = null,
                            bootCompleted = false,
                            firstFrameRendered = false,
                            stageMessage = "已停止",
                            metadata = meta ?: it.metadata,
                            hardwarePausedForBackground = false,
                            hardwarePausedNotice = null,
                            hardwareMetrics = hardwareBroker.metricsSnapshot(),
                            activeRootGrants = emptyList(),
                            installedApps = emptyList(),
                        )
                    }
                }

                EngineStage.FAILED -> {
                    hardwareBroker.revokeAll(event.runId.value, StopReason.ERROR)
                    permissions.invalidateRunGrants(event.instanceId)
                    val instanceDir = resolveInstanceDir(instanceId)
                    val meta = (readMetadata(instanceDir) ?: current.metadata)?.copy(
                        lastOperationPhase = "error",
                        wasRunningBeforeExit = false,
                    )
                    if (meta != null && instanceDir.isDirectory) {
                        writeMetadata(instanceDir, meta)
                    }
                    val failedStage = current.bootStage.takeIf { it != BootStage.NONE } ?: BootStage.STARTING
                    updateState(instanceId) {
                        it.copy(
                            status = InstanceStatus.ERROR,
                            bootStage = BootStage.NONE,
                            activeRunId = null,
                            bootCompleted = false,
                            firstFrameRendered = false,
                            lastFailedStage = failedStage,
                            errorCode = event.errorCode ?: EngineErrorCode.PROCESS_EXITED,
                            errorMessage = event.message.ifBlank { "容器运行异常退出" },
                            stageMessage = "启动或运行失败",
                            metadata = meta ?: it.metadata,
                            activeRootGrants = emptyList(),
                            installedApps = emptyList(),
                        )
                    }
                }

                EngineStage.IDLE, EngineStage.STOPPING -> Unit
            }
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

    /**
     * Read-only integrity check against Wayondroid's rootfs.stamp before launch.
     * Prevents Wayondroid's extract_rootfs() from wiping existing guest /data if rootfs.stamp
     * is missing or out of sync with system.img / vendor.img.
     */
    private fun checkProvisionedIntegrity(instanceDir: File): String? {
        val manifestFile = File(instanceDir, "manifest.json")
        val systemImg = File(instanceDir, "system.img")
        val vendorImg = File(instanceDir, "vendor.img")

        if (manifestFile.isFile && (!systemImg.isFile || systemImg.length() <= 0L)) {
            return "实例缺少有效的 system.img，原数据已保留且未修改。"
        }

        val rootlessDir = File(instanceDir, "rootless")
        val guestDataDir = File(rootlessDir, "data")
        val tawcrootDir = File(rootlessDir, "tawcroot")
        val hasProvisionedData = Files.exists(guestDataDir.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(tawcrootDir.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!hasProvisionedData) return null

        if (!systemImg.isFile || systemImg.length() <= 0L) {
            return "检测到已有容器数据但缺少 system.img；为避免覆盖现有数据已拒绝启动。"
        }
        val rootfsDir = File(rootlessDir, "rootfs")
        val stampFile = File(rootlessDir, "rootfs.stamp")
        if (!rootfsDir.isDirectory || !stampFile.isFile) {
            return "检测到已有容器数据但根文件系统标记（rootfs.stamp）缺失；为防止重建覆盖现有应用与数据，已拒绝启动并保留原文件。"
        }

        val expectedLines = buildList {
            add("vine-rootfs 1")
            add(formatStampEntry("system.img", systemImg))
            if (vendorImg.isFile) {
                add(formatStampEntry("vendor.img", vendorImg))
            }
        }
        val actualLines = runCatching {
            stampFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrNull() ?: return "无法读取 rootfs.stamp，为保护现有容器数据已拒绝启动。"

        if (actualLines != expectedLines) {
            return "检测到镜像文件与现有根文件系统校验标记不一致；为防止引擎自动重建并清除容器内应用与数据，已拒绝启动并保留原文件。"
        }
        return null
    }

    private fun formatStampEntry(name: String, file: File): String {
        val mtimeSec = Files.getLastModifiedTime(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            .to(TimeUnit.SECONDS)
        return "$name ${file.length()} $mtimeSec"
    }

    private fun cleanupLeftoverArtifacts() {
        val stagingDirs = instancesRootDir.listFiles { f ->
            f.name.startsWith(".") && f.name.endsWith(".staging")
        }.orEmpty()
        for (dir in stagingDirs) {
            runCatching { deleteTreeNoFollow(dir) }
        }
        val trashDir = File(instancesRootDir, TRASH_DIR_NAME)
        if (Files.exists(trashDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            runCatching { deleteTreeNoFollow(trashDir) }
        }
    }

    private fun moveToTrashAndDelete(instanceDir: File) {
        val trashRoot = File(instancesRootDir, TRASH_DIR_NAME).apply { mkdirs() }
        val trashTarget = File(trashRoot, "${instanceDir.name}-${System.nanoTime()}")
        if (instanceDir.renameTo(trashTarget)) {
            deleteTreeNoFollow(trashTarget)
        } else {
            deleteTreeNoFollow(instanceDir)
        }
    }

    private fun deleteTreeNoFollow(root: File) {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink) {
                        dir.toFile().setReadable(true, true)
                        dir.toFile().setWritable(true, true)
                        dir.toFile().setExecutable(true, true)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun isValidInstanceId(instanceId: String): Boolean =
        INSTANCE_ID_REGEX.matches(instanceId) && instanceId != "." && instanceId != ".."

    private fun resolveInstanceDir(instanceId: String): File {
        require(isValidInstanceId(instanceId)) { "Invalid instanceId: $instanceId" }
        val resolved = File(instancesRootDir, instanceId)
        val rootCanon = instancesRootDir.toPath().toAbsolutePath().normalize()
        val resolvedCanon = resolved.toPath().toAbsolutePath().normalize()
        require(resolvedCanon.parent == rootCanon) { "Resolved path escaped instances root" }
        return resolved
    }

    private fun anonymizeRunId(runId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(runId.toByteArray(Charsets.UTF_8))
        return "anon-" + digest.take(4).joinToString("") { "%02x".format(it) }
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
        val tmp = File(instanceDir, "$METADATA_FILENAME.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(json.encodeToString(meta))
            val target = metadataFile(instanceDir)
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun InstanceMetadata.toEngineConfig(trustedInstanceDir: File): InstanceConfig = InstanceConfig(
        instanceId = InstanceId(instanceId),
        instanceDirPath = trustedInstanceDir.absolutePath,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        dpi = dpi,
        refreshHz = refreshHz,
        ramMb = ramMb,
        renderer = renderer,
    )

    companion object {
        const val METADATA_FILENAME = "opendroid-instance.json"
        private const val TRASH_DIR_NAME = ".trash"
        private const val MAX_RECENT_RECEIPTS = 128
        private val INSTANCE_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
