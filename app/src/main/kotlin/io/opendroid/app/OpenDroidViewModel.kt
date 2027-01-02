package io.opendroid.app

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.opendroid.app.state.AppPreferencesStore
import io.opendroid.app.state.DiagnosticsCoordinator
import io.opendroid.app.state.HostLaunchCoordinator
import io.opendroid.app.state.ResourceLibraryCoordinator
import io.opendroid.app.ui.DisplayPreferences
import io.opendroid.app.ui.theme.ThemeMode
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.BuiltInRomSpec
import io.opendroid.image.ImageCompatibility
import io.opendroid.image.RomDownloadProgress
import io.opendroid.image.VromInspection
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceState
import io.opendroid.instance.SystemAddonsConfig
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.RootGrantRecord
import io.opendroid.permission.RootGrantScope
import io.opendroid.runtime.BundledAddonsInfo
import io.opendroid.runtime.BundledRomInfo
import io.opendroid.runtime.DisplaySession
import io.opendroid.runtime.GappsPackageSummary
import io.opendroid.runtime.HostCompatibilityReport
import io.opendroid.runtime.OpenDroidRuntime
import io.opendroid.runtime.PendingRootApproval
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface VromPreviewState {
    data class Inspecting(val displayLabel: String) : VromPreviewState

    data class Valid(
        val inspection: VromInspection,
        val sourceLabel: String,
        val stagedFile: File,
        val deleteStagedAfterUse: Boolean,
    ) : VromPreviewState {
        val includesGapps: Boolean
            get() = inspection.manifest.hasGappsHint(inspection.fileName)
    }

    data class Invalid(
        val displayLabel: String,
        val reason: String,
    ) : VromPreviewState
}

data class LocalGappsEntry(
    val file: File,
    val summary: GappsPackageSummary,
)

data class BuiltInRomStatus(
    val spec: BuiltInRomSpec,
    val cachedFile: File?,
) {
    val isReadyLocally: Boolean get() = cachedFile != null
}

enum class DisplayResolutionPreset(
    val id: String,
    val label: String,
    val width: Int?,
    val height: Int?,
    val dpi: Int?,
) {
    AUTO("auto", "自适应宿主", null, null, null),
    HD_720("720p", "720×1600", 720, 1600, 320),
    FHD_1080("1080p", "1080×2400", 1080, 2400, 420),
}

data class CreateInstanceOptions(
    val name: String,
    val presetId: String = DeviceEnvironmentProfile.PRESET_HOST,
    val resolution: DisplayResolutionPreset = DisplayResolutionPreset.AUTO,
    val ramMb: Int = 2048,
    val containerRootEnabled: Boolean = false,
    val lsposedEnabled: Boolean = false,
    val googleServicesEnabled: Boolean = false,
    val gappsArchivePath: String = "",
    val installAuroraStore: Boolean = false,
    val keepAliveScreenOff: Boolean = false,
    val extraAutoInstallApkPaths: List<String> = emptyList(),
    val autoStart: Boolean = true,
)

class OpenDroidViewModel(application: Application) : AndroidViewModel(application) {
    private val app: OpenDroidApplication = application as OpenDroidApplication
    private val runtime = app.runtime
    private val controller = runtime.controller

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val prefsStore = AppPreferencesStore(application)
    private val library = ResourceLibraryCoordinator(app, runtime, viewModelScope) { _bannerMessage.value = it }
    private val launchCoordinator = HostLaunchCoordinator(app, controller, viewModelScope) {
        instances.value.any { it.isActive }
    }
    private val diagnostics = DiagnosticsCoordinator(app, runtime, viewModelScope) { _bannerMessage.value = it }

    val mediaStatus = runtime.mediaStatus
    val hardwareMetricEvents = runtime.hardwareMetricEvents
    val instances: StateFlow<List<InstanceState>> = controller.observeAll()
    val capabilities: EngineCapabilities = controller.engineCapabilities()
    val pendingRootApproval: StateFlow<PendingRootApproval?> = runtime.pendingRootApproval
    val bundledAddons: BundledAddonsInfo get() = runtime.bundledAddons

    val themeMode: StateFlow<ThemeMode> = prefsStore.themeMode
    val displayPreferences: StateFlow<DisplayPreferences> = prefsStore.displayPreferences
    val displaySnapshots: StateFlow<Map<String, Bitmap>> = prefsStore.displaySnapshots

