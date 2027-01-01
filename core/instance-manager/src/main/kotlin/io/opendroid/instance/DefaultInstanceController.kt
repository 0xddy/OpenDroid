package io.opendroid.instance

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.EngineEvent
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.EngineStage
import io.opendroid.engine.api.EngineStartIndeterminateException
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.InstanceConfig
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.HostImageEnvironment
import io.opendroid.image.ImageCheckResult
import io.opendroid.image.ImageCompatibility
import io.opendroid.image.ImageException
import io.opendroid.image.ImageManager
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantRecord
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class DefaultInstanceController(
    private val engine: ContainerEngine,
    private val imageManager: ImageManager,
    private val permissions: PermissionPolicyManager,
    private val hardwareBroker: HardwareBroker,
    private val instancesRootDir: File,
    private val hostEnvironmentProvider: () -> HostImageEnvironment,
    private val scope: CoroutineScope,
) : InstanceController {

    private val metadataStore = InstanceMetadataStore(instancesRootDir, METADATA_FILENAME)

    private val initMutex = Mutex()
    @Volatile
    private var initialized = false

    private val admissionLock = Mutex()
    private val allStatesLock = Any()
    private val startingInstances = mutableSetOf<String>()
    private val startJobs = ConcurrentHashMap<String, Job>()
    private val importInProgress = AtomicBoolean(false)
    private val hostInForeground = AtomicBoolean(true)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val states = ConcurrentHashMap<String, MutableStateFlow<InstanceState>>()
    private val eventCollectors = ConcurrentHashMap<String, Job>()
    private val inFlightInstallRuns = ConcurrentHashMap<String, String>()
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

    override fun setHostForeground(inForeground: Boolean) {
        hostInForeground.set(inForeground)
    }

    override suspend fun inspectImage(vromFile: File): ImageCheckResult =
        imageManager.inspect(vromFile, hostEnvironmentProvider())

    override suspend fun loadExistingInstances() {
        initMutex.withLock {
            loadExistingInstancesLocked()
            initialized = true
        }
    }

    private suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (!initialized) {
                loadExistingInstancesLocked()
                initialized = true
            }
        }
    }

    private suspend fun loadExistingInstancesLocked() {
        instancesRootDir.mkdirs()

        // Clean up any abandoned staging directories or committed trash items from interrupted operations.
        metadataStore.cleanupLeftoverArtifacts()

        val dirs = instancesRootDir.listFiles { f ->
            !Files.isSymbolicLink(f.toPath()) && f.isDirectory && !f.name.startsWith(".")
        }.orEmpty()

        val loadedEngineConfigs = mutableListOf<InstanceConfig>()
        synchronized(allStatesLock) {
            for (dir in dirs) {
                if (!isValidInstanceId(dir.name)) continue
                val meta = metadataStore.read(dir)
                if (meta == null) {
                    // Keep directory untouched and mark incompatible rather than silently deleting unknown user data.
                    stateFlowFor(dir.name).value = InstanceState(
                        instanceId = dir.name,
                        status = InstanceStatus.INCOMPATIBLE,
                        stageMessage = "实例元数据缺失或已损坏，原目录已保留",
                        errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                        errorMessage = "无法读取 $METADATA_FILENAME，已拒绝自动清除。",
                    )
                    continue
                }
                if (meta.pendingCleanup) {
                    // Legacy pre-trash-commit marker: clean up orphaned deletion safely.
                    metadataStore.moveToTrashAndPurge(dir)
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
                stateFlowFor(dir.name).value = InstanceState(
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
                    systemAddons = normalizedMeta.systemAddons,
                    systemAddonsPendingRestart = false,
                    activeRootGrants = emptyList(),
                )
                loadedEngineConfigs.add(normalizedMeta.toEngineConfig(dir))
            }
            publishAllStatesLocked()
        }

        for (cfg in loadedEngineConfigs) {
            engine.create(cfg)
        }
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
        ensureInitialized()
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
            is InstanceCommand.UpdateSystemAddons -> handleUpdateSystemAddons(command)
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
        metadataStore.estimateSizeBytes(resolveInstanceDir(instanceId))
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

                val isAssetVrom = cmd.vromPath.startsWith(DefaultImageManager.ASSET_URI_PREFIX)
                val vromFile = File(cmd.vromPath)
                val targetDir = resolveInstanceDir(cmd.instanceId)
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.VALIDATING,
                        bootStage = BootStage.VALIDATING,
                        progress = 0.05f,
                        stageMessage = if (isAssetVrom) "正在准备内置镜像与设备兼容性校验…" else "正在校验本地镜像与设备兼容性…",
                        lastFailedStage = null,
                        errorCode = null,
                        errorMessage = null,
                    )
                }

                var createdMeta: InstanceMetadata? = null
                val progressCallback: (io.opendroid.image.UnpackProgress) -> Unit = { progress ->
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = InstanceStatus.UNPACKING,
                            bootStage = BootStage.UNPACKING,
                            progress = progress.fraction,
                            stageMessage = progress.stepName,
                        )
                    }
                }
                val commitCallback: (File, io.opendroid.image.VromInspection) -> Unit = { stagingDir, inspection ->
                    val meta = InstanceMetadata(
                        instanceId = cmd.instanceId,
                        name = cmd.name.ifBlank { inspection.manifest.displayName },
                        instanceFormatVersion = InstanceMetadata.CURRENT_INSTANCE_FORMAT_VERSION,
                        imageSha256 = inspection.archiveSha256,
                        imageDisplayName = inspection.manifest.displayName,
                        androidVersion = inspection.manifest.androidVersion,
                        apiLevel = inspection.manifest.apiLevel,
                        pageSizes = inspection.manifest.pageSizes,
                        lastSuccessfulEngineCommit = "",
                        requiredCapabilities = InstanceMetadata.DEFAULT_REQUIRED_CAPABILITIES,
                        createdAtMs = System.currentTimeMillis(),
                        autoSizeDisplay = cmd.autoSizeDisplay,
                        displayWidth = cmd.displayWidth,
                        displayHeight = cmd.displayHeight,
                        dpi = cmd.dpi,
                        refreshHz = cmd.refreshHz,
                        ramMb = cmd.ramMb,
                        storagePath = targetDir.absolutePath,
                        sourceVromPath = if (isAssetVrom) cmd.vromPath else vromFile.absolutePath,
                        containerRootEnabled = cmd.containerRootEnabled,
                        environmentProfile = cmd.environmentProfile,
                        systemAddons = cmd.systemAddons,
                        bootCount = 0,
                    )
                    metadataStore.writeAtomic(stagingDir, meta)
                    createdMeta = meta
                }
                val unpackResult = if (isAssetVrom) {
                    imageManager.unpackAssetToInstance(
                        assetUri = cmd.vromPath,
                        instanceDir = targetDir,
                        env = hostEnvironmentProvider(),
                        expectedUnpackBytes = cmd.expectedUnpackBytes,
                        archiveSha256Hint = cmd.archiveSha256Hint,
                        onProgress = progressCallback,
                        beforeCommit = commitCallback,
                    )
                } else {
                    imageManager.unpackToInstance(
                        vromFile = vromFile,
                        instanceDir = targetDir,
                        env = hostEnvironmentProvider(),
                        onProgress = progressCallback,
                        beforeCommit = commitCallback,
                    )
                }

                unpackResult.fold(
                    onSuccess = {
                        val meta = createdMeta ?: metadataStore.read(targetDir)
                            ?: return@fold OperationReceipt(
                                cmd.operationId,
                                accepted = false,
                                message = "实例元数据未能提交",
                                errorCode = EngineErrorCode.IMAGE_INVALID,
                            )
                        permissions.setContainerRootEnabled(InstanceId(cmd.instanceId), meta.containerRootEnabled)
                        engine.create(meta.toEngineConfig(targetDir))
                        updateState(cmd.instanceId) {
                            it.copy(
                                status = InstanceStatus.STOPPED,
                                bootStage = BootStage.NONE,
                                progress = 1f,
                                stageMessage = "实例已就绪，可启动容器",
                                metadata = meta,
                                containerRootEnabled = meta.containerRootEnabled,
                                environmentProfile = meta.environmentProfile,
                                systemAddons = meta.systemAddons,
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

    private suspend fun handleStart(cmd: InstanceCommand.Start): OperationReceipt = coroutineScope {
        // Single-instance admission guard (dev preview runs at most one active or unconfirmed container at a time).
        val conflictId = admissionLock.withLock {
            val active = states.entries.firstOrNull { (id, flow) ->
                val s = flow.value
                id != cmd.instanceId && (s.isActive || s.status == InstanceStatus.STOPPING || s.activeRunId != null)
            }?.key
            val starting = startingInstances.firstOrNull { it != cmd.instanceId }
            val conflict = active ?: starting
            if (conflict == null) {
                startingInstances.add(cmd.instanceId)
            }
            conflict
        }
        if (conflictId != null) {
            return@coroutineScope OperationReceipt(
                operationId = cmd.operationId,
                accepted = false,
                message = "已有其他实例（$conflictId）正在运行或停止中，首版仅支持单实例运行",
                errorCode = EngineErrorCode.BUSY,
            )
        }

        try {
            val (updatedMeta, runId, start) = lockFor(cmd.instanceId).withLock {
                val current = stateFlowFor(cmd.instanceId).value
                if (current.isActive) {
                    return@coroutineScope OperationReceipt(cmd.operationId, accepted = true, message = "容器已在运行或启动中")
                }
                if (current.status == InstanceStatus.STOPPING || current.activeRunId != null) {
                    return@coroutineScope OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = "容器上次启动或停止尚未确认退出，请先点击停止再重试",
                        errorCode = EngineErrorCode.BUSY,
                    )
                }

                val instanceDir = resolveInstanceDir(cmd.instanceId)
                // Always read metadata from disk; never fall back to stale in-memory metadata if disk is missing/corrupt.
                val meta = metadataStore.read(instanceDir)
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
                    return@coroutineScope OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = msg,
                        errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                    )
                }
                if (meta.pendingCleanup) {
                    val msg = "实例已被标记待清理，拒绝重新启动以免下次启动被自动清除"
                    return@coroutineScope OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = msg,
                        errorCode = EngineErrorCode.INSTANCE_INCOMPATIBLE,
                    )
                }

                // R11 read-only pre-boot compatibility & provisioned-data integrity checks before any writes or launch.
                val caps = engine.capabilities()
                val pageSize = hostEnvironmentProvider().pageSizeBytes
                val incompatibleReason = checkCompatibility(meta, caps)
                    ?: ImageCompatibility.pageSizeError(meta.pageSizes, pageSize)
                    ?: metadataStore.checkProvisionedIntegrity(instanceDir)
                    ?: checkExtractedImage(instanceDir, pageSize)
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
                    return@coroutineScope OperationReceipt(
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
                    displayWidth = cmd.displayWidth.takeIf { meta.autoSizeDisplay } ?: meta.displayWidth,
                    displayHeight = cmd.displayHeight.takeIf { meta.autoSizeDisplay } ?: meta.displayHeight,
                    dpi = cmd.dpi.takeIf { meta.autoSizeDisplay } ?: meta.dpi,
                    bootCount = meta.bootCount + 1,
                    lastOperationPhase = "starting",
                    wasRunningBeforeExit = true,
                )
                val persisted = runCatching { metadataStore.writeAtomic(instanceDir, updatedMeta) }
                if (persisted.isFailure) {
                    val msg = "写入启动状态元数据失败（存储空间可能不足）：${persisted.exceptionOrNull()?.message}"
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = InstanceStatus.ERROR,
                            bootStage = BootStage.NONE,
                            lastFailedStage = BootStage.VALIDATING,
                            errorCode = EngineErrorCode.NO_SPACE,
                            errorMessage = msg,
                            stageMessage = "无法写入实例元数据",
                        )
                    }
                    return@coroutineScope OperationReceipt(
                        cmd.operationId,
                        accepted = false,
                        message = msg,
                        errorCode = EngineErrorCode.NO_SPACE,
                    )
                }

                val id = InstanceId(cmd.instanceId)
                // Invalidate prior run grants, enforce current foreground status on hardware sharing, and apply persisted root toggle.
                permissions.invalidateRunGrants(id)
                val shouldPauseForBg = !hostInForeground.get() && permissions.hardwareSharePolicy(id).activeChannels().isNotEmpty()
                permissions.setHardwarePausedForBackground(id, shouldPauseForBg)
                permissions.setContainerRootEnabled(id, updatedMeta.containerRootEnabled)
                bootStartMonotonicNs[cmd.instanceId] = System.nanoTime()

                // Remove any stale framebuffer from a previous run before entering BOOTING so the
                // display UI never flashes the previous run's last frame before libvine_wl starts.
                runCatching { Files.deleteIfExists(File(instanceDir, "shared/vinefb").toPath()) }

                val runId = RunId("run-${runCounter.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}")
                updateState(cmd.instanceId) {
                    it.copy(
                        status = InstanceStatus.BOOTING,
                        bootStage = BootStage.STARTING,
                        progress = 0.25f,
                        stageMessage = "正在启动容器引擎与 Android ${meta.androidVersion} 系统服务…",
                        activeRunId = runId.value,
                        bootCompleted = false,
                        firstFrameRendered = false,
                        bootTimings = BootTimings(startedAtMs = now),
                        lastFailedStage = null,
                        errorCode = null,
                        errorMessage = null,
                        metadata = updatedMeta,
                        hardwarePausedForBackground = shouldPauseForBg,
                        hardwarePausedNotice = if (shouldPauseForBg) {
                            "当前处于后台，硬件采集已保持暂停，返回前台后请手动恢复。"
                        } else {
                            null
                        },
                        containerRootEnabled = updatedMeta.containerRootEnabled,
                        containerRootPendingRestart = false,
                        environmentProfile = updatedMeta.environmentProfile,
                        environmentProfilePendingRestart = false,
                        systemAddons = updatedMeta.systemAddons,
                        systemAddonsPendingRestart = false,
                        activeRootGrants = emptyList(),
                        installedApps = emptyList(),
                    )
                }

                // Register before releasing the state lock. Stop can now
                // cancel preparation without racing a later native start.
                val job = async(start = CoroutineStart.LAZY) {
                    runCatching {
                        engine.initialize()
                        engine.create(updatedMeta.toEngineConfig(instanceDir))
                        ensureEventCollector(id)
                        engine.start(id, runId)
                    }
                }
                startJobs[cmd.instanceId] = job
                Triple(updatedMeta, runId, job)
            }
            val result = try {
                start.await()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                return@coroutineScope OperationReceipt(cmd.operationId, accepted = false, message = "启动已取消")
            } finally {
                startJobs.remove(cmd.instanceId, start)
            }
            lockFor(cmd.instanceId).withLock {
                val instanceDir = resolveInstanceDir(cmd.instanceId)
                val current = stateFlowFor(cmd.instanceId).value
                if (result.isFailure && current.activeRunId != runId.value) {
                    return@withLock OperationReceipt(cmd.operationId, false, current.stageMessage, current.errorCode)
                }
                try {
                    result.getOrThrow()
                    OperationReceipt(cmd.operationId, accepted = true, message = "已提交启动请求")
                } catch (e: EngineStartIndeterminateException) {
                    // Start reply timed out after dispatch: helper may still be booting.
                    // Keep activeRunId and wasRunningBeforeExit=true so late events remain observed,
                    // Delete stays blocked, and Stop reconciles shutdown with the helper.
                    val msg = e.message ?: "启动请求超时，容器可能仍在后台启动，请先停止确认后再试"
                    val interruptedMeta = updatedMeta.copy(lastOperationPhase = "interrupted", wasRunningBeforeExit = true)
                    runCatching { metadataStore.writeAtomic(instanceDir, interruptedMeta) }
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = InstanceStatus.INTERRUPTED,
                            bootStage = BootStage.NONE,
                            stageMessage = "启动响应超时，请先停止确认容器状态",
                            activeRunId = runId.value,
                            bootCompleted = false,
                            firstFrameRendered = false,
                            lastFailedStage = BootStage.STARTING,
                            errorCode = EngineErrorCode.BOOT_TIMEOUT,
                            errorMessage = msg,
                            metadata = interruptedMeta,
                        )
                    }
                    OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = EngineErrorCode.BOOT_TIMEOUT)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    val msg = e.message ?: "容器启动失败"
                    val code = (e as? ImageException)?.errorCode ?: EngineErrorCode.START_FAILED
                    val failedMeta = updatedMeta.copy(lastOperationPhase = "error", wasRunningBeforeExit = false)
                    runCatching { metadataStore.writeAtomic(instanceDir, failedMeta) }
                    updateState(cmd.instanceId) {
                        it.copy(
                            status = if (code == EngineErrorCode.INSTANCE_INCOMPATIBLE) InstanceStatus.INCOMPATIBLE else InstanceStatus.ERROR,
                            bootStage = BootStage.NONE,
                            stageMessage = "启动失败",
                            activeRunId = null,
                            bootCompleted = false,
                            firstFrameRendered = false,
                            lastFailedStage = BootStage.STARTING,
                            errorCode = code,
                            errorMessage = msg,
                            metadata = failedMeta,
                        )
                    }
                    OperationReceipt(cmd.operationId, accepted = false, message = msg, errorCode = code)
                }
            }
        } finally {
            withContext(NonCancellable) { admissionLock.withLock { startingInstances.remove(cmd.instanceId) } }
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

            // The preparation job never needs this controller lock. Wait
            // for its last filesystem write before releasing the instance.
            startJobs.remove(cmd.instanceId)?.cancelAndJoin()
            permissions.setHardwarePausedForBackground(id, false)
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
            runCatching { Files.deleteIfExists(File(instanceDir, "shared/vinefb").toPath()) }
            val meta = (metadataStore.read(instanceDir) ?: current.metadata)?.copy(
                lastOperationPhase = "stopped",
                wasRunningBeforeExit = false,
            )
            if (meta != null && instanceDir.isDirectory) {
                runCatching { metadataStore.writeAtomic(instanceDir, meta) }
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
                    systemAddonsPendingRestart = false,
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

            permissions.invalidateRunGrants(id)
            permissions.disableAllHardwareShares(id)

            try {
                engine.destroy(id)
                // Moving into `.trash/` is the atomic deletion commit point: if it fails, the
                // instance directory remains clean and intact without any `pendingCleanup` poison flag.
                val trashedDir = metadataStore.moveToTrash(instanceDir)
                eventCollectors.remove(cmd.instanceId)?.cancel()
                removeState(cmd.instanceId)
                if (trashedDir != null) {
                    runCatching { metadataStore.deleteTreeNoFollow(trashedDir) }
                }
                OperationReceipt(cmd.operationId, accepted = true, message = "实例已删除，外部原始镜像已保留")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: "实例删除失败，原实例文件未被破坏"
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
                    if (instanceDir.isDirectory) runCatching { metadataStore.writeAtomic(instanceDir, it) }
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

            if (!result.success) {
                val stillSameRun = lockFor(cmd.instanceId).withLock {
                    val nowState = stateFlowFor(cmd.instanceId).value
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
            // Validate run identity after the final async query so a replacement run never receives stale apps or triggers launch.
            val stillSameRun = lockFor(cmd.instanceId).withLock {
                val nowState = stateFlowFor(cmd.instanceId).value
                if (nowState.isActive && nowState.activeRunId == capturedRunId) {
                    if (apps != null) {
                        updateState(cmd.instanceId) { it.copy(installedApps = apps) }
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

    private suspend fun handleRefreshApps(cmd: InstanceCommand.RefreshApps): OperationReceipt {
        val capturedRunId = lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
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
        val committed = lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            if (current.isActive && current.activeRunId == capturedRunId) {
                updateState(cmd.instanceId) { it.copy(installedApps = apps) }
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

    private suspend fun handleLaunchApp(cmd: InstanceCommand.LaunchApp): OperationReceipt {
        val current = stateFlowFor(cmd.instanceId).value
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

    private suspend fun handleUpdateHardwareShares(cmd: InstanceCommand.UpdateHardwareShares): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val previous = permissions.hardwareSharePolicy(id)
            permissions.updateHardwareSharePolicy(id, cmd.policy)
            val state = stateFlowFor(cmd.instanceId).value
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
                // Synchronous background check: queued share updates after onStop() never allow background acquisition.
                permissions.setHardwarePausedForBackground(id, true)
                if (runId != null) {
                    hardwareBroker.revokeAll(runId, StopReason.BACKGROUNDED)
                }
            }

            val isPaused = permissions.isHardwarePausedForBackground(id)
            updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = finalPolicy,
                    hardwarePausedForBackground = isPaused,
                    hardwarePausedNotice = if (isPaused) {
                        it.hardwarePausedNotice ?: "切回后台已暂停真机硬件采集并释放设备，回到前台后请手动恢复或保持关闭。"
                    } else {
                        null
                    },
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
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
            updateState(cmd.instanceId) {
                it.copy(
                    hardwareShares = permissions.hardwareSharePolicy(id),
                    hardwarePausedForBackground = false,
                    hardwarePausedNotice = null,
                    hardwareMetrics = hardwareBroker.metricsSnapshot(),
                )
            }
            OperationReceipt(cmd.operationId, accepted = true, message = "已恢复真机硬件共享")
        }
    }

    private suspend fun handleSetRoot(cmd: InstanceCommand.SetContainerRootEnabled): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val current = stateFlowFor(cmd.instanceId).value
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val diskMeta = metadataStore.read(instanceDir)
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
    }

    private suspend fun handleUpdateEnvironmentProfile(cmd: InstanceCommand.UpdateEnvironmentProfile): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val diskMeta = metadataStore.read(instanceDir)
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

    private suspend fun handleUpdateSystemAddons(cmd: InstanceCommand.UpdateSystemAddons): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val current = stateFlowFor(cmd.instanceId).value
            val instanceDir = resolveInstanceDir(cmd.instanceId)
            val diskMeta = metadataStore.read(instanceDir)
            if (diskMeta == null || checkCompatibility(diskMeta, engine.capabilities()) != null) {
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
            updateState(cmd.instanceId) {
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
    }

    private suspend fun handleGrantRoot(cmd: InstanceCommand.GrantRootAccess): OperationReceipt {
        return lockFor(cmd.instanceId).withLock {
            val id = InstanceId(cmd.instanceId)
            val current = stateFlowFor(cmd.instanceId).value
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
        val existing = eventCollectors[id.value]
        if (existing != null && existing.isActive) return
        if (existing != null) {
            eventCollectors.remove(id.value, existing)
        }
        // UNDISPATCHED guarantees subscription is active before engine.start() emits synchronous events.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.observe(id).collect { event ->
                try {
                    onEngineEvent(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Guard against unexpected I/O errors terminating the collector loop.
                }
            }
        }
        val prev = eventCollectors.putIfAbsent(id.value, job)
        if (prev != null && prev.isActive) {
            job.cancel()
            return
        }
        if (prev != null) {
            eventCollectors[id.value] = job
        }
        job.invokeOnCompletion {
            eventCollectors.remove(id.value, job)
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
                        stageMessage = event.message.ifBlank { "正在启动 Android init 与系统服务…" },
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
                    val instanceDir = resolveInstanceDir(instanceId)
                    val meta = if (alreadyHasFrame) {
                        current.metadata?.copy(
                            lastSuccessfulEngineCommit = engine.capabilities().engineCommit,
                            lastOperationPhase = "running",
                            wasRunningBeforeExit = true,
                        )?.also {
                            if (instanceDir.isDirectory) runCatching { metadataStore.writeAtomic(instanceDir, it) }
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
                                "Android 系统服务已启动，等待首帧画面…"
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
                    val meta = (metadataStore.read(instanceDir) ?: current.metadata)?.copy(
                        lastOperationPhase = "stopped",
                        wasRunningBeforeExit = false,
                    )
                    if (meta != null && instanceDir.isDirectory) {
                        runCatching { metadataStore.writeAtomic(instanceDir, meta) }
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
                    val meta = (metadataStore.read(instanceDir) ?: current.metadata)?.copy(
                        lastOperationPhase = "error",
                        wasRunningBeforeExit = false,
                    )
                    if (meta != null && instanceDir.isDirectory) {
                        runCatching { metadataStore.writeAtomic(instanceDir, meta) }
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

    // Reject incompatible cached rootfs before recording a boot or starting the foreground service.
    // New or interrupted extractions are checked by the runtime once extraction has completed.
    private fun checkExtractedImage(instanceDir: File, pageSize: Int): String? {
        if (pageSize != 16384 || !File(instanceDir, "rootless/rootfs.stamp").isFile) return null
        return try {
            ImageCompatibility.verifyGuestElf(instanceDir, pageSize, preflight = true)
            null
        } catch (e: ImageException) {
            e.message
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
            return "缺少必需的 Vulkan GPU 渲染组件，请安装完整版本后重试。"
        }
        return null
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
        synchronized(allStatesLock) {
            val flow = stateFlowFor(instanceId)
            flow.value = transform(flow.value)
            publishAllStatesLocked()
        }
    }

    private fun removeState(instanceId: String) {
        synchronized(allStatesLock) {
            states.remove(instanceId)
            publishAllStatesLocked()
        }
    }

    private fun publishAllStatesLocked() {
        allStatesFlow.value = states.values
            .map { it.value }
            .sortedByDescending { it.metadata?.createdAtMs ?: 0L }
    }

    private fun InstanceMetadata.toEngineConfig(trustedInstanceDir: File): InstanceConfig = InstanceConfig(
        instanceId = InstanceId(instanceId),
        instanceDirPath = trustedInstanceDir.absolutePath,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        dpi = dpi,
        refreshHz = refreshHz,
        ramMb = ramMb,
    )

    companion object {
        const val METADATA_FILENAME = "opendroid-instance.json"
        private const val MAX_RECENT_RECEIPTS = 128
        private val INSTANCE_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
