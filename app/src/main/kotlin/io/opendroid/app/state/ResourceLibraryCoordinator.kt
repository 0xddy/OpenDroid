package io.opendroid.app.state

import android.net.Uri
import android.os.Environment
import io.opendroid.app.BuiltInRomStatus
import io.opendroid.app.LocalGappsEntry
import io.opendroid.app.LocalVromEntry
import io.opendroid.app.OpenDroidApplication
import io.opendroid.app.VromPreviewState
import io.opendroid.app.asLibraryFileName
import io.opendroid.app.copyDocumentTo
import io.opendroid.app.displayNameOf
import io.opendroid.app.libraryFiles
import io.opendroid.app.replaceFromStaging
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.ImageCheckResult
import io.opendroid.image.RomDownloadProgress
import io.opendroid.image.RomDownloader
import io.opendroid.runtime.OpenDroidRuntime
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages local VROM/APK/GApps libraries, document preview staging, built-in ROM/preset-app
 * downloads, and unified offline GApps package resolution.
 */
internal class ResourceLibraryCoordinator(
    private val app: OpenDroidApplication,
    private val runtime: OpenDroidRuntime,
    private val uiScope: CoroutineScope,
    private val onBanner: (String) -> Unit,
) {
    private val controller = runtime.controller
    private val romDownloader = RomDownloader()
    private val previewGeneration = AtomicLong(0L)
    private var previewJob: Job? = null
    private var downloadJob: Job? = null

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

    private val _builtInApps = MutableStateFlow<List<BuiltInRomStatus>>(
        BuiltInRomCatalog.builtInPresetApps.map { BuiltInRomStatus(it, null) },
    )
    val builtInApps: StateFlow<List<BuiltInRomStatus>> = _builtInApps.asStateFlow()

    private val _romDownload = MutableStateFlow<RomDownloadProgress?>(null)
    val romDownload: StateFlow<RomDownloadProgress?> = _romDownload.asStateFlow()

    private val _isImportingAddon = MutableStateFlow(false)
    val isImportingAddon: StateFlow<Boolean> = _isImportingAddon.asStateFlow()

    private val _vromPreview = MutableStateFlow<VromPreviewState?>(null)
    val vromPreview: StateFlow<VromPreviewState?> = _vromPreview.asStateFlow()

    fun refreshLocalFiles() {
        uiScope.launch(Dispatchers.IO) {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val downloads = downloadsDir?.listFiles().orEmpty().asList()
            val sortedVroms = app.vromsDir.libraryFiles("vrom", downloads)
            val apks = app.apksDir.libraryFiles("apk", downloads)
            val gapps = app.gappsDir.libraryFiles("zip", downloads) {
                it.name.contains("gapps", ignoreCase = true) || it.name.contains("gms", ignoreCase = true)
            }
            _localVroms.value = sortedVroms
            _localVromEntries.value = sortedVroms.map { file ->
                LocalVromEntry(file = file, manifest = DefaultImageManager.peekManifest(file))
            }
            _localApks.value = apks
            _localGapps.value = gapps.map { file ->
                LocalGappsEntry(file = file, summary = runtime.inspectGappsArchive(file))
            }
            _builtInRoms.value = BuiltInRomCatalog.entries.map { spec ->
                BuiltInRomStatus(
                    spec = spec,
                    cachedFile = BuiltInRomCatalog.findCachedFile(spec, listOfNotNull(app.vromsDir, downloadsDir)),
                )
            }
            _builtInApps.value = BuiltInRomCatalog.builtInPresetApps.map { spec ->
                BuiltInRomStatus(
                    spec = spec,
                    cachedFile = BuiltInRomCatalog.findCachedAddonFile(spec, listOfNotNull(app.apksDir, downloadsDir)),
                )
            }
        }
    }

    fun inspectLocalVrom(vromFile: File) {
        val gen = previewGeneration.incrementAndGet()
        previewJob?.cancel()
        cleanupCurrentPreviewTemp()
        _vromPreview.value = VromPreviewState.Inspecting(vromFile.name)
        previewJob = uiScope.launch(Dispatchers.IO) {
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
        previewJob = uiScope.launch(Dispatchers.IO) {
            val displayName = app.contentResolver.displayNameOf(uri) ?: "已选镜像.vrom"
            withContext(Dispatchers.Main) {
                if (previewGeneration.get() == gen) {
                    _vromPreview.value = VromPreviewState.Inspecting(displayName)
                }
            }
            val stagedFile = File(app.cacheDir, "preview-$gen-${System.currentTimeMillis()}.vrom")
            var handedOffToState = false
            try {
                app.contentResolver.copyDocumentTo(uri, stagedFile, "无法打开所选镜像文件")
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

    fun consumePendingPreview(expected: VromPreviewState.Valid): Boolean {
        if (_vromPreview.value !== expected) return false
        _vromPreview.value = null
        return true
    }

    fun cancelVromPreview() {
        previewGeneration.incrementAndGet()
        previewJob?.cancel()
        previewJob = null
        cleanupCurrentPreviewTemp()
        _vromPreview.value = null
    }

    /**
     * Unified offline GApps package lookup: prefers APK-bundled GApps core for [apiLevel],
     * then any valid locally imported matching ZIP. Returns null when unavailable.
     */
    fun findOfflineGappsArchivePath(apiLevel: Int): String? {
        runtime.bundledAddons.gappsFor(apiLevel)?.let { return it.assetUri }
        return _localGapps.value
            .firstOrNull { it.summary.valid && it.summary.apiLevel == apiLevel && it.file.isFile }
            ?.file
            ?.absolutePath
    }

    fun downloadBuiltInRom(romId: String, onReady: (File) -> Unit = {}) {
        val spec = BuiltInRomCatalog.findById(romId) ?: return
        if (downloadJob?.isActive == true) {
            onBanner("已有镜像正在下载")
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
                        onBanner("镜像已就绪：${spec.fileName.removeSuffix(".vrom")}")
                        withContext(Dispatchers.Main) {
                            downloadJob = null
                            onReady(file)
                        }
                    },
                    onFailure = { err ->
                        _romDownload.value = null
                        onBanner(err.message ?: "下载失败，请检查网络或改选本地 .vrom")
                    },
                )
            } catch (e: CancellationException) {
                _romDownload.value = null
                onBanner("已取消下载")
                throw e
            }
        }
    }

    fun downloadBuiltInPresetApp(appId: String = BuiltInRomCatalog.ID_APP_AURORA_STORE, onReady: (File) -> Unit = {}) {
        val spec = BuiltInRomCatalog.findById(appId) ?: return
        val existing = File(app.apksDir, spec.fileName)
        if (existing.isFile && existing.length() > 1024L * 1024L) {
            refreshLocalFiles()
            onReady(existing)
            return
        }
        if (downloadJob?.isActive == true) {
            onBanner("已有任务正在下载")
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
                        onBanner("已下载 ${spec.title} 到预装库")
                        withContext(Dispatchers.Main) { onReady(file) }
                    },
                    onFailure = { err ->
                        _romDownload.value = null
                        onBanner(err.message ?: "下载 ${spec.title} 失败，请检查网络")
                    },
                )
            } catch (e: CancellationException) {
                _romDownload.value = null
                onBanner("已取消下载")
                throw e
            }
        }
    }

    fun cancelRomDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _romDownload.value = null
    }

    fun importGappsZipFromUri(uri: Uri) {
        uiScope.launch(Dispatchers.IO) {
            _isImportingAddon.value = true
            onBanner("正在校验并导入 Google 服务包…")
            try {
                val name = app.contentResolver.displayNameOf(uri) ?: "Gapps-${System.currentTimeMillis()}.zip"
                val dest = app.gappsDir.resolve(name.asLibraryFileName("zip"))
                val info = dest.replaceFromStaging { staged ->
                    app.contentResolver.copyDocumentTo(uri, staged, "无法读取所选 GApps 压缩包")
                    val summary = runtime.inspectGappsArchive(staged)
                    if (!summary.valid) {
                        onBanner(summary.reason)
                        return@launch
                    }
                    summary
                }
                refreshLocalFiles()
                onBanner("已导入 Google 服务包：${dest.name}（${info.apkCount} 个系统 APK，${info.permissionXmlCount} 项特权配置）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onBanner("导入 Google 服务包失败：${e.message}")
            } finally {
                _isImportingAddon.value = false
            }
        }
    }

    fun importPresetApkToLibrary(uri: Uri, onImported: (File) -> Unit = {}) {
        uiScope.launch(Dispatchers.IO) {
            _isImportingAddon.value = true
            onBanner("正在导入 APK 到预装应用库…")
            try {
                val name = app.contentResolver.displayNameOf(uri) ?: "preset-${System.currentTimeMillis()}.apk"
                val dest = app.apksDir.resolve(name.asLibraryFileName("apk"))
                dest.replaceFromStaging { staged ->
                    app.contentResolver.copyDocumentTo(uri, staged, "无法读取所选 APK 文件")
                }
                refreshLocalFiles()
                onBanner("已添加到预装应用库：${dest.name}")
                withContext(Dispatchers.Main) { onImported(dest) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onBanner("导入 APK 失败：${e.message}")
            } finally {
                _isImportingAddon.value = false
            }
        }
    }

    fun clear() {
        previewGeneration.incrementAndGet()
        previewJob?.cancel()
        cleanupCurrentPreviewTemp()
    }

    private fun cleanupCurrentPreviewTemp() {
        val current = _vromPreview.value as? VromPreviewState.Valid
        if (current != null && current.deleteStagedAfterUse) {
            current.stagedFile.delete()
        }
    }
}