    private val _compatibility = MutableStateFlow(runtime.hostCompatibilityReport())
    val compatibility: StateFlow<HostCompatibilityReport> = _compatibility.asStateFlow()

    val localVroms: StateFlow<List<File>> = library.localVroms
    val localVromEntries: StateFlow<List<LocalVromEntry>> = library.localVromEntries
    val localApks: StateFlow<List<File>> = library.localApks
    val localGapps: StateFlow<List<LocalGappsEntry>> = library.localGapps
    val builtInRoms: StateFlow<List<BuiltInRomStatus>> = library.builtInRoms
    val builtInApps: StateFlow<List<BuiltInRomStatus>> = library.builtInApps
    val romDownload: StateFlow<RomDownloadProgress?> = library.romDownload
    val isImportingAddon: StateFlow<Boolean> = library.isImportingAddon
    val vromPreview: StateFlow<VromPreviewState?> = library.vromPreview

    val sanitizedReportText: StateFlow<String> = diagnostics.sanitizedReportText
    val rawDebugLogText: StateFlow<String> = diagnostics.rawDebugLogText

    internal val wireless = launchCoordinator.wireless
    internal val launchCheck = launchCoordinator.launchCheck

    private val _isCreatingInstance = MutableStateFlow(false)
    val isCreatingInstance: StateFlow<Boolean> = _isCreatingInstance.asStateFlow()

    private val _isInstallingApk = MutableStateFlow(false)
    val isInstallingApk: StateFlow<Boolean> = _isInstallingApk.asStateFlow()

    private val _deleteEstimateBytes = MutableStateFlow<Long?>(null)
    val deleteEstimateBytes: StateFlow<Long?> = _deleteEstimateBytes.asStateFlow()

    private val _hardwareMetrics = MutableStateFlow<Map<BridgeChannel, HardwareChannelMetrics>>(emptyMap())
    val hardwareMetrics: StateFlow<Map<BridgeChannel, HardwareChannelMetrics>> = _hardwareMetrics.asStateFlow()

    init {
        refreshLocalFiles()
    }

    // --- Instance Observation & Display ---

    fun observeInstance(instanceId: String): StateFlow<InstanceState> = controller.observe(instanceId)

    fun displayBufferPath(instanceId: String): String? = controller.displayBufferPath(instanceId)

    fun createDisplaySession(): DisplaySession = runtime.createDisplaySession()

    fun setThemeMode(mode: ThemeMode) = prefsStore.setThemeMode(mode)

    fun updateDisplayPreferences(transform: (DisplayPreferences) -> DisplayPreferences) =
        prefsStore.updateDisplayPreferences(transform)

    fun markFullscreenGuideSeen() = prefsStore.markFullscreenGuideSeen()

    fun saveDisplaySnapshot(instanceId: String, bitmap: Bitmap?) =
        prefsStore.saveDisplaySnapshot(instanceId, bitmap)

    fun clearDisplaySnapshot(instanceId: String) = prefsStore.clearDisplaySnapshot(instanceId)

    fun refreshEnvironment() {
        _compatibility.value = runtime.hostCompatibilityReport()
        refreshLocalFiles()
    }

    fun refreshLocalFiles() = library.refreshLocalFiles()

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun showBanner(message: String) {
        _bannerMessage.value = message
    }

    // --- R01: Preview, Download & Create Instance ---

    fun inspectLocalVrom(vromFile: File) = library.inspectLocalVrom(vromFile)

    fun inspectDocumentUri(uri: Uri) = library.inspectDocumentUri(uri)

    fun cancelVromPreview() = library.cancelVromPreview()

    fun confirmPendingVromImport(autoStart: Boolean, onCreated: (String) -> Unit = {}) {
        val preview = vromPreview.value as? VromPreviewState.Valid ?: return
        createInstanceFromPendingPreview(
            options = CreateInstanceOptions(
                name = preview.inspection.manifest.displayName,
                autoStart = autoStart,
            ),
            onCreated = onCreated,
        )
    }

    fun createInstanceFromPendingPreview(
        options: CreateInstanceOptions,
        onCreated: (String) -> Unit = {},
    ) {
        val preview = vromPreview.value as? VromPreviewState.Valid ?: return
        val resolved = resolveOfflineGappsOption(
            options = options,
            apiLevel = preview.inspection.manifest.apiLevel,
            romIncludesGapps = preview.includesGapps,
        ) ?: return
        if (!library.consumePendingPreview(preview)) return
        createInstanceFromVromFile(preview.stagedFile, preview.deleteStagedAfterUse, resolved, onCreated)
    }

