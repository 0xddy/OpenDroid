package io.opendroid.app

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.opendroid.app.ui.theme.ThemeMode
import io.opendroid.app.wireless.WirelessSetup
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.BuiltInRomSpec
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.ImageCheckResult
import io.opendroid.image.ImageCompatibility
import io.opendroid.image.RomDownloadProgress
import io.opendroid.image.RomDownloader
import io.opendroid.image.VromInspection
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceState
import io.opendroid.instance.ResolvedDeviceEnvironment
import io.opendroid.instance.SystemAddonsConfig
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.permission.HardwareSharePolicy
import io.opendroid.permission.RootGrantRecord
import io.opendroid.permission.RootGrantScope
import io.opendroid.runtime.BundledAddonsInfo
import io.opendroid.runtime.DisplaySession
import io.opendroid.runtime.GappsPackageSummary
import io.opendroid.runtime.HostCompatibilityReport
import io.opendroid.runtime.PendingRootApproval
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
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
            get() = listOf(inspection.fileName, inspection.manifest.displayName, inspection.manifest.description)
                .any { it.contains("gapps", ignoreCase = true) }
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
    val controller = runtime.controller

    val instances: StateFlow<List<InstanceState>> = controller.observeAll()
    val capabilities: EngineCapabilities = controller.engineCapabilities()
    val pendingRootApproval: StateFlow<PendingRootApproval?> = runtime.pendingRootApproval
    val bundledAddons: BundledAddonsInfo get() = runtime.bundledAddons

    private val prefs = application.getSharedPreferences("opendroid_ui", Context.MODE_PRIVATE)

    private val _themeMode = MutableStateFlow(ThemeMode.fromKey(prefs.getString("theme_mode", null)))
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _compatibility = MutableStateFlow(runtime.hostCompatibilityReport())
    val compatibility: StateFlow<HostCompatibilityReport> = _compatibility.asStateFlow()

    private val _localVroms = MutableStateFlow<List<File>>(emptyList())
    val localVroms: StateFlow<List<File>> = _localVroms.asStateFlow()

    private val _localVromEntries = MutableStateFlow<List<LocalVromEntry>>(emptyList())
    val localVromEntries: StateFlow<List<LocalVromEntry>> = _localVromEntries.asStateFlow()

    private val _localApks = MutableStateFlow<List<File>>(emptyList())
    val localApks: StateFlow<List<File>> = _localApks.asStateFlow()

    private val _localGapps = MutableStateFlow<List<LocalGappsEntry>>(emptyList())
    val localGapps: StateFlow<List<LocalGappsEntry>> = _localGapps.asStateFlow()

    private val _builtInRoms = MutableStateFlow<List<BuiltInRomStatus>>(
        BuiltInRomCatalog.entries.map { BuiltInRomStatus(it, null) },
    )
    val builtInRoms: StateFlow<List<BuiltInRomStatus>> = _builtInRoms.asStateFlow()

    private val _builtInGapps = MutableStateFlow<List<BuiltInRomStatus>>(
        BuiltInRomCatalog.builtInGappsPackages.map { BuiltInRomStatus(it, null) },
    )
    val builtInGapps: StateFlow<List<BuiltInRomStatus>> = _builtInGapps.asStateFlow()

    private val _builtInApps = MutableStateFlow<List<BuiltInRomStatus>>(
        BuiltInRomCatalog.builtInPresetApps.map { BuiltInRomStatus(it, null) },
    )
    val builtInApps: StateFlow<List<BuiltInRomStatus>> = _builtInApps.asStateFlow()

    private val _romDownload = MutableStateFlow<RomDownloadProgress?>(null)
    val romDownload: StateFlow<RomDownloadProgress?> = _romDownload.asStateFlow()

    private val _isCreatingInstance = MutableStateFlow(false)
    val isCreatingInstance: StateFlow<Boolean> = _isCreatingInstance.asStateFlow()

    private val romDownloader = RomDownloader()
    private var downloadJob: Job? = null

    private val _isImportingAddon = MutableStateFlow(false)
    val isImportingAddon: StateFlow<Boolean> = _isImportingAddon.asStateFlow()

    private val _vromPreview = MutableStateFlow<VromPreviewState?>(null)
    val vromPreview: StateFlow<VromPreviewState?> = _vromPreview.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _sanitizedReportText = MutableStateFlow("")
    val sanitizedReportText: StateFlow<String> = _sanitizedReportText.asStateFlow()

    private val _rawDebugLogText = MutableStateFlow("")
    val rawDebugLogText: StateFlow<String> = _rawDebugLogText.asStateFlow()

    private val _isInstallingApk = MutableStateFlow(false)
    val isInstallingApk: StateFlow<Boolean> = _isInstallingApk.asStateFlow()

    private val _deleteEstimateBytes = MutableStateFlow<Long?>(null)
    val deleteEstimateBytes: StateFlow<Long?> = _deleteEstimateBytes.asStateFlow()

    private val _hardwareMetrics = MutableStateFlow<Map<BridgeChannel, HardwareChannelMetrics>>(emptyMap())
    val hardwareMetrics: StateFlow<Map<BridgeChannel, HardwareChannelMetrics>> = _hardwareMetrics.asStateFlow()

    private val previewGeneration = AtomicLong(0L)
    private var previewJob: Job? = null

    @Volatile
    private var pendingExportReportText: String? = null

    init {
        refreshLocalFiles()
    }

    fun createDisplaySession(): DisplaySession = runtime.createDisplaySession()

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString("theme_mode", mode.key).apply()
    }

    fun refreshEnvironment() {
        _compatibility.value = runtime.hostCompatibilityReport()
        refreshLocalFiles()
    }

    fun refreshLocalFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            val foundVroms = linkedSetOf<File>()
            val foundApks = linkedSetOf<File>()
            val vromDirs = listOfNotNull(
                app.vromsDir,
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            )
            for (dir in vromDirs) {
                dir.listFiles { f -> f.isFile && f.name.endsWith(".vrom", ignoreCase = true) }
                    .orEmpty()
                    .forEach { foundVroms.add(it) }
            }
            val apkDirs = listOfNotNull(
                app.apksDir,
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            )
            for (dir in apkDirs) {
                dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
                    .orEmpty()
                    .forEach { foundApks.add(it) }
            }
            val foundGapps = linkedSetOf<File>()
            val gappsDirs = listOfNotNull(
                app.gappsDir,
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            )
            for (dir in gappsDirs) {
                dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".zip", ignoreCase = true) &&
                        (dir == app.gappsDir || f.name.contains("gapps", ignoreCase = true) || f.name.contains("gms", ignoreCase = true))
                }
                    .orEmpty()
                    .forEach { foundGapps.add(it) }
            }
            val sortedVroms = foundVroms.sortedBy { it.name }
            _localVroms.value = sortedVroms
            _localVromEntries.value = sortedVroms.map { file ->
                LocalVromEntry(file = file, manifest = DefaultImageManager.peekManifest(file))
            }
            _localApks.value = foundApks.sortedBy { it.name }
            _localGapps.value = foundGapps.sortedBy { it.name }.map { file ->
                LocalGappsEntry(file = file, summary = runtime.inspectGappsArchive(file))
            }
            _builtInRoms.value = BuiltInRomCatalog.entries.map { spec ->
                BuiltInRomStatus(
                    spec = spec,
                    cachedFile = BuiltInRomCatalog.findCachedFile(spec, vromDirs),
                )
            }
            _builtInGapps.value = BuiltInRomCatalog.builtInGappsPackages.map { spec ->
                BuiltInRomStatus(
                    spec = spec,
                    cachedFile = BuiltInRomCatalog.findCachedAddonFile(spec, gappsDirs),
                )
            }
            _builtInApps.value = BuiltInRomCatalog.builtInPresetApps.map { spec ->
                BuiltInRomStatus(
                    spec = spec,
                    cachedFile = BuiltInRomCatalog.findCachedAddonFile(spec, apkDirs),
                )
            }
        }
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    // --- R01: Preview & Import .vrom ---

    fun inspectLocalVrom(vromFile: File) {
        val gen = previewGeneration.incrementAndGet()
        previewJob?.cancel()
        cleanupCurrentPreviewTemp()
        _vromPreview.value = VromPreviewState.Inspecting(vromFile.name)
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            val result = controller.inspectImage(vromFile)
            withContext(Dispatchers.Main) {
                if (previewGeneration.get() != gen) return@withContext
                _vromPreview.value = when (result) {
                    is ImageCheckResult.Valid -> VromPreviewState.Valid(
                        inspection = result.inspection,
                        sourceLabel = "本地目录：${vromFile.parentFile?.name.orEmpty()}/${vromFile.name}",
                        stagedFile = vromFile,
                        deleteStagedAfterUse = false,
                    )

                    is ImageCheckResult.Invalid -> VromPreviewState.Invalid(
                        displayLabel = vromFile.name,
                        reason = result.reason,
                    )
                }
            }
        }
    }

    fun inspectDocumentUri(uri: Uri) {
        val gen = previewGeneration.incrementAndGet()
        previewJob?.cancel()
        cleanupCurrentPreviewTemp()
        _vromPreview.value = VromPreviewState.Inspecting("正在读取所选镜像…")
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            val displayName = queryDisplayName(uri) ?: "已选镜像.vrom"
            withContext(Dispatchers.Main) {
                if (previewGeneration.get() == gen) {
                    _vromPreview.value = VromPreviewState.Inspecting(displayName)
                }
            }
            val stagedFile = File(app.cacheDir, "preview-$gen-${System.currentTimeMillis()}.vrom")
            var handedOffToState = false
            try {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    stagedFile.outputStream().buffered(256 * 1024).use { output ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                } ?: throw IllegalStateException("无法打开所选镜像文件")

                ensureActive()
                val result = controller.inspectImage(stagedFile)
                withContext(Dispatchers.Main) {
                    if (previewGeneration.get() != gen) return@withContext
                    when (result) {
                        is ImageCheckResult.Valid -> {
                            _vromPreview.value = VromPreviewState.Valid(
                                inspection = result.inspection,
                                sourceLabel = "文件选择器：$displayName（原始文件不受影响）",
                                stagedFile = stagedFile,
                                deleteStagedAfterUse = true,
                            )
                            handedOffToState = true
                        }

                        is ImageCheckResult.Invalid -> {
                            _vromPreview.value = VromPreviewState.Invalid(
                                displayLabel = displayName,
                                reason = result.reason,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (previewGeneration.get() == gen) {
                        _vromPreview.value = VromPreviewState.Invalid(
                            displayLabel = displayName,
                            reason = "读取或校验镜像失败：${e.message}",
                        )
                    }
                }
            } finally {
                if (!handedOffToState) {
                    stagedFile.delete()
                }
            }
        }
    }

    fun cancelVromPreview() {
        previewGeneration.incrementAndGet()
        previewJob?.cancel()
        previewJob = null
        cleanupCurrentPreviewTemp()
        _vromPreview.value = null
    }

    fun confirmPendingVromImport(autoStart: Boolean, onCreated: (String) -> Unit = {}) {
        val preview = _vromPreview.value as? VromPreviewState.Valid ?: return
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
        val preview = _vromPreview.value as? VromPreviewState.Valid ?: return
        val resolved = resolveOfflineGappsOption(
            options = options,
            apiLevel = preview.inspection.manifest.apiLevel,
            romIncludesGapps = preview.includesGapps,
        ) ?: return
        if (_vromPreview.value !== preview) return
        _vromPreview.value = null
        createInstanceFromVromFile(preview.stagedFile, preview.deleteStagedAfterUse, resolved, onCreated)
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
        val status = _builtInRoms.value.firstOrNull { it.spec.id == romId } ?: return
        ImageCompatibility.pageSizeError(status.spec.pageSizes, compatibility.value.pageSizeBytes)?.let {
            _bannerMessage.value = it
            return
        }
        // When offline bundled GMS exists for this API level, prefer an already-ready ROM directly
        // instead of forcing a separate GApps-ROM download.
        val hasBundled = bundledAddons.gappsFor(status.spec.apiLevel) != null
        val variant = if (options.googleServicesEnabled && !status.spec.includesGoogleServices && !hasBundled) {
            _builtInRoms.value.firstOrNull {
                it.spec.includesGoogleServices && it.spec.apiLevel == status.spec.apiLevel &&
                    compatibility.value.pageSizeBytes in it.spec.pageSizes && (it.isReadyLocally || !status.isReadyLocally)
            }
        } else {
            null
        }
        val selected = variant ?: status
        fun create(rom: File) {
            val resolved = resolveOfflineGappsOption(
                options = options,
                apiLevel = selected.spec.apiLevel,
                romIncludesGapps = selected.spec.includesGoogleServices,
            ) ?: return
            createInstanceFromVromFile(rom, false, resolved, onCreated)
        }
        val cached = selected.cachedFile
        if (cached != null && cached.isFile) create(cached) else downloadBuiltInRom(selected.spec.id, ::create)
    }

    /**
     * Resolves Google Services strictly from offline sources (built-in ROM GMS, APK-bundled
     * offline GApps core for API 33/36, or locally imported GApps ZIP). Never downloads remotely.
     */
    private fun resolveOfflineGappsOption(
        options: CreateInstanceOptions,
        apiLevel: Int,
        romIncludesGapps: Boolean,
    ): CreateInstanceOptions? {
        if (!options.googleServicesEnabled || romIncludesGapps || options.gappsArchivePath.isNotBlank()) {
            return options
        }
        val bundled = bundledAddons.gappsFor(apiLevel)
        if (bundled != null) {
            return options.copy(gappsArchivePath = bundled.assetUri)
        }
        val cached = _localGapps.value.firstOrNull {
            it.summary.valid && it.summary.apiLevel == apiLevel && it.file.isFile
        }
        if (cached != null) {
            return options.copy(gappsArchivePath = cached.file.absolutePath)
        }
        _bannerMessage.value = "APK 暂未内置 Android ${apiLevel - 20}（API $apiLevel）Google 服务包，请在「资源」页导入同版本本地 ZIP。"
        return null
    }

    fun downloadBuiltInGapps(
        specId: String,
        onReady: (File) -> Unit = {},
    ) {
        val spec = BuiltInRomCatalog.builtInGappsPackages.firstOrNull { it.id == specId } ?: return
        val existing = File(app.gappsDir, spec.fileName)
        if (existing.isFile && runtime.inspectGappsArchive(existing).let { it.valid && it.apiLevel == spec.apiLevel }) {
            refreshLocalFiles()
            onReady(existing)
            return
        }
        if (downloadJob?.isActive == true) {
            _bannerMessage.value = "已有任务正在下载"
            return
        }
        downloadJob = runtime.scope.launch(Dispatchers.IO) {
            _romDownload.value = RomDownloadProgress(spec.id, 0L, spec.expectedBytes, 0L)
            try {
                val res = romDownloader.download(spec, app.gappsDir) { progress ->
                    _romDownload.value = progress
                }
                res.fold(
                    onSuccess = { file ->
                        val info = runtime.inspectGappsArchive(file)
                        _romDownload.value = null
                        if (!info.valid || info.apiLevel != spec.apiLevel) {
                            file.delete()
                            _bannerMessage.value = info.reason.ifBlank { "下载的 Google 服务包版本不匹配" }
                            return@fold
                        }
                        refreshLocalFiles()
                        _bannerMessage.value = "${spec.title} 已就绪"
                        withContext(Dispatchers.Main) { onReady(file) }
                    },
                    onFailure = { err ->
                        _romDownload.value = null
                        _bannerMessage.value = err.message ?: "下载 ${spec.title} 失败，请检查网络"
                    },
                )
            } catch (e: CancellationException) {
                _romDownload.value = null
                _bannerMessage.value = "已取消下载"
                throw e
            }
        }
    }

    fun downloadBuiltInPresetApp(
        appId: String = BuiltInRomCatalog.ID_APP_AURORA_STORE,
        onReady: (File) -> Unit = {},
    ) {
        val spec = BuiltInRomCatalog.findById(appId) ?: return
        val existing = File(app.apksDir, spec.fileName)
        if (existing.isFile && existing.length() > 1024L * 1024L) {
            refreshLocalFiles()
            onReady(existing)
            return
        }
        if (downloadJob?.isActive == true) {
            _bannerMessage.value = "已有任务正在下载"
            return
        }
        downloadJob = runtime.scope.launch(Dispatchers.IO) {
            _romDownload.value = RomDownloadProgress(spec.id, 0L, spec.expectedBytes, 0L)
            try {
                val res = romDownloader.download(spec, app.apksDir) { progress ->
                    _romDownload.value = progress
                }
                res.fold(
                    onSuccess = { file ->
                        _romDownload.value = null
                        refreshLocalFiles()
                        _bannerMessage.value = "已下载 ${spec.title} 到预装库"
                        withContext(Dispatchers.Main) { onReady(file) }
                    },
                    onFailure = { err ->
                        _romDownload.value = null
                        _bannerMessage.value = err.message ?: "下载 ${spec.title} 失败，请检查网络"
                    },
                )
            } catch (e: CancellationException) {
                _romDownload.value = null
                _bannerMessage.value = "已取消下载"
                throw e
            }
        }
    }

    /**
     * Enables Google Services completely offline: prefers built-in ROM GMS, then APK-bundled
     * offline GApps core for the guest API level, then any locally imported matching ZIP.
     */
    fun enableGoogleServicesSmart(instanceId: String) {
        val current = controller.observe(instanceId).value
        val addons = current.systemAddons
        val apiLevel = current.metadata?.apiLevel ?: return
        if (hasGmsPresent(instanceId) ||
            (addons.gappsArchivePath.startsWith("asset://") && runtime.isValidBundledGappsUri(addons.gappsArchivePath, apiLevel)) ||
            (addons.gappsArchivePath.isNotBlank() && !addons.gappsArchivePath.startsWith("asset://") && File(addons.gappsArchivePath).isFile)
        ) {
            updateSystemAddons(instanceId, addons.copy(googleServicesEnabled = true))
            return
        }
        val bundled = bundledAddons.gappsFor(apiLevel)
        if (bundled != null) {
            updateSystemAddons(
                instanceId,
                addons.copy(
                    googleServicesEnabled = true,
                    gappsArchivePath = bundled.assetUri,
                ),
            )
            return
        }
        val cached = _localGapps.value.firstOrNull {
            it.summary.valid && it.summary.apiLevel == apiLevel && it.file.isFile
        }
        if (cached != null) {
            updateSystemAddons(
                instanceId,
                addons.copy(
                    googleServicesEnabled = true,
                    gappsArchivePath = cached.file.absolutePath,
                ),
            )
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
            _bannerMessage.value = "正在从离线内置包安装 Aurora Store…"
            val staged = File(app.cacheDir, "aurora-${System.nanoTime()}.apk")
            try {
                app.assets.open(io.opendroid.runtime.OpenDroidRuntime.AURORA_ASSET_PATH).use { input ->
                    staged.outputStream().buffered(256 * 1024).use { output ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                }
                val expectedRunId = controller.observe(instanceId).value.activeRunId
                val expectedPkg = parseApkPackageName(staged)
                val receipt = controller.submit(
                    InstanceCommand.InstallApk(
                        operationId = "install-aurora-${System.nanoTime()}",
                        instanceId = instanceId,
                        apkPath = staged.absolutePath,
                        expectedPackageName = expectedPkg,
                    ),
                )
                _bannerMessage.value = receipt.message
                if (receipt.accepted && launchAfterInstall && !expectedPkg.isNullOrBlank()) {
                    val launchReceipt = controller.submit(
                        InstanceCommand.LaunchApp(
                            operationId = "launch-aurora-${System.nanoTime()}",
                            instanceId = instanceId,
                            packageName = expectedPkg,
                            expectedRunId = expectedRunId,
                        ),
                    )
                    if (launchReceipt.accepted) {
                        withContext(Dispatchers.Main) { onLaunched() }
                    }
                }
            } catch (e: Exception) {
                _bannerMessage.value = "安装 Aurora Store 失败：${e.message}"
            } finally {
                staged.delete()
                _isInstallingApk.value = false
            }
        }
    }

    fun downloadBuiltInRom(
        romId: String,
        onReady: (File) -> Unit = {},
    ) {
        val spec = BuiltInRomCatalog.findById(romId) ?: return
        if (downloadJob?.isActive == true) {
            _bannerMessage.value = "已有镜像正在下载"
            return
        }
        downloadJob = runtime.scope.launch(Dispatchers.IO) {
            _romDownload.value = RomDownloadProgress(spec.id, 0L, spec.expectedBytes, 0L)
            try {
                val res = romDownloader.download(spec, app.vromsDir) { progress ->
                    _romDownload.value = progress
                }
                res.fold(
                    onSuccess = { file ->
                        _romDownload.value = null
                        refreshLocalFiles()
                        _bannerMessage.value = "镜像已就绪：${spec.title}"
                        withContext(Dispatchers.Main) {
                            downloadJob = null // onReady may start the matching GApps download.
                            onReady(file)
                        }
                    },
                    onFailure = { err ->
                        _romDownload.value = null
                        _bannerMessage.value = err.message ?: "下载失败，请检查网络或改选本地 .vrom"
                    },
                )
            } catch (e: CancellationException) {
                _romDownload.value = null
                _bannerMessage.value = "已取消下载"
                throw e
            }
        }
    }

    fun cancelRomDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _romDownload.value = null
    }

    private fun createInstanceFromVromFile(
        vromFile: File,
        deleteSourceAfterUse: Boolean,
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
                val (autoW, autoH, autoDpi) = recommendedGuestDisplay()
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
                        vromPath = vromFile.absolutePath,
                        displayWidth = w,
                        displayHeight = h,
                        dpi = dpi,
                        refreshHz = 60,
                        ramMb = options.ramMb,
                        containerRootEnabled = options.containerRootEnabled,
                        environmentProfile = profile,
                        systemAddons = addons,
                    ),
                )
                _bannerMessage.value = receipt.message
                if (receipt.accepted) {
                    if (options.autoStart) {
                        startInstance(instanceId)
                    }
                    withContext(Dispatchers.Main) {
                        onCreated(instanceId)
                    }
                }
            } finally {
                _isCreatingInstance.value = false
                if (deleteSourceAfterUse) {
                    vromFile.delete()
                }
                refreshEnvironment()
            }
        }
    }

    fun importLocalVrom(vromFile: File, autoStart: Boolean = false, onCreated: (String) -> Unit = {}) {
        runtime.scope.launch(Dispatchers.IO) {
            val instanceId = "od-" + UUID.randomUUID().toString().take(8)
            val (w, h, dpi) = recommendedGuestDisplay()
            val receipt = controller.submit(
                InstanceCommand.ImportAndCreate(
                    operationId = "import-${System.nanoTime()}",
                    instanceId = instanceId,
                    name = "", // Use the verified manifest display name.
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
                if (autoStart) {
                    startInstance(instanceId)
                }
                withContext(Dispatchers.Main) {
                    onCreated(instanceId)
                }
            }
        }
    }

    // --- R02 & R09: Lifecycle commands executed on appScope so rotation never cancels them ---

    internal val wireless = WirelessSetup(app, viewModelScope) { instances.value.any { it.isActive } }

    private val _processLimit = MutableStateFlow<ProcessLimit?>(null)
    internal val processLimit = _processLimit.asStateFlow()
    private var pendingLaunch: (() -> Unit)? = null
    private var limitCheck: Job? = null

    // Check before starting any guest processes, including import and restart.
    // Keep a running instance alive until the user accepts a restart.
    private fun checkBeforeLaunch(launch: () -> Unit) {
        viewModelScope.launch {
            if (pendingLaunch != null) return@launch
            pendingLaunch = launch
            recheckProcessLimit()
        }
    }

    internal fun recheckProcessLimit() {
        if (pendingLaunch == null || wireless.state.value.visible) return
        limitCheck?.cancel()
        limitCheck = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { readProcessLimit(app) }
            if (result == ProcessLimit.UNRESTRICTED) {
                completeLaunchCheck(true)
            } else {
                _processLimit.value = result
            }
        }
    }

    internal fun completeLaunchCheck(proceed: Boolean) {
        val action = pendingLaunch ?: return
        pendingLaunch = null
        limitCheck?.cancel()
        _processLimit.value = null
        if (proceed) action()
    }

    fun startInstance(instanceId: String) = checkBeforeLaunch {
        runtime.scope.launch(Dispatchers.IO) {
            val (w, h, dpi) = recommendedGuestDisplay()
            val receipt = controller.submit(
                InstanceCommand.Start(
                    operationId = "start-${System.nanoTime()}",
                    instanceId = instanceId,
                    displayWidth = w,
                    displayHeight = h,
                    dpi = dpi,
                ),
            )
            if (!receipt.accepted) {
                _bannerMessage.value = receipt.message
            }
        }
    }

    fun stopInstance(instanceId: String) {
        runtime.scope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.Stop(
                    operationId = "stop-${System.nanoTime()}",
                    instanceId = instanceId,
                ),
            )
            _bannerMessage.value = receipt.message
            refreshEnvironment()
        }
    }

    fun restartInstance(instanceId: String, onRestarted: () -> Unit = {}) = checkBeforeLaunch {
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
            val (w, h, dpi) = recommendedGuestDisplay()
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

    // --- R03: APK Import, Install, List & Launch ---

    fun installApkFromUri(instanceId: String, uri: Uri) {
        runtime.scope.launch(Dispatchers.IO) {
            _isInstallingApk.value = true
            _bannerMessage.value = "正在读取并安装 APK 到容器…"
            val stagedApk = File(app.cacheDir, "picked-${System.currentTimeMillis()}.apk")
            try {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    stagedApk.outputStream().buffered(256 * 1024).use { output ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                } ?: throw IllegalStateException("无法读取所选 APK 文件")

                val expectedPkg = parseApkPackageName(stagedApk)
                val receipt = controller.submit(
                    InstanceCommand.InstallApk(
                        operationId = "install-uri-${System.nanoTime()}",
                        instanceId = instanceId,
                        apkPath = stagedApk.absolutePath,
                        expectedPackageName = expectedPkg,
                    ),
                )
                _bannerMessage.value = receipt.message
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
                val expectedRunId = controller.observe(instanceId).value.activeRunId
                val expectedPkg = parseApkPackageName(apkFile)
                val receipt = controller.submit(
                    InstanceCommand.InstallApk(
                        operationId = "install-local-${System.nanoTime()}",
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
            } finally {
                _isInstallingApk.value = false
            }
        }
    }

    fun refreshInstalledApps(instanceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            controller.submit(
                InstanceCommand.RefreshApps(
                    operationId = "apps-${System.nanoTime()}",
                    instanceId = instanceId,
                ),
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

    // --- R04–R08: Policies & Hardware Sharing ---

    fun hasPermissions(permissions: Array<String>): Boolean =
        permissions.all {
            ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
        }

    fun hasAnyLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun showBanner(message: String) {
        _bannerMessage.value = message
    }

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
            if (!receipt.accepted && receipt.message.isNotBlank()) {
                _bannerMessage.value = receipt.message
            }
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
        runtime.scope.launch(Dispatchers.IO) {
            val active = instances.value.filter { it.isActive }
            for (inst in active) {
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
            if (receipt.message.isNotBlank()) {
                _bannerMessage.value = receipt.message
            }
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
            if (receipt.message.isNotBlank()) {
                _bannerMessage.value = receipt.message
            }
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

    fun decideRootApproval(requestId: String, scope: RootGrantScope) {
        runtime.decideRootApproval(requestId, scope)
    }

    // --- Device Environment & Anti-Fingerprint Profile ---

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
            if (receipt.message.isNotBlank()) {
                _bannerMessage.value = receipt.message
            }
        }
    }

    // --- System Add-ons: Google Services (GApps), Screen-Off WakeLock, Auto-Install Preset APKs ---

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

    fun importGappsZipFromUri(uri: Uri, onImported: (File) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            _isImportingAddon.value = true
            _bannerMessage.value = "正在校验并导入 Google 服务扩展包…"
            val rawName = (queryDisplayName(uri) ?: "Gapps-${System.currentTimeMillis()}.zip")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .let { if (it.endsWith(".zip", ignoreCase = true)) it else "$it.zip" }
            val dest = File(app.gappsDir, rawName)
            val tmp = File(app.gappsDir, ".$rawName.tmp.${System.nanoTime()}")
            try {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().buffered(256 * 1024).use { output ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                } ?: throw IllegalStateException("无法读取所选 GApps 压缩包")

                val info = runtime.inspectGappsArchive(tmp)
                if (!info.valid) {
                    tmp.delete()
                    _bannerMessage.value = info.reason
                    return@launch
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                refreshLocalFiles()
                _bannerMessage.value = "已导入 GApps 扩展包：${dest.name}（${info.apkCount} 个系统 APK，${info.permissionXmlCount} 项特权配置）"
                withContext(Dispatchers.Main) { onImported(dest) }
            } catch (e: CancellationException) {
                tmp.delete()
                throw e
            } catch (e: Exception) {
                tmp.delete()
                _bannerMessage.value = "导入 GApps 扩展包失败：${e.message}"
            } finally {
                _isImportingAddon.value = false
            }
        }
    }

    fun importPresetApkToLibrary(uri: Uri, onImported: (File) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            _isImportingAddon.value = true
            _bannerMessage.value = "正在导入 APK 到预装应用库…"
            val rawName = (queryDisplayName(uri) ?: "preset-${System.currentTimeMillis()}.apk")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
            val dest = File(app.apksDir, rawName)
            val tmp = File(app.apksDir, ".$rawName.tmp.${System.nanoTime()}")
            try {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().buffered(256 * 1024).use { output ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                } ?: throw IllegalStateException("无法读取所选 APK 文件")

                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                refreshLocalFiles()
                _bannerMessage.value = "已添加到预装应用库：${dest.name}"
                withContext(Dispatchers.Main) { onImported(dest) }
            } catch (e: CancellationException) {
                tmp.delete()
                throw e
            } catch (e: Exception) {
                tmp.delete()
                _bannerMessage.value = "导入 APK 失败：${e.message}"
            } finally {
                _isImportingAddon.value = false
            }
        }
    }

    fun copyGsfIdForRegistration(instanceId: String, onOpenRegistrationUrl: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = runtime.readGsfAndroidId(instanceId)
            res.fold(
                onSuccess = { gsfId ->
                    withContext(Dispatchers.Main) {
                        val cm = app.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("GSF Android ID", gsfId))
                        _bannerMessage.value = "已复制 GSF ID（$gsfId），粘贴到 Google 设备认证页面提交后重启容器即可"
                        onOpenRegistrationUrl("https://www.google.com/android/uncertified/")
                    }
                },
                onFailure = { err ->
                    _bannerMessage.value = err.message ?: "未读取到 GSF ID"
                },
            )
        }
    }

    // --- Input (non-blocking direct dispatch + UI freeze watchdog feed) ---

    fun sendTouch(instanceId: String, action: TouchAction, actionIndex: Int, contacts: List<TouchContact>) {
        if (action == TouchAction.DOWN || action == TouchAction.UP) {
            runtime.recordUserInput(instanceId)
        }
        controller.sendTouch(instanceId, action, actionIndex, contacts)
    }

    fun pressKey(instanceId: String, keyCode: Int) {
        runtime.recordUserInput(instanceId)
        runtime.scope.launch(Dispatchers.IO) {
            controller.pressKey(instanceId, keyCode)
        }
    }

    // --- Host Container Health Monitor (ANR / OOM / Crash / Hang) ---

    fun observeHealth(instanceId: String): StateFlow<ContainerHealthSnapshot> =
        runtime.observeHealth(instanceId)

    fun observeIncidents(instanceId: String): StateFlow<List<ContainerIncident>> =
        runtime.observeIncidents(instanceId)

    fun probeHealthNow(instanceId: String) {
        runtime.probeHealthNow(instanceId)
        _bannerMessage.value = "已触发一次容器健康体检与日志扫描"
    }

    fun clearIncidents(instanceId: String) {
        runtime.clearIncidents(instanceId)
        _bannerMessage.value = "已清空该实例的异常监控记录"
    }

    fun exportHealthBugReport(instanceId: String, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val reportText = runtime.buildHealthBugReportText(instanceId)
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(reportText.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: throw IllegalStateException("无法打开目标保存位置")
                _bannerMessage.value = "已导出容器异常监控报告（含 ANR / OOM / 崩溃 / 卡死记录）"
            } catch (e: Exception) {
                _bannerMessage.value = "导出异常报告失败：${e.message}"
            }
        }
    }

    // --- R10: Strictly Allowlisted Sanitized Report + Separate Local Debug Log ---

    fun loadSanitizedReport(instanceId: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val report = controller.buildSanitizedReport(runtime.hostDiagnosticInfo(), instanceId)
            _sanitizedReportText.value = report.toPrettyText()
        }
    }

    fun loadRawDebugLog(instanceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _rawDebugLogText.value = controller.rawDebugDiagnostics(instanceId)
        }
    }

    fun snapshotSanitizedReportForExport(): Boolean {
        val current = _sanitizedReportText.value
        if (current.isBlank()) {
            _bannerMessage.value = "请先生成脱敏诊断报告预览"
            return false
        }
        pendingExportReportText = current
        return true
    }

    fun exportSanitizedReport(uri: Uri) {
        val text = pendingExportReportText ?: _sanitizedReportText.value
        pendingExportReportText = null
        if (text.isBlank()) {
            _bannerMessage.value = "请先生成脱敏诊断报告预览"
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: throw IllegalStateException("无法打开目标保存位置")
                _bannerMessage.value = "已保存预览确认的脱敏诊断报告（未包含原始日志与隐私信息）"
            } catch (e: Exception) {
                _bannerMessage.value = "保存诊断报告失败：${e.message}"
            }
        }
    }

    private fun parseApkPackageName(apkFile: File): String? {
        return runCatching {
            val pm = app.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
            info?.packageName
        }.getOrNull()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun cleanupCurrentPreviewTemp() {
        val current = _vromPreview.value as? VromPreviewState.Valid
        if (current != null && current.deleteStagedAfterUse) {
            current.stagedFile.delete()
        }
    }

    override fun onCleared() {
        wireless.close()
        previewGeneration.incrementAndGet()
        previewJob?.cancel()
        cleanupCurrentPreviewTemp()
        super.onCleared()
    }

    private fun recommendedGuestDisplay(): Triple<Int, Int, Int> {
        val wm = app.getSystemService(WindowManager::class.java)
        val (rawW, rawH) = if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            (if (dm.widthPixels > 0) dm.widthPixels else 720) to (if (dm.heightPixels > 0) dm.heightPixels else 1440)
        }
        val targetW = rawW.coerceIn(540, 720) and 0xFFFC
        val aspect = rawH.toFloat() / rawW.coerceAtLeast(1).toFloat()
        val targetH = ((targetW * aspect).toInt().coerceIn(960, 1600)) and 0xFFFC
        val dpi = (targetW * 320 / 720).coerceIn(240, 420)
        return Triple(targetW, targetH, dpi)
    }
}
