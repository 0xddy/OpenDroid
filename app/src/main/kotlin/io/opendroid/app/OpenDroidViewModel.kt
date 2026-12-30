package io.opendroid.app

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.opendroid.app.service.OpenDroidContainerService
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceState
import io.opendroid.permission.HardwareSharePolicy
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OpenDroidViewModel(application: Application) : AndroidViewModel(application) {
    private val app: OpenDroidApplication = application as OpenDroidApplication
    val controller = app.controller

    val instances: StateFlow<List<InstanceState>> = controller.observeAll()
    val capabilities: EngineCapabilities = controller.engineCapabilities()

    private val _compatibility = MutableStateFlow(app.hostCompatibilityReport())
    val compatibility: StateFlow<HostCompatibilityReport> = _compatibility.asStateFlow()

    private val _localVroms = MutableStateFlow<List<File>>(emptyList())
    val localVroms: StateFlow<List<File>> = _localVroms.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _diagnosticsText = MutableStateFlow("")
    val diagnosticsText: StateFlow<String> = _diagnosticsText.asStateFlow()

    init {
        refreshLocalVroms()
        viewModelScope.launch {
            instances.collect { list ->
                val running = list.firstOrNull { it.isActive }
                if (running != null) {
                    val name = running.metadata?.name ?: running.instanceId
                    OpenDroidContainerService.start(
                        app,
                        title = "OpenDroid：$name 正在运行",
                        subtitle = running.stageMessage.ifBlank { "容器运行中（软件渲染）" },
                    )
                } else {
                    OpenDroidContainerService.stop(app)
                }
            }
        }
    }

    fun createDisplaySession(): DisplaySession = app.createDisplaySession()

    fun refreshEnvironment() {
        _compatibility.value = app.hostCompatibilityReport()
        refreshLocalVroms()
    }

    fun refreshLocalVroms() {
        viewModelScope.launch(Dispatchers.IO) {
            val found = linkedSetOf<File>()
            val dirs = listOfNotNull(
                app.vromsDir,
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            )
            for (dir in dirs) {
                dir.listFiles { f -> f.isFile && f.name.endsWith(".vrom", ignoreCase = true) }
                    .orEmpty()
                    .forEach { found.add(it) }
            }
            _localVroms.value = found.sortedBy { it.name }
        }
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun importLocalVrom(vromFile: File, autoStart: Boolean = false, onCreated: (String) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val instanceId = "od-" + UUID.randomUUID().toString().take(8)
            val (w, h, dpi) = recommendedGuestDisplay()
            val receipt = controller.submit(
                InstanceCommand.ImportAndCreate(
                    operationId = "import-${System.nanoTime()}",
                    instanceId = instanceId,
                    name = "OpenDroid Android 13",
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

    fun importFromDocumentUri(uri: Uri, onCreated: (String) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            _bannerMessage.value = "正在从文件选择器读取本地镜像…"
            val stagedFile = File(app.cacheDir, "picked-${System.currentTimeMillis()}.vrom")
            try {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    stagedFile.outputStream().buffered(256 * 1024).use { output ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                } ?: throw IllegalStateException("无法打开所选镜像文件")

                val instanceId = "od-" + UUID.randomUUID().toString().take(8)
                val (w, h, dpi) = recommendedGuestDisplay()
                val receipt = controller.submit(
                    InstanceCommand.ImportAndCreate(
                        operationId = "import-uri-${System.nanoTime()}",
                        instanceId = instanceId,
                        name = "OpenDroid Android 13",
                        vromPath = stagedFile.absolutePath,
                        displayWidth = w,
                        displayHeight = h,
                        dpi = dpi,
                        refreshHz = 60,
                        ramMb = 2048,
                    ),
                )
                _bannerMessage.value = receipt.message
                if (receipt.accepted) {
                    withContext(Dispatchers.Main) {
                        onCreated(instanceId)
                    }
                }
            } catch (e: Exception) {
                _bannerMessage.value = "读取镜像失败：${e.message}"
            } finally {
                stagedFile.delete()
                refreshEnvironment()
            }
        }
    }

    fun startInstance(instanceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch(Dispatchers.IO) {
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

    fun deleteInstance(instanceId: String, onDeleted: () -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch(Dispatchers.IO) {
            controller.submit(
                InstanceCommand.MarkFirstFrame(
                    operationId = "frame-${System.nanoTime()}",
                    instanceId = instanceId,
                    runId = runId,
                ),
            )
        }
    }

    fun updateHardwareShares(instanceId: String, policy: HardwareSharePolicy) {
        viewModelScope.launch(Dispatchers.IO) {
            controller.submit(
                InstanceCommand.UpdateHardwareShares(
                    operationId = "hw-${System.nanoTime()}",
                    instanceId = instanceId,
                    policy = policy,
                ),
            )
        }
    }

    fun revokeAllHardwareShares(instanceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val receipt = controller.submit(
                InstanceCommand.RevokeAllHardwareShares(
                    operationId = "revoke-${System.nanoTime()}",
                    instanceId = instanceId,
                ),
            )
            _bannerMessage.value = receipt.message
        }
    }

    fun setContainerRoot(instanceId: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            controller.submit(
                InstanceCommand.SetContainerRootEnabled(
                    operationId = "root-${System.nanoTime()}",
                    instanceId = instanceId,
                    enabled = enabled,
                ),
            )
        }
    }

    fun sendTouch(instanceId: String, action: TouchAction, actionIndex: Int, contacts: List<TouchContact>) {
        viewModelScope.launch(Dispatchers.IO) {
            controller.sendTouch(instanceId, action, actionIndex, contacts)
        }
    }

    fun pressKey(instanceId: String, keyCode: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            controller.pressKey(instanceId, keyCode)
        }
    }

    fun loadDiagnostics(instanceId: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val report = app.hostCompatibilityReport()
            val header = buildString {
                appendLine("=== OpenDroid 脱敏诊断报告（本地预览） ===")
                appendLine("应用版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("引擎名称: ${capabilities.engineName} ${capabilities.engineVersion}")
                appendLine("引擎提交: ${capabilities.engineCommitShort} (${capabilities.engineCommit})")
                appendLine("适配层版本: ${capabilities.adapterVersion}")
                appendLine("设备型号: ${report.deviceModel}")
                appendLine("宿主系统: Android ${report.androidRelease} (API ${report.apiLevel})")
                appendLine("内存页大小: ${report.pageSizeBytes / 1024} KB")
                appendLine("宿主 ABI: ${report.supportedAbis.joinToString()}")
                appendLine("可用存储: ${report.freeStorageBytes / (1024 * 1024)} MB")
                if (report.missingBinaries.isNotEmpty()) {
                    appendLine("缺失原生文件: ${report.missingBinaries.joinToString()}")
                }
            }
            val instanceDiag = if (!instanceId.isNullOrBlank()) {
                val state = controller.observe(instanceId).value
                buildString {
                    appendLine()
                    appendLine("=== 实例状态 ===")
                    appendLine("实例 ID: $instanceId")
                    appendLine("状态: ${state.status} / 阶段: ${state.bootStage}")
                    appendLine("镜像摘要: ${state.metadata?.imageSha256?.take(16) ?: "n/a"}")
                    appendLine("格式版本: ${state.metadata?.instanceFormatVersion ?: -1}")
                    if (!state.errorMessage.isNullOrBlank()) {
                        appendLine("最近错误: [${state.errorCode}] ${state.errorMessage}")
                    }
                    appendLine()
                    appendLine("=== 引擎诊断 ===")
                    append(controller.diagnostics(instanceId))
                }
            } else {
                "\n=== 宿主探针 ===\n${report.hostProbeSummary}"
            }
            _diagnosticsText.value = header + instanceDiag
        }
    }

    private fun recommendedGuestDisplay(): Triple<Int, Int, Int> {
        val wm = app.getSystemService(WindowManager::class.java)
        val (rawW, rawH) = if (wm != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            (if (dm.widthPixels > 0) dm.widthPixels else 720) to (if (dm.heightPixels > 0) dm.heightPixels else 1440)
        }
        // Keep software rendering crisp and responsive (width capped at 720, height aligned to multiple of 4).
        val targetW = rawW.coerceIn(540, 720) and 0xFFFC
        val aspect = rawH.toFloat() / rawW.coerceAtLeast(1).toFloat()
        val targetH = ((targetW * aspect).toInt().coerceIn(960, 1600)) and 0xFFFC
        val dpi = (targetW * 320 / 720).coerceIn(240, 420)
        return Triple(targetW, targetH, dpi)
    }
}