    fun createFromBundledRom(
        rom: BundledRomInfo,
        options: CreateInstanceOptions,
        onCreated: (String) -> Unit = {},
    ) {
        ImageCompatibility.pageSizeError(rom.pageSizes, compatibility.value.pageSizeBytes)?.let {
            _bannerMessage.value = it
            return
        }
        val resolved = resolveOfflineGappsOption(
            options = options,
            apiLevel = rom.apiLevel,
            romIncludesGapps = rom.includesGapps,
        ) ?: return
        createInstanceFromVromPath(
            vromPath = rom.assetUri,
            expectedUnpackBytes = rom.unpackedBytes,
            archiveSha256Hint = rom.sha256,
            deleteFileAfterUse = null,
            options = resolved,
            onCreated = onCreated,
        )
    }

    fun createFromLocalVrom(
        entry: LocalVromEntry,
        options: CreateInstanceOptions,
        onCreated: (String) -> Unit = {},
    ) {
        val manifest = entry.manifest
        if (manifest == null) {
            _bannerMessage.value = "无法解析本地镜像清单：${entry.file.name}"
            return
        }
        ImageCompatibility.pageSizeError(manifest.pageSizes, compatibility.value.pageSizeBytes)?.let {
            _bannerMessage.value = it
            return
        }
        val resolved = resolveOfflineGappsOption(
            options = options,
            apiLevel = manifest.apiLevel,
            romIncludesGapps = entry.includesGapps,
        ) ?: return
        createInstanceFromVromFile(entry.file, false, resolved, onCreated)
    }

    fun createFromBuiltInRom(
        romId: String,
        options: CreateInstanceOptions,
        onCreated: (String) -> Unit = {},
    ) {
        val status = builtInRoms.value.firstOrNull { it.spec.id == romId } ?: return
        ImageCompatibility.pageSizeError(status.spec.pageSizes, compatibility.value.pageSizeBytes)?.let {
            _bannerMessage.value = it
            return
        }
        fun create(rom: File) {
            val resolved = resolveOfflineGappsOption(
                options = options,
                apiLevel = status.spec.apiLevel,
                romIncludesGapps = false,
            ) ?: return
            createInstanceFromVromFile(rom, false, resolved, onCreated)
        }
        val cached = status.cachedFile
        if (cached != null && cached.isFile) create(cached) else downloadBuiltInRom(status.spec.id, ::create)
    }

    private fun resolveOfflineGappsOption(
        options: CreateInstanceOptions,
        apiLevel: Int,
        romIncludesGapps: Boolean,
    ): CreateInstanceOptions? {
        if (!options.googleServicesEnabled || romIncludesGapps || options.gappsArchivePath.isNotBlank()) {
            return options
        }
        val found = library.findOfflineGappsArchivePath(apiLevel)
        if (found != null) {
            return options.copy(gappsArchivePath = found)
        }
        _bannerMessage.value = "APK 暂未内置 Android ${apiLevel - 20}（API $apiLevel）Google 服务包，请在「资源」页导入同版本本地 ZIP。"
        return null
    }

    fun downloadBuiltInPresetApp(
        appId: String = BuiltInRomCatalog.ID_APP_AURORA_STORE,
        onReady: (File) -> Unit = {},
    ) = library.downloadBuiltInPresetApp(appId, onReady)

    fun downloadBuiltInRom(romId: String, onReady: (File) -> Unit = {}) =
        library.downloadBuiltInRom(romId, onReady)

    fun cancelRomDownload() = library.cancelRomDownload()

    fun importGappsZipFromUri(uri: Uri) = library.importGappsZipFromUri(uri)

    fun importPresetApkToLibrary(uri: Uri, onImported: (File) -> Unit = {}) =
        library.importPresetApkToLibrary(uri, onImported)

