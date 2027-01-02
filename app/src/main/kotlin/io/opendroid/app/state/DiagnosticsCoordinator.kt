package io.opendroid.app.state

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import io.opendroid.app.OpenDroidApplication
import io.opendroid.runtime.OpenDroidRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages allowlisted sanitized diagnostics, raw debug log loading, SAF export,
 * health bug-report export, and GSF ID clipboard registration flow.
 */
internal class DiagnosticsCoordinator(
    private val app: OpenDroidApplication,
    private val runtime: OpenDroidRuntime,
    private val uiScope: CoroutineScope,
    private val onBanner: (String) -> Unit,
) {
    private val controller = runtime.controller

    private val _sanitizedReportText = MutableStateFlow("")
    val sanitizedReportText: StateFlow<String> = _sanitizedReportText.asStateFlow()

    private val _rawDebugLogText = MutableStateFlow("")
    val rawDebugLogText: StateFlow<String> = _rawDebugLogText.asStateFlow()

    @Volatile
    private var pendingExportReportText: String? = null

    fun loadSanitizedReport(instanceId: String?) {
        uiScope.launch(Dispatchers.IO) {
            val report = controller.buildSanitizedReport(runtime.hostDiagnosticInfo(), instanceId)
            _sanitizedReportText.value = report.toPrettyText()
        }
    }

    fun loadRawDebugLog(instanceId: String) {
        uiScope.launch(Dispatchers.IO) {
            _rawDebugLogText.value = controller.rawDebugDiagnostics(instanceId)
        }
    }

    fun snapshotSanitizedReportForExport(): Boolean {
        val current = _sanitizedReportText.value
        if (current.isBlank()) {
            onBanner("请先生成脱敏诊断报告预览")
            return false
        }
        pendingExportReportText = current
        return true
    }

    fun exportSanitizedReport(uri: Uri) {
        val text = pendingExportReportText ?: _sanitizedReportText.value
        pendingExportReportText = null
        if (text.isBlank()) {
            onBanner("请先生成脱敏诊断报告预览")
            return
        }
        uiScope.launch(Dispatchers.IO) {
            try {
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: throw IllegalStateException("无法打开目标保存位置")
                onBanner("已保存预览确认的脱敏诊断报告（未包含原始日志与隐私信息）")
            } catch (e: Exception) {
                onBanner("保存诊断报告失败：${e.message}")
            }
        }
    }

    fun exportHealthBugReport(instanceId: String, uri: Uri) {
        uiScope.launch(Dispatchers.IO) {
            try {
                val reportText = runtime.buildHealthBugReportText(instanceId)
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(reportText.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: throw IllegalStateException("无法打开目标保存位置")
                onBanner("已导出容器异常监控报告（含 ANR / OOM / 崩溃 / 卡死记录）")
            } catch (e: Exception) {
                onBanner("导出异常报告失败：${e.message}")
            }
        }
    }

    fun copyGsfIdForRegistration(instanceId: String, onOpenRegistrationUrl: (String) -> Unit) {
        uiScope.launch(Dispatchers.IO) {
            val res = runtime.readGsfAndroidId(instanceId)
            res.fold(
                onSuccess = { gsfId ->
                    withContext(Dispatchers.Main) {
                        val cm = app.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("GSF Android ID", gsfId))
                        onBanner("已复制 GSF ID（$gsfId），粘贴到 Google 设备认证页面提交后重启容器即可")
                        onOpenRegistrationUrl("https://www.google.com/android/uncertified/")
                    }
                },
                onFailure = { err ->
                    onBanner(err.message ?: "未读取到 GSF ID")
                },
            )
        }
    }
}