    fun enableGoogleServicesSmart(instanceId: String) {
        val current = controller.observe(instanceId).value
        val addons = current.systemAddons
        val apiLevel = current.metadata?.apiLevel ?: return
        val hasValidConfigured = hasGmsPresent(instanceId) ||
            (addons.gappsArchivePath.startsWith("asset://") && runtime.isValidBundledGappsUri(addons.gappsArchivePath, apiLevel)) ||
            (addons.gappsArchivePath.isNotBlank() && !addons.gappsArchivePath.startsWith("asset://") && File(addons.gappsArchivePath).isFile)
        if (hasValidConfigured) {
            updateSystemAddons(instanceId, addons.copy(googleServicesEnabled = true))
            return
        }
        val found = library.findOfflineGappsArchivePath(apiLevel)
        if (found != null) {
            updateSystemAddons(instanceId, addons.copy(googleServicesEnabled = true, gappsArchivePath = found))
        } else {
            _bannerMessage.value = "APK 暂未内置 Android ${apiLevel - 20}（API $apiLevel）Google 服务包，请先从本地导入同版本 ZIP。"
        }
    }

    fun installBundledAuroraStore(instanceId: String, launchAfterInstall: Boolean = false, onLaunched: () -> Unit = {}) {
        if (!bundledAddons.auroraStoreBundled) {
            _bannerMessage.value = "当前构建未内置 Aurora Store"
            return
        }
        runtime.scope.launch(Dispatchers.IO) {
            _isInstallingApk.value = true
            _bannerMessage.value = "正在安装 Aurora Store…"
            val staged = runtime.stageBundledAssetToTempFile(OpenDroidRuntime.AURORA_ASSET_PATH, "aurora")
            if (staged == null) {
                _bannerMessage.value = "无法解包内置 Aurora Store"
                _isInstallingApk.value = false
                return@launch
            }
            try {
                installAndOptionallyLaunchApk(instanceId, staged, "install-aurora", launchAfterInstall, onLaunched)
            } catch (e: Exception) {
                _bannerMessage.value = "安装 Aurora Store 失败：${e.message}"
            } finally {
                staged.delete()
                _isInstallingApk.value = false
            }
        }
    }

    private fun createInstanceFromVromFile(
        vromFile: File,
        deleteSourceAfterUse: Boolean,
        options: CreateInstanceOptions,
        onCreated: (String) -> Unit = {},
    ) = createInstanceFromVromPath(
        vromPath = vromFile.absolutePath,
        expectedUnpackBytes = 0L,
        archiveSha256Hint = "",
        deleteFileAfterUse = if (deleteSourceAfterUse) vromFile else null,
        options = options,
        onCreated = onCreated,
    )

    private fun createInstanceFromVromPath(
        vromPath: String,
        expectedUnpackBytes: Long,
        archiveSha256Hint: String,
        deleteFileAfterUse: File?,
        options: CreateInstanceOptions,
        onCreated: (String) -> Unit = {},
    ) {
        if (_isCreatingInstance.value) {
            _bannerMessage.value = "正在创建虚拟机，请稍候"
            return
        }
        runtime.scope.launch(Dispatchers.IO) {
            _isCreatingInstance.value = true
            try {
                val instanceId = "od-" + UUID.randomUUID().toString().take(8)
                val (autoW, autoH, autoDpi) = launchCoordinator.recommendedGuestDisplay()
                val w = options.resolution.width ?: autoW
                val h = options.resolution.height ?: autoH
                val dpi = options.resolution.dpi ?: autoDpi
                val profile = DeviceProfilePresets.all
                    .firstOrNull { it.id == options.presetId }
                    ?.profile
                    ?: DeviceEnvironmentProfile()
                val autoInstallPaths = buildList {
                    if (options.installAuroraStore && bundledAddons.auroraStoreBundled) {
                        add(bundledAddons.auroraStoreAssetUri)
                    }
                    addAll(options.extraAutoInstallApkPaths)
                }.distinct()
                val addons = SystemAddonsConfig(
                    googleServicesEnabled = options.googleServicesEnabled,
                    gappsArchivePath = options.gappsArchivePath,
                    lsposedEnabled = options.lsposedEnabled && bundledAddons.lsposedBundled,
                    keepAliveScreenOff = options.keepAliveScreenOff,
                    autoInstallApkPaths = autoInstallPaths,
                )
                val receipt = controller.submit(
                    InstanceCommand.ImportAndCreate(
                        operationId = "import-${System.nanoTime()}",
                        instanceId = instanceId,
                        name = options.name.trim(),
                        autoSizeDisplay = options.resolution == DisplayResolutionPreset.AUTO,
                        vromPath = vromPath,
                        displayWidth = w,
                        displayHeight = h,
                        dpi = dpi,
                        refreshHz = 60,
                        ramMb = options.ramMb,
                        containerRootEnabled = options.containerRootEnabled,
                        environmentProfile = profile,
                        systemAddons = addons,
                        expectedUnpackBytes = expectedUnpackBytes,
                        archiveSha256Hint = archiveSha256Hint,
                    ),
                )
                _bannerMessage.value = receipt.message
                if (receipt.accepted) {
                    if (options.autoStart) startInstance(instanceId)
                    withContext(Dispatchers.Main) { onCreated(instanceId) }
                }
            } finally {
                _isCreatingInstance.value = false
                deleteFileAfterUse?.delete()
                refreshEnvironment()
            }
        }
    }

    fun importLocalVrom(vromFile: File, autoStart: Boolean = false, onCreated: (String) -> Unit = {}) {
        runtime.scope.launch(Dispatchers.IO) {
            val instanceId = "od-" + UUID.randomUUID().toString().take(8)
            val (w, h, dpi) = launchCoordinator.recommendedGuestDisplay()
            val receipt = controller.submit(
                InstanceCommand.ImportAndCreate(
                    operationId = "import-${System.nanoTime()}",
                    instanceId = instanceId,
                    name = "",
                    vromPath = vromFile.absolutePath,
                    displayWidth = w,
                    displayHeight = h,
                    dpi = dpi,
                    refreshHz = 60,
                    ramMb = 2048,
                ),
            )
            _bannerMessage.value = receipt.message
            refreshEnvironment()
            if (receipt.accepted) {
                if (autoStart) startInstance(instanceId)
                withContext(Dispatchers.Main) { onCreated(instanceId) }
            }
        }
    }

    // --- R02 & R09: Lifecycle & Launch Readiness ---

    internal fun recheckHostSetup() = launchCoordinator.recheckHostSetup()

    internal fun prepareAndStart() = launchCoordinator.prepareAndStart()

    internal fun completeLaunchCheck(proceed: Boolean) = launchCoordinator.completeLaunchCheck(proceed)

    fun startInstance(instanceId: String) = launchCoordinator.checkBeforeLaunch(instanceId) {
        runtime.scope.launch(Dispatchers.IO) {
            val (w, h, dpi) = launchCoordinator.recommendedGuestDisplay()
            val receipt = controller.submit(
                InstanceCommand.Start(
                    operationId = "start-${System.nanoTime()}",
                    instanceId = instanceId,
                    displayWidth = w,
                    displayHeight = h,
                    dpi = dpi,
                ),
            )
            if (!receipt.accepted) _bannerMessage.value = receipt.message
        }
    }

    fun stopInstance(instanceId: String) {
        clearDisplaySnapshot(instanceId)
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.Stop(operationId = "stop-${System.nanoTime()}", instanceId = instanceId),
            )
            _bannerMessage.value = receipt.message
            refreshEnvironment()
        }
    }

    fun restartInstance(instanceId: String, onRestarted: () -> Unit = {}) = launchCoordinator.checkBeforeLaunch(instanceId) {
        runtime.scope.launch(Dispatchers.IO) {
            val stopReceipt = controller.submit(
                InstanceCommand.Stop(
                    operationId = "restart-stop-${System.nanoTime()}",
                    instanceId = instanceId,
                    reason = "user_restart",
                ),
            )
            if (!stopReceipt.accepted) {
                _bannerMessage.value = stopReceipt.message
                return@launch
            }
            val (w, h, dpi) = launchCoordinator.recommendedGuestDisplay()
            val startReceipt = controller.submit(
                InstanceCommand.Start(
                    operationId = "restart-start-${System.nanoTime()}",
                    instanceId = instanceId,
                    displayWidth = w,
                    displayHeight = h,
                    dpi = dpi,
                ),
            )
            _bannerMessage.value = startReceipt.message
            if (startReceipt.accepted) {
                withContext(Dispatchers.Main) { onRestarted() }
            }
        }
    }

    fun loadDeleteEstimate(instanceId: String) {
        _deleteEstimateBytes.value = null
        viewModelScope.launch(Dispatchers.IO) {
            _deleteEstimateBytes.value = controller.estimateInstanceSizeBytes(instanceId)
        }
    }

    fun deleteInstance(instanceId: String, onDeleted: () -> Unit = {}) {
        clearDisplaySnapshot(instanceId)
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.Delete(
                    operationId = "del-${System.nanoTime()}",
                    instanceId = instanceId,
                    confirmedByUser = true,
                ),
            )
            _bannerMessage.value = receipt.message
            refreshEnvironment()
            if (receipt.accepted) {
                withContext(Dispatchers.Main) { onDeleted() }
            }
        }
    }

    fun markFirstFrame(instanceId: String, runId: String) {
        runtime.scope.launch(Dispatchers.IO) {
            controller.submit(
                InstanceCommand.MarkFirstFrame(
                    operationId = "frame-${System.nanoTime()}",
                    instanceId = instanceId,
                    runId = runId,
                ),
            )
        }
    }

    // --- R03: Guest APK Install, List & Launch ---

    fun installApkFromUri(instanceId: String, uri: Uri) {
        runtime.scope.launch(Dispatchers.IO) {
            _isInstallingApk.value = true
            _bannerMessage.value = "正在读取并安装 APK 到容器…"
            val stagedApk = File(app.cacheDir, "picked-${System.currentTimeMillis()}.apk")
            try {
                app.contentResolver.copyDocumentTo(uri, stagedApk, "无法读取所选 APK 文件")
                val expectedPkg = app.packageManager.archivePackageName(stagedApk)
                val receipt = controller.submit(
                    InstanceCommand.InstallApk(
                        operationId = "install-uri-${System.nanoTime()}",
                        instanceId = instanceId,
                        apkPath = stagedApk.absolutePath,
                        expectedPackageName = expectedPkg,
                    ),
                )
                _bannerMessage.value = receipt.message
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _bannerMessage.value = "APK 安装失败：${e.message}"
            } finally {
                stagedApk.delete()
                _isInstallingApk.value = false
            }
        }
    }

    fun installLocalApk(instanceId: String, apkFile: File, launchAfterInstall: Boolean = false, onLaunched: () -> Unit = {}) {
        runtime.scope.launch(Dispatchers.IO) {
            _isInstallingApk.value = true
            _bannerMessage.value = "正在安装 ${apkFile.name} 到容器…"
            try {
                installAndOptionallyLaunchApk(instanceId, apkFile, "install-local", launchAfterInstall, onLaunched)
            } finally {
                _isInstallingApk.value = false
            }
        }
    }

    private suspend fun installAndOptionallyLaunchApk(
        instanceId: String,
        apkFile: File,
        opPrefix: String,
        launchAfterInstall: Boolean,
        onLaunched: () -> Unit,
    ) {
        val expectedRunId = controller.observe(instanceId).value.activeRunId
        val expectedPkg = app.packageManager.archivePackageName(apkFile)
        val receipt = controller.submit(
            InstanceCommand.InstallApk(
                operationId = "$opPrefix-${System.nanoTime()}",
                instanceId = instanceId,
                apkPath = apkFile.absolutePath,
                expectedPackageName = expectedPkg,
            ),
        )
        _bannerMessage.value = receipt.message
        if (receipt.accepted && launchAfterInstall && !expectedPkg.isNullOrBlank()) {
            val launchReceipt = controller.submit(
                InstanceCommand.LaunchApp(
                    operationId = "launch-after-${System.nanoTime()}",
                    instanceId = instanceId,
                    packageName = expectedPkg,
                    expectedRunId = expectedRunId,
                ),
            )
            if (launchReceipt.accepted) {
                withContext(Dispatchers.Main) { onLaunched() }
            }
        }
    }

    fun refreshInstalledApps(instanceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            controller.submit(
                InstanceCommand.RefreshApps(operationId = "apps-${System.nanoTime()}", instanceId = instanceId),
            )
        }
    }

    fun launchGuestApp(instanceId: String, packageName: String, onLaunched: () -> Unit = {}) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.LaunchApp(
                    operationId = "launch-${System.nanoTime()}",
                    instanceId = instanceId,
                    packageName = packageName,
                ),
            )
            _bannerMessage.value = receipt.message
            if (receipt.accepted) {
                withContext(Dispatchers.Main) { onLaunched() }
            }
        }
    }

    // --- R04–R08: Policies, Hardware Sharing, Environment & Add-ons ---

    fun hasPermissions(permissions: Array<String>): Boolean =
        permissions.all { ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED }

    fun hasAnyLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun refreshHardwareMetrics() {
        _hardwareMetrics.value = controller.hardwareMetricsSnapshot()
    }

    fun updateHardwareShares(instanceId: String, policy: HardwareSharePolicy) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.UpdateHardwareShares(
                    operationId = "hw-${System.nanoTime()}",
                    instanceId = instanceId,
                    policy = policy,
                ),
            )
            _hardwareMetrics.value = controller.hardwareMetricsSnapshot()
            if (!receipt.accepted && receipt.message.isNotBlank()) _bannerMessage.value = receipt.message
        }
    }

    fun revokeAllHardwareShares(instanceId: String) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.RevokeAllHardwareShares(
                    operationId = "revoke-${System.nanoTime()}",
                    instanceId = instanceId,
                ),
            )
            _hardwareMetrics.value = controller.hardwareMetricsSnapshot()
            _bannerMessage.value = receipt.message
        }
    }

    fun onHostForegrounded() {
        controller.setHostForeground(true)
        app.retryForegroundServiceIfNeeded()
    }

    fun onHostBackgrounded() {
        controller.setHostForeground(false)
        pauseHardwareForBackground()
    }

    fun pauseHardwareForBackground() {
        runtime.scope.launch(Dispatchers.IO) {
            for (inst in instances.value.filter { it.isActive }) {
                controller.submit(
                    InstanceCommand.PauseHardwareForBackground(
                        operationId = "bg-${System.nanoTime()}",
                        instanceId = inst.instanceId,
                    ),
                )
            }
            _hardwareMetrics.value = controller.hardwareMetricsSnapshot()
        }
    }

    fun resumeHardwareAfterForeground(instanceId: String) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.ResumeHardwareAfterForeground(
                    operationId = "fg-${System.nanoTime()}",
                    instanceId = instanceId,
                ),
            )
            _hardwareMetrics.value = controller.hardwareMetricsSnapshot()
            if (receipt.message.isNotBlank()) _bannerMessage.value = receipt.message
        }
    }

    fun setContainerRoot(instanceId: String, enabled: Boolean) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.SetContainerRootEnabled(
                    operationId = "root-${System.nanoTime()}",
                    instanceId = instanceId,
                    enabled = enabled,
                ),
            )
            if (receipt.message.isNotBlank()) _bannerMessage.value = receipt.message
        }
    }

    fun revokeRootGrant(instanceId: String, record: RootGrantRecord) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.RevokeRootGrant(
                    operationId = "revoke-root-${System.nanoTime()}",
                    instanceId = instanceId,
                    packageName = record.packageName,
                    signatureSha256 = record.signatureSha256,
                    containerUid = record.containerUid,
                ),
            )
            _bannerMessage.value = receipt.message
        }
    }

    fun decideRootApproval(requestId: String, scope: RootGrantScope) =
        runtime.decideRootApproval(requestId, scope)

    fun hostEnvironmentSnapshot(): ResolvedDeviceEnvironment = runtime.captureHostEnvironment()

    fun resolveEnvironment(profile: DeviceEnvironmentProfile): ResolvedDeviceEnvironment =
        runtime.resolveEnvironment(profile)

    fun hostSensorCount(): Int = runtime.hostSensorCount()

    fun updateEnvironmentProfile(instanceId: String, profile: DeviceEnvironmentProfile) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.UpdateEnvironmentProfile(
                    operationId = "env-${System.nanoTime()}",
                    instanceId = instanceId,
                    profile = profile,
                ),
            )
            if (receipt.message.isNotBlank()) _bannerMessage.value = receipt.message
        }
    }

    fun hasGmsPresent(instanceId: String): Boolean = runtime.hasGmsPresent(instanceId)

    fun updateSystemAddons(instanceId: String, addons: SystemAddonsConfig) {
        runtime.scope.launch(Dispatchers.IO) {
            val prev = controller.observe(instanceId).value
            val apiLevel = prev.metadata?.apiLevel
            if (addons.googleServicesEnabled && addons.gappsArchivePath.isNotBlank()) {
                val path = addons.gappsArchivePath
                if (path.startsWith("asset://")) {
                    if (apiLevel == null || !runtime.isValidBundledGappsUri(path, apiLevel)) {
                        _bannerMessage.value = "内置 Google 服务包与当前 Android 版本不匹配。"
                        return@launch
                    }
                } else {
                    val info = runtime.inspectGappsArchive(File(path))
                    if (!info.valid || info.apiLevel != apiLevel) {
                        _bannerMessage.value = info.reason.ifBlank { "Google 服务包与当前 Android 版本不匹配，请重新选择。" }
                        return@launch
                    }
                }
            }
            val receipt = controller.submit(
                InstanceCommand.UpdateSystemAddons(
                    operationId = "addons-${System.nanoTime()}",
                    instanceId = instanceId,
                    addons = addons,
                ),
            )
            val after = controller.observe(instanceId).value
            if (receipt.accepted &&
                after.isActive &&
                after.bootCompleted &&
                !after.systemAddonsPendingRestart &&
                prev.systemAddons.googleServicesEnabled != addons.googleServicesEnabled
            ) {
                val liveMsg = runtime.syncGoogleServicesLive(instanceId, addons.googleServicesEnabled)
                _bannerMessage.value = liveMsg.fold(
                    onSuccess = { it },
                    onFailure = { it.message ?: receipt.message },
                )
            } else if (receipt.message.isNotBlank()) {
                _bannerMessage.value = receipt.message
            }
        }
    }

    fun copyGsfIdForRegistration(instanceId: String, onOpenRegistrationUrl: (String) -> Unit) =
        diagnostics.copyGsfIdForRegistration(instanceId, onOpenRegistrationUrl)

    // --- Input & Health ---

    fun sendTouch(instanceId: String, action: TouchAction, actionIndex: Int, contacts: List<TouchContact>) {
        if (action == TouchAction.DOWN || action == TouchAction.UP) runtime.recordUserInput(instanceId)
        controller.sendTouch(instanceId, action, actionIndex, contacts)
    }

    fun pressKey(instanceId: String, keyCode: Int) {
        runtime.recordUserInput(instanceId)
        runtime.scope.launch(Dispatchers.IO) { controller.pressKey(instanceId, keyCode) }
    }

    fun sendHardwareKey(instanceId: String, keyCode: Int, down: Boolean) {
        runtime.recordUserInput(instanceId)
        controller.sendKey(instanceId, keyCode, down)
    }

    fun expandGuestNotifications(instanceId: String) {
        runtime.recordUserInput(instanceId)
        runtime.scope.launch(Dispatchers.IO) {
            val res = controller.execInGuest(instanceId, listOf("cmd", "statusbar", "expand-notifications"), timeoutMs = 5_000L)
            if (res.exitCode != 0) {
                controller.execInGuest(instanceId, listOf("service", "call", "statusbar", "1"), timeoutMs = 5_000L)
            }
        }
    }

    fun displayChanged(instanceId: String, runId: String?, owner: Any, visible: Boolean) =
        runtime.healthMonitor.displayChanged(instanceId, runId, owner, visible)

    fun observeHealth(instanceId: String): StateFlow<ContainerHealthSnapshot> = runtime.observeHealth(instanceId)

    fun observeIncidents(instanceId: String): StateFlow<List<ContainerIncident>> = runtime.observeIncidents(instanceId)

    fun probeHealthNow(instanceId: String) {
        runtime.probeHealthNow(instanceId)
        _bannerMessage.value = "已触发一次容器健康体检与日志扫描"
    }

    fun clearIncidents(instanceId: String) {
        runtime.clearIncidents(instanceId)
        _bannerMessage.value = "已清空该实例的异常监控记录"
    }

    fun exportHealthBugReport(instanceId: String, uri: Uri) = diagnostics.exportHealthBugReport(instanceId, uri)

    // --- R10: Sanitized Diagnostics & Raw Log ---

    fun loadSanitizedReport(instanceId: String?) = diagnostics.loadSanitizedReport(instanceId)

    fun loadRawDebugLog(instanceId: String) = diagnostics.loadRawDebugLog(instanceId)

    fun snapshotSanitizedReportForExport(): Boolean = diagnostics.snapshotSanitizedReportForExport()

    fun exportSanitizedReport(uri: Uri) = diagnostics.exportSanitizedReport(uri)

    override fun onCleared() {
        launchCoordinator.close()
        library.clear()
        super.onCleared()
    }
}

internal fun computeRecommendedDisplaySize(rawWidth: Int, rawHeight: Int): Triple<Int, Int, Int> {
    val shortSide = minOf(rawWidth, rawHeight).coerceAtLeast(540)
    val longSide = maxOf(rawWidth, rawHeight).coerceAtLeast(960)
    val targetW = shortSide.coerceIn(540, 720) and 0xFFF8
    val aspect = longSide.toFloat() / shortSide.toFloat()
    val targetH = ((targetW * aspect).toInt().coerceIn(960, 1840)) and 0xFFF8
    val dpi = (targetW * 320 / 720).coerceIn(240, 420)
    return Triple(targetW, targetH, dpi)
}
